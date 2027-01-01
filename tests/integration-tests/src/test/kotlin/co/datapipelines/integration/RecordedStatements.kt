package co.datapipelines.integration

import co.datapipelines.application.configurationstore.ConfigurationConnections
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.CallableStatement
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

/** Everything the pools of some running servers sent, in the order it was sent (#1239 §A.4). */
internal class RecordedStatements {
    private val sent = CopyOnWriteArrayList<String>()

    /** The recorded statements that name [text], in any case. */
    fun matching(text: String): List<String> = sent.filter { it.contains(text, ignoreCase = true) }

    /** [target] with every statement recorded: as it is prepared, or as it is sent when it never is. */
    fun recording(target: DataSource): DataSource =
        object : DelegatingDataSource(target) {
            override fun getConnection(): Connection = recorded(super.getConnection())

            override fun getConnection(
                username: String,
                password: String,
            ): Connection = recorded(super.getConnection(username, password))
        }

    private fun recorded(connection: Connection): Connection =
        proxy(Connection::class.java, connection) { method, args, result ->
            when {
                method.name == "createStatement" -> {
                    proxy(Statement::class.java, result as Statement) { _, sql, answer -> answer.also { note(sql) } }
                }

                method.name in PREPARING -> {
                    note(args)
                    if (method.name == "prepareCall") result as CallableStatement else result as PreparedStatement
                }

                else -> {
                    result
                }
            }
        }

    /** A statement is recorded even when the primary refuses it. */
    private fun <T : Any> proxy(
        contract: Class<T>,
        target: T,
        after: (Method, Array<out Any?>?, Any?) -> Any?,
    ): T =
        contract.cast(
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(contract)) { _, method, args ->
                try {
                    after(method, args, method.invoke(target, *args.orEmpty()))
                } catch (ex: InvocationTargetException) {
                    note(args)
                    throw ex.targetException
                }
            },
        )

    /** The text of a call that carries one; only statement text is a string in these positions. */
    private fun note(args: Array<out Any?>?) {
        (args?.firstOrNull() as? String)?.let(sent::add)
    }

    private companion object {
        val PREPARING = setOf("prepareStatement", "prepareCall")
    }
}

/** Puts [statements] in front of both pools of a server: the one of its metadata, and the refresh of its settings. */
internal class RecordingPools(
    private val statements: RecordedStatements,
) : BeanPostProcessor {
    override fun postProcessAfterInitialization(
        bean: Any,
        beanName: String,
    ): Any =
        when (bean) {
            is DataSource -> statements.recording(bean)
            is ConfigurationConnections -> ConfigurationConnections(statements.recording(bean.dataSource), bean)
            else -> bean
        }
}
