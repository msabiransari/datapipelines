package co.datapipelines.web.config

import co.datapipelines.application.datasources.LakeTableRepository
import co.datapipelines.application.datasources.ManagedLakeTableRepository
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.datasources.pooling.ProjectionRepairReadResult
import co.datapipelines.datasources.pooling.ProjectionRepairSnapshot
import co.datapipelines.datasources.pooling.ProjectionRepairSnapshotProvider
import co.datapipelines.executor.BoundedJdbc
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared bounded metadata snapshot reader for projection-repair comparison (#1022, A4).
 *
 * One lifecycle-owned daemon worker (`dp-projection-repair-compare`) serves both the local
 * `LakeAppendConfiguration` callback and the peer `DatasourceInvalidationListener`:
 *
 * - **Direct handoff without queueing:** an [AtomicBoolean] slot admits at most one comparison
 *   read at a time. When the worker is already occupied (including by a late abandoned cleanup),
 *   new callers receive immediate mandatory fallback without queueing or waiting.
 * - **Total monotonic caller wait:** callers wait at most [waitBudget] (shipped: 1 monotonic
 *   second, covering connection acquisition and all three reads). On expiry the task is marked
 *   abandoned and the caller returns immediately without waiting for driver cancel/cleanup.
 * - **Consistent read-only snapshot:** the worker executes three reads (datasource row, registered
 *   lake tables, authoritative managed catalog/lifecycle) inside one read-only `REPEATABLE READ`
 *   transaction over dedicated repositories bound with `BoundedJdbc.bounded(..., 1, ...)` (1 s
 *   statement timeout, 6 s socket read bound), checking abandonment between statements.
 * - **Data-only worker:** the worker only returns [ProjectionRepairReadResult] and never touches
 *   the pool map; late results are discarded and JDBC resources release when the transaction ends.
 */
class ProjectionRepairSnapshotReader internal constructor(
    private val readSnapshot: (datasourceName: String, abandoned: AtomicBoolean) -> ProjectionRepairSnapshot?,
    private val waitBudget: Duration = Duration.ofSeconds(COMPARISON_CALLER_WAIT_SECONDS),
) : ProjectionRepairSnapshotProvider,
    AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private val activeAbandoned = AtomicReference<AtomicBoolean?>()
    private val worker =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, WORKER_THREAD_NAME).apply { isDaemon = true }
        }

    /** Whether the worker slot is currently occupied by an active or abandoned read. */
    internal val isBusy: Boolean get() = busy.get()

    /** Whether [close] has shut down the lifecycle-owned worker. */
    internal val isClosed: Boolean get() = closed.get()

    @Suppress("ReturnCount")
    override fun read(datasourceName: String): ProjectionRepairReadResult {
        if (closed.get()) return ProjectionRepairReadResult.Failed("closed")
        if (!busy.compareAndSet(false, true)) return ProjectionRepairReadResult.Failed("occupied")

        val deadlineNanos = System.nanoTime() + waitBudget.toNanos()
        val abandoned = AtomicBoolean(false)
        val future = CompletableFuture<ProjectionRepairReadResult>()
        activeAbandoned.set(abandoned)

        if (!submit(datasourceName, abandoned, future)) {
            activeAbandoned.compareAndSet(abandoned, null)
            busy.set(false)
            return ProjectionRepairReadResult.Failed("closed")
        }

        return awaitResult(future, abandoned, deadlineNanos)
    }

    private fun submit(
        datasourceName: String,
        abandoned: AtomicBoolean,
        future: CompletableFuture<ProjectionRepairReadResult>,
    ): Boolean =
        try {
            worker.execute { runOnWorker(datasourceName, abandoned, future) }
            true
        } catch (
            @Suppress("SwallowedException") e: RejectedExecutionException,
        ) {
            false
        }

    @Suppress("TooGenericExceptionCaught")
    private fun runOnWorker(
        datasourceName: String,
        abandoned: AtomicBoolean,
        future: CompletableFuture<ProjectionRepairReadResult>,
    ) {
        try {
            val outcome =
                if (abandoned.get() || closed.get()) {
                    ProjectionRepairReadResult.Failed("abandoned")
                } else {
                    val snapshot = readSnapshot(datasourceName, abandoned)
                    if (snapshot != null && !abandoned.get() && !closed.get()) {
                        ProjectionRepairReadResult.Available(snapshot)
                    } else {
                        ProjectionRepairReadResult.Failed("abandoned")
                    }
                }
            if (!abandoned.get() && !closed.get()) {
                future.complete(outcome)
            }
        } catch (e: RuntimeException) {
            if (!abandoned.get() && !closed.get()) {
                future.complete(ProjectionRepairReadResult.Failed(e.javaClass.simpleName))
            }
        } finally {
            activeAbandoned.compareAndSet(abandoned, null)
            busy.set(false)
        }
    }

    private fun awaitResult(
        future: CompletableFuture<ProjectionRepairReadResult>,
        abandoned: AtomicBoolean,
        deadlineNanos: Long,
    ): ProjectionRepairReadResult {
        val remainingNanos = (deadlineNanos - System.nanoTime()).coerceAtLeast(0L)
        return try {
            future.get(remainingNanos, TimeUnit.NANOSECONDS)
        } catch (
            @Suppress("SwallowedException") e: TimeoutException,
        ) {
            abandoned.set(true)
            ProjectionRepairReadResult.Failed("timeout")
        } catch (
            @Suppress("SwallowedException") e: InterruptedException,
        ) {
            abandoned.set(true)
            Thread.currentThread().interrupt()
            ProjectionRepairReadResult.Failed("interrupted")
        } catch (
            @Suppress("SwallowedException") e: ExecutionException,
        ) {
            abandoned.set(true)
            ProjectionRepairReadResult.Failed("error")
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeAbandoned.get()?.set(true)
        worker.shutdownNow()
    }

    companion object {
        /** Enforced statement timeout (seconds) on the dedicated comparison template (socket = +5 s = 6 s). */
        const val COMPARISON_STATEMENT_TIMEOUT_SECONDS = 1

        /** Enforced total monotonic caller wait (seconds), pinned by docs/lake.md §8 and SettlementOverrunDerivationTest. */
        const val COMPARISON_CALLER_WAIT_SECONDS = 1L

        const val WORKER_THREAD_NAME = "dp-projection-repair-compare"

        /**
         * Production reader over dedicated read-only repositories on the metadata DataSource,
         * executing all three reads under one read-only `REPEATABLE READ` snapshot with a 1 s
         * statement bound (6 s socket bound) and preserving [lakeEnabled].
         */
        fun overMetadata(
            jdbc: NamedParameterJdbcTemplate,
            lakeEnabled: Boolean,
            waitBudget: Duration = Duration.ofSeconds(COMPARISON_CALLER_WAIT_SECONDS),
        ): ProjectionRepairSnapshotReader {
            val dataSource =
                requireNotNull(jdbc.jdbcTemplate.dataSource) {
                    "ProjectionRepairSnapshotReader requires a DataSource-backed NamedParameterJdbcTemplate"
                }
            val bounded =
                BoundedJdbc.bounded(
                    jdbc,
                    COMPARISON_STATEMENT_TIMEOUT_SECONDS,
                    "PROJECTION_REPAIR_COMPARISON_TIMEOUT_SECONDS",
                )
            val datasources = DatasourceRepository(bounded)
            val lakeTables = LakeConfiguration.projectionCatalog(LakeTableRepository(bounded))
            val managedCatalog = LakeConfiguration.managedLakeCatalogOver(ManagedLakeTableRepository(bounded), enabled = lakeEnabled)
            val tx =
                TransactionTemplate(DataSourceTransactionManager(dataSource)).apply {
                    isReadOnly = true
                    isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
                    propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
                    timeout = COMPARISON_STATEMENT_TIMEOUT_SECONDS
                }
            return ProjectionRepairSnapshotReader(
                readSnapshot = { datasourceName, abandoned ->
                    tx.execute {
                        if (abandoned.get()) return@execute null
                        val row = datasources.findByName(datasourceName)
                        if (abandoned.get()) return@execute null
                        if (row == null) {
                            return@execute ProjectionRepairSnapshot(
                                row = null,
                                registeredTables = emptyList(),
                                managedTables = emptyList(),
                            )
                        }
                        val registered = lakeTables.registeredTables(datasourceName)
                        if (abandoned.get()) return@execute null
                        val managed = managedCatalog.managedTables(datasourceName)
                        if (abandoned.get()) return@execute null
                        ProjectionRepairSnapshot(row = row, registeredTables = registered, managedTables = managed)
                    }
                },
                waitBudget = waitBudget,
            )
        }
    }
}
