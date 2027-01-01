package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.PromotionSendRecord
import co.datapipelines.application.promotion.PromotionSendRepository
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.dao.DataIntegrityViolationException
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Durable step execution collaborator for [PromotionService]: the saved operation's steps in order, each prerequisite recheck
 * before a next step, with [PromotionPendingStep] for an unanswered one and [PromotionSendProgress] for every durable write.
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
    wireLimits: PromotionWireLimits,
) {
    private val rechecks = PromotionSendRechecks(deploymentName, payloads, lakeReferences, lakeTablesQuestion, registry, wireLimits)
    private val progress = PromotionSendProgress(sendRepository) { client.targetBaseUrl }
    private val pending = PromotionPendingStep(client, pushStep, rechecks, progress)

    internal sealed interface BuiltSteps {
        data class Ready(
            val pushes: List<PromotionSendState.StoredPush>,
        ) : BuiltSteps

        data class SourceFailure(
            val run: PromotionRun,
        ) : BuiltSteps
    }

    fun reconcileAndContinue(
        workspaceId: UUID,
        workspaceName: String,
        initial: PromotionSendRecord,
        plan: PromotionPlan,
        pushes: List<PromotionSendState.StoredPush>,
        retainedReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        admission: PromotionSendAdmission? = null,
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
                resumable(current.operationId, pendingStep) {
                    pending.resolve(
                        workspaceId,
                        workspaceName,
                        current,
                        pushes[pendingStep - 1],
                        allReceipts,
                        plan.steps.size,
                        admission,
                    )
                }
            when (pendingOutcome) {
                is PromotionPendingStep.PendingResult.Applied -> {
                    current = pendingOutcome.record
                    applied += PromotionRun.AppliedStep(pendingStep, plan.steps[pendingStep - 1], pendingOutcome.receipt, retained = false)
                }

                is PromotionPendingStep.PendingResult.Halted -> {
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
        return continueAfterPending(workspaceId, workspaceName, current, plan, pushes, allReceipts, applied, admission)
    }

    /** A withheld step's refusal names the operation it leaves resumable at [stepId]; every other failure passes unchanged. */
    private fun <T> resumable(
        operationId: UUID?,
        stepId: Int,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (refusal: DatapipelinesException) {
            throw if (PromotionSendFence.withholds(refusal)) PromotionSendFence.paused(refusal, operationId, stepId) else refusal
        }

    private fun continueAfterPending(
        workspaceId: UUID,
        workspaceName: String,
        current: PromotionSendRecord,
        plan: PromotionPlan,
        pushes: List<PromotionSendState.StoredPush>,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        applied: List<PromotionRun.AppliedStep>,
        admission: PromotionSendAdmission?,
    ): PromotionRun {
        val remaining = pushes.drop(current.nextStep - 1)
        val freshInventory = client.inventory(workspaceName)
        val drift =
            resumable(current.operationId, current.nextStep) {
                if (remaining.any { PromotionSendFence.covers(it) }) admission?.admit()
                rechecks.recheckStepPrerequisites(workspaceId, workspaceName, freshInventory, remaining, allReceipts.values)
            }
        if (drift != null) {
            val failedStepId = current.nextStep
            progress.update(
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
            admission = admission,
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
        admission: PromotionSendAdmission? = null,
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
                        admission = admission,
                    )
                currentRecord = nextRec
                outcome
            }
        if (run.state == PromotionRun.STATE_PAUSED && currentRecord != null) {
            progress.update(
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
        admission: PromotionSendAdmission?,
    ): Pair<PromotionSendRecord?, PromotionStepOutcome> {
        sourceFailure(workspaceId, stepId, step, savedPush, currentRecord, allReceipts, admission)?.let { failure ->
            val next =
                currentRecord?.let {
                    progress.update(workspaceId, it, stepId, null, null, PromotionSendRecord.STATUS_STOPPED, allReceipts)
                }
            return next to failure
        }
        val marked =
            currentRecord?.let {
                progress.update(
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

    /**
     * Why the source no longer sends [step], or null. A page or shape step on an enrolled source is checked last, just before
     * its send intent is recorded: a withheld step leaves the operation paused at it with no pending send (#1349 D-2).
     */
    private fun sourceFailure(
        workspaceId: UUID,
        stepId: Int,
        step: PlannedStep,
        savedPush: PromotionSendState.StoredPush,
        record: PromotionSendRecord?,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        admission: PromotionSendAdmission?,
    ): PromotionStepOutcome? =
        try {
            val stored = if (stepId > 1) rechecks.recheckStepSource(workspaceId, step, savedPush) else null
            val moved =
                admission?.takeIf { PromotionSendFence.covers(savedPush) }?.handOver { rechecks.savedDrift(workspaceId, savedPush) }
            stored ?: moved
        } catch (refusal: DatapipelinesException) {
            if (!PromotionSendFence.withholds(refusal)) throw refusal
            record?.let { progress.update(workspaceId, it, stepId, null, null, PromotionSendRecord.STATUS_PAUSED, allReceipts) }
            throw PromotionSendFence.paused(refusal, record?.operationId, stepId)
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
                progress.logLakeWarnings(pushed.receipt.lakeWarnings, workspaceName)
                record?.let { progress.committed(workspaceId, it, stepId, pushed.receipt, allReceipts, totalSteps) }
            }

            is PromotionTargetClient.Pushed.Unknown -> {
                record?.let {
                    progress.update(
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
                record?.let { progress.update(workspaceId, it, stepId, null, null, PromotionSendRecord.STATUS_PAUSED, allReceipts) }
            }

            is PromotionTargetClient.Pushed.Refused -> {
                record?.let { progress.update(workspaceId, it, stepId, null, null, PromotionSendRecord.STATUS_STOPPED, allReceipts) }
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
        exposureStamp: String? = null,
    ): BuiltSteps = rechecks.serializePlanSteps(workspaceId, workspaceName, operationId, plan, formats, stageFlags, exposureStamp)
}
