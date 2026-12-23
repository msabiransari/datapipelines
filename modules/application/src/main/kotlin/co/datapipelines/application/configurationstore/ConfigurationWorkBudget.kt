package co.datapipelines.application.configurationstore

import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Statement
import java.time.Duration
import java.util.concurrent.Executor
import javax.sql.DataSource

/**
 * One short transaction whose waits all fit one budget. It starts before the connection is asked for, which [dataSource] must
 * give or refuse within it: a running server passes the ones of [ConfigurationConnections]. Before each
 * statement the time still left becomes that statement's limit in PostgreSQL, for its work and for its locks. The connection
 * also gets a read limit [SOCKET_GRACE] longer than the budget, for a server that accepts and never answers.
 */
internal class ConfigurationWorkBudget(
    private val dataSource: DataSource,
    transactions: PlatformTransactionManager,
    isolation: Int = TransactionDefinition.ISOLATION_READ_COMMITTED,
    readOnly: Boolean = false,
    private val nanos: () -> Long = System::nanoTime,
) {
    private val transactions =
        TransactionTemplate(transactions).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
            isolationLevel = isolation
            isReadOnly = readOnly
        }

    fun <T> run(block: (JdbcTemplate) -> T): T {
        val started = nanos()
        val jdbc = BudgetedJdbcTemplate(dataSource) { BUDGET.toNanos() - (nanos() - started) }
        return requireNotNull(transactions.execute { Completed(block(jdbc)) }).result
    }

    private data class Completed<T>(
        val result: T,
    )

    private class BudgetedJdbcTemplate(
        dataSource: DataSource,
        private val remaining: () -> Long,
    ) : JdbcTemplate(dataSource) {
        override fun applyStatementSettings(stmt: Statement) {
            super.applyStatementSettings(stmt)
            val left = Duration.ofNanos(remaining()).toMillis()
            // To PostgreSQL a limit of 0 means none, so a spent budget ends the transaction instead.
            if (left < 1) throw QueryTimeoutException("configuration_work_budget_spent")
            val connection = stmt.connection
            connection.setNetworkTimeout(DIRECT, SOCKET_LIMIT.toMillis().toInt())
            connection.prepareStatement(LIMITS).use { limits ->
                limits.setString(1, "${left}ms")
                limits.setString(2, "${left}ms")
                limits.executeQuery().close()
            }
        }
    }

    companion object {
        val BUDGET: Duration = Duration.ofSeconds(5)
        val SOCKET_GRACE: Duration = Duration.ofSeconds(5)
        val SOCKET_LIMIT: Duration = BUDGET.plus(SOCKET_GRACE)
        private const val LIMITS = "SELECT set_config('lock_timeout', ?, true), set_config('statement_timeout', ?, true)"
        private val DIRECT = Executor { it.run() }
    }
}
