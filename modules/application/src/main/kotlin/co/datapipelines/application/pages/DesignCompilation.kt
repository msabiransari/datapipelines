package co.datapipelines.application.pages

import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.ExpectedDatasourceIncarnation
import co.datapipelines.datasources.ScopedCertificationBatchResult
import co.datapipelines.datasources.ScopedCertificationStatus
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileContext
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignCompiler
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignReferences
import co.datapipelines.pages.DesignResolver
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.ObjectReference
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesSourceDescriptors
import co.datapipelines.pages.PipelineResolution
import co.datapipelines.pages.ProbeRefusal
import co.datapipelines.pages.ReadOutcome
import co.datapipelines.pages.ReadRequest
import co.datapipelines.pages.ShapeResolution
import co.datapipelines.pages.SourceReader
import co.datapipelines.pages.TemporaryReason
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.typesystem.DatapipelinesException
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The provider describes no source and executes no graph until #1352 supplies a reader. */
class ClosedDesignReader : SourceReader {
    override fun describe(request: DescribeRequest): DescribeOutcome = DescribeOutcome.ProviderUnavailable

    override fun read(request: ReadRequest): ReadOutcome =
        ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, "Page source execution is unavailable")
}

/** One acquired command probe session spanning all probe slices and the final guarded release commit (#1352-r2.2). */
internal class ActiveReleaseProbeSession(
    val handle: PagesExecutionAdmissionHandle?,
    val ownsHandle: Boolean,
    val approvedSources: Map<String, UUID>,
) : AutoCloseable {
    override fun close() {
        if (ownsHandle) runCatching { handle?.close() }
    }
}

/** Reconstruct the context at each entry point, including a fresh resolver on the writer's own connection. */
@Suppress("LongParameterList")
class DesignCompilation(
    private val compiler: DesignCompiler,
    private val pipelines: PipelineRepository,
    private val reader: SourceReader,
    private val limits: DesignLimits,
    private val presentation: PagesPresentation,
    private val coordinator: PagesReadCoordinator? = null,
    private val graphAdmission: PagesGraphAdmission? = (reader as? PagesSourceReader)?.graphAdmission,
    private val datasourceRegistry: DatasourceRegistry? = (reader as? PagesSourceReader)?.datasourceRegistry,
    private val nanoClock: () -> Long = (reader as? PagesSourceReader)?.nanoClock ?: System::nanoTime,
) {
    private val effectiveCoordinator: PagesReadCoordinator
        get() =
            coordinator
                ?: PagesReadCoordinator(
                    reader = reader,
                    admission = (reader as? PagesSourceReader)?.admission ?: RefusingPagesExecutionAdmission,
                    nanoClock = nanoClock,
                    graphAdmission = graphAdmission,
                )

    fun probe(
        address: DesignAddress,
        compiled: CompileResult.Compiled,
        inputs: Map<String, String>? = null,
        approvedSources: Map<String, UUID> = emptyMap(),
    ): ProbeRefusal? {
        val activeCtx = PagesActiveReadContext.currentContext()
        val effectiveApproved = if (approvedSources.isNotEmpty()) approvedSources else activeCtx?.approvedSources.orEmpty()
        val result =
            effectiveCoordinator.probeSelection(
                PagesSelectionProbeRequest(
                    workspaceId = address.workspaceId,
                    site = activeCtx?.site ?: "pages",
                    compiled = compiled,
                    presentation = presentation,
                    approvedSources = effectiveApproved,
                    probeInputs = inputs,
                    limits = PagesReadLimits(maxProjectedBytes = limits.maxProjectedBytes),
                    externalCancelled = { activeCtx?.isCancelled() == true },
                    preAcquiredAdmission = activeCtx?.admission,
                ),
            )
        return when (result) {
            is PagesProbeResult.Passed -> null
            is PagesProbeResult.Refused -> ProbeRefusal(result.code, result.bindingId)
        }
    }

    /**
     * Validates all pageable bindings' probe inputs upfront (zero admissions on failure), acquires ONE
     * shared admission lifetime (or reuses [preAcquiredAdmission] with its original deadline), and runs
     * [PagesReadCoordinator.probeSelection] OUTSIDE any metadata transaction (#1352-r2.2).
     */
    @Suppress("LongParameterList", "ReturnCount")
    internal fun runReleaseProbe(
        address: DesignAddress,
        compiled: CompileResult.Compiled,
        probeInputs: Map<String, String>? = null,
        approvedSources: Map<String, UUID>? = null,
        preAcquiredAdmission: PagesExecutionAdmissionHandle? = null,
        onSliceDispatched: ((bindingId: String, offset: Long, admissionId: String, deadlineNanos: Long) -> Unit)? = null,
    ): ActiveReleaseProbeSession {
        val catalog = PagesSourceDescriptors.from(compiled)
        val pageable = catalog?.pipelineBindings.orEmpty().filter { it.paging != null }
        if (!PagesSourceDescriptors.acceptsProbeInputs(compiled, probeInputs)) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid page release probe inputs")
        }
        val activeCtx = PagesActiveReadContext.currentContext()
        val effectiveApproved = approvedSources ?: activeCtx?.approvedSources.orEmpty()
        if (pageable.isEmpty()) {
            return ActiveReleaseProbeSession(handle = null, ownsHandle = false, approvedSources = effectiveApproved)
        }
        val coord = effectiveCoordinator
        val probeReqTemplate =
            PagesSelectionProbeRequest(
                workspaceId = address.workspaceId,
                site = activeCtx?.site ?: catalog?.site ?: "pages",
                compiled = compiled,
                presentation = presentation,
                approvedSources = effectiveApproved,
                probeInputs = probeInputs,
                limits = PagesReadLimits(maxProjectedBytes = limits.maxProjectedBytes),
                externalCancelled = { activeCtx?.isCancelled() == true },
                onSliceDispatched = onSliceDispatched,
            )
        coord.validateProbeBindingsUpfront(probeReqTemplate, checkNotNull(catalog), pageable)?.let { throwProbeRefusal(it) }
        val inheritedHandle = preAcquiredAdmission ?: activeCtx?.admission
        val handle = inheritedHandle ?: acquireProbeHandle(coord, address.workspaceId, probeReqTemplate.site)
        val session = ActiveReleaseProbeSession(handle, ownsHandle = inheritedHandle == null, approvedSources = effectiveApproved)
        var handedOff = false
        try {
            val outcome = coord.probeSelection(probeReqTemplate.copy(preAcquiredAdmission = handle))
            if (outcome is PagesProbeResult.Refused) {
                throwProbeRefusal(outcome)
            }
            handedOff = true
            return session
        } finally {
            if (!handedOff) session.close()
        }
    }

    /**
     * Final writer-lock re-verification immediately before `repository.transition(...)` (#1352-r2.2):
     * checks admission lifetime, original monotonic deadline, live workspace-visible source incarnations,
     * and live current-generation `pages_source_certifications` across every pageable binding.
     */
    internal fun verifyFinalReleaseAuthority(
        address: DesignAddress,
        compiled: CompileResult.Compiled,
        session: ActiveReleaseProbeSession,
    ) {
        val handle = session.handle ?: return
        checkDeadlineAndAdmission(handle)
        val pageable =
            PagesSourceDescriptors
                .from(compiled)
                ?.pipelineBindings
                .orEmpty()
                .filter { it.paging != null }
        if (pageable.isEmpty()) return
        val bindingSources = resolveLiveBindingSources(address.workspaceId, pageable, session.approvedSources)
        verifyBindingCertifications(address.workspaceId, bindingSources, handle.deadlineNanos)
        checkDeadlineAndAdmission(handle)
    }

    private fun checkDeadlineAndAdmission(handle: PagesExecutionAdmissionHandle) {
        if (handle.deadlineNanos - nanoClock() <= 0L) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Page release probe deadline expired before commit")
        }
        if (!handle.isCurrent()) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Page release admission lost before commit")
        }
    }

    private fun resolveLiveBindingSources(
        workspaceId: UUID,
        pageable: List<co.datapipelines.pages.PipelineBindingDescriptor>,
        approvedSources: Map<String, UUID>,
    ): List<Pair<String, Set<ExpectedDatasourceIncarnation>>> {
        val ga = graphAdmission ?: return emptyList()
        val result = mutableListOf<Pair<String, Set<ExpectedDatasourceIncarnation>>>()
        for (binding in pageable) {
            when (val resolved = ga.resolveForRead(workspaceId, binding.pipelinePin, approvedSources)) {
                is GraphAdmissionResult.Admitted -> {
                    result += binding.id to resolved.graph.transitiveSources()
                }

                GraphAdmissionResult.ProviderUnavailable -> {
                    throw DatapipelinesException(
                        PagesErrorCodes.PAGE_UNAVAILABLE,
                        "Metadata provider unavailable at final release check",
                        mapOf("binding_id" to binding.id, "binding" to binding.id),
                    )
                }

                is GraphAdmissionResult.AuthorityLost, is GraphAdmissionResult.Rejected -> {
                    throw DatapipelinesException(
                        PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                        "Source authority lost before release commit",
                        mapOf("binding_id" to binding.id, "binding" to binding.id),
                    )
                }
            }
        }
        return result
    }

    private fun verifyBindingCertifications(
        workspaceId: UUID,
        bindingSources: List<Pair<String, Set<ExpectedDatasourceIncarnation>>>,
        deadlineNanos: Long,
    ) {
        val reg = datasourceRegistry ?: return
        val distinct = bindingSources.flatMapTo(linkedSetOf()) { it.second }
        if (distinct.isEmpty()) return
        val batch = reg.checkCertifiedSources(workspaceId, distinct, deadlineNanos, nanoClock)
        if (batch !is ScopedCertificationBatchResult.Resolved) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Certification register unavailable at final release check")
        }
        for ((bindingId, sources) in bindingSources) {
            val uncertified = sources.any { batch.statuses[it] != ScopedCertificationStatus.CERTIFIED }
            if (uncertified) {
                throw DatapipelinesException(
                    PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                    "Datasource certification missing or stale before release commit",
                    mapOf("binding_id" to bindingId, "binding" to bindingId),
                )
            }
        }
    }

    private fun acquireProbeHandle(
        coord: PagesReadCoordinator,
        workspaceId: UUID,
        site: String,
    ): PagesExecutionAdmissionHandle {
        val deadlineNanos = nanoClock() + TimeUnit.MILLISECONDS.toNanos(PagesReadLimits.DEFAULT_DEADLINE_MS)
        val scope = PagesAdmissionScope(workspaceId, site, PagesAdmissionPurpose.PROBE, deadlineNanos)
        return when (val acq = coord.admission.acquire(scope)) {
            is PagesAdmissionAcquireResult.Admitted -> {
                acq.handle
            }

            PagesAdmissionAcquireResult.ConfirmedFull -> {
                throwProbeRefusal(
                    PagesProbeResult.Refused(HTTP_TOO_MANY_REQUESTS, PagesErrorCodes.PAGE_BUSY, retryAfterSeconds = 1),
                )
            }

            PagesAdmissionAcquireResult.Refused -> {
                throwProbeRefusal(
                    PagesProbeResult.Refused(
                        HTTP_SERVICE_UNAVAILABLE,
                        PagesErrorCodes.PAGE_UNAVAILABLE,
                        wholeReadFailure = PagesWholeReadFailure.AdmissionRefused,
                    ),
                )
            }
        }
    }

    private fun throwProbeRefusal(refusal: PagesProbeResult.Refused): Nothing {
        val details = linkedMapOf<String, Any>()
        refusal.bindingId?.let {
            details["binding_id"] = it
            details["binding"] = it
        }
        refusal.retryAfterSeconds?.let { details["retry_after_seconds"] = it }
        throw DatapipelinesException(refusal.code, "Page release probe failed", details)
    }

    fun compile(
        db: Connection,
        address: DesignAddress,
        operation: DesignOperation,
        origin: BodyOrigin,
        body: ByteArray,
        staged: DesignResolver? = null,
    ): CompileResult {
        val resolver = WorkspaceDesignResolver(address.workspaceId, DesignReferences(db, address.workspaceId), pipelines, staged)
        val context =
            CompileContext(address.workspaceId.toString(), address.kind, operation, origin, limits, resolver, reader, presentation)
        return compiler.compile(body, context)
    }
}

private class WorkspaceDesignResolver(
    private val workspace: UUID,
    private val versions: DesignReferences,
    private val pipelines: PipelineRepository,
    private val staged: DesignResolver?,
) : DesignResolver {
    override fun shape(
        workspaceId: String,
        reference: ObjectReference,
    ): ShapeResolution {
        if (workspaceId != workspace.toString()) return ShapeResolution.NotFound
        val stored =
            versions.named(DesignKind.SHAPE, reference)
                ?: return staged?.shape(workspaceId, reference) ?: ShapeResolution.NotFound
        val pin = DesignPin("shape", stored.head.name, stored.version, stored.status == DesignStatus.RELEASED, stored.digest)
        return ShapeResolution.Resolved(pin, stored.canonical)
    }

    override fun pipeline(
        workspaceId: String,
        reference: ObjectReference,
    ): PipelineResolution {
        if (workspaceId != workspace.toString()) return PipelineResolution.NotFound
        val row = pipelines.findByName(workspace, reference.name) ?: return absentPipeline(workspaceId, reference)
        val fact =
            pipelines
                .findVersionDetail(workspace, row.id, reference.version)
                ?: return absentPipeline(workspaceId, reference)
        return when (fact.status) {
            PipelineVersionStatus.DISCARDED -> {
                PipelineResolution.NotFound
            }

            else -> {
                val released = fact.status == PipelineVersionStatus.RELEASED
                PipelineResolution.Resolved(DesignPin("pipeline", row.name, fact.version, released, fact.bodyHash))
            }
        }
    }

    private fun absentPipeline(
        workspaceId: String,
        reference: ObjectReference,
    ): PipelineResolution = staged?.pipeline(workspaceId, reference) ?: PipelineResolution.NotFound
}

private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVICE_UNAVAILABLE = 503
