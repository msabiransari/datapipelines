package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.PromotionSendRecord
import co.datapipelines.typesystem.DatapipelinesException
import java.util.UUID

/**
 * Resolves the ONE step a send left unanswered (#1291 A3, R3-D1): the original receipt first, then a resend of the same
 * bytes when every prerequisite still holds, else the locked settlement.
 *
 * The original request may still be in flight while any of this runs, so nothing here ends a step without the target's own
 * word: only a verified receipt or a verified `stopped` marker moves the row off this step. A resend that could not connect
 * keeps the intent `send`; a refused one says nothing about the original — a busy refusal may be that very request holding
 * the lock — so the intent becomes `settle` BEFORE the next network call, and from then on only the settlement is retried.
 */
internal class PromotionPendingStep(
    private val client: PromotionTargetClient,
    private val pushStep: (PromotionWire.PushStep, ByteArray) -> PromotionTargetClient.Pushed,
    private val rechecks: PromotionSendRechecks,
    private val progress: PromotionSendProgress,
) {
    sealed interface PendingResult {
        data class Applied(
            val record: PromotionSendRecord,
            val receipt: PromotionWire.StepReceipt,
        ) : PendingResult

        data class Halted(
            val state: String,
            val outcome: PromotionStepOutcome,
        ) : PendingResult
    }

    @Suppress("LongParameterList")
    fun resolve(
        workspaceId: UUID,
        workspaceName: String,
        record: PromotionSendRecord,
        savedPush: PromotionSendState.StoredPush,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
        admission: PromotionSendAdmission?,
    ): PendingResult =
        if (record.pendingIntent == PromotionSendRecord.INTENT_SETTLE) {
            settleStep(workspaceId, record, savedPush, allReceipts, totalSteps)
        } else {
            reconcileUncertainSend(workspaceId, workspaceName, record, savedPush, allReceipts, totalSteps, admission)
        }

    /**
     * A page or shape step is sent again only as [admission] allows. Its refusal leaves here before any write, so the record
     * keeps the pending send of the unanswered push exactly as it was (#1349 D-2).
     */
    @Suppress("LongParameterList")
    private fun reconcileUncertainSend(
        workspaceId: UUID,
        workspaceName: String,
        record: PromotionSendRecord,
        savedPush: PromotionSendState.StoredPush,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
        admission: PromotionSendAdmission?,
    ): PendingResult {
        val lookup =
            try {
                client.inventoryLookup(workspaceName, record.operationId.toString(), savedPush.stepId)
            } catch (
                @Suppress("SwallowedException") e: DatapipelinesException,
            ) {
                return PendingResult.Halted(
                    PromotionRun.STATE_UNKNOWN,
                    PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER),
                )
            }
        val foundReceipt = lookup.receipt
        if (foundReceipt != null && !foundReceipt.isNull) {
            return acceptFoundReceipt(workspaceId, workspaceName, record, savedPush, foundReceipt, allReceipts, totalSteps)
        }
        val fenced = admission?.takeIf { PromotionSendFence.covers(savedPush) }
        fenced?.admit()
        val drift =
            rechecks.recheckStepPrerequisites(
                workspaceId,
                workspaceName,
                lookup.toInventory(),
                listOf(savedPush),
                allReceipts.values,
            ) ?: fenced?.handOver { rechecks.savedDrift(workspaceId, savedPush) }
        if (drift == null) {
            return resubmitUnansweredStep(workspaceId, workspaceName, record, savedPush, allReceipts, totalSteps)
        }
        return settleFrom(workspaceId, record, savedPush, allReceipts, totalSteps)
    }

    /** Persists the intent `settle` first, so a lost settlement answer is retried as a settlement and never as a push. */
    private fun settleFrom(
        workspaceId: UUID,
        record: PromotionSendRecord,
        savedPush: PromotionSendState.StoredPush,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
    ): PendingResult {
        val marked =
            progress.update(
                workspaceId = workspaceId,
                record = record,
                nextStep = record.nextStep,
                pendingStep = savedPush.stepId,
                pendingIntent = PromotionSendRecord.INTENT_SETTLE,
                status = PromotionSendRecord.STATUS_UNKNOWN,
                receipts = allReceipts,
            )
        return settleStep(workspaceId, marked, savedPush, allReceipts, totalSteps)
    }

    private fun acceptFoundReceipt(
        workspaceId: UUID,
        workspaceName: String,
        record: PromotionSendRecord,
        savedPush: PromotionSendState.StoredPush,
        foundReceipt: com.fasterxml.jackson.databind.JsonNode,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
    ): PendingResult {
        if (!PromotionAnswerRule.acceptsReceipt(savedPush.step, foundReceipt)) {
            return PendingResult.Halted(
                PromotionRun.STATE_UNKNOWN,
                PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.UNREADABLE_ANSWER),
            )
        }
        val receipt = PromotionWireParser.EXACT_STRICT_MAPPER.treeToValue(foundReceipt, PromotionWire.StepReceipt::class.java)
        progress.logLakeWarnings(receipt.lakeWarnings, workspaceName)
        val updated = progress.committed(workspaceId, record, savedPush.stepId, receipt, allReceipts, totalSteps)
        return PendingResult.Applied(updated, receipt)
    }

    private fun resubmitUnansweredStep(
        workspaceId: UUID,
        workspaceName: String,
        record: PromotionSendRecord,
        savedPush: PromotionSendState.StoredPush,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
    ): PendingResult =
        when (val pushed = pushStep(savedPush.step, savedPush.rawBytes)) {
            is PromotionTargetClient.Pushed.Applied -> {
                progress.logLakeWarnings(pushed.receipt.lakeWarnings, workspaceName)
                val updated = progress.committed(workspaceId, record, savedPush.stepId, pushed.receipt, allReceipts, totalSteps)
                PendingResult.Applied(updated, pushed.receipt)
            }

            is PromotionTargetClient.Pushed.Unknown -> {
                PendingResult.Halted(PromotionRun.STATE_UNKNOWN, pushed)
            }

            is PromotionTargetClient.Pushed.Unreachable -> {
                progress.update(
                    workspaceId = workspaceId,
                    record = record,
                    nextStep = record.nextStep,
                    pendingStep = savedPush.stepId,
                    pendingIntent = PromotionSendRecord.INTENT_SEND,
                    status = PromotionSendRecord.STATUS_UNKNOWN,
                    receipts = allReceipts,
                )
                PendingResult.Halted(PromotionRun.STATE_UNKNOWN, pushed)
            }

            is PromotionTargetClient.Pushed.Refused -> {
                settleFrom(workspaceId, record, savedPush, allReceipts, totalSteps)
            }
        }

    private fun settleStep(
        workspaceId: UUID,
        record: PromotionSendRecord,
        savedPush: PromotionSendState.StoredPush,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
    ): PendingResult {
        val req = PromotionSendState.reconcileRequestOf(savedPush.step)
        return when (val outcome = client.reconcile(req, savedPush.step)) {
            is PromotionTargetClient.Reconciled.WinningReceipt -> {
                val updated = progress.committed(workspaceId, record, savedPush.stepId, outcome.receipt, allReceipts, totalSteps)
                PendingResult.Applied(updated, outcome.receipt)
            }

            is PromotionTargetClient.Reconciled.Stopped -> {
                progress.update(
                    workspaceId = workspaceId,
                    record = record,
                    nextStep = record.nextStep,
                    pendingStep = null,
                    pendingIntent = null,
                    status = PromotionSendRecord.STATUS_STOPPED,
                    receipts = allReceipts,
                )
                PendingResult.Halted(
                    PromotionRun.STATE_STOPPED,
                    PromotionStepOutcome.SettledStopped("Settled as stopped on target at step ${savedPush.stepId}."),
                )
            }

            is PromotionTargetClient.Reconciled.Refused -> {
                PendingResult.Halted(
                    PromotionRun.STATE_UNKNOWN,
                    PromotionTargetClient.Pushed.Refused(outcome.code, outcome.message, outcome.details, outcome.status, 0),
                )
            }

            is PromotionTargetClient.Reconciled.Unreachable -> {
                PendingResult.Halted(PromotionRun.STATE_UNKNOWN, PromotionTargetClient.Pushed.Unreachable(outcome.reason))
            }

            is PromotionTargetClient.Reconciled.Unknown -> {
                PendingResult.Halted(PromotionRun.STATE_UNKNOWN, PromotionTargetClient.Pushed.Unknown(outcome.reason))
            }
        }
    }
}
