package co.datapipelines.web.pipelines

import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.PromotionServerKeys
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineErrorCodes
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
 * rows from the source projection against THAT inventory, plans (R4.2 to R4.4, the pure [PromotionPlanner]), mints the
 * run id, opens the budget and runs the plan one step per push ([PromotionRunner]). A refusal before the run is thrown;
 * everything after is a [PromotionRun]. The inventory cache is cleared on every exit.
 */
@Suppress("LongParameterList")
class PromotionService(
    private val client: PromotionTargetClient,
    private val promotionProperties: PromotionProperties,
    private val deploymentName: String,
    /** 178 — the rule computed once for the page and the lens; the page reads THIS, never its own copy of the rule. */
    private val views: PromotableViews,
    /** #523 — the source projection (§A's stored-release read), the rule's and the planner's input. */
    private val storedReleases: PromotionStoredReleases,
    /** #523 — the planner's reads of this server for one press. */
    private val sourceReads: PromotionSourceReads,
    /** #523 — each planned release as the step entry the receiver reads. */
    private val payloads: PromotionStepPayloads,
    /**
     * #791 §B — the sender's reader of its own lake reference index: each step's `lake_references`. The bean always
     * passes it; the `null` default omits the member and exists only for tests that build the service by hand.
     */
    private val lakeReferences: PromotionLakeReferences? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val runner: PromotionRunner = PromotionRunner(),
    /** The run id of one press: a fresh UUID each time (A18). */
    private val runIds: () -> String = { UUID.randomUUID().toString() },
) {
    private val log = LoggerFactory.getLogger(PromotionService::class.java)

    private val planner = PromotionPlanner(promotionProperties.maxPlanVersions, promotionProperties.planDeadlineSeconds)

    /** One listed row: the object's name, N as [localVersion] and T as [targetVersion]. */
    data class Candidate(
        val name: String,
        val displayName: String,
        val localVersion: Int,
        /** T: the highest RELEASED number the target stores, 0 when it stores none (R2a). */
        val targetVersion: Int,
    )

    /** What the promotion screen renders (§10.1, D8). */
    data class Plan(
        val targetBaseUrl: String,
        val targetDeployment: String,
        val targetAuthoringEnabled: Boolean,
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

        fun List<PromotableView.Candidate>.listed() = map { Candidate(it.name, it.displayName, it.localVersion, it.targetVersion) }
        return Plan(
            targetBaseUrl = client.targetBaseUrl,
            targetDeployment = inventory.deployment,
            targetAuthoringEnabled = inventory.authoringEnabled,
            workspace = workspaceName,
            promotable = view.pipelines.listed(),
            promotableParameterSets = view.parameterSets.listed(),
            promotableVisualizations = view.visualizations.listed(),
            promotableDashboards = view.dashboards.listed(),
            examined = view.examinedPipelines,
            promotableTemplates = view.templates.listed(),
        )
    }

    /**
     * One press (§C, in THIS order): the fresh inventory; the planning deadline; R4.1; the projection and the rows; R4.2,
     * then the plan; the run id, the budget and the run. [actor] and [lensed] are the caller's authority, from the
     * session principal and nowhere else. A refusal before the run is thrown; the run itself is the answer.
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
    ): PromotionRun {
        val selection =
            mapOf(
                FamilyKey.TEMPLATE to templates,
                FamilyKey.PARAMETER_SET to parameterSets,
                FamilyKey.PIPELINE to pipelines,
                FamilyKey.VISUALIZATION to visualizations,
                FamilyKey.DASHBOARD to dashboards,
            ).filterValues { it.isNotEmpty() }
        require(selection.isNotEmpty()) { "promote() needs at least one ticked name" }
        try {
            val inventory = client.inventory(workspaceName)
            val deadline = Deadline.after(Duration.ofSeconds(promotionProperties.planDeadlineSeconds.toLong()), clock)
            planner.checkPosture(inventory)
            val projection = storedReleases.projection(workspaceId)
            val view = PromotableView.of(projection, inventory)
            val plan =
                planner.plan(
                    PromotionPlanner.Input(
                        workspaceId = workspaceId,
                        lensed = lensed,
                        selection = selection,
                        rows = PromotionFamilies.RANKED.associateWith(view::rows),
                        projection = PromotionFamilies.RANKED.associateWith(projection::of),
                        inventory = inventory,
                        source = sourceReads.forPress(workspaceId, actor),
                        deadline = deadline,
                    ),
                )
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
            return runner.run(plan, runId, budget) { step ->
                client.push(stepOf(workspaceId, workspaceName, runId, step)).also { pushed ->
                    if (pushed is PromotionTargetClient.Pushed.Applied) logLakeWarnings(pushed.applied.lakeWarnings, workspaceName)
                }
            }
        } finally {
            client.invalidate(workspaceName)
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

        fun arm(family: FamilyKey): List<JsonNode> = if (step.family == family) entries else emptyList()
        val withoutPins = entries.map { (it.deepCopy() as ObjectNode).apply { remove("pins") } }
        return PromotionWire.Batch(
            sourceEnv = deploymentName,
            keyFingerprint = PromotionServerKeys.fingerprint(promotionProperties.target.serverKey),
            workspace = workspaceName,
            templates = arm(FamilyKey.TEMPLATE),
            parameterSets = arm(FamilyKey.PARAMETER_SET),
            pipelines = arm(FamilyKey.PIPELINE),
            visualizations = arm(FamilyKey.VISUALIZATION),
            dashboards = arm(FamilyKey.DASHBOARD),
            // #791 — the rows of the step's own entries, by #791's builder (a step of another family reads none).
            lakeReferences =
                lakeReferences?.rowsFor(
                    workspaceId,
                    if (step.family == FamilyKey.PIPELINE) withoutPins else emptyList(),
                    if (step.family == FamilyKey.PARAMETER_SET) withoutPins else emptyList(),
                ),
            runId = runId,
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

    private companion object {
        val MAPPER =
            co.datapipelines.pipeline.PipelineJson
                .objectMapper()
    }
}
