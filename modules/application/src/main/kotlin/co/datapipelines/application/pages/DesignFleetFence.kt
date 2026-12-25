package co.datapipelines.application.pages

import co.datapipelines.typesystem.guard.WriterBusy
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcOperations
import java.sql.SQLException
import java.time.Duration

/**
 * The operator takes the exclusive session lock of the same bigint key during a deployment change.
 * Use the single-bigint key space, disjoint from class-one datasource names. The writer never unlocks
 * manually: PostgreSQL retains the shared transaction lock through completion, even across a failed guard.
 */
class DesignFleetFence(
    private val jdbc: JdbcOperations,
    val seconds: Int,
) {
    val budget: Duration = Duration.ofSeconds(seconds.toLong())

    init {
        require(seconds > 0)
    }

    fun acquire(
        code: String,
        started: Long,
    ) {
        val previous = jdbc.queryForObject("SELECT current_setting('lock_timeout')", String::class.java)
        val millis = remainingMillis(code, started)
        try {
            jdbc.queryForObject(SET_TIMEOUT, String::class.java, "${millis}ms")
            jdbc.queryForList("SELECT pg_advisory_xact_lock_shared(?)::text", KEY)
            jdbc.queryForObject(SET_TIMEOUT, String::class.java, previous)
        } catch (failure: DataAccessException) {
            if ((failure.rootCause as? SQLException)?.sqlState == "55P03") throw WriterBusy.refusal(code, seconds, failure)
            throw failure
        }
    }

    private fun remainingMillis(
        code: String,
        started: Long,
    ): Long {
        val remaining = budget.toNanos() - (System.nanoTime() - started)
        if (remaining <= 0L) throw WriterBusy.refusal(code, seconds)
        return Duration.ofNanos(remaining).toMillis().coerceAtLeast(1L)
    }

    companion object {
        /** ASCII DPPAGES2 in the metadata database. */
        const val KEY = 0x4450504147455332L
        private const val SET_TIMEOUT = "SELECT set_config('lock_timeout', ?, true)"
    }
}
