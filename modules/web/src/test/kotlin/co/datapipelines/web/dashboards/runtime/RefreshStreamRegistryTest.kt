package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.RefreshEvent
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.executor.ExecutionCancellationService
import co.datapipelines.executor.RefreshAbortFlags
import co.datapipelines.web.CapturingSseEmitter
import co.datapipelines.web.api.StreamLimitScope
import co.datapipelines.web.config.SseProperties
import co.datapipelines.web.sse.ExecutionStreamRegistry
import co.datapipelines.web.sse.SseJson
import co.datapipelines.web.sse.StreamVerdict
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * [RefreshStreamRegistry], [RefreshStream] and [RefreshAbortSignal] — the disconnect grace (rest-api §6.8) for a REFRESH
 * (#10 L2), on a controllable clock and a scheduler that never fires: the test calls `tick()` itself.
 *
 * The regression at the heart of it, found by the runtime E2E: the container's completion callback, fired when a client
 * vanishes, used to REMOVE the stream from the registry — and a stream no longer in the registry is invisible to the very
 * timer that exists to abort its refresh. A refresh whose client vanished then ran on, holding a workspace place, to its
 * deadline. Falsified: restoring `onCompletion { close(refreshId) }` turns the grace case red (the refresh is never
 * aborted, the abort signal stays false).
 */
@Suppress("LargeClass") // one registry, one suite
class RefreshStreamRegistryTest {
    private val clock = AtomicLong(1_000_000L)
    private val flags = RecordingFlags()
    private val abort = RefreshAbortSignal(flags, remotePollMillis = 15_000L, nowMillis = clock::get)
    private val properties = SseProperties(heartbeatIntervalSeconds = 1, disconnectGraceSeconds = 2, maxStreamsPerUser = 3)
    private val executionStreams =
        ExecutionStreamRegistry(
            properties,
            mockk<ExecutionCancellationService>(relaxed = true),
            SseJson.mapper,
            mockk<ScheduledExecutorService>(relaxed = true),
        )
    private val registry =
        RefreshStreamRegistry(
            properties,
            executionStreams,
            abort,
            SseJson.mapper,
            mockk<ScheduledExecutorService>(relaxed = true),
            clock::get,
        )
    private val authority = mockk<RefreshStreamAuthority>()
    private val user = UUID.randomUUID()

    private fun principal() =
        AuthenticatedPrincipal(
            userId = user,
            email = "v@e2e.test",
            displayName = "V",
            authMethod = AuthMethod.OIDC,
            workspace = WorkspaceContext(UUID.randomUUID(), "acme", WorkspaceRole.VIEWER),
        )

    private fun open(refreshId: UUID = UUID.randomUUID()): RefreshStream {
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = false)
        return registry.open(refreshId, principal(), authority)
    }

    private fun started(stream: RefreshStream) =
        stream.emit(RefreshEvent.Started(stream.refreshId, emptyList(), emptyList(), "2026-10-02T00:00:30Z"))

    private fun completed(stream: RefreshStream) = stream.emit(RefreshEvent.Completed(stream.refreshId, "COMPLETED", emptyMap()))

    @Test
    fun `a client that vanished before refresh_completed is aborted once the grace has elapsed - and the stream is dropped`() {
        val stream = open()
        abort.register(stream.refreshId)

        stream.markDisconnected() // the container's completion / error callback: the client is gone
        registry.tick() // noticed: the clock starts
        abort.requested(stream.refreshId).shouldBeFalse()
        clock.addAndGet(1_500)
        registry.tick() // inside the 2 s grace
        abort.requested(stream.refreshId).shouldBeFalse()
        registry.find(stream.refreshId).shouldNotBeNull()

        clock.addAndGet(700) // 2.2 s since noticed
        registry.tick()

        abort.requested(stream.refreshId).shouldBeTrue()
        registry.find(stream.refreshId).shouldBeNull()
    }

    @Test
    fun `a client that comes back within the grace is not aborted - the stream had never gone if it still writes`() {
        val stream = open()
        abort.register(stream.refreshId)

        registry.tick()
        clock.addAndGet(5_000)
        registry.tick()

        stream.isConnected.shouldBeTrue()
        abort.requested(stream.refreshId).shouldBeFalse()
    }

    @Test
    fun `a disconnect after refresh_completed costs nothing - the stream is dropped and nothing is aborted`() {
        val stream = open()
        abort.register(stream.refreshId)
        completed(stream)
        stream.isTerminal.shouldBeTrue()
        stream.markDisconnected()

        registry.tick()

        registry.find(stream.refreshId).shouldBeNull()
        abort.requested(stream.refreshId).shouldBeFalse()
    }

    @Test
    fun `a stream cut because its reader lost authority is not a disconnect - the refresh is NOT aborted and the stream goes at its end`() {
        val stream = open()
        abort.register(stream.refreshId)
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.REVOKED, executionRead = false)

        stream.emit(RefreshEvent.SourceStarted(stream.refreshId, "s", UUID.randomUUID())).shouldBeFalse() // cut at this write
        stream.isRevoked.shouldBeTrue()
        clock.addAndGet(60_000)
        registry.tick()

        abort.requested(stream.refreshId).shouldBeFalse() // P4's first half: a revocation cuts the reading, never the running
        registry.find(stream.refreshId).shouldNotBeNull()
        completed(stream) // the refresh ends; its last frame is attempted and refused, but the stream is terminal
        registry.tick()
        registry.find(stream.refreshId).shouldBeNull()
    }

    @Test
    fun `every write re-asks the reader's authority - the event and the heartbeat alike`() {
        val stream = open()

        stream.emit(RefreshEvent.SourceStarted(stream.refreshId, "s", UUID.randomUUID())).shouldBeTrue()
        stream.emit(RefreshEvent.SourceStarted(stream.refreshId, "t", UUID.randomUUID())).shouldBeTrue()
        stream.heartbeat().shouldBeTrue()

        verify(exactly = 3) { authority.access(any()) }
    }

    @Test
    fun `a heartbeat refuses a reader whose workspace authority was revoked`() {
        val stream = open()
        started(stream).shouldBeTrue()
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.REVOKED, executionRead = false)

        stream.heartbeat().shouldBeFalse()

        stream.isRevoked.shouldBeTrue()
        verify(exactly = 2) { authority.access(any()) }
    }

    @Test
    fun `heartbeat before the first event writes nothing and asks the authority nothing`() {
        val emitter = CapturingSseEmitter()
        val stream = RefreshStream(UUID.randomUUID(), user, emitter, SseJson.mapper, principal(), authority)

        stream.heartbeat().shouldBeFalse()

        stream.isConnected.shouldBeTrue()
        stream.isRevoked.shouldBeFalse()
        emitter.frames() shouldBe emptyList()
        verify(exactly = 0) { authority.access(any()) }
    }

    @Test
    fun `a refused first emit ends the stream with the revoked comment alone`() {
        val emitter = CapturingSseEmitter()
        val stream = RefreshStream(UUID.randomUUID(), user, emitter, SseJson.mapper, principal(), authority)
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.REVOKED, executionRead = false)

        started(stream).shouldBeFalse()

        emitter.completed.await(5, TimeUnit.SECONDS).shouldBeTrue()
        stream.isRevoked.shouldBeTrue()
        stream.isConnected.shouldBeFalse()
        emitter.frames().size shouldBe 1
        emitter.frames().single().trim() shouldBe ":revoked"
        emitter.eventNames() shouldBe emptyList()
    }

    @Test
    fun `source frame serialization removes every execution link for a current non-reader including null failure ids`() {
        val emitter = CapturingSseEmitter()
        val id = UUID.randomUUID()
        val stream = RefreshStream(id, user, emitter, SseJson.mapper, principal(), authority)
        val execution = UUID.randomUUID()
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = false)
        val events =
            listOf(
                RefreshEvent.SourceStarted(id, "a", execution),
                RefreshEvent.SourceCompleted(id, "a", execution, 1, 16),
                RefreshEvent.SourceFailed(id, "a", null, "source.failed", "safe"),
            )

        events.forEach { stream.emit(it).shouldBeTrue() }

        emitter.eventNames() shouldBe listOf("source_started", "source_completed", "source_failed")
        events.forEach { event ->
            val payload = SseJson.mapper.readTree(SseJson.mapper.writeValueAsString(projectRefreshPayload(event, executionRead = false)))
            payload.has("execution_id") shouldBe false
        }
        (events[0] as RefreshEvent.SourceStarted).executionId shouldBe execution
        (events[1] as RefreshEvent.SourceCompleted).executionId shouldBe execution
        verify(exactly = 3) { authority.access(any()) }
    }

    @Test
    fun `a current execution reader keeps the exact id in every source frame`() {
        val emitter = CapturingSseEmitter()
        val id = UUID.randomUUID()
        val stream = RefreshStream(id, user, emitter, SseJson.mapper, principal(), authority)
        val execution = UUID.randomUUID()
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = true)
        val events =
            listOf(
                RefreshEvent.SourceStarted(id, "a", execution),
                RefreshEvent.SourceCompleted(id, "a", execution, 1, 16),
                RefreshEvent.SourceFailed(id, "a", execution, "source.failed", "safe"),
            )

        events.forEach { stream.emit(it).shouldBeTrue() }

        events.forEach { event ->
            val payload = SseJson.mapper.readTree(SseJson.mapper.writeValueAsString(projectRefreshPayload(event, executionRead = true)))
            payload.path("execution_id").asText() shouldBe execution.toString()
        }
        verify(exactly = 3) { authority.access(any()) }
    }

    @Test
    fun `the per-user stream cap counts execution AND refresh streams together`() {
        registry.atStreamLimit(user).shouldBeFalse()
        open()
        open()
        registry.atStreamLimit(user).shouldBeFalse() // 2 of 3
        executionStreams.open(UUID.randomUUID(), user)
        registry.atStreamLimit(user).shouldBeTrue() // 2 refresh + 1 execution = 3
        registry.activeStreamsFor(user) shouldBe 2
    }

    @Test
    fun `the per-user stream cap counts observed-evaluation streams too - the one cap (#375 D7)`() {
        val evaluations =
            java.util.concurrent.atomic
                .AtomicInteger(0)
        val counting =
            RefreshStreamRegistry(
                properties,
                executionStreams,
                abort,
                SseJson.mapper,
                mockk<ScheduledExecutorService>(relaxed = true),
                clock::get,
                evaluationStreams = { if (it == user) evaluations.get() else 0 },
            )
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = false)
        counting.open(UUID.randomUUID(), principal(), authority)
        executionStreams.open(UUID.randomUUID(), user)
        counting.atStreamLimit(user).shouldBeFalse() // 1 refresh + 1 execution of 3
        evaluations.set(1)
        counting.atStreamLimit(user).shouldBeTrue() // + 1 evaluation = 3
    }

    @Test
    fun `a quiet stream is kept alive - the tick writes a heartbeat only when nothing was written since the last one`() {
        val stream = open()
        val atOpen = stream.lastActivityAtMillis.get()
        clock.addAndGet(1_000)
        registry.tick() // sets lastTickAtMillis past atOpen
        clock.addAndGet(1_000)
        registry.tick() // quiet and before the first event (#1338 r8 W3): still no heartbeat
        stream.lastActivityAtMillis.get() shouldBe atOpen

        started(stream).shouldBeTrue()
        clock.addAndGet(1_000)
        registry.tick() // quiet since first event: beats
        val afterFirst = stream.lastActivityAtMillis.get()
        (afterFirst > atOpen).shouldBeTrue()

        clock.addAndGet(1_000)
        stream.emit(RefreshEvent.SourceStarted(stream.refreshId, "s", UUID.randomUUID())) // activity since the last tick
        val afterEvent = stream.lastActivityAtMillis.get()
        registry.tick()

        (afterEvent > afterFirst).shouldBeTrue()
        stream.lastActivityAtMillis.get() shouldBe afterEvent // busy: no heartbeat this tick
    }

    @Test
    fun `the abort signal - a local trigger is immediate, a remote flag is read at most once per poll interval`() {
        val id = UUID.randomUUID()
        abort.register(id)
        abort.owns(id).shouldBeTrue()

        abort.requested(id).shouldBeFalse() // first read goes to Redis
        abort.requested(id).shouldBeFalse() // inside the interval: no second read
        flags.reads shouldBe 1
        clock.addAndGet(15_001)
        flags.set = true
        abort.requested(id).shouldBeTrue()
        flags.reads shouldBe 2

        abort.forget(id)
        abort.owns(id).shouldBeFalse()
        flags.cleared shouldBe listOf(id)

        val local = UUID.randomUUID()
        abort.triggerLocal(local)
        abort.requested(local).shouldBeTrue() // no Redis read needed
    }

    @Test
    fun `the final fresh read - requestedNow - ignores the poll interval, counts as a read and records the read (#489)`() {
        val id = UUID.randomUUID()
        abort.register(id)

        abort.requested(id).shouldBeFalse() // read 1: the window starts
        flags.set = true // another instance raises the flag inside the window
        abort.requested(id).shouldBeFalse() // the cheap read: cached false, whatever the flag says
        flags.reads shouldBe 1

        abort.requestedNow(id).shouldBeTrue() // finalization's one honest read, inside the window
        flags.reads shouldBe 2
        abort.requested(id).shouldBeFalse() // the fresh read was RECORDED — the window restarted from it
        flags.reads shouldBe 2

        val local = UUID.randomUUID()
        abort.triggerLocal(local)
        abort.requestedNow(local).shouldBeTrue() // a local trigger is fresh by construction: no read
        flags.reads shouldBe 2
    }

    // ------------------------------------------------------------------ #1136: the three budgets

    @Test
    fun `reserve - an identified dashboard key's streams with ids ride the per-person and per-key budgets, not the legacy cap`() {
        val keyPrincipal = dashboardKey()
        repeat(6) { n ->
            registry.reserve(keyPrincipal, EndUserId("person-$n"), UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.Reserved>()
        }

        // legacy limit is 3: six identified streams counted toward it would have saturated it already
        registry.activeStreamsFor(keyPrincipal.userId).shouldBe(0)
        registry.atStreamLimit(keyPrincipal.userId).shouldBeFalse()
    }

    @Test
    fun `reserve - identified streams of a key do not fill the legacy per-user budget (#1136)`() {
        val keyPrincipal = dashboardKey()
        repeat(6) { n ->
            registry.reserve(keyPrincipal, EndUserId("person-$n"), UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.Reserved>()
        }

        // legacy cap is 3: the six identified streams above are excluded from it, so a headerless stream of the SAME
        // key still reserves - counting identified streams here (the G1 plant) turns this into a USER-scope refusal
        registry.reserve(keyPrincipal, null, UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.Reserved>()

        // and the reader the cross-family cap and the early preflight use stays at zero with an identified stream OPEN
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = false)
        val opened = registry.open(UUID.randomUUID(), keyPrincipal, authority, EndUserId("person-open"))
        registry.activeStreamsFor(keyPrincipal.userId).shouldBe(0)

        registry.close(opened.refreshId)
    }

    @Test
    fun `reserve - the same person's surplus on one key is refused with scope end_user, a different person still reserves`() {
        val keyPrincipal = dashboardKey()
        repeat(6) { registry.reserve(keyPrincipal, PERSON, UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.Reserved>() }

        val atLimit = registry.reserve(keyPrincipal, PERSON, UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.AtLimit>()
        atLimit.scope shouldBe StreamLimitScope.END_USER
        atLimit.limit shouldBe 6
        // the id stays out of the refusal's shape (D3/G3): the result carries the budget, never the person
        atLimit.toString() shouldNotContain PERSON.value

        registry
            .reserve(keyPrincipal, EndUserId("someone-else"), UUID.randomUUID())
            .shouldBeInstanceOf<ReservationResult.Reserved>()
    }

    @Test
    fun `reserve - the key-wide budget saturates with scope key across distinct persons`() {
        val keyRegistry = registryWith(maxStreamsPerDashboardKey = 2)
        val keyPrincipal = dashboardKey()
        keyRegistry.reserve(keyPrincipal, EndUserId("a"), UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.Reserved>()
        keyRegistry.reserve(keyPrincipal, EndUserId("b"), UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.Reserved>()

        val atLimit = keyRegistry.reserve(keyPrincipal, EndUserId("c"), UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.AtLimit>()
        atLimit.scope shouldBe StreamLimitScope.KEY
        atLimit.limit shouldBe 2
    }

    @Test
    fun `reserve - a member naming an end user (view-as) rides the legacy budget too`() {
        val member = principal()
        repeat(3) { registry.opened(member, PERSON) }

        val atLimit = registry.reserve(member, PERSON, UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.AtLimit>()
        atLimit.scope shouldBe StreamLimitScope.USER
        atLimit.limit shouldBe 3
    }

    @Test
    fun `reserve - a dashboard key without an id keeps the legacy per-user budget`() {
        val keyPrincipal = dashboardKey()
        repeat(3) { registry.opened(keyPrincipal, null) }

        val atLimit = registry.reserve(keyPrincipal, null, UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.AtLimit>()
        atLimit.scope shouldBe StreamLimitScope.USER
        atLimit.limit shouldBe 3
    }

    @Test
    fun `reserve - the per-user cap counts open streams, as it always did - a pending start fills it when it opens`() {
        listOf(dashboardKey() to null, principal() to null, principal() to PERSON).forEach { (caller, person) ->
            val budgets = registryWith(maxStreamsPerEndUser = 20)
            repeat(4) { budgets.reserved(caller, person) } // one above the cap: the start markers bound these
            repeat(3) { budgets.opened(caller, person) }

            budgets.reserve(caller, person, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.USER, 3)
        }
    }

    @Test
    fun `open absorbs the held reservation - one refresh, one counted entry`() {
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = false)
        val keyRegistry = registryWith(maxStreamsPerDashboardKey = 1)
        val keyPrincipal = dashboardKey()
        val id = UUID.randomUUID()
        val held = keyRegistry.reserve(keyPrincipal, PERSON, id).shouldBeInstanceOf<ReservationResult.Reserved>()

        val stream = keyRegistry.open(id, keyPrincipal, authority, PERSON)
        keyRegistry.find(id).shouldNotBeNull()

        // the key's budget sees exactly ONE entry (the open stream) - the absorbed reservation is no longer counted
        val next =
            keyRegistry
                .reserve(
                    keyPrincipal,
                    EndUserId("person-b"),
                    UUID.randomUUID(),
                ).shouldBeInstanceOf<ReservationResult.AtLimit>()
        next.scope shouldBe StreamLimitScope.KEY

        keyRegistry.release(held.reservation) // a stale handle after the absorb: a no-op, never a throw
        keyRegistry.close(stream.refreshId)
    }

    @Test
    fun `release is idempotent and a released slot is reservable again`() {
        val id = UUID.randomUUID()
        val result = registry.reserve(principal(), PERSON, id).shouldBeInstanceOf<ReservationResult.Reserved>()
        registry.release(result.reservation)
        registry.release(result.reservation)

        registry.reserve(principal(), PERSON, id).shouldBeInstanceOf<ReservationResult.Reserved>()
    }

    @Test
    fun `a refresh id that already holds a place is a typed replay - pending or open, and its place is untouched`() {
        val id = UUID.randomUUID()
        val first = registry.reserve(principal(), null, id).shouldBeInstanceOf<ReservationResult.Reserved>()

        registry.reserve(principal(), null, id) shouldBe ReservationResult.AlreadyInFlight
        registry.reserve(dashboardKey(), PERSON, id) shouldBe ReservationResult.AlreadyInFlight // whoever asks
        registry.pendingReservations shouldBe 1

        val stream = open(id)
        registry.reserve(principal(), null, id) shouldBe ReservationResult.AlreadyInFlight
        registry.find(id) shouldBe stream
        registry.release(first.reservation) // absorbed by the open: the stream keeps its place
        registry.activeStreams shouldBe 1
    }

    @Test
    fun `a replay is answered as a replay at a full budget - the id is judged before any budget`() {
        val one = registryWith(maxStreamsPerEndUser = 1)
        val id = UUID.randomUUID()
        one.reserve(dashboardKey(), PERSON, id).shouldBeInstanceOf<ReservationResult.Reserved>()

        one.reserve(dashboardKey(), PERSON, id) shouldBe ReservationResult.AlreadyInFlight
        one.reserve(dashboardKey(), PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 1)
    }

    // ------------------------------------------------------------------ #1136 C1: a key's headerless streams

    @Test
    fun `a full identified budget of a key does not refuse its headerless streams - they ride the per-user cap alone`() {
        val budgets = registryWith(maxStreamsPerDashboardKey = 2) // the per-user cap is 3, above the key's
        val keyPrincipal = dashboardKey()
        budgets.opened(keyPrincipal, EndUserId("a"))
        budgets.reserved(keyPrincipal, EndUserId("b"))
        budgets.reserve(keyPrincipal, EndUserId("c"), UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.KEY, 2)

        val first = budgets.opened(keyPrincipal, null)
        budgets.reserved(keyPrincipal, null)
        repeat(2) { budgets.opened(keyPrincipal, null) }
        budgets.reserve(keyPrincipal, null, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.USER, 3)

        budgets.close(first)
        budgets.opened(keyPrincipal, null) // the freed headerless place is a headerless place
        budgets.reserve(keyPrincipal, EndUserId("c"), UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.KEY, 2)
    }

    @Test
    fun `headerless streams of a key, pending and open, take nothing of its identified budget`() {
        val budgets = registryWith(maxStreamsPerDashboardKey = 2)
        val keyPrincipal = dashboardKey()
        repeat(2) { budgets.reserved(keyPrincipal, null) }
        repeat(3) { budgets.opened(keyPrincipal, null) }
        budgets.reserve(keyPrincipal, null, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.USER, 3)

        budgets.reserved(keyPrincipal, EndUserId("a"))
        val second = budgets.opened(keyPrincipal, EndUserId("b"))
        budgets.reserve(keyPrincipal, EndUserId("c"), UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.KEY, 2)

        budgets.close(second)
        budgets.reserved(keyPrincipal, EndUserId("c")) // the key's whole capacity is its identified streams'
        budgets.reserve(keyPrincipal, EndUserId("d"), UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.KEY, 2)
    }

    // ------------------------------------------------------------------ #1136 C5: isolation and ties

    @Test
    fun `two dashboard keys have a person budget and a key budget each - even for the same opaque person`() {
        val budgets = registryWith(maxStreamsPerEndUser = 2, maxStreamsPerDashboardKey = 3)
        val first = dashboardKey("k1")
        val second = dashboardKey("k2")
        repeat(2) { budgets.reserved(first, PERSON) }
        budgets.reserve(first, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 2)
        budgets.reserved(first, EndUserId("other"))
        budgets.reserve(first, EndUserId("third"), UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.KEY, 3)

        repeat(2) { budgets.reserved(second, PERSON) }
        budgets.reserve(second, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 2)
        budgets.reserved(second, EndUserId("other"))
        budgets.reserve(second, EndUserId("third"), UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.KEY, 3)
    }

    @Test
    fun `at a tie the person's scope answers first - person and key, person and user`() {
        val byKey = registryWith(maxStreamsPerEndUser = 2, maxStreamsPerDashboardKey = 2)
        val keyPrincipal = dashboardKey()
        repeat(2) { byKey.reserved(keyPrincipal, PERSON) }
        byKey.reserve(keyPrincipal, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 2)
        byKey.reserve(keyPrincipal, EndUserId("other"), UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.KEY, 2)

        val byUser = registryWith(maxStreamsPerEndUser = 3) // the per-user cap is 3 too
        val member = principal()
        repeat(3) { byUser.opened(member, PERSON) }
        byUser.reserve(member, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 3)
        byUser.reserve(member, EndUserId("other"), UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.USER, 3)
    }

    @Test
    fun `a View as member's person budget and cross-family budget are both held - an execution stream fills the second`() {
        val budgets = registryWith(maxStreamsPerEndUser = 2)
        executionStreams.open(UUID.randomUUID(), user)
        val member = principal()
        repeat(2) { budgets.opened(member, PERSON) }

        budgets.reserve(member, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 2)
        budgets.reserve(member, EndUserId("other"), UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.USER, 3)
    }

    // ------------------------------------------------------------------ #1136 C5: contention

    @Test
    fun `simultaneous starts of one person on one key admit exactly the person's limit`() {
        repeat(CONTENTION_ROUNDS) {
            val budgets = registryWith(maxStreamsPerEndUser = 5)
            val keyPrincipal = dashboardKey()

            val answers = simultaneously { budgets.reserve(keyPrincipal, PERSON, UUID.randomUUID()) }

            answers.count { it is ReservationResult.Reserved } shouldBe 5
            answers.filterNot { it is ReservationResult.Reserved }.distinct() shouldBe listOf(atLimit(StreamLimitScope.END_USER, 5))
            budgets.pendingReservations shouldBe 5
        }
    }

    @Test
    fun `simultaneous starts of distinct people on one key admit exactly the key's limit`() {
        repeat(CONTENTION_ROUNDS) {
            val budgets = registryWith(maxStreamsPerDashboardKey = 7)
            val keyPrincipal = dashboardKey()

            val answers = simultaneously { n -> budgets.reserve(keyPrincipal, EndUserId("person-$n"), UUID.randomUUID()) }

            answers.count { it is ReservationResult.Reserved } shouldBe 7
            answers.filterNot { it is ReservationResult.Reserved }.distinct() shouldBe listOf(atLimit(StreamLimitScope.KEY, 7))
            budgets.pendingReservations shouldBe 7
        }
    }

    @Test
    fun `simultaneous starts over pending and open streams fill exactly what is left - and a full release gives it all back`() {
        repeat(CONTENTION_ROUNDS) {
            val budgets = registryWith(maxStreamsPerEndUser = 6)
            val keyPrincipal = dashboardKey()
            budgets.opened(keyPrincipal, PERSON)
            budgets.reserved(keyPrincipal, PERSON)

            val ids = (0 until CALLERS).map { UUID.randomUUID() }
            val answers = simultaneously { n -> budgets.reserve(keyPrincipal, PERSON, ids[n]) }
            val winners = answers.filterIsInstance<ReservationResult.Reserved>().map { it.reservation }
            winners.size shouldBe 4
            answers.filterNot { it is ReservationResult.Reserved }.distinct() shouldBe listOf(atLimit(StreamLimitScope.END_USER, 6))

            // One winner opens: one place, transferred once, never two.
            val opened = winners.first()
            budgets.open(opened.refreshId, keyPrincipal, authority, PERSON)
            budgets.activeStreams shouldBe 2
            budgets.pendingReservations shouldBe 4
            budgets.reserve(keyPrincipal, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 6)

            // Every winner released three times at once: the opened one keeps its place, the rest come back once.
            simultaneously { n -> budgets.release(winners[n % winners.size]) }
            budgets.pendingReservations shouldBe 1
            budgets.activeStreams shouldBe 2
            repeat(3) { budgets.reserved(keyPrincipal, PERSON) }
            budgets.reserve(keyPrincipal, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 6)
        }
    }

    @Test
    fun `a replayed refresh id raced by many callers is admitted once`() {
        repeat(CONTENTION_ROUNDS) {
            val budgets = registryWith()
            val id = UUID.randomUUID()
            val keyPrincipal = dashboardKey()

            val answers = simultaneously { budgets.reserve(keyPrincipal, PERSON, id) }

            answers.count { it is ReservationResult.Reserved } shouldBe 1
            answers.filterNot { it is ReservationResult.Reserved }.distinct() shouldBe listOf(ReservationResult.AlreadyInFlight)
        }
    }

    @Test
    fun `a host that invents a new id for every request still meets the key's limit`() {
        val budgets = registryWith(maxStreamsPerDashboardKey = 2)
        val keyPrincipal = dashboardKey()

        val answers = (1..3).map { budgets.reserve(keyPrincipal, EndUserId("invented-$it"), UUID.randomUUID()) }

        answers.map { it is ReservationResult.Reserved } shouldBe listOf(true, true, false)
        answers.last() shouldBe atLimit(StreamLimitScope.KEY, 2)
    }

    // ------------------------------------------------------------------ #1136 C5: every terminal path

    @Test
    fun `every way a place ends gives the whole person budget back, repeated or not`() {
        val release: Ending = { budgets, held -> repeat(3) { budgets.release(held) } }
        val pendingEndings = mapOf("release" to release, "shutdown of a pending start" to SHUTDOWN)
        pendingEndings.forEach { (name, end) ->
            val budgets = registryWith(maxStreamsPerEndUser = 2)
            val keyPrincipal = dashboardKey()
            val held = List(2) { budgets.reserved(keyPrincipal, PERSON) }
            withClue(name) {
                budgets.reserve(keyPrincipal, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 2)
                held.forEach { end(budgets, it) }
                held.forEach { budgets.release(it) } // the start's own unwind, after the ending: nothing more to give
                budgets.atBaseline(keyPrincipal)
            }
        }

        val openEndings: Map<String, Ending> =
            mapOf(
                "normal completion" to { budgets, held -> completed(budgets.stream(held)) },
                "timeout" to { budgets, held -> containerCallback(budgets.stream(held), "timeoutCallback") },
                "client gone" to { budgets, held -> containerCallback(budgets.stream(held), "completionCallback") },
                "failed start" to { budgets, held -> budgets.close(held.refreshId) },
                "shutdown" to SHUTDOWN,
            )
        openEndings.forEach { (name, end) ->
            val budgets = registryWith(maxStreamsPerEndUser = 2)
            val keyPrincipal = dashboardKey()
            val held = List(2) { budgets.opening(keyPrincipal, PERSON) }
            withClue(name) {
                budgets.pendingReservations shouldBe 0
                budgets.reserve(keyPrincipal, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 2)
                held.forEach { end(budgets, it) }
                budgets.tick() // a vanished client is noticed, then its grace elapses
                clock.addAndGet(GRACE_MILLIS)
                repeat(2) { budgets.tick() }
                repeat(2) { held.forEach { budgets.release(it) } }
                repeat(2) { held.forEach { budgets.close(it.refreshId) } }
                budgets.atBaseline(keyPrincipal)
            }
        }
    }

    @Test
    fun `a disconnected client keeps its place until its grace elapses, then gives it back`() {
        val budgets = registryWith(maxStreamsPerEndUser = 1)
        val keyPrincipal = dashboardKey()
        val id = budgets.opened(keyPrincipal, PERSON)
        containerCallback(checkNotNull(budgets.find(id)), "completionCallback")

        budgets.tick()
        clock.addAndGet(GRACE_MILLIS - 1_000)
        budgets.tick()
        budgets.reserve(keyPrincipal, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 1) // still running

        clock.addAndGet(1_000)
        budgets.tick()
        abort.requested(id).shouldBeTrue()
        budgets.reserved(keyPrincipal, PERSON)
    }

    @Test
    fun `a finished refresh frees its person and its key at once - not at the next tick`() {
        val budgets = registryWith(maxStreamsPerEndUser = 1, maxStreamsPerDashboardKey = 1)
        val keyPrincipal = dashboardKey()
        val id = budgets.opened(keyPrincipal, PERSON)
        budgets.reserve(keyPrincipal, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 1)
        budgets.reserve(keyPrincipal, EndUserId("other"), UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.KEY, 1)

        completed(checkNotNull(budgets.find(id)))

        budgets.reserved(keyPrincipal, PERSON) // a person who changes a filter seven times in a row is never refused for it
        budgets.tick()
        budgets.activeStreams shouldBe 0
    }

    @Test
    fun `a stream cut from its reader keeps its place while its refresh runs`() {
        val budgets = registryWith(maxStreamsPerEndUser = 1)
        val keyPrincipal = dashboardKey()
        val stream = checkNotNull(budgets.find(budgets.opened(keyPrincipal, PERSON)))
        started(stream).shouldBeTrue()
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.REVOKED, executionRead = false)
        stream.heartbeat().shouldBeFalse()

        budgets.reserve(keyPrincipal, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 1)
        completed(stream)
        budgets.reserved(keyPrincipal, PERSON)
    }

    // ------------------------------------------------------------------ the budgets' helpers

    private fun atLimit(
        scope: StreamLimitScope,
        limit: Int,
    ) = ReservationResult.AtLimit(scope, limit)

    /** Holds a place or fails the test with what was answered instead. */
    private fun RefreshStreamRegistry.reserved(
        principal: AuthenticatedPrincipal,
        person: EndUserId?,
    ): RefreshStreamReservation = reserve(principal, person, UUID.randomUUID()).shouldBeInstanceOf<ReservationResult.Reserved>().reservation

    /** Holds a place and opens its stream, as a start does. */
    private fun RefreshStreamRegistry.opened(
        principal: AuthenticatedPrincipal,
        person: EndUserId?,
    ): UUID = opening(principal, person).refreshId

    /** [opened], answering the reservation its start still holds in its hand. */
    private fun RefreshStreamRegistry.opening(
        principal: AuthenticatedPrincipal,
        person: EndUserId?,
    ): RefreshStreamReservation {
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = false)
        return reserved(principal, person).also { open(it.refreshId, principal, authority, person) }
    }

    private fun RefreshStreamRegistry.stream(held: RefreshStreamReservation): RefreshStream = checkNotNull(find(held.refreshId))

    /** Nothing pending, nothing open, and the person's whole budget of two can be held again — and no more than it. */
    private fun RefreshStreamRegistry.atBaseline(principal: AuthenticatedPrincipal) {
        pendingReservations shouldBe 0
        activeStreams shouldBe 0
        repeat(2) { reserved(principal, PERSON) }
        reserve(principal, PERSON, UUID.randomUUID()) shouldBe atLimit(StreamLimitScope.END_USER, 2)
    }

    /** Runs what the servlet container runs on [field]'s event — the emitter keeps its callbacks private. */
    private fun containerCallback(
        stream: RefreshStream,
        field: String,
    ) {
        val callback = ResponseBodyEmitter::class.java.getDeclaredField(field).apply { isAccessible = true }
        (callback.get(stream.emitter) as Runnable).run()
        stream.isConnected.shouldBeFalse()
    }

    /** [CALLERS] threads released together from one barrier; every answer is in before any is judged. */
    private fun <T> simultaneously(call: (Int) -> T): List<T> {
        val barrier = CyclicBarrier(CALLERS)
        val pool = Executors.newFixedThreadPool(CALLERS)
        try {
            val futures =
                (0 until CALLERS).map { n ->
                    pool.submit<T> {
                        barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                        call(n)
                    }
                }
            return futures.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun registryWith(
        maxStreamsPerEndUser: Int = 6,
        maxStreamsPerDashboardKey: Int = 500,
    ): RefreshStreamRegistry =
        RefreshStreamRegistry(
            SseProperties(
                heartbeatIntervalSeconds = 1,
                disconnectGraceSeconds = 2,
                maxStreamsPerUser = 3,
                maxStreamsPerEndUser = maxStreamsPerEndUser,
                maxStreamsPerDashboardKey = maxStreamsPerDashboardKey,
            ),
            executionStreams,
            abort,
            SseJson.mapper,
            mockk<ScheduledExecutorService>(relaxed = true),
            clock::get,
        )

    private fun dashboardKey(id: String = "k1"): AuthenticatedPrincipal =
        AuthenticatedPrincipal(
            UUID.randomUUID(),
            "key@example.test",
            "Key",
            AuthMethod.API_KEY,
            keyId = id,
            keyKind = ApiKeyKind.DASHBOARD,
            workspace = WorkspaceContext(UUID.randomUUID(), "acme", WorkspaceRole.VIEWER),
        )

    private class RecordingFlags : RefreshAbortFlags {
        var set = false
        var reads = 0
        val cleared = mutableListOf<UUID>()

        override fun request(
            refreshId: UUID,
            ttlSeconds: Long,
        ) {
            set = true
        }

        override fun isRequested(refreshId: UUID): Boolean {
            reads++
            return set
        }

        override fun clear(refreshId: UUID) {
            cleared += refreshId
            set = false
        }
    }

    private companion object {
        val PERSON = EndUserId("person-under-test")

        const val CALLERS = 24
        const val CONTENTION_ROUNDS = 20
        const val WAIT_SECONDS = 30L

        /** Past the fixture's two seconds of disconnect grace. */
        const val GRACE_MILLIS = 2_000L

        val SHUTDOWN: Ending = { budgets, _ -> budgets.shutdown() }
    }
}

/** One way a held place ends, as a test drives it. */
private typealias Ending = (RefreshStreamRegistry, RefreshStreamReservation) -> Unit
