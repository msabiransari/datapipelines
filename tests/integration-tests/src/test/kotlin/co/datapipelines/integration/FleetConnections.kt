package co.datapipelines.integration

import co.datapipelines.application.configurationstore.ConfigurationConnections
import co.datapipelines.web.configuration.ConfigurationFence
import com.zaxxer.hikari.HikariDataSource
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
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

    /** The pool behind the gate, which the refresh's beans use. */
    fun pool(): HikariDataSource = real.dataSource.unwrap(HikariDataSource::class.java)

    @Synchronized
    fun exhaust() {
        repeat(real.dataSource.unwrap(HikariDataSource::class.java).maximumPoolSize) { taken += real.dataSource.connection }
    }

    @Synchronized
    fun refill() {
        taken.forEach(Connection::close)
        taken.clear()
    }

    /** A connection as its pool opened it. Its read limit is read first, before any statement runs on it. */
    data class Opened(
        val millis: Int,
        val openedAfterAsked: Boolean,
        val login: String,
        val application: String,
        val deleteRefusal: String?,
    )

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
 * Retires every connection [pool] holds, idle or in use, and reads one that it opens afterwards. The budget of the refresh
 * changes the read limit of a connection it uses, so only a new one shows the limit the pool opens its connections with.
 */
internal fun firstConnection(pool: HikariDataSource): FleetConnections.Opened {
    val asked = pool.connection.use { it.single("SELECT clock_timestamp()") { row -> row.getTimestamp(1) } }
    pool.hikariPoolMXBean.softEvictConnections()
    return pool.connection.use { connection ->
        val millis = connection.networkTimeout
        val (opened, login, application) =
            connection.prepareStatement(OWN_SESSION).use { statement ->
                statement.setTimestamp(1, asked)
                statement.executeQuery().use { row ->
                    check(row.next()) { "no session of its own" }
                    Triple(row.getBoolean(1), row.getString(2), row.getString(3))
                }
            }
        FleetConnections.Opened(millis, opened, login, application, connection.deleteRefusal())
    }
}

private const val OWN_SESSION =
    "SELECT backend_start > ?, current_user, current_setting('application_name') " +
        "FROM pg_catalog.pg_stat_activity WHERE pid = pg_backend_pid()"

private fun <T> Connection.single(
    sql: String,
    read: (ResultSet) -> T,
): T =
    createStatement().use { statement ->
        statement.executeQuery(sql).use { row ->
            check(row.next()) { "no row" }
            read(row)
        }
    }

/** The SQL state with which the login of the connection is refused a write it must never make, rolled back if it were not. */
private fun Connection.deleteRefusal(): String? {
    autoCommit = false
    try {
        createStatement().use { it.executeUpdate("DELETE FROM public.system_config_revisions") }
        return null
    } catch (e: SQLException) {
        return e.sqlState
    } finally {
        rollback()
        autoCommit = true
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
