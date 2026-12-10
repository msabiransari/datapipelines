package co.datapipelines.web.dashboards.runtime

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.executor.RefreshAbortFlags
import co.datapipelines.web.api.StreamLimitScope
import co.datapipelines.web.config.SseProperties
import co.datapipelines.web.sse.ExecutionStreamRegistry
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Every live REFRESH stream on this instance, plus the two timers rest-api §6 requires (the implementation spec's
 * §8.3) — its OWN registry, never [ExecutionStreamRegistry], whose grace would cancel an execution that has no id.
 *
 * ## Heartbeat (§6.6)
 * One scheduled task ticks every `datapipelines.sse.heartbeat-interval-seconds` and writes the `: heartbeat`
 * comment to each stream that wrote nothing since the previous tick.
 *
 * ## Disconnect grace (§6.8) — "a disconnected client aborts its refresh"
 * A stream whose client is gone before `refresh_completed` is stamped when first noticed; once
 * `datapipelines.sse.disconnect-grace-seconds` has elapsed the REFRESH is aborted on this instance — through
 * [RefreshAbortSignal.triggerLocal], the same path an explicit abort takes, so the refresh ends ABORTED and its
 * sources are cancelled. A disconnect after `refresh_completed` costs nothing. A stream CUT by the authority guard is
 * not a disconnect: the refresh runs to its end (P4's first half).
 *
 * ## Per-user stream cap (§12.1)
 * `datapipelines.sse.max-streams-per-user` counts execution, refresh AND observed-evaluation streams together (#375 D7)
 * — each is an SSE stream like an execution's, so the one cap holds them all. Since #1136 only refresh streams that
 * [RefreshStream.countsTowardUserBudget] ride it: a stream opened by a `dashboard` key WITH an end user's id is counted
 * by the per-(caller, end user) and per-key budgets instead, at every reader of [activeStreamsFor].
 *
 * ## The three budgets (#1136)
 * [reserve] holds a slot for a refresh BEFORE its costly work, under one lock, checking in order: the
 * per-(caller, end user) pair (`max-streams-per-end-user`), the key (`max-streams-per-dashboard-key`, a dashboard
 * key's IDENTIFIED streams only), then the legacy per-user cap above for streams that still ride it. A dashboard
 * key's headerless stream rides the legacy cap alone: it is neither judged by the key's budget nor counted in it. The
 * two new budgets count streams that are pending or open: a refresh that wrote its `refresh_completed` has closed its
 * stream and frees its place at once, not at the next tick. The slot lives in [entries] until
 * [open] absorbs it (the stream replaces the reservation — one refresh, one counted entry, never a double count) or
 * [release] takes it back. The check-and-insert is serialized, so the new budgets have no overshoot; the legacy
 * term's cross-registry read keeps the bounded overshoot documented at [atStreamLimit]. No map is keyed by end user
 * id or key id — ids that come and go leave nothing behind.
 */
class RefreshStreamRegistry(
    private val properties: SseProperties,
    private val executionStreams: ExecutionStreamRegistry,
    private val abort: RefreshAbortSignal,
    private val mapper: ObjectMapper,
    private val scheduler: ScheduledExecutorService = defaultScheduler(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    /** The user's open observed-evaluation streams (#375 D7) — the legacy cap's third term. */
    private val evaluationStreams: (UUID) -> Int = { 0 },
) {
    private val log = LoggerFactory.getLogger(RefreshStreamRegistry::class.java)

    /** One entry per refresh this instance holds a slot for: a pending [Entry.Reserved] or an opened [Entry.Open]. */
    private sealed class Entry {
        abstract val userId: UUID
        abstract val keyId: String?
        abstract val isDashboardKey: Boolean
        abstract val endUserId: EndUserId?
        abstract val personKey: String?

        /** The legacy cap rides headerless streams and "View as" members' streams, never identified key streams. */
        val countsTowardUserBudget: Boolean get() = endUserId == null || !isDashboardKey

        /** The dashboard key whose whole budget this entry fills: only a stream that NAMES an end user fills one. */
        val identifiedKeyId: String? get() = identifiedKeyIdOf(keyId, isDashboardKey, endUserId)

        /** False once the refresh's last frame closed the stream — the entry then only waits for the tick to drop it. */
        abstract val holdsPlace: Boolean

        class Reserved(
            val reservation: RefreshStreamReservation,
        ) : Entry() {
            override val userId get() = reservation.userId
            override val keyId get() = reservation.keyId
            override val isDashboardKey get() = reservation.isDashboardKey
            override val endUserId get() = reservation.endUserId
            override val personKey get() = reservation.personKey
            override val holdsPlace get() = true
        }

        class Open(
            val stream: RefreshStream,
        ) : Entry() {
            override val userId get() = stream.userId
            override val keyId get() = stream.keyId
            override val isDashboardKey get() = stream.isDashboardKey
            override val endUserId get() = stream.endUserId
            override val personKey get() = personKeyOf(stream.userId, stream.keyId, stream.isDashboardKey, stream.endUserId)
            override val holdsPlace get() = !stream.isTerminal
        }
    }

    private val entries = ConcurrentHashMap<UUID, Entry>()
    private val disconnectedSince = ConcurrentHashMap<UUID, Long>()
    private val lock = Any()

    @Volatile private var lastTickAtMillis: Long = 0L

    init {
        val period = properties.heartbeatIntervalSeconds
        scheduler.scheduleAtFixedRate({ tick() }, period, period, TimeUnit.SECONDS)
    }

    /** Refresh streams open on this instance (a pending reservation is not an open stream). */
    val activeStreams: Int get() = entries.values.count { it is Entry.Open }

    /** Slots [reserve] holds for starts that have not opened — the half of the budgets [activeStreams] cannot show. */
    val pendingReservations: Int get() = entries.values.count { it is Entry.Reserved }

    /**
     * The refresh streams of [userId] that ride the legacy per-user cap (#1136): identified dashboard-key streams are
     * excluded, so every reader of this — the cross-family cap wiring and the early preflight — sees the same count.
     */
    fun activeStreamsFor(userId: UUID): Int =
        entries.values.count { it.userId == userId && it is Entry.Open && it.stream.countsTowardUserBudget }

    /**
     * True when [userId] is at the shared per-user cap. Check-then-open is not atomic across the three registries —
     * the same bounded overshoot [ExecutionStreamRegistry.atStreamLimit] documents; the refresh registry's own term is
     * exact because every entry that counts was inserted under [lock].
     */
    fun atStreamLimit(userId: UUID): Boolean =
        executionStreams.activeStreamsFor(userId) + activeStreamsFor(userId) + evaluationStreams(userId) >= properties.maxStreamsPerUser

    val maxStreamsPerUser: Int get() = properties.maxStreamsPerUser

    /** D12 (#1123) — the heartbeat interval the served configuration carries, read-only, no second setting. */
    val heartbeatIntervalSeconds: Long get() = properties.heartbeatIntervalSeconds

    /** The per-(caller, end user) budget (#1136). */
    val maxStreamsPerEndUser: Int get() = properties.maxStreamsPerEndUser

    /** The per-dashboard-key budget (#1136). */
    val maxStreamsPerDashboardKey: Int get() = properties.maxStreamsPerDashboardKey

    /**
     * Holds a slot for one refresh against every budget it rides (#1136), before the start's costly work. Checks in
     * order — the per-(caller, end user) pair, the key, then the legacy per-user cap for streams that still ride it —
     * and inserts the reservation under [lock], so a full budget is never overshot by a new entry. The caller opens
     * with [open] (which absorbs the reservation) or gives the slot back with [release]; every later refusal in the
     * start unwinds through [release]. A [refreshId] that already holds a slot is [ReservationResult.AlreadyInFlight],
     * before any budget is judged, and the slot it holds stays exactly as it was.
     */
    fun reserve(
        principal: AuthenticatedPrincipal,
        endUserId: EndUserId?,
        refreshId: UUID,
    ): ReservationResult =
        synchronized(lock) {
            if (entries.containsKey(refreshId)) return ReservationResult.AlreadyInFlight
            fullBudget(principal, endUserId)?.let { return it }
            val reservation =
                RefreshStreamReservation(refreshId, principal.userId, principal.keyId, principal.isDashboardKey, endUserId)
            entries[refreshId] = Entry.Reserved(reservation)
            ReservationResult.Reserved(reservation)
        }

    /** The first full budget a start by [principal] for [endUserId] meets, in [reserve]'s order; null when all have room. */
    private fun fullBudget(
        principal: AuthenticatedPrincipal,
        endUserId: EndUserId?,
    ): ReservationResult.AtLimit? {
        val person = personKeyOf(principal.userId, principal.keyId, principal.isDashboardKey, endUserId)
        if (person != null) {
            val held = entries.values.count { it.holdsPlace && it.personKey == person }
            if (held >= properties.maxStreamsPerEndUser) {
                return ReservationResult.AtLimit(StreamLimitScope.END_USER, properties.maxStreamsPerEndUser)
            }
        }
        val identifiedKeyId = identifiedKeyIdOf(principal.keyId, principal.isDashboardKey, endUserId)
        if (identifiedKeyId != null) {
            val held = entries.values.count { it.holdsPlace && it.identifiedKeyId == identifiedKeyId }
            if (held >= properties.maxStreamsPerDashboardKey) {
                return ReservationResult.AtLimit(StreamLimitScope.KEY, properties.maxStreamsPerDashboardKey)
            }
        }
        if (endUserId == null || !principal.isDashboardKey) {
            val held =
                executionStreams.activeStreamsFor(principal.userId) +
                    entries.values.count { it.countsTowardUserBudget && it.userId == principal.userId } +
                    evaluationStreams(principal.userId)
            if (held >= properties.maxStreamsPerUser) {
                return ReservationResult.AtLimit(StreamLimitScope.USER, properties.maxStreamsPerUser)
            }
        }
        return null
    }

    /**
     * Gives a [ReservationResult.Reserved] slot back — every start exit that did not open the stream. Idempotent:
     * a reservation already absorbed by [open] releases nothing (the stream it became IS the slot).
     */
    fun release(reservation: RefreshStreamReservation) {
        if (!reservation.markReleased()) return
        entries.computeIfPresent(reservation.refreshId) { _, entry ->
            if (entry is Entry.Reserved && entry.reservation === reservation) null else entry
        }
    }

    /** Opens and registers the stream for [refreshId]; the emitter never times out (the refresh's deadline bounds the run). */
    fun open(
        refreshId: UUID,
        subscriber: AuthenticatedPrincipal,
        authority: RefreshStreamAuthority,
        endUserId: EndUserId? = null,
    ): RefreshStream {
        val stream =
            RefreshStream(refreshId, subscriber.userId, SseEmitter(NEVER_TIMEOUT), mapper, subscriber, authority, nowMillis, endUserId)
        // Absorb the reservation atomically: one refresh, one counted entry. A start that skipped [reserve] (only
        // tests do) self-registers with the same identity, so it is still counted by every budget it rides.
        entries.compute(refreshId) { _, existing ->
            if (existing is Entry.Reserved) existing.reservation.markReleased()
            Entry.Open(stream)
        }
        // Completion, timeout and error ALL mean "the client is not reading" and nothing more: the stream stays in the map
        // for the tick to decide (the refresh is terminal → drop it; not → the grace clock runs). Dropping the stream at
        // completion would hide a vanished client from the very timer that exists to abort its refresh.
        stream.emitter.onCompletion { stream.markDisconnected() }
        stream.emitter.onTimeout { stream.markDisconnected() }
        stream.emitter.onError { stream.markDisconnected() }
        return stream
    }

    fun find(refreshId: UUID): RefreshStream? = (entries[refreshId] as? Entry.Open)?.stream

    /** Closes and deregisters the stream (and any slot still pending for it). Idempotent. */
    fun close(refreshId: UUID) {
        val entry = entries.remove(refreshId) ?: return
        disconnectedSince.remove(refreshId)
        (entry as? Entry.Open)?.stream?.close()
    }

    @Suppress("TooGenericExceptionCaught") // a scheduled task that throws is cancelled silently — the timer must survive
    internal fun tick() {
        try {
            entries.values.filterIsInstance<Entry.Open>().forEach { tickOne(it.stream) }
            lastTickAtMillis = nowMillis()
        } catch (e: RuntimeException) {
            log.warn("event=dashboard.refresh_tick_failed error={}", e.javaClass.simpleName)
        }
    }

    private fun tickOne(stream: RefreshStream) {
        if (stream.isTerminal) {
            // `refresh_completed` was written (or attempted): a disconnect after it costs nothing (§6.8).
            if (!stream.isConnected) close(stream.refreshId)
            return
        }
        if (stream.isConnected && stream.lastActivityAtMillis.get() <= lastTickAtMillis) stream.heartbeat()
        if (!stream.isConnected && !stream.isRevoked) noticeDisconnect(stream)
    }

    private fun noticeDisconnect(stream: RefreshStream) {
        val firstNoticed = disconnectedSince.putIfAbsent(stream.refreshId, nowMillis())
        if (firstNoticed == null) {
            log.info(
                "event=dashboard.refresh_client_gone refresh_id={} grace_seconds={}",
                stream.refreshId,
                properties.disconnectGraceSeconds,
            )
            return
        }
        if ((nowMillis() - firstNoticed) / MILLIS_PER_SECOND < properties.disconnectGraceSeconds) return
        log.info("event=dashboard.refresh_grace_elapsed refresh_id={} action=abort", stream.refreshId)
        abort.triggerLocal(stream.refreshId)
        close(stream.refreshId)
    }

    @PreDestroy
    fun shutdown() {
        scheduler.shutdownNow()
        entries.keys.toList().forEach(::close)
    }

    private companion object {
        const val NEVER_TIMEOUT = 0L
        const val MILLIS_PER_SECOND = 1000L

        fun defaultScheduler(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "dp-refresh-heartbeat").apply { isDaemon = true } }
    }
}

/**
 * The (caller, end user) pair a stream or reservation is counted by (#1136): the key for a dashboard key, the user
 * otherwise; null for a headerless stream, which has no person bucket. One definition — [RefreshStreamRegistry.Entry]
 * and [RefreshStreamReservation] must bucket identically or the per-person count is wrong.
 */
internal fun personKeyOf(
    userId: UUID,
    keyId: String?,
    isDashboardKey: Boolean,
    endUserId: EndUserId?,
): String? =
    endUserId?.let { id ->
        if (isDashboardKey) "key:$keyId/${id.value}" else "user:$userId/${id.value}"
    }

/**
 * The dashboard key whose whole budget (`max-streams-per-dashboard-key`) a stream is judged by and counted in (#1136):
 * the key's id when a dashboard key NAMED an end user, null for every other stream — a headerless stream of the same
 * key included, which rides the per-user cap alone. One definition, for the incoming start and for the held entries.
 */
internal fun identifiedKeyIdOf(
    keyId: String?,
    isDashboardKey: Boolean,
    endUserId: EndUserId?,
): String? = keyId.takeIf { isDashboardKey && endUserId != null }

/**
 * One held stream slot (#1136): the accounting identity [RefreshStreamRegistry.reserve] inserted, carrying the
 * principal's key facts and the end user's id — [EndUserId] prints nothing of itself, and no metric tag, refusal or
 * frame ever carries either id. Plain data: the registry owns the slot's life; `released` only guards
 * [RefreshStreamRegistry.release]'s idempotence and the absorb-at-open race.
 */
class RefreshStreamReservation(
    val refreshId: UUID,
    val userId: UUID,
    val keyId: String?,
    val isDashboardKey: Boolean,
    val endUserId: EndUserId?,
) {
    internal val released = AtomicBoolean(false)

    /** True when this stream still rides the legacy cross-family per-user cap (#1136). */
    val countsTowardUserBudget: Boolean get() = endUserId == null || !isDashboardKey

    /** The (caller, end user) pair the per-person budget counts, or null for a headerless stream. */
    val personKey: String? = personKeyOf(userId, keyId, isDashboardKey, endUserId)

    internal fun markReleased(): Boolean = released.compareAndSet(false, true)
}

/** The outcome of asking [RefreshStreamRegistry.reserve] for a stream slot (#1136). */
sealed class ReservationResult {
    /** A slot is held against every budget this stream rides; open it, or give it back with [release]. */
    data class Reserved(
        val reservation: RefreshStreamReservation,
    ) : ReservationResult()

    /** The refresh id already holds a slot — a replayed start (the caller owns nothing and releases nothing). */
    data object AlreadyInFlight : ReservationResult()

    /** A budget is full: raise the refusal with this scope and limit (rest-api §12.1). */
    data class AtLimit(
        val scope: StreamLimitScope,
        val limit: Int,
    ) : ReservationResult()
}

/**
 * The [co.datapipelines.application.dashboards.AbortSignal] of this instance: an abort asked for HERE (the disconnect
 * grace, the abort route landing on the owning instance) is a set membership; an abort asked for on ANOTHER instance
 * is the Redis flag ([RefreshAbortFlags]), read at most once per [remotePollMillis] per refresh by [requested] so the
 * engine's cheap poll never becomes a Redis read per tick — and once more, UNCACHED, at the refresh's end
 * ([requestedNow], #489): a request raised inside the cache window must still be observed when the refresh finalizes.
 *
 * It also knows which refreshes THIS instance runs ([register] / [forget]): the abort route uses [owns] to abort
 * locally and immediately when it can, and to leave the flag for the owner when it cannot.
 */
class RefreshAbortSignal(
    private val flags: RefreshAbortFlags,
    private val remotePollMillis: Long,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : co.datapipelines.application.dashboards.AbortSignal {
    private val local = ConcurrentHashMap.newKeySet<UUID>()
    private val running = ConcurrentHashMap.newKeySet<UUID>()
    private val lastRemoteRead = ConcurrentHashMap<UUID, Long>()

    fun register(refreshId: UUID) {
        running.add(refreshId)
    }

    /** Owner's cleanup at the refresh's end: the local mark, the read cache and the Redis flag. */
    fun forget(refreshId: UUID) {
        running.remove(refreshId)
        local.remove(refreshId)
        lastRemoteRead.remove(refreshId)
        flags.clear(refreshId)
    }

    /** True while this instance runs [refreshId]. */
    fun owns(refreshId: UUID): Boolean = refreshId in running

    /** Aborts [refreshId] on this instance, immediately. */
    fun triggerLocal(refreshId: UUID) {
        local.add(refreshId)
    }

    override fun requested(refreshId: UUID): Boolean {
        if (refreshId in local) return true
        val now = nowMillis()
        val last = lastRemoteRead[refreshId]
        if (last != null && now - last < remotePollMillis) return false
        lastRemoteRead[refreshId] = now
        return flags.isRequested(refreshId)
    }

    override fun requestedNow(refreshId: UUID): Boolean {
        if (refreshId in local) return true
        // One honest read past the cache (#489), which then counts as A read: the window restarts from it,
        // so a poll right after is still cached. The engine calls this once per refresh, at its end.
        lastRemoteRead[refreshId] = nowMillis()
        return flags.isRequested(refreshId)
    }
}
