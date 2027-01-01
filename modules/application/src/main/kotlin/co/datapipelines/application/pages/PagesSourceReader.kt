package co.datapipelines.application.pages

import co.datapipelines.datasources.AuthorityLossReason
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.executor.DirectResultSink
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultBytes
import co.datapipelines.executor.UnrecordedExecuteRequest
import co.datapipelines.executor.UnrecordedExecutionException
import co.datapipelines.executor.UnrecordedSubPipelineRunner
import co.datapipelines.pages.ColumnFact
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.PagesSourceDescriptors
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PermanentReason
import co.datapipelines.pages.ProjectedRows
import co.datapipelines.pages.ReadOutcome
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.ReadRequest
import co.datapipelines.pages.SourceReader
import co.datapipelines.pages.TemporaryReason
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.JsonEncoder
import co.datapipelines.typesystem.LogicalType
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.BooleanNode
import com.fasterxml.jackson.databind.node.DecimalNode
import com.fasterxml.jackson.databind.node.DoubleNode
import com.fasterxml.jackson.databind.node.LongNode
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.node.TextNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Thrown by [ProjectedRows.next] when a mid-stream byte limit, deadline, authority, or capacity fault occurs. */
class PagesStreamFailureException(
    val outcome: ReadOutcome,
    val wholeReadFailure: PagesWholeReadFailure? = null,
) : RuntimeException("Pages source stream terminated")

/**
 * Production Application [SourceReader] implementation (#1352 A1–A3).
 *
 * - [describe] performs zero executions and zero execution-admission requests.
 * - [read] enforces admission, approved source incarnations, released pins, unrecorded DAG execution,
 *   incremental `maxSourceBytes` accounting via [ResultBytes.rowBytes] (with exact-fit cursor-end verification),
 *   atomic `maxProjectedBytes` accounting, lazy schema delivery before row 0, and clean cancellation/closure.
 * - Never throws an uncaught exception from [read]; returns a typed [ReadOutcome] so stock boot and browser
 *   sample calibration paths stay fail-closed and safe.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class PagesSourceReader(
    internal val graphAdmission: PagesGraphAdmission,
    private val executorFactory: (UUID) -> PipelineExecutor,
    private val subPipelineRunner: UnrecordedSubPipelineRunner,
    internal val admission: PagesExecutionAdmission = RefusingPagesExecutionAdmission,
    internal val nanoClock: () -> Long = System::nanoTime,
    private val onExecutionStarted: (() -> Unit)? = null,
    internal val datasourceRegistry: DatasourceRegistry? = null,
) : SourceReader {
    override fun describe(request: DescribeRequest): DescribeOutcome = graphAdmission.describe(request)

    /** Returns a copy sharing the wired graph admission and unrecorded executors with overridden admission, clock, or hook. */
    fun withAdmission(
        admission: PagesExecutionAdmission = this.admission,
        nanoClock: () -> Long = this.nanoClock,
        onExecutionStarted: (() -> Unit)? = this.onExecutionStarted,
    ): PagesSourceReader =
        PagesSourceReader(
            graphAdmission = graphAdmission,
            executorFactory = executorFactory,
            subPipelineRunner = subPipelineRunner,
            admission = admission,
            nanoClock = nanoClock,
            onExecutionStarted = onExecutionStarted,
            datasourceRegistry = datasourceRegistry,
        )

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    override fun read(request: ReadRequest): ReadOutcome {
        val activeCtx = PagesActiveReadContext.currentContext()
        val bindingId = PagesActiveReadContext.currentBindingId() ?: "binding"
        if (request.deadlineNanos - nanoClock() <= 0L) {
            activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.DeadlineExpired)
            return ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Request deadline expired")
        }
        if (request.cancellation.cancelled() || activeCtx?.isCancelled() == true) {
            return ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Read cancelled before start")
        }

        val standaloneHandle = acquireStandaloneIfNeeded(request, activeCtx)
        if (activeCtx == null && standaloneHandle == null) {
            return ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, "Pages source execution admission refused")
        }
        if (activeCtx != null && !activeCtx.admission.isCurrent()) {
            activeCtx.recordWholeFailureAndCancel(PagesWholeReadFailure.AdmissionRefused)
            return ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, "Pages source execution admission lost")
        }

        return try {
            executeBoundedRead(request, activeCtx, bindingId, standaloneHandle)
        } catch (_: Exception) {
            standaloneHandle?.let { runCatching { it.close() } }
            ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Pages source execution failed")
        }
    }

    private fun acquireStandaloneIfNeeded(
        request: ReadRequest,
        activeCtx: PagesReadContext?,
    ): PagesExecutionAdmissionHandle? {
        if (activeCtx != null) return null
        val workspaceId = parseUuid(request.workspaceId) ?: return null
        val purpose =
            when (request.purpose) {
                ReadPurpose.PROBE -> PagesAdmissionPurpose.PROBE
                ReadPurpose.PREVIEW -> PagesAdmissionPurpose.PREVIEW
                ReadPurpose.SITE_READ, ReadPurpose.DESIGN_VALIDATION -> PagesAdmissionPurpose.SITE_READ
            }
        val scope = PagesAdmissionScope(workspaceId, site = "pages", purpose = purpose, deadlineNanos = request.deadlineNanos)
        return when (val acquired = admission.acquire(scope)) {
            is PagesAdmissionAcquireResult.Admitted -> acquired.handle
            PagesAdmissionAcquireResult.ConfirmedFull, PagesAdmissionAcquireResult.Refused -> null
        }
    }

    @Suppress("ReturnCount")
    private fun executeBoundedRead(
        request: ReadRequest,
        activeCtx: PagesReadContext?,
        bindingId: String,
        standaloneHandle: PagesExecutionAdmissionHandle?,
    ): ReadOutcome {
        val workspaceId =
            parseUuid(request.workspaceId) ?: run {
                standaloneHandle?.close()
                return ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, "Invalid workspace identifier")
            }
        val pipelinePin =
            request.pins.firstOrNull { it.family == "pipeline" } ?: run {
                standaloneHandle?.close()
                return ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, "ReadRequest carries no pipeline pin")
            }
        val approvedSources = resolveApprovedSources(request, activeCtx)
        val admittedGraph =
            when (val res = graphAdmission.resolveForRead(workspaceId, pipelinePin, approvedSources)) {
                is GraphAdmissionResult.Admitted -> {
                    res.graph
                }

                is GraphAdmissionResult.Rejected -> {
                    standaloneHandle?.close()
                    return ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, res.message)
                }

                is GraphAdmissionResult.AuthorityLost -> {
                    standaloneHandle?.close()
                    activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.AuthorityLost(bindingId, res.reason))
                    return ReadOutcome.Permanent(PermanentReason.AUTHORITY_LOST, res.message)
                }

                GraphAdmissionResult.ProviderUnavailable -> {
                    standaloneHandle?.close()
                    activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.AuthorityUnavailable(bindingId))
                    return ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, "Metadata provider unavailable")
                }
            }

        return startStreamingExecution(workspaceId, request, admittedGraph, approvedSources, activeCtx, bindingId, standaloneHandle)
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun startStreamingExecution(
        workspaceId: UUID,
        request: ReadRequest,
        graph: AdmittedPagesGraph,
        approvedSources: Map<String, UUID>,
        activeCtx: PagesReadContext?,
        bindingId: String,
        standaloneHandle: PagesExecutionAdmissionHandle?,
    ): ReadOutcome {
        val handle = activeCtx?.admission ?: checkNotNull(standaloneHandle)
        val closed = AtomicBoolean(false)
        val nextDemand = Semaphore(0)
        val itemQueue = ArrayBlockingQueue<RowStep>(1)
        val headerFuture = CompletableFuture<HeaderOutcome>()
        val localCancelled = {
            closed.get() || activeCtx?.isCancelled() == true || (activeCtx == null && request.cancellation.cancelled())
        }
        val admittedCheck = { !localCancelled() && handle.isCurrent() }

        val sink =
            DirectResultSink { schema, rows ->
                streamCursor(
                    schema = schema,
                    rows = rows,
                    request = request,
                    activeCtx = activeCtx,
                    bindingId = bindingId,
                    closed = closed,
                    localCancelled = localCancelled,
                    admittedCheck = admittedCheck,
                    headerFuture = headerFuture,
                    nextDemand = nextDemand,
                    itemQueue = itemQueue,
                )
            }

        val unrecordedRequest =
            buildUnrecordedRequest(workspaceId, request, graph, approvedSources, activeCtx, sink, admittedCheck, localCancelled)

        onExecutionStarted?.invoke()
        val workerFuture =
            streamPool.submit {
                runProducer(workspaceId, unrecordedRequest, activeCtx, bindingId, headerFuture, itemQueue)
            }

        return awaitHeader(
            headerFuture = headerFuture,
            workerFuture = workerFuture,
            request = request,
            activeCtx = activeCtx,
            closed = closed,
            nextDemand = nextDemand,
            itemQueue = itemQueue,
            standaloneHandle = standaloneHandle,
        )
    }

    @Suppress("LongParameterList")
    private fun buildUnrecordedRequest(
        workspaceId: UUID,
        request: ReadRequest,
        graph: AdmittedPagesGraph,
        approvedSources: Map<String, UUID>,
        activeCtx: PagesReadContext?,
        sink: DirectResultSink,
        admittedCheck: () -> Boolean,
        localCancelled: () -> Boolean,
    ): UnrecordedExecuteRequest =
        UnrecordedExecuteRequest(
            pipelineId = graph.rootPipelineId,
            pipelineVersion = graph.rootVersion,
            pipeline = graph.rootPipeline,
            workspaceId = workspaceId,
            site = activeCtx?.site ?: "pages",
            purpose = request.purpose.name,
            approvedSources = approvedSources,
            parameters = encodeBinds(request.binds),
            directSink = sink,
            deadlineNanos = request.deadlineNanos,
            admitted = admittedCheck,
            cancelled = localCancelled,
            templatePins = graph.executionTemplatePins(),
            requirePinnedBodyHash = { id, version, hash -> verifyPinnedHash(graph, id, version, hash) },
            pipelineAdmission = { pipeline, _, _ ->
                graphAdmission.checkPipelinePagesRules(pipeline)?.let { msg ->
                    throw UnrecordedExecutionException.BindingDefect("page.binding_invalid", msg)
                }
            },
            unrecordedSubPipelineRunner = subPipelineRunner,
            onCapacityExhausted = {
                activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.SourceCapacityExhausted)
            },
            maxSourceBytes = request.sourceByteBudget,
            nanoClock = nanoClock,
        )

    @Suppress("TooGenericExceptionCaught")
    private fun runProducer(
        workspaceId: UUID,
        request: UnrecordedExecuteRequest,
        activeCtx: PagesReadContext?,
        bindingId: String,
        headerFuture: CompletableFuture<HeaderOutcome>,
        itemQueue: ArrayBlockingQueue<RowStep>,
    ) {
        try {
            runBlocking {
                executorFactory(workspaceId).executeUnrecorded(request)
            }
            if (!headerFuture.isDone) {
                headerFuture.complete(
                    HeaderOutcome.Failed(
                        ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, "Pipeline delivered no caller result"),
                    ),
                )
            } else {
                itemQueue.offer(RowStep.End)
            }
        } catch (t: Throwable) {
            val (outcome, whole) = mapFailure(t, activeCtx, bindingId)
            if (!headerFuture.isDone) {
                headerFuture.complete(HeaderOutcome.Failed(outcome))
            } else {
                itemQueue.offer(RowStep.Failed(outcome, whole))
            }
        }
    }

    @Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod")
    private fun streamCursor(
        schema: List<ColumnSchema>,
        rows: Sequence<List<Any?>>,
        request: ReadRequest,
        activeCtx: PagesReadContext?,
        bindingId: String,
        closed: AtomicBoolean,
        localCancelled: () -> Boolean,
        admittedCheck: () -> Boolean,
        headerFuture: CompletableFuture<HeaderOutcome>,
        nextDemand: Semaphore,
        itemQueue: ArrayBlockingQueue<RowStep>,
    ) {
        val columnFacts = toColumnFacts(schema)
        val indexByName = schema.withIndex().groupBy({ it.value.name }, { it.index })
        val projectedColToField = request.projection.entries.associate { it.value to it.key }
        val extraOrderCols = request.order.filter { it !in projectedColToField }
        headerFuture.complete(HeaderOutcome.Ready(columnFacts))

        var usedSourceBytes = 0L
        var usedLocalProjectedBytes = 0L
        val iterator = rows.iterator()

        while (!closed.get()) {
            if (!awaitDemand(nextDemand, request.deadlineNanos, localCancelled, admittedCheck)) return
            if (closed.get()) return
            checkStreamHealth(request.deadlineNanos, localCancelled, admittedCheck)
            if (!iterator.hasNext()) {
                itemQueue.put(RowStep.End)
                return
            }
            val rawRow = iterator.next()
            val rowBytes = ResultBytes.rowBytes(rawRow, schema)
            usedSourceBytes += rowBytes
            if (usedSourceBytes > request.sourceByteBudget) {
                throw UnrecordedExecutionException.SourceBytesExceeded()
            }
            if (usedSourceBytes == request.sourceByteBudget && iterator.hasNext()) {
                // Exact fit requires cursor end; any additional row exceeds maxSourceBytes.
                throw UnrecordedExecutionException.SourceBytesExceeded()
            }

            val mapped = mapRow(rawRow, schema, indexByName, request.projection, extraOrderCols)
            val publicOnly = mapped.filterKeys { it in request.projection }
            val projectedBytes = PagesSourceDescriptors.canonicalProjectedRowBytes(publicOnly)
            if (activeCtx != null) {
                if (!activeCtx.chargeProjectedBytes(projectedBytes, bindingId)) {
                    itemQueue.put(
                        RowStep.Failed(
                            ReadOutcome.ProjectedBytesExceeded("Projected bytes exceeded max-projected-bytes"),
                            PagesWholeReadFailure.ProjectedBytesExceeded(bindingId),
                        ),
                    )
                    return
                }
            } else {
                usedLocalProjectedBytes += projectedBytes
                if (usedLocalProjectedBytes > request.projectedByteBudget) {
                    itemQueue.put(
                        RowStep.Failed(
                            ReadOutcome.ProjectedBytesExceeded("Projected bytes exceeded max-projected-bytes"),
                            PagesWholeReadFailure.ProjectedBytesExceeded(bindingId),
                        ),
                    )
                    return
                }
            }
            itemQueue.put(RowStep.Row(mapped))
        }
    }

    private fun awaitDemand(
        nextDemand: Semaphore,
        deadlineNanos: Long,
        localCancelled: () -> Boolean,
        admittedCheck: () -> Boolean,
    ): Boolean {
        while (true) {
            if (localCancelled()) return false
            val remaining = deadlineNanos - nanoClock()
            if (remaining <= 0L) throw UnrecordedExecutionException.DeadlineExpired()
            if (!admittedCheck()) throw UnrecordedExecutionException.AdmissionRefused()
            val slice = minOf(remaining, TimeUnit.MILLISECONDS.toNanos(POLL_SLICE_MS))
            if (nextDemand.tryAcquire(slice, TimeUnit.NANOSECONDS)) return true
        }
    }

    private fun checkStreamHealth(
        deadlineNanos: Long,
        localCancelled: () -> Boolean,
        admittedCheck: () -> Boolean,
    ) {
        val failure =
            when {
                localCancelled() -> UnrecordedExecutionException.Cancelled()
                deadlineNanos - nanoClock() <= 0L -> UnrecordedExecutionException.DeadlineExpired()
                !admittedCheck() -> UnrecordedExecutionException.AdmissionRefused()
                else -> null
            }
        if (failure != null) throw failure
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun awaitHeader(
        headerFuture: CompletableFuture<HeaderOutcome>,
        workerFuture: java.util.concurrent.Future<*>,
        request: ReadRequest,
        activeCtx: PagesReadContext?,
        closed: AtomicBoolean,
        nextDemand: Semaphore,
        itemQueue: ArrayBlockingQueue<RowStep>,
        standaloneHandle: PagesExecutionAdmissionHandle?,
    ): ReadOutcome {
        while (true) {
            val remaining = request.deadlineNanos - nanoClock()
            if (remaining <= 0L) {
                activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.DeadlineExpired)
                closeResources(closed, nextDemand, itemQueue, workerFuture, standaloneHandle)
                return ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Request deadline expired")
            }
            if (request.cancellation.cancelled() || activeCtx?.isCancelled() == true) {
                closeResources(closed, nextDemand, itemQueue, workerFuture, standaloneHandle)
                return ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Read cancelled")
            }
            val slice = minOf(remaining, TimeUnit.MILLISECONDS.toNanos(POLL_SLICE_MS))
            try {
                return when (val header = headerFuture.get(slice, TimeUnit.NANOSECONDS)) {
                    is HeaderOutcome.Failed -> {
                        closeResources(closed, nextDemand, itemQueue, workerFuture, standaloneHandle)
                        header.outcome
                    }

                    is HeaderOutcome.Ready -> {
                        ReadOutcome.Rows(
                            schema = header.schema,
                            rows =
                                BoundedProjectedRows(
                                    request = request,
                                    activeCtx = activeCtx,
                                    closed = closed,
                                    nextDemand = nextDemand,
                                    itemQueue = itemQueue,
                                    workerFuture = workerFuture,
                                    standaloneHandle = standaloneHandle,
                                    nanoClock = nanoClock,
                                ),
                        )
                    }
                }
            } catch (_: TimeoutException) {
                continue
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                closeResources(closed, nextDemand, itemQueue, workerFuture, standaloneHandle)
                return ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Read interrupted")
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun mapFailure(
        t: Throwable,
        activeCtx: PagesReadContext?,
        bindingId: String,
    ): Pair<ReadOutcome, PagesWholeReadFailure?> {
        val unwrapped = unwrapUnrecorded(t)
        return when (unwrapped) {
            is UnrecordedExecutionException.CapacityExhausted -> {
                val whole =
                    activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.SourceCapacityExhausted)
                        ?: PagesWholeReadFailure.SourceCapacityExhausted
                ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Script pool capacity exhausted") to whole
            }

            is UnrecordedExecutionException.AdmissionRefused -> {
                val whole =
                    activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.AdmissionRefused)
                        ?: PagesWholeReadFailure.AdmissionRefused
                ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, "Pages source admission refused") to whole
            }

            is UnrecordedExecutionException.DeadlineExpired -> {
                val whole =
                    activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.DeadlineExpired)
                        ?: PagesWholeReadFailure.DeadlineExpired
                ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Request deadline expired") to whole
            }

            is UnrecordedExecutionException.AuthorityLost -> {
                val whole =
                    activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.AuthorityLost(bindingId, unwrapped.reason))
                        ?: PagesWholeReadFailure.AuthorityLost(bindingId, unwrapped.reason)
                ReadOutcome.Permanent(PermanentReason.AUTHORITY_LOST, "Datasource authority lost") to whole
            }

            is UnrecordedExecutionException.AuthorityUnavailable -> {
                val whole =
                    activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.AuthorityUnavailable(bindingId))
                        ?: PagesWholeReadFailure.AuthorityUnavailable(bindingId)
                ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, "Certification authority unavailable") to whole
            }

            is UnrecordedExecutionException.SourceBytesExceeded -> {
                ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, "Source row bytes exceeded max-source-bytes") to null
            }

            is UnrecordedExecutionException.BindingLocalTemporary -> {
                ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Temporary source acquisition failure") to null
            }

            is UnrecordedExecutionException.BindingDefect -> {
                ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, unwrapped.message ?: "Binding defect") to null
            }

            is UnrecordedExecutionException.Cancelled, is CancellationException -> {
                ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Read cancelled") to activeCtx?.currentWholeFailure()
            }

            else -> {
                ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, "Pipeline execution failed") to null
            }
        }
    }

    private fun unwrapUnrecorded(t: Throwable): Throwable {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is UnrecordedExecutionException) return cur
            cur = cur.cause
        }
        return t
    }

    private fun verifyPinnedHash(
        graph: AdmittedPagesGraph,
        pipelineId: UUID,
        version: Int,
        actualHash: String,
    ) {
        val expected =
            graph.pipelinesByRef.values.firstOrNull { it.pipelineId == pipelineId && it.version == version }
                ?: throw UnrecordedExecutionException.BindingDefect("page.binding_invalid", "Pipeline pin not in admitted closure")
        if (expected.bodyHash != actualHash) {
            throw UnrecordedExecutionException.BindingDefect("page.binding_invalid", "Pipeline body hash changed")
        }
    }

    private fun resolveApprovedSources(
        request: ReadRequest,
        activeCtx: PagesReadContext?,
    ): Map<String, UUID> {
        if (activeCtx != null && activeCtx.approvedSources.isNotEmpty()) {
            return activeCtx.approvedSources
        }
        val parsed = linkedMapOf<String, UUID>()
        for (entry in request.approvedSources) {
            val sep = entry.indexOf('=')
            val validSep = sep in 1 until entry.length - 1
            val uuid = if (validSep) parseUuid(entry.substring(sep + 1)) else null
            if (uuid != null) parsed[entry.substring(0, sep)] = uuid
        }
        return parsed
    }

    private fun toColumnFacts(schema: List<ColumnSchema>): List<ColumnFact> =
        schema.mapNotNull { col ->
            val pagesType = PagesGraphAdmission.logicalToPagesType(col.type) ?: return@mapNotNull null
            ColumnFact(col.name, pagesType, col.nullable)
        }

    private fun mapRow(
        rawRow: List<Any?>,
        schema: List<ColumnSchema>,
        indexByName: Map<String, List<Int>>,
        projection: Map<String, String>,
        extraOrderCols: List<String>,
    ): Map<String, PagesValue?> {
        val out = linkedMapOf<String, PagesValue?>()
        for ((fieldId, colName) in projection) {
            val idx = indexByName[colName]?.singleOrNull()
            out[fieldId] = if (idx == null) null else toPagesValue(rawRow[idx], schema[idx])
        }
        for (orderCol in extraOrderCols) {
            val idx = indexByName[orderCol]?.singleOrNull()
            out[orderCol] = if (idx == null) null else toPagesValue(rawRow[idx], schema[idx])
        }
        return out
    }

    @Suppress("CyclomaticComplexMethod")
    private fun toPagesValue(
        raw: Any?,
        col: ColumnSchema,
    ): PagesValue? {
        if (raw == null) return null
        val encoded = JsonEncoder.encode(raw, col) ?: return null
        return when (col.type) {
            LogicalType.BOOLEAN -> {
                PagesValue.Bool(encoded as Boolean)
            }

            LogicalType.INTEGER -> {
                PagesValue.Integral((encoded as Number).toLong())
            }

            LogicalType.BIGINTEGER -> {
                PagesValue.Text(encoded.toString())
            }

            LogicalType.DECIMAL -> {
                if (col.isApproximateNumeric) {
                    PagesValue.Approximate((encoded as Number).toDouble())
                } else {
                    PagesValue.Exact(encoded as? BigDecimal ?: BigDecimal(encoded.toString()))
                }
            }

            LogicalType.BIGDECIMAL -> {
                PagesValue.Text(encoded.toString())
            }

            LogicalType.STRING, LogicalType.DATE, LogicalType.TIME, LogicalType.TIMESTAMP -> {
                PagesValue.Text(encoded.toString())
            }

            LogicalType.BINARY, LogicalType.NULL -> {
                null
            }
        }
    }

    internal fun encodeBinds(binds: Map<String, PagesValue?>): Map<String, JsonNode> =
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

    private fun parseUuid(raw: String): UUID? =
        try {
            UUID.fromString(raw)
        } catch (_: IllegalArgumentException) {
            null
        }

    private sealed interface HeaderOutcome {
        data class Ready(
            val schema: List<ColumnFact>,
        ) : HeaderOutcome

        data class Failed(
            val outcome: ReadOutcome,
        ) : HeaderOutcome
    }

    private sealed interface RowStep {
        data class Row(
            val values: Map<String, PagesValue?>,
        ) : RowStep

        data object End : RowStep

        data class Failed(
            val outcome: ReadOutcome,
            val wholeReadFailure: PagesWholeReadFailure?,
        ) : RowStep
    }

    @Suppress("LongParameterList")
    private class BoundedProjectedRows(
        private val request: ReadRequest,
        private val activeCtx: PagesReadContext?,
        private val closed: AtomicBoolean,
        private val nextDemand: Semaphore,
        private val itemQueue: ArrayBlockingQueue<RowStep>,
        private val workerFuture: java.util.concurrent.Future<*>,
        private val standaloneHandle: PagesExecutionAdmissionHandle?,
        private val nanoClock: () -> Long,
    ) : ProjectedRows {
        private var finished = false

        @Suppress("ReturnCount", "ThrowsCount")
        override fun next(): Map<String, PagesValue?>? {
            if (finished || closed.get()) return null
            nextDemand.release()
            while (true) {
                val remaining = request.deadlineNanos - nanoClock()
                if (remaining <= 0L) {
                    val whole =
                        activeCtx?.recordWholeFailureAndCancel(PagesWholeReadFailure.DeadlineExpired)
                            ?: PagesWholeReadFailure.DeadlineExpired
                    close()
                    throw PagesStreamFailureException(
                        ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Request deadline expired"),
                        whole,
                    )
                }
                if (request.cancellation.cancelled() || activeCtx?.isCancelled() == true) {
                    close()
                    throw PagesStreamFailureException(
                        ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Read cancelled"),
                        activeCtx?.currentWholeFailure(),
                    )
                }
                val slice = minOf(remaining, TimeUnit.MILLISECONDS.toNanos(POLL_SLICE_MS))
                val step =
                    try {
                        itemQueue.poll(slice, TimeUnit.NANOSECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        close()
                        throw PagesStreamFailureException(ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Interrupted"))
                    } ?: continue
                return when (step) {
                    is RowStep.Row -> {
                        step.values
                    }

                    RowStep.End -> {
                        finished = true
                        null
                    }

                    is RowStep.Failed -> {
                        finished = true
                        close()
                        throw PagesStreamFailureException(step.outcome, step.wholeReadFailure)
                    }
                }
            }
        }

        override fun close() {
            closeResources(closed, nextDemand, itemQueue, workerFuture, standaloneHandle)
        }
    }

    companion object {
        private const val POLL_SLICE_MS = 10L
        private const val CLOSE_AWAIT_MS = 250L
        private val threadCounter = AtomicInteger(0)
        private val streamPool: ExecutorService =
            Executors.newCachedThreadPool { task ->
                Thread(task, "dp-pages-source-${threadCounter.incrementAndGet()}").apply { isDaemon = true }
            }

        private fun closeResources(
            closed: AtomicBoolean,
            nextDemand: Semaphore,
            itemQueue: ArrayBlockingQueue<RowStep>,
            workerFuture: java.util.concurrent.Future<*>,
            standaloneHandle: PagesExecutionAdmissionHandle?,
        ) {
            if (!closed.compareAndSet(false, true)) return
            itemQueue.clear()
            nextDemand.release()
            // Interrupting runBlocking first cancels the executor watchdog before it can cancel JDBC.
            // Let the watchdog observe closed and release the lease before falling back to interruption.
            try {
                workerFuture.get(CLOSE_AWAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                workerFuture.cancel(true)
            } catch (_: InterruptedException) {
                workerFuture.cancel(true)
                Thread.currentThread().interrupt()
            } catch (_: java.util.concurrent.ExecutionException) {
                // The producer has exited and already published its failure through the stream.
            }
            standaloneHandle?.let { runCatching { it.close() } }
        }
    }
}
