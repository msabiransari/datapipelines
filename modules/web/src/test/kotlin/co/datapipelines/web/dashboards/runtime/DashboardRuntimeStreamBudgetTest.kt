package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.RefreshPlan
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.executor.RefreshStartMarker
import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.parameters.ParameterSetVersion
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardRuntimeConfig
import co.datapipelines.web.api.StreamLimitScope
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * #1136 — how a refresh START uses the stream budgets: which scope answers first and what it counts, which refusals
 * come before any place is taken, and that every way a start or its stream ends gives back exactly what that start
 * took. [StreamBudgetRuntime] is the runtime with real accounting; its per-user cap is 2, a person's budget 2 and a
 * key's 4 unless a test says otherwise.
 */
class DashboardRuntimeStreamBudgetTest {
    // ------------------------------------------------------------------ which scope answers (C2)

    @Test
    fun `a View as member at both limits is refused as the person - a fresh person as the member`() {
        val bothOnAlice = StreamBudgetRuntime(perUser = 2, perEndUser = 2)
        val member = bothOnAlice.member()
        repeat(2) { bothOnAlice.start(member, ALICE) }
        bothOnAlice.refused(member, ALICE, StreamLimitScope.END_USER, 2)
        bothOnAlice.refused(member, CAROL, StreamLimitScope.USER, 2)

        val oneEach = StreamBudgetRuntime(perUser = 2, perEndUser = 1)
        val other = oneEach.member(WorkspaceRole.WORKSPACE_ADMIN)
        oneEach.start(other, ALICE)
        oneEach.start(other, BOB)
        oneEach.refused(other, ALICE, StreamLimitScope.END_USER, 1)
        oneEach.refused(other, CAROL, StreamLimitScope.USER, 2)
    }

    @Test
    fun `an identified key at both limits is refused as the person - a fresh person as the key`() {
        val runtime = StreamBudgetRuntime(perUser = 1, perEndUser = 2, perKey = 2)
        val key = runtime.dashboardKey()
        repeat(2) { runtime.start(key, ALICE) } // above the old per-user cap of 1
        runtime.refused(key, ALICE, StreamLimitScope.END_USER, 2)
        runtime.refused(key, CAROL, StreamLimitScope.KEY, 2)

        runtime.start(key) // headerless: the per-user cap's one place, whatever the key's identified streams are
        runtime.refusedHeaderless(key, 1)
    }

    @Test
    fun `two keys hold a person's budget and a key's budget each, for the same opaque person`() {
        val runtime = StreamBudgetRuntime(perEndUser = 1, perKey = 2)
        listOf(runtime.dashboardKey("dpk-one"), runtime.dashboardKey("dpk-two")).forEach { key ->
            runtime.start(key, ALICE)
            runtime.refused(key, ALICE, StreamLimitScope.END_USER, 1)
            runtime.start(key, BOB)
            runtime.refused(key, CAROL, StreamLimitScope.KEY, 2)
        }
    }

    @Test
    fun `at a full per-user cap a headerless, malformed, repeated or unauthorized header keeps the cap's refusal`() {
        val runtime = StreamBudgetRuntime()
        val member = runtime.member()
        val viewer = runtime.member(WorkspaceRole.VIEWER)
        val promoter = runtime.member(WorkspaceRole.PROMOTER)
        val agent = runtime.key("mcp-one", UUID.randomUUID(), ApiKeyKind.MCP, KeyRole.AUTHOR)
        val key = runtime.dashboardKey()
        val callers = listOf(member, viewer, promoter, agent, key)
        callers.forEach { caller -> repeat(2) { runtime.openStream(caller, person = null) } }

        val presented =
            listOf(
                member to emptyList(),
                member to listOf(MALFORMED),
                member to listOf(ALICE, ALICE),
                viewer to listOf(ALICE),
                promoter to listOf(ALICE),
                agent to listOf(ALICE),
                key to emptyList(),
                key to listOf(MALFORMED),
                key to listOf(ALICE, BOB),
            )
        presented.forEach { (caller, header) ->
            withClue("${caller.email} $header") {
                runtime.refusedStream(StreamLimitScope.USER, 2) { start(caller, *header.toTypedArray()) }
            }
        }
        runtime.holds(pending = 0, open = callers.size * 2)
        runtime.markers.limits.size shouldBe 0
    }

    @Test
    fun `with room to spare a caller who may not name an end user, or names one badly, takes no place and no marker`() {
        val runtime = StreamBudgetRuntime()
        val key = runtime.dashboardKey()
        val member = runtime.member()
        val callerRefused =
            listOf(
                runtime.member(WorkspaceRole.VIEWER),
                runtime.member(WorkspaceRole.PROMOTER),
                runtime.key("mcp-author", UUID.randomUUID(), ApiKeyKind.MCP, KeyRole.AUTHOR),
                runtime.key("mcp-admin", UUID.randomUUID(), ApiKeyKind.MCP, KeyRole.WORKSPACE_ADMIN),
                runtime.key("ep-one", UUID.randomUUID(), ApiKeyKind.ENDPOINT, KeyRole.API_CALLER),
            ).flatMap { caller -> listOf(listOf(ALICE), listOf(MALFORMED), listOf(ALICE, BOB)).map { caller to it } }
                .associateWith { EndUserHeader.REASON_CALLER } // judged before the value, whatever the value is
        val valueRefused =
            listOf(key, member)
                .flatMap { caller ->
                    listOf(
                        (caller to listOf(MALFORMED)) to EndUserHeader.REASON_BAD_CHARACTER,
                        (caller to listOf("")) to EndUserHeader.REASON_EMPTY,
                        (caller to listOf(ALICE, BOB)) to EndUserHeader.REASON_REPEATED,
                        (caller to listOf("a".repeat(EndUserHeader.MAX_LENGTH + 1))) to EndUserHeader.REASON_TOO_LONG,
                    )
                }

        (callerRefused.toList() + valueRefused).forEach { (asked, reason) ->
            val (caller, header) = asked
            withClue("${caller.email} $reason") {
                val error = shouldThrow<DatapipelinesException> { runtime.start(caller, *header.toTypedArray()) }
                error.code shouldBe DashboardErrorCodes.END_USER_REFUSED
                error.details shouldBe mapOf("reason" to reason)
            }
        }
        runtime.holds(pending = 0, open = 0)
        runtime.markers.limits.size shouldBe 0
        runtime.refusals().values.sum() shouldBe 0
        verify(exactly = 0) { runtime.streams.reserve(any(), any(), any()) }
    }

    @Test
    fun `no meter carries a person, a key or a user - the reason alone, from its closed set`() {
        val runtime = StreamBudgetRuntime(perUser = 1, perEndUser = 1, perKey = 2)
        val key = runtime.dashboardKey()
        runtime.start(key, ALICE)
        runtime.start(key, BOB)
        runtime.start(key)
        runtime.refused(key, ALICE, StreamLimitScope.END_USER, 1)
        runtime.refused(key, CAROL, StreamLimitScope.KEY, 2)
        runtime.refusedHeaderless(key, 1)

        val tags =
            runtime.meters.meters
                .filter { it.id.name == DashboardMetrics.REFRESHES_REFUSED }
                .map { it.id.tags }
        tags.flatten().map { it.key }.distinct() shouldContainExactly listOf("reason")
        val everything =
            runtime.meters.meters
                .joinToString { "${it.id}" }
        listOf(ALICE, BOB, CAROL, checkNotNull(key.keyId), key.userId.toString(), key.email).forEach { everything shouldNotContain it }
    }

    // ------------------------------------------------------------------ what is judged before a place is held (C3)

    @Test
    fun `at an exhausted identified budget a reserved selection and a stale configuration keep their answers and cost nothing`() {
        val runtime = StreamBudgetRuntime(perEndUser = 1, perKey = 1)
        val key = runtime.dashboardKey()
        runtime.start(key, ALICE)
        val before = runtime.refusals()
        val markersBefore = runtime.markers.limits.size

        listOf(ALICE, BOB).forEach { person ->
            val reserved =
                shouldThrow<DatapipelinesException> {
                    runtime.start(key, person, selections = mapOf("end_user_id" to JsonNodeFactory.instance.textNode("x")))
                }
            reserved.code shouldBe ParameterErrorCodes.EVALUATE_UNKNOWN_PARAMETER
            val stale = shouldThrow<DatapipelinesException> { runtime.start(key, person, configurationId = "yesterday") }
            stale.code shouldBe DashboardErrorCodes.RUNTIME_CONFIGURATION_STALE
        }

        runtime.refusals() shouldBe before
        runtime.holds(pending = 0, open = 1)
        runtime.markers.limits.size shouldBe markersBefore
        verify(exactly = 1) { runtime.streams.reserve(any(), any(), any()) } // the first start's, and no other
        verify(exactly = 1) { runtime.planner.plan(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a replayed refresh id in preflight is the reused-id 400 - the first start keeps its place, its marker and its stream`() {
        val starts: Map<String, (StreamBudgetRuntime) -> Pair<AuthenticatedPrincipal, Array<String>>> =
            mapOf(
                "identified key" to { it.dashboardKey() to arrayOf(ALICE) },
                "View as member" to { it.member() to arrayOf(ALICE) },
                "headerless session" to { it.member(WorkspaceRole.VIEWER) to emptyArray() },
            )
        starts.forEach { (name, caller) ->
            withClue(name) {
                val runtime = StreamBudgetRuntime()
                val (principal, header) = caller(runtime)
                val refreshId = UUID.randomUUID()
                val held = InPreflight(runtime)
                val first = held.start(1) { runtime.start(principal, *header, refreshId = refreshId) }.single()

                repeat(2) {
                    val replay = shouldThrow<DatapipelinesException> { runtime.start(principal, *header, refreshId = refreshId) }
                    replay.code shouldBe DashboardErrorCodes.BODY_INVALID
                    replay.details shouldBe mapOf("path" to "refresh_id", "reason" to "reused")
                }
                runtime.holds(pending = 1, open = 0)
                runtime.markers.find(runtime.workspaceId, refreshId)?.principalUserId shouldBe principal.userId
                runtime.markers.cleared.size shouldBe 0
                runtime.markers.limits.size shouldBe 1 // the replay never reached the marker store

                held.release()
                first.emitter()
                runtime.holds(pending = 0, open = 1)
                runtime.markers.cleared shouldContainExactly listOf(refreshId)
                runtime.markers.inFlight shouldBe 0
            }
        }
    }

    // ------------------------------------------------------------------ simultaneous starts, the marker's bound (C5)

    @Test
    fun `simultaneous identified starts above the old per-user cap all run while the scheduler has room`() {
        val runtime = StreamBudgetRuntime(perUser = 2, perEndUser = 1, perKey = 4)
        val key = runtime.dashboardKey()
        val held = InPreflight(runtime)
        val people = listOf(ALICE, BOB, CAROL, DAVE)

        val starts = held.start(people.size) { n -> runtime.start(key, people[n]) }

        runtime.holds(pending = 4, open = 0)
        runtime.markers.inFlight shouldBe 4
        runtime.markers.limits.toList() shouldBe List(4) { 4 }
        runtime.refused(key, ALICE, StreamLimitScope.END_USER, 1) // the budgets judge the pending starts too
        runtime.refused(key, EVE, StreamLimitScope.KEY, 4)

        held.release()
        starts.forEach { it.emitter() }
        runtime.holds(pending = 0, open = 4)
        runtime.markers.inFlight shouldBe 0
        runtime.admission.activeRefreshes shouldBe 4
    }

    @Test
    fun `the start marker's bound is the key's for an identified key and the per-user cap for everyone else`() {
        val keyAbove = StreamBudgetRuntime(perUser = 2, perKey = 4)
        keyAbove.start(keyAbove.dashboardKey(), ALICE)
        keyAbove.start(keyAbove.dashboardKey("dpk-two")) // the same kind of caller, naming nobody
        keyAbove.start(keyAbove.member(), ALICE)
        keyAbove.start(keyAbove.member(WorkspaceRole.VIEWER))
        keyAbove.markers.limits.toList() shouldBe listOf(4, 2, 2, 2)

        val userAbove = StreamBudgetRuntime(perUser = 50, perKey = 4)
        userAbove.start(userAbove.dashboardKey(), ALICE)
        userAbove.markers.limits.toList() shouldBe listOf(50) // whichever is larger
    }

    // ------------------------------------------------------------------ every failed start gives back what it took (C5)

    @Test
    fun `a marker at its bound refuses the start saturated, gives the place back and clears no marker`() {
        val runtime = StreamBudgetRuntime(perUser = 1, perKey = 2)
        val key = runtime.dashboardKey()
        val others = List(2) { runtime.seedMarker(key) }

        val refused = runtime.unwinds(key) { start(key, ALICE) }

        refused.code shouldBe DashboardErrorCodes.REFRESH_SATURATED
        refused.details["reason"] shouldBe "busy"
        runtime.markers.cleared.size shouldBe 0
        others.forEach { runtime.markers.find(runtime.workspaceId, it)?.principalUserId shouldBe key.userId }
    }

    @Test
    fun `a marker another instance holds for the id is the reused-id 400 and stays that instance's`() {
        val runtime = StreamBudgetRuntime()
        val key = runtime.dashboardKey()
        val refreshId = runtime.seedMarker(key)

        val refused = runtime.unwinds(key) { start(key, ALICE, refreshId = refreshId) }

        refused.code shouldBe DashboardErrorCodes.BODY_INVALID
        refused.details shouldBe mapOf("path" to "refresh_id", "reason" to "reused")
        runtime.markers.cleared.size shouldBe 0
        runtime.markers.find(runtime.workspaceId, refreshId)?.principalUserId shouldBe key.userId
    }

    @Test
    fun `an evaluation refusal after the place was held gives it back with the start's own marker`() {
        val set = mockk<ParameterSetVersion> { every { body } returns mockk() }
        val runtime = StreamBudgetRuntime(set = set)
        val key = runtime.dashboardKey()
        every { runtime.evaluator.evaluateBlocking(any(), any(), any(), any(), any()) } throws
            DatapipelinesException("parameter.evaluate.failed", "the fixture's evaluation is refused")

        runtime.unwinds(key, ownMarker = true) { start(key, ALICE) }.code shouldBe "parameter.evaluate.failed"
    }

    @Test
    fun `a busy scheduler and one that can never admit keep their answers and give the place back`() {
        val busy = StreamBudgetRuntime(config = DashboardRuntimeConfig(maxWaitSeconds = 0, maxConcurrentRefreshesPerWorkspace = 1))
        busy.occupyAdmission()
        val key = busy.dashboardKey()
        val saturated = busy.unwinds(key, ownMarker = true, admitted = 1) { start(key, ALICE) }
        saturated.code shouldBe DashboardErrorCodes.REFRESH_SATURATED
        saturated.details shouldBe mapOf("retry_after_seconds" to 1, "reason" to "busy")
        busy.refusals().filterValues { it > 0 } shouldBe mapOf(DashboardMetrics.REASON_SATURATED to 1)

        val never = StreamBudgetRuntime()
        never.plans(NEVER)
        val other = never.dashboardKey()
        val refused = never.unwinds(other, ownMarker = true) { start(other, ALICE) }
        refused.code shouldBe DashboardErrorCodes.REFRESH_SATURATED
        refused.details["reason"] shouldBe "never_admissible"
        never.refusals().filterValues { it > 0 } shouldBe mapOf(DashboardMetrics.REASON_NEVER_ADMISSIBLE to 1)
    }

    @Test
    fun `a row that could not be inserted is the reused-id 400 and gives every place back`() {
        val runtime = StreamBudgetRuntime()
        val key = runtime.dashboardKey()
        every { runtime.refreshes.insertRunning(any()) } returns false

        val refused = runtime.unwinds(key, ownMarker = true) { start(key, ALICE) }

        refused.details shouldBe mapOf("path" to "refresh_id", "reason" to "reused")
    }

    @Test
    fun `a stream that could not open, and one that failed after it opened, close and give every place back`() {
        val unopened = StreamBudgetRuntime()
        val key = unopened.dashboardKey()
        every { unopened.streams.open(any(), any(), any(), any()) } throws
            DatapipelinesException("fixture.open", "the fixture's stream does not open") andThenAnswer { callOriginal() }
        unopened.unwinds(key, ownMarker = true) { start(key, ALICE) }.code shouldBe "fixture.open"

        val transferred = StreamBudgetRuntime()
        every { transferred.abort.register(any()) } throws
            DatapipelinesException("fixture.register", "the fixture fails after the stream opened") andThenAnswer { callOriginal() }
        val other = transferred.dashboardKey()
        transferred.unwinds(other, ownMarker = true) { start(other, ALICE) }.code shouldBe "fixture.register"
    }

    @Test
    fun `a View as start whose audit failed closes its stream and gives every place back`() {
        val runtime = StreamBudgetRuntime()
        val member = runtime.member()
        every { runtime.audit.log(DashboardAuditEvents.VIEW_AS, any(), any(), any(), any(), any()) } throws
            DatapipelinesException("fixture.audit", "the fixture's audit sink is down") andThen Unit

        runtime.unwinds(member, ownMarker = true) { start(member, ALICE) }.code shouldBe "fixture.audit"
    }

    // ------------------------------------------------------------------ every stream's end gives its place back (C5)

    @Test
    fun `however a stream ends, its place, its marker and its admission return to baseline`() {
        val endings: Map<String, (StreamBudgetRuntime, UUID) -> Unit> =
            mapOf(
                "normal completion" to { _, _ -> },
                "timeout" to { runtime, id -> runtime.vanish(id, "timeoutCallback") },
                "disconnect" to { runtime, id -> runtime.vanish(id, "completionCallback") },
                "shutdown" to { runtime, _ -> runtime.streams.shutdown() },
            )
        endings.forEach { (name, end) ->
            withClue(name) {
                val runtime = StreamBudgetRuntime()
                val key = runtime.dashboardKey()
                val ids = List(2) { UUID.randomUUID() }
                ids.forEach { runtime.start(key, ALICE, refreshId = it) }
                runtime.refused(key, ALICE, StreamLimitScope.END_USER, 2)

                ids.forEach { end(runtime, it) }
                runtime.ended.complete(Unit)
                runtime.settled()
                repeat(2) { runtime.streams.tick() }
                repeat(2) { ids.forEach(runtime.streams::close) }
                runtime.baseline(key)
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Holds every start inside its preflight — after its place and its marker, before its row — until [release]. */
    private class InPreflight(
        private val runtime: StreamBudgetRuntime,
    ) {
        private val gate = CountDownLatch(1)

        /** [count] starts on threads of their own, all of them held when this answers. */
        fun start(
            count: Int,
            call: (Int) -> SseEmitter,
        ): List<Future<SseEmitter>> {
            val arrived = CountDownLatch(count)
            every { runtime.planner.plan(any(), any(), any(), any(), any()) } answers {
                arrived.countDown()
                check(gate.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the preflight was never released" }
                RefreshPlan(emptyList(), emptyList(), emptyMap(), emptyMap())
            }
            val pool = Executors.newFixedThreadPool(count)
            val starts = (0 until count).map { n -> pool.submit<SseEmitter> { call(n) } }
            pool.shutdown()
            check(arrived.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the starts never reached their preflight" }
            return starts
        }

        fun release() = gate.countDown()
    }

    private fun Future<SseEmitter>.emitter(): SseEmitter = get(WAIT_SECONDS, TimeUnit.SECONDS)

    /** The refusal, its scope and limit, and exactly one count under its reason alone. */
    private fun StreamBudgetRuntime.refused(
        principal: AuthenticatedPrincipal,
        person: String,
        scope: StreamLimitScope,
        limit: Int,
    ) = refusedStream(scope, limit) { start(principal, person) }

    private fun StreamBudgetRuntime.refusedHeaderless(
        principal: AuthenticatedPrincipal,
        limit: Int,
    ) = refusedStream(StreamLimitScope.USER, limit) { start(principal) }

    private fun StreamBudgetRuntime.refusedStream(
        scope: StreamLimitScope,
        limit: Int,
        call: StreamBudgetRuntime.() -> Unit,
    ) {
        val before = refusals()
        val error = shouldThrow<DatapipelinesException> { call() }
        error.code shouldBe PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED
        error.details shouldBe mapOf("limit" to limit, "window" to "concurrent_streams", "scope" to scope.wire)
        val counted = refusals().mapValues { (reason, count) -> count - before.getValue(reason) }.filterValues { it != 0 }
        val reason =
            when (scope) {
                StreamLimitScope.USER -> DashboardMetrics.REASON_STREAM_LIMIT
                StreamLimitScope.END_USER -> DashboardMetrics.REASON_STREAM_LIMIT_END_USER
                StreamLimitScope.KEY -> DashboardMetrics.REASON_STREAM_LIMIT_KEY
            }
        counted shouldBe mapOf(reason to 1)
    }

    /**
     * A start that fails after its place was held: what it took is back — the place, the stream if it had one, the
     * admission, and the marker only when it was this start's own — and the whole budget of two opens again.
     */
    private fun StreamBudgetRuntime.unwinds(
        principal: AuthenticatedPrincipal,
        ownMarker: Boolean = false,
        admitted: Int = 0,
        start: StreamBudgetRuntime.() -> Unit,
    ): DatapipelinesException {
        val seeded = markers.inFlight
        val error = shouldThrowAny { start() }.shouldBeInstanceOf<DatapipelinesException>()
        holds(pending = 0, open = 0)
        verify(exactly = 1) { streams.release(any()) }
        admission.activeRefreshes shouldBe admitted
        markers.inFlight shouldBe seeded
        markers.cleared.size shouldBe if (ownMarker) 1 else 0
        fullBudget(principal)
        return error
    }

    private fun StreamBudgetRuntime.holds(
        pending: Int,
        open: Int,
    ) {
        streams.pendingReservations shouldBe pending
        streams.activeStreams shouldBe open
    }

    /** The whole person budget of two can be held, and no more than it. */
    private fun StreamBudgetRuntime.fullBudget(principal: AuthenticatedPrincipal) {
        val person = EndUserId(ALICE)
        val held =
            List(2) {
                streams.reserve(principal, person, UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.Reserved>().reservation
            }
        streams.reserve(principal, person, UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.AtLimit>()
        held.forEach(streams::release)
    }

    private fun StreamBudgetRuntime.baseline(principal: AuthenticatedPrincipal) {
        holds(pending = 0, open = 0)
        markers.inFlight shouldBe 0
        admission.activeRefreshes shouldBe 0
        fullBudget(principal)
    }

    /** Waits until every engine the runtime launched has returned its places. */
    private fun StreamBudgetRuntime.settled() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (admission.activeRefreshes > 0) {
            check(System.nanoTime() < deadline) { "a refresh never ended" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    /** The container reports the client gone; the disconnect grace elapses; the refresh is aborted and its place back. */
    private fun StreamBudgetRuntime.vanish(
        refreshId: UUID,
        callback: String,
    ) {
        val stream = checkNotNull(streams.find(refreshId))
        val field = ResponseBodyEmitter::class.java.getDeclaredField(callback).apply { isAccessible = true }
        (field.get(stream.emitter) as Runnable).run()
        streams.tick()
        clock.addAndGet(StreamBudgetRuntime.GRACE_SECONDS * MILLIS)
        streams.tick()
        abort.requested(refreshId).shouldBeTrue()
        streams.find(refreshId) shouldBe null
    }

    /** A start of [principal] in flight on another instance. */
    private fun StreamBudgetRuntime.seedMarker(principal: AuthenticatedPrincipal): UUID =
        UUID.randomUUID().also { id ->
            markers.seed(RefreshStartMarker(workspaceId, id, principal.userId, UUID.randomUUID(), dashboardId))
        }

    private companion object {
        const val ALICE = "person-alice"
        const val BOB = "person-bob"
        const val CAROL = "person-carol"
        const val DAVE = "person-dave"
        const val EVE = "person-eve"
        const val MALFORMED = "has space"
        const val NEVER = 17 // above the sixteen executions one refresh may need
        const val WAIT_SECONDS = 30L
        const val POLL_MILLIS = 5L
        const val MILLIS = 1_000L
    }
}
