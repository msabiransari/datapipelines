package co.datapipelines.application.oauth

import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.business.uuidOrNull
import co.datapipelines.auth.oauth.BusinessOauthGrantRepository
import co.datapipelines.auth.oauth.StoredBusinessGrant
import co.datapipelines.authorization.BusinessOperationUse
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.OauthGrantReference
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.VerifiedBusinessGrant
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.contextFor
import co.datapipelines.authorization.fencesFor
import java.util.UUID

/**
 * The live authority of Business writes (#1239 §A.4), over the one #1292 delivered in [ordinary]. A write that names an OAuth
 * grant is judged by that grant's whole lineage, whose selected assignment and session are read as [ordinary] reads them; the
 * assignment comes from the stored grant and never from the write. A write without one stays [ordinary]'s, except that
 * a result an OAuth grant admitted is told only to an OAuth grant.
 *
 * [parts] must use the metadata connection of the admission store, or its locks would protect another transaction.
 */
internal class BusinessOauthWriteAuthority(
    private val parts: BusinessOauthParts,
    private val ordinary: LiveWriteAuthority,
    private val origins: OauthWriteOrigins,
) : LiveWriteAuthority {
    private val judge = BusinessGrantJudge(parts)

    /** It holds the installation row first, as every Business admission does, so no Business command can pass in between. */
    override fun requireCurrent(
        command: WriteAdmissionCommand,
        lockedEpochs: Map<Digest32, Long>,
    ): LiveAuthorityVerdict {
        val authority = command.authority
        val reference = authority.oauthGrant ?: return ordinary.requireCurrent(command, lockedEpochs)
        return parts.transactions.verdict {
            parts.holdInstallation()
            LiveAuthorityVerdict.Current(judged(authority, reference, GrantBasis.PRESENTED).grant.fencesFor(authority))
        }
    }

    /**
     * What decision [decisionId] did may be told only while BOTH hold: the grant that admitted it and the grant presented
     * now, for the same person, backend, scope, operation, resource and session context.
     */
    override fun requireDisclosureAllowed(
        authority: WriteAuthorityContext,
        decisionId: UUID,
    ): LiveAuthorityVerdict {
        val reference = authority.oauthGrant
        if (reference == null) {
            val foreign = parts.transactions.verdict { ownedByOauth(decisionId) }
            return if (foreign == NOT_OURS) ordinary.requireDisclosureAllowed(authority, decisionId) else foreign
        }
        return parts.transactions.verdict {
            parts.holdInstallation()
            val presented = judged(authority, reference, GrantBasis.PRESENTED)
            val origin = origins.requireOriginal(authority, decisionId, DENIED)
            val original = judged(authority, OauthGrantReference(RegistrySide.BUSINESS, origin.grantId), GrantBasis.ORIGINAL)
            origins.requireUnchanged(origin, pinsDigest(original.stored), original.grant.fencesFor(origin.admitted.authority), DENIED)
            LiveAuthorityVerdict.Current(presented.grant.fencesFor(authority))
        }
    }

    override fun invalidateOnClose(
        transitionId: UUID,
        advancedEpochs: Map<Digest32, Long>,
    ) = ordinary.invalidateOnClose(transitionId, advancedEpochs)

    private fun ownedByOauth(decisionId: UUID): LiveAuthorityVerdict =
        if (origins.has(decisionId)) LiveAuthorityVerdict.Denied("oauth_grant_missing") else NOT_OURS

    private class Judged(
        val stored: StoredBusinessGrant,
        val grant: VerifiedBusinessGrant,
    )

    private fun judged(
        authority: WriteAuthorityContext,
        reference: OauthGrantReference,
        basis: GrantBasis,
    ): Judged {
        if (reference.side != RegistrySide.BUSINESS) refuse(DENIED, "wrong_side_grant")
        val use = useOf(authority) ?: refuse(DENIED, "invalid_resource_workspace")
        val stored = parts.grants.find(reference.grantId) ?: refuse(DENIED, "grant_missing")
        val verified = parts.open { operation -> judge.judge(operation, stored, basis) }
        val expected = verified.contextFor(use) ?: refuse(DENIED, "operation_outside_grant")
        if (expected.copy(oauthGrant = null) != authority.copy(oauthGrant = null)) refuse(DENIED, "context_mismatch")
        return Judged(stored, verified)
    }

    private fun useOf(authority: WriteAuthorityContext): BusinessOperationUse? =
        uuidOrNull(authority.resourceWorkspaceId)?.let { workspace ->
            BusinessOperationUse(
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
        private val DENIED = BusinessGrantJudge.DEAD
        private val NOT_OURS = LiveAuthorityVerdict.Denied("not_an_oauth_write")

        fun pinsDigest(stored: StoredBusinessGrant): ByteArray =
            OauthWriteOrigins.pinsDigest(stored.row.id, stored.revision, stored.row.pinsJson)
    }
}

/** Records, in the admission's own transaction, which Business grant admitted a write; another caller's write has none. */
internal class BusinessWriteProvenanceHook(
    private val grants: BusinessOauthGrantRepository,
    private val origins: OauthWriteOrigins,
) : WriteAdmissionHook {
    override fun onAdmitted(record: WriteAdmissionRecord) {
        val reference = record.authority.oauthGrant?.takeIf { it.side == RegistrySide.BUSINESS } ?: return
        val stored = checkNotNull(grants.find(reference.grantId)) { "an admitted grant is stored" }
        origins.record(record.decisionId, reference.grantId, BusinessOauthWriteAuthority.pinsDigest(stored))
    }
}
