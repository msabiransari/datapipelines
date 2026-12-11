package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.DashboardTransformer
import co.datapipelines.application.dashboards.TransformOutcome
import co.datapipelines.application.templates.TemplateEvaluateService
import co.datapipelines.executor.ExecutionTemplatePins
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.ScriptContractView
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.ScriptBlocks
import co.datapipelines.templates.ScriptMode
import co.datapipelines.templates.ScriptTestInput
import co.datapipelines.templates.TemplateService
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.ArtifactRef
import co.datapipelines.visualization.DashboardErrorCodes
import java.time.Instant
import java.util.UUID

/**
 * A dashboard's transform (the implementation spec's §9 step 6) is the SAME evaluation authoring runs:
 * [TemplateEvaluateService] — the bounded evaluation pool, the §5.1 input check and the TypeGate — so what a person saw in
 * the editor is what the dashboard computes, under the same limits. Blocking; the engine calls it on its blocking
 * dispatcher. It is a delegated act (D50): `template.evaluate` is not consulted for the refreshing viewer.
 *
 * Input shaping follows the contract: a `ROW`-mode transform receives the (single) table as `rows`; every other mode
 * receives each table under `inputs[name]` (the shape the authoring test cases use).
 *
 * The output must be a TABLE — a list of row objects — because bindings name columns of it. Anything else (a scalar or
 * an object, which the visualization validator's binding rules make unreachable for a saved document) is refused
 * `pipeline.transform.output_shape` here rather than bound blind.
 */
class WebDashboardTransformer(
    private val evaluate: TemplateEvaluateService,
    private val contracts: TemplateDryRenderer,
    private val templates: TemplateService,
) : DashboardTransformer {
    override fun transform(
        workspaceId: UUID,
        template: ArtifactRef,
        tables: Map<String, List<Map<String, Any?>>>,
        now: Instant,
    ): TransformOutcome = transform(workspaceId, template, tables, now, allowDraft = false)

    override fun transformDraft(
        workspaceId: UUID,
        template: ArtifactRef,
        tables: Map<String, List<Map<String, Any?>>>,
        now: Instant,
    ): TransformOutcome = transform(workspaceId, template, tables, now, allowDraft = true)

    private fun transform(
        workspaceId: UUID,
        template: ArtifactRef,
        tables: Map<String, List<Map<String, Any?>>>,
        now: Instant,
        allowDraft: Boolean,
    ): TransformOutcome {
        val status = templates.findVersionStatus(workspaceId, ReadLens.Everything, template.name, template.version)
        if (status != PipelineVersionStatus.RELEASED && !(allowDraft && status == PipelineVersionStatus.DRAFT)) {
            return TransformOutcome.Refused(DashboardErrorCodes.RUNTIME_DEPENDENCY_MISSING)
        }
        val mode = contracts.scriptContract(workspaceId, TemplateRef(template.name, template.version))?.mode
        return produce {
            evaluate.evaluate(workspaceId, template.name, template.version, input(tables, mode == ScriptContractView.Mode.ROW), now)
        }
    }

    /** Uses the same captured version for the input mode, contract, compilation and execution. */
    fun captured(
        pins: ExecutionTemplatePins,
        deadlineNanos: Long,
        worker: () -> AutoCloseable,
    ): DashboardTransformer =
        DashboardTransformer { _, template, tables, now ->
            produce {
                val ref = TemplateRef(template.name, template.version)
                pins.check(ref)
                val version = requireNotNull(pins.snapshot.lookup(ref.id, ref.version))
                val mode = ScriptBlocks.readContract(version.contractJson)?.mode
                evaluate.evaluateCaptured(version, input(tables, mode == ScriptMode.ROW), now, deadlineNanos, worker)
            }
        }

    private fun input(
        tables: Map<String, List<Map<String, Any?>>>,
        rowMode: Boolean,
    ): ScriptTestInput =
        if (rowMode) {
            ScriptTestInput(rows = tables.values.singleOrNull().orEmpty(), inputs = emptyMap())
        } else {
            ScriptTestInput(inputs = tables)
        }

    private fun produce(run: () -> TemplateEvaluateService.Evaluation): TransformOutcome =
        try {
            @Suppress("UNCHECKED_CAST")
            val rows = run().output as? List<Map<String, Any?>>
            if (rows == null) TransformOutcome.Refused(SHAPE_REFUSED) else TransformOutcome.Rows(rows)
        } catch (e: DatapipelinesException) {
            TransformOutcome.Refused(e.code)
        }

    private companion object {
        const val SHAPE_REFUSED = PipelineErrorCodes.Script.ROW_SHAPE_MISMATCH
    }
}
