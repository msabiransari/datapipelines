package co.datapipelines.application.registry

import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.NS
import co.datapipelines.auth.business.BusinessClientEntryRow
import co.datapipelines.auth.business.BusinessEntryClosureRow
import co.datapipelines.auth.business.BusinessEntryEndKey
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.WriteFenceTargets
import org.springframework.dao.DataAccessException
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/**
 * The private Business entry writer for #1298's R5 host adapter (#1338). It accepts only an R5 intent its
 * [R5HostVerifier] accepts, runs only inside the caller's open transaction under the caller's installation lock, and
 * applies the same locked trust and local checks as a management bind. A first use binds only a pristine installation;
 * a repair only one with history, and only for a client nothing has used yet, into a fresh application or the one the
 * reviewed replacement names, never into an old application by default.
 *
 * A management intent is refused here: management binds run through the registry command, which owns their receipt,
 * audit and replay.
 */
internal class JdbcEntryWriter(
    private val entries: BusinessEntryRepository,
    private val plans: BusinessEntryPlans,
    private val verifier: R5HostVerifier = R5HostVerifier.FAIL_CLOSED,
) : EntryWriter {
    override fun bind(intent: VerifiedEntryIntent): EntryBindOutcome =
        try {
            refusalOf(intent) ?: write(intent)
        } catch (_: DataAccessException) {
            EntryBindOutcome.Refused(HTTP_UNAVAILABLE, PRIMARY_UNAVAILABLE)
        }

    private fun refusalOf(intent: VerifiedEntryIntent): EntryBindOutcome.Refused? {
        val values = intent.values
        val reason =
            when {
                intent is VerifiedEntryIntent.Management -> MANAGEMENT_INTENT
                !TransactionSynchronizationManager.isActualTransactionActive() -> TRANSACTION_REQUIRED
                values.siblingEntryId != null || values.expectedSiblingRevision != null -> "r5_sibling_forbidden"
                values.fixedTenantId != null -> "r5_fixed_tenant_forbidden"
                !verifier.verify(intent) -> R5_NOT_VERIFIED
                else -> null
            }
        return reason?.let { EntryBindOutcome.Refused(if (it == TRANSACTION_REQUIRED) HTTP_CONFLICT else HTTP_FORBIDDEN, it) }
    }

    private fun write(intent: VerifiedEntryIntent): EntryBindOutcome {
        val installationId = entries.currentInstallationId() ?: return EntryBindOutcome.Refused(HTTP_UNAVAILABLE, "business_disabled")
        val pristine = entries.isPristine(installationId)
        val reason =
            when (intent) {
                is VerifiedEntryIntent.FirstUse -> if (pristine) null else "installation_not_pristine"
                is VerifiedEntryIntent.Repair -> if (pristine) "repair_requires_history" else null
                is VerifiedEntryIntent.Management -> MANAGEMENT_INTENT
            }
        if (reason != null) return EntryBindOutcome.Refused(HTTP_CONFLICT, reason)
        val values = intent.values
        val appKey = (intent as? VerifiedEntryIntent.Repair)?.retainAppKey ?: values.clientId
        val bound =
            plans.bindDirect(installationId, values.clientId, commandOf(values), appKey) {
                (intent as? VerifiedEntryIntent.Repair)?.let { repairRefusal(installationId, it) }
            }
        return when (bound) {
            is BusinessEntryPlans.Checked.Refused -> bound.plan.rejection.let { EntryBindOutcome.Refused(it.status, it.reason) }
            is BusinessEntryPlans.Checked.Ok -> EntryBindOutcome.Bound(receiptOf(installationId, bound.value))
        }
    }

    /**
     * A repair binds only a newly registered client, whichever application it goes into: a client with any entry,
     * admission or application of its own would keep what those already grant. It reuses an application only when the
     * reviewed replacement names one that exists. Runs under the client row lock, before the client's own checks.
     */
    private fun repairRefusal(
        installationId: UUID,
        intent: VerifiedEntryIntent.Repair,
    ): String? {
        val retained = intent.retainAppKey
        return when {
            !entries.isClientUnused(intent.values.clientId) -> REPAIR_CLIENT_NOT_FRESH
            retained != null && entries.findApplicationForUpdate(installationId, retained) == null -> ENTRY_PARENT_MISSING
            else -> null
        }
    }

    private fun receiptOf(
        installationId: UUID,
        view: ClientEntryView,
    ): EntryReceipt {
        val row = requireNotNull(entries.findEntry(view.entryId)) { "The entry this transaction wrote is readable in it" }
        return EntryReceipt(
            entryId = row.entryId,
            entryRevision = row.entryRevision,
            installationId = installationId,
            appKey = row.appKey,
            clientId = row.clientId,
            clientRevision = row.clientRevision,
            approvalId = row.approvalId,
            approvalRevision = row.approvalRevision,
            providerBindingId = row.providerBindingId,
            providerBindingRevision = row.providerBindingRevision,
            fixedTenantId = row.fixedTenantId,
        )
    }

    private fun commandOf(values: EntryBindValues) =
        ClientEntryBindCommand(
            expectedClientRevision = values.expectedClientRevision,
            approvalId = values.approvalId,
            expectedApprovalRevision = values.expectedApprovalRevision,
            providerBindingId = values.providerBindingId,
            audience = values.audience,
            fixedTenantId = null,
            siblingEntryId = null,
            expectedSiblingRevision = null,
        )

    companion object {
        const val MANAGEMENT_INTENT = "management_intent_requires_registry_command"
        const val TRANSACTION_REQUIRED = "transaction_required"
        const val R5_NOT_VERIFIED = "r5_not_verified"
        const val PRIMARY_UNAVAILABLE = "primary_unavailable"
        const val REPAIR_CLIENT_NOT_FRESH = "repair_client_not_fresh"
        const val ENTRY_PARENT_MISSING = "entry_parent_missing"
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_CONFLICT = 409
        private const val HTTP_UNAVAILABLE = 503
    }
}

/**
 * Reads the recorded closure of one ended Business entry (#1338 for #1298). An end is proven only by all of its parts
 * together: exactly one receipt that stores this end, that receipt's own transition, and in it the entry's own write
 * fence, still closed at the epoch the transition recorded. It is settled once the receipt is applied and the transition
 * completed. A part that is missing, duplicate or contradicts another leaves the closure unproven, never unsettled.
 */
internal class JdbcEntryClosure(
    private val entries: BusinessEntryRepository,
    private val fenceKeyOf: (FenceTarget) -> ByteArray,
) : EntryClosure {
    override fun inspect(
        entryId: UUID,
        endedRevision: Long,
    ): ClosureEvidence =
        try {
            val entry = entries.findEntry(entryId)
            if (entry == null || entry.isActive || entry.entryRevision != endedRevision) {
                ClosureEvidence.NotEnded(NOT_ENDED)
            } else {
                recorded(entry)
            }
        } catch (_: DataAccessException) {
            ClosureEvidence.Unavailable(JdbcEntryWriter.PRIMARY_UNAVAILABLE)
        }

    private fun recorded(entry: BusinessClientEntryRow): ClosureEvidence {
        val row = entries.findEndClosure(endKeyOf(entry))?.takeIf(::isProven) ?: return ClosureEvidence.Unavailable(CLOSURE_UNPROVEN)
        return ClosureEvidence.Recorded(
            entryId = entry.entryId,
            endedRevision = entry.entryRevision,
            transitionId = row.transitionId,
            settled = row.receiptState == RECEIPT_APPLIED && row.transitionState == TRANSITION_COMPLETED,
            closedFenceEpochs = row.closedFenceEpochs,
            affectedDecisionIds = row.affectedDecisionIds,
        )
    }

    private fun isProven(row: BusinessEntryClosureRow): Boolean =
        row.receiptCount == 1L && row.matchesEnd && row.entryFenceClosed &&
            row.receiptState in LIVE_RECEIPTS && row.transitionState in LIVE_TRANSITIONS

    private fun endKeyOf(entry: BusinessClientEntryRow): BusinessEntryEndKey {
        val pin = BusinessReductionPin(BusinessReductionTarget.CLIENT_ENTRY, entry.entryId, entry.status, entry.entryRevision)
        val authority = ClosureScope.Authority.entryBinding(NS, entry.entryId).closed()
        return BusinessEntryEndKey(
            commandKind = BusinessEntryPlans.KIND_ENTRY_END,
            resultRef = pin.resultRef,
            resultRevision = entry.entryRevision,
            authorityNamespace = authority.namespace,
            authorityKind = authority.kind.wire,
            authorityId = authority.id,
            fenceKey = fenceKeyOf(WriteFenceTargets.entryBinding(NS, entry.entryId.toString())),
        )
    }

    companion object {
        const val NOT_ENDED = "entry_not_ended"
        const val CLOSURE_UNPROVEN = "closure_unproven"
        private const val RECEIPT_APPLIED = "APPLIED"
        private const val TRANSITION_COMPLETED = "completed"
        private val LIVE_RECEIPTS = setOf(RECEIPT_APPLIED, "PENDING")
        private val LIVE_TRANSITIONS = setOf(TRANSITION_COMPLETED, "pending")
    }
}
