package co.datapipelines.web.pages

import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.Statement
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

/** Records the SQL text of every statement sent through the connections it hands out; it changes none of them. */
class StatementTap(
    source: DataSource,
) : DelegatingDataSource(source) {
    private val sent = CopyOnWriteArrayList<String>()

    override fun getConnection(): Connection {
        val real = super.getConnection()
        return proxy<Connection>(real) { name, arguments, answer ->
            if (name.startsWith("prepare")) (arguments.firstOrNull() as? String)?.let(sent::add)
            if (name == "createStatement") plain(answer as Statement) else answer
        }
    }

    fun clear() = sent.clear()

    /** The statements since [clear] that name a page or shape row, live or staged. */
    fun designStatements(): List<String> = sent.filter(DESIGN::containsMatchIn)

    private fun plain(real: Statement): Statement =
        proxy(real) { _, arguments, answer ->
            (arguments.firstOrNull() as? String)?.let(sent::add)
            answer
        }

    private inline fun <reified T : Any> proxy(
        real: T,
        crossinline seen: (String, Array<out Any?>, Any?) -> Any?,
    ): T {
        val handler =
            InvocationHandler { _, method, arguments ->
                val passed = arguments ?: emptyArray()
                val answer =
                    try {
                        method.invoke(real, *passed)
                    } catch (failure: InvocationTargetException) {
                        throw failure.targetException
                    }
                seen(method.name, passed, answer)
            }
        return T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), handler))
    }

    private companion object {
        val DESIGN = Regex("""\b(pages|page_versions|shapes|shape_versions|promotion_staged_version)\b""", RegexOption.IGNORE_CASE)
    }
}
