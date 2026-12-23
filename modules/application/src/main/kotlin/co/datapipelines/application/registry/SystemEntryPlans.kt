package co.datapipelines.application.registry

import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.auth.AuthEntryApprovalDraft
import co.datapipelines.auth.AuthEntryApprovalRow
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.WriteFenceTargets
import java.util.UUID

/**
 * The System trust writer of exact entry approvals (#1338, implementation §2.4). Only a live super admin with management
 * MFA reaches these plans, under the registry singleton lock; neither a Business write, a key nor a setup operator can.
 *
 * An approval references the provider's current trust revision and never changes the provider row, so approving one pair
 * never advances the issuer's trust revision or invalidates a sibling approval. A withdrawal closes exactly the shared
 * fence of that approval; every lineage that entered through it closes, and a sibling approval keeps working. Nothing
 * here reads the Business schema, whichever side the approval serves.
 */
internal class SystemEntryPlans(
    private val providers: AuthProviderRepository,
    private val entries: AuthEntryRepository,
    private val authority: AuthorityTransitionRuntime,
) {
    /** Input checks made before any lock; null when the command may be planned. */
    fun approveInputRefusal(cmd: EntryApproveCommand): RegistryCommandOutcome.Rejected? {
        val kind = EntryKind.fromWireOrNull(cmd.kind)
        val reason =
            when {
                cmd.expectedProviderRevision < 1L -> "invalid_revision"
                cmd.side !in SIDES -> "invalid_side"
                kind == null -> "invalid_kind"
                else -> EntryInputRules.pairRefusal(kind, cmd.origin, cmd.redirect)
            }
        return reason?.let { SystemRegistryErrors.invalid(it, it) }
    }

    fun withdrawInputRefusal(cmd: EntryWithdrawCommand): RegistryCommandOutcome.Rejected? {
        val reason =
            when {
                cmd.expectedProviderRevision < 1L || cmd.expectedApprovalRevision < 1L -> "invalid_revision"
                else -> EntryInputRules.reasonRefusal(cmd.reason)
            }
        return reason?.let { SystemRegistryErrors.invalid(it, it) }
    }

    fun approve(
        providerId: UUID,
        cmd: EntryApproveCommand,
        actorUserId: UUID,
        locked: Boolean,
    ): RegistryPlan<EntryApprovalView> {
        val provider = provider(providerId, locked) ?: return notFound(SystemAuthProviderService.PROVIDER_NOT_FOUND)
        val refusal =
            when {
                provider.revision != cmd.expectedProviderRevision -> SystemProviderPlans.REVISION_MISMATCH

                !provider.isActive -> PROVIDER_INACTIVE

                cmd.side == AuthEntryApprovalRow.SIDE_BUSINESS &&
                    provider.protocol != AuthProviderRow.PROTOCOL_OIDC -> PROVIDER_NOT_BUSINESS

                cmd.side == AuthEntryApprovalRow.SIDE_SYSTEM && !provider.systemEnabled -> PROVIDER_NOT_SYSTEM

                existing(provider, cmd) != null -> APPROVAL_EXISTS

                else -> null
            }
        if (refusal != null) return conflict(refusal)
        if (!locked) return RegistryPlan.Write(closure = null) { error("An approval is written only under the locks") }
        return RegistryPlan.Write(closure = null) {
            val row =
                entries.insertApproval(
                    AuthEntryApprovalDraft(
                        approvalId = UUID.randomUUID(),
                        side = cmd.side,
                        providerId = provider.id,
                        providerRevision = provider.trustRevision,
                        kind = cmd.kind,
                        origin = cmd.origin,
                        redirect = cmd.redirect,
                        actorUserId = actorUserId,
                    ),
                )
            written(row, provider.trustRevision)
        }
    }

    fun withdraw(
        providerId: UUID,
        cmd: EntryWithdrawCommand,
        locked: Boolean,
    ): RegistryPlan<EntryApprovalView> {
        val provider = provider(providerId, locked) ?: return notFound(SystemAuthProviderService.PROVIDER_NOT_FOUND)
        val approval =
            entries.findApproval(cmd.approvalId, forUpdate = locked)?.takeIf { it.providerId == provider.id }
                ?: return notFound(APPROVAL_NOT_FOUND)
        val refusal =
            when {
                provider.revision != cmd.expectedProviderRevision -> SystemProviderPlans.REVISION_MISMATCH
                !approval.isActive -> APPROVAL_WITHDRAWN
                approval.approvalRevision != cmd.expectedApprovalRevision -> SystemProviderPlans.REVISION_MISMATCH
                else -> null
            }
        if (refusal != null) return conflict(refusal)
        val id = approval.approvalId.toString()
        val closure =
            RegistryClosure(ClosureScope.Authority.entryApproval(approval.approvalId), ResolvedTargetScope.SharedEntryApproval(id))
        return RegistryPlan.Write(closure) {
            val ended =
                requireNotNull(entries.withdrawApproval(approval.approvalId, approval.approvalRevision)) {
                    "The locked approval changed under its lock"
                }
            written(ended, provider.trustRevision)
        }
    }

    fun view(
        row: AuthEntryApprovalRow,
        currentTrustRevision: Long,
    ): EntryApprovalView =
        EntryApprovalView(
            approvalId = row.approvalId,
            side = row.side,
            kind = row.kind,
            origin = row.origin,
            redirect = row.redirect,
            providerRevision = row.providerRevision,
            approvalRevision = row.approvalRevision,
            state =
                when {
                    !row.isActive -> EntryStates.WITHDRAWN
                    row.providerRevision != currentTrustRevision -> EntryStates.SUPERSEDED
                    else -> EntryStates.ACTIVE
                },
        )

    /** Called with the provider locked for update. Settlement is read without locking F02 rows. */
    fun allWithdrawalsSettled(providerId: UUID): Boolean {
        val approvals = entries.providerApprovals(providerId)
        return approvals.none { it.isActive } &&
            approvals.all { approval ->
                val pin =
                    BusinessReductionPin(
                        BusinessReductionTarget.ENTRY_APPROVAL,
                        approval.approvalId,
                        approval.state,
                        approval.approvalRevision,
                    )
                val fenceKey = authority.fenceKey(WriteFenceTargets.entryApproval(approval.approvalId.toString()))
                entries.hasSettledWithdrawal(approval.approvalId, approval.approvalRevision, pin.resultRef, fenceKey.bytes())
            }
    }

    private fun existing(
        provider: AuthProviderRow,
        cmd: EntryApproveCommand,
    ): AuthEntryApprovalRow? = entries.findLiveApproval(cmd.side, provider.id, provider.trustRevision, cmd.kind, cmd.origin, cmd.redirect)

    private fun provider(
        id: UUID,
        locked: Boolean,
    ): AuthProviderRow? = if (locked) providers.findProviderByIdForShare(id) else providers.findProviderById(id)

    private fun written(
        row: AuthEntryApprovalRow,
        providerRevision: Long,
    ): RegistryWrite<EntryApprovalView> =
        RegistryWrite(
            view(row, providerRevision),
            BusinessReductionPin(BusinessReductionTarget.ENTRY_APPROVAL, row.approvalId, row.state, row.approvalRevision),
        )

    private fun notFound(reason: String) = RegistryPlan.Refuse(SystemRegistryErrors.notFound(reason))

    private fun conflict(reason: String) = RegistryPlan.Refuse(SystemRegistryErrors.conflict(reason, reason))

    companion object {
        val SIDES = setOf(AuthEntryApprovalRow.SIDE_SYSTEM, AuthEntryApprovalRow.SIDE_BUSINESS)
        const val APPROVAL_NOT_FOUND = "entry_approval_not_found"
        const val APPROVAL_EXISTS = "entry_approval_exists"
        const val APPROVAL_WITHDRAWN = "entry_approval_withdrawn"
        const val PROVIDER_INACTIVE = "provider_inactive"
        const val PROVIDER_NOT_BUSINESS = "provider_not_business_eligible"
        const val PROVIDER_NOT_SYSTEM = "provider_not_system_enabled"
    }
}
