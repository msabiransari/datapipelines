package co.datapipelines.executor

import co.datapipelines.pipeline.LakeAppendColumn
import co.datapipelines.pipeline.LakeAppendInput
import co.datapipelines.pipeline.LakeAppendSession
import co.datapipelines.pipeline.LakeOrderKey
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.staging.DuckDbStaging
import co.datapipelines.staging.StagingEngineMemoryLimitException
import co.datapipelines.staging.StagingScratchLimitException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.sql.Statement
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Carries the execution's unwind state into the managed append's detached body. */
internal class ManagedAppendUnwind(
    private val unwinding: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    fun isUnwinding(): Boolean = unwinding()

    fun ensureActive() {
        if (isUnwinding()) throw CancellationException("Managed append execution is unwinding.")
    }

    companion object Key : CoroutineContext.Key<ManagedAppendUnwind>
}

/** The native managed-append leg: materialize once, then validate and write stable, cancellable scans. */
internal object LakeNodeWriteback {
    @Suppress("LongParameterList") // Mirrors the node dispatch boundary; session and staging have separate ownership.
    suspend fun run(
        node: ExecutableNode,
        output: NodeOutput.Datasource,
        bound: SqlBindTranslator.BoundSql,
        ctx: NodeExecutionContext,
        resolved: ResolvedQueryTimeout,
        startedAt: Instant,
        session: LakeAppendSession,
        afterMaterialized: suspend () -> Unit,
    ): NodeResult {
        val table = SqlIdentifiers.quote("dp_append_" + UUID.randomUUID().toString().replace("-", ""))
        val op = ctx.operations.observerFor(node.id)
        op.phase(OperationPhase.WAITING_OUTPUT)
        val columns =
            ctx.staging.withConnection { connection ->
                val original =
                    connection.prepareStatement(bound.sql).use { statement ->
                        statement.queryTimeout = resolved.seconds
                        SqlBindTranslator.bind(statement, bound.bindValues)
                        ctx.handle.withStatement(node.id, statement) {
                            ctx.handle.whileExecuting(node.id, statement) {
                                val metadata = statement.metaData
                                (1..metadata.columnCount).map { index ->
                                    LakeAppendColumn(
                                        metadata.getColumnLabel(index),
                                        metadata.getColumnTypeName(index),
                                        metadata.getPrecision(index),
                                        metadata.getScale(index),
                                    )
                                }
                            }
                        }
                    }
                val materialize = SqlBindTranslator.translate("CREATE TABLE $table AS ${bound.originalSql}", ctx.values)
                BoundStatements.statementFor(connection, materialize).use { statement ->
                    statement.queryTimeout = resolved.seconds
                    ctx.handle.withStatement(node.id, statement) {
                        op.phase(OperationPhase.EXECUTING)
                        ctx.handle.whileExecuting(node.id, statement) { BoundStatements.update(statement, materialize) }
                    }
                }
                original
            }
        // The first lease returned (and checked scratch) before stats acquires another connection.
        afterMaterialized()
        ctx.phases.enter(node.id, NodePhase.WRITEBACK)
        val written = appendMaterialized(node, output, table, columns, ctx, resolved, session, op)
        op.written(written)
        op.committed()
        return NodeResult.of(node.id, written, startedAt)
    }

    @Suppress("LongParameterList")
    private suspend fun appendMaterialized(
        node: ExecutableNode,
        output: NodeOutput.Datasource,
        table: String,
        columns: List<LakeAppendColumn>,
        ctx: NodeExecutionContext,
        resolved: ResolvedQueryTimeout,
        session: LakeAppendSession,
        op: OperationObserver,
    ): Long {
        val context = currentCoroutineContext()
        val job = context.job
        val unwind = context[ManagedAppendUnwind]
        val checkBodyActive = {
            ctx.handle.abortReason?.let { throw ExecutionAbortedException(it) }
            job.ensureActive()
            unwind?.ensureActive()
        }
        checkBodyActive()
        return ctx.staging.withConnection { connection ->
            // One registration for both scans: the ordered one may need several statements in turn (#1306).
            SwitchingStatement(connection, resolved.seconds) {
                ctx.handle.abortReason != null || !job.isActive || unwind?.isUnwinding() == true
            }.use { holder ->
                val checkActive = {
                    checkBodyActive()
                    if (holder.isStopped) throw CancellationException("Managed append was cancelled.")
                }
                ctx.handle.withStatement(node.id, holder) {
                    checkActive()
                    op.phase(OperationPhase.WRITING)
                    val classify = StableInput.engineFailures(ctx.staging)
                    val input =
                        StableInput(holder, table, columns, checkActive, classify, scratchCheck(ctx.staging)) { action ->
                            runBlocking(job) { ctx.handle.whileExecuting(node.id, holder, action) }
                        }
                    holder.withWaiter { session.append(output, input, checkActive) }
                }
            }
        }
    }

    /**
     * The disk bound while the lease is still out (#1306): staging itself measures file, WAL and spill only after the lease
     * returns, and by then publication has committed. Nothing to measure on an engine that is not DuckDB.
     */
    internal fun scratchCheck(staging: Any?): () -> Unit {
        val duck = staging as? DuckDbStaging ?: return {}
        return {
            val measured = duck.diskBytes()
            if (measured > duck.reservationBytes) {
                throw StagingScratchLimitException(duck.executionId, duck.reservationBytes, measured, engineReading = null)
            }
        }
    }

    /**
     * The materialized relation, scanned once per [scan] (#968 D1, D7). [orderBy] is validated before any statement runs
     * and reaches the text only as integers and the contract's own fixed text ([LakeAppendInput.orderByClause]): a
     * string key is compared by code points whatever collation the author's SQL gave the column (round 2 C1). A
     * [SQLException] of the statement or of reading its rows leaves as what [classify] makes of it (staging's own
     * engine-failure classification: a sort that outgrows the scratch reservation becomes
     * `pipeline.staging.scratch_limit_exceeded`; anything unmatched is unchanged); nothing else is caught.
     *
     * One failure is recovered from (#1306): an ordered scan that exhausts the engine's memory limit before it returned a
     * cursor. Nothing was consumed, so [WideOrderedAppendScan] reads the same rows in the same order in bounded batches,
     * once. A failure after the cursor opened is never retried, and neither is one inside that second attempt. [execute]
     * stays the last parameter (a trailing lambda at every call).
     */
    internal class StableInput(
        private val statements: StatementSource,
        private val table: String,
        override val originalColumns: List<LakeAppendColumn>,
        private val checkActive: () -> Unit,
        private val classify: (SQLException) -> Exception,
        private val checkScratch: () -> Unit,
        private val execute: (() -> Unit) -> Unit,
    ) : LakeAppendInput {
        /** One caller-owned [statement] for every scan; it cannot be replaced, so a memory failure is final. */
        constructor(
            statement: Statement,
            table: String,
            originalColumns: List<LakeAppendColumn>,
            checkActive: () -> Unit,
            classify: (SQLException) -> Exception,
            execute: (() -> Unit) -> Unit,
        ) : this(SingleStatement(statement), table, originalColumns, checkActive, classify, {}, execute)

        override fun scan(
            orderBy: List<LakeOrderKey>,
            consume: (ResultSet) -> Unit,
        ) {
            val sql = "SELECT * FROM $table" + LakeAppendInput.orderByClause(orderBy, originalColumns.size)
            var cursorOpened = false
            checkActive()
            try {
                execute {
                    try {
                        val rows = statements.fresh().executeQuery(sql)
                        cursorOpened = true
                        rows.use(consume)
                    } catch (e: SQLException) {
                        throw classify(e)
                    }
                }
            } catch (e: StagingEngineMemoryLimitException) {
                if (cursorOpened || orderBy.isEmpty() || !statements.replaceable) throw e
                LOG.info("event=lake.append.ordered_scan_batched cause=memory_limit engine_reading=\"{}\"", e.engineReading)
                val calls = AppendScanCalls(statements, checkActive, classify, execute)
                WideOrderedAppendScan(calls, table, originalColumns, checkScratch).scan(orderBy, consume)
            }
            checkActive()
        }

        companion object {
            private val LOG = LoggerFactory.getLogger(StableInput::class.java)

            /** Staging's own engine-failure classification when the staging is DuckDB; any other engine's failure is unchanged. */
            fun engineFailures(staging: Any?): (SQLException) -> Exception =
                (staging as? DuckDbStaging)?.let { it::classifyEngineFailure } ?: { it }
        }
    }
}

/** Where an append scan takes its statements from: one live at a time, whichever one that is being what a cancel reaches. */
internal interface StatementSource {
    /** Whether [fresh] answers a new statement; a source that cannot leaves an engine memory failure final. */
    val replaceable: Boolean

    /** The statement to run next. The one before it is closed, and its open result with it. */
    fun fresh(): Statement

    /** Closes the live statement, if any. */
    fun closeActive()

    /** A statement of its own for cleanup, out of reach of any cancel; null once the connection is closed. */
    fun cleanup(): Statement?
}

private class SingleStatement(
    private val statement: Statement,
) : StatementSource {
    override val replaceable = false

    override fun fresh(): Statement = statement

    override fun closeActive() = Unit

    override fun cleanup(): Statement? = null
}

/**
 * The one statement the cancellation registry sees while an append runs any number of them in turn on [connection]
 * (#1306). Cancel and close reach whichever is live. The timeout is answered from here: the engine closes a statement
 * whose query ran out of memory, and the registry reads the timeout before every driver call.
 *
 * It runs no SQL itself: [fresh] hands out the driver's own statement, every other [Statement] member refuses.
 */
internal class SwitchingStatement(
    private val connection: Connection,
    private val timeoutSeconds: Int,
    private val targetedStop: () -> Boolean = { true },
) : Statement by refusing(),
    StatementSource {
    private val lock = Any()
    private var active: Statement? = null
    private var waiter: Thread? = null

    @Volatile private var stopped = false
    private var wokeWaiter = false

    val isStopped: Boolean get() = stopped

    override val replaceable = true

    /** Arms the current thread to wake on a targeted [cancel], then disarms and clears that wakeup before returning. */
    fun <T> withWaiter(block: () -> T): T {
        val thread = Thread.currentThread()
        synchronized(lock) {
            wokeWaiter = false
            if (!stopped) waiter = thread
        }
        try {
            return block()
        } finally {
            val clearWakeup =
                synchronized(lock) {
                    if (waiter === thread) waiter = null
                    val woke = wokeWaiter
                    wokeWaiter = false
                    woke
                }
            if (clearWakeup) Thread.interrupted()
        }
    }

    override fun fresh(): Statement {
        val previous =
            synchronized(lock) {
                if (stopped) throw CancellationException("Managed append statement holder was cancelled.")
                active.also { active = null }
            }
        previous?.close()
        val created = connection.createStatement().also { it.queryTimeout = timeoutSeconds }
        val stoppedWhileCreating =
            synchronized(lock) {
                if (stopped) {
                    true
                } else {
                    active = created
                    false
                }
            }
        if (stoppedWhileCreating) {
            closeCancelled(created)
            throw CancellationException("Managed append statement holder was cancelled.")
        }
        return created
    }

    override fun closeActive() {
        val closing = synchronized(lock) { active.also { active = null } }
        closing?.close()
    }

    override fun cleanup(): Statement? =
        if (connection.isClosed) {
            null
        } else {
            connection.createStatement().also { it.queryTimeout = maxOf(1, timeoutSeconds) }
        }

    override fun getQueryTimeout(): Int = timeoutSeconds

    override fun cancel() {
        val current =
            synchronized(lock) {
                if (!targetedStop()) return
                stopped = true
                waiter?.let {
                    wokeWaiter = true
                    it.interrupt()
                }
                active
            }
        current?.cancel()
    }

    override fun close() = closeActive()

    override fun isClosed(): Boolean = synchronized(lock) { active }?.isClosed ?: true

    private fun closeCancelled(statement: Statement) {
        try {
            statement.cancel()
        } catch (_: SQLException) {
            // Best-effort cancel of an unused statement closed after a concurrent stop.
        } finally {
            statement.close()
        }
    }

    private companion object {
        fun refusing(): Statement =
            Proxy.newProxyInstance(Statement::class.java.classLoader, arrayOf(Statement::class.java)) { _, method, _ ->
                throw SQLFeatureNotSupportedException("an append's statement holder does not support ${method.name}")
            } as Statement
    }
}
