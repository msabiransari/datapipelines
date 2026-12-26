package co.datapipelines.application.oauth

import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.business.uuidOrNull
import co.datapipelines.auth.oauth.StoredSystemGrant
import co.datapipelines.auth.oauth.SystemGrantRepository
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.OauthGrantReference
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SystemOperation
import co.datapipelines.authorization.SystemWriteTarget
import co.datapipelines.authorization.SystemWriteTargetResolver
import co.datapipelines.authorization.VerifiedSystemGrant
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAuthorityContext
import java.util.UUID

/**
 * The live authority of a write under a System OAuth grant (#1239 §A.4), asked inside the admission's own transaction and
 * again before each disclosure. It trusts nothing the write says about itself: the grant is read again, the context is
 * built again from it and must be the same, and the target comes from the serving registry.
 *
 * [parts] must use the metadata connection of the admission store, or its locks would protect another transaction.
 */
internal class SystemLiveWriteAuthority(
    private val parts: SystemOauthParts,
    private val targets: SystemWriteTargetResolver,
    private val origins: OauthWriteOrigins,
) : LiveWriteAuthority {
    private val judge = SystemGrantJudge(parts)

    override fun requireCurrent(
        command: WriteAdmissionCommand,
        lockedEpochs: Map<Digest32, Long>,
    ): LiveAuthorityVerdict =
        parts.transactions.verdict {
            parts.approvals.holdSystemRegistry()
            val authority = command.authority
            val presented = judged(authority, requireReference(authority), GrantBasis.PRESENTED)
            LiveAuthorityVerdict.Current(presented.grant.fencesFor(authority))
        }

    /**
     * What decision [decisionId] did may be told only while BOTH hold: the grant that admitted it and the grant presented
     * now, for the same subject, scope, operation, resource and session. A new token never stands in for a revoked one.
     */
    override fun requireDisclosureAllowed(
        authority: WriteAuthorityContext,
        decisionId: UUID,
    ): LiveAuthorityVerdict =
        parts.transactions.verdict {
            val presented = judged(authority, requireReference(authority), GrantBasis.PRESENTED)
            val origin = origins.requireOriginal(authority, decisionId, DENIED)
            val original = judged(authority, OauthGrantReference(RegistrySide.SYSTEM, origin.grantId), GrantBasis.ORIGINAL)
            origins.requireUnchanged(origin, pinsDigest(original.stored), original.grant.fencesFor(origin.admitted.authority), DENIED)
            LiveAuthorityVerdict.Current(presented.grant.fencesFor(authority))
        }

    private class Judged(
        val stored: StoredSystemGrant,
        val grant: VerifiedSystemGrant,
    )

    private fun requireReference(authority: WriteAuthorityContext): OauthGrantReference =
        authority.oauthGrant?.takeIf { it.side == RegistrySide.SYSTEM } ?: refuse(DENIED, "oauth_grant_missing")

    private fun judged(
        authority: WriteAuthorityContext,
        reference: OauthGrantReference,
        basis: GrantBasis,
    ): Judged {
        val operation = operationOf(authority) ?: refuse(DENIED, "invalid_resource_workspace")
        val target = targets.resolve(operation.operationId, operation.version, operation.resourceId, operation.resourceVersion)
        if (target != SystemWriteTarget(operation.resourceWorkspaceId, operation.datasourceId)) refuse(DENIED, "target_mismatch")
        val stored = parts.grants.find(reference.grantId) ?: refuse(DENIED, "grant_missing")
        val active = parts.activation ?: unavailable(SystemOauthParts.INACTIVE)
        val verified = judge.judge(active, active.requireOpen(), GrantUse(stored, operation.target, operation.action, basis))
        val expected = verified.contextFor(operation) ?: refuse(DENIED, "operation_outside_grant")
        if (expected.copy(oauthGrant = null) != authority.copy(oauthGrant = null)) refuse(DENIED, "context_mismatch")
        return Judged(stored, verified)
    }

    private fun operationOf(authority: WriteAuthorityContext): SystemOperation? =
        uuidOrNull(authority.resourceWorkspaceId)?.let { workspace ->
            SystemOperation(
                operationId = authority.operationId,
                version = authority.version,
                action = authority.action,
                resourceId = authority.resourceId,
                resourceVersion = authority.resourceVersion,
                channel = authority.channel,
                resourceWorkspaceId = workspace,
                datasourceId = authority.datasourceId,
                policyId = authority.policyId,
                policyVersion = authority.policyVersion,
            )
        }

    companion object {
        private val DENIED = SystemGrantJudge.UNCOVERED

        fun pinsDigest(stored: StoredSystemGrant): ByteArray =
            OauthWriteOrigins.pinsDigest(stored.row.id, stored.revision, stored.row.pinsJson)
    }
}

/** Records, in the admission's own transaction, which System grant admitted a write; another caller's write has none. */
internal class SystemWriteProvenanceHook(
    private val grants: SystemGrantRepository,
    private val origins: OauthWriteOrigins,
) : WriteAdmissionHook {
    override fun onAdmitted(record: WriteAdmissionRecord) {
        val reference = record.authority.oauthGrant?.takeIf { it.side == RegistrySide.SYSTEM } ?: return
        val stored = checkNotNull(grants.find(reference.grantId)) { "an admitted grant is stored" }
        origins.record(record.decisionId, reference.grantId, SystemLiveWriteAuthority.pinsDigest(stored))
    }
}
