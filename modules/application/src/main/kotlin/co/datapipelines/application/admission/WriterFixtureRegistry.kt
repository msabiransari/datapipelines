package co.datapipelines.application.admission

import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DeleteResult
import co.datapipelines.datasources.TestResult
import co.datapipelines.datasources.ValidationResult
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.typesystem.Dialect
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Live controls a contract test uses to repoint, swap or slow a fixture writer while operations run. */
class WriterFixtureControls {
    /** Repoints the registration itself: its JDBC URL changes and its pool follows. */
    @Volatile
    var registeredJdbcUrl: String? = null

    /** Swaps the server behind an unchanged registration. */
    @Volatile
    var physicalJdbcUrl: String? = null

    /** Points the datasource binding at another registration, one of [otherRegistrations]. */
    @Volatile
    var boundRegistrationName: String? = null

    /** Further registrations by name with their JDBC URLs. */
    val otherRegistrations: MutableMap<String, String> = ConcurrentHashMap()

    /** Wraps each physical connection as it is leased; may block to delay the lease. */
    @Volatile
    var onLease: (Connection) -> Connection = { it }
}

/** In-memory registry of a fixture's writer registrations, each lease a fresh physical connection. */
internal class FixtureWriterRegistry(
    private val spec: PostgresWriterFixtureSpec,
) : DatasourceRegistry {
    override fun get(name: String): Datasource? {
        val jdbcUrl =
            if (name == spec.registrationName) {
                spec.controls.registeredJdbcUrl ?: spec.jdbcUrl
            } else {
                spec.controls.otherRegistrations[name]
            }
        return jdbcUrl?.let {
            Datasource(
                name = name,
                displayName = name,
                dialect = Dialect.POSTGRES,
                jdbcUrl = it,
                username = spec.username,
                secret = spec.password,
                queryTimeoutSeconds = QUERY_TIMEOUT_SECONDS,
            )
        }
    }

    override fun getVisible(
        name: String,
        workspaceId: UUID,
    ): Datasource? = if (workspaceId == spec.workspaceId) get(name) else null

    override fun getLive(name: String): Datasource? = get(name)

    override fun list(dialect: Dialect?): List<Datasource> =
        listOfNotNull(get(spec.registrationName)).filter { dialect == null || it.dialect == dialect }

    override fun isReadonlyLive(name: String): Boolean? = get(name)?.isReadonly

    override fun exists(name: String): Boolean = get(name) != null

    override fun save(
        datasource: Datasource,
        actor: UUID,
    ): Datasource = error("fixture registry is read-only")

    override fun validate(datasource: Datasource): ValidationResult = error("fixture registry does not validate")

    override fun delete(name: String): DeleteResult = error("fixture registry is read-only")

    override fun testConnection(name: String): TestResult? = error("fixture registry does not test")

    override fun poolFor(datasource: Datasource): ConnectionPool = DirectPool(spec, datasource)

    private class DirectPool(
        private val spec: PostgresWriterFixtureSpec,
        private val datasource: Datasource,
    ) : ConnectionPool {
        override val name: String = datasource.name

        override fun leaseConnection(): Connection {
            spec.sharedLeaseCounter.incrementAndGet()
            val props =
                Properties().apply {
                    setProperty("user", spec.username)
                    setProperty("password", spec.password)
                }
            val raw = DriverManager.getConnection(spec.controls.physicalJdbcUrl ?: datasource.jdbcUrl, props)
            return spec.controls.onLease(if (spec.loseCommitAck) CommitAckLossConnection(raw) else raw)
        }

        override fun close() = Unit
    }

    private class CommitAckLossConnection(
        private val delegate: Connection,
    ) : Connection by delegate {
        override fun commit() {
            delegate.commit()
            throw SQLException("Simulated lost commit acknowledgement", "08006")
        }
    }

    private companion object {
        const val QUERY_TIMEOUT_SECONDS = 5
    }
}
