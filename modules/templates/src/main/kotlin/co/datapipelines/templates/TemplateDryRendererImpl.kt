package co.datapipelines.templates

import co.datapipelines.pipeline.DryRenderOutcome
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateLookup
import co.datapipelines.pipeline.TemplateRef

/**
 * The `templates`-side implementation of pipeline-contract's [TemplateDryRenderer] (§12.6).
 *
 * The contract is declared in `pipeline-contract` (which this module depends on) and
 * implemented here, where the engine and registry live — the same inversion the interface's
 * own KDoc describes. It is what lets a pipeline's save-time validation dry-render every
 * template its nodes reference against the pipeline's declared parameters (templates.md §7.2).
 *
 * ## Never throws
 *
 * A broken template is one §12 failure among possibly many; pipeline-contract §17.2 requires
 * them collected, not thrown. [dryRender] therefore returns a [DryRenderOutcome] for every
 * outcome, including engine failures — it delegates to [TemplateEngine.execute], which
 * classifies rather than raises.
 */
class TemplateDryRendererImpl(
    private val engines: WorkspaceTemplateEngines,
) : TemplateDryRenderer {
    /**
     * Splits the registry's null into the two §12.6 outcomes: a missing id is
     * `template_not_found`, an existing id at a missing version is `template_version_not_found`.
     */
    override fun lookup(
        workspaceId: java.util.UUID,
        ref: TemplateRef,
    ): TemplateLookup {
        val registry = engines.registryFor(workspaceId)
        val version = registry.lookup(ref.id, ref.version)
        return when {
            version != null -> TemplateLookup.Found(version.dialect, version.type)
            registry.existsId(ref.id) -> TemplateLookup.VersionNotFound
            else -> TemplateLookup.TemplateNotFound
        }
    }

    override fun dryRender(
        workspaceId: java.util.UUID,
        ref: TemplateRef,
        context: Map<String, Any?>,
    ): DryRenderOutcome =
        when (val outcome = engines.engineFor(workspaceId).execute(ref, context)) {
            is RenderOutcome.Success -> DryRenderOutcome.Success

            is RenderOutcome.UndefinedVariable -> DryRenderOutcome.UndeclaredVariable(outcome.variable, outcome.detail)

            // A missing template is `RenderFailed` here on purpose: at pipeline-save time the
            // not-found / version-not-found split is [lookup]'s verdict (§12.6), and the validator
            // has already reported it before a dry render is attempted.
            is RenderOutcome.NotFound -> DryRenderOutcome.RenderFailed(outcome.detail)

            is RenderOutcome.Failed -> DryRenderOutcome.RenderFailed(outcome.detail)
        }

    override fun interpolatedParameters(
        workspaceId: java.util.UUID,
        ref: TemplateRef,
        declared: Set<String>,
        guarded: Set<String>,
    ): List<String> {
        val version = engines.registryFor(workspaceId).lookup(ref.id, ref.version) ?: return emptyList()
        return InterpolatedParameterScanner.scan(version.body, declared, guarded)
    }

    override fun boundParameters(
        workspaceId: java.util.UUID,
        ref: TemplateRef,
    ): List<String> {
        val version = engines.registryFor(workspaceId).lookup(ref.id, ref.version) ?: return emptyList()
        return SqlBindScanner.scan(version.body)
    }

    /** #1245 — [SqlBindScanner] over the pinned closure ([ClosureBindScan]). */
    override fun boundParametersInClosure(
        workspaceId: java.util.UUID,
        refs: Collection<TemplateRef>,
    ): List<String> = ClosureBindScan.scan(engines.registryFor(workspaceId), refs)

    /** #1135 r3 F2 — the guarded/declared scan over the pinned closure ([ClosureInterpolationScan]). */
    override fun interpolatedParametersInClosure(
        workspaceId: java.util.UUID,
        ref: TemplateRef,
        declared: Set<String>,
        guarded: Set<String>,
    ): List<String> = ClosureInterpolationScan.scan(engines.registryFor(workspaceId), ref, declared, guarded)

    /** #1135 r3 F1 — one request's pinned read: classification and render consume the same versions ([TemplateSnapshot]). */
    override fun session(workspaceId: java.util.UUID): TemplateSnapshot = TemplateSnapshot(workspaceId, engines.registryFor(workspaceId))

    /** #1135 D3 — the executable-bind verdict over the pinned closure ([ExecutableBindAnalysis]), read live. */
    override fun bindReading(
        workspaceId: java.util.UUID,
        ref: TemplateRef,
        name: String,
    ): co.datapipelines.pipeline.BindReading = ExecutableBindAnalysis.reading(engines.registryFor(workspaceId), ref, name)

    override fun scriptContract(
        workspaceId: java.util.UUID,
        ref: TemplateRef,
    ): co.datapipelines.pipeline.ScriptContractView? {
        val version = engines.registryFor(workspaceId).lookup(ref.id, ref.version) ?: return null
        if (!version.type.isScript) return null
        return ScriptBlocks.readContract(version.contractJson)?.let(::viewOf)
    }
}

/** #1234 — the §12.13 view of a script's contract, for a script a dashboard import brings and has not stored yet. */
fun ScriptContract.view(): co.datapipelines.pipeline.ScriptContractView = viewOf(this)

/**
 * The one mapping from 7b's contract model to pipeline-contract's §12.13 view — see the view's KDoc.
 * A body input (#1038) projects as the view's body input, which §12.13 binds only to `@request_body`.
 */
private fun viewOf(contract: ScriptContract): co.datapipelines.pipeline.ScriptContractView =
    co.datapipelines.pipeline.ScriptContractView(
        mode =
            when (contract.mode) {
                ScriptMode.ROW -> co.datapipelines.pipeline.ScriptContractView.Mode.ROW
                ScriptMode.TABLE -> co.datapipelines.pipeline.ScriptContractView.Mode.TABLE
                ScriptMode.VALUE -> co.datapipelines.pipeline.ScriptContractView.Mode.VALUE
            },
        inputs =
            contract.inputs.mapValues { (_, input) ->
                when (input) {
                    is ScriptInput.Body -> {
                        co.datapipelines.pipeline.ScriptContractView.Input.Body
                    }

                    is ScriptInput.Table -> {
                        co.datapipelines.pipeline.ScriptContractView.Input
                            .Table(input.columns.map(::viewColumn))
                    }

                    is ScriptInput.Value -> {
                        co.datapipelines.pipeline.ScriptContractView.Input
                            .Value(input.type)
                    }
                }
            },
        output =
            when (val output = contract.output) {
                is ScriptOutput.Table -> {
                    co.datapipelines.pipeline.ScriptContractView.Output
                        .Table(output.columns.map(::viewColumn))
                }

                is ScriptOutput.Value -> {
                    co.datapipelines.pipeline.ScriptContractView.Output
                        .Value(output.type)
                }

                is ScriptOutput.Obj -> {
                    co.datapipelines.pipeline.ScriptContractView.Output.Obj
                }
            },
        rejects = contract.rejects,
    )

private fun viewColumn(column: ContractColumn): co.datapipelines.pipeline.ScriptContractView.Column =
    co.datapipelines.pipeline.ScriptContractView
        .Column(column.name, column.type, column.nullable)
