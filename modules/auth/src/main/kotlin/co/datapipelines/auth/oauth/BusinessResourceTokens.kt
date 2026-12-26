package co.datapipelines.auth.oauth

import co.datapipelines.auth.oauth.IssuedTokenReader.Companion.closed
import co.datapipelines.auth.oauth.IssuedTokenReader.Companion.endsAfter
import com.nimbusds.jwt.JWTClaimsSet
import java.time.Instant
import java.util.Date
import java.util.UUID

/** The session claims every person's token carries and no service's does. */
data class BusinessSessionClaims(
    val sid: UUID,
    val sessionRevision: Long,
    val contextRevision: Long,
    /** Present only while somebody acts for the subject. */
    val actorId: UUID?,
)

/** The closed claims of one `dp-business+jwt` (F01 §A.3). [tenantId] is present exactly for the tenant scope. */
data class BusinessTokenClaims(
    val grantId: UUID,
    val clientId: UUID,
    val subjectId: UUID,
    val audience: String,
    val role: String,
    val tenantId: UUID?,
    /** Null exactly for a service. */
    val session: BusinessSessionClaims?,
    val issuedAt: Instant,
    val expiresAt: Instant,
)

/** A Business token whose signature, type, issuer and closed claims hold. It still proves nothing about live authority. */
data class ProvenBusinessToken(
    val claims: BusinessTokenClaims,
    val signingKeyId: UUID,
    val kid: String,
)

/**
 * The Business resource token (#1239 §A.3): RS256, `dp-business+jwt`, signed only by the Business issuer keys and carrying
 * exactly the documented claims. It never holds permissions, provider claims or an application id. A System token, an
 * upstream ID token or a token with one claim more or fewer never parses as one.
 */
class BusinessResourceTokens(
    private val issuer: String,
    private val keys: IssuerSigningKeys,
) {
    private val reader = IssuedTokenReader(issuer, keys)

    init {
        require(keys.side == OauthSide.BUSINESS) { "Business tokens are signed by the Business issuer keys" }
    }

    /** Signs inside the mint transaction, after [IssuerSigningKeys.openForMint]. Null when the side has no usable signer. */
    fun sign(claims: BusinessTokenClaims): IssuedToken? {
        val set =
            JWTClaimsSet
                .Builder()
                .issuer(issuer)
                .audience(claims.audience)
                .subject(claims.subjectId.toString())
                .claim(CLIENT_ID, claims.clientId.toString())
                .claim(PRINCIPAL_TYPE, if (claims.session == null) SERVICE else HUMAN)
                .claim(ROLE, claims.role)
                .claim(SCOPE, if (claims.tenantId == null) BUSINESS_SCOPE else TENANT_SCOPE)
                .issueTime(Date.from(claims.issuedAt))
                .expirationTime(Date.from(claims.expiresAt))
                .jwtID(claims.grantId.toString())
        claims.tenantId?.let { set.claim(TENANT_ID, it.toString()) }
        claims.session?.let { session ->
            set
                .claim(SID, session.sid.toString())
                .claim(SESSION_REVISION, session.sessionRevision)
                .claim(CONTEXT_REVISION, session.contextRevision)
            session.actorId?.let { set.claim(ACTOR, it.toString()) }
        }
        return keys.sign(set.build())
    }

    /** Null for anything that is not a token this side signed with a key that still proves tokens. [now] only bounds `exp`. */
    fun prove(
        raw: String,
        now: Instant,
    ): ProvenBusinessToken? {
        val token = reader.read(raw)?.takeIf { it.claims.endsAfter(now) } ?: return null
        return closed { claimsOf(token.claims) }?.let { ProvenBusinessToken(it, token.signingKeyId, token.kid) }
    }

    private fun claimsOf(set: JWTClaimsSet): BusinessTokenClaims? {
        val names = set.claims.keys
        val tenantScoped = TENANT_ID in names
        val human = SID in names
        val acting = ACTOR in names
        val expected =
            COMMON_CLAIMS + (if (tenantScoped) setOf(TENANT_ID) else emptySet()) + (if (human) SESSION_CLAIMS else emptySet()) +
                (if (acting) setOf(ACTOR) else emptySet())
        val typed =
            (human || !acting) &&
                set.getStringClaim(SCOPE) == (if (tenantScoped) TENANT_SCOPE else BUSINESS_SCOPE) &&
                set.getStringClaim(PRINCIPAL_TYPE) == (if (human) HUMAN else SERVICE)
        if (names != expected || !typed) return null
        return BusinessTokenClaims(
            grantId = UUID.fromString(set.jwtid),
            clientId = UUID.fromString(set.getStringClaim(CLIENT_ID)),
            subjectId = UUID.fromString(set.subject),
            audience = set.audience.single(),
            role = set.getStringClaim(ROLE),
            tenantId = if (tenantScoped) UUID.fromString(set.getStringClaim(TENANT_ID)) else null,
            session = if (human) sessionOf(set, acting) else null,
            issuedAt = set.issueTime.toInstant(),
            expiresAt = set.expirationTime.toInstant(),
        )
    }

    private fun sessionOf(
        set: JWTClaimsSet,
        acting: Boolean,
    ) = BusinessSessionClaims(
        sid = UUID.fromString(set.getStringClaim(SID)),
        sessionRevision = set.getLongClaim(SESSION_REVISION),
        contextRevision = set.getLongClaim(CONTEXT_REVISION),
        actorId = if (acting) UUID.fromString(set.getStringClaim(ACTOR)) else null,
    )

    companion object {
        const val TENANT_SCOPE = "tenant"
        const val BUSINESS_SCOPE = "business"

        /** What a person's sign-in asks for: a session. What the session may do is decided by its selection alone. */
        const val SESSION_SCOPE = "business:session"
        private const val CLIENT_ID = "client_id"
        private const val PRINCIPAL_TYPE = "principal_type"
        private const val SCOPE = "scope"
        private const val ROLE = "role"
        private const val TENANT_ID = "tenant_id"
        private const val SID = "sid"
        private const val SESSION_REVISION = "session_revision"
        private const val CONTEXT_REVISION = "context_revision"
        private const val ACTOR = "actor"
        private const val HUMAN = "human"
        private const val SERVICE = "service"
        private val COMMON_CLAIMS = setOf("iss", "aud", CLIENT_ID, PRINCIPAL_TYPE, "sub", ROLE, SCOPE, "iat", "exp", "jti")
        private val SESSION_CLAIMS = setOf(SID, SESSION_REVISION, CONTEXT_REVISION)
    }
}
