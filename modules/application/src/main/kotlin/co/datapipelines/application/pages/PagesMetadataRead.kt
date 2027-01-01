package co.datapipelines.application.pages

import co.datapipelines.pages.EditorialSqlDeadlines
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.sql.SQLTimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The checkout, all reads and cleanup share the delivery request's original monotonic deadline. */
internal class PagesMetadataRead(
    private val deadline: Long,
    private val nanoClock: () -> Long,
) {
    fun <T> execute(
        jdbc: JdbcOperations,
        callback: ConnectionCallback<T>,
    ): T? {
        if (deadline == Long.MAX_VALUE) return jdbc.execute(callback)
        remaining()
        val task = FutureTask { jdbc.execute(ConnectionCallback { db -> snapshot(db, callback) }) }
        val worker = Thread.ofVirtual().name("pages-metadata").start(task)
        return try {
            task.get(remaining(), TimeUnit.NANOSECONDS)
        } catch (failure: ExecutionException) {
            throw (failure.cause ?: failure)
        } catch (failure: TimeoutException) {
            throw SQLTimeoutException("Page metadata deadline reached", failure)
        } finally {
            if (!task.isDone) worker.interrupt()
        }
    }

    private fun remaining(): Long {
        val left = deadline - nanoClock()
        if (left <= 0L) throw SQLTimeoutException("Page metadata deadline reached")
        return left
    }

    private fun <T> snapshot(
        db: Connection,
        callback: ConnectionCallback<T>,
    ): T? {
        val previousReadOnly = db.isReadOnly
        check(db.autoCommit) { "Delivery metadata requires its own transaction" }
        try {
            db.isReadOnly = true
            db.autoCommit = false
            EditorialSqlDeadlines.applyTransactionDeadlines(db, (remaining() - 1L) / NANOS_PER_MS + 1L)
            remaining()
            return callback.doInConnection(db).also { remaining() }
        } finally {
            if (!db.autoCommit) {
                db.rollback()
                db.autoCommit = true
            }
            db.isReadOnly = previousReadOnly
        }
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
