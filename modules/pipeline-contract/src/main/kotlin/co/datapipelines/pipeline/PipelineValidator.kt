package co.datapipelines.pipeline

import co.datapipelines.calculators.CalculatorKind
import co.datapipelines.calculators.CalculatorRegistry

/**
 * Runs every pipeline-contract §12 validation — step 2 of the §17.2 pipeline.
 *
 * ```
 * JSON  →  PipelineDeserializer  →  PipelineValidator  →  CallerNodeResolver  →  Pipeline entity
 * ```
 *
 * ## Exhaustive, never fail-fast
 *
 * §17.2: "all checks run, all failures collected, returned together. This gives authors the
 * full picture on a broken pipeline." Rule groups are handed a [FailureCollector] and return
 * `Unit`, so no group can end the run early. The one deliberate exception is inside
 * [DagRules]: an empty `nodes` array stops the DAG group, because every remaining DAG rule
 * would report the same absence again.
 *
 * ## Where the other five §12 codes live
 *
 * `type_invalid`, `output_target_invalid`, `output_mode_invalid`, `parameter_type_invalid`
 * and `tempdb_engine_unsupported` are verdicts on *wire values* — a `type` of `"SELECT"` has
 * no typed representation to validate. [PipelineDeserializer]'s pre-scan raises them, with
 * the same catalog codes, before binding. A pipeline built in memory (a test, a UI editor's
 * model) cannot be in those states at all.
 *
 * One more, `duplicate_name`, is raised by [PipelineRepository]: it is a question only the
 * database can answer atomically, and a read-then-write pre-check here would be a check two
 * concurrent creates both pass.
 *
 * ## Save-time, universally
 *
 * D2 / §2 principle 8: nothing invalid ever reaches the database. This validator is that
 * gate for pipelines, and it is why §12.5, §12.6 and §12.9 take the environment's registries — an
 * unresolvable datasource, a template that cannot render, or a pipeline reference that does not
 * resolve is rejected at save, not discovered at 3am by an execution.
 */
@Suppress("LongParameterList") // the environment's registries plus the operator's bound ceilings, each its own seam
class PipelineValidator(
    private val datasources: DatasourceRegistry,
    private val templates: TemplateDryRenderer,
    private val pipelines: PipelineResolver,
    /**
     * §12.9's entity question (#723): whether a pinned child's NAME is registered, asked only when
     * [pipelines] cannot resolve the pinned version. Required, no default — a construction that
     * cannot answer it must say so rather than inherit a guess.
     */
    private val pipelineNames: PipelineNames,
    private val maxCompositionDepth: Int,
    /**
     * The deployment's org tier (calculators design §0.1). Defaulted so a test or an in-memory
     * editor model keeps constructing this class with four arguments; production passes the
     * bound one, which is what makes the save-time dry render see the same `org_*` keys the
     * executor will (§0.2) — and what makes the import re-run on the TARGET a real check.
     */
    private val orgContext: OrgContext = OrgContext.DEFAULTS,
    /**
     * `datapipelines.executor.node-timeout-max-seconds` (108) — the ceiling a node's own
     * `settings.timeout_seconds` may not exceed (§12.8). Defaulted to the documented
     * out-of-the-box value so a test or an in-memory editor model keeps constructing this class
     * unchanged; `web` passes the bound one.
     */
    private val nodeTimeoutMaxSeconds: Int = DEFAULT_NODE_TIMEOUT_MAX_SECONDS,
    /**
     * `datapipelines.executor.node-timeout-seconds` (156, #2) — the operator's default node
     * WALL-CLOCK deadline, read here only to resolve a node's EFFECTIVE `timeout_seconds` when
     * the node declares none, for the `settings.query_timeout_seconds` invariant (§12.8): a
     * node's own statement budget may not exceed its own effective node deadline. Defaulted to
     * the documented out-of-the-box value, same reasoning as [nodeTimeoutMaxSeconds].
     */
    private val nodeTimeoutSeconds: Int = DEFAULT_NODE_TIMEOUT_SECONDS,
    /**
     * `datapipelines.executor.node-query-timeout-max-seconds` (156, #2) — the ceiling a
     * pipeline's or a node's own `settings.query_timeout_seconds` may not exceed (§12.8).
     * Defaulted to the documented out-of-the-box value, same reasoning as [nodeTimeoutMaxSeconds].
     */
    private val nodeQueryTimeoutMaxSeconds: Int = DEFAULT_NODE_QUERY_TIMEOUT_MAX_SECONDS,
    /**
     * #1288 — the template half of the reuse rule ([ResultReuseRules]). The default finds nothing, which is a test's
     * shape; `web` passes the scan, and a wiring test asserts it.
     */
    private val volatileReads: VolatileTemplateReads = VolatileTemplateReads { _, _ -> emptyList() },
    /**
     * The calculator-catalog lookup (121) — the registry is a deployment constant, so production
     * constructs this class unchanged; a test injects a fixture kind through the seam, exactly as
     * [orgContext] above established. Threaded to the two rule groups that resolve kinds:
     * [ReferenceRules] (the declared set) and [CalculatorRules] (the §12.10 verdicts).
     */
    private val calculatorKinds: (String) -> CalculatorKind? = CalculatorRegistry::find,
) {
    private val reuseGraph = ResultReuseGraph(pipelines, templates, volatileReads, maxCompositionDepth)

    /** Returns a validator using the same ceilings and rules over promotion-only dependency overlays (#1291 A4). */
    fun over(
        templates: TemplateDryRenderer = this.templates,
        pipelines: PipelineResolver = this.pipelines,
        pipelineNames: PipelineNames = this.pipelineNames,
    ): PipelineValidator =
        PipelineValidator(
            datasources = datasources,
            templates = templates,
            pipelines = pipelines,
            pipelineNames = pipelineNames,
            maxCompositionDepth = maxCompositionDepth,
            orgContext = orgContext,
            nodeTimeoutMaxSeconds = nodeTimeoutMaxSeconds,
            nodeTimeoutSeconds = nodeTimeoutSeconds,
            nodeQueryTimeoutMaxSeconds = nodeQueryTimeoutMaxSeconds,
            volatileReads = volatileReads,
            calculatorKinds = calculatorKinds,
        )

    /**
     * Derived metadata outside the portable body. Execute admission rechecks it so an edited
     * pinned child draft cannot hide a managed write behind its parent's older stored flag.
     */
    fun writesManagedLake(
        pipeline: Pipeline,
        workspaceId: java.util.UUID,
    ): Boolean = ManagedLakeWrites(datasources, pipelines, maxCompositionDepth).writes(pipeline, workspaceId)

    /**
     * Runs §12 against [pipeline] and returns every failure. [workspaceId] is the workspace
     * the pipeline is being saved into: its template, PIPELINE-node and datasource references
     * resolve there (design 2026-08-16-workspaces §3 — cross-workspace references do not exist
     * in v1; datasources since 134, see [DatasourceRegistry.describe]).
     * [allowDraftPipelineReferences] admits mutable child drafts during authoring only;
     * release and promotion retain the strict default.
     */
    fun validate(
        pipeline: Pipeline,
        workspaceId: java.util.UUID,
        allowDraftPipelineReferences: Boolean = false,
    ): ValidationResult {
        val collector = FailureCollector()
        StructuralRules.check(pipeline, datasources, workspaceId, collector)
        DagRules.check(pipeline, collector)
        NodeTypeRules.check(pipeline, collector)
        ReferenceRules.check(pipeline, datasources, templates, workspaceId, orgContext, collector, calculatorKinds)
        ParameterRules.check(pipeline, collector)
        ChecksRules.check(pipeline, datasources, workspaceId, collector)
        SettingsRules.check(pipeline, nodeTimeoutMaxSeconds, nodeTimeoutSeconds, nodeQueryTimeoutMaxSeconds, collector)
        // §7.2's one precedence, shared by the three rule groups that type a reference to a Context key.
        val providers =
            ContextProviders.of(pipeline, orgContext, calculatorKinds) { templates.scriptContract(workspaceId, it.template) }
        CompositionRules.check(
            pipeline,
            pipelines,
            pipelineNames,
            maxCompositionDepth,
            workspaceId,
            providers,
            collector,
            allowDraftPipelineReferences = allowDraftPipelineReferences,
        )
        CalculatorRules.check(pipeline, providers, templates, workspaceId, collector, calculatorKinds)
        // §12.13 AFTER §12.10 (7c, #7): the script rules read the writer map the calculator
        // rules establish — a value-mode SCRIPT's `context_key` is a writer of the same kind.
        ScriptRules.check(pipeline, providers, templates, workspaceId, collector)
        LakeDeliveryRules.check(pipeline, datasources, workspaceId, collector)
        ResultReuseRules.check(pipeline, reuseGraph, workspaceId, collector)
        return collector.toResult()
    }

    /** Runs §12 and throws [PipelineValidationException] if anything failed. */
    fun validateOrThrow(
        pipeline: Pipeline,
        workspaceId: java.util.UUID,
        allowDraftPipelineReferences: Boolean = false,
    ): Pipeline {
        validate(pipeline, workspaceId, allowDraftPipelineReferences = allowDraftPipelineReferences).orThrow()
        return pipeline
    }

    companion object {
        /**
         * The documented default of `datapipelines.executor.node-timeout-max-seconds`
         * (configuration.md §3.2). Mirrored here only as the constructor default; the key is
         * defined in configuration.md alone (D8) and `web` binds it.
         */
        const val DEFAULT_NODE_TIMEOUT_MAX_SECONDS = 900

        /**
         * The documented default of `datapipelines.executor.node-timeout-seconds`
         * (configuration.md §3.2). Mirrored here only as the constructor default, same reasoning
         * as [DEFAULT_NODE_TIMEOUT_MAX_SECONDS].
         */
        const val DEFAULT_NODE_TIMEOUT_SECONDS = 300

        /**
         * The documented default of `datapipelines.executor.node-query-timeout-max-seconds`
         * (configuration.md §3.2, 156). Mirrored here only as the constructor default, same
         * reasoning as [DEFAULT_NODE_TIMEOUT_MAX_SECONDS].
         */
        const val DEFAULT_NODE_QUERY_TIMEOUT_MAX_SECONDS = 900
    }
}
