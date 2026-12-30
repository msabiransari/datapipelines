package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.datasources.pooling.ConnectionPoolManager
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * #1352 (P6 A3) — single-statement certification-register SQL lookups against `public.datasources`
 * and `public.pages_source_certifications`. Kept separate from [DatasourceRepository] to keep each
 * repository class focused and below detekt method-count thresholds.
 */
internal class DatasourceCertificationQueries(
    private val jdbc: NamedParameterJdbcTemplate,
    private val rowMapper: RowMapper<DatasourceRow>,
    private val columnsSql: String,
) {
    fun findCertifiedVisibleByIncarnation(
        name: String,
        workspaceId: UUID,
        expectedIncarnationId: UUID,
        timeoutSeconds: Int? = null,
    ): QualifiedDatasourceRow? {
        val sql =
            """
            SELECT $columnsSql,
                   d.incarnation_id,
                   d.generation,
                   EXISTS (
                       SELECT 1
                         FROM public.pages_source_certifications c
                        WHERE c.incarnation_id = d.incarnation_id
                          AND c.generation = d.generation
                   ) AS is_certified
              FROM datasources d
              LEFT JOIN workspaces w ON w.id = d.owner_workspace_id
             WHERE d.name = ?
               AND d.is_deleted = FALSE
               AND EXISTS (
                   SELECT 1
                     FROM datasource_workspaces g
                    WHERE g.datasource_name = d.name
                      AND g.workspace_id = ?
               )
               AND d.incarnation_id = ?
            """.trimIndent()
        return jdbc.jdbcOperations.execute(
            ConnectionCallback { conn ->
                conn.prepareStatement(sql).use { ps ->
                    if (timeoutSeconds != null && timeoutSeconds > 0) ps.queryTimeout = timeoutSeconds
                    ps.setString(PARAM_NAME, name)
                    ps.setObject(PARAM_WORKSPACE, workspaceId)
                    ps.setObject(PARAM_INCARNATION, expectedIncarnationId)
                    ps.executeQuery().use { rs ->
                        if (!rs.next()) {
                            null
                        } else {
                            QualifiedDatasourceRow(
                                row = rowMapper.mapRow(rs, 0),
                                incarnationId = rs.getObject("incarnation_id", UUID::class.java),
                                generation = rs.getLong("generation"),
                                certified = rs.getBoolean("is_certified"),
                            )
                        }
                    }
                }
            },
        )
    }

    fun findLiveCertificationsVisible(
        workspaceId: UUID,
        names: Collection<String>,
        timeoutSeconds: Int? = null,
    ): List<LiveCertificationRow> {
        val distinctNames = names.distinct()
        if (distinctNames.isEmpty()) return emptyList()
        return jdbc.jdbcOperations.execute(
            ConnectionCallback { conn ->
                queryLiveCertificationsOnConnection(conn, workspaceId, distinctNames, timeoutSeconds, null)
            },
        )
    }

    /**
     * Runs [findLiveCertificationsVisible] under a sub-second monotonic [deadlineNanos], bounding BOTH
     * metadata connection checkout and SQL execution (PostgreSQL `SET LOCAL statement_timeout` + `Statement.cancel()`).
     * Reports whether an actual metadata statement was attempted so the caller preserves `CertificationEventTracker`
     * when the deadline expired before observing the register (#1352-r2.4).
     */
    internal fun findLiveCertificationsVisibleBounded(
        workspaceId: UUID,
        names: Collection<String>,
        deadlineNanos: Long,
        nanoClock: () -> Long,
    ): BoundedBatchQueryResult {
        val distinctNames = names.distinct()
        if (distinctNames.isEmpty()) return BoundedBatchQueryResult.Rows(emptyList())
        if (deadlineNanos - nanoClock() <= 0L) return BoundedBatchQueryResult.TimedOut(statementAttempted = false)

        val state = AtomicReference<MetaCheckoutState>(MetaCheckoutState.Pending)
        val activeStmt = AtomicReference<PreparedStatement?>(null)
        val attempted = AtomicBoolean(false)
        val outcome = AtomicReference<BoundedBatchQueryResult?>(null)
        val done = CountDownLatch(1)

        val worker =
            metaExecutor.submit {
                runBoundedBatchWorker(workspaceId, distinctNames, deadlineNanos, nanoClock, state, activeStmt, attempted, outcome, done)
            }
        return awaitBoundedBatch(deadlineNanos, nanoClock, state, activeStmt, attempted, outcome, done, worker)
    }

    @Suppress("LongParameterList", "TooGenericExceptionCaught")
    private fun runBoundedBatchWorker(
        workspaceId: UUID,
        distinctNames: List<String>,
        deadlineNanos: Long,
        nanoClock: () -> Long,
        state: AtomicReference<MetaCheckoutState>,
        activeStmt: AtomicReference<PreparedStatement?>,
        attempted: AtomicBoolean,
        outcome: AtomicReference<BoundedBatchQueryResult?>,
        done: CountDownLatch,
    ) {
        try {
            if (state.get() !== MetaCheckoutState.Pending || deadlineNanos - nanoClock() <= 0L) {
                state.compareAndSet(MetaCheckoutState.Pending, MetaCheckoutState.Abandoned)
                return
            }
            val dataSource = (jdbc.jdbcOperations as? JdbcTemplate)?.dataSource
            val rows =
                if (dataSource != null) {
                    executeWithDirectDataSource(
                        dataSource,
                        workspaceId,
                        distinctNames,
                        deadlineNanos,
                        nanoClock,
                        state,
                        activeStmt,
                        attempted,
                    )
                } else {
                    jdbc.jdbcOperations.execute(
                        ConnectionCallback { conn ->
                            executeOnAcquiredMetadataConn(
                                conn,
                                workspaceId,
                                distinctNames,
                                deadlineNanos,
                                nanoClock,
                                state,
                                activeStmt,
                                attempted,
                            )
                        },
                    )
                }
            if (rows != null) {
                outcome.compareAndSet(null, BoundedBatchQueryResult.Rows(rows))
            }
        } catch (t: Throwable) {
            outcome.compareAndSet(null, BoundedBatchQueryResult.Failed(t, statementAttempted = attempted.get()))
        } finally {
            done.countDown()
        }
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun executeWithDirectDataSource(
        dataSource: javax.sql.DataSource,
        workspaceId: UUID,
        distinctNames: List<String>,
        deadlineNanos: Long,
        nanoClock: () -> Long,
        state: AtomicReference<MetaCheckoutState>,
        activeStmt: AtomicReference<PreparedStatement?>,
        attempted: AtomicBoolean,
    ): List<LiveCertificationRow>? {
        val conn = dataSource.connection
        return try {
            executeOnAcquiredMetadataConn(conn, workspaceId, distinctNames, deadlineNanos, nanoClock, state, activeStmt, attempted)
        } finally {
            runCatching { conn.close() }
        }
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun executeOnAcquiredMetadataConn(
        conn: Connection,
        workspaceId: UUID,
        distinctNames: List<String>,
        deadlineNanos: Long,
        nanoClock: () -> Long,
        state: AtomicReference<MetaCheckoutState>,
        activeStmt: AtomicReference<PreparedStatement?>,
        attempted: AtomicBoolean,
    ): List<LiveCertificationRow>? {
        if (!state.compareAndSet(MetaCheckoutState.Pending, MetaCheckoutState.Active)) {
            return null
        }
        val remainingNanos = deadlineNanos - nanoClock()
        if (remainingNanos <= 0L) return null
        val timeoutMs = (remainingNanos / NANOS_PER_MS).coerceAtLeast(1L)
        val timeoutSecs = ((remainingNanos + NANOS_PER_SECOND - 1L) / NANOS_PER_SECOND).coerceAtLeast(1L).toInt()
        val isPostgres =
            runCatching { conn.metaData?.databaseProductName?.contains("PostgreSQL", ignoreCase = true) == true }.getOrDefault(false)
        if (!isPostgres) {
            attempted.set(true)
            return queryLiveCertificationsOnConnection(conn, workspaceId, distinctNames, timeoutSecs, activeStmt)
        }
        val prevAutoCommit = conn.autoCommit
        if (prevAutoCommit) conn.autoCommit = false
        return try {
            conn.createStatement().use { st -> st.execute("SET LOCAL statement_timeout = $timeoutMs") }
            if (deadlineNanos - nanoClock() <= 0L) return null
            attempted.set(true)
            queryLiveCertificationsOnConnection(conn, workspaceId, distinctNames, timeoutSecs, activeStmt)
        } finally {
            runCatching { conn.rollback() }
            if (prevAutoCommit) runCatching { conn.autoCommit = true }
        }
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun awaitBoundedBatch(
        deadlineNanos: Long,
        nanoClock: () -> Long,
        state: AtomicReference<MetaCheckoutState>,
        activeStmt: AtomicReference<PreparedStatement?>,
        attempted: AtomicBoolean,
        outcome: AtomicReference<BoundedBatchQueryResult?>,
        done: CountDownLatch,
        worker: java.util.concurrent.Future<*>,
    ): BoundedBatchQueryResult {
        while (true) {
            outcome.get()?.let { return it }
            val remainingNanos = deadlineNanos - nanoClock()
            if (remainingNanos <= 0L) {
                state.compareAndSet(MetaCheckoutState.Pending, MetaCheckoutState.Abandoned)
                activeStmt.get()?.let { runCatching { it.cancel() } }
                worker.cancel(true)
                return BoundedBatchQueryResult.TimedOut(statementAttempted = attempted.get())
            }
            val sliceNanos = minOf(remainingNanos, TimeUnit.MILLISECONDS.toNanos(POLL_SLICE_MS))
            try {
                if (done.await(sliceNanos, TimeUnit.NANOSECONDS)) {
                    return outcome.get() ?: BoundedBatchQueryResult.TimedOut(statementAttempted = attempted.get())
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                state.compareAndSet(MetaCheckoutState.Pending, MetaCheckoutState.Abandoned)
                activeStmt.get()?.let { runCatching { it.cancel() } }
                worker.cancel(true)
                return BoundedBatchQueryResult.TimedOut(statementAttempted = attempted.get())
            }
        }
    }

    private fun queryLiveCertificationsOnConnection(
        conn: Connection,
        workspaceId: UUID,
        distinctNames: List<String>,
        timeoutSeconds: Int?,
        activeStmt: AtomicReference<PreparedStatement?>?,
    ): List<LiveCertificationRow> {
        val sql =
            """
            SELECT d.name,
                   d.incarnation_id,
                   d.generation,
                   EXISTS (
                       SELECT 1
                         FROM public.pages_source_certifications c
                        WHERE c.incarnation_id = d.incarnation_id
                          AND c.generation = d.generation
                   ) AS is_certified
              FROM datasources d
             WHERE d.name = ANY(?)
               AND d.is_deleted = FALSE
               AND EXISTS (
                   SELECT 1
                     FROM datasource_workspaces g
                    WHERE g.datasource_name = d.name
                      AND g.workspace_id = ?
               )
            """.trimIndent()
        return conn.prepareStatement(sql).use { ps ->
            activeStmt?.set(ps)
            try {
                if (timeoutSeconds != null && timeoutSeconds > 0) ps.queryTimeout = timeoutSeconds
                executeLiveCertificationQuery(conn, ps, workspaceId, distinctNames)
            } finally {
                activeStmt?.set(null)
            }
        }
    }

    private fun executeLiveCertificationQuery(
        conn: Connection,
        ps: PreparedStatement,
        workspaceId: UUID,
        distinctNames: List<String>,
    ): List<LiveCertificationRow> {
        val array = conn.createArrayOf("text", distinctNames.toTypedArray())
        try {
            ps.setArray(PARAM_NAME, array)
            ps.setObject(PARAM_WORKSPACE, workspaceId)
            return ps.executeQuery().use { readLiveCertificationRows(it) }
        } finally {
            runCatching { array.free() }
        }
    }

    private fun readLiveCertificationRows(rs: java.sql.ResultSet): List<LiveCertificationRow> {
        val rows = mutableListOf<LiveCertificationRow>()
        while (rs.next()) {
            rows +=
                LiveCertificationRow(
                    name = rs.getString("name"),
                    incarnationId = rs.getObject("incarnation_id", UUID::class.java),
                    generation = rs.getLong("generation"),
                    certified = rs.getBoolean("is_certified"),
                )
        }
        return rows
    }

    private sealed interface MetaCheckoutState {
        data object Pending : MetaCheckoutState

        data object Active : MetaCheckoutState

        data object Abandoned : MetaCheckoutState
    }

    internal sealed interface BoundedBatchQueryResult {
        data class Rows(
            val rows: List<LiveCertificationRow>,
        ) : BoundedBatchQueryResult

        data class TimedOut(
            val statementAttempted: Boolean,
        ) : BoundedBatchQueryResult

        data class Failed(
            val cause: Throwable,
            val statementAttempted: Boolean,
        ) : BoundedBatchQueryResult
    }

    private companion object {
        const val PARAM_NAME = 1
        const val PARAM_WORKSPACE = 2
        const val PARAM_INCARNATION = 3
        const val POLL_SLICE_MS = 10L
        const val NANOS_PER_MS = 1_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000L
        val metaThreadCounter = AtomicInteger(0)
        val metaExecutor: ExecutorService =
            Executors.newCachedThreadPool { task ->
                Thread(task, "dp-pages-meta-cert-${metaThreadCounter.incrementAndGet()}").apply { isDaemon = true }
            }
    }
}

/**
 * #1352 (P6 A3, #1022) — certified pool resolution, bounded connection lease acquisition, and
 * scoped batch certification lookup delegated by [DefaultDatasourceRegistry].
 */
internal class CertifiedDatasourceLeaseCoordinator(
    private val queries: DatasourceCertificationQueries,
    private val poolManager: ConnectionPoolManager,
    private val certificationEvents: CertificationEventTracker,
    private val buildPool: (QualifiedDatasourceRow) -> ConnectionPool,
    private val onPoolRebuild: (String) -> Unit,
) {
    private val log = LoggerFactory.getLogger(CertifiedDatasourceLeaseCoordinator::class.java)

    @Suppress("TooGenericExceptionCaught")
    fun resolveCertifiedPool(
        name: String,
        workspaceId: UUID,
        expectedIncarnationId: UUID,
        metadataTimeoutSeconds: Int?,
        beforeColdBuild: () -> Boolean = { true },
    ): CertifiedPoolOutcome {
        val qualified =
            try {
                queries.findCertifiedVisibleByIncarnation(name, workspaceId, expectedIncarnationId, metadataTimeoutSeconds)
            } catch (e: RuntimeException) {
                log.debug("Certified source lookup failed for '{}': {}", sanitizeLogicalName(name), e.javaClass.simpleName)
                certificationEvents.recordUnreadable(name)
                return CertifiedPoolOutcome.AuthorityUnavailable
            }
        if (qualified == null) {
            certificationEvents.recordReadable()
            return CertifiedPoolOutcome.AuthorityLost(AuthorityLossReason.STALE_OR_MISSING_SOURCE)
        }
        if (!qualified.certified) {
            certificationEvents.recordMissing(name, qualified.incarnationId, qualified.generation)
            return CertifiedPoolOutcome.AuthorityLost(AuthorityLossReason.CERTIFICATION_MISSING)
        }
        certificationEvents.recordCertified(qualified.incarnationId, qualified.generation)
        val built =
            poolManager.poolForIdentity(name, qualified.incarnationId, qualified.generation) {
                if (!beforeColdBuild()) throw AdmissionLostBeforeBuild()
                buildPool(qualified)
            }
        if (built.retiredSuperseded) {
            onPoolRebuild(name)
        }
        return CertifiedPoolOutcome.Admitted(qualified.row.toDatasource(), built.pool, qualified.incarnationId, qualified.generation)
    }

    @Suppress("LongParameterList")
    fun acquireCertifiedConnection(
        name: String,
        workspaceId: UUID,
        expectedIncarnationId: UUID,
        deadlineNanos: Long,
        admitted: () -> Boolean,
        cancelled: () -> Boolean,
        nanoClock: () -> Long,
    ): CertifiedLeaseOutcome {
        repeat(MAX_RETIREMENT_RETRIES) {
            val attempt =
                attemptSingleLease(
                    name = name,
                    workspaceId = workspaceId,
                    expectedIncarnationId = expectedIncarnationId,
                    deadlineNanos = deadlineNanos,
                    admitted = admitted,
                    cancelled = cancelled,
                    nanoClock = nanoClock,
                )
            if (attempt != null) return attempt
        }
        return CertifiedLeaseOutcome.DeadlineExpired
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun attemptSingleLease(
        name: String,
        workspaceId: UUID,
        expectedIncarnationId: UUID,
        deadlineNanos: Long,
        admitted: () -> Boolean,
        cancelled: () -> Boolean,
        nanoClock: () -> Long,
    ): CertifiedLeaseOutcome? {
        preLeaseTermination(deadlineNanos, admitted, cancelled, nanoClock)?.let { return it }
        val timeoutSec = ceilSeconds(deadlineNanos - nanoClock())
        val resolved =
            when (
                val resolvedOutcome =
                    resolveForLease(name, workspaceId, expectedIncarnationId, timeoutSec, deadlineNanos, admitted, cancelled, nanoClock)
            ) {
                is LeaseResolution.Ready -> resolvedOutcome.admitted
                is LeaseResolution.Terminal -> return resolvedOutcome.outcome
            }
        preLeaseTermination(deadlineNanos, admitted, cancelled, nanoClock)?.let { return it }
        if (resolved.pool.isRetired) return null
        val leased =
            CertifiedConnectionAcquisition.acquire(
                datasource = resolved.datasource,
                pool = resolved.pool,
                incarnationId = resolved.incarnationId,
                generation = resolved.generation,
                deadlineNanos = deadlineNanos,
                cancelled = cancelled,
                nanoClock = nanoClock,
                admitted = admitted,
            )
        return if (shouldRetryRetiredLease(leased, resolved.pool)) null else leased
    }

    @Suppress("LongParameterList", "TooGenericExceptionCaught")
    private fun resolveForLease(
        name: String,
        workspaceId: UUID,
        expectedIncarnationId: UUID,
        timeoutSec: Int,
        deadlineNanos: Long,
        admitted: () -> Boolean,
        cancelled: () -> Boolean,
        nanoClock: () -> Long,
    ): LeaseResolution =
        try {
            when (
                val outcome =
                    resolveCertifiedPool(name, workspaceId, expectedIncarnationId, timeoutSec) {
                        !cancelled() && deadlineNanos - nanoClock() > 0L && admitted()
                    }
            ) {
                is CertifiedPoolOutcome.Admitted -> LeaseResolution.Ready(outcome)
                is CertifiedPoolOutcome.AuthorityLost -> LeaseResolution.Terminal(CertifiedLeaseOutcome.AuthorityLost(outcome.reason))
                CertifiedPoolOutcome.AuthorityUnavailable -> LeaseResolution.Terminal(CertifiedLeaseOutcome.AuthorityUnavailable)
            }
        } catch (_: AdmissionLostBeforeBuild) {
            LeaseResolution.Terminal(
                preLeaseTermination(deadlineNanos, admitted, cancelled, nanoClock) ?: CertifiedLeaseOutcome.AdmissionLost,
            )
        } catch (e: Exception) {
            val terminal =
                preLeaseTermination(deadlineNanos, admitted, cancelled, nanoClock)
                    ?: CertifiedLeaseOutcome.BindingLocalTemporary(e)
            LeaseResolution.Terminal(terminal)
        }

    private fun preLeaseTermination(
        deadlineNanos: Long,
        admitted: () -> Boolean,
        cancelled: () -> Boolean,
        nanoClock: () -> Long,
    ): CertifiedLeaseOutcome? =
        when {
            deadlineNanos - nanoClock() <= 0L -> CertifiedLeaseOutcome.DeadlineExpired
            !admitted() -> CertifiedLeaseOutcome.AdmissionLost
            cancelled() -> CertifiedLeaseOutcome.Cancelled
            else -> null
        }

    private fun shouldRetryRetiredLease(
        leased: CertifiedLeaseOutcome,
        pool: ConnectionPool,
    ): Boolean =
        leased is CertifiedLeaseOutcome.BindingLocalTemporary &&
            (pool.isRetired || CertifiedConnectionAcquisition.isClosedPoolError(leased.cause))

    @Suppress("TooGenericExceptionCaught")
    fun checkCertifiedSources(
        workspaceId: UUID,
        sources: Collection<ExpectedDatasourceIncarnation>,
        timeoutSeconds: Int?,
    ): ScopedCertificationBatchResult {
        val distinct = sources.distinct()
        if (distinct.isEmpty()) return ScopedCertificationBatchResult.Resolved(emptyMap())
        val liveRows =
            try {
                queries.findLiveCertificationsVisible(workspaceId, distinct.map { it.name }, timeoutSeconds)
            } catch (e: RuntimeException) {
                log.debug("Scoped certification batch lookup failed: {}", e.javaClass.simpleName)
                val label = distinct.minByOrNull { it.name }?.name ?: "register"
                certificationEvents.recordUnreadable(label)
                return ScopedCertificationBatchResult.RegisterUnavailable
            }
        return summarizeBatchRows(distinct, liveRows)
    }

    /**
     * Sub-second monotonic deadline-bounded scoped batch lookup (#1352-r2.4).
     * Never records `datasource.certification_unreadable` when the deadline expired before any statement
     * observed the register (preserving existing `missing` and `unreadable` deduplication state).
     */
    @Suppress("ReturnCount")
    fun checkCertifiedSourcesWithDeadline(
        workspaceId: UUID,
        sources: Collection<ExpectedDatasourceIncarnation>,
        deadlineNanos: Long,
        nanoClock: () -> Long,
    ): ScopedCertificationBatchResult {
        val distinct = sources.distinct()
        if (distinct.isEmpty()) return ScopedCertificationBatchResult.Resolved(emptyMap())
        if (deadlineNanos - nanoClock() <= 0L) return ScopedCertificationBatchResult.RegisterUnavailable
        val label = distinct.minByOrNull { it.name }?.name ?: "register"
        return when (
            val queryRes =
                queries.findLiveCertificationsVisibleBounded(workspaceId, distinct.map { it.name }, deadlineNanos, nanoClock)
        ) {
            is DatasourceCertificationQueries.BoundedBatchQueryResult.Rows -> {
                if (deadlineNanos - nanoClock() <= 0L) {
                    ScopedCertificationBatchResult.RegisterUnavailable
                } else {
                    summarizeBatchRows(distinct, queryRes.rows)
                }
            }

            is DatasourceCertificationQueries.BoundedBatchQueryResult.TimedOut -> {
                if (queryRes.statementAttempted) {
                    certificationEvents.recordUnreadable(label)
                }
                ScopedCertificationBatchResult.RegisterUnavailable
            }

            is DatasourceCertificationQueries.BoundedBatchQueryResult.Failed -> {
                log.debug("Scoped certification batch lookup failed: {}", queryRes.cause.javaClass.simpleName)
                if (queryRes.statementAttempted) {
                    certificationEvents.recordUnreadable(label)
                }
                ScopedCertificationBatchResult.RegisterUnavailable
            }
        }
    }

    private fun summarizeBatchRows(
        distinct: List<ExpectedDatasourceIncarnation>,
        liveRows: List<LiveCertificationRow>,
    ): ScopedCertificationBatchResult.Resolved {
        certificationEvents.recordReadable()
        val byName = liveRows.associateBy { it.name }
        val result = linkedMapOf<ExpectedDatasourceIncarnation, ScopedCertificationStatus>()
        for (expected in distinct) {
            val row = byName[expected.name]
            result[expected] =
                when {
                    row == null || row.incarnationId != expected.incarnationId -> {
                        ScopedCertificationStatus.SOURCE_STALE
                    }

                    row.certified -> {
                        certificationEvents.recordCertified(row.incarnationId, row.generation)
                        ScopedCertificationStatus.CERTIFIED
                    }

                    else -> {
                        certificationEvents.recordMissing(expected.name, row.incarnationId, row.generation)
                        ScopedCertificationStatus.CERTIFICATION_MISSING
                    }
                }
        }
        return ScopedCertificationBatchResult.Resolved(result)
    }

    private fun ceilSeconds(nanos: Long): Int = ((nanos + NANOS_PER_SECOND - 1L) / NANOS_PER_SECOND).coerceAtLeast(1L).toInt()

    private sealed interface LeaseResolution {
        data class Ready(
            val admitted: CertifiedPoolOutcome.Admitted,
        ) : LeaseResolution

        data class Terminal(
            val outcome: CertifiedLeaseOutcome,
        ) : LeaseResolution
    }

    private class AdmissionLostBeforeBuild : RuntimeException("admission lost before cold pool build", null, false, false)

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val MAX_RETIREMENT_RETRIES = 4
    }
}
