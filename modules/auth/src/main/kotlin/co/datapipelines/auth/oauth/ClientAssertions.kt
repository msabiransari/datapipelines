package co.datapipelines.auth.oauth

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSVerifier
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.text.ParseException
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID

/** A client proved by one exact registered key. [jtiDigest] must still be consumed in the transaction that acts on it. */
class VerifiedClientAssertion(
    val clientId: UUID,
    val kid: String,
    val keyRevision: Long,
    val jtiDigest: ByteArray,
    val expiresAt: Instant,
) {
    override fun toString(): String = "VerifiedClientAssertion(client=$clientId, kid=$kid)"
}

/**
 * `private_key_jwt` client authentication (#1239 §A.2): the one algorithm of the exact registered key, issuer and subject both
 * the client, the one endpoint it is presented at as its only audience, and at most five minutes of life. A key named by the
 * token itself (`jwk`, `jku`, `x5u`, `x5c`) is refused, never followed. No failure says which check it failed.
 */
class ClientAssertions(
    side: OauthSide,
    private val keys: (clientId: UUID, kid: String) -> ClientKeyRow?,
) {
    private val algorithms = algorithmsOf(side)

    /** [now] is the primary's clock. Null means the client is not authenticated. */
    fun verify(
        assertion: String,
        endpoint: String,
        now: Instant,
    ): VerifiedClientAssertion? {
        val jwt = parse(assertion) ?: return null
        val clientId = clientOf(jwt.claims, endpoint)?.takeIf { validTimes(jwt.claims, now) } ?: return null
        val key = keys(clientId, jwt.signed.header.keyID)?.takeIf { it.usable && signedBy(jwt.signed, it) } ?: return null
        return VerifiedClientAssertion(
            clientId = clientId,
            kid = key.kid,
            keyRevision = key.revision,
            jtiDigest = OpaqueSecrets.assertionDigest(jwt.claims.jwtid),
            expiresAt = jwt.claims.expirationTime.toInstant(),
        )
    }

    private class Parsed(
        val signed: SignedJWT,
        val claims: JWTClaimsSet,
    )

    private fun parse(assertion: String): Parsed? {
        if (assertion.length > MAX_CHARS) return null
        return try {
            val signed = SignedJWT.parse(assertion)
            Parsed(signed, signed.jwtClaimsSet).takeIf { acceptable(signed.header) }
        } catch (_: ParseException) {
            null
        }
    }

    private fun acceptable(header: JWSHeader): Boolean =
        header.algorithm in algorithms &&
            !header.keyID.isNullOrBlank() &&
            header.keyID.length <= MAX_ID_CHARS &&
            header.jwk == null && header.jwkurl == null && header.x509CertURL == null && header.x509CertChain.isNullOrEmpty() &&
            header.criticalParams.isNullOrEmpty() &&
            (header.type == null || header.type == JOSEObjectType.JWT)

    /** The client both `iss` and `sub` name, when the only audience is [endpoint]. */
    private fun clientOf(
        claims: JWTClaimsSet,
        endpoint: String,
    ): UUID? {
        val issuer = claims.issuer
        val named = issuer != null && issuer == claims.subject && claims.audience == listOf(endpoint)
        return if (named) canonicalUuid(issuer) else null
    }

    private fun validTimes(
        claims: JWTClaimsSet,
        now: Instant,
    ): Boolean {
        val issuedAt = claims.issueTime?.toInstant() ?: return false
        val expiresAt = claims.expirationTime?.toInstant() ?: return false
        val identified = !claims.jwtid.isNullOrBlank() && claims.jwtid.length <= MAX_ID_CHARS
        return identified &&
            expiresAt.isAfter(now) &&
            !issuedAt.isAfter(now.plus(SKEW)) &&
            !Duration.between(issuedAt, expiresAt).let { it.isNegative || it > MAX_LIFETIME } &&
            claims.notBeforeTime.notAfter(now.plus(SKEW))
    }

    private fun Date?.notAfter(instant: Instant): Boolean = this == null || !toInstant().isAfter(instant)

    private fun signedBy(
        jwt: SignedJWT,
        key: ClientKeyRow,
    ): Boolean =
        try {
            verifierOf(JWK.parse(key.publicJwkJson), jwt.header.algorithm)?.let(jwt::verify) == true
        } catch (_: ParseException) {
            false
        } catch (_: JOSEException) {
            false
        }

    /** A verifier only for the algorithm that belongs to the registered key; no key works under a second one. */
    private fun verifierOf(
        key: JWK,
        algorithm: JWSAlgorithm,
    ): JWSVerifier? =
        when {
            key is RSAKey && algorithm == JWSAlgorithm.RS256 -> RSASSAVerifier(key.toRSAPublicKey())
            key is ECKey && algorithm == EC_ALGORITHMS[key.curve] -> ECDSAVerifier(key.toECPublicKey())
            else -> null
        }

    companion object {
        private val EC_ALGORITHMS =
            mapOf(Curve.P_256 to JWSAlgorithm.ES256, Curve.P_384 to JWSAlgorithm.ES384, Curve.P_521 to JWSAlgorithm.ES512)

        /** System clients register RSA keys only; Business services may also register the elliptic-curve keys #1293 accepts. */
        private fun algorithmsOf(side: OauthSide): Set<JWSAlgorithm> =
            when (side) {
                OauthSide.SYSTEM -> setOf(JWSAlgorithm.RS256)
                OauthSide.BUSINESS -> setOf(JWSAlgorithm.RS256) + EC_ALGORITHMS.values
            }

        /** The algorithm names a deployment with these [sides] advertises for client assertions. */
        fun algorithmNames(sides: Set<OauthSide>): List<String> =
            sides
                .flatMap(::algorithmsOf)
                .distinct()
                .map { it.name }
                .sorted()

        private const val MAX_CHARS = 8_192
        private const val MAX_ID_CHARS = 128
        private val MAX_LIFETIME: Duration = Duration.ofMinutes(5)

        /** The client's clock may run this far ahead; its expiry is never extended. */
        private val SKEW: Duration = Duration.ofSeconds(30)
    }
}

/** A UUID only in its one canonical lower-case spelling, so an id has a single wire form. */
internal fun canonicalUuid(value: String): UUID? =
    try {
        UUID.fromString(value).takeIf { it.toString() == value }
    } catch (_: IllegalArgumentException) {
        null
    }
