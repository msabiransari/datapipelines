package co.datapipelines.application.oauth

import co.datapipelines.application.business.AuditOutcome
import co.datapipelines.application.business.uuidOrNull
import co.datapipelines.auth.oauth.BusinessGrantDelegationPin
import co.datapipelines.auth.oauth.BusinessGrantSignInPin
import co.datapipelines.auth.oauth.BusinessGrantType
import co.datapipelines.auth.oauth.BusinessOauthGrantRow
import co.datapipelines.auth.oauth.BusinessSessionClaims
import co.datapipelines.auth.oauth.BusinessTokenClaims
import co.datapipelines.auth.oauth.OauthError
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** One Business credential to write: the authority it carries, what it stays pinned to and the flow it came through. */
@Suppress("LongParameterList") // one grant row, described whole
internal class BusinessCredential(
    val type: BusinessGrantType,
    val familyId: UUID,
    val authority: BusinessAuthority,
    val audience: String,
    val pins: BusinessFlowPins,
    val epochs: BusinessEpochs,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val correlationId: String,
    val codeId: UUID? = null,
    val clientKid: String? = null,
    val signIn: BusinessGrantSignInPin? = null,
    val delegation: BusinessGrantDelegationPin? = null,
    /** What the request behind a pickup asked for, for the audit record. */
    val requestDigest: String? = null,
) {
    /** The client that holds the token: the backend for what it exchanged, otherwise the application or service itself. */
    val issuedTo: UUID
        get() = delegation?.takeIf { type == BusinessGrantType.TOKEN_EXCHANGE }?.delegationClientId ?: authority.admission.clientId
}

/** A minted Business token; [toString] never prints it. */
internal class MintedBusinessToken(
    val grantId: UUID,
    val value: String,
    val scope: String,
    val issuedAt: Instant,
    val expiresAt: Instant,
) {
    val seconds: Long get() = Duration.between(issuedAt, expiresAt).seconds

    override fun toString(): String = "MintedBusinessToken(grant=$grantId)"
}

/**
 * The last part of every Business mint, inside its transaction: the token, its grant row and the audit record exist
 * together or not at all (#1239 §A.3). The caller stored the family and spent the code or assertion before it.
 */
internal class BusinessMint(
    private val parts: BusinessOauthParts,
) {
    private val mapper = ObjectMapper()

    fun write(credential: BusinessCredential): MintedBusinessToken {
        val grantId = UUID.randomUUID()
        val token = parts.tokens.sign(claims(credential, grantId)) ?: unavailable("issuer_key_unavailable")
        parts.grants.insertGrant(row(credential, grantId, token.signingKeyId))
        audit(credential, grantId)
        return MintedBusinessToken(grantId, token.value, credential.authority.scope.kind.wire, credential.issuedAt, credential.expiresAt)
    }

    private fun claims(
        credential: BusinessCredential,
        grantId: UUID,
    ): BusinessTokenClaims {
        val authority = credential.authority
        return BusinessTokenClaims(
            grantId = grantId,
            clientId = credential.issuedTo,
            subjectId = authority.grant.principal.id,
            audience = credential.audience,
            role = authority.roleCode,
            tenantId = authority.scope.tenantId,
            session = credential.signIn?.let { BusinessSessionClaims(it.sid, it.sessionRevision, it.contextRevision, null) },
            issuedAt = credential.issuedAt,
            expiresAt = credential.expiresAt,
        )
    }

    private fun row(
        credential: BusinessCredential,
        grantId: UUID,
        signingKeyId: UUID,
    ): BusinessOauthGrantRow {
        val pinned = credential.authority.pins
        return BusinessOauthGrantRow(
            id = grantId,
            type = credential.type,
            familyId = credential.familyId,
            codeId = credential.codeId,
            clientId = credential.authority.admission.clientId,
            clientRevision = pinned.clientRevision,
            subjectPrincipalId = credential.authority.grant.principal.id,
            actorPrincipalId = null,
            audience = credential.audience,
            tenantId = credential.authority.scope.tenantId,
            roleCode = credential.authority.roleCode,
            assignmentId = pinned.assignmentId,
            assignmentRevision = pinned.assignmentRevision,
            signIn = credential.signIn,
            delegation = credential.delegation,
            clientKid = credential.clientKid,
            signingKeyId = signingKeyId,
            pinsJson = BusinessFlowPinsCodec.encode(credential.pins),
            authorizationEpoch = credential.epochs.authorization,
            restoreEpoch = credential.epochs.restore,
            issuedAt = credential.issuedAt,
            expiresAt = credential.expiresAt,
        )
    }

    private fun audit(
        credential: BusinessCredential,
        grantId: UUID,
    ) {
        val authority = credential.authority
        val details =
            mapper
                .createObjectNode()
                .put("client_id", credential.issuedTo.toString())
                .put("grant_id", grantId.toString())
                .put("grant_type", credential.type.wire)
                .put(
                    "assignment_id",
                    authority.grant.assignment.id
                        .toString(),
                )
        credential.pins.delegation?.let {
            details
                .put("authorization_id", it.authorizationId.toString())
                .put("delegation_client_id", it.delegationClientId.toString())
                .put("generation", it.generation)
        }
        credential.requestDigest?.let { details.put("request_digest", it) }
        parts.installation.appendAuditEvent(
            correlationId = uuidOrNull(credential.correlationId) ?: grantId,
            action = GRANT_ISSUED,
            scope = authority.scope.kind.wire,
            outcome = AuditOutcome.ALLOWED.name,
            reasonCode = credential.type.wire,
            callerId =
                authority.grant.principal.id
                    .toString(),
            subjectPrincipalId = authority.grant.principal.id,
            tenantId = authority.scope.tenantId,
            detailsJson = details.toString(),
        )
    }

    companion object {
        const val GRANT_ISSUED = "business.oauth_grant.issued"

        /** The token's exclusive end under every limit, or a refusal when less than a second is left. */
        fun tokenEnd(
            issuedAt: Instant,
            denied: OauthError,
            vararg limits: Instant?,
        ): Instant {
            val end = earliestEnd(issuedAt.plus(SystemMint.TOKEN_LIFE), *limits).truncatedTo(ChronoUnit.SECONDS)
            if (!end.isAfter(issuedAt)) refuse(denied, "authority_expired")
            return end
        }
    }
}
