package co.datapipelines.application.configurationstore

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.util.DriverDataSource
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration
import javax.sql.DataSource

/**
 * The few connections that the refresh of the settings has to itself, over the same login as the metadata pool. HikariCP bounds
 * the wait for a connection per pool and not per call, and the wait of the metadata pool belongs to every other caller. Here it
 * ends inside [ConfigurationWorkBudget.BUDGET], so a caller that gives up holds no place in a queue and writes nothing later.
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

    /** HikariCP hands the login timeout of a pool to the whole JVM, where it would change every other pool of this process. */
    private class OwnLogins(
        source: DataSource,
    ) : DelegatingDataSource(source) {
        override fun setLoginTimeout(seconds: Int) = Unit
    }

    companion object {
        /** One for the refresh, which works alone, and the others for the status answers. */
        const val SIZE = 3

        /** The longest wait for a free connection. What is left of the budget covers the last check of the one it got. */
        val CHECKOUT: Duration = Duration.ofSeconds(4)
        private val VALIDATION: Duration = Duration.ofSeconds(1)

        /** The driver's own read limit, for what runs before the first statement and after the last. */
        private const val SOCKET_TIMEOUT = "socketTimeout"
        private const val POOL = "dp-configuration"

        /** Opens the connections with the effective settings of [metadata]. The caller closes them, and never [metadata]. */
        fun over(metadata: DataSource): ConfigurationConnections {
            val pool = HikariDataSource(if (metadata.isWrapperFor(HikariDataSource::class.java)) like(metadata) else plain(metadata))
            return ConfigurationConnections(pool, pool)
        }

        private fun like(metadata: DataSource): HikariConfig {
            val config = HikariConfig()
            metadata.unwrap(HikariDataSource::class.java).copyStateTo(config)
            config.addDataSourceProperty(SOCKET_TIMEOUT, ConfigurationWorkBudget.SOCKET_LIMIT.toSeconds().toString())
            if (config.dataSource == null && config.jdbcUrl != null) {
                val login = config.credentials
                config.dataSource =
                    DriverDataSource(
                        config.jdbcUrl,
                        config.driverClassName,
                        config.dataSourceProperties,
                        login.username,
                        login.password,
                    )
            }
            return config.bounded()
        }

        /** A source without a pool of its own, such as the one connection per call of a tool. */
        private fun plain(metadata: DataSource): HikariConfig = HikariConfig().apply { dataSource = metadata }.bounded()

        private fun HikariConfig.bounded(): HikariConfig =
            apply {
                dataSource = dataSource?.let(::OwnLogins)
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
