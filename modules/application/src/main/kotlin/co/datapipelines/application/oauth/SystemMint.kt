package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.GrantDelegationPin
import co.datapipelines.auth.oauth.GrantEntryPin
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OriginAuthorityKey
import co.datapipelines.auth.oauth.OriginAuthorityRow
import co.datapipelines.auth.oauth.SystemGrantRow
import co.datapipelines.auth.oauth.SystemGrantType
import co.datapipelines.auth.oauth.SystemTokenClaims
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.WorkspaceClaim
import co.datapipelines.authorization.SystemActionPin
import co.datapipelines.authorization.SystemMintAuthority
import co.datapipelines.authorization.SystemSubject
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** One credential to write: what it is allowed, the pins it keeps and the flow it came through. */
internal class SystemCredential(
    val type: SystemGrantType,
    val familyId: UUID,
    val authority: SystemMintAuthority,
    val pins: SystemFlowPins,
    val authorizationEpoch: Long,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val codeId: UUID? = null,
    val entry: GrantEntryPin? = null,
    val origins: List<OriginAuthorityRow> = emptyList(),
    /** The client's own resource, except for a subject token, which only this issuer's token endpoint reads. */
    val audience: String = authority.client.resource,
    val delegation: GrantDelegationPin? = null,
    /** The key that proved a confidential client. */
    val clientKid: String? = (authority.subject as? SystemSubject.Service)?.kid,
)

/** A signed token with the grant row that stands for it. */
internal class MintedSystemToken(
    val grantId: UUID,
    val value: String,
) {
    override fun toString(): String = "MintedSystemToken(grant=$grantId)"
}

/**
 * The last part of every mint, inside its transaction: the token, its grant row and the audit record exist together or not
 * at all (#1239 §A.2). The caller stored the family and spent the code or assertion before it.
 */
internal class SystemMint(
    private val parts: SystemOauthParts,
) {
    fun write(credential: SystemCredential): TokenOutcome.Issued {
        val token = sign(credential)
        val seconds = Duration.between(credential.issuedAt, credential.expiresAt).seconds
        val authority = credential.authority
        val exchanged = credential.type == SystemGrantType.TOKEN_EXCHANGE
        return TokenOutcome.Issued(authority.client.clientId, token.value, seconds, authority.scope.wire, exchanged)
    }

    fun sign(credential: SystemCredential): MintedSystemToken {
        val authority = credential.authority
        val grantId = UUID.randomUUID()
        val workspace = authority.workspaceId?.let { WorkspaceClaim(it, requireNotNull(authority.role) { "a workspace has a role" }) }
        val token =
            parts.tokens.sign(
                SystemTokenClaims(
                    grantId = grantId,
                    clientId = authority.client.clientId,
                    subjectId = authority.subject.userId,
                    service = credential.type == SystemGrantType.CLIENT_CREDENTIALS,
                    audience = credential.audience,
                    scope = authority.scope.wire,
                    workspace = workspace,
                    issuedAt = credential.issuedAt,
                    expiresAt = credential.expiresAt,
                ),
            ) ?: unavailable("issuer_key_unavailable")
        parts.grants.insertGrant(row(credential, grantId, token.signingKeyId), credential.origins)
        parts.audit.log(
            GRANT_ISSUED,
            authority.subject.userId,
            null,
            null,
            null,
            mapOf(
                "client_id" to authority.client.clientId,
                "grant_id" to grantId,
                "grant_type" to credential.type.wire,
                "scope" to authority.scope.wire,
                "workspace_id" to authority.workspaceId,
            ),
        )
        return MintedSystemToken(grantId, token.value)
    }

    private fun row(
        credential: SystemCredential,
        grantId: UUID,
        signingKeyId: UUID,
    ): SystemGrantRow {
        val authority = credential.authority
        return SystemGrantRow(
            id = grantId,
            type = credential.type,
            familyId = credential.familyId,
            codeId = credential.codeId,
            clientId = authority.client.clientId,
            clientIncarnation = authority.client.incarnation,
            ownerUserId = authority.client.ownerUserId,
            ownerEpoch = authority.client.ownerEpoch,
            subjectUserId = authority.subject.userId,
            audience = credential.audience,
            scope = authority.scope.wire,
            workspaceId = authority.workspaceId,
            role = authority.role,
            admissionId = authority.admissionId,
            admissionRevision = authority.admissionRevision,
            entry = credential.entry,
            clientKid = credential.clientKid,
            signingKeyId = signingKeyId,
            pinsJson = SystemFlowPinsCodec.encode(credential.pins),
            authorizationEpoch = credential.authorizationEpoch,
            issuedAt = credential.issuedAt,
            expiresAt = credential.expiresAt,
            delegation = credential.delegation,
        )
    }

    companion object {
        const val GRANT_ISSUED = "auth.oauth_grant.issued"

        /** The fixed life of a resource token (dp-auth-spec §4); a parent that ends sooner shortens it. */
        val TOKEN_LIFE: Duration = Duration.ofMinutes(15)

        /** Token times are whole seconds, so the row and the claims always agree. */
        fun tokenStart(now: Instant): Instant = now.truncatedTo(ChronoUnit.SECONDS)

        /** The token's exclusive end under every limit, or a refusal when less than a second is left. */
        fun tokenEnd(
            issuedAt: Instant,
            actions: List<SystemActionPin>,
            denied: OauthError,
            vararg limits: Instant?,
        ): Instant {
            val end = earliestEnd(issuedAt.plus(TOKEN_LIFE), *limits, lastDeadline(actions)).truncatedTo(ChronoUnit.SECONDS)
            if (!end.isAfter(issuedAt)) refuse(denied, "authority_expired")
            return end
        }
    }
}

/** The originating action authorities of one sign-in (D13): one per live tuple, and an ended one never comes back. */
internal class SystemOrigins(
    private val parts: SystemOauthParts,
) {
    /** The authority of every action of [credentialActions] that is still live, with that action. */
    fun liveFor(
        entry: GrantEntryPin,
        authority: SystemMintAuthority,
        credentialActions: List<SystemActionPin>,
        now: Instant,
        signInEnd: Instant,
    ): List<Pair<SystemActionPin, OriginAuthorityRow>> =
        credentialActions
            .sortedWith(compareBy({ it.action }, { it.grantId }))
            .map { action ->
                val pins = SystemFlowPins(entry = null, admissionRevision = authority.admissionRevision, actions = listOf(action))
                val json = SystemFlowPinsCodec.encode(pins)
                val key =
                    OriginAuthorityKey(
                        signIn = entry.signIn,
                        clientId = authority.client.clientId,
                        entryId = entry.entryId,
                        workspaceId = requireNotNull(authority.workspaceId) { "an interactive grant has a workspace" },
                        action = action.action,
                        actionGrantId = action.grantId,
                        pinsJson = json,
                        pinsDigest = digest("${authority.admissionId}\u0000${authority.client.incarnation}\u0000$json"),
                    )
                action to parts.grants.authorityFor(key, now, earliestEnd(signInEnd, action.expiresAt, authority.expiresAt))
            }.filter { (_, origin) -> origin.live }

    private fun digest(value: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
}
