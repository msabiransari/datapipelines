package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.PromotionSendRecord
import co.datapipelines.application.promotion.PromotionSendRepository
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Durable step execution, revision-guarded persistence, prerequisite rechecks, and A3 reconciliation
 * collaborator for [PromotionService].
 */
@Suppress("LongParameterList", "TooManyFunctions")
internal class PromotionSendExecutor(
    private val client: PromotionTargetClient,
    private val promotionProperties: PromotionProperties,
    private val deploymentName: String,
    private val payloads: PromotionStepPayloads,
    private val lakeReferences: PromotionLakeReferences?,
    private val lakeTablesQuestion: PromotionLakeTablesQuestion?,
    private val clock: Clock,
    private val runSteps: (
        PromotionPlan,
        String,
        Deadline,
        String,
        List<PromotionRun.AppliedStep>,
        Int,
        (Int, PlannedStep) -> PromotionStepOutcome,
    ) -> PromotionRun,
    private val pushStep: (PromotionWire.PushStep, ByteArray) -> PromotionTargetClient.Pushed,
    private val registry: PromotableFamilyRegistry?,
    private val sendRepository: PromotionSendRepository?,
    private val targetIdentity: () -> String,
) {
    private val log = LoggerFactory.getLogger(PromotionService::class.java)
    private val rechecks = PromotionSendRechecks(deploymentName, payloads, lakeReferences, lakeTablesQuestion, registry)

    internal sealed interface BuiltSteps {
        data class Ready(
            val pushes: List<PromotionSendState.StoredPush>,
        ) : BuiltSteps

        data class SourceFailure(
            val run: PromotionRun,
        ) : BuiltSteps
    }

    private sealed interface PendingResult {
        data class Applied(
            val record: PromotionSendRecord,
            val receipt: PromotionWire.StepReceipt,
        ) : PendingResult

        data class Halted(
            val state: String,
            val outcome: PromotionStepOutcome,
        ) : PendingResult
    }

    fun reconcileAndContinue(
        workspaceId: UUID,
        workspaceName: String,
        initial: PromotionSendRecord,
        plan: PromotionPlan,
        pushes: List<PromotionSendState.StoredPush>,
        retainedReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
    ): PromotionRun {
        var current = initial
        val applied =
            retainedReceipts.entries
                .sortedBy { it.key }
                .map { (stepId, receipt) -> PromotionRun.AppliedStep(stepId, plan.steps[stepId - 1], receipt, retained = true) }
                .toMutableList()
        val allReceipts = LinkedHashMap(retainedReceipts)
        val pendingStep = current.pendingStep
        if (pendingStep != null) {
            val pendingOutcome =
                resolvePendingStep(
                    workspaceId,
                    workspaceName,
                    current,
                    pushes[pendingStep - 1],
                    allReceipts,
                    plan.steps.size,
                )
            when (pendingOutcome) {
                is PendingResult.Applied -> {
                    current = pendingOutcome.record
                    applied += PromotionRun.AppliedStep(pendingStep, plan.steps[pendingStep - 1], pendingOutcome.receipt, retained = false)
                }

                is PendingResult.Halted -> {
                    return haltedRun(pendingOutcome.state, current, plan, applied, pendingStep, pendingOutcome.outcome)
                }
            }
        }
        if (current.nextStep > plan.steps.size) {
            return PromotionRun(
                PromotionRun.STATE_COMPLETED,
                current.operationId.toString(),
                plan,
                applied,
                null,
                emptyList(),
                current.planSha256,
            )
        }
        return continueAfterPending(workspaceId, workspaceName, current, plan, pushes, allReceipts, applied)
    }

    private fun resolvePendingStep(
        workspaceId: UUID,
        workspaceName: String,
        record: PromotionSendRecord,
        savedPush: PromotionSendState.StoredPush,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
    ): PendingResult =
        if (record.pendingIntent == PromotionSendRecord.INTENT_SETTLE) {
            settleStep(workspaceId, record, savedPush, allReceipts, totalSteps)
        } else {
            reconcileUncertainSend(workspaceId, workspaceName, record, savedPush, allReceipts, totalSteps)
        }

    private fun continueAfterPending(
        workspaceId: UUID,
        workspaceName: String,
        current: PromotionSendRecord,
        plan: PromotionPlan,
        pushes: List<PromotionSendState.StoredPush>,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        applied: List<PromotionRun.AppliedStep>,
    ): PromotionRun {
        val freshInventory = client.inventory(workspaceName)
        val drift = rechecks.recheckStepPrerequisites(workspaceId, workspaceName, freshInventory, pushes.drop(current.nextStep - 1))
        if (drift != null) {
            val failedStepId = current.nextStep
            updateSend(
                workspaceId = workspaceId,
                record = current,
                nextStep = failedStepId,
                pendingStep = null,
                pendingIntent = null,
                status = PromotionSendRecord.STATUS_STOPPED,
                receipts = allReceipts,
            )
            return haltedRun(PromotionRun.STATE_STOPPED, current, plan, applied, failedStepId, drift)
        }
        return executeFrom(
            workspaceId = workspaceId,
            workspaceName = workspaceName,
            operationId = current.operationId.toString(),
            planSha256 = current.planSha256,
            plan = plan,
            pushes = pushes,
            initialRecord = current,
            retainedReceipts = allReceipts,
            startStepIndex = current.nextStep - 1,
            alreadyApplied = applied,
        )
    }

    private fun haltedRun(
        state: String,
        record: PromotionSendRecord,
        plan: PromotionPlan,
        applied: List<PromotionRun.AppliedStep>,
        stepId: Int,
        outcome: PromotionStepOutcome,
    ): PromotionRun =
        PromotionRun(
            state = state,
            runId = record.operationId.toString(),
            plan = plan,
            applied = applied,
            stopped = PromotionRun.StoppedStep(stepId, plan.steps[stepId - 1], outcome),
            notAttempted = plan.steps.drop(stepId),
            planSha256 = record.planSha256,
        )

    private fun reconcileUncertainSend(
        workspaceId: UUID,
        workspaceName: String,
        record: PromotionSendRecord,
        savedPush: PromotionSendState.StoredPush,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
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
        val drift = rechecks.recheckStepPrerequisites(workspaceId, workspaceName, lookup.toInventory(), listOf(savedPush))
        if (drift == null) {
            return resubmitUnansweredStep(workspaceId, workspaceName, record, savedPush, allReceipts, totalSteps)
        }
        val markedSettle =
            updateSend(
                workspaceId = workspaceId,
                record = record,
                nextStep = record.nextStep,
                pendingStep = savedPush.stepId,
                pendingIntent = PromotionSendRecord.INTENT_SETTLE,
                status = PromotionSendRecord.STATUS_UNKNOWN,
                receipts = allReceipts,
            )
        return settleStep(workspaceId, markedSettle, savedPush, allReceipts, totalSteps)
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
        logLakeWarnings(receipt.lakeWarnings, workspaceName)
        val updated = recordCommittedStep(workspaceId, record, savedPush.stepId, receipt, allReceipts, totalSteps)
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
                logLakeWarnings(pushed.receipt.lakeWarnings, workspaceName)
                val updated = recordCommittedStep(workspaceId, record, savedPush.stepId, pushed.receipt, allReceipts, totalSteps)
                PendingResult.Applied(updated, pushed.receipt)
            }

            is PromotionTargetClient.Pushed.Unknown -> {
                PendingResult.Halted(PromotionRun.STATE_UNKNOWN, pushed)
            }

            else -> {
                updateSend(
                    workspaceId = workspaceId,
                    record = record,
                    nextStep = record.nextStep,
                    pendingStep = null,
                    pendingIntent = null,
                    status = PromotionSendRecord.STATUS_STOPPED,
                    receipts = allReceipts,
                )
                PendingResult.Halted(PromotionRun.STATE_STOPPED, pushed)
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
                val updated = recordCommittedStep(workspaceId, record, savedPush.stepId, outcome.receipt, allReceipts, totalSteps)
                PendingResult.Applied(updated, outcome.receipt)
            }

            is PromotionTargetClient.Reconciled.Stopped -> {
                updateSend(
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

    fun executeFrom(
        workspaceId: UUID,
        workspaceName: String,
        operationId: String,
        planSha256: String,
        plan: PromotionPlan,
        pushes: List<PromotionSendState.StoredPush>,
        initialRecord: PromotionSendRecord?,
        retainedReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        startStepIndex: Int,
        alreadyApplied: List<PromotionRun.AppliedStep> = emptyList(),
    ): PromotionRun {
        var currentRecord = initialRecord
        val allReceipts = LinkedHashMap(retainedReceipts)
        val budget = Deadline.after(Duration.ofSeconds(promotionProperties.runBudgetSeconds.toLong()), clock)
        val run =
            runSteps(plan, operationId, budget, planSha256, alreadyApplied, startStepIndex) { stepId, step ->
                val (nextRec, outcome) =
                    executeSingleStep(
                        workspaceId = workspaceId,
                        workspaceName = workspaceName,
                        stepId = stepId,
                        step = step,
                        savedPush = pushes[stepId - 1],
                        totalSteps = plan.steps.size,
                        currentRecord = currentRecord,
                        allReceipts = allReceipts,
                    )
                currentRecord = nextRec
                outcome
            }
        if (run.state == PromotionRun.STATE_PAUSED && currentRecord != null) {
            updateSend(
                workspaceId = workspaceId,
                record = currentRecord!!,
                nextStep = run.applied.size + 1,
                pendingStep = null,
                pendingIntent = null,
                status = PromotionSendRecord.STATUS_PAUSED,
                receipts = allReceipts,
            )
        }
        return run
    }

    private fun executeSingleStep(
        workspaceId: UUID,
        workspaceName: String,
        stepId: Int,
        step: PlannedStep,
        savedPush: PromotionSendState.StoredPush,
        totalSteps: Int,
        currentRecord: PromotionSendRecord?,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
    ): Pair<PromotionSendRecord?, PromotionStepOutcome> {
        if (stepId > 1) {
            rechecks.recheckStepSource(workspaceId, step, savedPush)?.let { sourceFailure ->
                val next =
                    currentRecord?.let {
                        updateSend(workspaceId, it, stepId, null, null, PromotionSendRecord.STATUS_STOPPED, allReceipts)
                    }
                return next to sourceFailure
            }
        }
        val marked =
            currentRecord?.let {
                updateSend(
                    workspaceId,
                    it,
                    stepId,
                    stepId,
                    PromotionSendRecord.INTENT_SEND,
                    PromotionSendRecord.STATUS_RUNNING,
                    allReceipts,
                )
            }
        val pushed = pushStep(savedPush.step, savedPush.rawBytes)
        val updated = persistPushOutcome(workspaceId, workspaceName, stepId, totalSteps, marked, allReceipts, pushed)
        return updated to pushed
    }

    private fun persistPushOutcome(
        workspaceId: UUID,
        workspaceName: String,
        stepId: Int,
        totalSteps: Int,
        record: PromotionSendRecord?,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        pushed: PromotionTargetClient.Pushed,
    ): PromotionSendRecord? =
        when (pushed) {
            is PromotionTargetClient.Pushed.Applied -> {
                logLakeWarnings(pushed.receipt.lakeWarnings, workspaceName)
                record?.let { recordCommittedStep(workspaceId, it, stepId, pushed.receipt, allReceipts, totalSteps) }
            }

            is PromotionTargetClient.Pushed.Unknown -> {
                record?.let {
                    updateSend(
                        workspaceId,
                        it,
                        stepId,
                        stepId,
                        PromotionSendRecord.INTENT_SEND,
                        PromotionSendRecord.STATUS_UNKNOWN,
                        allReceipts,
                    )
                }
            }

            is PromotionTargetClient.Pushed.Unreachable -> {
                record?.let { updateSend(workspaceId, it, stepId, null, null, PromotionSendRecord.STATUS_PAUSED, allReceipts) }
            }

            is PromotionTargetClient.Pushed.Refused -> {
                record?.let { updateSend(workspaceId, it, stepId, null, null, PromotionSendRecord.STATUS_STOPPED, allReceipts) }
            }
        }

    fun persistInitialSend(
        workspaceId: UUID,
        operationId: UUID,
        submissionId: UUID,
        actor: UUID,
        selectionJson: String,
        planSha256: String,
        plan: PromotionPlan,
        pushes: List<PromotionSendState.StoredPush>,
    ): PromotionSendRecord? {
        val repo = sendRepository ?: return null
        val initial =
            PromotionSendRecord(
                workspaceId = workspaceId,
                operationId = operationId,
                submissionId = submissionId,
                actorId = actor,
                targetIdentity = targetIdentity(),
                selectedRootsJson = selectionJson,
                planSha256 = planSha256,
                stepPushesJson = PromotionSendState.encodeStepPushesJson(pushes.map { it.rawBytes }),
                receiptsJson = "{}",
                planSummaryJson = PromotionSendState.encodePlanSummaryJson(plan),
                nextStep = 1,
                pendingStep = null,
                pendingIntent = null,
                status = PromotionSendRecord.STATUS_RUNNING,
                revision = 1L,
                updatedAt = clock.instant(),
            )
        return try {
            repo.insertInitial(initial)
            initial
        } catch (
            @Suppress("SwallowedException") dup: DataIntegrityViolationException,
        ) {
            repo.findBySubmission(workspaceId, submissionId) ?: throw dup
        }
    }

    fun reconstructTerminalRun(
        record: PromotionSendRecord,
        plan: PromotionPlan,
        receipts: Map<Int, PromotionWire.StepReceipt>,
    ): PromotionRun {
        val applied =
            receipts.entries.sortedBy { it.key }.map { (stepId, receipt) ->
                PromotionRun.AppliedStep(stepId, plan.steps[stepId - 1], receipt, retained = true)
            }
        val state =
            if (record.status == PromotionSendRecord.STATUS_COMPLETE) {
                PromotionRun.STATE_COMPLETED
            } else {
                PromotionRun.STATE_STOPPED
            }
        val stopped =
            if (state == PromotionRun.STATE_STOPPED && applied.size < plan.steps.size) {
                val idx = applied.size
                PromotionRun.StoppedStep(
                    idx + 1,
                    plan.steps[idx],
                    PromotionStepOutcome.SettledStopped("Operation ${record.operationId} is stopped."),
                )
            } else {
                null
            }
        val remaining = if (stopped != null) plan.steps.drop(applied.size + 1) else emptyList()
        return PromotionRun(state, record.operationId.toString(), plan, applied, stopped, remaining, record.planSha256)
    }

    fun serializePlanSteps(
        workspaceId: UUID,
        workspaceName: String,
        operationId: String,
        plan: PromotionPlan,
        formats: Map<FamilyKey, Int>,
        stageFlags: List<Boolean>,
    ): BuiltSteps = rechecks.serializePlanSteps(workspaceId, workspaceName, operationId, plan, formats, stageFlags)

    private fun recordCommittedStep(
        workspaceId: UUID,
        record: PromotionSendRecord,
        stepId: Int,
        receipt: PromotionWire.StepReceipt,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
    ): PromotionSendRecord {
        allReceipts[stepId] = receipt
        val complete = stepId >= totalSteps
        return updateSend(
            workspaceId = workspaceId,
            record = record,
            nextStep = stepId + 1,
            pendingStep = null,
            pendingIntent = null,
            status = if (complete) PromotionSendRecord.STATUS_COMPLETE else PromotionSendRecord.STATUS_RUNNING,
            receipts = allReceipts,
            compactPushes = complete,
        )
    }

    private fun updateSend(
        workspaceId: UUID,
        record: PromotionSendRecord,
        nextStep: Int,
        pendingStep: Int?,
        pendingIntent: String?,
        status: String,
        receipts: Map<Int, PromotionWire.StepReceipt>,
        compactPushes: Boolean = false,
    ): PromotionSendRecord {
        val repo = sendRepository ?: return record
        val receiptsJson = PromotionSendState.encodeReceiptsJson(receipts)
        val pushesJson = if (compactPushes) "[]" else null
        val ok =
            repo.updateProgress(
                workspaceId = workspaceId,
                operationId = record.operationId,
                expectedRevision = record.revision,
                nextStep = nextStep,
                pendingStep = pendingStep,
                pendingIntent = pendingIntent,
                status = status,
                receiptsJson = receiptsJson,
                stepPushesJson = pushesJson,
            )
        if (!ok) {
            throw ApiException(
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
                "Operation ${record.operationId} was updated concurrently by another press. Reload the promotion page.",
                linkedMapOf("operation_id" to record.operationId.toString()),
            )
        }
        return record.copy(
            nextStep = nextStep,
            pendingStep = pendingStep,
            pendingIntent = pendingIntent,
            status = status,
            receiptsJson = receiptsJson,
            stepPushesJson = pushesJson ?: record.stepPushesJson,
            revision = record.revision + 1,
        )
    }

    private fun logLakeWarnings(
        warnings: PromotionWire.LakeWarnings?,
        workspaceName: String,
    ) {
        if (warnings == null || warnings.total <= 0) return
        log.warn(
            "event=pipeline.promotion.lake_warnings target={} workspace={} total={} listed={} rows={}",
            client.targetBaseUrl,
            workspaceName,
            warnings.total,
            warnings.rows.size,
            MAPPER.writeValueAsString(warnings.rows),
        )
    }

    private companion object {
        val MAPPER = PipelineJson.objectMapper()
    }
}
