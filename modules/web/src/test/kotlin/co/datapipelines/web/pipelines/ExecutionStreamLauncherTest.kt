package co.datapipelines.web.pipelines

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.events.ExecutionStarted
import co.datapipelines.events.PipelineCompleted
import co.datapipelines.executor.ExecutionCancellationService
import co.datapipelines.executor.ExecutionProgress
import co.datapipelines.executor.IdempotencyOutcome
import co.datapipelines.executor.IdempotencyStore
import co.datapipelines.executor.PipelineConcurrencyLimitException
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultReference
import co.datapipelines.executor.ResultStore
import co.datapipelines.pipeline.Parameter
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.config.IdempotencyProperties
import co.datapipelines.web.config.SseProperties
import co.datapipelines.web.metrics.WebMetrics
import co.datapipelines.web.sse.ExecutionStreamRegistry
import co.datapipelines.web.sse.ReplayRead
import co.datapipelines.web.sse.SseLogStreamer
import com.fasterxml.jackson.databind.json.JsonMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import org.springframework.dao.QueryTimeoutException
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.time.Instant
import java.util.UUID

/**
 * The launch flow (rest-api §3.5/§6, §12.1): the stream cap, the up-front parameter gate, the
 * idempotency reservation, and the retry attach.
 */
class ExecutionStreamLauncherTest {
    private val idempotencyStore = mockk<IdempotencyStore>()
    private val streamer = mockk<SseLogStreamer>()
    private val executionRepository = mockk<co.datapipelines.executor.ExecutionRepository>()
    private val userId = UUID.randomUUID()
    private val pipelineId = UUID.randomUUID()
    private val correlationId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()
    private lateinit var registry: ExecutionStreamRegistry

    @BeforeEach
    fun freshRegistry() {
        registry =
            ExecutionStreamRegistry(
                SseProperties(maxStreamsPerUser = 1),
                mockk<ExecutionCancellationService>(),
                JsonMapper.builder().build(),
            )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun launcher(
        scope: CoroutineScope = CoroutineScope(UnconfinedTestDispatcher()),
        store: IdempotencyStore = idempotencyStore,
        resultStore: ResultStore = mockk(),
        results: co.datapipelines.executor.ExecutionResults? = null,
        executorFactory: (co.datapipelines.web.sse.WebEventEmitter) -> PipelineExecutor,
    ): ExecutionStreamLauncher =
        ExecutionStreamLauncher(
            templateEngines = mockk(),
            datasourceRegistry = mockk(),
            stagingFactory = mockk(),
            writebackRunner = mockk(),
            resultStore = resultStore,
            cancellationRegistry = mockk(),
            cancellationFlags = mockk(),
            executionSlots = mockk(),
            executorDispatcher = mockk(),
            // The launcher reads the #311 lifecycle bound off the config at emit construction.
            executorConfig =
                mockk {
                    every { lifecycleWriteTimeoutSeconds } returns 10
                },
            resultUrls = mockk(),
            executorMetrics = mockk(),
            executionProgress = ExecutionProgress.NONE,
            persistenceDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            streams = registry,
            eventLog = mockk(relaxed = true),
            streamer = streamer,
            authority = mockk(relaxed = true),
            eventRepository = mockk(relaxed = true),
            executionRepository = executionRepository,
            launcher =
                co.datapipelines.application.ExecutionLauncher(
                    idempotencyStore = store,
                    idempotencyTtlSeconds = IdempotencyProperties().ttlSeconds,
                    metrics = WebIdempotencyMetrics(WebMetrics(SimpleMeterRegistry())),
                ),
            mapper = JsonMapper.builder().build(),
            scope = scope,
            executorFactory = executorFactory,
            results = results,
        )

    private fun launchRequest(
        parameters: Map<String, com.fasterxml.jackson.databind.JsonNode> = emptyMap(),
        key: String? = null,
    ) = ExecuteLaunch(
        pipelineId = pipelineId,
        pipelineVersion = 1,
        pipeline = pipeline(),
        principal =
            AuthenticatedPrincipal(
                userId,
                "a@b.c",
                "A",
                AuthMethod.API_KEY,
                "dpk_x",
                workspace = WorkspaceContext(workspaceId, "acme"),
            ),
        parameters = parameters,
        parametersJson = "{}",
        correlationId = correlationId,
        resultTtlSeconds = null,
        idempotencyKey = key,
    )

    private fun pipeline() =
        Pipeline(
            schemaVersion = 1,
            name = "test/p",
            displayName = "P",
            description = "",
            settings = PipelineSettings(),
            parameters = emptyMap(),
            nodes = emptyList(),
        )

    private data class Release(
        val user: UUID,
        val key: String,
        val execution: UUID,
    )

    private class RecordingReservations : IdempotencyStore {
        val held = mutableMapOf<Pair<UUID, String>, UUID>()
        val releases = mutableListOf<Release>()
        val trace = mutableListOf<String>()
        var cleanupError: Throwable? = null

        override fun reserve(
            userId: UUID,
            idempotencyKey: String,
            requestHash: String,
            executionId: UUID,
            ttlSeconds: Long,
        ): IdempotencyOutcome {
            val key = userId to idempotencyKey
            val existing = held[key]
            if (existing != null) return IdempotencyOutcome.Existing(existing)
            held[key] = executionId
            trace += "reserved"
            return IdempotencyOutcome.Reserved(executionId)
        }

        override fun release(
            userId: UUID,
            idempotencyKey: String,
            executionId: UUID,
        ): Boolean {
            releases += Release(userId, idempotencyKey, executionId)
            trace += "released"
            cleanupError?.let { throw it }
            return held.remove(userId to idempotencyKey, executionId)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["exception", "error"])
    fun `construction failure releases its exact reservation before propagating and retry starts`(kind: String) {
        val store = RecordingReservations()
        val failure = if (kind == "error") AssertionError("construction") else IllegalStateException("construction")
        var reserved: UUID? = null
        val launch =
            launcher(store = store) {
                reserved = store.held[userId to "construction"]
                throw failure
            }
        val caught = shouldThrow<Throwable> { launch.launch(launchRequest(key = "construction")) }
        store.trace += "propagated"
        val trace = store.trace.toList()
        assertRetryStarts(store, "construction")

        caught shouldBeSameInstanceAs failure
        store.releases shouldBe listOf(Release(userId, "construction", requireNotNull(reserved)))
        trace shouldBe listOf("reserved", "released", "propagated")
    }

    @Test
    fun `failure before emitter construction still releases the claimed reservation`() {
        val store = RecordingReservations()
        val request = launchRequest(key = "context")
        val error =
            shouldThrow<co.datapipelines.auth.WorkspaceMembershipRequiredException> {
                launcher(
                    store = store,
                ) { error("factory must not run") }.launch(request.copy(principal = request.principal.copy(workspace = null)))
            }
        error.message shouldBe "Principal has no active workspace (zero memberships)"
        store.releases.single().user shouldBe userId
        store.releases.single().key shouldBe "context"
        store.trace shouldBe listOf("reserved", "released")
        assertRetryStarts(store, "context")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `executor Error releases only before first emit and reaches original error boundary`(emitFirst: Boolean) {
        runTest {
            val store = RecordingReservations()
            val failure = AssertionError("executor")
            val failures = mutableListOf<Throwable>()
            val job = kotlinx.coroutines.SupervisorJob()
            val scope =
                CoroutineScope(
                    StandardTestDispatcher(testScheduler) + job +
                        kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
                            store.trace += "propagated"
                            failures += error
                        },
                )
            val executor = mockk<PipelineExecutor>()
            lateinit var emitter: co.datapipelines.web.sse.WebEventEmitter
            var reserved: UUID? = null
            coEvery { executor.execute(any()) } coAnswers {
                if (emitFirst) {
                    emitter.emit(ExecutionStarted(requireNotNull(reserved), pipelineId, 1, emptyMap(), startedAt = Instant.now()))
                }
                throw failure
            }
            try {
                val sse =
                    launcher(scope = scope, store = store) {
                        emitter = it
                        reserved = store.held[userId to "executor"]
                        executor
                    }.launch(launchRequest(key = "executor"))
                runCurrent()

                failures.single() shouldBeSameInstanceAs failure
                ReflectionTestUtils.getField(sse, "failure") shouldBe null
                registry.activeStreams shouldBe 0
                if (emitFirst) {
                    store.releases shouldBe emptyList()
                    store.held[userId to "executor"] shouldBe reserved
                    store.trace shouldBe listOf("reserved", "propagated")
                } else {
                    store.releases shouldBe listOf(Release(userId, "executor", requireNotNull(reserved)))
                    store.trace shouldBe listOf("reserved", "released", "propagated")
                    assertRetryStarts(store, "executor")
                }
            } finally {
                job.cancel()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `scope cancellation without running body releases once and retry starts`(cancelBeforeLaunch: Boolean) {
        runTest {
            val store = RecordingReservations()
            val job = kotlinx.coroutines.SupervisorJob()
            val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + job)
            val executor = mockk<PipelineExecutor>()
            var reserved: UUID? = null
            if (cancelBeforeLaunch) job.cancel()
            launcher(scope = scope, store = store) {
                reserved = store.held[userId to "cancelled"]
                executor
            }.launch(launchRequest(key = "cancelled"))
            if (!cancelBeforeLaunch) job.cancel()
            runCurrent()
            job.join()

            io.mockk.coVerify(exactly = 0) { executor.execute(any()) }
            store.releases shouldBe listOf(Release(userId, "cancelled", requireNotNull(reserved)))
            assertRetryStarts(store, "cancelled")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["exception", "error"])
    fun `construction cleanup failure preserves identical original and retained reservation`(kind: String) {
        val store = RecordingReservations().apply { cleanupError = AssertionError("cleanup sentinel") }
        val failure = if (kind == "error") AssertionError("original sentinel") else IllegalStateException("original sentinel")
        var reserved: UUID? = null
        val caught =
            shouldThrow<Throwable> {
                launcher(store = store) {
                    reserved = store.held[userId to "cleanup"]
                    throw failure
                }.launch(launchRequest(key = "cleanup"))
            }
        store.trace += "propagated"

        caught shouldBeSameInstanceAs failure
        store.releases shouldBe listOf(Release(userId, "cleanup", requireNotNull(reserved)))
        store.held[userId to "cleanup"] shouldBe reserved
        store.trace shouldBe listOf("reserved", "released", "propagated")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `executor Error survives cleanup Error and reaches handler after release attempt`() {
        runTest {
            val store = RecordingReservations().apply { cleanupError = AssertionError("cleanup sentinel") }
            val failure = AssertionError("original sentinel")
            val failures = mutableListOf<Throwable>()
            val job = kotlinx.coroutines.SupervisorJob()
            val scope =
                CoroutineScope(
                    StandardTestDispatcher(testScheduler) + job +
                        kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
                            store.trace += "propagated"
                            failures += error
                        },
                )
            val executor = mockk<PipelineExecutor>()
            coEvery { executor.execute(any()) } throws failure
            try {
                launcher(scope = scope, store = store) { executor }.launch(launchRequest(key = "cleanup"))
                val reserved = requireNotNull(store.held[userId to "cleanup"])
                runCurrent()

                failures.single() shouldBeSameInstanceAs failure
                store.releases shouldBe listOf(Release(userId, "cleanup", reserved))
                store.trace shouldBe listOf("reserved", "released", "propagated")
                store.held[userId to "cleanup"] shouldBe reserved
            } finally {
                job.cancel()
            }
        }
    }

    @Test
    fun `unkeyed construction Error propagates without reservation or release`() {
        val store = RecordingReservations()
        val failure = AssertionError("construction")
        shouldThrow<AssertionError> { launcher(store = store) { throw failure }.launch(launchRequest()) } shouldBeSameInstanceAs failure
        store.held shouldBe emptyMap()
        store.releases shouldBe emptyList()
        store.trace shouldBe emptyList()
    }

    @Test
    fun `construction cleanup preserves another user and a replacement execution`() {
        val store = RecordingReservations()
        val otherUser = UUID.randomUUID()
        val otherExecution = UUID.randomUUID()
        val replacement = UUID.randomUUID()
        store.held[otherUser to "ownership"] = otherExecution
        var reserved: UUID? = null
        shouldThrow<AssertionError> {
            launcher(store = store) {
                reserved = store.held[userId to "ownership"]
                store.held[userId to "ownership"] = replacement
                throw AssertionError("construction")
            }.launch(launchRequest(key = "ownership"))
        }
        store.releases shouldBe listOf(Release(userId, "ownership", requireNotNull(reserved)))
        store.held shouldBe mapOf((otherUser to "ownership") to otherExecution, (userId to "ownership") to replacement)
    }

    private fun assertRetryStarts(
        store: RecordingReservations,
        key: String,
    ) {
        val retry = co.datapipelines.application.ExecutionLauncher(store, IdempotencyProperties().ttlSeconds)
        val decision = retry.decide(launchRequest(key = key).toLaunch())
        (decision is co.datapipelines.application.LaunchDecision.Start) shouldBe true
    }

    private fun refusal(kind: String): Exception =
        when (kind) {
            "slot" -> PipelineConcurrencyLimitException(co.datapipelines.executor.LimitScope.PER_USER, 1)
            "mapped" -> DatapipelinesException(PipelineErrorCodes.Result.EXPIRED, "pre-start refusal")
            else -> IllegalStateException("pre-start failure")
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @ParameterizedTest
    @ValueSource(strings = ["slot", "mapped", "unexpected"])
    fun `every pre-start failure releases before completing the stream`(kind: String) {
        runTest {
            val reserved = UUID.randomUUID()
            val error = refusal(kind)
            val executor = mockk<PipelineExecutor>()
            coEvery { executor.execute(any()) } throws error
            every { idempotencyStore.reserve(userId, "release", any(), any(), any()) } returns IdempotencyOutcome.Reserved(reserved)
            lateinit var sse: SseEmitter
            every { idempotencyStore.release(userId, "release", reserved) } answers {
                ReflectionTestUtils.getField(sse, "failure") shouldBe null
                true
            }

            sse = launcher(scope = this) { executor }.launch(launchRequest(key = "release"))
            runCurrent()

            verify(exactly = 1) { idempotencyStore.release(userId, "release", reserved) }
            ReflectionTestUtils.getField(sse, "failure") shouldBe error
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["slot", "mapped", "unexpected"])
    fun `an execution that emitted then failed keeps its reservation`(kind: String) {
        runTest {
            val reserved = UUID.randomUUID()
            val executor = mockk<PipelineExecutor>()
            every { idempotencyStore.reserve(userId, "started", any(), any(), any()) } returns IdempotencyOutcome.Reserved(reserved)
            lateinit var emitter: co.datapipelines.web.sse.WebEventEmitter
            coEvery { executor.execute(any()) } coAnswers {
                emitter.emit(ExecutionStarted(reserved, pipelineId, 1, emptyMap(), startedAt = Instant.now()))
                throw refusal(kind)
            }
            launcher {
                emitter = it
                executor
            }.launch(launchRequest(key = "started"))

            verify(exactly = 0) { idempotencyStore.release(any(), any(), any()) }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `release failure preserves the original refusal`() {
        runTest {
            val reserved = UUID.randomUUID()
            val error = refusal("slot")
            val executor = mockk<PipelineExecutor>()
            coEvery { executor.execute(any()) } throws error
            every { idempotencyStore.reserve(userId, "release", any(), any(), any()) } returns IdempotencyOutcome.Reserved(reserved)
            every { idempotencyStore.release(userId, "release", reserved) } throws IllegalStateException("Redis unavailable")

            val logger = LoggerFactory.getLogger(co.datapipelines.application.ExecutionLauncher::class.java) as Logger
            // raw-list-appender: synchronous — the launch runs on runTest's dispatcher, on the test thread
            val warnings = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(warnings)
            try {
                val sse = launcher(scope = this) { executor }.launch(launchRequest(key = "release"))
                runCurrent()

                ReflectionTestUtils.getField(sse, "failure") shouldBe error
                verify(exactly = 1) { idempotencyStore.release(userId, "release", reserved) }
                val warning = warnings.list.single { it.formattedMessage.startsWith("event=execution.idempotency_release_failed ") }
                warning.level shouldBe Level.WARN
                warning.formattedMessage shouldBe
                    "event=execution.idempotency_release_failed user=$userId execution=$reserved error=IllegalStateException"
                warning.throwableProxy shouldBe null
            } finally {
                logger.detachAppender(warnings)
                warnings.stop()
            }
        }
    }

    /**
     * #905 — the result write goes through the run's emitter (ordered behind an unconfirmed RUNNING
     * insert): a write that matches no row is the emitter's one WARN naming the execution.
     */
    @Test
    fun `a result write that matches no row is one WARN from the run's emitter`() {
        val executionId = UUID.randomUUID()
        val ref = ResultReference.ExecutionSpecific(executionId)
        val executor = mockk<PipelineExecutor>()
        coEvery { executor.execute(any()) } returns
            co.datapipelines.executor.ExecutionResult(
                executionId = executionId,
                status = co.datapipelines.executor.ExecutionStatus.SUCCESS,
                nodeStats = emptyList(),
                resultRef = ref,
                startedAt = Instant.EPOCH,
                completedAt = Instant.EPOCH,
                durationMs = 5,
            )
        val store = mockk<ResultStore>()
        every { store.describe(ref) } returns
            co.datapipelines.executor.StoredResultView(
                reference = ref,
                schema = emptyList(),
                firstPage = emptyList(),
                totalRows = 42,
                bytes = 512,
                expiresAt = Instant.EPOCH,
            )
        every { executionRepository.recordResult(executionId, 42L, 512L, emptyList()) } returns false

        val warns =
            co.datapipelines.logcapture
                .capturingLogEvents(
                    org.slf4j.LoggerFactory.getLogger(co.datapipelines.web.sse.WebEventEmitter::class.java)
                        as ch.qos.logback.classic.Logger,
                ) { launcher(resultStore = store) { executor }.launch(launchRequest()) }
                .filter { it.level == ch.qos.logback.classic.Level.WARN }
                .map { it.formattedMessage }

        warns.filter { "not found by its result columns write" in it && executionId.toString() in it }.size shouldBe 1
    }

    @Test
    fun `an unkeyed pre-start failure does not release`() {
        runTest {
            val executor = mockk<PipelineExecutor>()
            coEvery { executor.execute(any()) } throws refusal("slot")

            launcher { executor }.launch(launchRequest())

            verify(exactly = 0) { idempotencyStore.release(any(), any(), any()) }
        }
    }

    @Test
    fun `the per-user stream cap rejects with rate_limit-exceeded`() {
        registry.open(UUID.randomUUID(), userId) // the one allowed stream is taken

        val error = shouldThrow<ApiException> { launcher(executorFactory = mockk()).launch(launchRequest()) }
        error.code shouldBe PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED
    }

    @Test
    fun `a missing required parameter is rejected before any reservation`() {
        val required = pipeline().copy(parameters = mapOf("start_date" to Parameter(LogicalType.DATE, required = true)))
        val error =
            shouldThrow<Exception> {
                launcher(executorFactory = mockk()).launch(launchRequest().copy(pipeline = required, idempotencyKey = "k"))
            }
        verify(exactly = 0) { idempotencyStore.reserve(any(), any(), any(), any(), any()) }
        (error is co.datapipelines.typesystem.DatapipelinesException) shouldBe true
    }

    @Test
    fun `a fresh execution registers its stream`() =
        runTest {
            val executor = mockk<PipelineExecutor>()
            val reserved = UUID.randomUUID()
            every { idempotencyStore.reserve(any(), "key-1", any(), any(), any()) } returns IdempotencyOutcome.Reserved(reserved)
            var captured: co.datapipelines.web.sse.WebEventEmitter? = null
            coEvery { executor.execute(any()) } coAnswers {
                val emitter = captured!!
                val executionId = reserved // the reserved id IS the execution id
                emitter.emit(ExecutionStarted(executionId, pipelineId, 1, emptyMap(), startedAt = Instant.now()))
                emitter.emit(PipelineCompleted(executionId, pipelineId, 1, Instant.now(), Instant.now(), 1, emptyList()))
                mockk(relaxed = true)
            }
            val launcher =
                launcher { emitter ->
                    captured = emitter
                    executor
                }

            val sse = launcher.launch(launchRequest(key = "key-1"))

            sse shouldNotBe null
            // The stream was registered under the reserved id, then closed at the end.
            registry.activeStreams shouldBe 0
        }

    @Test
    fun `a retry with the same key attaches to the original instead of re-executing`() {
        val executionId = UUID.randomUUID()
        every { idempotencyStore.reserve(any(), "key-1", any(), any(), any()) } returns IdempotencyOutcome.Existing(executionId)
        every { streamer.load(executionId) } returns ReplayRead.Log(emptyList())
        every { executionRepository.findById(workspaceId, executionId) } returns rowRecord(executionId, null)
        val followEmitter =
            org.springframework.web.servlet.mvc.method.annotation
                .SseEmitter(0L)
        every { streamer.follow(executionId, any(), any()) } returns followEmitter

        val result = launcher { error("must not start a fresh execution") }.launch(launchRequest(key = "key-1"))

        result shouldBe followEmitter
        verify(exactly = 0) { idempotencyStore.release(any(), any(), any()) }
    }

    /** #324 — the row decides when the log has no entry yet: terminal keeps the 410, else follow. */
    private fun rowRecord(
        executionId: UUID,
        completedAt: Instant?,
    ) = co.datapipelines.executor.ExecutionRecord(
        executionId = executionId,
        pipelineId = pipelineId,
        pipelineVersion = 1,
        status =
            if (completedAt == null) {
                co.datapipelines.executor.ExecutionStatus.RUNNING
            } else {
                co.datapipelines.executor.ExecutionStatus.SUCCESS
            },
        parametersJson = "{}",
        executedBy = userId,
        triggeredVia = co.datapipelines.executor.ExecutionTrigger.REST,
        completedAt = completedAt,
    )

    @Test
    fun `a retry whose original finished and its log expired keeps the 410 with the id and reason`() {
        val executionId = UUID.randomUUID()
        every { idempotencyStore.reserve(any(), "key-1", any(), any(), any()) } returns IdempotencyOutcome.Existing(executionId)
        every { streamer.load(executionId) } returns ReplayRead.Absent
        // A relaxed mock's findById answer is NOT a null — stub the terminal row explicitly.
        every { executionRepository.findById(workspaceId, executionId) } returns rowRecord(executionId, Instant.now())

        val error = shouldThrow<ApiException> { launcher(executorFactory = mockk()).launch(launchRequest(key = "key-1")) }
        error.code shouldBe PipelineErrorCodes.Result.EXPIRED
        // The details are the assertion: a stub wrong in either direction fails here by name.
        error.details["execution_id"] shouldBe executionId.toString()
        error.details["reason"] shouldBe "event_log_expired"
        verify(exactly = 0) { streamer.follow(any(), any(), any()) }
    }

    @Test
    fun `a retry whose original has no row yet waits by following it`() {
        val executionId = UUID.randomUUID()
        every { idempotencyStore.reserve(any(), "key-1", any(), any(), any()) } returns IdempotencyOutcome.Existing(executionId)
        every { streamer.load(executionId) } returns ReplayRead.Absent
        every { executionRepository.findById(workspaceId, executionId) } returns null
        val followEmitter =
            org.springframework.web.servlet.mvc.method.annotation
                .SseEmitter(0L)
        every { streamer.follow(executionId, any(), any()) } returns followEmitter

        val result = launcher { error("must not start a fresh execution") }.launch(launchRequest(key = "key-1"))

        result shouldBe followEmitter
        verify(exactly = 1) { streamer.follow(executionId, any(), any()) }
    }

    /** A result policy that refuses every reader, as the pins of a run the caller may not read would (#1288). */
    private fun refusingResults() =
        mockk<co.datapipelines.executor.ExecutionResults> {
            every { requireAuthorized(any(), any()) } throws
                co.datapipelines.typesystem.DatapipelinesException(PipelineErrorCodes.Result.EXECUTION_NOT_FOUND, "refused")
        }

    /**
     * #1315 — no row means no pins yet: the attach follows, and hands the follow the judgement it could not make, whether
     * or not the log already has an entry.
     */
    @Test
    fun `a retry whose original has no row yet is judged by the follow, not refused at the attach`() {
        listOf(ReplayRead.Absent, ReplayRead.Log(emptyList())).forEach { read ->
            val executionId = UUID.randomUUID()
            val results = refusingResults()
            every { idempotencyStore.reserve(any(), "key-1", any(), any(), any()) } returns IdempotencyOutcome.Existing(executionId)
            every { streamer.load(executionId) } returns read
            every { executionRepository.findById(workspaceId, executionId) } returns null
            val admit = io.mockk.slot<() -> Unit>()
            every { streamer.follow(executionId, any(), capture(admit)) } returns
                org.springframework.web.servlet.mvc.method.annotation
                    .SseEmitter(0L)

            launcher(results = results) { error("must not start a fresh execution") }.launch(launchRequest(key = "key-1"))

            verify(exactly = 0) { results.requireAuthorized(any(), any()) }
            val refusal = shouldThrow<co.datapipelines.typesystem.DatapipelinesException> { admit.captured() }
            refusal.code shouldBe PipelineErrorCodes.Result.EXECUTION_NOT_FOUND
        }
    }

    @Test
    fun `a retry whose recorded original does not admit the caller is refused before its log is read`() {
        val executionId = UUID.randomUUID()
        every { idempotencyStore.reserve(any(), "key-1", any(), any(), any()) } returns IdempotencyOutcome.Existing(executionId)
        every { executionRepository.findById(workspaceId, executionId) } returns rowRecord(executionId, null)

        val refusal =
            shouldThrow<co.datapipelines.typesystem.DatapipelinesException> {
                launcher(results = refusingResults(), executorFactory = mockk()).launch(launchRequest(key = "key-1"))
            }

        refusal.code shouldBe PipelineErrorCodes.Result.EXECUTION_NOT_FOUND
        verify(exactly = 0) { streamer.load(any()) }
        verify(exactly = 0) { streamer.follow(any(), any(), any()) }
    }

    @Test
    fun `a retry whose original is still running follows it instead of answering 410`() {
        val executionId = UUID.randomUUID()
        every { idempotencyStore.reserve(any(), "key-1", any(), any(), any()) } returns IdempotencyOutcome.Existing(executionId)
        every { streamer.load(executionId) } returns ReplayRead.Absent
        every { executionRepository.findById(workspaceId, executionId) } returns rowRecord(executionId, null)
        val followEmitter =
            org.springframework.web.servlet.mvc.method.annotation
                .SseEmitter(0L)
        every { streamer.follow(executionId, any(), any()) } returns followEmitter

        val result = launcher { error("must not start a fresh execution") }.launch(launchRequest(key = "key-1"))

        result shouldBe followEmitter
        verify(exactly = 1) { streamer.follow(executionId, any(), any()) }
    }

    /**
     * #505 — the attach reads the log's three answers itself: a fault is not "no log", so a
     * TERMINAL original answers the 503 with the id, never the expired 410, and no follow starts.
     */
    @Test
    fun `a log read fault on a finished original answers the 503 with the id, never the expired 410`() {
        val executionId = UUID.randomUUID()
        every { idempotencyStore.reserve(any(), "key-1", any(), any(), any()) } returns IdempotencyOutcome.Existing(executionId)
        every { streamer.load(executionId) } returns ReplayRead.Unavailable(QueryTimeoutException("Redis command timed out"))
        every { executionRepository.findById(workspaceId, executionId) } returns rowRecord(executionId, Instant.now())

        val error = shouldThrow<ApiException> { launcher(executorFactory = mockk()).launch(launchRequest(key = "key-1")) }
        error.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
        error.details["reason"] shouldBe ApiErrors.EVENT_LOG_UNAVAILABLE
        // The reservation already handed this caller the id — the same grant the 410 path states.
        error.details["execution_id"] shouldBe executionId.toString()
        verify(exactly = 0) { streamer.follow(any(), any(), any()) }
    }

    /** #505 — a fault is not a row question: a RUNNING original answers the same 503. */
    @Test
    fun `a log read fault on a running original answers the same 503 instead of following`() {
        val executionId = UUID.randomUUID()
        every { idempotencyStore.reserve(any(), "key-1", any(), any(), any()) } returns IdempotencyOutcome.Existing(executionId)
        every { streamer.load(executionId) } returns ReplayRead.Unavailable(QueryTimeoutException("Redis command timed out"))
        every { executionRepository.findById(workspaceId, executionId) } returns rowRecord(executionId, null)

        val error = shouldThrow<ApiException> { launcher(executorFactory = mockk()).launch(launchRequest(key = "key-1")) }
        error.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
        error.details["reason"] shouldBe ApiErrors.EVENT_LOG_UNAVAILABLE
        error.details["execution_id"] shouldBe executionId.toString()
        verify(exactly = 0) { streamer.follow(any(), any(), any()) }
    }
}
