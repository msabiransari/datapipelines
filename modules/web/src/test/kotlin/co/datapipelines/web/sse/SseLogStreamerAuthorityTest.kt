package co.datapipelines.web.sse

import ch.qos.logback.classic.Logger
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.logcapture.SnapshotListAppender
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.CapturingSseEmitter
import co.datapipelines.web.TickScheduler
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.json.JsonMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.dao.QueryTimeoutException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #230 (P4) — the LOG-served streams' guard: both the §10.3 replay (per chunk) and the
 * idempotent-retry follow (per served event) re-ask the subscriber's authority before every
 * write; a refusal ends the stream at that write, carrying `: revoked` and nothing after. The
 * control case reads through to the terminal sequence exactly as before.
 *
 * The authority is a counting double: the N-th re-judgement refuses — the deterministic stand-in
 * for "the revocation took effect between two writes", with the scheduler real and every wait
 * on an event (the [SseLogStreamerTest] shape).
 */
class SseLogStreamerAuthorityTest {
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val executionId = UUID.randomUUID()

    @AfterEach
    fun stopScheduler() {
        scheduler.shutdownNow()
        scheduler.awaitTermination(5, TimeUnit.SECONDS) shouldBe true
    }

    private val subscriber =
        AuthenticatedPrincipal(UUID.randomUUID(), "m@acme.test", "Member", AuthMethod.OIDC, workspaceName = "acme")

    /**
     * Refuses from the [refuseFrom]-th re-judgement on — writes before that pass — answering
     * [refusal] as the verdict's reason. Both of the authority's questions share one counter: the
     * streamer asks ONE of them per write (the verdict since #293), so the double holds either way.
     */
    private fun authorityRefusingFrom(
        refuseFrom: Int,
        refusal: StreamVerdict = StreamVerdict.REVOKED,
    ): ExecutionStreamAuthority {
        val judge = mockk<ExecutionStreamAuthority>()
        val calls = AtomicInteger(0)
        every { judge.mayRead(any(), any()) } answers { calls.incrementAndGet() < refuseFrom }
        every { judge.verdict(any(), any()) } answers { if (calls.incrementAndGet() < refuseFrom) StreamVerdict.ALLOWED else refusal }
        return judge
    }

    private fun authorityAlwaysAllowed(): ExecutionStreamAuthority {
        val judge = mockk<ExecutionStreamAuthority>()
        every { judge.mayRead(any(), any()) } returns true
        every { judge.verdict(any(), any()) } returns StreamVerdict.ALLOWED
        return judge
    }

    private fun event(
        id: Int,
        name: String,
        executionId: UUID = this.executionId,
    ) = LoggedSseEvent(id, name, mapOf("execution_id" to executionId.toString(), "n" to id))

    private fun streamer(
        log: SseEventLog,
        emitter: CapturingSseEmitter,
        authority: ExecutionStreamAuthority,
    ) = SseLogStreamer(log, JsonMapper.builder().build(), scheduler, authority) { emitter }

    @Test
    fun `replay cuts at the first chunk after the authority is refused`() {
        val stored =
            listOf(event(1, "execution_started"), event(2, "node_started"), event(3, "pipeline_completed"), event(4, "data_ready"))
        val log = mockk<SseEventLog>()
        val emitter = CapturingSseEmitter()

        streamer(log, emitter, authorityRefusingFrom(2)).replay(executionId, stored, subscriber)

        emitter.completed.await(5, TimeUnit.SECONDS) shouldBe true
        // Exactly one chunk served; nothing of the second — and never the terminal sequence.
        emitter.eventNames() shouldBe listOf("execution_started")
        emitter.frames().any { it.contains("revoked") } shouldBe true
    }

    @Test
    fun `an unchanged authority replays everything`() {
        val stored = listOf(event(1, "execution_started"), event(2, "pipeline_completed"), event(3, "data_ready"))
        val log = mockk<SseEventLog>()
        val emitter = CapturingSseEmitter()

        streamer(log, emitter, authorityAlwaysAllowed()).replay(executionId, stored, subscriber)

        emitter.completed.await(5, TimeUnit.SECONDS) shouldBe true
        emitter.eventNames() shouldBe listOf("execution_started", "pipeline_completed", "data_ready")
        emitter.frames().any { it.contains("revoked") } shouldBe false
    }

    @Test
    fun `follow cuts at the first event after the authority is refused`() {
        // A live execution: one event is in the log when the follow attaches; a second (the
        // terminal) persists later — after the revocation has taken effect.
        val script = listOf(event(1, "execution_started"), event(2, "pipeline_failed"))
        val reads = AtomicInteger(0)
        val log = mockk<SseEventLog>()
        every { log.replay(executionId) } answers { ReplayRead.Log(script.take(reads.incrementAndGet())) }
        val emitter = CapturingSseEmitter()

        streamer(log, emitter, authorityRefusingFrom(2)).follow(executionId, subscriber)

        emitter.completed.await(10, TimeUnit.SECONDS) shouldBe true
        emitter.eventNames() shouldBe listOf("execution_started")
        emitter.frames().any { it.contains("revoked") } shouldBe true
    }

    @Test
    fun `an unchanged authority follows to the terminal sequence`() {
        val script = listOf(event(1, "execution_started"), event(2, "node_started"), event(3, "pipeline_failed"))
        val reads = AtomicInteger(0)
        val log = mockk<SseEventLog>()
        every { log.replay(executionId) } answers { ReplayRead.Log(script.take(reads.incrementAndGet())) }
        val emitter = CapturingSseEmitter()

        streamer(log, emitter, authorityAlwaysAllowed()).follow(executionId, subscriber)

        emitter.completed.await(10, TimeUnit.SECONDS) shouldBe true
        emitter.eventNames() shouldBe listOf("execution_started", "node_started", "pipeline_failed")
        emitter.frames().any { it.contains("revoked") } shouldBe false
    }

    /** #1315 — attached before the run's row existed, so the run's own pins are judged when its first event is ready. */
    @Test
    fun `a follow attached before the row existed is refused with nothing served when the pins do not admit it`() {
        val reads = AtomicInteger(0)
        val log = mockk<SseEventLog>()
        val events = listOf(event(1, "execution_started"), event(2, "pipeline_failed"))
        every { log.replay(executionId) } answers { if (reads.incrementAndGet() < 3) ReplayRead.Absent else ReplayRead.Log(events) }
        val emitter = CapturingSseEmitter()
        val readsWhenJudged = mutableListOf<Int>()

        streamer(log, emitter, authorityAlwaysAllowed()).follow(executionId, subscriber) {
            readsWhenJudged += reads.get()
            throw ApiException(PipelineErrorCodes.Result.EXECUTION_NOT_FOUND, "refused")
        }

        emitter.errorCompleted.await(10, TimeUnit.SECONDS) shouldBe true
        emitter.frames() shouldBe emptyList()
        (emitter.error() as ApiException).code shouldBe PipelineErrorCodes.Result.EXECUTION_NOT_FOUND
        // Judged once, and only when there was an event to release: the waiting polls asked nothing.
        readsWhenJudged shouldBe listOf(3)
    }

    @Test
    fun `an admitted follow is judged once and serves every event`() {
        val script = listOf(event(1, "execution_started"), event(2, "node_started"), event(3, "pipeline_failed"))
        val reads = AtomicInteger(0)
        val log = mockk<SseEventLog>()
        every { log.replay(executionId) } answers { ReplayRead.Log(script.take(reads.incrementAndGet())) }
        val emitter = CapturingSseEmitter()
        val judged = AtomicInteger(0)

        streamer(log, emitter, authorityAlwaysAllowed()).follow(executionId, subscriber) { judged.incrementAndGet() }

        emitter.completed.await(10, TimeUnit.SECONDS) shouldBe true
        emitter.eventNames() shouldBe listOf("execution_started", "node_started", "pipeline_failed")
        judged.get() shouldBe 1
    }

    @Test
    fun `the cut's log line carries its close reason - expired for a token past its exp, revoked otherwise (#293)`() {
        // Pre-fix the log-served streams asked `mayRead` and logged one sentence for every cut, so
        // an expired token read as a revocation (observability §4.2 keeps them apart); the reason
        // now comes from the SAME verdict that refused (#271), never a second read of the clock.
        val logger = LoggerFactory.getLogger(SseLogStreamer::class.java) as Logger
        val appender = SnapshotListAppender()
        capturingLogEvents(logger, appender) {
            listOf(StreamVerdict.EXPIRED to "expired", StreamVerdict.REVOKED to "revoked").forEach { (verdict, tag) ->
                val position = appender.events().size
                if (verdict == StreamVerdict.REVOKED) {
                    appender.messages().take(position).any { it.contains("cut, close_reason=expired:") } shouldBe true
                }
                val caseId = UUID.randomUUID()
                val stored = listOf(event(1, "execution_started", caseId), event(2, "pipeline_completed", caseId))
                val log = mockk<SseEventLog>()
                val emitter = CapturingSseEmitter()

                streamer(log, emitter, authorityRefusingFrom(2, verdict)).replay(caseId, stored, subscriber)

                emitter.completed.await(5, TimeUnit.SECONDS) shouldBe true
                val cuts = appender.messages().drop(position).filter { it.contains("execution $caseId cut,") }
                val cut = cuts.single()
                // The first case stays captured, but cannot satisfy the second case's assertion.
                appender.messages().take(position).none { it.contains("execution $caseId cut,") } shouldBe true
                emitter.eventNames() shouldBe listOf("execution_started")
                emitter.frames().any { it.contains("revoked") } shouldBe true
                cut shouldContain "close_reason=$tag"
            }
        }
    }

    // ---------------------------------------------------------------- #1338 r7 V2: the follow's final writes

    private val ticks = TickScheduler()

    private fun tickedStreamer(
        log: SseEventLog,
        emitter: CapturingSseEmitter,
        authority: ExecutionStreamAuthority,
    ) = SseLogStreamer(log, JsonMapper.builder().build(), ticks, authority) { emitter }

    private fun unavailable() = ReplayRead.Unavailable(QueryTimeoutException("Redis command timed out"))

    /** The cut and nothing else: the `revoked` comment, a quiet completion, no error and none of the final answers. */
    private fun CapturingSseEmitter.shouldBeCutOnly() {
        completed.count shouldBe 0L
        errorCompleted.count shouldBe 1L
        error() shouldBe null
        frames().last() shouldContain "revoked"
        frames().none { it.contains("event_log_unavailable") } shouldBe true
    }

    /** Line 292: events were served, then the log read failed for the whole bound; the subscriber was reset meanwhile. */
    @Test
    fun `a refused subscriber gets the revoked cut, never the event_log_unavailable comment, after a served event`() {
        val reads = AtomicInteger(0)
        val log = mockk<SseEventLog>()
        every { log.replay(executionId) } answers {
            if (reads.incrementAndGet() == 1) ReplayRead.Log(listOf(event(1, "execution_started"))) else unavailable()
        }
        val emitter = CapturingSseEmitter()

        tickedStreamer(log, emitter, authorityRefusingFrom(2)).follow(executionId, subscriber)
        repeat(1 + UNAVAILABLE_TICKS_BEFORE_END) { ticks.tick() }

        emitter.eventNames() shouldBe listOf("execution_started")
        emitter.shouldBeCutOnly()
    }

    @Test
    fun `an allowed subscriber still gets the event_log_unavailable comment after a served event`() {
        val reads = AtomicInteger(0)
        val log = mockk<SseEventLog>()
        every { log.replay(executionId) } answers {
            if (reads.incrementAndGet() == 1) ReplayRead.Log(listOf(event(1, "execution_started"))) else unavailable()
        }
        val emitter = CapturingSseEmitter()

        tickedStreamer(log, emitter, authorityAlwaysAllowed()).follow(executionId, subscriber)
        repeat(1 + UNAVAILABLE_TICKS_BEFORE_END) { ticks.tick() }

        emitter.completed.count shouldBe 0L
        emitter.eventNames() shouldBe listOf("execution_started")
        emitter.frames().last() shouldContain "event_log_unavailable"
        emitter.frames().none { it.contains("revoked") } shouldBe true
    }

    /** Line 290: nothing served and the log read failed for the whole bound. */
    @Test
    fun `a refused subscriber gets the revoked cut, never the storage-unavailable error, before any event`() {
        val log = mockk<SseEventLog>()
        every { log.replay(executionId) } answers { unavailable() }
        val emitter = CapturingSseEmitter()

        tickedStreamer(log, emitter, authorityRefusingFrom(1)).follow(executionId, subscriber)
        repeat(UNAVAILABLE_TICKS_BEFORE_END) { ticks.tick() }

        emitter.eventNames() shouldBe emptyList()
        emitter.shouldBeCutOnly()
    }

    @Test
    fun `an allowed subscriber still gets the storage-unavailable error before any event`() {
        val log = mockk<SseEventLog>()
        every { log.replay(executionId) } answers { unavailable() }
        val emitter = CapturingSseEmitter()

        tickedStreamer(log, emitter, authorityAlwaysAllowed()).follow(executionId, subscriber)
        repeat(UNAVAILABLE_TICKS_BEFORE_END) { ticks.tick() }

        emitter.errorCompleted.count shouldBe 0L
        (emitter.error() as ApiException).code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
        emitter.frames() shouldBe emptyList()
    }

    /** Line 248: no log ever appeared, so the follow gives up with the never-started 410. */
    @Test
    fun `a refused subscriber gets the revoked cut, never the never-started 410, when the log never appears`() {
        val log = mockk<SseEventLog>()
        every { log.replay(executionId) } returns ReplayRead.Absent
        val emitter = CapturingSseEmitter()

        tickedStreamer(log, emitter, authorityRefusingFrom(1)).follow(executionId, subscriber)
        repeat(GIVE_UP_AFTER_POLLS) { ticks.tick() }

        emitter.eventNames() shouldBe emptyList()
        emitter.shouldBeCutOnly()
    }

    @Test
    fun `an allowed subscriber still gets the never-started 410 when the log never appears`() {
        val log = mockk<SseEventLog>()
        every { log.replay(executionId) } returns ReplayRead.Absent
        val emitter = CapturingSseEmitter()

        tickedStreamer(log, emitter, authorityAlwaysAllowed()).follow(executionId, subscriber)
        repeat(GIVE_UP_AFTER_POLLS) { ticks.tick() }

        emitter.errorCompleted.count shouldBe 0L
        val error = emitter.error() as ApiException
        error.code shouldBe PipelineErrorCodes.Result.EXPIRED
        error.details shouldBe mapOf("reason" to "original_not_started")
        emitter.frames() shouldBe emptyList()
    }

    /** Line 227: the admission would refuse too, but the subscriber is judged first and gets the cut, not that answer. */
    @Test
    fun `a refused subscriber whose admission would also refuse gets the revoked cut, not the admission's error`() {
        val log = mockk<SseEventLog>()
        every { log.replay(executionId) } returns ReplayRead.Log(listOf(event(1, "execution_started"), event(2, "pipeline_failed")))
        val emitter = CapturingSseEmitter()
        val admissions = AtomicInteger(0)

        tickedStreamer(log, emitter, authorityRefusingFrom(1)).follow(executionId, subscriber) {
            admissions.incrementAndGet()
            throw ApiException(PipelineErrorCodes.Result.EXECUTION_NOT_FOUND, "refused")
        }
        ticks.tick()

        emitter.eventNames() shouldBe emptyList()
        emitter.shouldBeCutOnly()
        admissions.get() shouldBe 0
    }

    private companion object {
        /** SseLogStreamer's private bounds, restated as in [SseLogStreamerTest]: a change there must be read here. */
        const val GIVE_UP_AFTER_POLLS = 60
        const val UNAVAILABLE_TICKS_BEFORE_END = 8
    }
}
