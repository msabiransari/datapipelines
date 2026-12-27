package co.datapipelines.pages.store

import co.datapipelines.pages.EnrollmentReaderAccess
import co.datapipelines.pages.witness.WitnessLocation
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

class ReaderProvisionerIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `rotate the dedicated five table login only while its grants remain exact`() {
        PostgreSQLContainer("postgres:16-alpine").use { server ->
            server.start()
            val address = WitnessLocation.Postgres(server.host, server.firstMappedPort, server.databaseName, "public")
            val login = "dp_pages_enrollment_reader"
            val original = UUID.randomUUID().toString()
            val rotated = UUID.randomUUID().toString()
            val registry = directory.resolve("registry")

            fun administrator() = DriverManager.getConnection(server.jdbcUrl, server.username, server.password)

            fun provision(password: String) {
                administrator().use { ReaderProvisioner(it, address, login).install(registry, password) }
            }

            fun verify(password: String) {
                DriverManager.getConnection(server.jdbcUrl, login, password).use { reader ->
                    reader.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
                    reader.isReadOnly = true
                    reader.autoCommit = false
                    EnrollmentReaderAccess.verify(reader, login)
                }
            }
            administrator().use { admin ->
                admin.createStatement().use { sql ->
                    prepare(sql, server.databaseName)
                    provision(original)
                    verify(original)
                    provision(rotated)
                    verify(rotated)
                    shouldThrow<SQLException> { verify(original) }.sqlState shouldBe "28P01"
                    sql.execute("GRANT SELECT ON private_data TO $login")
                    shouldThrow<IllegalStateException> { provision(original) }
                    sql.execute("REVOKE SELECT ON private_data FROM $login")
                    verify(rotated)
                }
            }
        }
    }

    private fun prepare(
        sql: java.sql.Statement,
        database: String,
    ) {
        sql.execute("""REVOKE TEMP ON DATABASE "$database" FROM PUBLIC""")
        sql.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
        listOf("pages", "shapes", "page_versions", "shape_versions", "promotion_staged_version", "private_data").forEach {
            sql.execute("CREATE TABLE $it (id integer)")
        }
    }
}
