package co.datapipelines.integration

import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLTransientConnectionException
import java.sql.Statement
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/** An observed JDBC action and the transaction connection it ran on. */
internal data class ContractStatement(
    val sql: String,
    val connectionId: Int,
    val inTransaction: Boolean,
)

/** Counts the statements that read and the statements that write (#1292 benchmark); everything else passes through. */
internal class StatementCountingDataSource(
    target: DataSource,
) : DelegatingDataSource(target) {
    val read = AtomicLong()
    val written = AtomicLong()
    private val recording = ThreadLocal<MutableList<ContractStatement>>()

    @Volatile private var interruptBeforeCommit: ((Connection) -> Boolean)? = null

    /** Roll back one matching scratch transaction at the JDBC commit boundary. */
    fun interruptCommitWhen(match: (Connection) -> Boolean) {
        interruptBeforeCommit = match
    }

    fun record(block: () -> Unit): List<ContractStatement> {
        val statements = mutableListOf<ContractStatement>()
        recording.set(statements)
        try {
            block()
        } finally {
            recording.remove()
        }
        return statements
    }

    fun markBeginReturned() {
        recording.get()?.add(ContractStatement(BEGIN_RETURNED, 0, false))
    }

    fun reset() {
        read.set(0)
        written.set(0)
    }

    override fun getConnection(): Connection {
        val connection = super.getConnection()
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            if (method.name == "commit" && interruptBeforeCommit?.invoke(connection) == true) {
                interruptBeforeCommit = null
                connection.rollback()
                throw SQLTransientConnectionException("scratch transaction interrupted before commit", "08006")
            }
            val result = call(connection, method, args)
            if (method.name == "commit" || method.name == "rollback") observe(connection, TRANSACTION_END)
            if (result is Statement && method.name in FACTORIES) counted(connection, result, args?.firstOrNull() as? String) else result
        } as Connection
    }

    private fun counted(
        connection: Connection,
        statement: Statement,
        prepared: String?,
    ): Any {
        val contract = if (prepared == null) Statement::class.java else PreparedStatement::class.java
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(contract)) { _, method, args ->
            if (method.name.startsWith("execute")) {
                val sql = (args?.firstOrNull() as? String) ?: prepared.orEmpty()
                count(sql)
                observe(connection, sql)
            }
            call(statement, method, args)
        }
    }

    private fun observe(
        connection: Connection,
        sql: String,
    ) {
        val statements = recording.get() ?: return
        val normalized = sql.replace(WHITESPACE, " ").trim()
        statements += ContractStatement(normalized, System.identityHashCode(connection), !connection.autoCommit)
    }

    private fun count(sql: String) {
        (if (WRITES.containsMatchIn(sql)) written else read).incrementAndGet()
    }

    private fun call(
        target: Any,
        method: Method,
        args: Array<out Any?>?,
    ): Any? =
        try {
            method.invoke(target, *args.orEmpty())
        } catch (ex: InvocationTargetException) {
            throw ex.targetException
        }

    companion object {
        const val TRANSACTION_END = "-- transaction end"
        const val BEGIN_RETURNED = "-- begin returned"
        private val WHITESPACE = Regex("\\s+")
        val FACTORIES = setOf("createStatement", "prepareStatement")
        val WRITES = Regex("^\\s*(INSERT|UPDATE|DELETE)\\b", RegexOption.IGNORE_CASE)
    }
}
