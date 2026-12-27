package co.datapipelines.pages.store

import co.datapipelines.pages.EnrollmentReaderAccess
import co.datapipelines.pages.witness.WitnessLocation
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

class ReaderProvisionerIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `stock check and reader provisioning reach a metadata primary without TLS`() {
        PostgreSQLContainer("postgres:16-alpine").use { server ->
            server.start()
            prepareMetadata(server)
            val login = "dp_pages_enrollment_reader"
            val password = UUID.randomUUID().toString()
            val profile = writeProfile(server)
            val mounts = MountedCredentials(directory)
            writeLogin("metadata", server.username, server.password)
            writeLogin("metadata-reader", login, password)
            StockMetadata.requireEmpty(StoreProfile.decode(Files.readAllBytes(profile)), mounts)
            val environment =
                mapOf(
                    "DP_PAGES_STORE_PROFILE" to profile.toString(),
                    "DP_PAGES_ENROLLMENT_READER_USER" to login,
                    "PGHOST" to server.host,
                    "PGPORT" to server.firstMappedPort.toString(),
                    "PGDATABASE" to server.databaseName,
                    "PGUSER" to server.username,
                    "PGPASSWORD" to server.password,
                    "SPRING_DATASOURCE_USERNAME" to "runtime",
                    "SPRING_FLYWAY_USER" to "migration",
                )
            EnrollmentReaderAdmin.run(environment, mounts)
            DriverManager.getConnection(server.jdbcUrl, login, password).use { reader ->
                reader.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
                reader.isReadOnly = true
                reader.autoCommit = false
                EnrollmentReaderAccess.verify(reader, login)
            }
        }
    }

    private fun prepareMetadata(server: PostgreSQLContainer) {
        DriverManager.getConnection(server.jdbcUrl, server.username, server.password).use { admin ->
            admin.createStatement().use { sql ->
                prepare(sql, server.databaseName)
                sql.executeQuery("SHOW ssl").use { rows ->
                    rows.next() shouldBe true
                    rows.getString(1) shouldBe "off"
                }
            }
        }
    }

    private fun writeLogin(
        mount: String,
        user: String,
        password: String,
    ) {
        val file = Files.createDirectory(directory.resolve(mount)).resolve(mount)
        Files.writeString(file, """{"username":"$user","password":"$password"}""")
    }

    private fun writeProfile(server: PostgreSQLContainer): Path =
        Files.writeString(
            directory.resolve("profile"),
            """
            {
              "installation_id":"${UUID.randomUUID()}",
              "enrollment_file":"$directory/enrollment",
              "operator_secret_ref":"operator",
              "witness_target":{"kind":"directory","path":"$directory/witness"},
              "metadata_target":{
                "host":"${server.host}","port":${server.firstMappedPort},"database":"${server.databaseName}",
                "schema":"public","credential_ref":"metadata","reader_credential_ref":"metadata-reader"
              }
            }
            """.trimIndent(),
        )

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
        listOf(
            "site_content_stores",
            "sites",
            "site_origins",
            "site_routes",
            "site_editor_shapes",
            "site_static_sizes",
            "site_assets",
            "site_release_assets",
            "site_exposure_grants",
            "site_continuity",
            "site_operations",
        ).forEach { sql.execute("CREATE TABLE $it (id integer)") }
        listOf("pages", "shapes", "page_versions", "shape_versions", "promotion_staged_version", "private_data").forEach {
            sql.execute("CREATE TABLE $it (id integer)")
        }
    }
}
