package co.datapipelines.integration

import co.datapipelines.web.admin.DpAdminMain
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.util.concurrent.CountDownLatch
import java.util.function.Supplier
import javax.sql.DataSource
import kotlin.system.exitProcess

/** The real `dp-admin` entry point over the first release, whose connection stops around the commit of a receipt. */
internal object ConfigurationCommandProbe {
    const val MARKER = "configuration-command-probe:"

    @JvmStatic
    fun main(args: Array<String>) {
        val boundary = args.first()
        val wiring =
            ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                val beans = context as GenericApplicationContext
                ShippedSettings.history(1).register(beans)
                beans.registerBean("dataSource", DataSource::class.java, Supplier { PausingDataSource(boundary) })
            }
        exitProcess(
            DpAdminMain.executeWithSeams(args.copyOfRange(1, args.size), System.out, System.err, extraInitializers = listOf(wiring)),
        )
    }

    private class PausingDataSource(
        private val boundary: String,
    ) : DelegatingDataSource(
            DriverManagerDataSource(
                System.getenv("SPRING_DATASOURCE_URL"),
                System.getenv("SPRING_DATASOURCE_USERNAME"),
                System.getenv("SPRING_DATASOURCE_PASSWORD"),
            ),
        ) {
        override fun getConnection(): Connection {
            val real = super.getConnection()
            var stagedReceipt = false
            return Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
                if (method.name == "prepareStatement") stagedReceipt = stagedReceipt || RECEIPT_INSERT in args.first().toString()
                val pauses = method.name == "commit" && stagedReceipt
                if (pauses && boundary == "before") pause()
                invoke(real, method, args).also { if (pauses && boundary == "after") pause() }
            } as Connection
        }

        private fun invoke(
            real: Connection,
            method: Method,
            args: Array<Any?>?,
        ): Any? =
            try {
                method.invoke(real, *args.orEmpty())
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }

        private fun pause() {
            println(MARKER + boundary)
            System.out.flush()
            CountDownLatch(1).await()
        }
    }

    private const val RECEIPT_INSERT = "INSERT INTO public.system_config_commands"
}
