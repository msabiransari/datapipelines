package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.Deadline
import org.slf4j.LoggerFactory

/** What ONE step of a promotion operation came to. */
sealed interface PromotionStepOutcome {
    /** The step's body could not be built on the source before sending; nothing reached the target. */
    data class SourceFailed(
        val code: String,
        val message: String,
    ) : PromotionStepOutcome

    /** A3 settlement definitively stopped an uncertain step on the target without saving it. */
    data class SettledStopped(
        val reason: String,
    ) : PromotionStepOutcome
}

/**
 * Durable outcome of one human promotion press or resume (#1291 A1–A3): every applied step carries its
 * verified [PromotionWire.StepReceipt] and whether it was [AppliedStep.retained] from an earlier press.
 */
class PromotionRun(
    val state: String,
    val runId: String,
    val plan: PromotionPlan,
    val applied: List<AppliedStep>,
    val stopped: StoppedStep?,
    val notAttempted: List<PlannedStep>,
    val planSha256: String = "",
) {
    /** The canonical operation UUID (identical to [runId]). */
    val operationId: String get() = runId

    /** An applied step: its 1-based step id, planned metadata, verified envelope v1 receipt, and retained flag. */
    data class AppliedStep(
        val stepId: Int,
        val step: PlannedStep,
        val receipt: PromotionWire.StepReceipt,
        val retained: Boolean = false,
    )

    /** The step that halted the operation and its outcome. */
    data class StoppedStep(
        val stepId: Int,
        val step: PlannedStep,
        val outcome: PromotionStepOutcome,
    )

    fun asTree(): Map<String, Any?> =
        linkedMapOf(
            "state" to state,
            "run_id" to runId,
            "operation_id" to runId,
            "plan_sha256" to planSha256,
            "planned_steps" to plan.steps.size,
            "planned_releases" to plan.plannedReleases,
            "applied" to applied.map(::appliedTree),
            "stopped" to stopped?.let(::stoppedTree),
            "not_attempted" to notAttempted.map { linkedMapOf("family" to it.family.wire, "objects" to planObjects(it)) },
            "remaining_steps" to (plan.steps.size - applied.size).coerceAtLeast(0),
        )

    private fun appliedTree(applied: AppliedStep): Map<String, Any?> {
        val planned = planObjectsById(applied.step)
        val servingById = applied.step.objects.associate { it.id to it.targetServing }
        val objects =
            applied.receipt.objects.map { row ->
                val legacyId =
                    PromotionIdentities.legacyIdOf(
                        applied.step.family,
                        co.datapipelines.dependencies.LogicalObjectKey(row.identity),
                    )
                val planInfo = planned[legacyId] ?: (legacyId to row.outcomes.map { it.version })
                val obj =
                    linkedMapOf<String, Any?>(
                        "identity" to row.identity,
                        "id" to legacyId,
                        "name" to planInfo.first,
                        "versions" to planInfo.second,
                        "object_created" to row.objectCreated,
                        "outcomes" to
                            row.outcomes.map { out ->
                                linkedMapOf(
                                    "version" to out.version,
                                    "body_hash" to out.bodyHash,
                                    "result" to out.result,
                                    "outcome" to out.result,
                                    "visibility" to out.visibility,
                                )
                            },
                        "metadata" to row.metadata,
                    )
                servingById[legacyId]?.let { obj["target_serving"] = it }
                obj
            }
        return linkedMapOf<String, Any?>(
            "step_id" to applied.stepId,
            "retained" to applied.retained,
            "family" to applied.step.family.wire,
            "counts" to
                linkedMapOf(
                    "objects" to applied.receipt.counts.objects,
                    "added" to applied.receipt.counts.added,
                    "unchanged" to applied.receipt.counts.unchanged,
                    "staged" to applied.receipt.counts.staged,
                ),
            "objects" to objects,
            "lake_warnings" to lakeTree(applied.receipt.lakeWarnings),
        )
    }

    private fun stoppedTree(stopped: StoppedStep): Map<String, Any?> {
        val tree =
            linkedMapOf<String, Any?>(
                "step_id" to stopped.stepId,
                "family" to stopped.step.family.wire,
                "objects" to planObjects(stopped.step),
            )
        when (val outcome = stopped.outcome) {
            is PromotionTargetClient.Pushed.Refused -> {
                tree["kind"] = KIND_REFUSED
                tree["refusal"] = linkedMapOf("code" to outcome.code, "message" to outcome.message, "details" to outcome.details)
                if (outcome.code == BODY_TOO_LARGE) {
                    tree["bytes_sent"] = outcome.bytesSent
                    tree["limit_bytes"] = outcome.details["limit_bytes"]
                }
            }

            is PromotionTargetClient.Pushed.Unreachable -> {
                tree["kind"] = KIND_UNREACHABLE
                tree["reason"] = outcome.reason
            }

            is PromotionTargetClient.Pushed.Unknown -> {
                tree["kind"] = KIND_UNKNOWN
                tree["reason"] = outcome.reason
            }

            is PromotionStepOutcome.SourceFailed -> {
                tree["kind"] = KIND_SOURCE_FAILED
                tree["source_error"] = linkedMapOf("code" to outcome.code, "message" to outcome.message)
            }

            is PromotionStepOutcome.SettledStopped -> {
                tree["kind"] = KIND_SETTLED_STOPPED
                tree["reason"] = outcome.reason
            }

            is PromotionTargetClient.Pushed.Applied -> {
                error("an applied step never stops the loop")
            }
        }
        return tree
    }

    companion object {
        const val STATE_COMPLETED = "completed"
        const val STATE_STOPPED = "stopped"
        const val STATE_PAUSED = "paused"
        const val STATE_UNKNOWN = "unknown"
        const val KIND_REFUSED = "refused"
        const val KIND_UNREACHABLE = "unreachable"
        const val KIND_UNKNOWN = "unknown"
        const val KIND_SOURCE_FAILED = "source_failed"
        const val KIND_SETTLED_STOPPED = "settled_stopped"
        const val BODY_TOO_LARGE = "request.body_too_large"

        fun planObjects(step: PlannedStep): List<Map<String, Any?>> =
            step.objects.map { obj ->
                linkedMapOf(
                    "identity" to obj.keyComponents,
                    "id" to obj.id,
                    "name" to obj.name,
                    "versions" to step.releases.filter { it.id == obj.id }.map { it.version },
                )
            }

        private fun planObjectsById(step: PlannedStep): Map<String, Pair<String, List<Int>>> =
            step.objects.associate { obj -> obj.id to (obj.name to step.releases.filter { it.id == obj.id }.map { it.version }) }

        fun lakeTree(warnings: PromotionWire.LakeWarnings): Map<String, Any?> =
            linkedMapOf(
                "compared" to warnings.compared,
                "total" to warnings.total,
                "rows" to
                    warnings.rows.map { row ->
                        linkedMapOf(
                            "family" to row.family,
                            "name" to row.name,
                            "version" to row.version,
                            "node_id" to row.nodeId,
                            "selector" to row.selector,
                            "datasource" to row.datasource,
                            "written" to
                                linkedMapOf("catalog" to row.written.catalog, "schema" to row.written.schema, "table" to row.written.table),
                            "sender" to linkedMapOf("namespace" to row.sender.namespace, "table" to row.sender.table),
                            "target" to linkedMapOf("namespace" to row.target.namespace, "table" to row.target.table),
                        )
                    },
            )
    }
}

/**
 * Pure step execution loop for one press or resume: checks [budget] before each step (never cuts an in-flight step),
 * sends one step at a time from [startStepIndex], and halts at the first non-applied outcome.
 */
class PromotionRunner {
    private val log = LoggerFactory.getLogger(PromotionRunner::class.java)

    @Suppress("LongParameterList")
    fun run(
        plan: PromotionPlan,
        runId: String,
        budget: Deadline,
        planSha256: String = "",
        alreadyApplied: List<PromotionRun.AppliedStep> = emptyList(),
        startStepIndex: Int = 0,
        push: (Int, PlannedStep) -> PromotionStepOutcome,
    ): PromotionRun {
        val applied = ArrayList(alreadyApplied)
        for (index in startStepIndex until plan.steps.size) {
            val step = plan.steps[index]
            val stepId = index + 1
            if (budget.expired()) {
                return finish(
                    PromotionRun(PromotionRun.STATE_PAUSED, runId, plan, applied, null, plan.steps.drop(index), planSha256),
                )
            }
            when (val outcome = push(stepId, step)) {
                is PromotionTargetClient.Pushed.Applied -> {
                    logStep(runId, stepId, step, OUTCOME_APPLIED)
                    applied += PromotionRun.AppliedStep(stepId, step, outcome.receipt, retained = false)
                }

                is PromotionTargetClient.Pushed.Unknown -> {
                    logStep(runId, stepId, step, PromotionRun.KIND_UNKNOWN)
                    val stopped = PromotionRun.StoppedStep(stepId, step, outcome)
                    return finish(
                        PromotionRun(PromotionRun.STATE_UNKNOWN, runId, plan, applied, stopped, plan.steps.drop(index + 1), planSha256),
                    )
                }

                else -> {
                    logStep(runId, stepId, step, kindOf(outcome))
                    val stopped = PromotionRun.StoppedStep(stepId, step, outcome)
                    return finish(
                        PromotionRun(PromotionRun.STATE_STOPPED, runId, plan, applied, stopped, plan.steps.drop(index + 1), planSha256),
                    )
                }
            }
        }
        return finish(PromotionRun(PromotionRun.STATE_COMPLETED, runId, plan, applied, null, emptyList(), planSha256))
    }

    private fun kindOf(outcome: PromotionStepOutcome): String =
        when (outcome) {
            is PromotionTargetClient.Pushed.Applied -> OUTCOME_APPLIED
            is PromotionTargetClient.Pushed.Refused -> PromotionRun.KIND_REFUSED
            is PromotionTargetClient.Pushed.Unreachable -> PromotionRun.KIND_UNREACHABLE
            is PromotionTargetClient.Pushed.Unknown -> PromotionRun.KIND_UNKNOWN
            is PromotionStepOutcome.SourceFailed -> PromotionRun.KIND_SOURCE_FAILED
            is PromotionStepOutcome.SettledStopped -> PromotionRun.KIND_SETTLED_STOPPED
        }

    private fun logStep(
        runId: String,
        stepId: Int,
        step: PlannedStep,
        outcome: String,
    ) = log.info(
        "event=pipeline.promotion.step operation_id={} step_id={} family={} objects={} outcome={}",
        runId,
        stepId,
        step.family.wire,
        step.objects.joinToString(",") { it.id },
        outcome,
    )

    private fun finish(run: PromotionRun): PromotionRun {
        log.info("event=pipeline.promotion.run_ended operation_id={} state={}", run.runId, run.state)
        return run
    }

    private companion object {
        const val OUTCOME_APPLIED = "applied"
    }
}
