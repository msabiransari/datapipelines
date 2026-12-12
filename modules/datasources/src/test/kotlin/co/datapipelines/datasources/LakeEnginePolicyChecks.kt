package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.datasources.pooling.LakeViewInit
import co.datapipelines.datasources.pooling.ManagedLakeGeneration
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.jdbc.DuckDbAuthorSqlRefusal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException

internal class LakeEnginePolicyChecks(
    private val scratch: Path,
) {
    fun checkExternal(directory: String?) {
        val datasource = lake("first")
        val adapter = DialectAdapters.forDialect(Dialect.LAKE, directory)
        val table = LakeRegisteredTable(listOf("lake"), "trips", "iceberg", "file://${scratch.resolve("unused.json")}")
        val plan = LakeViewStatements.planForTables(listOf(table), adapter, directory)
        plan.prelude.last { it.startsWith("LOAD ") } shouldBe "LOAD iceberg"
        // Exercise the production prelude without making table availability a second dependency.
        val prelude = plan.copy(views = emptyList(), postlude = emptyList())
        val init = LakeViewInit(datasource.name, prelude, LakeViewOutcomeRecorder.NONE)
        ConnectionPoolManager.buildHikariPool(datasource, duckdbExtensionDirectory = directory, lakeViews = init).use { first ->
            first.leaseConnection().use { connection ->
                connection.assertExternalPolicy()
                // The first pool is still open: the second joins its engine.
                checkJoining(datasource.copy(name = "joining"), directory)
            }
        }
    }

    private fun checkJoining(
        datasource: Datasource,
        directory: String?,
    ) {
        ConnectionPoolManager.buildHikariPool(datasource, duckdbExtensionDirectory = directory).use { pool ->
            pool.leaseConnection().use { it.assertSettings() }
        }
    }

    private fun Connection.assertExternalPolicy() {
        assertSettings()
        scalar("SELECT loaded FROM duckdb_extensions() WHERE extension_name = 'iceberg'") shouldBe "true"
        val credentials = shouldThrow<DuckDbAuthorSqlRefusal> { execute("SET aws_default_credentials = true") }
        credentials.sqlState shouldBe "42501"
        for (sql in listOf("SET allow_extension_repositories = 'hosts'", "RESET allow_extension_repositories")) {
            shouldThrow<SQLException> { execute(sql) }.message shouldContain "can only be tightened"
        }
        assertNoOtherRepository("does not allow adding any repository", "is not a known repository name")
    }

    fun checkManaged(directory: String) {
        val datasource = lake("managed").copy(jdbcUrl = "jdbc:duckdb::memory:")
        val managed = ManagedLakeGeneration(datasource.name, emptyList())
        val init = LakeViewInit(datasource.name, LakeViewPlan(emptyList(), emptyList(), emptyList()), LakeViewOutcomeRecorder.NONE, managed)
        ConnectionPoolManager
            .buildHikariPool(datasource, duckdbExtensionDirectory = directory, lakeViews = init)
            .use { pool ->
                pool.leaseConnection().use { connection ->
                    connection.assertSettings()
                    val credentials = shouldThrow<DuckDbAuthorSqlRefusal> { connection.execute("SET aws_default_credentials = true") }
                    credentials.sqlState shouldBe "42501"
                    shouldThrow<SQLException> {
                        connection.execute("SET allow_extension_repositories = 'hosts'")
                    }.message shouldContain "the configuration has been locked"
                    connection.assertNoOtherRepository(LOCAL_FILES_OFF, LOCAL_FILES_OFF)
                }
            }
    }

    fun checkLockedDuckDb() {
        val datasource = lake("duck_policy").copy(dialect = Dialect.DUCKDB, properties = DatasourceProperties())
        ConnectionPoolManager.buildHikariPool(datasource).use { pool ->
            pool.leaseConnection().use { connection ->
                shouldThrow<SQLException> {
                    connection.execute("CREATE EXTENSION REPOSITORY dp_policy WITH PREFIX 'https://127.0.0.1:1'")
                }.message shouldContain "file system operations are disabled by configuration"
            }
        }
    }

    private fun lake(name: String) =
        Datasource(
            name = name,
            displayName = name,
            dialect = Dialect.LAKE,
            jdbcUrl = "jdbc:duckdb:${scratch.resolve("policy.duckdb")}",
            credentialKind = CredentialKind.NONE,
            properties = DatasourceProperties(dialect = mapOf("catalog.kind" to "s3", "unsigned" to "true")),
        )

    /** A lake installs from the default repository or not at all: adding one is refused, and so is naming one nobody added. */
    private fun Connection.assertNoOtherRepository(
        adding: String,
        naming: String,
    ) {
        shouldThrow<SQLException> {
            execute("CREATE EXTENSION REPOSITORY dp_policy WITH PREFIX 'https://127.0.0.1:1'")
        }.message shouldContain adding
        shouldThrow<SQLException> { execute("INSTALL json FROM dp_policy") }.message shouldContain naming
    }

    private fun Connection.assertSettings() {
        val settings =
            createStatement().use { statement ->
                statement.executeQuery("SELECT name, value FROM duckdb_settings()").use { rows ->
                    buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) }
                }
            }
        settings["aws_default_credentials"] shouldBe "false"
        settings["allow_extension_repositories"] shouldBe "forbidden"
    }

    private fun Connection.execute(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.scalar(sql: String): String =
        createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                rows.next() shouldBe true
                rows.getString(1)
            }
        }

    private companion object {
        const val LOCAL_FILES_OFF = "File system LocalFileSystem has been disabled by configuration"
    }
}
