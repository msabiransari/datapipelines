package co.datapipelines.web.sse

import co.datapipelines.application.ExecutionLauncher
import co.datapipelines.auth.ApiKeyRepository
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthErrorWriter
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.LastUsedWorkspaceStore
import co.datapipelines.auth.LiveSessionAuthority
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaFactorStatus
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.PrincipalLiveness
import co.datapipelines.auth.ScopeInterceptor
import co.datapipelines.auth.User
import co.datapipelines.auth.UserKind
import co.datapipelines.auth.UserService
import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceContentCheck
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceInvitationRepository
import co.datapipelines.auth.WorkspaceLiveness
import co.datapipelines.auth.WorkspaceMembership
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.events.ExecutionStarted
import co.datapipelines.executor.ExecutionCancellationService
import co.datapipelines.executor.ExecutionProgress
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResult
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.IdempotencyStore
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.web.api.ApiExceptionHandler
import co.datapipelines.web.config.IdempotencyProperties
import co.datapipelines.web.config.SseProperties
import co.datapipelines.web.pipelines.ExecutionStreamLauncher
import co.datapipelines.web.pipelines.PipelineExecuteController
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.json.JsonMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * #1338 r8 (C2U-3) — a live launch stream writes nothing, a heartbeat included, before its first
 * event frame has been written, so a launch that fails before that frame always keeps an
 * uncommitted response and answers with its HTTP error envelope; and if anything has already been
 * written to the stream, `failBeforeStart` never calls `completeWithError` and closes through the
 * stream's own authority gate instead.
 */
class ExecutionStreamPreFirstFrameTest {
    private val pipelineId = UUID.randomUUID()
    private val userId = UUID.randomUUID()
    private val signIn = UUID.randomUUID()
    private val executionId = UUID.randomUUID()
    private val ws =
        Workspace(UUID.randomUUID(), "acme", "acme", isPersonal = false, createdBy = null, isDeleted = false, createdAt = Instant.now())

    private val mapper: ObjectMapper = JsonMapper.builder().findAndAddModules().build()
    private val clock = AtomicLong(System.currentTimeMillis())
    private val scheduler = ManualScheduler()
    private val directory = StreamBindingDirectory(userId)

    private val workspaceRepo = mockk<WorkspaceRepository>()
    private val users = mockk<UserService>()
    private val mfaRepository = mockk<MfaRepository>()
    private val executionRepository = mockk<ExecutionRepository>()
    private val auditLogger = mockk<AuditLogger>(relaxed = true)

    private val workerPool = Executors.newFixedThreadPool(2)
    private val job = SupervisorJob()
    private val scope = CoroutineScope(workerPool.asCoroutineDispatcher() + job)

    private val registry =
        ExecutionStreamRegistry(
            properties = SseProperties(heartbeatIntervalSeconds = 1, disconnectGraceSeconds = 30, maxStreamsPerUser = 5),
            cancellationService = mockk<ExecutionCancellationService>(relaxed = true),
            mapper = mapper,
            scheduler = scheduler,
            nowMillis = clock::get,
        )

    @AfterEach
    fun tearDown() {
        SecurityContextHolder.clearContext()
        job.cancel()
        workerPool.shutdownNow()
        workerPool.awaitTermination(5, TimeUnit.SECONDS)
    }

    private fun providerMember(): AuthenticatedPrincipal =
        AuthenticatedPrincipal(
            userId = userId,
            email = "author@acme.test",
            displayName = "Author",
            authMethod = AuthMethod.OIDC,
            workspaceName = "acme",
            workspace = WorkspaceContext(ws.id, "acme", WorkspaceRole.AUTHOR),
            mfaEpoch = 1,
            ceremonyId = signIn,
            loginMethod = LoginMethod.OIDC,
            bindingPin = directory.pin,
        )

    private fun setupAuthority(): ExecutionStreamAuthority {
        every { users.isActive(userId) } returns true
        every { users.snapshot(userId) } returns mockk<User> { every { isAdmin } returns false }
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns
            LiveSessionAuthority(
                userId = userId,
                isActive = true,
                isAdmin = false,
                kind = UserKind.HUMAN,
                factorStatus = MfaFactorStatus.ACTIVE,
                factorEpoch = 1,
                holdsDirectoryLogin = true,
                holdsSignIn = true,
            )
        every { workspaceRepo.membershipsOf(userId) } returns
            listOf(WorkspaceMembership(ws.id, "acme", WorkspaceRole.AUTHOR, Instant.now(), workspaceActive = true))
        every { workspaceRepo.findByName("acme") } returns ws
        every { executionRepository.findById(ws.id, executionId) } returns null
        directory.answer()

        val wsService =
            WorkspaceService(
                workspaceRepo,
                mockk<ApiKeyRepository>(relaxed = true),
                mockk(relaxed = true),
                AuthCache(AuthProperties()),
                null as LastUsedWorkspaceStore?,
                auditLogger,
                mockk<WorkspaceInvitationRepository>(relaxed = true),
                AuthProperties(),
                WorkspaceContentCheck.NONE,
            )
        return ExecutionStreamAuthority(
            executions = executionRepository,
            liveness = PrincipalLiveness(users, WorkspaceLiveness { true }),
            workspaces = wsService,
            users = users,
            mfaRepository = mfaRepository,
            sharedLoginDirectory = directory.port,
            nowMillis = clock::get,
        )
    }

    private fun buildMvc(
        authority: ExecutionStreamAuthority,
        executorFactory: (WebEventEmitter) -> PipelineExecutor,
    ): MockMvc {
        val pipeline =
            Pipeline(
                schemaVersion = 1,
                name = "test/p",
                displayName = "P",
                description = "",
                settings = PipelineSettings(),
                parameters = emptyMap(),
                nodes = emptyList(),
            )
        val executable =
            mockk<PipelineService.ExecutablePipeline>(relaxed = true) {
                every { this@mockk.pipeline } returns pipeline
                every { writesManagedLake } returns false
            }
        val pipelines =
            mockk<PipelineService> {
                every { findRecord(ws.id, any(), pipelineId) } returns mockk(relaxed = true)
                every { workingVersion(ws.id, any(), any()) } returns 1
                every { findExecutable(ws.id, any(), any(), 1) } returns executable
            }
        val launcher =
            ExecutionStreamLauncher(
                templateEngines = mockk(),
                datasourceRegistry = mockk(),
                stagingFactory = mockk(),
                writebackRunner = mockk(),
                resultStore = mockk(),
                cancellationRegistry = mockk(),
                cancellationFlags = mockk(),
                executionSlots = mockk(),
                executorDispatcher = mockk(),
                executorConfig = mockk { every { lifecycleWriteTimeoutSeconds } returns 10 },
                resultUrls = mockk(),
                executorMetrics = mockk(),
                executionProgress = ExecutionProgress.NONE,
                persistenceDispatcher = workerPool.asCoroutineDispatcher(),
                streams = registry,
                eventLog = mockk(relaxed = true),
                streamer = mockk(),
                authority = authority,
                eventRepository = mockk(relaxed = true),
                executionRepository = executionRepository,
                launcher = ExecutionLauncher(mockk<IdempotencyStore>(relaxed = true), IdempotencyProperties().ttlSeconds),
                mapper = mapper,
                scope = scope,
                executorFactory = executorFactory,
            )
        return MockMvcBuilders
            .standaloneSetup(PipelineExecuteController(pipelines, launcher))
            .setControllerAdvice(ApiExceptionHandler())
            .addInterceptors(ScopeInterceptor(AuthErrorWriter(mapper), auditLogger))
            .build()
    }

    private fun startStream(
        mvc: MockMvc,
        principal: AuthenticatedPrincipal = providerMember(),
    ): MvcResult {
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, emptyList())
        return mvc
            .perform(
                post("/api/v1/pipelines/{id}/execute", pipelineId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")
                    .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE),
            ).andExpect(request().asyncStarted())
            .andReturn()
    }

    @Test
    fun `heartbeat tick during a blocked row write writes no byte and a failed insert still answers the 503 envelope`() {
        val harness = startBlockedRowFailure()

        // The stream is registered while the row insert is still blocked. Advance the registry
        // clock past the stream's own opening timestamp and run two heartbeat ticks so the
        // quiet-stream rule fires.
        val stream = requireNotNull(registry.find(executionId))
        registry.activeStreams shouldBe 1
        clock.set(stream.lastActivityAtMillis.get() + 1_000L)
        scheduler.runNow()
        clock.addAndGet(1_000L)
        scheduler.runNow()

        // No byte was written to the response before the failure.
        harness.started.response.contentAsString shouldBe ""
        harness.started.response.isCommitted shouldBe false

        // Fail the row write and await the launcher's pre-start error completion.
        harness.failInsertAndWait()

        SecurityContextHolder.clearContext()
        harness.mvc
            .perform(asyncDispatch(harness.started))
            .andExpect(status().isServiceUnavailable)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.error.code").value(PipelineErrorCodes.Result.STORAGE_UNAVAILABLE))
            .andExpect(jsonPath("$.error.details.reason").value("execution_unrecorded"))
            .andExpect(jsonPath("$.error.details.execution_id").value(executionId.toString()))

        registry.find(executionId) shouldBe null
        registry.activeStreams shouldBe 0
    }

    @Test
    fun `login reset during a blocked row write that succeeds ends with the revoked comment alone`() {
        val harness = startBlockedRowFailure(failInsert = false)
        val stream = requireNotNull(registry.find(executionId))

        // Reset the subscriber's binding while the insert is held, then run two heartbeat ticks.
        directory.answer(state = DirectoryReservationState.REVOKED, revision = directory.pin.revision + 1)
        clock.set(stream.lastActivityAtMillis.get() + 1_000L)
        scheduler.runNow()
        clock.addAndGet(1_000L)
        scheduler.runNow()

        // Ticks wrote nothing and did not cut the stream before the first event write.
        harness.started.response.contentAsString shouldBe ""
        harness.started.response.isCommitted shouldBe false
        stream.isRevoked shouldBe false

        harness.releaseInsertAndWait()

        stream.isRevoked shouldBe true
        ReflectionTestUtils.getField(stream.emitter, "failure") shouldBe null
        registry.find(executionId) shouldBe null
        registry.activeStreams shouldBe 0

        SecurityContextHolder.clearContext()
        val body =
            harness.mvc
                .perform(asyncDispatch(harness.started))
                .andExpect(status().isOk)
                .andReturn()
                .response
                .contentAsString
        body.trim() shouldBe ":revoked"
        body shouldNotContain "event:"
        body shouldNotContain "heartbeat"
    }

    @Test
    fun `login reset during a blocked row write that fails still answers the 503 envelope with no revoked comment`() {
        val harness = startBlockedRowFailure(failInsert = true)
        val stream = requireNotNull(registry.find(executionId))

        // Reset the subscriber's binding while the insert is held, then run two heartbeat ticks.
        directory.answer(state = DirectoryReservationState.REVOKED, revision = directory.pin.revision + 1)
        clock.set(stream.lastActivityAtMillis.get() + 1_000L)
        scheduler.runNow()
        clock.addAndGet(1_000L)
        scheduler.runNow()

        // Ticks wrote nothing and did not cut the stream before the insert failed.
        harness.started.response.contentAsString shouldBe ""
        harness.started.response.isCommitted shouldBe false
        stream.isRevoked shouldBe false

        harness.failInsertAndWait()

        stream.isRevoked shouldBe false
        SecurityContextHolder.clearContext()
        val body =
            harness.mvc
                .perform(asyncDispatch(harness.started))
                .andExpect(status().isServiceUnavailable)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error.code").value(PipelineErrorCodes.Result.STORAGE_UNAVAILABLE))
                .andExpect(jsonPath("$.error.details.reason").value("execution_unrecorded"))
                .andExpect(jsonPath("$.error.details.execution_id").value(executionId.toString()))
                .andReturn()
                .response
                .contentAsString
        body shouldNotContain "revoked"
        registry.find(executionId) shouldBe null
        registry.activeStreams shouldBe 0
    }

    @Test
    fun `failBeforeStart cuts revoked subscriber and skips completeWithError when a frame was already written`() {
        val harness = startBlockedRowFailure()
        val stream = requireNotNull(registry.find(executionId))

        // Test seam standing in for a future writer that sent a frame before the row-write failure.
        stream.send("early_frame", 1, mapOf("k" to "v")) shouldBe true
        stream.hasWritten shouldBe true

        // Reset the subscriber's binding before the row write fails.
        directory.answer(state = DirectoryReservationState.REVOKED, revision = directory.pin.revision + 1)
        harness.failInsertAndWait()

        stream.isRevoked shouldBe true
        ReflectionTestUtils.getField(stream.emitter, "failure") shouldBe null
        registry.find(executionId) shouldBe null
        registry.activeStreams shouldBe 0

        SecurityContextHolder.clearContext()
        val body =
            harness.mvc
                .perform(asyncDispatch(harness.started))
                .andExpect(status().isOk)
                .andReturn()
                .response
                .contentAsString
        body shouldContain "event:early_frame"
        body shouldContain ":revoked"
        body shouldNotContain PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
        body shouldNotContain "execution_unrecorded"
    }

    @Test
    fun `failBeforeStart closes plainly and skips completeWithError when a frame was written and subscriber is admitted`() {
        val harness = startBlockedRowFailure()
        val stream = requireNotNull(registry.find(executionId))

        stream.send("early_frame", 1, mapOf("k" to "v")) shouldBe true
        stream.hasWritten shouldBe true

        // Subscriber remains admitted when the row write fails.
        harness.failInsertAndWait()

        ReflectionTestUtils.getField(stream.emitter, "failure") shouldBe null
        stream.isRevoked shouldBe false
        registry.find(executionId) shouldBe null
        registry.activeStreams shouldBe 0

        SecurityContextHolder.clearContext()
        val body =
            harness.mvc
                .perform(asyncDispatch(harness.started))
                .andExpect(status().isOk)
                .andReturn()
                .response
                .contentAsString
        body shouldContain "event:early_frame"
        body shouldNotContain ":revoked"
        body shouldNotContain PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
        body shouldNotContain "execution_unrecorded"
    }

    @Test
    fun `cancellation between registration and the first frame writes no heartbeat and ends with no frame`() {
        val authority = setupAuthority()
        val startRun = CountDownLatch(1)
        val insertEntered = CountDownLatch(1)
        val releaseInsert = CountDownLatch(1)
        val executionDone = CountDownLatch(1)

        every { executionRepository.create(any(), any(), any()) } answers {
            insertEntered.countDown()
            releaseInsert.await(5, TimeUnit.SECONDS) shouldBe true
            firstArg()
        }

        val mvc =
            buildMvc(authority) { emitter ->
                mockk<PipelineExecutor> {
                    coEvery { execute(any()) } coAnswers {
                        startRun.await(5, TimeUnit.SECONDS) shouldBe true
                        try {
                            emitter.emit(
                                ExecutionStarted(
                                    executionId = executionId,
                                    pipelineId = pipelineId,
                                    pipelineVersion = 1,
                                    parameters = emptyMap(),
                                    startedAt = Instant.now(),
                                    storesCallerResult = true,
                                ),
                            )
                            mockk(relaxed = true)
                        } finally {
                            executionDone.countDown()
                        }
                    }
                }
            }

        val started = startStream(mvc)
        startRun.countDown()
        insertEntered.await(5, TimeUnit.SECONDS) shouldBe true

        val stream = requireNotNull(registry.find(executionId))
        clock.set(stream.lastActivityAtMillis.get() + 1_000L)
        scheduler.runNow()
        clock.addAndGet(1_000L)
        scheduler.runNow()
        started.response.contentAsString shouldBe ""

        job.cancel()
        releaseInsert.countDown()
        executionDone.await(5, TimeUnit.SECONDS) shouldBe true
        awaitAsyncResult(started)

        SecurityContextHolder.clearContext()
        val body =
            mvc
                .perform(asyncDispatch(started))
                .andExpect(status().isOk)
                .andReturn()
                .response
                .contentAsString
        body shouldBe ""
        registry.find(executionId) shouldBe null
        registry.activeStreams shouldBe 0
    }

    private inner class BlockedRowHarness(
        val mvc: MockMvc,
        val started: MvcResult,
        private val releaseInsert: CountDownLatch,
        private val executionDone: CountDownLatch,
        private val streamDeregistered: CountDownLatch,
    ) {
        fun failInsertAndWait() = releaseInsertAndWait()

        fun releaseInsertAndWait() {
            releaseInsert.countDown()
            executionDone.await(5, TimeUnit.SECONDS) shouldBe true
            streamDeregistered.await(5, TimeUnit.SECONDS) shouldBe true
            awaitAsyncResult(started)
        }
    }

    private fun startBlockedRowFailure(failInsert: Boolean = true): BlockedRowHarness {
        val authority = setupAuthority()
        authority.verdict(providerMember(), executionId) shouldBe StreamVerdict.ALLOWED
        val startRun = CountDownLatch(1)
        val insertEntered = CountDownLatch(1)
        val releaseInsert = CountDownLatch(1)
        val executionDone = CountDownLatch(1)
        val streamDeregistered = CountDownLatch(1)
        registry.onStreamClosed = { streamDeregistered.countDown() }

        every { executionRepository.create(any(), any(), any()) } answers {
            insertEntered.countDown()
            releaseInsert.await(5, TimeUnit.SECONDS) shouldBe true
            if (failInsert) {
                throw DataAccessResourceFailureException("db down")
            }
            firstArg()
        }

        val mvc =
            buildMvc(authority) { emitter ->
                mockk<PipelineExecutor> {
                    coEvery { execute(any()) } coAnswers {
                        startRun.await(5, TimeUnit.SECONDS) shouldBe true
                        try {
                            emitter.emit(
                                ExecutionStarted(
                                    executionId = executionId,
                                    pipelineId = pipelineId,
                                    pipelineVersion = 1,
                                    parameters = emptyMap(),
                                    startedAt = Instant.now(),
                                    storesCallerResult = true,
                                ),
                            )
                            ExecutionResult(
                                executionId = executionId,
                                status = ExecutionStatus.SUCCESS,
                                nodeStats = emptyList(),
                                resultRef = null,
                                startedAt = Instant.now(),
                                completedAt = Instant.now(),
                                durationMs = 1L,
                            )
                        } finally {
                            executionDone.countDown()
                        }
                    }
                }
            }

        val started = startStream(mvc)
        // Release the executor only after MockMvc has initialized the SseEmitter on the response.
        startRun.countDown()
        insertEntered.await(5, TimeUnit.SECONDS) shouldBe true
        return BlockedRowHarness(mvc, started, releaseInsert, executionDone, streamDeregistered)
    }

    private fun awaitAsyncResult(result: MvcResult) {
        result.getAsyncResult(5_000L)
    }

    private class ManualScheduler : ScheduledExecutorService by mockk(relaxed = true) {
        private lateinit var task: Runnable

        override fun scheduleAtFixedRate(
            command: Runnable,
            initialDelay: Long,
            period: Long,
            unit: TimeUnit,
        ): ScheduledFuture<*> {
            task = command
            return mockk()
        }

        fun runNow() = task.run()
    }
}
