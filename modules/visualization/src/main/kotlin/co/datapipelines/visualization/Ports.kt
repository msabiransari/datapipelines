package co.datapipelines.visualization

import co.datapipelines.parameters.EndUserReading
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.UnsupportedPicker
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ScriptContractView
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateLookup
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.TemplateVersionStatuses
import co.datapipelines.typesystem.LogicalType
import java.util.UUID

// The cross-aggregate facts the two validators judge through. Declared HERE (the module's own ports, the
// `TemplateVersionStatuses` pattern) because the facts live in modules this one does not — or must not —
// depend on; the surfaces wire the implementations (L1b), and the tests use fakes.

/**
 * A pinned template version as the visualization validator needs it (the spec's §3.1 `transform`): exists?
 * a script? its contract? The production adapter is [over] — composed from pipeline-contract's two template
 * ports, which `templates` implements, so this module needs no `templates` edge.
 */
fun interface TemplateContractFacts {
    fun pinOf(
        workspaceId: UUID,
        ref: ArtifactRef,
    ): TemplatePin

    companion object {
        /** The production adapter over the registry's lookup, its contract view and its status read. */
        fun over(
            renderer: TemplateDryRenderer,
            statuses: TemplateVersionStatuses,
        ): TemplateContractFacts =
            TemplateContractFacts { workspaceId, ref ->
                val templateRef = TemplateRef(ref.name, ref.version)
                when (val lookup = renderer.lookup(workspaceId, templateRef)) {
                    TemplateLookup.TemplateNotFound -> {
                        TemplatePin.NotFound
                    }

                    TemplateLookup.VersionNotFound -> {
                        TemplatePin.VersionNotFound
                    }

                    is TemplateLookup.Found -> {
                        val status = statuses.statusOf(workspaceId, ref.name, ref.version)
                        val contract = renderer.scriptContract(workspaceId, templateRef)
                        when {
                            status == null || status == PipelineVersionStatus.DISCARDED -> TemplatePin.VersionNotFound
                            !lookup.type.isScript || contract == null -> TemplatePin.NotScript(lookup.type)
                            else -> TemplatePin.Transform(status, contract)
                        }
                    }
                }
            }
    }
}

/** What a pinned template version is, for the validator. A DISCARDED version is [VersionNotFound] (§12.6's rule). */
sealed interface TemplatePin {
    data object NotFound : TemplatePin

    data object VersionNotFound : TemplatePin

    data class NotScript(
        val type: TemplateType,
    ) : TemplatePin

    data class Transform(
        val status: PipelineVersionStatus,
        val contract: ScriptContractView,
    ) : TemplatePin
}

/**
 * A pinned pipeline release as the dashboard validator needs it (the spec's §3.2 `sources[]`, D1, D38): its
 * status, whether it passes `ReadOnlyPipelineRule` transitively, its declared parameters and its CALLER output
 * columns. The rule and the output contract live in `application` / `pipeline-contract`'s composition, so
 * `application` implements this over `ReadOnlyPipelineRule` (L1b). Null when the workspace holds no such
 * pipeline version.
 */
fun interface PipelineReleaseFacts {
    fun releaseOf(
        workspaceId: UUID,
        ref: ArtifactRef,
    ): PipelineReleaseFact?
}

/** One pinned pipeline version's facts. */
data class PipelineReleaseFact(
    val status: PipelineVersionStatus,
    /** True when the release passes the read-only rule, child pipelines included (D38). */
    val readOnly: Boolean,
    val parameters: List<PipelineParameterFact>,
    /**
     * The caller output columns of this release — what a visualization input can be fed, in #328's precedence
     * (pipeline-contract §3.3.1): a SCRIPT caller's DECLARED contract columns; any other (SQL) caller node's
     * RECORDED columns — the release's `caller_output_json`, copied from the version's latest run (D1); EMPTY
     * when the release has no caller node (it returns no rows); NULL only when a SQL caller node has no record —
     * the save-time `input_contract_mismatch` check is then skipped, never guessed, and the runtime judges the
     * real columns (L2). The record never overrides a declared contract, and it outlives the datasource: it is
     * read from the release, not the live schema.
     */
    val outputColumns: List<OutputColumn>?,
)

/** One declared pipeline parameter: its name, and whether a caller MUST supply it (required and no default). */
data class PipelineParameterFact(
    val name: String,
    val required: Boolean,
)

/** One caller output column of a pipeline release. */
data class OutputColumn(
    val name: String,
    val type: LogicalType,
    val nullable: Boolean,
)

/**
 * A pinned parameter-set version as the dashboard validator needs it (D40, R1): its status and, per parameter,
 * its DIRECT dependents (the parameters whose `depends_on` names it) — a parameter with dependents is a PARENT.
 * The production adapter is [over], a read of `ParameterSetRepository` (this module's `parameters` edge).
 */
fun interface ParameterSetFacts {
    fun setOf(
        workspaceId: UUID,
        ref: ArtifactRef,
    ): ParameterSetFact?

    companion object {
        /**
         * The production adapter: the set by name in the workspace, the pinned version's body, its dependents, and —
         * #1135 D3 — whether its queries read the end user, from [readings] (the parameter engine's one answer,
         * `ParameterSetService.endUserReading`). Without [readings] the fact is unknown (null), never "does not read".
         */
        fun over(
            repository: ParameterSetRepository,
            readings: ((UUID, ParameterSetBody) -> EndUserReading)? = null,
            /**
             * #1135 r5 F3 — the version's template-backed sources the end user's H2 rule refuses (the parameter engine's
             * `EndUserDatasources`). Without it the fact carries none; the runtime and the JDBC lease still refuse them.
             */
            unsupported: ((UUID, ParameterSetBody) -> List<UnsupportedPicker>)? = null,
        ): ParameterSetFacts =
            ParameterSetFacts { workspaceId, ref ->
                repository.findRecordByName(workspaceId, ref.name)?.let { record ->
                    repository.findVersion(workspaceId, record.id, ref.version)?.let { version ->
                        val parameters = version.body.parameters
                        ParameterSetFact(
                            status = version.detail.status,
                            parameters =
                                parameters.map { parameter ->
                                    SetParameterFact(
                                        parameter.name,
                                        parameters.filter { parameter.name in it.dependsOn }.map { it.name }.toSet(),
                                    )
                                },
                            readsEndUser = readings?.invoke(workspaceId, version.body)?.let(::readsEndUser),
                            endUserUnsupported = unsupported?.invoke(workspaceId, version.body).orEmpty(),
                        )
                    }
                }
            }

        /** [EndUserReading] as the dashboard's fact: true, false, or null for UNDECIDED. */
        fun readsEndUser(reading: EndUserReading): Boolean? =
            when (reading) {
                EndUserReading.READS -> true
                EndUserReading.DOES_NOT_READ -> false
                EndUserReading.UNDECIDED -> null
            }
    }
}

/** One pinned set version's facts. */
data class ParameterSetFact(
    val status: PipelineVersionStatus,
    val parameters: List<SetParameterFact>,
    /**
     * #1135 D3, record U7 — whether any query of this version binds `:end_user_id`: true, false, or null when that cannot
     * be decided (the default of a fact built without the parameter engine's reading — unknown, never "does not read").
     */
    val readsEndUser: Boolean? = null,
    /**
     * #1135 r5 F3 — the pickers of this version an H2 datasource cannot serve: the closure binds `:end_user_id`, or its
     * reading is undecided. The dashboard's validation reports each one at `parameter_set`; [readsEndUser] keeps its
     * own true / false / unknown meaning beside it.
     */
    val endUserUnsupported: List<UnsupportedPicker> = emptyList(),
)

/** One set parameter and its direct dependents. */
data class SetParameterFact(
    val name: String,
    val dependents: Set<String>,
) {
    /** R1: any parameter with dependents is a parent, whatever its control type. */
    val isParent: Boolean get() = dependents.isNotEmpty()
}

/**
 * A pinned visualization version as the dashboard validator needs it: its status and its body (the named
 * inputs a dashboard must map). Implemented in this module over [VisualizationRepository].
 */
fun interface VisualizationPins {
    fun pinOf(
        workspaceId: UUID,
        ref: ArtifactRef,
    ): PinnedVisualization?
}

/** One pinned visualization version. */
data class PinnedVisualization(
    val status: PipelineVersionStatus,
    val body: VisualizationBody,
)
