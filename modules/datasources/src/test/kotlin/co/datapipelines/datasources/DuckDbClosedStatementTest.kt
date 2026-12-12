package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

class DuckDbClosedStatementTest {
    private val datasource = Fixtures.forDialect(Dialect.DUCKDB)
    private val adapter = DialectAdapters.forDialect(Dialect.DUCKDB)

    @Test
    fun `a closed statement keeps the connection usable and propagates through a general lease`() {
        DriverManager.getConnection("jdbc:duckdb:").use { connection ->
            val registry = registry(connection)
            val refusal =
                shouldThrow<SQLException> {
                    ConnectionLease.lease(registry, datasource) { leased ->
                        val failure = leased.closedStatementFailure()
                        leased.createStatement().use { statement ->
                            statement.executeQuery("SELECT 2").use { rows ->
                                rows.next() shouldBe true
                                rows.getInt(1) shouldBe 2
                            }
                        }
                        throw failure
                    }
                }
            refusal.message shouldBe "Statement was closed"
            refusal.sqlState shouldBe "08003"
            refusal.errorCode shouldBe 2402
        }
    }

    @Test
    fun `namespace reads distinguish closed statements from a lost connection`() {
        DriverManager.getConnection("jdbc:duckdb:").use { driver ->
            val failure = driver.closedStatementFailure()
            val namespace = mockk<Connection>()
            every { namespace.schema } throws failure
            shouldThrow<CurrentSchemaUnknownException> { namespace.currentNamespace(adapter, datasource.name) }
                .cause shouldBeSameInstanceAs failure
            every { namespace.schema } returns "main"
            every { namespace.catalog } throws failure
            shouldThrow<CurrentSchemaUnknownException> { namespace.currentNamespace(adapter, datasource.name) }
                .cause shouldBeSameInstanceAs failure

            driver.close()
            shouldThrow<DatasourceUnreachableException> { driver.currentNamespace(adapter, datasource.name) }
        }
    }

    @Test
    fun `read-only preparation and execution report a closed statement as a statement failure`() {
        DriverManager.getConnection("jdbc:duckdb:").use { driver ->
            val failure = driver.closedStatementFailure()
            val connection = mockk<Connection>()
            every { connection.close() } returns Unit
            every { connection.prepareStatement("SELECT 1") } throws failure
            val service = ReadOnlyStatementLease(registry(connection))
            shouldThrow<SqlProbeExecutionException> {
                service.open(datasource, "SELECT 1", emptyList(), maxRows = 1, timeoutCeilingSeconds = 5)
            }.cause shouldBeSameInstanceAs failure

            val closed = driver.prepareStatement("SELECT 1").apply { close() }
            val pool = mockk<ConnectionPool>()
            LeasedStatement(datasource.name, pool, driver, closed).use { lease ->
                val thrown = shouldThrow<SqlProbeExecutionException> { lease.query {} }
                (thrown.cause as SQLException).errorCode shouldBe failure.errorCode
            }
        }
    }

    private fun Connection.closedStatementFailure(): SQLException =
        prepareStatement("SELECT 1").use { statement ->
            statement.close()
            shouldThrow<SQLException> { statement.executeQuery() }
        }

    private fun registry(connection: Connection): DatasourceRegistry {
        val pool = mockk<ConnectionPool>()
        every { pool.leaseConnection() } returns connection
        return mockk<DatasourceRegistry>().also { every { it.poolFor(datasource) } returns pool }
    }
}
