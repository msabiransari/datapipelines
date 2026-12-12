package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.datasources.pooling.HikariConnectionPool
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.jdbc.DuckDbAuthorSqlRefusal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement

/**
 * The statements author SQL may not run (datasources.md §5.8, #1229), through a real pool's lease: the
 * refusal comes before the driver, on every JDBC entry point. Each proof has its control on the pool's
 * own connection to the same engine, where the guard does not stand in front, so a refusal cannot be
 * mistaken for a statement that would have done nothing.
 *
 * The managed lake's half is `ManagedLakeMinioIntegrationTest`, staging's is `DuckDbAuthorSqlGateTest`.
 */
class DuckDbAuthorSqlStatementPoolTest {
    @TempDir
    lateinit var scratch: Path

    @ParameterizedTest
    @EnumSource(Dialect::class, names = ["DUCKDB", "LAKE"])
    fun `a lease refuses ATTACH on every entry point and no database appears`(dialect: Dialect) {
        onPool(dialect) { lease, engine ->
            val sql = "ATTACH ':memory:' AS dp_probe"
            entryPoints(lease, sql).forEach { (entryPoint, call) ->
                withClue(entryPoint) {
                    val refusal = shouldThrow<DuckDbAuthorSqlRefusal> { call() }
                    refusal.sqlState shouldBe "42501"
                    refusal.message shouldContain "DuckDB statement `ATTACH` is not offered to author SQL."
                }
                withClue("$entryPoint reached the engine") { probeDatabases(lease) shouldBe "0" }
            }
            // The location need not be in the text: a parameter, a variable and an expression are refused alike.
            listOf("ATTACH ? AS dp_probe", "ATTACH getvariable('w') AS dp_probe", "ATTACH chr(58) || 'memory:' AS dp_probe").forEach {
                withClue(it) { shouldThrow<DuckDbAuthorSqlRefusal> { lease.prepareStatement(it) } }
            }
            probeDatabases(lease) shouldBe "0"

            // Control: on the same engine, past the guard, the statement adds the database.
            engine.createStatement().use { it.execute(sql) }
            probeDatabases(engine) shouldBe "1"
            engine.createStatement().use { it.execute("DETACH dp_probe") }
        }
    }

    @ParameterizedTest
    @EnumSource(Dialect::class, names = ["DUCKDB", "LAKE"])
    fun `a lease refuses the other two statements on every entry point`(dialect: Dialect) {
        onPool(dialect) { lease, _ ->
            mapOf("CONNECT ':memory:'" to "CONNECT", "SHOW EXTERNAL RESOURCES" to "EXTERNAL RESOURCE").forEach { (sql, statement) ->
                entryPoints(lease, sql).forEach { (entryPoint, call) ->
                    withClue("$entryPoint: $sql") {
                        shouldThrow<DuckDbAuthorSqlRefusal> { call() }.message shouldContain "DuckDB statement `$statement`"
                    }
                }
            }
        }
    }

    @Test
    fun `SQL in a file never runs through a lake lease, and would have run`() {
        Files.writeString(scratch.resolve("schema.sql"), "CREATE TABLE dp_marker (x INTEGER);\n")
        Files.writeString(scratch.resolve("load.sql"), "")
        val forms = listOf("IMPORT DATABASE '$scratch'", "PRAGMA import_database('$scratch')")
        onPool(Dialect.LAKE) { lease, engine ->
            forms.forEach { sql ->
                entryPoints(lease, sql).forEach { (entryPoint, call) ->
                    withClue("$entryPoint: $sql") {
                        shouldThrow<DuckDbAuthorSqlRefusal> { call() }.sqlState shouldBe "42501"
                        markers(lease) shouldBe "0"
                    }
                }
                // Control: past the guard, the same statement on the same engine runs the file's SQL.
                withClue("control: $sql") {
                    engine.createStatement().use { it.execute(sql) }
                    markers(lease) shouldBe "1"
                    engine.createStatement().use { it.execute("DROP TABLE dp_marker") }
                }
            }
        }
    }

    @Test
    fun `a probe the guard refuses for its statement is a failed query, not a forbidden table`() {
        val ds = datasource(Dialect.DUCKDB)
        ConnectionPoolManager.buildHikariPool(ds).use { pool ->
            val registry = mockk<DatasourceRegistry>()
            every { registry.get(ds.name) } returns ds
            every { registry.poolFor(ds) } returns pool
            listOf("SELECT * FROM t -- attach", "SELECT 'import database' AS s").forEach { sql ->
                val thrown = shouldThrow<SqlProbeExecutionException> { SqlProbe(registry, PROBE_TIMEOUT_SECONDS).probe(ds, sql) }
                withClue(sql) {
                    (thrown.cause as SQLException).isPermissionDenied() shouldBe false
                    thrown.driverMessage shouldContain "is not offered to author SQL"
                }
            }
        }
    }

    /** Every JDBC entry point of a lease that takes statement text. */
    private fun entryPoints(
        lease: Connection,
        sql: String,
    ): List<Pair<String, () -> Unit>> =
        statementCalls(sql).map { (name, call) -> name to { lease.createStatement().use { call(it) } } } +
            listOf(
                "prepareStatement" to { lease.prepareStatement(sql).close() },
                "statement.connection" to { lease.createStatement().use { it.connection.prepareStatement(sql).close() } },
                "metaData.connection" to {
                    lease.metaData.connection
                        .prepareStatement(sql)
                        .close()
                },
            )

    private fun statementCalls(sql: String): List<Pair<String, (Statement) -> Unit>> =
        listOf(
            "execute" to { it.execute(sql) },
            "executeQuery" to { it.executeQuery(sql).close() },
            "executeUpdate" to { it.executeUpdate(sql) },
            "executeLargeUpdate" to { it.executeLargeUpdate(sql) },
            "addBatch" to { it.addBatch(sql) },
        )

    private fun onPool(
        dialect: Dialect,
        block: (lease: Connection, engine: Connection) -> Unit,
    ) = ConnectionPoolManager.buildHikariPool(datasource(dialect)).use { pool ->
        pool.leaseConnection().use { lease -> block(lease, (pool as HikariConnectionPool).poolConnectionOf(lease)) }
    }

    /** A lake with no catalog kind: no extension, no secret, no network — the instance alone. */
    private fun datasource(dialect: Dialect) =
        Datasource(
            name = "statements_${dialect.wire}",
            displayName = "Statements",
            dialect = dialect,
            jdbcUrl = "jdbc:duckdb::memory:",
            credentialKind = CredentialKind.NONE,
        )

    private fun probeDatabases(connection: Connection): String =
        connection.scalar("SELECT count(*) FROM duckdb_databases() WHERE database_name = 'dp_probe'")

    private fun markers(connection: Connection): String =
        connection.scalar("SELECT count(*) FROM duckdb_tables() WHERE table_name = 'dp_marker'")

    private fun Connection.scalar(sql: String): String =
        createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                rs.next()
                rs.getString(1)
            }
        }

    private companion object {
        const val PROBE_TIMEOUT_SECONDS = 30
    }
}
