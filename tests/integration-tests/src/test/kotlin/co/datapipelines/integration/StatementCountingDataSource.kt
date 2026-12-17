package co.datapipelines.integration

import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/** Counts the statements that read and the statements that write (#1292 benchmark); everything else passes through. */
internal class StatementCountingDataSource(
    target: DataSource,
) : DelegatingDataSource(target) {
    val read = AtomicLong()
    val written = AtomicLong()

    fun reset() {
        read.set(0)
        written.set(0)
    }

    override fun getConnection(): Connection {
        val connection = super.getConnection()
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            val result = call(connection, method, args)
            if (result is Statement && method.name in FACTORIES) counted(result, args?.firstOrNull() as? String) else result
        } as Connection
    }

    private fun counted(
        statement: Statement,
        prepared: String?,
    ): Any {
        val contract = if (prepared == null) Statement::class.java else PreparedStatement::class.java
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(contract)) { _, method, args ->
            if (method.name.startsWith("execute")) count((args?.firstOrNull() as? String) ?: prepared.orEmpty())
            call(statement, method, args)
        }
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

    private companion object {
        val FACTORIES = setOf("createStatement", "prepareStatement")
        val WRITES = Regex("^\\s*(INSERT|UPDATE|DELETE)\\b", RegexOption.IGNORE_CASE)
    }
}
