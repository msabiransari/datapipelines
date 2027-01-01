package co.datapipelines.application.pages

import co.datapipelines.pages.ColumnFact
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DescriptorValidationResult
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.LiveRowValidationResult
import co.datapipelines.pages.PageBindingCatalog
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesSourceDescriptors
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PermanentReason
import co.datapipelines.pages.PipelineBindingDescriptor
import co.datapipelines.pages.ProjectedRows
import co.datapipelines.pages.ReadCancellation
import co.datapipelines.pages.ReadOutcome
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.ReadRequest
import co.datapipelines.pages.ReleaseProbe
import co.datapipelines.pages.SourceReader
import co.datapipelines.pages.TemporaryReason
import co.datapipelines.pipeline.ParameterBinder
import co.datapipelines.pipeline.PipelineValidationException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.BooleanNode
import com.fasterxml.jackson.databind.node.DecimalNode
import com.fasterxml.jackson.databind.node.DoubleNode
import com.fasterxml.jackson.databind.node.LongNode
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.node.TextNode
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Bounded live-execution settings carried by P6 coordinator and bound by P7 (#1352 A3). */
data class PagesReadLimits(
    val maxSourceBytes: Long = DEFAULT_MAX_SOURCE_BYTES,
    val maxProjectedBytes: Long = DEFAULT_MAX_PROJECTED_BYTES,
    val maxRows: Int = DEFAULT_MAX_ROWS,
    val parallelBindings: Int = DEFAULT_PARALLEL_BINDINGS,
    val deadlineMs: Long = DEFAULT_DEADLINE_MS,
) {
    init {
        require(maxSourceBytes > 0L) { "maxSourceBytes must be positive" }
        require(maxProjectedBytes > 0L) { "maxProjectedBytes must be positive" }
        require(maxRows > 0) { "maxRows must be positive" }
        require(parallelBindings in MIN_PARALLEL_BINDINGS..MAX_PARALLEL_BINDINGS) {
            "parallelBindings must be in $MIN_PARALLEL_BINDINGS..$MAX_PARALLEL_BINDINGS"
        }
        require(deadlineMs in 1L..MAX_DEADLINE_MS) { "deadlineMs must be in 1..$MAX_DEADLINE_MS" }
    }

    companion object {
        const val DEFAULT_MAX_SOURCE_BYTES: Long = 2_097_152L
        const val DEFAULT_MAX_PROJECTED_BYTES: Long = 1_048_576L
        const val DEFAULT_MAX_ROWS: Int = 1_000
        const val MIN_PARALLEL_BINDINGS: Int = 1
        const val MAX_PARALLEL_BINDINGS: Int = 2
        const val DEFAULT_PARALLEL_BINDINGS: Int = 2
        const val DEFAULT_DEADLINE_MS: Long = 3_000L
        const val MAX_DEADLINE_MS: Long = 3_000L
    }
}

/** One binding's resolved live data after validation, trimming, and dropping internal keys. */
sealed interface PagesBindingReadOutcome {
    data class Rows(
        val bindingId: String,
        val rows: List<Map<String, PagesValue?>>,
        val hasNextPage: Boolean,
        val descriptorsChecked: Int,
    ) : PagesBindingReadOutcome

    /** Optional binding degraded to its localized unavailable block after authority and whole-read checks succeeded. */
    data class OptionalUnavailable(
        val bindingId: String,
        val reason: String,
    ) : PagesBindingReadOutcome

    /** Cardinality `one` binding returned 0 rows (required -> 404 missing detail; optional -> unavailable block). */
    data class MissingDetail(
        val bindingId: String,
    ) : PagesBindingReadOutcome
}

/** Whole-page or fragment live read result from [PagesReadCoordinator]. */
sealed interface PagesCoordinatorReadResult {
    data class Success(
        val bindings: Map<String, PagesBindingReadOutcome>,
    ) : PagesCoordinatorReadResult

    /** Whole-response refusal discarding all buffered output. */
    data class Refused(
        val status: Int,
        val code: String,
        val retryAfterSeconds: Int? = null,
        val opaque: Boolean = false,
        val wholeReadFailure: PagesWholeReadFailure? = null,
        val bindingOutcome: ReadOutcome? = null,
        val correlationId: UUID? = null,
    ) : PagesCoordinatorReadResult
}

/** Request for a live full-page or single-binding fragment read. */
data class PagesLiveReadRequest(
    val workspaceId: UUID,
    val site: String,
    val purpose: ReadPurpose,
    val compiled: CompileResult.Compiled,
    val presentation: PagesPresentation,
    val approvedSources: Map<String, UUID>,
    val parameterValues: Map<String, PagesValue?> = emptyMap(),
    val pageNumbers: Map<String, Int> = emptyMap(),
    val fragmentBindingId: String? = null,
    val limits: PagesReadLimits = PagesReadLimits(),
    val externalCancelled: () -> Boolean = { false },
    val preAcquiredAdmission: PagesExecutionAdmissionHandle? = null,
    val deadlineNanos: Long? = null,
    val remainingProjectedBytes: AtomicLong? = null,
    val selectedBindingIds: Set<String>? = null,
)

/** Request for an A2 selection probe across all pageable bindings of a compiled page. */
data class PagesSelectionProbeRequest(
    val workspaceId: UUID,
    val site: String,
    val compiled: CompileResult.Compiled,
    val presentation: PagesPresentation,
    val approvedSources: Map<String, UUID>,
    val probeInputs: Map<String, String>? = null,
    val staticColumnsByBinding: Map<String, List<ColumnFact>> = emptyMap(),
    val requiredInputsSatisfied: (String, Map<String, PagesValue?>) -> Boolean = { _, _ -> true },
    val limits: PagesReadLimits = PagesReadLimits(),
    val externalCancelled: () -> Boolean = { false },
    val preAcquiredAdmission: PagesExecutionAdmissionHandle? = null,
    val onSliceDispatched: ((bindingId: String, offset: Long, admissionId: String, deadlineNanos: Long) -> Unit)? = null,
    val beforeWriteCommit: ((PagesExecutionAdmissionHandle) -> Unit)? = null,
)

/** Outcome of an A2 selection probe. */
sealed interface PagesProbeResult {
    data class Passed(
        val unmetLocalCurrency: Boolean,
        val admissionId: String?,
        val slicesExecuted: Int,
    ) : PagesProbeResult

    data class Refused(
        val status: Int,
        val code: String,
        val bindingId: String? = null,
        val retryAfterSeconds: Int? = null,
        val wholeReadFailure: PagesWholeReadFailure? = null,
    ) : PagesProbeResult
}

/**
 * Multi-binding live read and A2 selection probe coordinator (#1352 A2/A3).
 *
 * - Owns the single monotonic deadline (`<= 3000 ms`), shared atomic `maxProjectedBytes`, and `parallelBindings` (1..2).
 * - Deduplicates identical `(binding, canonical inputs)` executions within a request; executes zero bindings on static
 *   pages and only the requested binding for a fragment.
 * - Preserves [PagesWholeReadFailure.SourceCapacityExhausted] (429 `page.busy`, `Retry-After: 1`),
 *   [PagesWholeReadFailure.AdmissionRefused] (503 `page.unavailable`), [PagesWholeReadFailure.AuthorityUnavailable]
 *   (503 `page.unavailable`), [PagesWholeReadFailure.DeadlineExpired] (503 `page.unavailable`),
 *   [PagesWholeReadFailure.AuthorityLost], and [PagesWholeReadFailure.ProjectedBytesExceeded] (413 `page.limit_exceeded`)
 *   distinctly before HTTP mapping and before optional-binding fallback.
 */
@Suppress("TooManyFunctions", "LargeClass")
class PagesReadCoordinator(
    private val reader: SourceReader,
    internal val admission: PagesExecutionAdmission = RefusingPagesExecutionAdmission,
    internal val nanoClock: () -> Long = System::nanoTime,
    private val graphAdmission: PagesGraphAdmission? = (reader as? PagesSourceReader)?.graphAdmission,
) {
    /** Executes a live full-page or single-binding fragment read. */
    @Suppress("ReturnCount")
    fun read(request: PagesLiveReadRequest): PagesCoordinatorReadResult {
        val catalog = PagesSourceDescriptors.from(request.compiled)
        val targets = selectTargetBindings(catalog?.pipelineBindings.orEmpty(), request.fragmentBindingId, request.selectedBindingIds)
        if (targets.isEmpty()) {
            return PagesCoordinatorReadResult.Success(emptyMap())
        }

        val deadlineNanos =
            request.deadlineNanos
                ?: request.preAcquiredAdmission?.deadlineNanos
                ?: (nanoClock() + TimeUnit.MILLISECONDS.toNanos(request.limits.deadlineMs))
        if (deadlineNanos - nanoClock() <= 0L) {
            return mapWholeFailureForLive(PagesWholeReadFailure.DeadlineExpired)
        }
        val remainingProjected = request.remainingProjectedBytes ?: AtomicLong(request.limits.maxProjectedBytes)
        if (remainingProjected.get() < 0L) {
            return mapWholeFailureForLive(PagesWholeReadFailure.ProjectedBytesExceeded(targets.first().id))
        }
        val acquiredHandle =
            request.preAcquiredAdmission ?: when (val acq = acquireAdmission(request, deadlineNanos)) {
                is AdmissionStep.Admitted -> acq.handle
                is AdmissionStep.Refused -> return acq.result
            }
        val ownsHandle = request.preAcquiredAdmission == null
        val ctx =
            PagesReadContext(
                workspaceId = request.workspaceId,
                site = request.site,
                purpose = request.purpose,
                admission = acquiredHandle,
                deadlineNanos = deadlineNanos,
                maxProjectedBytes = request.limits.maxProjectedBytes,
                approvedSources = request.approvedSources,
                expectedPins = request.compiled.pins,
                nanoClock = nanoClock,
                externalCancelled = request.externalCancelled,
                remainingProjectedBytes = remainingProjected,
            )
        return try {
            executeBindings(request, ctx, targets)
        } finally {
            if (ownsHandle) runCatching { acquiredHandle.close() }
        }
    }

    /** Executes A2 selection probes for all pageable pipeline bindings under one shared admission lifetime. */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    fun probeSelection(request: PagesSelectionProbeRequest): PagesProbeResult {
        val catalog = PagesSourceDescriptors.from(request.compiled)
        val pageable = catalog?.pipelineBindings.orEmpty().filter { it.paging != null }
        if (!PagesSourceDescriptors.acceptsProbeInputs(request.compiled, request.probeInputs)) {
            return PagesProbeResult.Refused(HTTP_BAD_REQUEST, PagesErrorCodes.PAGE_INVALID_REQUEST)
        }
        if (pageable.isEmpty()) {
            val unmet = request.compiled.plan?.let { request.presentation.unmetRequirements(it).isNotEmpty() } ?: false
            return PagesProbeResult.Passed(unmetLocalCurrency = unmet, admissionId = null, slicesExecuted = 0)
        }
        validateProbeBindingsUpfront(request, checkNotNull(catalog), pageable)?.let { return it }

        val deadlineNanos =
            request.preAcquiredAdmission?.deadlineNanos
                ?: (nanoClock() + TimeUnit.MILLISECONDS.toNanos(request.limits.deadlineMs))
        val handle =
            request.preAcquiredAdmission ?: when (
                val acq =
                    admission.acquire(
                        PagesAdmissionScope(request.workspaceId, request.site, PagesAdmissionPurpose.PROBE, deadlineNanos),
                    )
            ) {
                is PagesAdmissionAcquireResult.Admitted -> {
                    acq.handle
                }

                PagesAdmissionAcquireResult.ConfirmedFull -> {
                    return PagesProbeResult.Refused(HTTP_TOO_MANY_REQUESTS, PagesErrorCodes.PAGE_BUSY, retryAfterSeconds = 1)
                }

                PagesAdmissionAcquireResult.Refused -> {
                    return PagesProbeResult.Refused(
                        HTTP_SERVICE_UNAVAILABLE,
                        PagesErrorCodes.PAGE_UNAVAILABLE,
                        wholeReadFailure = PagesWholeReadFailure.AdmissionRefused,
                    )
                }
            }
        val ownsHandle = request.preAcquiredAdmission == null
        val ctx =
            PagesReadContext(
                workspaceId = request.workspaceId,
                site = request.site,
                purpose = ReadPurpose.PROBE,
                admission = handle,
                deadlineNanos = deadlineNanos,
                maxProjectedBytes = request.limits.maxProjectedBytes,
                approvedSources = request.approvedSources,
                expectedPins = request.compiled.pins,
                nanoClock = nanoClock,
                externalCancelled = request.externalCancelled,
            )
        return try {
            runProbeUnderContext(request, ctx, handle)
        } finally {
            if (ownsHandle) runCatching { handle.close() }
        }
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun runProbeUnderContext(
        request: PagesSelectionProbeRequest,
        ctx: PagesReadContext,
        handle: PagesExecutionAdmissionHandle,
    ): PagesProbeResult {
        val sliceCounter = AtomicInteger(0)
        val probe = buildReleaseProbe(request, ctx, handle, sliceCounter)
        val refusal =
            try {
                PagesActiveReadContext.withContext(ctx, bindingId = "probe") {
                    probe.checkWithDeadline(
                        workspaceId = request.workspaceId.toString(),
                        compiled = request.compiled,
                        inputs = request.probeInputs,
                        deadlineNanos = ctx.deadlineNanos,
                        externalCancellation = ReadCancellation { ctx.isCancelled() || ctx.isExpired() },
                    )
                }
            } catch (e: PagesStreamFailureException) {
                return mapProbeStreamFailure(e, ctx)
            }

        return finalizeProbeOutcome(request, ctx, handle, refusal, sliceCounter.get())
    }

    private fun buildReleaseProbe(
        request: PagesSelectionProbeRequest,
        ctx: PagesReadContext,
        handle: PagesExecutionAdmissionHandle,
        sliceCounter: AtomicInteger,
    ): ReleaseProbe {
        val approvedStrings = request.approvedSources.entries.map { (k, v) -> "$k=$v" }
        return ReleaseProbe(
            reader = reader,
            sourceBytes = request.limits.maxSourceBytes,
            projectedBytes = request.limits.maxProjectedBytes,
            deadlineMs = request.limits.deadlineMs,
            presentation = request.presentation,
            approvedSources = { approvedStrings },
            staticColumns = { bindingId -> request.staticColumnsByBinding[bindingId] },
            beforeSlice = { bindingId, offset ->
                checkProbeSlicePreconditions(request, ctx, handle, sliceCounter, bindingId, offset)
            },
            requiredInputsSatisfied = request.requiredInputsSatisfied,
        )
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun checkProbeSlicePreconditions(
        request: PagesSelectionProbeRequest,
        ctx: PagesReadContext,
        handle: PagesExecutionAdmissionHandle,
        sliceCounter: AtomicInteger,
        bindingId: String,
        offset: Long,
    ): String? {
        if (ctx.isCancelled()) return PagesErrorCodes.PAGE_UNAVAILABLE
        if (ctx.isExpired()) {
            ctx.recordWholeFailureAndCancel(PagesWholeReadFailure.DeadlineExpired)
            return PagesErrorCodes.PAGE_UNAVAILABLE
        }
        if (!handle.isCurrent()) {
            ctx.recordWholeFailureAndCancel(PagesWholeReadFailure.AdmissionRefused)
            return PagesErrorCodes.PAGE_UNAVAILABLE
        }
        PagesActiveReadContext.setBindingId(bindingId)
        sliceCounter.incrementAndGet()
        request.onSliceDispatched?.invoke(bindingId, offset, handle.admissionId, ctx.deadlineNanos)
        return null
    }

    /**
     * Validates EVERY pageable binding's bound probe inputs upfront BEFORE acquiring any execution admission
     * or dispatching binding 1 (#1352-r2.2).
     */
    internal fun validateProbeBindingsUpfront(
        request: PagesSelectionProbeRequest,
        catalog: PageBindingCatalog,
        pageable: List<PipelineBindingDescriptor>,
    ): PagesProbeResult.Refused? {
        val path = catalog.pathParameter?.takeIf { key -> pageable.any { key in it.inputs.values } }
        for (binding in pageable) {
            val binds = buildProbeInputValues(catalog, binding, path, request.probeInputs)
            val refusal = validateOneProbeBindingInputs(request, binding, binds)
            if (refusal != null) return refusal
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun validateOneProbeBindingInputs(
        request: PagesSelectionProbeRequest,
        binding: PipelineBindingDescriptor,
        binds: Map<String, PagesValue?>,
    ): PagesProbeResult.Refused? {
        val paging = requireNotNull(binding.paging)
        val fullBinds =
            binds +
                mapOf(
                    paging.offsetInput to PagesValue.Integral(0L),
                    paging.limitInput to PagesValue.Integral(2L),
                )
        if (!PagesSourceDescriptors.satisfiesPipelineParameters(binding.pipelineParameters, fullBinds)) {
            return PagesProbeResult.Refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_REQUIREMENT_MISSING, bindingId = binding.id)
        }
        if (!request.requiredInputsSatisfied(binding.id, binds)) {
            return PagesProbeResult.Refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_REQUIREMENT_MISSING, bindingId = binding.id)
        }
        val ga = graphAdmission ?: return null
        return validateWithParameterBinder(ga, request.workspaceId, binding, fullBinds, request.approvedSources)
    }

    @Suppress("ReturnCount")
    private fun validateWithParameterBinder(
        ga: PagesGraphAdmission,
        workspaceId: UUID,
        binding: PipelineBindingDescriptor,
        fullBinds: Map<String, PagesValue?>,
        approvedSources: Map<String, UUID>,
    ): PagesProbeResult.Refused? {
        val resolved = ga.resolveForRead(workspaceId, binding.pipelinePin, approvedSources)
        return when (resolved) {
            is GraphAdmissionResult.Admitted -> {
                try {
                    ParameterBinder(resolved.graph.rootPipeline.parameters).bindOrThrow(encodePagesBinds(fullBinds))
                    null
                } catch (_: PipelineValidationException) {
                    PagesProbeResult.Refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_REQUIREMENT_MISSING, bindingId = binding.id)
                }
            }

            GraphAdmissionResult.ProviderUnavailable -> {
                PagesProbeResult.Refused(
                    HTTP_SERVICE_UNAVAILABLE,
                    PagesErrorCodes.PAGE_UNAVAILABLE,
                    bindingId = binding.id,
                    wholeReadFailure = PagesWholeReadFailure.AuthorityUnavailable(binding.id),
                )
            }

            is GraphAdmissionResult.AuthorityLost -> {
                PagesProbeResult.Refused(
                    HTTP_CONFLICT,
                    PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                    bindingId = binding.id,
                    wholeReadFailure = PagesWholeReadFailure.AuthorityLost(binding.id, resolved.reason),
                )
            }

            is GraphAdmissionResult.Rejected -> {
                PagesProbeResult.Refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_REQUIREMENT_MISSING, bindingId = binding.id)
            }
        }
    }

    private fun buildProbeInputValues(
        catalog: PageBindingCatalog,
        binding: PipelineBindingDescriptor,
        path: String?,
        probeInputs: Map<String, String>?,
    ): Map<String, PagesValue?> {
        val binds = linkedMapOf<String, PagesValue?>()
        for ((inputName, paramKey) in binding.inputs) {
            binds[inputName] =
                if (paramKey == path) {
                    PagesValue.Text(requireNotNull(probeInputs?.get(paramKey)))
                } else {
                    catalog.parameterDefaults[paramKey]
                }
        }
        return binds
    }

    private fun encodePagesBinds(binds: Map<String, PagesValue?>): Map<String, JsonNode> =
        binds.mapValues { (_, value) ->
            when (value) {
                null -> NullNode.instance
                is PagesValue.Bool -> BooleanNode.valueOf(value.value)
                is PagesValue.Integral -> LongNode.valueOf(value.value)
                is PagesValue.Approximate -> DoubleNode.valueOf(value.value)
                is PagesValue.Exact -> DecimalNode.valueOf(value.value)
                is PagesValue.Text -> TextNode.valueOf(value.value)
            }
        }

    @Suppress("ReturnCount")
    private fun finalizeProbeOutcome(
        request: PagesSelectionProbeRequest,
        ctx: PagesReadContext,
        handle: PagesExecutionAdmissionHandle,
        refusal: co.datapipelines.pages.ProbeRefusal?,
        slicesExecuted: Int,
    ): PagesProbeResult {
        ctx.currentWholeFailure()?.let { return mapWholeFailureForProbe(it) }
        if (refusal != null) {
            return PagesProbeResult.Refused(
                status = PagesErrorCodes.status(refusal.code),
                code = refusal.code,
                bindingId = refusal.binding,
            )
        }
        if (ctx.isExpired()) {
            return mapWholeFailureForProbe(ctx.recordWholeFailureAndCancel(PagesWholeReadFailure.DeadlineExpired))
        }
        if (!handle.isCurrent()) {
            return mapWholeFailureForProbe(ctx.recordWholeFailureAndCancel(PagesWholeReadFailure.AdmissionRefused))
        }
        request.beforeWriteCommit?.invoke(handle)
        val unmetLocal = request.compiled.plan?.let { request.presentation.unmetRequirements(it).isNotEmpty() } ?: false
        return PagesProbeResult.Passed(
            unmetLocalCurrency = unmetLocal,
            admissionId = handle.admissionId,
            slicesExecuted = slicesExecuted,
        )
    }

    private fun mapProbeStreamFailure(
        e: PagesStreamFailureException,
        ctx: PagesReadContext,
    ): PagesProbeResult {
        val whole = ctx.currentWholeFailure() ?: e.wholeReadFailure
        if (whole != null) return mapWholeFailureForProbe(whole)
        return when (e.outcome) {
            is ReadOutcome.ProjectedBytesExceeded -> {
                PagesProbeResult.Refused(HTTP_PAYLOAD_TOO_LARGE, PagesErrorCodes.PAGE_LIMIT_EXCEEDED)
            }

            is ReadOutcome.Permanent -> {
                PagesProbeResult.Refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_REQUIREMENT_MISSING)
            }

            is ReadOutcome.Temporary -> {
                PagesProbeResult.Refused(HTTP_SERVICE_UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE)
            }

            is ReadOutcome.Rows -> {
                PagesProbeResult.Refused(HTTP_SERVICE_UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE)
            }
        }
    }

    private fun mapWholeFailureForProbe(whole: PagesWholeReadFailure): PagesProbeResult =
        when (whole) {
            PagesWholeReadFailure.SourceCapacityExhausted -> {
                PagesProbeResult.Refused(HTTP_TOO_MANY_REQUESTS, PagesErrorCodes.PAGE_BUSY, retryAfterSeconds = 1, wholeReadFailure = whole)
            }

            PagesWholeReadFailure.AdmissionRefused, PagesWholeReadFailure.DeadlineExpired -> {
                PagesProbeResult.Refused(HTTP_SERVICE_UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE, wholeReadFailure = whole)
            }

            is PagesWholeReadFailure.AuthorityUnavailable -> {
                PagesProbeResult.Refused(
                    HTTP_SERVICE_UNAVAILABLE,
                    PagesErrorCodes.PAGE_UNAVAILABLE,
                    bindingId = whole.bindingId,
                    wholeReadFailure = whole,
                )
            }

            is PagesWholeReadFailure.AuthorityLost -> {
                PagesProbeResult.Refused(
                    HTTP_CONFLICT,
                    PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                    bindingId = whole.bindingId,
                    wholeReadFailure = whole,
                )
            }

            is PagesWholeReadFailure.ProjectedBytesExceeded -> {
                PagesProbeResult.Refused(
                    HTTP_PAYLOAD_TOO_LARGE,
                    PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
                    bindingId = whole.bindingId,
                    wholeReadFailure = whole,
                )
            }

            is PagesWholeReadFailure.PresentationFault -> {
                PagesProbeResult.Refused(
                    HTTP_INTERNAL_SERVER_ERROR,
                    GENERIC_FAULT_CODE,
                    bindingId = whole.bindingId,
                    wholeReadFailure = whole,
                )
            }
        }

    private sealed interface AdmissionStep {
        data class Admitted(
            val handle: PagesExecutionAdmissionHandle,
        ) : AdmissionStep

        data class Refused(
            val result: PagesCoordinatorReadResult.Refused,
        ) : AdmissionStep
    }

    private fun acquireAdmission(
        request: PagesLiveReadRequest,
        deadlineNanos: Long,
    ): AdmissionStep {
        val purpose = if (request.purpose == ReadPurpose.PREVIEW) PagesAdmissionPurpose.PREVIEW else PagesAdmissionPurpose.SITE_READ
        return when (val acq = admission.acquire(PagesAdmissionScope(request.workspaceId, request.site, purpose, deadlineNanos))) {
            is PagesAdmissionAcquireResult.Admitted -> {
                AdmissionStep.Admitted(acq.handle)
            }

            PagesAdmissionAcquireResult.ConfirmedFull -> {
                AdmissionStep.Refused(
                    PagesCoordinatorReadResult.Refused(HTTP_TOO_MANY_REQUESTS, PagesErrorCodes.PAGE_BUSY, retryAfterSeconds = 1),
                )
            }

            PagesAdmissionAcquireResult.Refused -> {
                AdmissionStep.Refused(
                    PagesCoordinatorReadResult.Refused(
                        HTTP_SERVICE_UNAVAILABLE,
                        PagesErrorCodes.PAGE_UNAVAILABLE,
                        wholeReadFailure = PagesWholeReadFailure.AdmissionRefused,
                    ),
                )
            }
        }
    }

    private fun selectTargetBindings(
        all: List<PipelineBindingDescriptor>,
        fragmentBindingId: String?,
        selectedBindingIds: Set<String>?,
    ): List<PipelineBindingDescriptor> =
        when {
            fragmentBindingId != null -> all.filter { it.id == fragmentBindingId }
            selectedBindingIds != null -> all.filter { it.id in selectedBindingIds }
            else -> all
        }

    private data class ExecutionKey(
        val bindingId: String,
        val shapePin: DesignPin,
        val pipelineName: String,
        val pipelineVersion: Int,
        val pipelineDigest: String,
        val binds: Map<String, PagesValue?>,
        val projection: Map<String, String>,
        val order: List<String>,
        val offset: Long,
        val rowBound: Int,
    )

    private sealed interface SingleExecutionResult {
        data class Ok(
            val bindingOutcome: PagesBindingReadOutcome,
        ) : SingleExecutionResult

        data class RequiredFailure(
            val refused: PagesCoordinatorReadResult.Refused,
        ) : SingleExecutionResult
    }

    @Suppress("ReturnCount")
    private fun executeBindings(
        request: PagesLiveReadRequest,
        ctx: PagesReadContext,
        targets: List<PipelineBindingDescriptor>,
    ): PagesCoordinatorReadResult {
        val grouped = linkedMapOf<ExecutionKey, MutableList<PipelineBindingDescriptor>>()
        val preparedByKey = linkedMapOf<ExecutionKey, PreparedBinding>()
        for (binding in targets) {
            val prepared = prepareBinding(request, binding)
            val key = prepared.key
            grouped.computeIfAbsent(key) { mutableListOf() }.add(binding)
            preparedByKey.putIfAbsent(key, prepared)
        }

        val resultsByKey = ConcurrentHashMap<ExecutionKey, SingleExecutionResult>()
        val keys = preparedByKey.keys.toList()
        if (request.limits.parallelBindings == 1 || keys.size == 1) {
            for (key in keys) {
                if (ctx.currentWholeFailure() != null) break
                resultsByKey[key] = executeOneBinding(request, ctx, preparedByKey.getValue(key))
            }
        } else {
            runInParallel(request, ctx, keys, preparedByKey, resultsByKey)
        }

        // Always inspect whole-read failures FIRST (before optional-binding fallback or partial emission).
        ctx.currentWholeFailure()?.let { return mapWholeFailureForLive(it) }
        return assembleBindingOutcomes(grouped, resultsByKey)
    }

    private fun assembleBindingOutcomes(
        grouped: Map<ExecutionKey, List<PipelineBindingDescriptor>>,
        resultsByKey: Map<ExecutionKey, SingleExecutionResult>,
    ): PagesCoordinatorReadResult {
        val outcomes = linkedMapOf<String, PagesBindingReadOutcome>()
        for ((key, groupBindings) in grouped) {
            when (val res = resultsByKey[key]) {
                is SingleExecutionResult.RequiredFailure -> return res.refused
                is SingleExecutionResult.Ok -> recordGroupOutcome(outcomes, groupBindings, res.bindingOutcome)
                null -> return mapWholeFailureForLive(PagesWholeReadFailure.DeadlineExpired)
            }
        }
        return PagesCoordinatorReadResult.Success(outcomes)
    }

    private fun recordGroupOutcome(
        outcomes: MutableMap<String, PagesBindingReadOutcome>,
        groupBindings: List<PipelineBindingDescriptor>,
        outcome: PagesBindingReadOutcome,
    ) {
        for (b in groupBindings) {
            outcomes[b.id] =
                when (outcome) {
                    is PagesBindingReadOutcome.Rows -> outcome.copy(bindingId = b.id)
                    is PagesBindingReadOutcome.OptionalUnavailable -> outcome.copy(bindingId = b.id)
                    is PagesBindingReadOutcome.MissingDetail -> outcome.copy(bindingId = b.id)
                }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runInParallel(
        request: PagesLiveReadRequest,
        ctx: PagesReadContext,
        keys: List<ExecutionKey>,
        preparedByKey: Map<ExecutionKey, PreparedBinding>,
        resultsByKey: ConcurrentHashMap<ExecutionKey, SingleExecutionResult>,
    ) {
        val pool =
            Executors.newFixedThreadPool(request.limits.parallelBindings) { task ->
                Thread(task, "dp-pages-coord-${coordCounter.incrementAndGet()}").apply { isDaemon = true }
            }
        try {
            val futures =
                keys.map { key ->
                    key to pool.submit(Callable { executeOneBinding(request, ctx, preparedByKey.getValue(key)) })
                }
            collectParallelFutures(futures, ctx, resultsByKey)
        } finally {
            pool.shutdownNow()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun collectParallelFutures(
        futures: List<Pair<ExecutionKey, java.util.concurrent.Future<SingleExecutionResult>>>,
        ctx: PagesReadContext,
        resultsByKey: ConcurrentHashMap<ExecutionKey, SingleExecutionResult>,
    ) {
        for ((key, future) in futures) {
            try {
                resultsByKey[key] = future.get()
            } catch (_: Exception) {
                if (ctx.currentWholeFailure() == null) {
                    ctx.recordWholeFailureAndCancel(PagesWholeReadFailure.DeadlineExpired)
                }
            }
        }
    }

    private data class PreparedBinding(
        val binding: PipelineBindingDescriptor,
        val key: ExecutionKey,
        val binds: Map<String, PagesValue?>,
        val offset: Long,
        val rowBound: Int,
        val pageSize: Int?,
    )

    private fun prepareBinding(
        request: PagesLiveReadRequest,
        binding: PipelineBindingDescriptor,
    ): PreparedBinding {
        val baseBinds = linkedMapOf<String, PagesValue?>()
        for ((inputName, paramId) in binding.inputs) {
            baseBinds[inputName] = request.parameterValues[paramId]
        }
        val paging = binding.paging
        val offset: Long
        val rowBound: Int
        val pageSize: Int?
        if (paging != null) {
            val pageNumber = (request.pageNumbers[binding.id] ?: 1).coerceIn(1, MAX_PAGE_NUMBER)
            pageSize = paging.size
            offset = (pageNumber - 1L) * paging.size
            val limit = paging.size + 1L
            baseBinds[paging.offsetInput] = PagesValue.Integral(offset)
            baseBinds[paging.limitInput] = PagesValue.Integral(limit)
            rowBound = paging.size + 1
        } else if (binding.many) {
            pageSize = null
            offset = 0L
            rowBound = request.limits.maxRows
        } else {
            pageSize = null
            offset = 0L
            rowBound = 1
        }
        val key =
            ExecutionKey(
                bindingId = binding.id,
                shapePin = binding.shapePin,
                pipelineName = binding.pipelinePin.name,
                pipelineVersion = binding.pipelinePin.version,
                pipelineDigest = binding.pipelinePin.digest,
                binds = baseBinds.toMap(),
                projection = binding.fields,
                order = paging?.order.orEmpty(),
                offset = offset,
                rowBound = rowBound,
            )
        return PreparedBinding(binding, key, baseBinds, offset, rowBound, pageSize)
    }

    @Suppress("ReturnCount")
    private fun executeOneBinding(
        request: PagesLiveReadRequest,
        ctx: PagesReadContext,
        prepared: PreparedBinding,
    ): SingleExecutionResult {
        val binding = prepared.binding
        if (ctx.isCancelled()) {
            return bindingFailureResult(binding, ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Cancelled"), ctx)
        }
        if (ctx.isExpired()) {
            ctx.recordWholeFailureAndCancel(PagesWholeReadFailure.DeadlineExpired)
            return SingleExecutionResult.RequiredFailure(mapWholeFailureForLive(PagesWholeReadFailure.DeadlineExpired))
        }
        if (!ctx.admission.isCurrent()) {
            ctx.recordWholeFailureAndCancel(PagesWholeReadFailure.AdmissionRefused)
            return SingleExecutionResult.RequiredFailure(mapWholeFailureForLive(PagesWholeReadFailure.AdmissionRefused))
        }

        val approvedStrings = request.approvedSources.entries.map { (k, v) -> "$k=$v" }
        val readRequest =
            ReadRequest(
                workspaceId = request.workspaceId.toString(),
                purpose = request.purpose,
                pins =
                    listOf(binding.pipelinePin, binding.shapePin) +
                        request.compiled.pins.filter { it != binding.pipelinePin && it != binding.shapePin },
                approvedSources = approvedStrings,
                binds = prepared.binds,
                projection = binding.fields,
                order = prepared.key.order,
                offset = prepared.offset,
                rowBound = prepared.rowBound,
                deadlineNanos = ctx.deadlineNanos,
                cancellation = ReadCancellation { ctx.isCancelled() || ctx.isExpired() },
                sourceByteBudget = request.limits.maxSourceBytes,
                projectedByteBudget = ctx.remainingProjectedBytes.get().coerceAtLeast(0L),
            )

        return PagesActiveReadContext.withContext(ctx, binding.id) {
            when (val outcome = reader.read(readRequest)) {
                is ReadOutcome.Rows -> {
                    outcome.rows.use { rows ->
                        consumeBindingRows(request, ctx, prepared, outcome.schema, rows)
                    }
                }

                else -> {
                    bindingFailureResult(binding, outcome, ctx)
                }
            }
        }
    }

    @Suppress("ReturnCount")
    private fun consumeBindingRows(
        request: PagesLiveReadRequest,
        ctx: PagesReadContext,
        prepared: PreparedBinding,
        schema: List<ColumnFact>,
        rows: ProjectedRows,
    ): SingleExecutionResult {
        val binding = prepared.binding
        // A3: Validate displayed descriptors & row-currency siblings BEFORE reading row 0 or choosing empty state!
        val descriptorFailure = checkDescriptorsBeforeRead(request, ctx, binding, schema)
        if (descriptorFailure is DescriptorGate.Failed) return descriptorFailure.result
        val descriptorsChecked = (descriptorFailure as DescriptorGate.Passed).checked

        val orderInfo =
            validateLiveSchema(binding, schema)
                ?: return bindingFailureResult(binding, ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, "Live schema mismatch"), ctx)

        return drainBindingRows(request, ctx, prepared, orderInfo, rows, descriptorsChecked)
    }

    private sealed interface DescriptorGate {
        data class Passed(
            val checked: Int,
        ) : DescriptorGate

        data class Failed(
            val result: SingleExecutionResult,
        ) : DescriptorGate
    }

    private fun checkDescriptorsBeforeRead(
        request: PagesLiveReadRequest,
        ctx: PagesReadContext,
        binding: PipelineBindingDescriptor,
        schema: List<ColumnFact>,
    ): DescriptorGate =
        when (
            val descCheck =
                PagesSourceDescriptors.validateDisplayedDescriptors(
                    binding = binding,
                    actualSchema = schema,
                    presentation = request.presentation,
                    allowUnconfiguredLocalCurrency = false,
                )
        ) {
            is DescriptorValidationResult.Valid -> {
                DescriptorGate.Passed(descCheck.descriptorsChecked)
            }

            is DescriptorValidationResult.InvalidDesign -> {
                DescriptorGate.Failed(
                    SingleExecutionResult.RequiredFailure(
                        PagesCoordinatorReadResult.Refused(HTTP_BAD_REQUEST, PagesErrorCodes.PAGE_INVALID_DESIGN),
                    ),
                )
            }

            is DescriptorValidationResult.LocalCurrencyRequired -> {
                DescriptorGate.Failed(
                    SingleExecutionResult.RequiredFailure(
                        PagesCoordinatorReadResult.Refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_REQUIREMENT_MISSING),
                    ),
                )
            }

            is DescriptorValidationResult.SchemaMismatch -> {
                DescriptorGate.Failed(
                    bindingFailureResult(binding, ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, descCheck.reason), ctx),
                )
            }
        }

    @Suppress("LongParameterList", "ReturnCount")
    private fun drainBindingRows(
        request: PagesLiveReadRequest,
        ctx: PagesReadContext,
        prepared: PreparedBinding,
        orderInfo: LiveOrderInfo,
        rows: ProjectedRows,
        descriptorsChecked: Int,
    ): SingleExecutionResult {
        val binding = prepared.binding
        val collected = mutableListOf<Map<String, PagesValue?>>()
        var previousOrderTuple: List<PagesValue>? = null
        while (true) {
            val row =
                try {
                    rows.next()
                } catch (e: PagesStreamFailureException) {
                    e.wholeReadFailure?.let { ctx.recordWholeFailureAndCancel(it) }
                    return bindingFailureResult(binding, e.outcome, ctx)
                } ?: break

            if (collected.size >= prepared.rowBound) {
                val msg = "Source exceeded permitted row bound ${prepared.rowBound}"
                return bindingFailureResult(binding, ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, msg), ctx)
            }
            when (val validated = validateRowAndOrder(binding, row, orderInfo, previousOrderTuple, request.presentation, ctx)) {
                is RowCheck.Ok -> {
                    previousOrderTuple = validated.orderTuple
                    collected += row.filterKeys { it in binding.fields }
                }

                is RowCheck.Defect -> {
                    return bindingFailureResult(binding, ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, validated.reason), ctx)
                }

                is RowCheck.PresentationFault -> {
                    return SingleExecutionResult.RequiredFailure(mapWholeFailureForLive(validated.fault))
                }
            }
        }
        return finalizeBindingRows(binding, collected, prepared.pageSize, descriptorsChecked)
    }

    private data class LiveOrderInfo(
        val orderTypes: List<PagesType>,
        val orderKeysInRow: List<String>,
    )

    private fun validateLiveSchema(
        binding: PipelineBindingDescriptor,
        schema: List<ColumnFact>,
    ): LiveOrderInfo? {
        val byName = schema.groupBy { it.name }
        val fieldsValid =
            binding.publicFields.all { field ->
                val colName = binding.fields[field.id]
                colName != null && byName[colName]?.singleOrNull()?.type == field.type
            }
        if (!fieldsValid) return null
        val paging = binding.paging ?: return LiveOrderInfo(emptyList(), emptyList())
        val colToField = binding.fields.entries.associate { it.value to it.key }
        val orderCols = paging.order.map { byName[it]?.singleOrNull() }
        if (orderCols.any { it == null || !it.type.comparable }) return null
        val orderTypes = orderCols.map { checkNotNull(it).type }
        val orderKeys = paging.order.map { colToField[it] ?: it }
        return LiveOrderInfo(orderTypes, orderKeys)
    }

    private sealed interface RowCheck {
        data class Ok(
            val orderTuple: List<PagesValue>?,
        ) : RowCheck

        data class Defect(
            val reason: String,
        ) : RowCheck

        data class PresentationFault(
            val fault: PagesWholeReadFailure.PresentationFault,
        ) : RowCheck
    }

    @Suppress("ReturnCount")
    private fun validateRowAndOrder(
        binding: PipelineBindingDescriptor,
        row: Map<String, PagesValue?>,
        orderInfo: LiveOrderInfo,
        previousTuple: List<PagesValue>?,
        presentation: PagesPresentation,
        ctx: PagesReadContext,
    ): RowCheck {
        when (val rowCheck = PagesSourceDescriptors.validateLiveRow(binding, row, presentation)) {
            LiveRowValidationResult.Valid -> {
                // Valid live row; continue to ordering validation below.
            }

            is LiveRowValidationResult.BindingDefect -> {
                return RowCheck.Defect(rowCheck.reason)
            }

            is LiveRowValidationResult.PresentationFault -> {
                val fault = PagesWholeReadFailure.PresentationFault(binding.id, UUID.randomUUID())
                ctx.recordWholeFailureAndCancel(fault)
                return RowCheck.PresentationFault(fault)
            }
        }
        if (orderInfo.orderTypes.isEmpty()) return RowCheck.Ok(null)
        val tuple = mutableListOf<PagesValue>()
        for (i in orderInfo.orderTypes.indices) {
            val v = row[orderInfo.orderKeysInRow[i]]
            if (!PagesSourceDescriptors.isValidOrderKeyValue(orderInfo.orderTypes[i], v)) {
                return RowCheck.Defect("Null or invalid order key value")
            }
            tuple += checkNotNull(v)
        }
        if (previousTuple != null && PagesSourceDescriptors.compareOrderTuples(orderInfo.orderTypes, previousTuple, tuple) >= 0) {
            return RowCheck.Defect("Order keys are not strictly increasing")
        }
        return RowCheck.Ok(tuple)
    }

    private fun finalizeBindingRows(
        binding: PipelineBindingDescriptor,
        collected: List<Map<String, PagesValue?>>,
        pageSize: Int?,
        descriptorsChecked: Int,
    ): SingleExecutionResult {
        if (!binding.many && collected.isEmpty()) {
            return if (binding.required) {
                SingleExecutionResult.RequiredFailure(
                    PagesCoordinatorReadResult.Refused(HTTP_NOT_FOUND, PagesErrorCodes.PAGE_NOT_FOUND, opaque = true),
                )
            } else {
                SingleExecutionResult.Ok(PagesBindingReadOutcome.MissingDetail(binding.id))
            }
        }
        if (pageSize != null) {
            val hasNext = collected.size > pageSize
            val trimmed = if (hasNext) collected.take(pageSize) else collected
            return SingleExecutionResult.Ok(PagesBindingReadOutcome.Rows(binding.id, trimmed, hasNext, descriptorsChecked))
        }
        return SingleExecutionResult.Ok(PagesBindingReadOutcome.Rows(binding.id, collected, hasNextPage = false, descriptorsChecked))
    }

    private fun bindingFailureResult(
        binding: PipelineBindingDescriptor,
        outcome: ReadOutcome,
        ctx: PagesReadContext,
    ): SingleExecutionResult {
        ctx.currentWholeFailure()?.let { return SingleExecutionResult.RequiredFailure(mapWholeFailureForLive(it)) }
        return when (outcome) {
            is ReadOutcome.Permanent -> {
                mapPermanentBindingFailure(binding, outcome, ctx)
            }

            is ReadOutcome.Temporary -> {
                mapTemporaryBindingFailure(binding, outcome, ctx)
            }

            is ReadOutcome.ProjectedBytesExceeded -> {
                val whole = ctx.recordWholeFailureAndCancel(PagesWholeReadFailure.ProjectedBytesExceeded(binding.id))
                SingleExecutionResult.RequiredFailure(mapWholeFailureForLive(whole))
            }

            is ReadOutcome.Rows -> {
                SingleExecutionResult.RequiredFailure(
                    PagesCoordinatorReadResult.Refused(HTTP_SERVICE_UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE),
                )
            }
        }
    }

    private fun mapPermanentBindingFailure(
        binding: PipelineBindingDescriptor,
        outcome: ReadOutcome.Permanent,
        ctx: PagesReadContext,
    ): SingleExecutionResult =
        when (outcome.reason) {
            PermanentReason.AUTHORITY_LOST -> {
                val whole =
                    ctx.recordWholeFailureAndCancel(
                        PagesWholeReadFailure.AuthorityLost(
                            binding.id,
                            co.datapipelines.datasources.AuthorityLossReason.CERTIFICATION_MISSING,
                        ),
                    )
                SingleExecutionResult.RequiredFailure(mapWholeFailureForLive(whole))
            }

            PermanentReason.BINDING_DEFECT -> {
                if (binding.required) {
                    SingleExecutionResult.RequiredFailure(
                        PagesCoordinatorReadResult.Refused(
                            HTTP_INTERNAL_SERVER_ERROR,
                            PagesErrorCodes.PAGE_BINDING_INVALID,
                            bindingOutcome = outcome,
                        ),
                    )
                } else {
                    SingleExecutionResult.Ok(PagesBindingReadOutcome.OptionalUnavailable(binding.id, outcome.diagnostic))
                }
            }
        }

    private fun mapTemporaryBindingFailure(
        binding: PipelineBindingDescriptor,
        outcome: ReadOutcome.Temporary,
        ctx: PagesReadContext,
    ): SingleExecutionResult =
        when (outcome.reason) {
            TemporaryReason.AUTHORITY_UNAVAILABLE -> {
                val whole = ctx.recordWholeFailureAndCancel(PagesWholeReadFailure.AuthorityUnavailable(binding.id))
                SingleExecutionResult.RequiredFailure(mapWholeFailureForLive(whole))
            }

            TemporaryReason.BINDING_LOCAL -> {
                if (binding.required) {
                    SingleExecutionResult.RequiredFailure(
                        PagesCoordinatorReadResult.Refused(
                            HTTP_SERVICE_UNAVAILABLE,
                            PagesErrorCodes.PAGE_UNAVAILABLE,
                            bindingOutcome = outcome,
                        ),
                    )
                } else {
                    SingleExecutionResult.Ok(PagesBindingReadOutcome.OptionalUnavailable(binding.id, outcome.diagnostic))
                }
            }
        }

    private fun mapWholeFailureForLive(whole: PagesWholeReadFailure): PagesCoordinatorReadResult.Refused =
        when (whole) {
            PagesWholeReadFailure.SourceCapacityExhausted -> {
                PagesCoordinatorReadResult.Refused(
                    status = HTTP_TOO_MANY_REQUESTS,
                    code = PagesErrorCodes.PAGE_BUSY,
                    retryAfterSeconds = 1,
                    wholeReadFailure = whole,
                )
            }

            PagesWholeReadFailure.AdmissionRefused, PagesWholeReadFailure.DeadlineExpired -> {
                PagesCoordinatorReadResult.Refused(
                    status = HTTP_SERVICE_UNAVAILABLE,
                    code = PagesErrorCodes.PAGE_UNAVAILABLE,
                    wholeReadFailure = whole,
                )
            }

            is PagesWholeReadFailure.AuthorityUnavailable -> {
                PagesCoordinatorReadResult.Refused(
                    status = HTTP_SERVICE_UNAVAILABLE,
                    code = PagesErrorCodes.PAGE_UNAVAILABLE,
                    wholeReadFailure = whole,
                )
            }

            is PagesWholeReadFailure.AuthorityLost -> {
                PagesCoordinatorReadResult.Refused(
                    status = HTTP_NOT_FOUND,
                    code = PagesErrorCodes.PAGE_NOT_FOUND,
                    opaque = true,
                    wholeReadFailure = whole,
                )
            }

            is PagesWholeReadFailure.ProjectedBytesExceeded -> {
                PagesCoordinatorReadResult.Refused(
                    status = HTTP_PAYLOAD_TOO_LARGE,
                    code = PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
                    wholeReadFailure = whole,
                )
            }

            is PagesWholeReadFailure.PresentationFault -> {
                PagesCoordinatorReadResult.Refused(
                    status = HTTP_INTERNAL_SERVER_ERROR,
                    code = GENERIC_FAULT_CODE,
                    wholeReadFailure = whole,
                    correlationId = whole.correlationId,
                )
            }
        }

    companion object {
        private const val GENERIC_FAULT_CODE: String = "internal.error"
        private const val MAX_PAGE_NUMBER = 1000
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_CONFLICT = 409
        private const val HTTP_PAYLOAD_TOO_LARGE = 413
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_INTERNAL_SERVER_ERROR = 500
        private const val HTTP_SERVICE_UNAVAILABLE = 503
        private val coordCounter = AtomicInteger(0)
    }
}
