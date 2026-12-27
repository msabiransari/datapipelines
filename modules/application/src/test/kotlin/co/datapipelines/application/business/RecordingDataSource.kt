package co.datapipelines.application.business

import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

/** One executed statement and the state of the connection it ran on. */
internal data class RecordedStatement(
    val sql: String,
    val connectionId: Int,
    val autoCommit: Boolean,
    val isolation: Int,
    val parameters: List<Any?> = emptyList(),
)

/** The executed statements, without the markers where a transaction ended. */
internal fun List<RecordedStatement>.statementsOnly(): List<RecordedStatement> = filter { it.sql != RecordingDataSource.TRANSACTION_END }

/** How many transactions ended, by commit or rollback, while the statements were recorded. */
internal fun List<RecordedStatement>.transactionEnds(): Int = count { it.sql == RecordingDataSource.TRANSACTION_END }

/** Passes everything through to [target] and remembers which statements were executed while [record] runs. */
internal class RecordingDataSource(
    target: DataSource,
) : DelegatingDataSource(target) {
    private val statements = CopyOnWriteArrayList<RecordedStatement>()

    @Volatile private var recording = false

    /** The statements executed by [block], in order. */
    fun record(block: () -> Unit): List<RecordedStatement> {
        statements.clear()
        recording = true
        try {
            block()
        } finally {
            recording = false
        }
        return statements.toList()
    }

    private val label = ThreadLocal<String?>()

    @Volatile private var labels = false

    /** Runs [block] with every connection its thread takes named [name], so an observer can tell one request from another. */
    fun <T> labelled(
        name: String,
        block: () -> T,
    ): T {
        labels = true
        label.set(name)
        return try {
            block()
        } finally {
            label.remove()
        }
    }

    /** Pooled connections keep their name, so once names are in use every borrower sets its own. */
    private fun named(connection: Connection): Connection {
        if (labels) {
            connection.prepareStatement("SELECT set_config('application_name', ?, false)").use {
                it.setString(1, label.get().orEmpty())
                it.execute()
            }
        }
        return connection
    }

    override fun getConnection(): Connection {
        val connection = named(super.getConnection())
        return proxy(connection, Connection::class.java) { method, args, result ->
            if (result is Statement && method.name in STATEMENT_FACTORIES) {
                watched(connection, result, args?.firstOrNull() as? String)
            } else {
                if (recording && method.name in TRANSACTION_ENDS) {
                    statements +=
                        RecordedStatement(TRANSACTION_END, System.identityHashCode(connection), false, Connection.TRANSACTION_NONE)
                }
                result
            }
        }
    }

    private fun watched(
        connection: Connection,
        statement: Statement,
        prepared: String?,
    ): Any {
        val contract = if (prepared == null) Statement::class.java else PreparedStatement::class.java
        val parameters = sortedMapOf<Int, Any?>()
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(contract)) { _, method, args ->
            if (recording && prepared != null && method.name == "setObject") {
                parameters[args[0] as Int] = args[1]
            } else if (recording && method.name.startsWith("execute")) {
                val sql = (args?.firstOrNull() as? String) ?: prepared.orEmpty()
                statements +=
                    RecordedStatement(
                        sql,
                        System.identityHashCode(connection),
                        connection.autoCommit,
                        connection.transactionIsolation,
                        parameters.values.toList(),
                    )
            }
            call(statement, method, args)
        }
    }

    private fun proxy(
        target: Connection,
        contract: Class<Connection>,
        after: (Method, Array<out Any?>?, Any?) -> Any?,
    ): Connection =
        contract.cast(
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(contract)) { _, method, args ->
                after(method, args, call(target, method, args))
            },
        )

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
        /** The text recorded where a transaction committed or rolled back. */
        const val TRANSACTION_END = "-- transaction end"

        private val STATEMENT_FACTORIES = setOf("createStatement", "prepareStatement", "prepareCall")
        private val TRANSACTION_ENDS = setOf("commit", "rollback")
    }
}
