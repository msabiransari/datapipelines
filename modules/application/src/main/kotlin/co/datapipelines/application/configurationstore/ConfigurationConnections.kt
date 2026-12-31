package co.datapipelines.application.configurationstore

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.util.DriverDataSource
import com.zaxxer.hikari.util.PropertyElf
import com.zaxxer.hikari.util.UtilityElf
import org.springframework.beans.PropertyAccessorFactory
import org.springframework.jdbc.datasource.AbstractDataSource
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Duration
import java.util.Properties
import java.util.concurrent.Executor
import javax.sql.DataSource

/**
 * The few connections that the refresh of the settings has to itself, over the same login as the metadata pool. HikariCP bounds
 * the wait for a connection per pool and not per call, and the wait of the metadata pool belongs to every other caller. Here it
 * ends inside [ConfigurationWorkBudget.BUDGET], so a caller that gives up holds no place in a queue and writes nothing later.
 *
 * Each of them reads with [ConfigurationWorkBudget.SOCKET_LIMIT] from the moment it is opened, whatever read limit the metadata
 * pool was given and wherever it was given, and the metadata pool keeps its own: its settings are read and never written.
 *
 * It is not a [DataSource] itself: the application has one metadata `DataSource` bean, and a second would replace it.
 */
class ConfigurationConnections(
    val dataSource: DataSource,
    private val owned: AutoCloseable,
) : AutoCloseable {
    /** The transactions of [dataSource], so that every statement of one runs on the connection it began on. */
    val transactions: PlatformTransactionManager = DataSourceTransactionManager(dataSource)

    override fun close() = owned.close()

    /**
     * Where every new connection of the refresh is opened. A connection opened with another read limit is closed and refused,
     * so that no work of the refresh runs without it. With [setsLimit] the limit is set here, for a source whose driver settings
     * are not this class's to choose. HikariCP keeps the limit a connection was opened with and restores it after each use.
     *
     * HikariCP hands the login timeout of a pool to the whole JVM, where it would change every other pool of this process.
     */
    private class RefreshDriver(
        private val source: DataSource,
        private val setsLimit: Boolean,
    ) : DataSource by source {
        override fun setLoginTimeout(seconds: Int) = Unit

        override fun getConnection(): Connection = bounded(source.connection)

        override fun getConnection(
            username: String?,
            password: String?,
        ): Connection = bounded(source.getConnection(username, password))

        private fun bounded(connection: Connection): Connection {
            val observed =
                try {
                    if (setsLimit) connection.setNetworkTimeout(DIRECT, LIMIT_MILLIS)
                    connection.networkTimeout
                } catch (e: SQLException) {
                    runCatching { connection.close() }
                    throw e
                }
            if (observed != LIMIT_MILLIS) {
                runCatching { connection.close() }
                throw SQLException("A connection of the configuration refresh reads with $observed ms and not $LIMIT_MILLIS ms; refused")
            }
            return connection
        }
    }

    companion object {
        /** One for the refresh, which works alone, and the others for the status answers. */
        const val SIZE = 3

        /** The longest wait for a free connection. What is left of the budget covers the last check of the one it got. */
        val CHECKOUT: Duration = Duration.ofSeconds(4)
        private val VALIDATION: Duration = Duration.ofSeconds(1)

        /** The driver's own read limit, for what runs before the first statement and after the last. In pgjdbc's name and unit. */
        private const val SOCKET_TIMEOUT = "socketTimeout"
        private const val PG_DATA_SOURCE = "org.postgresql.ds.common.BaseDataSource"
        private val LIMIT_SECONDS = ConfigurationWorkBudget.SOCKET_LIMIT.toSeconds().toString()
        private val LIMIT_MILLIS = ConfigurationWorkBudget.SOCKET_LIMIT.toMillis().toInt()
        private const val POOL = "dp-configuration"
        private val DIRECT = Executor { it.run() }

        /** Opens the connections with the effective settings of [metadata]. The caller closes them, and never [metadata]. */
        fun over(metadata: DataSource): ConfigurationConnections {
            val pool = HikariDataSource(if (metadata.isWrapperFor(HikariDataSource::class.java)) like(metadata) else plain(metadata))
            return ConfigurationConnections(pool, pool)
        }

        /**
         * The settings of the metadata pool with a driver of the refresh's own. `copyStateTo` hands over the metadata pool's own
         * driver properties, which its setter only adds to, so they are copied here and that object is never written.
         */
        private fun like(metadata: DataSource): HikariConfig {
            val config = HikariConfig().also(metadata.unwrap(HikariDataSource::class.java)::copyStateTo)
            val properties = PropertyElf.copyProperties(config.dataSourceProperties)
            val given = config.dataSource
            val named = config.dataSourceClassName
            val url = config.jdbcUrl
            config.dataSource =
                when {
                    given != null -> {
                        dataSourceDriver(given)
                    }

                    named != null -> {
                        UtilityElf
                            .createInstance(named, DataSource::class.java)
                            .also { PropertyElf.setTargetFromProperties(it, properties) }
                            .let(::dataSourceDriver)
                    }

                    url != null -> {
                        RefreshDriver(driver(config, url, properties), setsLimit = false)
                    }

                    else -> {
                        error("The metadata pool opens its connections in a way the configuration refresh cannot bound")
                    }
                }
            return config.bounded()
        }

        /**
         * The driver of a pool configured by URL, opened as HikariCP opens it, with the one difference of its read limit. pgjdbc
         * prefers a setting of the URL to the same property, so the URL loses its own and keeps every other byte.
         */
        private fun driver(
            config: HikariConfig,
            url: String,
            properties: Properties,
        ): DataSource {
            properties.setProperty(SOCKET_TIMEOUT, LIMIT_SECONDS)
            val login = config.credentials
            return DriverDataSource(withoutSocketTimeout(url), config.driverClassName, properties, login.username, login.password)
        }

        /**
         * pgjdbc's datasource opens from its effective bean URL with either its own login or the one Hikari passes.
         * Use those inputs independently so a primary open can run alongside the refresh with its original settings.
         * pgjdbc is a runtime dependency, so read its public bean properties through Spring.
         */
        private fun dataSourceDriver(source: DataSource): RefreshDriver {
            val types = generateSequence<Class<*>>(source.javaClass) { it.superclass }
            if (types.none { it.name == PG_DATA_SOURCE }) return RefreshDriver(source, setsLimit = true)

            val settings = PropertyAccessorFactory.forBeanPropertyAccess(source)
            val url = withoutSocketTimeout(settings.getPropertyValue("url") as String)
            val separator = if ('?' in url) "&" else "?"
            val refreshUrl = "$url$separator$SOCKET_TIMEOUT=$LIMIT_SECONDS"
            val defaultUser = settings.getPropertyValue("user") as String?
            val defaultPassword = settings.getPropertyValue("password") as String?
            val driver =
                object : AbstractDataSource() {
                    override fun getConnection(): Connection = getConnection(defaultUser, defaultPassword)

                    override fun getConnection(
                        username: String?,
                        password: String?,
                    ): Connection = DriverManager.getConnection(refreshUrl, username, password)
                }
            return RefreshDriver(driver, setsLimit = false)
        }

        /** pgjdbc reads the query of its URL as `name=value` pairs split at `&`, and names a setting by its bytes as written. */
        private fun withoutSocketTimeout(url: String): String {
            val query = url.indexOf('?')
            if (query < 0) return url
            val kept = url.substring(query + 1).split('&').filterNot { it.substringBefore('=') == SOCKET_TIMEOUT }
            return url.substring(0, query) + if (kept.isEmpty()) "" else kept.joinToString("&", prefix = "?")
        }

        /** A source without a pool of its own, such as the one connection per call of a tool. */
        private fun plain(metadata: DataSource): HikariConfig = HikariConfig().apply { dataSource = dataSourceDriver(metadata) }.bounded()

        private fun HikariConfig.bounded(): HikariConfig =
            apply {
                poolName = POOL
                maximumPoolSize = SIZE
                minimumIdle = 1
                connectionTimeout = minOf(connectionTimeout, CHECKOUT.toMillis())
                validationTimeout = minOf(validationTimeout, VALIDATION.toMillis())
                // An unreachable database is a failed read, which has its own answer, and not a failed bean.
                initializationFailTimeout = -1
            }
    }
}
