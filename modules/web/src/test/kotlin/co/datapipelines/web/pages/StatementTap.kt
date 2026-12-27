package co.datapipelines.web.pages

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import javax.sql.DataSource

/** Execution-time observation of one JDBC statement: its SQL, query timeout, socket timeout, and failing SQLState. */
data class ExecutedStatement(
    val sql: String,
    val queryTimeout: Int,
    val networkTimeout: Int,
    val sqlState: String?,
)

/** Records the SQL text and execution-time bounds of every statement sent through its connections without altering them. */
class StatementTap(
    source: DataSource,
) : DelegatingDataSource(source) {
    private val sent = CopyOnWriteArrayList<String>()
    private val executed = CopyOnWriteArrayList<ExecutedStatement>()

    override fun getConnection(): Connection {
        val real = super.getConnection()
        return proxy<Connection>(real) { name, arguments, answer ->
            when {
                name == "prepareStatement" && answer is PreparedStatement -> {
                    val sql = arguments.firstOrNull() as? String
                    sql?.let(sent::add)
                    prepared(answer, sql.orEmpty())
                }

                name.startsWith("prepare") -> {
                    (arguments.firstOrNull() as? String)?.let(sent::add)
                    answer
                }

                name == "createStatement" -> {
                    plain(answer as Statement)
                }

                else -> {
                    answer
                }
            }
        }
    }

    fun clear() {
        sent.clear()
        executed.clear()
    }

    /** The statements since [clear] that name a page or shape row, live or staged. */
    fun designStatements(): List<String> = sent.filter(DESIGN::containsMatchIn)

    /** Every statement executed since [clear], with its execution-time bounds and optional failing SQLState. */
    fun executedStatements(): List<ExecutedStatement> = executed.toList()

    private fun prepared(
        real: PreparedStatement,
        sql: String,
    ): PreparedStatement =
        interceptingProxy { method, passed ->
            if (method.name in EXECUTE_METHODS) {
                recordExecution(real, sql) { invokeTarget(real, method, passed) }
            } else {
                invokeTarget(real, method, passed)
            }
        }

    private fun plain(real: Statement): Statement =
        interceptingProxy { method, passed ->
            val sql = (passed.firstOrNull() as? String)?.also(sent::add)
            if (method.name in EXECUTE_METHODS && sql != null) {
                recordExecution(real, sql) { invokeTarget(real, method, passed) }
            } else {
                invokeTarget(real, method, passed)
            }
        }

    private fun recordExecution(
        statement: Statement,
        sql: String,
        run: () -> Any?,
    ): Any? {
        val beforeQueryTimeout = runCatching { statement.queryTimeout }.getOrDefault(-1)
        val beforeNetworkTimeout = runCatching { statement.connection.networkTimeout }.getOrDefault(-1)
        var sqlState: String? = null
        return try {
            run()
        } catch (failure: SQLException) {
            sqlState = failure.sqlState
            throw failure
        } finally {
            val queryTimeout = runCatching { statement.queryTimeout }.getOrDefault(beforeQueryTimeout)
            val networkTimeout = runCatching { statement.connection.networkTimeout }.getOrDefault(beforeNetworkTimeout)
            executed.add(ExecutedStatement(sql, queryTimeout, networkTimeout, sqlState))
        }
    }

    private fun invokeTarget(
        real: Any,
        method: java.lang.reflect.Method,
        passed: Array<out Any?>,
    ): Any? =
        try {
            method.invoke(real, *passed)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }

    private inline fun <reified T : Any> proxy(
        real: T,
        crossinline seen: (String, Array<out Any?>, Any?) -> Any?,
    ): T {
        val handler =
            InvocationHandler { _, method, arguments ->
                val passed = arguments ?: emptyArray()
                val answer = invokeTarget(real, method, passed)
                seen(method.name, passed, answer)
            }
        return T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), handler))
    }

    private inline fun <reified T : Any> interceptingProxy(
        crossinline around: (java.lang.reflect.Method, Array<out Any?>) -> Any?,
    ): T {
        val handler = InvocationHandler { _, method, arguments -> around(method, arguments ?: emptyArray()) }
        return T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), handler))
    }

    private companion object {
        val DESIGN = Regex("""\b(pages|page_versions|shapes|shape_versions|promotion_staged_version)\b""", RegexOption.IGNORE_CASE)
        val EXECUTE_METHODS = setOf("execute", "executeQuery", "executeUpdate")
    }
}

/**
 * Test-only DataSource wrapper placed beneath [StatementTap] to prove effective-bound checks fail when either
 * `queryTimeout` or `connection.networkTimeout` is cleared on `SELECT ... FOR UPDATE` while scans stay bounded.
 */
internal class ForUpdateTimeoutMutator(
    source: DataSource,
    private val clearQueryTimeout: Boolean = false,
    private val clearNetworkTimeout: Boolean = false,
) : DelegatingDataSource(source) {
    override fun getConnection(): Connection {
        val real = super.getConnection()
        val handler =
            InvocationHandler { _, method, arguments ->
                val passed = arguments ?: emptyArray()
                val answer = invoke(real, method, passed)
                if (method.name == "prepareStatement" && answer is PreparedStatement) {
                    val sql = passed.firstOrNull() as? String
                    if (sql != null && sql.contains("FOR UPDATE")) wrap(answer) else answer
                } else {
                    answer
                }
            }
        return Connection::class.java.cast(
            Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java), handler),
        )
    }

    private fun wrap(real: PreparedStatement): PreparedStatement {
        val handler =
            InvocationHandler { _, method, arguments ->
                val passed = arguments ?: emptyArray()
                if (method.name in EXECUTE_METHODS) {
                    if (clearQueryTimeout) real.queryTimeout = 0
                    if (clearNetworkTimeout) real.connection.setNetworkTimeout(DIRECT, 0)
                }
                invoke(real, method, passed)
            }
        return PreparedStatement::class.java.cast(
            Proxy.newProxyInstance(PreparedStatement::class.java.classLoader, arrayOf(PreparedStatement::class.java), handler),
        )
    }

    private fun invoke(
        target: Any,
        method: java.lang.reflect.Method,
        passed: Array<out Any?>,
    ): Any? =
        try {
            method.invoke(target, *passed)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }

    private companion object {
        val DIRECT = Executor { it.run() }
        val EXECUTE_METHODS = setOf("execute", "executeQuery", "executeUpdate")
    }
}

/** Captures Logback messages emitted by one or more classes for a test scope and detaches cleanly on [close]. */
internal class RecoveryLogCapture(
    vararg classes: Class<*>,
) : AutoCloseable {
    private val loggers: List<Logger> = classes.map { LoggerFactory.getLogger(it) as Logger }
    private val appender = ListAppender<ILoggingEvent>()

    init {
        appender.start()
        loggers.forEach { it.addAppender(appender) }
    }

    fun messages(): List<String> = appender.list.map { it.formattedMessage }

    fun clear() = appender.list.clear()

    override fun close() {
        loggers.forEach { it.detachAppender(appender) }
        appender.stop()
    }
}
