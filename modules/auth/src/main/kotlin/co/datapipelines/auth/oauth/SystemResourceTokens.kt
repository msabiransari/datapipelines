package co.datapipelines.auth.oauth

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.text.ParseException
import java.time.Instant
import java.util.Date
import java.util.UUID

/** The closed claims of one `dp-system+jwt`. [workspace] is present exactly for the workspace scope. */
data class SystemTokenClaims(
    val grantId: UUID,
    val clientId: UUID,
    val subjectId: UUID,
    val service: Boolean,
    val audience: String,
    val scope: String,
    val workspace: WorkspaceClaim?,
    val issuedAt: Instant,
    val expiresAt: Instant,
)

/** The one workspace of a token and the role ceiling it carries there. */
data class WorkspaceClaim(
    val workspaceId: UUID,
    val role: String,
)

/** A resource token whose signature, type, issuer and closed claims hold. It still proves nothing about live authority. */
data class ProvenSystemToken(
    val claims: SystemTokenClaims,
    val signingKeyId: UUID,
    val kid: String,
)

/**
 * The System resource token (#1239 §A.2): RS256, `dp-system+jwt`, and exactly the documented claims. A Business token, an
 * upstream ID token, a management cookie or a token with one claim more or fewer never parses as one.
 */
class SystemResourceTokens(
    private val issuer: String,
    private val keys: IssuerSigningKeys,
) {
    init {
        require(keys.side == OauthSide.SYSTEM) { "System tokens are signed by the System issuer keys" }
    }

    /** Signs inside the mint transaction, after [IssuerSigningKeys.openForMint]. Null when the side has no usable signer. */
    fun sign(claims: SystemTokenClaims): IssuedToken? {
        val set =
            JWTClaimsSet
                .Builder()
                .issuer(issuer)
                .audience(claims.audience)
                .subject(claims.subjectId.toString())
                .claim(CLIENT_ID, claims.clientId.toString())
                .claim(PRINCIPAL_TYPE, if (claims.service) SERVICE else HUMAN)
                .claim(SCOPE, claims.scope)
                .issueTime(Date.from(claims.issuedAt))
                .expirationTime(Date.from(claims.expiresAt))
                .jwtID(claims.grantId.toString())
        claims.workspace?.let { set.claim(WORKSPACE_ID, it.workspaceId.toString()).claim(ROLE, it.role) }
        return keys.sign(set.build())
    }

    /** Null for anything that is not a token this side signed with a key that still proves tokens. [now] only bounds `exp`. */
    fun prove(
        raw: String,
        now: Instant,
    ): ProvenSystemToken? {
        val jwt = parse(raw) ?: return null
        val key = keys.verificationKey(jwt.header.keyID) ?: return null
        val genuine =
            try {
                jwt.verify(RSASSAVerifier(key.key.toRSAPublicKey()))
            } catch (_: JOSEException) {
                false
            }
        val claims = if (genuine) closedClaims(jwt.jwtClaimsSet) else null
        return claims?.takeIf { it.expiresAt.isAfter(now) }?.let { ProvenSystemToken(it, key.id, jwt.header.keyID) }
    }

    private fun parse(raw: String): SignedJWT? {
        if (raw.length > MAX_CHARS) return null
        return try {
            SignedJWT.parse(raw).takeIf {
                it.header.algorithm == JWSAlgorithm.RS256 && it.header.type == TYPE && !it.header.keyID.isNullOrBlank() &&
                    it.header.toJSONObject().keys == HEADER_KEYS && it.jwtClaimsSet != null
            }
        } catch (_: ParseException) {
            null
        }
    }

    private fun closedClaims(set: JWTClaimsSet): SystemTokenClaims? =
        try {
            val workspaceScoped = WORKSPACE_ID in set.claims.keys
            val expected = if (workspaceScoped) COMMON_CLAIMS + WORKSPACE_CLAIMS else COMMON_CLAIMS
            if (set.claims.keys != expected || set.issuer != issuer || set.audience.size != 1) null else claimsOf(set, workspaceScoped)
        } catch (_: ParseException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun claimsOf(
        set: JWTClaimsSet,
        workspaceScoped: Boolean,
    ): SystemTokenClaims {
        val principal = set.getStringClaim(PRINCIPAL_TYPE)
        require(principal == HUMAN || principal == SERVICE) { "unknown principal type" }
        val scope = set.getStringClaim(SCOPE)
        require((scope == WORKSPACE_SCOPE) == workspaceScoped && (workspaceScoped || scope == SYSTEM_SCOPE)) { "unknown scope" }
        return SystemTokenClaims(
            grantId = UUID.fromString(set.jwtid),
            clientId = UUID.fromString(set.getStringClaim(CLIENT_ID)),
            subjectId = UUID.fromString(set.subject),
            service = principal == SERVICE,
            audience = set.audience.single(),
            scope = scope,
            workspace =
                if (workspaceScoped) {
                    WorkspaceClaim(UUID.fromString(set.getStringClaim(WORKSPACE_ID)), set.getStringClaim(ROLE))
                } else {
                    null
                },
            issuedAt = set.issueTime.toInstant(),
            expiresAt = set.expirationTime.toInstant(),
        )
    }

    companion object {
        const val WORKSPACE_SCOPE = "workspace"
        const val SYSTEM_SCOPE = "system"
        private const val MAX_CHARS = 8_192
        private const val CLIENT_ID = "client_id"
        private const val PRINCIPAL_TYPE = "principal_type"
        private const val SCOPE = "scope"
        private const val WORKSPACE_ID = "workspace_id"
        private const val ROLE = "role"
        private const val HUMAN = "human"
        private const val SERVICE = "service"
        private val TYPE = JOSEObjectType(OauthSide.SYSTEM.jwtType)
        private val HEADER_KEYS = setOf("alg", "typ", "kid")
        private val COMMON_CLAIMS = setOf("iss", "aud", CLIENT_ID, PRINCIPAL_TYPE, "sub", SCOPE, "iat", "exp", "jti")
        private val WORKSPACE_CLAIMS = setOf(WORKSPACE_ID, ROLE)
    }
}
