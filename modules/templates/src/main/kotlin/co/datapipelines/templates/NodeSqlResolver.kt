package co.datapipelines.templates

import co.datapipelines.pipeline.ContextKeys
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.ParameterBinder
import co.datapipelines.pipeline.ParameterBindingResult
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.dao.InvalidDataAccessApiUsageException
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterUtils
import java.time.Clock
import java.util.UUID

/** The outcome of one [NodeSqlResolver.resolve] call — 032's six states, carried as data. */
sealed interface NodeSqlResolution {
    /** The version the resolution read — E5: the caller always states version and status. */
    val version: PipelineVersionDetail

    /** The node resolved and its SQL rendered — the state the editor's panel shows. */
    data class Rendered(
        override val version: PipelineVersionDetail,
        val node: Node,
        val templateId: String,
        val templateVersion: Int,
        val dialect: Dialect,
        /** The SQL exactly as the template produced it (`:name` form) — what a human reads. */
        val sql: String,
        /** The positional `?` form with [bindValues] in order — what actually executes. */
        val positionalSql: String,
        val bindValues: List<Any?>,
        /** The context the render used: the deployment's values under the bound ones (or the sample fallback). */
        val contextValues: Map<String, Any?>,
        /** Required parameters that were unsupplied and rendered from §12.6 sample values. */
        val sampledParameters: List<String>,
    ) : NodeSqlResolution

    /** No node with this id in the resolved version's body. */
    data class NodeMissing(
        override val version: PipelineVersionDetail,
        val nodeId: String,
    ) : NodeSqlResolution

    /** A PIPELINE node (or a node with no template pin) — it runs a child pipeline, not SQL. */
    data class ChildPipeline(
        override val version: PipelineVersionDetail,
        val childName: String,
        val childVersion: Int,
    ) : NodeSqlResolution

    /** A supplied override failed §6.3 coercion — named, and NOTHING is rendered. */
    data class ParameterRejected(
        override val version: PipelineVersionDetail,
        val failures: List<RejectedParameter>,
    ) : NodeSqlResolution {
        /** The §8.3 failure shape both surfaces report. */
        data class RejectedParameter(
            val parameter: String,
            val message: String,
        )
    }

    /** The pinned {id, version} does not resolve in this workspace. */
    data class TemplateMissing(
        override val version: PipelineVersionDetail,
        val templateId: String,
        val templateVersion: Int,
    ) : NodeSqlResolution

    /** The render itself failed (undefined variable, expression error). */
    data class RenderFailed(
        override val version: PipelineVersionDetail,
        val message: String,
    ) : NodeSqlResolution
}

/**
 * Resolves ONE pipeline node to its rendered SQL — the shared engine under the editor's SQL
 * panel (032, pipeline-editor.md §8) and `pipelines_execute_node` (mcp-server.md §6.2.20,
 * 037 B/E).
 *
 * Born as `PipelineNodeSqlPartialController`'s private flow; extracted (037 B) when the node-run
 * tool needed the identical steps 1–2 of the owner's definition — *"convert Freemarker into
 * SQL, pass parameters needed in the SQL"* — without forking them. The controller stays the
 * human surface (Thymeleaf model states, `@RequiredScope`); this service is the version- and
 * parameter-aware resolution both surfaces call. It lives in `templates` because rendering is
 * the heavy collaborator: the module already depends on `pipeline-contract` (repository,
 * binder, node model) and owns [WorkspaceTemplateEngines].
 *
 * ## Which version (037 E5)
 *
 * A pipeline may hold a RELEASED `current_version` and a DRAFT at `current_version + 1`
 * (versioning §3). An agent debugging is, by 035's own D4, almost always working on the draft
 * it just wrote — so [resolve] with no requested version takes **the DRAFT if one exists, else
 * the current released version**, and every outcome carries the [PipelineVersionDetail] it
 * resolved so the caller can always state which version and status it looked at. Defaulting to
 * the released version would have the agent debug stale code and be told nothing — a silent
 * wrong answer. The editor's panel takes the same default through this service, so the two
 * surfaces cannot disagree about which body an agent is looking at.
 *
 * ## The `:name` bind gate (042)
 *
 * A rendered template references declared parameters as `:name` (interpolating parameter
 * VALUES is refused at save). [NodeSqlResolution.Rendered] carries the translation of that
 * form into positional `?` + ordered values — the same translation `dag`'s internal
 * `SqlBindTranslator` performs for the executor. It is re-implemented here, not shared: that
 * object is `internal` to `dag` and the 037 fence froze `dag` to the `ResultRowReader` move —
 * the duplication is deliberate, fenced, and rides the same Spring [NamedParameterUtils], so
 * the semantics cannot fork. A `:name` the context does not declare raises the catalogued
 * `pipeline.node.sql_parameter_missing` BEFORE anything executes — a missing value bound as
 * null would be wrong data, not an error (042 C2).
 *
 * ## The deployment's values (#1245)
 *
 * A node may read [org]'s keys and the platform keys without declaring them (pipeline-contract §7.2), so one snapshot of
 * both is taken per [resolve] and the bound (or sample) values are laid over it — the run's own merge (`RunContext`).
 * The directives and the binds read the same map. [org] has no default: a caller that cannot name its deployment must
 * not resolve another one's.
 */
class NodeSqlResolver(
    private val pipelines: PipelineRepository,
    private val templates: TemplateRepository,
    private val engines: WorkspaceTemplateEngines,
    private val org: OrgContext,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val deserializer = PipelineDeserializer()

    /** The template reads of 178b go through the façade: a hidden or DRAFT template version is absent under a narrowing lens. */
    private val templateReads = TemplateService(templates)

    /**
     * Resolves [nodeId] of pipeline [pipelineId] in [workspaceId] to rendered SQL.
     *
     * @param requestedVersion the version to read; null means the E5 default (draft if one
     *   exists, else the current released version).
     * @param parameterInputs §6.3 wire-JSON overrides; null means none supplied (required
     *   parameters fall back to the §12.6 dry-render sample context, labelled).
     * @param pipelineLens the caller's pipeline lens (178b): under a narrowing lens the ONLY
     *   version that resolves is a RELEASED one — the default is the current release, never
     *   the draft, and a requested version that is not RELEASED is exactly an absent version.
     * @param templateLens the caller's template lens (178b): the pinned template version is
     *   read through `TemplateService` with it before anything renders, so a hidden or DRAFT
     *   template version is the same `TemplateMissing` an unknown one is.
     * @param sampleWriterKeys when true (the lake reference scanner, #1256), every key a node of
     *   the pipeline writes (CALCULATOR `context_key`, value-mode SCRIPT `context_key`) that is
     *   not supplied takes its §12.6 sample from [ParameterBinder.sampleContext] on the `Bound`
     *   path — over the deployment values (never the deployment's value) and under supplied inputs.
     *   Default false keeps single-node preview and `pipelines_execute_node` unchanged.
     * @throws NoSuchElementException unknown pipeline or version — the caller's surface maps
     *   it (404 in REST, the not-found code in MCP).
     */
    @Suppress("LongParameterList") // two lenses beside the five reads; a holder would exist only to be counted
    fun resolve(
        workspaceId: UUID,
        pipelineId: UUID,
        nodeId: String,
        requestedVersion: Int?,
        parameterInputs: Map<String, JsonNode>?,
        pipelineLens: ReadLens,
        templateLens: ReadLens,
        sampleWriterKeys: Boolean = false,
    ): NodeSqlResolution {
        val detail = resolveVersionDetail(workspaceId, pipelineId, requestedVersion, pipelineLens)
        val body =
            pipelines.findVersionBody(workspaceId, pipelineId, detail.version)
                ?: throw NoSuchElementException("Pipeline $pipelineId version ${detail.version} body not found")
        // Through the façade with the caller's lens (178b): a template version the lens does not admit — hidden by name, or
        // a DRAFT — is `TemplateMissing`, exactly as an unknown one, BEFORE the engine is asked to render it.
        val source =
            RenderSource(
                facts = { ref ->
                    templateReads.lookupVersion(workspaceId, templateLens, ref.id, ref.version)?.let { TemplateFacts(it.dialect, it.type) }
                },
                engine = { engines.engineFor(workspaceId) },
            )
        return resolveNode(source, detail, deserializer.readOrThrow(body), nodeId, parameterInputs.orEmpty(), sampleWriterKeys)
    }

    /**
     * [resolve] for a [pipeline] no runtime row holds (#1291 R3-D3: a staged promotion release the lake scan judges): the
     * same steps over a caller-owned [registry] and [engine], with no parameter inputs and every writer key sampled, so the
     * SQL judged is the SQL the stored scan would render. Reads no pipeline row; [detail] names the release for the outcome.
     */
    fun resolveUnstored(
        detail: PipelineVersionDetail,
        pipeline: Pipeline,
        nodeId: String,
        registry: TemplateRegistry,
        engine: TemplateEngine,
    ): NodeSqlResolution =
        resolveNode(
            source =
                RenderSource(
                    facts = { ref -> registry.lookup(ref.id, ref.version)?.let { TemplateFacts(it.dialect, it.type) } },
                    engine = { engine },
                ),
            detail = detail,
            pipeline = pipeline,
            nodeId = nodeId,
            parameterInputs = emptyMap(),
            sampleWriterKeys = true,
        )

    /** Where one resolution reads a template's facts and which engine renders it. */
    private class RenderSource(
        val facts: (TemplateRef) -> TemplateFacts?,
        val engine: () -> TemplateEngine,
    )

    private class TemplateFacts(
        val dialect: Dialect?,
        val type: TemplateType,
    )

    @Suppress("LongParameterList") // the render source rides beside the five values a resolution needs
    private fun resolveNode(
        source: RenderSource,
        detail: PipelineVersionDetail,
        pipeline: Pipeline,
        nodeId: String,
        parameterInputs: Map<String, JsonNode>,
        sampleWriterKeys: Boolean,
    ): NodeSqlResolution {
        val node = pipeline.node(nodeId) ?: return NodeSqlResolution.NodeMissing(detail, nodeId)

        // Node.template is NEVER null — Node.fromJson binds `template ?: TemplateRef()`, whose
        // defaults are id = "", version = 0 — so a null check cannot fire and the "no template"
        // state is PIPELINE nodes only (contract §4.6 requires template everywhere else).
        // Branch on the type / the blank id, never on null.
        if (node.type == NodeType.PIPELINE || node.template.id.isBlank()) {
            return NodeSqlResolution.ChildPipeline(detail, node.pipeline?.name ?: "", node.pipeline?.version ?: 0)
        }

        // The calculator outputs ride the binder too (078 A5): a supplied `context_key` binds
        // here exactly as it does at execute time, and the sample context the rejected path
        // renders with covers the calculator keys by output type — one derivation, so the
        // debug panel and the executor cannot disagree about which keys are legal inputs.
        val deployment = deploymentValues(pipeline)
        val binder = ParameterBinder(pipeline.parameters, pipeline.calculatorOutputs(), scriptKeys = pipeline.scriptOutputKeys())
        return when (val binding = binder.bind(parameterInputs)) {
            is ParameterBindingResult.Bound -> {
                val context = boundContext(pipeline, deployment, binder, binding.context.asMap(), sampleWriterKeys)
                render(source, detail, node, context, sampled = emptyList())
            }

            is ParameterBindingResult.Rejected -> {
                rejected(source, detail, node, deployment, binder, binding.failures)
            }
        }
    }

    /**
     * Context for the `Bound` path: when [sampleWriterKeys] is enabled (#1256), unsupplied keys written by CALCULATOR
     * or value-mode SCRIPT nodes take their §12.6 sample from [binder] over [deployment] and under [bound] so supplied
     * inputs still win and optional declared parameters with no default remain null.
     */
    private fun boundContext(
        pipeline: Pipeline,
        deployment: Map<String, Any?>,
        binder: ParameterBinder,
        bound: Map<String, Any?>,
        sampleWriterKeys: Boolean,
    ): Map<String, Any?> {
        if (!sampleWriterKeys) return deployment + bound
        val writerKeys = pipeline.calculatorOutputs().keys + pipeline.scriptOutputKeys()
        val writerSamples = binder.sampleContext().filterKeys { it in writerKeys }
        return deployment + writerSamples + bound
    }

    /**
     * The deployment tiers for one resolution, minus every key a node of [pipeline] writes: the run reads the writer's
     * value there, so an unsupplied one stays missing rather than answering with the deployment's.
     */
    private fun deploymentValues(pipeline: Pipeline): Map<String, Any?> =
        ContextKeys.deploymentValues(org, startedAt = clock.instant()) -
            (pipeline.calculatorOutputs().keys + pipeline.scriptOutputKeys())

    /**
     * The E5 version pick: explicit → that version; absent → draft-if-exists, else current
     * released. Under a narrowing [pipelineLens] (178b) the draft branch does not exist and an
     * explicit version that is not RELEASED is thrown exactly as an unknown one — the same
     * `NoSuchElementException`, so a status cannot be probed by number.
     */
    private fun resolveVersionDetail(
        workspaceId: UUID,
        pipelineId: UUID,
        requestedVersion: Int?,
        pipelineLens: ReadLens,
    ): PipelineVersionDetail {
        val explicit =
            requestedVersion?.let {
                pipelines
                    .findVersionDetail(workspaceId, pipelineId, it)
                    ?.takeIf { detail -> pipelineLens.isEverything || detail.status == PipelineVersionStatus.RELEASED }
                    ?: throw NoSuchElementException("Pipeline $pipelineId has no version $it")
            }
        return explicit
            ?: (if (pipelineLens.isEverything) pipelines.findDraftDetail(workspaceId, pipelineId) else null)
            ?: pipelines.findCurrentVersionDetail(workspaceId, pipelineId)
            ?: throw NoSuchElementException("Pipeline $pipelineId not found")
    }

    /**
     * The context outcomes of §8.3: a supplied override that failed §6.3 coercion is named and
     * NOTHING is rendered (SQL built from a value the executor would refuse is worse than no
     * SQL); every remaining failure is an unsupplied REQUIRED parameter, so the §12.6
     * dry-render sample context renders instead, labelled with what was sampled.
     */
    @Suppress("LongParameterList") // the render source rides beside the five values the two outcomes need
    private fun rejected(
        source: RenderSource,
        detail: PipelineVersionDetail,
        node: Node,
        deployment: Map<String, Any?>,
        binder: ParameterBinder,
        failures: List<ValidationFailure>,
    ): NodeSqlResolution {
        val coercionFailures = failures.filter { it.code == PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE }
        if (coercionFailures.isNotEmpty()) {
            return NodeSqlResolution.ParameterRejected(
                detail,
                coercionFailures.map {
                    NodeSqlResolution.ParameterRejected.RejectedParameter(
                        parameter = it.details["parameter"]?.toString() ?: "",
                        message = it.message,
                    )
                },
            )
        }
        val sampled = failures.mapNotNull { it.details["parameter"]?.toString() }
        return render(source, detail, node, deployment + binder.sampleContext(), sampled)
    }

    private fun render(
        source: RenderSource,
        detail: PipelineVersionDetail,
        node: Node,
        context: Map<String, Any?>,
        sampled: List<String>,
    ): NodeSqlResolution {
        val ref = node.template
        val templateVersion =
            source.facts(ref)
                ?: return NodeSqlResolution.TemplateMissing(detail, ref.id, ref.version)
        return try {
            val sql = source.engine().render(ref, context)
            val (positionalSql, bindValues) = translateBinds(sql, context, ref)
            // A node-referenced template is 'sql' (reference legality, 046 §7), so its version
            // carries a dialect by the chk_type_dialect invariant; the null branch is the
            // fail-closed read of a row that invariant says cannot exist — refused, never
            // rendered as if it targeted some guessed dialect.
            val dialect =
                templateVersion.dialect
                    ?: return NodeSqlResolution.RenderFailed(
                        detail,
                        "Template '${ref.key.truncateForError()}' has type '${templateVersion.type.wire}' " +
                            "and no dialect; only type 'sql' templates can render node SQL.",
                    )
            NodeSqlResolution.Rendered(
                version = detail,
                node = node,
                templateId = ref.id,
                templateVersion = ref.version,
                dialect = dialect,
                sql = sql,
                positionalSql = positionalSql,
                bindValues = bindValues,
                contextValues = context,
                sampledParameters = sampled,
            )
        } catch (e: TemplateRenderException) {
            NodeSqlResolution.RenderFailed(detail, e.message ?: "The template could not be rendered.")
        }
    }

    /**
     * `:name` → `?` + ordered values (042). The same Spring [NamedParameterUtils] translation
     * the executor's internal `SqlBindTranslator` performs — see the class KDoc for why it is
     * re-implemented rather than shared. A name with NO registered key throws
     * `InvalidDataAccessApiUsageException` instead of binding null; that is the 042 C2 gate and
     * becomes the catalogued `pipeline.node.sql_parameter_missing`.
     */
    private fun translateBinds(
        sql: String,
        values: Map<String, Any?>,
        ref: TemplateRef,
    ): Pair<String, List<Any?>> =
        try {
            NamedParameterUtils.substituteNamedParameters(sql, MapSqlParameterSource(values)) to
                NamedParameterUtils.buildValueArray(sql, values).toList()
        } catch (e: InvalidDataAccessApiUsageException) {
            throw DatapipelinesException(
                code = PipelineErrorCodes.Node.SQL_PARAMETER_MISSING,
                message = "The rendered SQL of template '${ref.id}' references a bind parameter the pipeline does not declare.",
                details = mapOf("template_id" to ref.id),
                cause = e,
            )
        }
}
