package co.datapipelines.application.registry

import co.datapipelines.auth.business.BusinessClientEntryRow
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.auth.business.BusinessReductionTarget
import org.springframework.dao.DataAccessException
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/**
 * The private Business entry writer for #1298's R5 host adapter (#1338). It accepts only an R5 intent its
 * [R5HostVerifier] accepts, runs only inside the caller's open transaction under the caller's installation lock, and
 * applies the same locked trust and local checks as a management bind. A first use binds only a pristine installation;
 * a repair only one with history, into a fresh application or the one the reviewed replacement names, never into an old
 * application by default.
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
                is VerifiedEntryIntent.Repair -> if (pristine) "repair_requires_history" else parentRefusal(installationId, intent)
                is VerifiedEntryIntent.Management -> MANAGEMENT_INTENT
            }
        if (reason != null) return EntryBindOutcome.Refused(HTTP_CONFLICT, reason)
        val appKey = (intent as? VerifiedEntryIntent.Repair)?.retainAppKey ?: intent.values.clientId
        return when (val bound = plans.bindDirect(installationId, intent.values.clientId, commandOf(intent.values), appKey)) {
            is BusinessEntryPlans.Checked.Refused -> bound.plan.rejection.let { EntryBindOutcome.Refused(it.status, it.reason) }
            is BusinessEntryPlans.Checked.Ok -> EntryBindOutcome.Bound(receiptOf(installationId, bound.value))
        }
    }

    /**
     * A repair reuses an application only when the reviewed replacement names it, whichever client founded it. The key of
     * an application is its founding client's UUID, so a client that already founded one can never found a fresh one: with
     * no key named it is refused, and the host names the old application or registers a new client.
     */
    private fun parentRefusal(
        installationId: UUID,
        intent: VerifiedEntryIntent.Repair,
    ): String? {
        val retained = intent.retainAppKey
        val parent = entries.findApplicationForUpdate(installationId, retained ?: intent.values.clientId)
        return when {
            retained == null && parent != null -> REPAIR_APPLICATION_EXISTS
            retained != null && parent == null -> ENTRY_PARENT_MISSING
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
        const val REPAIR_APPLICATION_EXISTS = "repair_application_exists"
        const val ENTRY_PARENT_MISSING = "entry_parent_missing"
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_CONFLICT = 409
        private const val HTTP_UNAVAILABLE = 503
    }
}

/**
 * Reads the recorded closure of one ended Business entry (#1338 for #1298): the receipt that pinned exactly that end,
 * its transition, the fence epochs it closed and the admitted decisions it named. Settled only once the transition is.
 */
internal class JdbcEntryClosure(
    private val entries: BusinessEntryRepository,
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
        val pin = BusinessReductionPin(BusinessReductionTarget.CLIENT_ENTRY, entry.entryId, entry.status, entry.entryRevision)
        val row = entries.findEndClosure(pin.resultRef) ?: return ClosureEvidence.Unavailable(CLOSURE_NOT_RECORDED)
        return ClosureEvidence.Recorded(
            entryId = entry.entryId,
            endedRevision = entry.entryRevision,
            transitionId = row.transitionId,
            settled = row.transitionState in SETTLED_STATES,
            closedFenceEpochs = row.closedFenceEpochs,
            affectedDecisionIds = row.affectedDecisionIds,
        )
    }

    companion object {
        const val NOT_ENDED = "entry_not_ended"
        const val CLOSURE_NOT_RECORDED = "closure_not_recorded"
        private val SETTLED_STATES = setOf("completed")
    }
}
