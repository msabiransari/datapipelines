package co.datapipelines.integration

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.concurrent.ConcurrentLinkedQueue

/** Records JDBC arguments and returned marker sets outside the MCP answer. */
internal class DashboardJdbcWitness(
    private val beforeExecute: ((String) -> Unit)? = null,
    private val markerColumn: (String) -> String?,
) {
    data class Observation(
        val binds: Map<Int, String?>,
        val markers: List<String>,
        val column: String,
    )

    private val observed = ConcurrentLinkedQueue<Observation>()

    fun observations(): List<Observation> = observed.toList()

    fun pool(delegate: Any): Any =
        proxy(Class.forName("co.datapipelines.datasources.pooling.ConnectionPool")) { method, args ->
            when (method.name) {
                "leaseConnection" -> {
                    observed(call(delegate, method, args) as Connection)
                }

                "discard" -> {
                    val connection = requireNotNull(args).single()
                    val unwrapped = (Proxy.getInvocationHandler(connection) as ObservedConnection).delegate
                    call(delegate, method, arrayOf(unwrapped))
                }

                else -> {
                    call(delegate, method, args)
                }
            }
        }

    private fun observed(delegate: Connection): Connection =
        Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
            ObservedConnection(delegate),
        ) as Connection

    private inner class ObservedConnection(
        val delegate: Connection,
    ) : java.lang.reflect.InvocationHandler {
        override fun invoke(
            proxy: Any,
            method: Method,
            args: Array<out Any?>?,
        ): Any? {
            val result = call(delegate, method, args)
            val sql = args?.firstOrNull() as? String
            if (method.name != "prepareStatement" || result !is PreparedStatement) return result
            val column = sql?.let(markerColumn) ?: return result
            return statement(result, column, sql)
        }
    }

    private fun statement(
        delegate: PreparedStatement,
        column: String,
        sql: String,
    ): PreparedStatement {
        val binds = linkedMapOf<Int, String?>()
        return proxy(PreparedStatement::class.java) { method, args ->
            if (method.name == "executeQuery") beforeExecute?.invoke(sql)
            val result = call(delegate, method, args)
            when {
                method.name == "setString" && args != null -> {
                    binds[args[0] as Int] = args[1] as String?
                    result
                }

                method.name == "executeQuery" && result is ResultSet -> {
                    observeRows(result, binds.toMap(), column)
                }

                else -> {
                    result
                }
            }
        }
    }

    private fun observeRows(
        delegate: ResultSet,
        binds: Map<Int, String?>,
        column: String,
    ): ResultSet {
        val markers = mutableListOf<String>()
        return proxy(ResultSet::class.java) { method, args ->
            val answer = call(delegate, method, args)
            if (method.name == "next") {
                if (answer == true) markers += delegate.getString(column)
                if (answer == false) observed.add(Observation(binds, markers.toList(), column))
            }
            answer
        }
    }

    private fun call(
        target: Any,
        method: Method,
        args: Array<out Any?>?,
    ): Any? =
        try {
            method.invoke(target, *(args ?: emptyArray()))
        } catch (wrapped: InvocationTargetException) {
            throw wrapped.targetException
        }

    private fun <T> proxy(
        type: Class<T>,
        invoke: (Method, Array<out Any?>?) -> Any?,
    ): T = type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> invoke(method, args) })
}
