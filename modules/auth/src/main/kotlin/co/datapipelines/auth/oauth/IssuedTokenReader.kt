package co.datapipelines.auth.oauth

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.text.ParseException
import java.time.Instant
import java.util.UUID

/** The claims of a token this side signed, with the key that signed it. */
internal class GenuineToken(
    val claims: JWTClaimsSet,
    val signingKeyId: UUID,
    val kid: String,
)

/**
 * The part both resource-token kinds share (#1239 §A.2): RS256, the exact type of the side, a header of exactly `alg`, `typ`
 * and `kid`, one of the side's own keys that still proves tokens, and the exact issuer with one audience.
 */
internal class IssuedTokenReader(
    private val issuer: String,
    private val keys: IssuerSigningKeys,
) {
    private val type = JOSEObjectType(keys.side.jwtType)

    fun read(raw: String): GenuineToken? {
        val jwt = parse(raw) ?: return null
        val key = keys.verificationKey(jwt.header.keyID) ?: return null
        val genuine =
            try {
                jwt.verify(RSASSAVerifier(key.key.toRSAPublicKey()))
            } catch (_: JOSEException) {
                false
            }
        val claims = jwt.jwtClaimsSet
        val ours = genuine && claims.issuer == issuer && claims.audience.size == 1
        return if (ours) GenuineToken(claims, key.id, jwt.header.keyID) else null
    }

    private fun parse(raw: String): SignedJWT? {
        if (raw.length > MAX_CHARS) return null
        return try {
            SignedJWT.parse(raw).takeIf {
                it.header.algorithm == JWSAlgorithm.RS256 && it.header.type == type && !it.header.keyID.isNullOrBlank() &&
                    it.header.toJSONObject().keys == HEADER_KEYS && it.jwtClaimsSet != null
            }
        } catch (_: ParseException) {
            null
        }
    }

    companion object {
        private const val MAX_CHARS = 8_192
        private val HEADER_KEYS = setOf("alg", "typ", "kid")

        /** Runs [read] over a closed claim set; a claim of the wrong type or form is no token of ours. */
        inline fun <T> closed(read: () -> T?): T? =
            try {
                read()
            } catch (_: ParseException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }

        fun JWTClaimsSet.endsAfter(now: Instant): Boolean = expirationTime?.toInstant()?.isAfter(now) == true
    }
}
