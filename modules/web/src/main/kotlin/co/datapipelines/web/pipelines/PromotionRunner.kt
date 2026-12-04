package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import org.slf4j.LoggerFactory

/**
 * #523 r9 (§C, D2, R5–R6) — what ONE step of a run came to. A [PromotionTargetClient.Pushed] is a step whose request was
 * dispatched, with §C's four meanings (applied, refused, unreachable, unknown); [SourceFailed] is a step whose body could
 * not be built on THIS server — a planned release the source no longer holds as RELEASED — so NO request was sent for it
 * and its delivery state is known: nothing reached the target.
 */
sealed interface PromotionStepOutcome {
    /** The step's body failed to build on the source with the catalogued [code] and its public [message]; nothing was sent. */
    data class SourceFailed(
        val code: String,
        val message: String,
    ) : PromotionStepOutcome
}

/**
 * One press, after planning (promotion-tree-walk R5, R6, O4; #523 §C): what was applied, the step that stopped the loop
 * and why, and what was never started. [asTree] is the ONE tree of JDK types the page holds, the template renders and
 * the reflective tests read; every key is always present.
 */
class PromotionRun(
    val state: String,
    val runId: String,
    val plan: PromotionPlan,
    val applied: List<AppliedStep>,
    val stopped: StoppedStep?,
    val notAttempted: List<PlannedStep>,
) {
    /** An applied step: the plan's step and the target's answer to it. */
    data class AppliedStep(
        val step: PlannedStep,
        val answer: PromotionWire.Applied,
    )

    /**
     * The step that stopped the loop, and what one push was (§C's table) — or, #523 r9, that it was never sent
     * ([PromotionStepOutcome.SourceFailed]).
     */
    data class StoppedStep(
        val step: PlannedStep,
        val outcome: PromotionStepOutcome,
    )

    fun asTree(): Map<String, Any?> =
        linkedMapOf(
            "state" to state,
            "run_id" to runId,
            "planned_steps" to plan.steps.size,
            "planned_releases" to plan.plannedReleases,
            "applied" to applied.map(::appliedTree),
            "stopped" to stopped?.let(::stoppedTree),
            "not_attempted" to notAttempted.map { linkedMapOf("family" to it.family.wire, "objects" to planObjects(it)) },
            "remaining_steps" to plan.steps.size - applied.size,
        )

    /**
     * An applied step in the ANSWER's order (each object's first entry): `name` and `versions` from the plan,
     * `object_created`, `serving_version` and `outcomes` from the answer, paired BY (`family`, `id`), never by index. A
     * CREATED API's row also holds `callable_keys` and `bound_nodes`, the answer's two numbers (an existing route's row
     * has the six members and nothing more).
     */
    private fun appliedTree(applied: AppliedStep): Map<String, Any?> {
        val planned = planObjectsById(applied.step)
        val objects =
            applied.answer.objects.orEmpty().map { row ->
                val plan = planned.getValue(row.id)
                linkedMapOf<String, Any?>(
                    "id" to row.id,
                    "name" to plan.first,
                    "versions" to plan.second,
                    "object_created" to row.objectCreated,
                    "serving_version" to row.servingVersion,
                    "outcomes" to row.outcomes.map { linkedMapOf("version" to it.version, "outcome" to it.outcome) },
                ).apply {
                    // Level 2: a created API's two numbers stand in its ONE object row, read from the answer's top level.
                    if (row.objectCreated && applied.step.family == FamilyKey.API_ENDPOINT) {
                        put("callable_keys", applied.answer.callableKeys)
                        put("bound_nodes", applied.answer.boundNodes)
                    }
                }
            }
        return linkedMapOf<String, Any?>("family" to applied.step.family.wire, "objects" to objects).apply {
            applied.answer.lakeWarnings?.let { put("lake_warnings", lakeTree(it)) }
        }
    }

    private fun stoppedTree(stopped: StoppedStep): Map<String, Any?> {
        val tree = linkedMapOf<String, Any?>("family" to stopped.step.family.wire, "objects" to planObjects(stopped.step))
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
        const val KIND_REFUSED = "refused"
        const val KIND_UNREACHABLE = "unreachable"
        const val KIND_UNKNOWN = "unknown"

        /** #523 r9 — the step's body could not be built on the source; no request was sent for it. */
        const val KIND_SOURCE_FAILED = "source_failed"

        /** The receiver's body cap (request-limits): its refusal also reports the bytes sent beside `limit_bytes`. */
        const val BODY_TOO_LARGE = "request.body_too_large"

        /** A step's objects in the PLAN's order (object-key order): `id`, `name`, `versions`. */
        fun planObjects(step: PlannedStep): List<Map<String, Any?>> =
            step.objects.map { obj ->
                linkedMapOf(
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
 * The loop of one press (R5, O4; #523 §C): the budget is read before each step, the first included — spent means
 * `paused`, and a step in flight is never cut; ONE push per step; the first step that is not applied ends the loop.
 * Pure of HTTP: [push] sends one step and says what it was — or, without sending, that its body could not be built on
 * the source (#523 r9): that step stops the run like any other, the earlier applied steps kept, the later ones
 * `not_attempted`.
 */
class PromotionRunner {
    private val log = LoggerFactory.getLogger(PromotionRunner::class.java)

    fun run(
        plan: PromotionPlan,
        runId: String,
        budget: Deadline,
        push: (PlannedStep) -> PromotionStepOutcome,
    ): PromotionRun {
        val applied = ArrayList<PromotionRun.AppliedStep>()
        plan.steps.forEachIndexed { index, step ->
            if (budget.expired()) {
                return finish(PromotionRun(PromotionRun.STATE_PAUSED, runId, plan, applied, null, plan.steps.drop(index)))
            }
            when (val outcome = push(step)) {
                is PromotionTargetClient.Pushed.Applied -> {
                    logStep(runId, step, OUTCOME_APPLIED)
                    applied += PromotionRun.AppliedStep(step, outcome.applied)
                }

                else -> {
                    logStep(runId, step, kindOf(outcome))
                    val stopped = PromotionRun.StoppedStep(step, outcome)
                    return finish(PromotionRun(PromotionRun.STATE_STOPPED, runId, plan, applied, stopped, plan.steps.drop(index + 1)))
                }
            }
        }
        return finish(PromotionRun(PromotionRun.STATE_COMPLETED, runId, plan, applied, null, emptyList()))
    }

    private fun kindOf(outcome: PromotionStepOutcome): String =
        when (outcome) {
            is PromotionTargetClient.Pushed.Applied -> OUTCOME_APPLIED
            is PromotionTargetClient.Pushed.Refused -> PromotionRun.KIND_REFUSED
            is PromotionTargetClient.Pushed.Unreachable -> PromotionRun.KIND_UNREACHABLE
            is PromotionTargetClient.Pushed.Unknown -> PromotionRun.KIND_UNKNOWN
            is PromotionStepOutcome.SourceFailed -> PromotionRun.KIND_SOURCE_FAILED
        }

    /** One event per step: the run, the family, EVERY object's id in the plan's order, and what the push was. */
    private fun logStep(
        runId: String,
        step: PlannedStep,
        outcome: String,
    ) = log.info(
        "event=pipeline.promotion.step run_id={} family={} objects={} outcome={}",
        runId,
        step.family.wire,
        step.objects.joinToString(",") { it.id },
        outcome,
    )

    private fun finish(run: PromotionRun): PromotionRun {
        log.info("event=pipeline.promotion.run_ended run_id={} state={}", run.runId, run.state)
        return run
    }

    private companion object {
        const val OUTCOME_APPLIED = "applied"
    }
}
