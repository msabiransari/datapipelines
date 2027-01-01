package co.datapipelines.application.pages

import co.datapipelines.application.TestRepoFiles
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The witness schema, its extension and the three separate logins of one PostgreSQL installation. */
internal class CustodyPostgres(
    private val identity: WitnessIdentity,
    suffix: String,
) : AutoCloseable {
    val base = "cr_$suffix"
    val extension = "${base}_custody_v1"
    val owner = "cr_o_$suffix"
    val runtime = "cr_r_$suffix"
    val operator = "cr_c_$suffix"
    val location = WitnessLocation.Postgres(server.host, server.firstMappedPort, server.databaseName, base)

    fun <T> connect(
        login: String,
        block: (Connection) -> T,
    ): T = DriverManager.getConnection(server.jdbcUrl, login, if (login == server.username) server.password else PASSWORD).use(block)

    fun <T> asOwner(block: (Connection) -> T): T = connect(owner, block)

    fun execute(
        login: String,
        sql: String,
    ) = connect(login) { db -> db.createStatement().use { it.execute(sql) } }

    fun count(
        table: String,
        where: String = "true",
    ): Long = checkNotNull(admin.queryForObject("""SELECT count(*) FROM "$extension".$table WHERE $where""", Long::class.java))

    /** The roles and the shipped base schema, before any history. */
    fun bootstrap() {
        listOf(owner, runtime, operator).forEach { admin.execute("""CREATE ROLE "$it" LOGIN PASSWORD '$PASSWORD'""") }
        admin.execute("""GRANT CREATE ON DATABASE "${server.databaseName}" TO "$owner"""")
        execute(
            owner,
            TestRepoFiles
                .read("$RESOURCES/v1/bootstrap.sql")
                .replace("\${witnessSchema}", base)
                .replace("\${witnessRuntime}", runtime)
                .replace("\${witnessOperator}", operator)
                .replace("\${installation}", identity.installation.toString())
                .replace("\${witness}", identity.witness.toString()),
        )
    }

    /** The shipped custody-v1 extension; its cutover is the head at this moment. */
    fun installCustody() =
        asOwner { db ->
            db.autoCommit = false
            db.createStatement().use {
                it.execute(TestRepoFiles.read("$RESOURCES/custody-v1/install.sql"))
                it.execute(TestRepoFiles.read("$RESOURCES/custody-v1/verify.sql"))
            }
            db.commit()
        }

    fun source(login: String) = DriverManagerDataSource(server.jdbcUrl, login, PASSWORD)

    fun pin(login: String): PrimaryWitnessPin =
        PrimaryWitnessPin(identity, location, systemIdentifier, login, login == operator, setOf(OTHER_SYSTEM))

    override fun close() {
        admin.execute("""DROP SCHEMA IF EXISTS "$extension" CASCADE""")
        admin.execute("""DROP SCHEMA IF EXISTS "$base" CASCADE""")
        listOf(runtime, operator, owner).forEach { role ->
            admin.execute("""DROP OWNED BY "$role" CASCADE""")
            admin.execute("""DROP ROLE "$role"""")
        }
    }

    companion object {
        const val PASSWORD = "custody-rig"
        const val OTHER_SYSTEM = "9999999999999999999"
        private const val RESOURCES = "modules/pages-store/src/main/resources/witness"
        private const val HOME = "/var/lib/postgresql"
        private const val OPENSSL_SECONDS = 30L

        /** The server's own certificate; a serving peer trusts exactly this one. */
        val certificate: Path get() = tls.resolve("server.crt")

        private val tls: Path by lazy {
            Files.createTempDirectory("dp-custody-tls-").toRealPath().also { directory ->
                val request =
                    "req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=localhost " +
                        "-addext subjectAltName=DNS:localhost,IP:127.0.0.1 -keyout server.key -out server.crt"
                val process =
                    ProcessBuilder(listOf("openssl") + request.split(" "))
                        .directory(directory.toFile())
                        .redirectErrorStream(true)
                        .start()
                val output = process.inputStream.bufferedReader().readText()
                check(process.waitFor(OPENSSL_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0) { "openssl failed: $output" }
            }
        }

        val server: PostgreSQLContainer by lazy {
            PostgreSQLContainer("postgres:16-alpine")
                .withCopyFileToContainer(MountableFile.forHostPath(certificate), "/tmp/tls/server.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(tls.resolve("server.key")), "/tmp/tls/server.key")
                .withCommand(
                    "sh",
                    "-c",
                    "install -o postgres -g postgres -m 600 /tmp/tls/server.crt /tmp/tls/server.key $HOME/ && " +
                        "exec docker-entrypoint.sh postgres -c fsync=on -c synchronous_commit=on -c full_page_writes=on " +
                        "-c ssl=on -c ssl_cert_file=$HOME/server.crt -c ssl_key_file=$HOME/server.key",
                ).apply { start() }
        }
        val admin: JdbcTemplate by lazy {
            JdbcTemplate(DriverManagerDataSource(server.jdbcUrl, server.username, server.password))
        }
        val systemIdentifier: String by lazy {
            checkNotNull(
                admin.queryForObject("SELECT system_identifier::text FROM pg_catalog.pg_control_system()", String::class.java),
            )
        }

        fun suffix(): String =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(SUFFIX_LENGTH)

        private const val SUFFIX_LENGTH = 12
    }
}
