package co.datapipelines.application.pages

import co.datapipelines.application.endpoints.EndpointBodyContract
import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.datasources.AuthorityLossReason
import co.datapipelines.datasources.DatasourceGraphFacts
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.datasources.ExpectedDatasourceIncarnation
import co.datapipelines.executor.ExecutionTemplatePins
import co.datapipelines.pages.CallerKind
import co.datapipelines.pages.ColumnFact
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRejection
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PipelineParameter
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.CallerNodeResolver
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeSource
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineNodeRef
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ResolvedPipeline
import co.datapipelines.pipeline.ScriptContractView
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.referencedContextKeys
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateSnapshot
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.templates.capturedTemplates
import co.datapipelines.typesystem.LogicalType
import org.springframework.dao.DataAccessException
import java.sql.SQLException
import java.util.UUID

/** Resolved immutable pipeline graph ready for Pages describe, grant checks, or unrecorded execution (#1352 A1). */
@Suppress("LongParameterList")
class AdmittedPagesGraph(
    val rootPipelineId: UUID,
    val rootVersion: Int,
    val rootBodyHash: String,
    val rootPipeline: Pipeline,
    val callerKind: CallerKind,
    val parameters: List<PipelineParameter>,
    val pagingEvidence: Set<String>,
    val columns: List<ColumnFact>?,
    val pipelinesByRef: Map<PipelineNodeRef, ResolvedPipelineNode>,
    val templatesByRef: Map<TemplateRef, TemplateVersion>,
    val persistentSources: Map<String, DatasourceGraphFacts>,
    val templateSnapshot: TemplateSnapshot,
) {
    /** Exact transitive set of persistent `(name, incarnation_id)` identities for grant checking. */
    fun transitiveSources(): Set<ExpectedDatasourceIncarnation> =
        persistentSources.values.mapTo(linkedSetOf()) { ExpectedDatasourceIncarnation(it.name, it.incarnationId) }

    fun executionTemplatePins(): ExecutionTemplatePins =
        ExecutionTemplatePins(templateSnapshot) { ref ->
            val version =
                checkNotNull(templatesByRef[ref]) {
                    "Template pin ${ref.id}@${ref.version} was not in the admitted Pages closure"
                }
            check(version.status == PipelineVersionStatus.RELEASED) {
                "Template pin ${ref.id}@${ref.version} is not RELEASED"
            }
        }
}

/** One resolved pipeline node in a Pages graph closure. */
data class ResolvedPipelineNode(
    val pipelineId: UUID,
    val name: String,
    val version: Int,
    val status: PipelineVersionStatus,
    val bodyHash: String,
    val writesManagedLake: Boolean,
    val callerOutputJson: String?,
    val pipeline: Pipeline,
)

/** Grant scope verified before serving or approving a Pages pipeline binding (#1352 A1). */
data class PagesGrantExpectation(
    val site: String,
    val audience: String,
    val pipelinePin: DesignPin,
    val shapePin: DesignPin,
    val projection: Map<String, String>,
    val predicate: String?,
    val approvedSources: Set<ExpectedDatasourceIncarnation>,
)

/** Result of resolving and admitting a pipeline graph for Pages. */
sealed interface GraphAdmissionResult {
    data class Admitted(
        val graph: AdmittedPagesGraph,
    ) : GraphAdmissionResult

    data class Rejected(
        val reason: DescribeRejection,
        val message: String,
    ) : GraphAdmissionResult

    data class AuthorityLost(
        val reason: AuthorityLossReason,
        val message: String,
    ) : GraphAdmissionResult

    data object ProviderUnavailable : GraphAdmissionResult
}

/**
 * Pages-only graph admission and metadata describe (#1352 A1).
 *
 * Applies the shared [ReadOnlyPipelineRule] untouched, then layers Pages-only restrictions at every depth:
 * - Refuses lake delivery (`node.delivery != null` or `writesManagedLake`) at any depth.
 * - Refuses any `PIPELINE`, `SCRIPT`, or `DQL` `output.target` outside [ReadOnlyPipelineRule.READ_ONLY_TARGETS],
 *   checking each `PIPELINE` wrapper BEFORE descending.
 * - Applies [EndpointBodyContract.of] at every depth and refuses [EndpointBodyContract.Mode.REQUIRED].
 * - Preserves output-less helpers, `CALCULATOR` nodes, and `tempdb` `DDL`/`DML`.
 * - Resolves every transitive pipeline, template, import, and workspace-visible persistent datasource fact.
 * - Proves paging-input consumption via [Pipeline.referencedContextKeys] and [TemplateDryRenderer.bindReading] `BINDS`,
 *   tracing child `PIPELINE` arguments back to declared root inputs.
 * - Resolves caller columns via [CallerNodeResolver.resolve]: SCRIPT contract for SCRIPT, outer `caller_output_json`
 *   (or deferred null when absent) for SQL/PIPELINE callers.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class PagesGraphAdmission(
    private val pipelines: PipelineRepository,
    private val templates: TemplateRepository,
    private val datasources: DatasourceRepository,
    private val dryRenderer: TemplateDryRenderer,
    private val readOnlyRule: ReadOnlyPipelineRule,
    private val maxCompositionDepth: Int,
    private val allowDraftForAuthoring: () -> Boolean = { false },
    private val deserializer: PipelineDeserializer = PipelineDeserializer(),
    private val customPipelineLoader: ((UUID, String, Int) -> ResolvedPipelineNode?)? = null,
) {
    /** Returns a copy with an isolated pipeline loader (e.g. downstream-only SCRIPT target verification). */
    fun withCustomPipelineLoader(loader: (UUID, String, Int) -> ResolvedPipelineNode?): PagesGraphAdmission =
        PagesGraphAdmission(
            pipelines = pipelines,
            templates = templates,
            datasources = datasources,
            dryRenderer = dryRenderer,
            readOnlyRule = readOnlyRule,
            maxCompositionDepth = maxCompositionDepth,
            allowDraftForAuthoring = allowDraftForAuthoring,
            deserializer = deserializer,
            customPipelineLoader = loader,
        )

    /** Implements `SourceReader.describe` with zero executions and zero execution-admission requests. */
    fun describe(request: DescribeRequest): DescribeOutcome {
        val workspaceId =
            parseUuid(request.workspaceId)
                ?: return DescribeOutcome.Rejected(DescribeRejection.UNRESOLVED_PIN, "Invalid workspace identifier")
        val requireReleased = request.purpose != ReadPurpose.DESIGN_VALIDATION || !allowDraftForAuthoring() || request.pipeline.released
        return when (val result = resolveGraph(workspaceId, request.pipeline, requireReleased)) {
            is GraphAdmissionResult.Admitted -> {
                val g = result.graph
                DescribeOutcome.Described(
                    callerKind = g.callerKind,
                    parameters = g.parameters,
                    evidence = g.pagingEvidence,
                    columns = g.columns,
                )
            }

            is GraphAdmissionResult.Rejected -> {
                DescribeOutcome.Rejected(result.reason, result.message)
            }

            is GraphAdmissionResult.AuthorityLost -> {
                DescribeOutcome.Rejected(DescribeRejection.UNRESOLVED_PIN, result.message)
            }

            GraphAdmissionResult.ProviderUnavailable -> {
                DescribeOutcome.ProviderUnavailable
            }
        }
    }

    /** Verifies exact equality of transitive `(name, incarnation_id)` set and grant scope (#1352 A1). */
    fun verifyGrant(
        workspaceId: UUID,
        expected: PagesGrantExpectation,
        actualSite: String,
        actualAudience: String,
        actualShapePin: DesignPin,
        actualProjection: Map<String, String>,
        actualPredicate: String?,
    ): GraphAdmissionResult {
        val scopeMatches =
            expected.site == actualSite &&
                expected.audience == actualAudience &&
                expected.shapePin == actualShapePin &&
                expected.projection == actualProjection &&
                expected.predicate == actualPredicate
        if (!scopeMatches) {
            return GraphAdmissionResult.Rejected(
                DescribeRejection.UNRESOLVED_PIN,
                "Grant scope does not match approved site/shape/projection",
            )
        }
        val admitted = resolveGraph(workspaceId, expected.pipelinePin, requireReleased = true)
        if (admitted !is GraphAdmissionResult.Admitted) return admitted
        val liveSources = admitted.graph.transitiveSources()
        if (liveSources != expected.approvedSources) {
            return GraphAdmissionResult.Rejected(
                DescribeRejection.UNRESOLVED_PIN,
                "Transitive datasource incarnations do not match the approved grant",
            )
        }
        return admitted
    }

    /** Resolves and validates the complete transitive graph for [pin] in [workspaceId]. */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    fun resolveGraph(
        workspaceId: UUID,
        pin: DesignPin,
        requireReleased: Boolean,
    ): GraphAdmissionResult = resolveGraphInternal(workspaceId, pin, requireReleased, approvedSources = null)

    /**
     * Resolves and validates the complete transitive graph for an admitted live or selection-probe read (#1352-r2.1).
     * Any root or nested persistent datasource missing from [approvedSources], missing from live workspace-visible
     * `findVisibleGraphFacts`, or carrying a stale `incarnationId` yields [GraphAdmissionResult.AuthorityLost]
     * (`STALE_OR_MISSING_SOURCE`) rather than `Rejected` (`BINDING_DEFECT`).
     */
    fun resolveForRead(
        workspaceId: UUID,
        pin: DesignPin,
        approvedSources: Map<String, UUID>,
    ): GraphAdmissionResult = resolveGraphInternal(workspaceId, pin, requireReleased = true, approvedSources = approvedSources)

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private fun resolveGraphInternal(
        workspaceId: UUID,
        pin: DesignPin,
        requireReleased: Boolean,
        approvedSources: Map<String, UUID>?,
    ): GraphAdmissionResult {
        val walked =
            when (val w = walkPipelines(workspaceId, pin, requireReleased)) {
                is WalkResult.Ok -> w
                is WalkResult.Rejected -> return GraphAdmissionResult.Rejected(w.reason, w.message)
                WalkResult.Unavailable -> return GraphAdmissionResult.ProviderUnavailable
            }
        val rootNode = walked.root
        if (rootNode.bodyHash != pin.digest) {
            return GraphAdmissionResult.Rejected(DescribeRejection.UNRESOLVED_PIN, "Pipeline digest does not match pin")
        }
        checkSharedReadOnly(workspaceId, walked)?.let { return it }

        val templateClosure =
            when (val tc = resolveTemplateClosure(workspaceId, walked.pipelines.values, requireReleased)) {
                is TemplateWalkResult.Ok -> tc
                is TemplateWalkResult.Rejected -> return GraphAdmissionResult.Rejected(tc.reason, tc.message)
                TemplateWalkResult.Unavailable -> return GraphAdmissionResult.ProviderUnavailable
            }
        val sourceFacts =
            when (val sf = resolvePersistentSources(workspaceId, walked.pipelines.values, approvedSources)) {
                is SourcesResult.Ok -> sf.facts
                is SourcesResult.Rejected -> return GraphAdmissionResult.Rejected(sf.reason, sf.message)
                is SourcesResult.AuthorityLost -> return GraphAdmissionResult.AuthorityLost(sf.reason, sf.message)
                SourcesResult.Unavailable -> return GraphAdmissionResult.ProviderUnavailable
            }
        return finishGraphAdmission(workspaceId, walked, templateClosure, sourceFacts)
    }

    private fun finishGraphAdmission(
        workspaceId: UUID,
        walked: WalkResult.Ok,
        templateClosure: TemplateWalkResult.Ok,
        sourceFacts: Map<String, DatasourceGraphFacts>,
    ): GraphAdmissionResult {
        val rootNode = walked.root
        val callerOutcome = resolveCallerColumns(workspaceId, rootNode)
        if (callerOutcome !is CallerOutcome.Ok) {
            return when (callerOutcome) {
                is CallerOutcome.Rejected -> GraphAdmissionResult.Rejected(callerOutcome.reason, callerOutcome.message)
                CallerOutcome.Unavailable -> GraphAdmissionResult.ProviderUnavailable
            }
        }
        val evidence = computePagingEvidence(workspaceId, walked, templateClosure.snapshot)
        val params =
            rootNode.pipeline.parameters.entries.mapNotNull { (name, param) ->
                val pagesType = logicalToPagesType(param.type) ?: return@mapNotNull null
                PipelineParameter(name = name, type = pagesType, nullable = !param.required)
            }
        return GraphAdmissionResult.Admitted(
            AdmittedPagesGraph(
                rootPipelineId = rootNode.pipelineId,
                rootVersion = rootNode.version,
                rootBodyHash = rootNode.bodyHash,
                rootPipeline = rootNode.pipeline,
                callerKind = callerOutcome.callerKind,
                parameters = params,
                pagingEvidence = evidence,
                columns = callerOutcome.columns,
                pipelinesByRef = walked.pipelines,
                templatesByRef = templateClosure.versions,
                persistentSources = sourceFacts,
                templateSnapshot = templateClosure.snapshot,
            ),
        )
    }

    /** Runtime Pages-only node admission callback usable by `UnrecordedExecuteRequest.pipelineAdmission`. */
    fun checkPipelinePagesRules(pipeline: Pipeline): String? {
        if (EndpointBodyContract.of(pipeline).mode == EndpointBodyContract.Mode.REQUIRED) {
            return "Pipeline '${pipeline.name}' requires a request body, which Pages does not admit"
        }
        for (node in pipeline.nodes) {
            checkNodePagesRules(node)?.let { return it }
        }
        return null
    }

    private sealed interface WalkResult {
        data class Ok(
            val root: ResolvedPipelineNode,
            val pipelines: Map<PipelineNodeRef, ResolvedPipelineNode>,
        ) : WalkResult

        data class Rejected(
            val reason: DescribeRejection,
            val message: String,
        ) : WalkResult

        data object Unavailable : WalkResult
    }

    private data class StackFrame(
        val ref: PipelineNodeRef,
        val depth: Int,
    )

    @Suppress("ReturnCount")
    private fun walkPipelines(
        workspaceId: UUID,
        rootPin: DesignPin,
        requireReleased: Boolean,
    ): WalkResult {
        val resolved = linkedMapOf<PipelineNodeRef, ResolvedPipelineNode>()
        val expandedDepth = hashMapOf<PipelineNodeRef, Int>()
        val rootRef = PipelineNodeRef(rootPin.name, rootPin.version)
        val stack = ArrayDeque<StackFrame>()
        stack.addLast(StackFrame(rootRef, 1))

        while (stack.isNotEmpty()) {
            val frame = stack.removeLast()
            val step = visitPipelineFrame(workspaceId, frame, requireReleased, resolved, expandedDepth, stack)
            if (step != null) return step
        }
        return WalkResult.Ok(resolved.getValue(rootRef), resolved)
    }

    @Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod")
    private fun visitPipelineFrame(
        workspaceId: UUID,
        frame: StackFrame,
        requireReleased: Boolean,
        resolved: MutableMap<PipelineNodeRef, ResolvedPipelineNode>,
        expandedDepth: MutableMap<PipelineNodeRef, Int>,
        stack: ArrayDeque<StackFrame>,
    ): WalkResult? {
        if (frame.depth > maxCompositionDepth) {
            return WalkResult.Rejected(DescribeRejection.UNRESOLVED_PIN, "Pipeline composition exceeds maximum depth $maxCompositionDepth")
        }
        val node =
            resolved[frame.ref] ?: when (val loaded = loadPipelineNode(workspaceId, frame.ref)) {
                is LoadNodeResult.Found -> {
                    loaded.node.also { resolved[frame.ref] = it }
                }

                LoadNodeResult.NotFound -> {
                    return WalkResult.Rejected(
                        DescribeRejection.UNRESOLVED_PIN,
                        "Pipeline '${frame.ref.name}@${frame.ref.version}' not found",
                    )
                }

                LoadNodeResult.Malformed -> {
                    return WalkResult.Rejected(
                        DescribeRejection.MALFORMED_RECORD,
                        "Pipeline '${frame.ref.name}@${frame.ref.version}' body is malformed",
                    )
                }

                LoadNodeResult.Unavailable -> {
                    return WalkResult.Unavailable
                }
            }
        validateWalkedPipelineNode(frame.ref, node, requireReleased)?.let { return it }
        if ((expandedDepth[frame.ref] ?: 0) >= frame.depth) return null
        expandedDepth[frame.ref] = frame.depth
        for (childNode in node.pipeline.nodes.filter { it.type == NodeType.PIPELINE }) {
            val childRef =
                childNode.pipeline
                    ?: return WalkResult.Rejected(DescribeRejection.MALFORMED_RECORD, "PIPELINE node '${childNode.id}' lacks a reference")
            stack.addLast(StackFrame(childRef, frame.depth + 1))
        }
        return null
    }

    private fun validateWalkedPipelineNode(
        ref: PipelineNodeRef,
        node: ResolvedPipelineNode,
        requireReleased: Boolean,
    ): WalkResult.Rejected? =
        when {
            node.status == PipelineVersionStatus.DISCARDED -> {
                WalkResult.Rejected(DescribeRejection.UNRESOLVED_PIN, "Pipeline '${ref.name}@${ref.version}' is discarded")
            }

            requireReleased && node.status != PipelineVersionStatus.RELEASED -> {
                WalkResult.Rejected(DescribeRejection.UNRESOLVED_PIN, "Pipeline '${ref.name}@${ref.version}' is not RELEASED")
            }

            node.writesManagedLake -> {
                WalkResult.Rejected(DescribeRejection.UNRESOLVED_PIN, "Pipeline '${ref.name}@${ref.version}' writes to a managed lake")
            }

            else -> {
                checkPipelinePagesRules(node.pipeline)?.let { WalkResult.Rejected(DescribeRejection.UNRESOLVED_PIN, it) }
            }
        }

    private fun checkNodePagesRules(node: Node): String? {
        if (node.delivery != null) {
            return "Node '${node.id}' declares lake delivery, which Pages refuses"
        }
        val target = node.output?.target
        if (target != null && node.type in TARGET_CHECKED_TYPES && target !in ReadOnlyPipelineRule.READ_ONLY_TARGETS) {
            return "Node '${node.id}' (${node.type.wire}) has output.target '${target.wire}', outside READ_ONLY_TARGETS"
        }
        return null
    }

    private fun checkSharedReadOnly(
        workspaceId: UUID,
        walked: WalkResult.Ok,
    ): GraphAdmissionResult.Rejected? {
        val fallback =
            PipelineResolver { ws, name, version ->
                if (ws != workspaceId) return@PipelineResolver null
                walked.pipelines[PipelineNodeRef(name, version)]?.let { n ->
                    ResolvedPipeline(
                        pipeline = n.pipeline,
                        entityDiscarded = false,
                        versionStatus = n.status,
                        callerOutputJson = n.callerOutputJson,
                    )
                }
            }
        val verdict = readOnlyRule.check(walked.root.pipeline, workspaceId, fallbackResolver = fallback)
        if (!verdict.isValid) {
            return GraphAdmissionResult.Rejected(
                DescribeRejection.UNRESOLVED_PIN,
                verdict.failures.firstOrNull()?.message ?: "Pipeline is not read-only",
            )
        }
        return null
    }

    private sealed interface LoadNodeResult {
        data class Found(
            val node: ResolvedPipelineNode,
        ) : LoadNodeResult

        data object NotFound : LoadNodeResult

        data object Malformed : LoadNodeResult

        data object Unavailable : LoadNodeResult
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun loadPipelineNode(
        workspaceId: UUID,
        ref: PipelineNodeRef,
    ): LoadNodeResult {
        if (customPipelineLoader != null) {
            return try {
                val loaded = customPipelineLoader.invoke(workspaceId, ref.name, ref.version)
                if (loaded == null) LoadNodeResult.NotFound else LoadNodeResult.Found(loaded)
            } catch (e: Exception) {
                if (isMetadataOutage(e)) LoadNodeResult.Unavailable else LoadNodeResult.Malformed
            }
        }
        return try {
            val record = pipelines.findByNameAnyStatus(workspaceId, ref.name) ?: return LoadNodeResult.NotFound
            val snapshot = pipelines.findExecutionSnapshot(workspaceId, record.id, ref.version) ?: return LoadNodeResult.NotFound
            val detail = pipelines.findVersionDetail(workspaceId, record.id, ref.version)
            val pipeline =
                try {
                    deserializer.readOrThrow(snapshot.bodyJson)
                } catch (_: Exception) {
                    return LoadNodeResult.Malformed
                }
            LoadNodeResult.Found(
                ResolvedPipelineNode(
                    pipelineId = record.id,
                    name = record.name,
                    version = ref.version,
                    status = snapshot.status,
                    bodyHash = snapshot.bodyHash,
                    writesManagedLake = snapshot.writesManagedLake,
                    callerOutputJson = detail?.callerOutputJson,
                    pipeline = pipeline,
                ),
            )
        } catch (e: Exception) {
            if (isMetadataOutage(e)) LoadNodeResult.Unavailable else LoadNodeResult.Malformed
        }
    }

    private sealed interface TemplateWalkResult {
        data class Ok(
            val versions: Map<TemplateRef, TemplateVersion>,
            val snapshot: TemplateSnapshot,
        ) : TemplateWalkResult

        data class Rejected(
            val reason: DescribeRejection,
            val message: String,
        ) : TemplateWalkResult

        data object Unavailable : TemplateWalkResult
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun resolveTemplateClosure(
        workspaceId: UUID,
        pipelineNodes: Collection<ResolvedPipelineNode>,
        requireReleased: Boolean,
    ): TemplateWalkResult {
        val versions = linkedMapOf<TemplateRef, TemplateVersion>()
        val queue = ArrayDeque<TemplateRef>()
        for (p in pipelineNodes) {
            for (n in p.pipeline.nodes) {
                if (n.type in TEMPLATE_NODE_TYPES) {
                    queue.addLast(n.template)
                }
            }
        }
        while (queue.isNotEmpty()) {
            val ref = queue.removeFirst()
            if (ref in versions) continue
            val version =
                try {
                    templates.lookupVersion(workspaceId, ref.id, ref.version)
                } catch (e: Exception) {
                    if (isMetadataOutage(e)) return TemplateWalkResult.Unavailable
                    return TemplateWalkResult.Rejected(DescribeRejection.MALFORMED_RECORD, "Template '${ref.id}@${ref.version}' unreadable")
                } ?: return TemplateWalkResult.Rejected(DescribeRejection.UNRESOLVED_PIN, "Template '${ref.id}@${ref.version}' not found")

            if (version.status == PipelineVersionStatus.DISCARDED) {
                return TemplateWalkResult.Rejected(DescribeRejection.UNRESOLVED_PIN, "Template '${ref.id}@${ref.version}' is discarded")
            }
            if (requireReleased && version.status != PipelineVersionStatus.RELEASED) {
                return TemplateWalkResult.Rejected(DescribeRejection.UNRESOLVED_PIN, "Template '${ref.id}@${ref.version}' is not RELEASED")
            }
            versions[ref] = version
            for (imp in version.imports) {
                queue.addLast(TemplateRef(imp.id, imp.version))
            }
        }
        return TemplateWalkResult.Ok(versions, capturedTemplates(workspaceId, versions))
    }

    private sealed interface SourcesResult {
        data class Ok(
            val facts: Map<String, DatasourceGraphFacts>,
        ) : SourcesResult

        data class Rejected(
            val reason: DescribeRejection,
            val message: String,
        ) : SourcesResult

        data class AuthorityLost(
            val reason: AuthorityLossReason,
            val message: String,
        ) : SourcesResult

        data object Unavailable : SourcesResult
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun resolvePersistentSources(
        workspaceId: UUID,
        pipelineNodes: Collection<ResolvedPipelineNode>,
        approvedSources: Map<String, UUID>?,
    ): SourcesResult {
        val names = collectPersistentSourceNames(pipelineNodes)
        if (names.isEmpty()) return SourcesResult.Ok(emptyMap())
        if (approvedSources != null && names.any { it !in approvedSources }) {
            return SourcesResult.AuthorityLost(
                AuthorityLossReason.STALE_OR_MISSING_SOURCE,
                "Persistent source is not in approved sources",
            )
        }
        val facts =
            try {
                datasources.findVisibleGraphFacts(names, workspaceId).associateBy { it.name }
            } catch (e: Exception) {
                return if (isMetadataOutage(e)) {
                    SourcesResult.Unavailable
                } else {
                    SourcesResult.Rejected(DescribeRejection.UNRESOLVED_PIN, "Failed to resolve workspace datasources")
                }
            }
        val missing = names.filter { it !in facts }
        if (missing.isNotEmpty()) {
            return if (approvedSources != null) {
                SourcesResult.AuthorityLost(
                    AuthorityLossReason.STALE_OR_MISSING_SOURCE,
                    "Datasource(s) no longer visible in workspace",
                )
            } else {
                SourcesResult.Rejected(
                    DescribeRejection.UNRESOLVED_PIN,
                    "Datasource(s) not visible in workspace: ${missing.sorted().joinToString(", ")}",
                )
            }
        }
        if (approvedSources != null && names.any { facts.getValue(it).incarnationId != approvedSources[it] }) {
            return SourcesResult.AuthorityLost(
                AuthorityLossReason.STALE_OR_MISSING_SOURCE,
                "Datasource incarnation no longer matches approved grant",
            )
        }
        return SourcesResult.Ok(facts)
    }

    private fun collectPersistentSourceNames(pipelineNodes: Collection<ResolvedPipelineNode>): Set<String> =
        pipelineNodes
            .flatMap { it.pipeline.nodes }
            .filter { it.type in DATASOURCE_NODE_TYPES }
            .mapNotNull { (it.resolvedSource as? NodeSource.Datasource)?.name }
            .toCollection(linkedSetOf())

    private sealed interface CallerOutcome {
        data class Ok(
            val callerKind: CallerKind,
            val columns: List<ColumnFact>?,
        ) : CallerOutcome

        data class Rejected(
            val reason: DescribeRejection,
            val message: String,
        ) : CallerOutcome

        data object Unavailable : CallerOutcome
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun resolveCallerColumns(
        workspaceId: UUID,
        rootNode: ResolvedPipelineNode,
    ): CallerOutcome {
        val caller =
            try {
                CallerNodeResolver.resolve(rootNode.pipeline)
            } catch (_: Exception) {
                return CallerOutcome.Rejected(DescribeRejection.ABSENT_CALLER, "Pipeline has multiple caller nodes")
            } ?: return CallerOutcome.Rejected(DescribeRejection.ABSENT_CALLER, "Pipeline has no caller node")

        if (caller.type == NodeType.SCRIPT) {
            val contract =
                try {
                    dryRenderer.scriptContract(workspaceId, caller.template)
                } catch (e: Exception) {
                    if (isMetadataOutage(e)) return CallerOutcome.Unavailable
                    return CallerOutcome.Rejected(DescribeRejection.MALFORMED_RECORD, "Script contract unavailable")
                } ?: return CallerOutcome.Rejected(DescribeRejection.MALFORMED_RECORD, "Script caller lacks a declared contract")

            val table =
                contract.output as? ScriptContractView.Output.Table
                    ?: return CallerOutcome.Rejected(DescribeRejection.MALFORMED_RECORD, "Script caller must declare a table output")
            return CallerOutcome.Ok(CallerKind.SCRIPT, toScriptColumnFacts(table.columns))
        }
        val rawRecord = rootNode.callerOutputJson ?: return CallerOutcome.Ok(CallerKind.SQL, null)
        return parseRecordedColumns(rawRecord)
    }

    private fun toScriptColumnFacts(columns: List<ScriptContractView.Column>): List<ColumnFact> {
        val counts = columns.groupingBy { it.name }.eachCount()
        val result = mutableListOf<ColumnFact>()
        for (col in columns) {
            val pagesType = logicalToPagesType(col.type)
            if (pagesType != null) {
                result += ColumnFact(col.name, pagesType, col.nullable)
                // If another column with the same name had a non-Pages type (e.g. BINARY), emit a second entry
                // so PipelineChecks' singleOrNull() check still sees the ambiguity.
                if (counts.getValue(col.name) > 1 && columns.count { it.name == col.name && logicalToPagesType(it.type) != null } == 1) {
                    result += ColumnFact(col.name, pagesType, col.nullable)
                }
            }
        }
        return result
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun parseRecordedColumns(record: String): CallerOutcome {
        val tree =
            try {
                MAPPER.readTree(record)
            } catch (_: Exception) {
                return CallerOutcome.Rejected(DescribeRejection.MALFORMED_RECORD, "caller_output_json could not be parsed")
            }
        if (!tree.isArray) {
            return CallerOutcome.Rejected(DescribeRejection.MALFORMED_RECORD, "caller_output_json is not a JSON array")
        }
        val parsed = mutableListOf<ColumnFact>()
        for (el in tree) {
            when (val col = parseOneRecordedColumn(el)) {
                is RecordedColumnParse.Ok -> col.fact?.let(parsed::add)
                is RecordedColumnParse.Malformed -> return CallerOutcome.Rejected(DescribeRejection.MALFORMED_RECORD, col.message)
            }
        }
        return CallerOutcome.Ok(CallerKind.SQL, parsed)
    }

    private sealed interface RecordedColumnParse {
        data class Ok(
            val fact: ColumnFact?,
        ) : RecordedColumnParse

        data class Malformed(
            val message: String,
        ) : RecordedColumnParse
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun parseOneRecordedColumn(el: com.fasterxml.jackson.databind.JsonNode): RecordedColumnParse {
        if (!el.isObject) return RecordedColumnParse.Malformed("caller_output_json element is not an object")
        val name =
            el
                .get("name")
                ?.takeIf { it.isTextual }
                ?.asText()
                ?.takeIf { it.isNotBlank() }
                ?: return RecordedColumnParse.Malformed("caller_output_json column missing name")
        val typeWire =
            el
                .get("type")
                ?.takeIf { it.isTextual }
                ?.asText()
                ?.takeIf { it.isNotBlank() }
                ?: return RecordedColumnParse.Malformed("caller_output_json column missing type")
        val logical =
            try {
                LogicalType.fromWire(typeWire)
            } catch (_: Exception) {
                return RecordedColumnParse.Malformed("Unknown column type '$typeWire'")
            }
        val nullableNode = el.get("nullable")
        val nullable: Boolean? =
            when {
                nullableNode == null || nullableNode.isNull -> null
                nullableNode.isBoolean -> nullableNode.asBoolean()
                else -> return RecordedColumnParse.Malformed("Malformed nullable flag")
            }
        return RecordedColumnParse.Ok(logicalToPagesType(logical)?.let { ColumnFact(name, it, nullable) })
    }

    /**
     * Proves positive graph-use evidence for declared root parameters using `Pipeline.referencedContextKeys()` and
     * `TemplateDryRenderer.bindReading(...) == BindReading.BINDS`, tracing child `PIPELINE` arguments back to root.
     */
    private fun computePagingEvidence(
        workspaceId: UUID,
        walked: WalkResult.Ok,
        snapshot: TemplateSnapshot,
    ): Set<String> {
        val memo = hashMapOf<PipelineNodeRef, Set<String>>()
        val visiting = hashSetOf<PipelineNodeRef>()

        fun consumedIn(ref: PipelineNodeRef): Set<String> {
            memo[ref]?.let { return it }
            if (!visiting.add(ref)) return emptySet()
            val node = walked.pipelines[ref] ?: return emptySet()
            val pipeline = node.pipeline
            val declared = pipeline.parameters.keys
            val nonPipelineContextReads = nonPipelineContextReads(pipeline)
            val allReferenced = pipeline.referencedContextKeys()
            val proven = linkedSetOf<String>()

            for (param in declared) {
                val direct = param in allReferenced && param in nonPipelineContextReads
                val bound = direct || sqlTemplateBinds(workspaceId, pipeline, snapshot, param)
                if (bound || childPipelineConsumes(pipeline, param, ::consumedIn)) {
                    proven += param
                }
            }
            visiting.remove(ref)
            memo[ref] = proven
            return proven
        }

        val rootRef = PipelineNodeRef(walked.root.name, walked.root.version)
        return consumedIn(rootRef)
    }

    private fun nonPipelineContextReads(pipeline: Pipeline): Set<String> =
        pipeline.nodes
            .filter { it.type != NodeType.PIPELINE }
            .flatMapTo(linkedSetOf()) { node ->
                node.inputs
                    .orEmpty()
                    .values
                    .flatMap { value -> if (value.isArray) value.toList() else listOf(value) }
                    .filter { it.isTextual }
                    .map { it.asText() }
                    .filter { it.startsWith("$") }
                    .map { it.substring(1) }
            }

    private fun sqlTemplateBinds(
        workspaceId: UUID,
        pipeline: Pipeline,
        snapshot: TemplateSnapshot,
        param: String,
    ): Boolean =
        pipeline.nodes
            .filter { it.type in SQL_NODE_TYPES }
            .any { sqlNode ->
                val fromSnapshot = snapshot.bindReading(sqlNode.template, param)
                fromSnapshot == BindReading.BINDS || dryRenderer.bindReading(workspaceId, sqlNode.template, param) == BindReading.BINDS
            }

    private fun childPipelineConsumes(
        pipeline: Pipeline,
        rootParam: String,
        consumedInChild: (PipelineNodeRef) -> Set<String>,
    ): Boolean =
        pipeline.nodes
            .filter { it.type == NodeType.PIPELINE }
            .any { node ->
                val childRef = node.pipeline ?: return@any false
                val childConsumed = consumedInChild(childRef)
                node.parameters.orEmpty().any { (childParamName, argJson) ->
                    val match =
                        argJson
                            .takeIf { it.isTextual }
                            ?.asText()
                            ?.let(PARAMETER_REFERENCE::matchEntire)
                    match != null && match.groupValues[1] == rootParam && childParamName in childConsumed
                }
            }

    private fun isMetadataOutage(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.any { it is DataAccessException || it is SQLException }

    private fun parseUuid(raw: String): UUID? =
        try {
            UUID.fromString(raw)
        } catch (_: IllegalArgumentException) {
            null
        }

    companion object {
        private val MAPPER = PipelineJson.objectMapper()
        private val PARAMETER_REFERENCE = Regex("^\\$\\{([a-z][a-z0-9_]*)}$")
        private val TARGET_CHECKED_TYPES = setOf(NodeType.PIPELINE, NodeType.SCRIPT, NodeType.DQL)
        private val TEMPLATE_NODE_TYPES = setOf(NodeType.DQL, NodeType.DDL, NodeType.DML, NodeType.SCRIPT)
        private val SQL_NODE_TYPES = setOf(NodeType.DQL, NodeType.DDL, NodeType.DML)
        private val DATASOURCE_NODE_TYPES = setOf(NodeType.DQL, NodeType.DDL, NodeType.DML)

        fun logicalToPagesType(type: LogicalType): PagesType? = PagesType.fromWire(type.wire)
    }
}
