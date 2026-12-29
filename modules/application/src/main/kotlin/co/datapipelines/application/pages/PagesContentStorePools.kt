package co.datapipelines.application.pages

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentMarkerProbe
import co.datapipelines.pages.ContentStoreBusyException
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContentStoreProbeResult
import co.datapipelines.pages.ContentStoreUnavailableException
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.witness.BindingTuple
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.sql.DataSource
import kotlin.concurrent.withLock

/**
 * Plain lazy `HikariDataSource` pools per `(binding, role)` bounded by static per-instance `connection-limit`
 * (`r3` H.2.1; B:205, 362, 394, 434, 536, 560; I:217, 219).
 *
 * Each attached binding generation reserves [GENERATION_CAPACITY] (`2` writer + `4` reader) across all active,
 * unclosed draining, and provisional (probing) generations on this server instance. Sibling sites sharing an
 * already-active binding add `0`. Rotation drains and closes the retiring generation before probing and installing
 * its replacement while retaining the `6`-unit reservation so no unrelated attach can steal it midway.
 */
class PagesContentStorePools(
    val connectionLimit: Int = DEFAULT_CONNECTION_LIMIT,
    val defaultDeadlineMs: Long = DEFAULT_DEADLINE_MS,
    val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val drainTimeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS,
    private val checkout: (DataSource) -> Connection = { it.connection },
) : AutoCloseable {
    init {
        require(connectionLimit in 1..DEFAULT_CONNECTION_LIMIT) { "connection-limit must be in 1..24" }
        require(defaultDeadlineMs in 1..DEFAULT_DEADLINE_MS) { "deadline-ms must be in 1..3000" }
        require(idleTimeoutMs >= MIN_HIKARI_IDLE_TIMEOUT_MS) { "idleTimeoutMs must be >= 10000 ms for HikariCP" }
    }

    data class PoolSettings(
        val minimumIdle: Int,
        val maximumPoolSize: Int,
        val idleTimeoutMs: Long,
        val connectionTimeoutMs: Long,
        val activeBorrows: Int,
    )

    private val lock = Any()
    private val active = mutableMapOf<UUID, StoreGeneration>()
    private val draining = mutableSetOf<StoreGeneration>()
    private val provisional = mutableSetOf<UUID>()
    private val shutdown = AtomicBoolean(false)
    private val checkoutExecutor: ExecutorService =
        Executors.newCachedThreadPool { task ->
            Thread(task, "dp-pages-pool-checkout").apply { isDaemon = true }
        }

    /** Total statically reserved pool maxima across active, unclosed draining, and provisional generations. */
    fun reservedCapacity(): Int = synchronized(lock) { (active.size + draining.size + provisional.size) * GENERATION_CAPACITY }

    fun activeCount(): Int = synchronized(lock) { active.size }

    fun drainingCount(): Int = synchronized(lock) { draining.size }

    fun isAttached(bindingId: UUID): Boolean = synchronized(lock) { bindingId in active }

    fun poolSettings(
        bindingId: UUID,
        role: StoreRole,
    ): PoolSettings? =
        synchronized(lock) {
            val gen = active[bindingId] ?: return null
            val slot = gen.pool(role)
            val pool = slot.dataSource
            PoolSettings(pool.minimumIdle, pool.maximumPoolSize, pool.idleTimeout, pool.connectionTimeout, slot.activeBorrows())
        }

    /**
     * Statically admits a binding generation against [connectionLimit], runs sequential A1 probes inside that `6`-unit
     * reservation, and registers lazy zero-idle reader/writer Hikari pools. Sibling sites on an already-active binding
     * add `0` capacity.
     */
    @Suppress("LongParameterList")
    fun attach(
        tuple: BindingTuple,
        generation: Long,
        fleet: PagesCapabilities,
        readerLogin: StoreLogin,
        writerLogin: StoreLogin,
        expectedChecksum: String? = null,
        probe: (BindingTuple, Long, PagesCapabilities, StoreLogin, StoreLogin) -> ContentStoreProbeResult =
            { t, g, f, r, w -> ContentStoreProbe.verify(t, g, f, r, w, expectedChecksum = expectedChecksum) },
    ): ContentStoreProbeResult {
        val bindingId = tuple.bindingId
        val existing = reserveAttachSlot(tuple, generation)
        if (existing != null) {
            return probe(tuple, generation, fleet, readerLogin, writerLogin)
        }
        return installProvisional(bindingId, tuple, generation, readerLogin, writerLogin) {
            probe(tuple, generation, fleet, readerLogin, writerLogin)
        }
    }

    /**
     * Drain-first credential rotation (`r3` H.2.1, `1350:168`): closes the retiring generation's pools after active
     * queries finish while keeping the `6`-unit reservation owned, runs A1 probes on the new credentials, and installs
     * the new lazy pools. On probe failure releases the reservation and leaves the binding closed until recovery.
     */
    @Suppress("LongParameterList")
    fun rotate(
        tuple: BindingTuple,
        newGeneration: Long,
        fleet: PagesCapabilities,
        newReaderLogin: StoreLogin,
        newWriterLogin: StoreLogin,
        probe: (BindingTuple, Long, PagesCapabilities, StoreLogin, StoreLogin) -> ContentStoreProbeResult =
            { t, g, f, r, w -> ContentStoreProbe.verify(t, g, f, r, w) },
    ): ContentStoreProbeResult {
        val bindingId = tuple.bindingId
        val retiring = beginRetireForRotation(bindingId)
        drainAndClose(retiring, handoffToProvisional = bindingId)
        return installProvisional(bindingId, tuple, newGeneration, newReaderLogin, newWriterLogin) {
            probe(tuple, newGeneration, fleet, newReaderLogin, newWriterLogin)
        }
    }

    private fun reserveAttachSlot(
        tuple: BindingTuple,
        generation: Long,
    ): StoreGeneration? =
        synchronized(lock) {
            requireAvailable(!shutdown.get(), "Instance pools are shutting down")
            val bindingId = tuple.bindingId
            val current = active[bindingId]
            if (current != null) {
                requireAvailable(current.tuple == tuple && current.generation == generation, "Conflicting active binding state")
                return@synchronized current
            }
            requireAvailable(bindingId !in provisional, "Binding attach already in progress")
            requireAvailable(draining.none { it.tuple.bindingId == bindingId }, "Binding generation still draining")
            val projected = (active.size + draining.size + provisional.size + 1) * GENERATION_CAPACITY
            requireAvailable(projected <= connectionLimit, "Instance connection-limit $connectionLimit exceeded ($projected)")
            provisional.add(bindingId)
            null
        }

    private fun beginRetireForRotation(bindingId: UUID): StoreGeneration =
        synchronized(lock) {
            requireAvailable(!shutdown.get(), "Instance pools are shutting down")
            val current = active.remove(bindingId) ?: throw ContentStoreUnavailableException("Binding not attached for rotation")
            current.markDisposed()
            draining.add(current)
            current
        }

    @Suppress("LongParameterList")
    private fun installProvisional(
        bindingId: UUID,
        tuple: BindingTuple,
        generation: Long,
        readerLogin: StoreLogin,
        writerLogin: StoreLogin,
        runProbe: () -> ContentStoreProbeResult,
    ): ContentStoreProbeResult {
        var created: StoreGeneration? = null
        var installed = false
        try {
            val verified = runProbe()
            val generationPools = createGeneration(tuple, generation, readerLogin, writerLogin)
            created = generationPools
            synchronized(lock) {
                requireAvailable(!shutdown.get(), "Instance pools shut down during attach")
                check(bindingId !in active) { "A binding generation is already active" }
                provisional.remove(bindingId)
                active[bindingId] = generationPools
                installed = true
            }
            return verified
        } finally {
            if (!installed) {
                created?.closeNow()
                synchronized(lock) { provisional.remove(bindingId) }
            }
        }
    }

    private fun requireAvailable(
        condition: Boolean,
        message: String,
    ) {
        if (!condition) throw ContentStoreUnavailableException(message)
    }

    /** Disposes one binding's pools (detach, disable, hold) after active queries finish, releasing its `6` units. */
    fun dispose(bindingId: UUID) {
        val retiring =
            synchronized(lock) {
                val current = active.remove(bindingId) ?: return
                current.markDisposed()
                draining.add(current)
                current
            }
        drainAndClose(retiring, handoffToProvisional = null)
    }

    /** Borrows a role connection within [deadlineMs], classifying exhaustion as `429 page.busy` and outage/disposal as `503`. */
    fun <T> withConnection(
        bindingId: UUID,
        role: StoreRole,
        deadlineMs: Long = defaultDeadlineMs,
        action: (Connection) -> T,
    ): T {
        val gen = synchronized(lock) { active[bindingId] } ?: throw ContentStoreUnavailableException("Content store not attached")
        if (gen.isDisposed()) throw ContentStoreUnavailableException("Content store generation disposed")
        val slot = gen.pool(role)
        val connection = borrowBounded(gen, slot, deadlineMs.coerceAtLeast(1L))
        return try {
            action(connection)
        } finally {
            try {
                connection.close()
            } finally {
                slot.releaseBorrow()
            }
        }
    }

    /** Read-only `ContentMarkerProbe` backed by the attached reader pool (for `SiteReconciliation` & `WorkspaceContinuity`). */
    fun asMarkerProbe(): ContentMarkerProbe =
        ContentMarkerProbe { scope, bindingId ->
            val gen = synchronized(lock) { active[bindingId] } ?: throw ContentStoreUnavailableException("Binding not attached")
            withConnection(bindingId, StoreRole.READER) { db ->
                ContentStoreJournal(db, gen.tuple.target.server.schema)
                    .observeMarker(scope, StoreParticipant(bindingId, gen.generation))
            }
        }

    /** Clean shutdown closes pools across all active and draining generations (`1350:196`). */
    override fun close() {
        shutdown.set(true)
        val toClose =
            synchronized(lock) {
                val all = active.values.toList() + draining.toList()
                active.values.forEach { it.markDisposed() }
                draining.addAll(active.values)
                active.clear()
                all
            }
        toClose.forEach { drainAndClose(it, handoffToProvisional = null) }
        checkoutExecutor.shutdownNow()
    }

    private fun drainAndClose(
        retiring: StoreGeneration,
        handoffToProvisional: UUID?,
    ) {
        try {
            retiring.awaitDrain(drainTimeoutMs)
            retiring.closeNow()
        } finally {
            synchronized(lock) {
                draining.remove(retiring)
                if (handoffToProvisional != null && !shutdown.get()) {
                    provisional.add(handoffToProvisional)
                }
            }
        }
    }

    private fun borrowBounded(
        gen: StoreGeneration,
        slot: RolePool,
        deadlineMs: Long,
    ): Connection {
        val handoff = CheckoutHandoff(gen, slot)
        val worker =
            try {
                checkoutExecutor.submit { handoff.runCheckout(checkout) }
            } catch (rejected: RejectedExecutionException) {
                throw ContentStoreUnavailableException("Instance pools are shutting down", rejected)
            }
        val failure =
            try {
                handoff.await(deadlineMs)?.let { return it }
                classifyFailure(gen, slot, TimeoutException("Checkout deadline elapsed"), timedOut = true)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                classifyFailure(gen, slot, interrupted, timedOut = true)
            } catch (failed: CheckoutFailedException) {
                unwrapCheckoutFailure(gen, slot, failed.reason)
            }
        worker.cancel(true)
        throw failure
    }

    private fun unwrapCheckoutFailure(
        gen: StoreGeneration,
        slot: RolePool,
        cause: Throwable,
    ): Throwable =
        if (cause is ContentStoreUnavailableException || cause is ContentStoreBusyException) {
            cause
        } else {
            classifyFailure(gen, slot, cause, timedOut = cause is SQLTransientConnectionException)
        }

    private fun classifyFailure(
        gen: StoreGeneration,
        slot: RolePool,
        cause: Throwable,
        timedOut: Boolean,
    ): RuntimeException {
        if (gen.isDisposed() || slot.dataSource.isClosed) {
            return ContentStoreUnavailableException("Content store pool disposed", cause)
        }
        val saturated = slot.activeBorrows() >= slot.maxPoolSize
        return if (saturated && (timedOut || isTimeoutSql(cause))) {
            ContentStoreBusyException(RETRY_AFTER_SECONDS, "Content store pool saturated", cause)
        } else {
            ContentStoreUnavailableException("Content store target unavailable", cause)
        }
    }

    private fun isTimeoutSql(cause: Throwable): Boolean =
        cause is SQLTransientConnectionException ||
            (cause is SQLException && cause.message.orEmpty().contains("timed out", ignoreCase = true))

    private fun createGeneration(
        tuple: BindingTuple,
        generation: Long,
        readerLogin: StoreLogin,
        writerLogin: StoreLogin,
    ): StoreGeneration {
        val reader = buildPool(tuple, generation, StoreRole.READER, READER_MAX_POOL_SIZE, readerLogin)
        var writerCreated = false
        try {
            val writer = buildPool(tuple, generation, StoreRole.WRITER, WRITER_MAX_POOL_SIZE, writerLogin)
            writerCreated = true
            return StoreGeneration(tuple, generation, reader, writer)
        } finally {
            if (!writerCreated) runCatching { reader.dataSource.close() }
        }
    }

    private fun buildPool(
        tuple: BindingTuple,
        generation: Long,
        role: StoreRole,
        maxSize: Int,
        login: StoreLogin,
    ): RolePool {
        val config =
            HikariConfig().apply {
                jdbcUrl = ContentStoreProbe.jdbcUrl(tuple.target.server)
                login.useSecret { user, pass ->
                    username = user
                    password = pass
                }
                minimumIdle = 0
                maximumPoolSize = maxSize
                idleTimeout = idleTimeoutMs
                connectionTimeout = maxOf(MIN_HIKARI_CONNECTION_TIMEOUT_MS, defaultDeadlineMs)
                initializationFailTimeout = -1L
                isAutoCommit = true
                isRegisterMbeans = false
                poolName = "dp-pages-${role.wire}-${tuple.bindingId}-g$generation"
            }
        return RolePool(HikariDataSource(config), maxSize)
    }

    private class RolePool(
        val dataSource: HikariDataSource,
        val maxPoolSize: Int,
    ) {
        private val active = AtomicInteger(0)

        fun recordBorrow() {
            active.incrementAndGet()
        }

        fun releaseBorrow() {
            active.decrementAndGet()
        }

        fun activeBorrows(): Int = active.get()
    }

    private class StoreGeneration(
        val tuple: BindingTuple,
        val generation: Long,
        val reader: RolePool,
        val writer: RolePool,
    ) {
        private val stateLock = Any()
        private var disposed = false

        fun pool(role: StoreRole): RolePool = if (role == StoreRole.READER) reader else writer

        fun markDisposed() = synchronized(stateLock) { disposed = true }

        fun isDisposed(): Boolean = synchronized(stateLock) { disposed }

        /** Counts one borrow unless this generation is disposed, so a drain never misses a connection it must wait for. */
        fun tryRecordBorrow(slot: RolePool): Boolean =
            synchronized(stateLock) {
                if (!disposed) slot.recordBorrow()
                !disposed
            }

        fun awaitDrain(timeoutMs: Long) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while ((reader.activeBorrows() > 0 || writer.activeBorrows() > 0) && System.nanoTime() < deadline) {
                Thread.sleep(DRAIN_POLL_MS)
            }
        }

        fun closeNow() {
            runCatching { reader.dataSource.close() }
            runCatching { writer.dataSource.close() }
        }
    }

    private class CheckoutFailedException(
        val reason: Throwable,
    ) : Exception(reason)

    /**
     * Single-owner transfer of one checked-out connection. Exactly one side owns it: the worker until [runCheckout]
     * delivers under the lock, the caller afterwards. A caller that gave up first leaves the box abandoned, so the
     * worker closes a late connection itself and never counts it as a borrow.
     */
    private class CheckoutHandoff(
        private val gen: StoreGeneration,
        private val slot: RolePool,
    ) {
        private val monitor = ReentrantLock()
        private val settled = monitor.newCondition()
        private var abandoned = false
        private var connection: Connection? = null
        private var failure: Throwable? = null

        fun runCheckout(checkout: (DataSource) -> Connection) {
            val opened =
                try {
                    checkout(slot.dataSource)
                } catch (
                    @Suppress("TooGenericExceptionCaught") cause: Throwable,
                ) {
                    monitor.withLock {
                        failure = cause
                        settled.signalAll()
                    }
                    return
                }
            if (!deliver(opened)) runCatching { opened.close() }
        }

        private fun deliver(opened: Connection): Boolean =
            monitor.withLock {
                if (abandoned) return false
                val counted = gen.tryRecordBorrow(slot)
                if (counted) {
                    connection = opened
                } else {
                    failure = ContentStoreUnavailableException("Content store generation disposed during checkout")
                }
                settled.signalAll()
                counted
            }

        /** The connection, or null once [deadlineMs] elapsed; every exit without a connection abandons the box. */
        fun await(deadlineMs: Long): Connection? =
            monitor.withLock {
                try {
                    var remaining = TimeUnit.MILLISECONDS.toNanos(deadlineMs)
                    while (connection == null && failure == null && remaining > 0) {
                        remaining = settled.awaitNanos(remaining)
                    }
                    failure?.let { throw CheckoutFailedException(it) }
                    connection
                } catch (interrupted: InterruptedException) {
                    // Delivery can win the lock between the interrupt and this wake-up; the caller then owns it.
                    val delivered = connection ?: throw interrupted
                    Thread.currentThread().interrupt()
                    delivered
                } finally {
                    if (connection == null) abandoned = true
                }
            }
    }

    companion object {
        const val DEFAULT_CONNECTION_LIMIT = 24
        const val DEFAULT_DEADLINE_MS = 3000L
        const val DEFAULT_IDLE_TIMEOUT_MS = 300_000L
        const val WRITER_MAX_POOL_SIZE = 2
        const val READER_MAX_POOL_SIZE = 4
        const val GENERATION_CAPACITY = WRITER_MAX_POOL_SIZE + READER_MAX_POOL_SIZE
        const val MIN_HIKARI_CONNECTION_TIMEOUT_MS = 250L
        const val MIN_HIKARI_IDLE_TIMEOUT_MS = 10_000L
        private const val RETRY_AFTER_SECONDS = 1L
        private const val DEFAULT_DRAIN_TIMEOUT_MS = 10_000L
        private const val DRAIN_POLL_MS = 20L
    }
}
