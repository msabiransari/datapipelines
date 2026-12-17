package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.PromotionServerKeys
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * The SENDER (promotion-tree-walk; #523 §C): the listing and the press. TWO public functions, both over JDK types only —
 * the two-server tests call them by reflection.
 *
 * ## The listing is one function
 * [plan] reads the CACHED inventory through [PromotableViews.compute] — the rule (R2a, §E) that the page, the lens and
 * the guard of [promote] share. An older target (no `promotion_steps`) is R4.1's upgrade sentence.
 *
 * ## One press
 * [promote] reads ONE fresh inventory, opens the planning deadline, checks the target's posture (R4.1), computes the
 * rows from the source projection against THAT inventory, plans (R4.2 to R4.4, the pure [PromotionPlanner]), asks the
 * target which lake tables of the whole plan it cannot serve (#792, [PromotionLakeTablesQuestion]), mints the run id,
 * opens the budget and runs the plan one step per push ([PromotionRunner]). A refusal before the run is thrown;
 * everything after is a [PromotionRun]. The inventory cache is cleared on every exit.
 *
 * #523 r9: the planning deadline bounds the projection and everything after it up to the complete plan (R11); a step
 * whose body cannot be built on this server once the run started is that run's stopped step, `source_failed`, never a
 * refusal that loses the steps already applied (D2, R5–R6). #523 r10: the rows and their materialization for the
 * planner count their work on that deadline too ([PromotionPlanDeadline]), so planning stops in progress when it ends.
 */
@Suppress("LongParameterList")
class PromotionService(
    private val client: PromotionTargetClient,
    private val promotionProperties: PromotionProperties,
    private val deploymentName: String,
    /** 178 — the rule computed once for the page and the lens; the page reads THIS, never its own copy of the rule. */
    private val views: PromotableViews,
    /** #523 — the planner's reads of this server for one press; since r9 also the press's bounded source projection. */
    private val sourceReads: PromotionSourceReads,
    /** #523 — each planned release as the step entry the receiver reads. */
    private val payloads: PromotionStepPayloads,
    /**
     * #791 §B — the sender's reader of its own lake reference index: each step's `lake_references`. The bean always
     * passes it; the `null` default omits the member and exists only for tests that build the service by hand.
     */
    private val lakeReferences: PromotionLakeReferences? = null,
    /**
     * #792 §C — the lake question, asked once per press after the plan and before the run id. The bean always passes
     * it; the `null` default asks nothing and exists only for tests that build the service by hand. Declared before
     * [runIds], which stays the last parameter (a function type takes a trailing lambda).
     */
    private val lakeTablesQuestion: PromotionLakeTablesQuestion? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val runner: PromotionRunner = PromotionRunner(),
    /**
     * #523 r10 — told each unit of planning work the press counts on its deadline (tests observe progress through it);
     * nothing in production.
     */
    planningObserver: PromotionPlanDeadline.Observer = PromotionPlanDeadline.Observer.NONE,
    /** Unified promotion family registry (P01a #1290); optional for hand-built unit tests. */
    private val registry: PromotableFamilyRegistry? = null,
    /** The run id of one press: a fresh UUID each time (A18). */
    private val runIds: () -> String = { UUID.randomUUID().toString() },
) {
    private val log = LoggerFactory.getLogger(PromotionService::class.java)

    private val planner =
        PromotionPlanner(promotionProperties.maxPlanVersions, promotionProperties.planDeadlineSeconds, planningObserver, registry)

    /** One listed row: the object's name, N as [localVersion] and T as [targetVersion]. */
    data class Candidate(
        val name: String,
        val displayName: String,
        val localVersion: Int,
        /** T: the highest RELEASED number the target stores, 0 when it stores none (R2a). */
        val targetVersion: Int,
        /** level 2 — an API row's route as the source stores it (its [name] is the route key); null for the five families. */
        val route: ApiRoute? = null,
    )

    /** What the promotion screen renders (§10.1, D8). */
    data class Plan(
        val targetBaseUrl: String,
        val targetDeployment: String,
        val targetAuthoringEnabled: Boolean,
        /**
         * The `promotion_steps` of the SAME inventory snapshot the plan was computed from: the page tells a level-1 target
         * from a level-2 target that already has every API by it (both list no API).
         */
        val targetPromotionSteps: Int,
        val workspace: String,
        /** The pipeline rows. Empty means "nothing to promote", which is the common state. */
        val promotable: List<Candidate>,
        /** #194 lane D — the parameter-set rows. */
        val promotableParameterSets: List<Candidate>,
        /** #10 L1c — the visualization rows. */
        val promotableVisualizations: List<Candidate>,
        /** #10 L1c — the dashboard rows. */
        val promotableDashboards: List<Candidate>,
        /** How many pipelines this server stores with a release — so an empty listing reads as "in sync", not "broken". */
        val examined: Int,
        /** #523 (§C) — the template rows. */
        val promotableTemplates: List<Candidate> = emptyList(),
        /** The API rows (level 2): a candidate's name is the route key; in the object key's order, the path then the method. */
        val promotableEndpoints: List<Candidate> = emptyList(),
        /** Family-keyed candidates for all registered portable families in ascending rank order (P01a #1290 A3). */
        val promotableByFamily: Map<FamilyKey, List<Candidate>> = emptyMap(),
        /** Human-readable singular labels keyed by family from the registered descriptors. */
        val familyLabels: Map<FamilyKey, String> = emptyMap(),
    )

    /**
     * What this workspace could promote to the configured target, right now (R2a), against the cached inventory. An
     * unreadable target is still this page's error state, re-raised with the code and reason the client recorded; an
     * older target is R4.1's upgrade sentence.
     */
    fun plan(
        workspaceId: UUID,
        workspaceName: String,
    ): Plan {
        val (view, inventory) =
            when (val computed = views.compute(workspaceId, workspaceName)) {
                is PromotableViews.Computed.Ready -> {
                    computed.view to computed.inventory
                }

                is PromotableViews.Computed.Unavailable -> {
                    if (computed.code == PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED) {
                        throw PromotionRefusals.stepsUnsupported(required = 1, reported = null)
                    }
                    throw ApiException(
                        computed.code,
                        "The promotion target at ${client.targetBaseUrl} could not be read: ${computed.reason}.",
                        mapOf("target" to client.targetBaseUrl, "reason" to computed.reason),
                    )
                }
            }

        fun List<PromotableView.Candidate>.listed() =
            map { Candidate(it.name, it.displayName, it.localVersion, it.targetVersion, it.route) }
        return Plan(
            targetBaseUrl = client.targetBaseUrl,
            targetDeployment = inventory.deployment,
            targetAuthoringEnabled = inventory.authoringEnabled,
            targetPromotionSteps = inventory.promotionSteps ?: 0,
            workspace = workspaceName,
            promotable = view.pipelines.listed(),
            promotableParameterSets = view.parameterSets.listed(),
            promotableVisualizations = view.visualizations.listed(),
            promotableDashboards = view.dashboards.listed(),
            examined = view.examinedPipelines,
            promotableTemplates = view.templates.listed(),
            promotableEndpoints = view.endpoints.listed(),
            promotableByFamily = view.byFamily.mapValues { (_, items) -> items.listed() },
            familyLabels = view.familyLabels,
        )
    }

    /**
     * One press (§C, in THIS order): the fresh inventory; the planning deadline; R4.1; the projection and the rows; R4.2,
     * then the plan; the lake question (#792); the run id, the budget and the run. [actor] and [lensed] are the caller's
     * authority, from the session principal and nowhere else. A refusal before the run is thrown; the run itself is the
     * answer.
     */
    fun promote(
        workspaceId: UUID,
        workspaceName: String,
        actor: UUID,
        lensed: Boolean,
        templates: List<String>,
        parameterSets: List<String>,
        pipelines: List<String>,
        visualizations: List<String>,
        dashboards: List<String>,
        endpoints: List<String>,
    ): PromotionRun {
        val selection =
            mapOf(
                FamilyKey.TEMPLATE to templates,
                FamilyKey.PARAMETER_SET to parameterSets,
                FamilyKey.PIPELINE to pipelines,
                FamilyKey.VISUALIZATION to visualizations,
                FamilyKey.DASHBOARD to dashboards,
                FamilyKey.API_ENDPOINT to endpoints,
            ).filterValues { it.isNotEmpty() }
        return promoteSelection(workspaceId, workspaceName, actor, lensed, selection)
    }

    /** Family-keyed promotion entry point; enforces legacy wire preflight before any push (P01a #1290 A3). */
    fun promoteSelection(
        workspaceId: UUID,
        workspaceName: String,
        actor: UUID,
        lensed: Boolean,
        selection: Map<FamilyKey, List<String>>,
    ): PromotionRun {
        require(selection.values.any { it.isNotEmpty() }) { "promote() needs at least one ticked name" }
        try {
            val inventory = client.inventory(workspaceName)
            val deadline = Deadline.after(Duration.ofSeconds(promotionProperties.planDeadlineSeconds.toLong()), clock)
            // The target's posture first, from two values: a refused press converts none of the rows that target chose to send.
            planner.checkPosture(inventory.authoringEnabled, inventory.promotionSteps, selection)
            val planning = planner.deadlineOf(deadline)
            val target = planner.withinDeadline(planning) { PromotionWireBridge.fromWire(inventory, planning) }
            val portableKeys = registry?.portableKeys ?: PromotionFamilies.ALL
            val (sourceRows, rows) =
                planner.withinDeadline(planning) {
                    val projection =
                        sourceReads.projection(
                            workspaceId,
                            deadline,
                            planning.progress(PromotionPlanDeadline.Phase.SOURCE_ROWS),
                        )
                    val view = PromotableView.of(projection, target, registry, planning)
                    plannerProjection(projection, planning) to portableKeys.associateWith { view.rows(it, planning) }
                }
            val plan =
                planner.plan(
                    PromotionPlanner.Input(
                        workspaceId = workspaceId,
                        lensed = lensed,
                        selection = selection,
                        rows = rows,
                        projection = sourceRows,
                        target = target,
                        source = sourceReads.forPress(workspaceId, actor),
                        deadline = deadline,
                    ),
                )
            PromotionWireBridge.requireWireRepresentable(plan)
            lakeTablesQuestion?.refuseUnavailable(workspaceId, workspaceName, inventory, plan)
            val runId = runIds()
            log.info(
                "event=pipeline.promotion.plan_ready run_id={} target={} workspace={} steps={} releases={}",
                runId,
                client.targetBaseUrl,
                workspaceName,
                plan.steps.size,
                plan.plannedReleases,
            )
            val budget = Deadline.after(Duration.ofSeconds(promotionProperties.runBudgetSeconds.toLong()), clock)
            return runner.run(plan, runId, budget) { step -> send(workspaceId, workspaceName, runId, step) }
        } finally {
            client.invalidate(workspaceName)
        }
    }

    /**
     * One step of the run: its body built on this server, then ONE push. #523 r9 — a catalogued failure while BUILDING
     * the body (a planned release discarded on the source since the plan, `PromotionStepPayloads`' family not-found) is
     * [PromotionStepOutcome.SourceFailed]: no request is sent and the runner stops there. The catch covers construction
     * only; the push's own four outcomes are the client's, and any other failure passes unchanged.
     */
    private fun send(
        workspaceId: UUID,
        workspaceName: String,
        runId: String,
        step: PlannedStep,
    ): PromotionStepOutcome {
        val batch =
            try {
                stepOf(workspaceId, workspaceName, runId, step)
            } catch (e: DatapipelinesException) {
                // The runner's one step event says `outcome=source_failed`; no event of its own (§C: no new log key).
                return PromotionStepOutcome.SourceFailed(e.code, e.message ?: e.code)
            }
        return client.push(batch).also { pushed ->
            if (pushed is PromotionTargetClient.Pushed.Applied) logLakeWarnings(pushed.applied.lakeWarnings, workspaceName)
        }
    }

    /** One planned step as the push body: its family's arm, the run id, and #791's rows for its entries. */
    private fun stepOf(
        workspaceId: UUID,
        workspaceName: String,
        runId: String,
        step: PlannedStep,
    ): PromotionWire.Batch {
        val entries: List<JsonNode> = step.releases.map { payloads.entryOf(workspaceId, step.family, it) }
        val withoutPins = entries.map { (it.deepCopy() as ObjectNode).apply { remove("pins") } }
        val lakeRefs =
            lakeReferences?.rowsFor(
                workspaceId,
                if (step.family == FamilyKey.PIPELINE) withoutPins else emptyList(),
                if (step.family == FamilyKey.PARAMETER_SET) withoutPins else emptyList(),
            )
        return PromotionWireBridge.toWireBatch(
            sourceEnv = deploymentName,
            keyFingerprint = PromotionServerKeys.fingerprint(promotionProperties.target.serverKey),
            workspace = workspaceName,
            runId = runId,
            step = step,
            entries = entries,
            lakeReferences = lakeRefs,
        )
    }

    /**
     * #791 §C — one line when the target reported lake positions that resolve to a different table there: the reply's
     * rows (its first 50) as ONE JSON string from the mapper, so a control character in a name is escaped.
     */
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

    /**
     * The planner's source projection: the five families' lists by key, and the API's rows (level 2) as the same row
     * type, the legacy routes left out. Each API row is one unit of the press's [planning] clock (R11): this loop is on
     * the press's path between the deadline's opening and the plan.
     */
    private fun plannerProjection(
        projection: PromotionStoredReleases.Projection,
        planning: PromotionPlanDeadline,
    ): Map<FamilyKey, List<StoredReleaseRow>> {
        val result = LinkedHashMap<FamilyKey, List<StoredReleaseRow>>()
        projection.byFamily.forEach { (family, rows) ->
            if (family == FamilyKey.API_ENDPOINT) {
                result[family] =
                    projection.endpoints.mapNotNull {
                        planning.tick(PromotionPlanDeadline.Phase.ROWS)
                        it.takeUnless { row -> row.legacy }?.asReleaseRow()
                    }
            } else {
                result[family] = rows
            }
        }
        return result
    }

    private companion object {
        val MAPPER =
            co.datapipelines.pipeline.PipelineJson
                .objectMapper()
    }
}
