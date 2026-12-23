package co.datapipelines.integration

import co.datapipelines.application.configurationstore.ConfigurationConnections
import co.datapipelines.web.configuration.ConfigurationFence
import com.zaxxer.hikari.HikariDataSource
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.sql.Connection
import javax.sql.DataSource

/** The production connections of the refresh, with a gate in front of them and a way to take them all. */
internal class FleetConnections(
    private val before: () -> Unit,
) {
    private lateinit var real: ConfigurationConnections
    private val taken = mutableListOf<Connection>()

    fun gate(connections: ConfigurationConnections): ConfigurationConnections {
        real = connections
        return ConfigurationConnections(Gated(connections.dataSource), connections)
    }

    @Synchronized
    fun exhaust() {
        repeat(real.dataSource.unwrap(HikariDataSource::class.java).maximumPoolSize) { taken += real.dataSource.connection }
    }

    @Synchronized
    fun refill() {
        taken.forEach(Connection::close)
        taken.clear()
    }

    private inner class Gated(
        private val pool: DataSource,
    ) : DelegatingDataSource(pool) {
        override fun getConnection(): Connection {
            before()
            return pool.connection
        }
    }
}

/**
 * The production fence, which passes [first] on its own thread before it does anything. The scheduler's types are not on the
 * test classpath, so its parts are taken and given by reflection.
 */
internal fun heldFence(
    real: ConfigurationFence,
    first: () -> Unit,
): ConfigurationFence {
    val type = ConfigurationFence::class.java

    fun part(name: String): Function0<*> = type.getDeclaredField(name).apply { isAccessible = true }.get(real) as Function0<*>
    val (scheduler, executions) = part("scheduler") to part("executions")
    val held = {
        first()
        scheduler()
    }
    return type.getConstructor(Function0::class.java, Function0::class.java).newInstance(held, executions)
}
