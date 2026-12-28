package co.datapipelines.application.pages

import co.datapipelines.application.TestRepoFiles
import co.datapipelines.pages.witness.DirectoryRuntime
import co.datapipelines.pages.witness.DirectoryTransitionWriter
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspaceAuthority
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** One installation's journal as the writer under test reaches it, beside the direct access of a peer and of its operator. */
internal class ConfirmationWitness(
    val location: WitnessLocation,
    /** Fields that only this kind of location adds to the serving receipt. */
    val receipt: Map<String, Any>,
    val replay: ((WitnessEntry) -> Unit) -> WitnessHead,
    val append: (WitnessHead, Long, WitnessKind, ByteArray) -> WitnessHead,
    val peer: WorkspaceAuthority,
    val provision: (Long, ByteArray) -> WitnessHead,
    private val custody: (WitnessHead, Long, WitnessKind, ByteArray) -> WitnessHead,
    private val closing: () -> Unit = {},
) : AutoCloseable {
    fun head(): WitnessHead = replay {}

    /** The operator retires the installation under the next fence. */
    fun retire() {
        val head = head()
        custody(head, head.fence + 1, WitnessKind.RETIRE, "retired".toByteArray())
    }

    override fun close() = closing()

    /** What a writer reaches its witness through. */
    enum class Transport(
        val open: (WitnessIdentity) -> ConfirmationWitness,
    ) {
        /** The journal itself, without the host service in between. */
        DIRECT(::direct),

        /** The production directory client and the host service behind its socket. */
        SERVICE(::service),

        /** The production PostgreSQL client. */
        POSTGRES(PostgresWitnessServer::open),
    }

    companion object {
        /** A socket path has to stay short, so the journal cannot live under the test's own directory. */
        private fun journal(): Path {
            val root = Files.createTempDirectory(Path.of("/tmp"), "p3-").toRealPath()
            Files.createFile(root.resolve("writer.lock"))
            return root
        }

        private fun direct(identity: WitnessIdentity): ConfirmationWitness {
            val root = journal()
            val history = DirectoryWitness(root, identity)
            return ConfirmationWitness(
                WitnessLocation.Directory(root),
                emptyMap(),
                history::replay,
                history::advance,
                WorkspaceAuthority(history),
                history::provision,
                history::advance,
            ) { root.toFile().deleteRecursively() }
        }

        private fun service(identity: WitnessIdentity): ConfirmationWitness {
            val root = journal()
            val location = WitnessLocation.Directory(root)
            val history = DirectoryWitness(root, identity)
            val client = DirectoryRuntime(location, identity)
            var service: DirectoryTransitionWriter? = null
            return ConfirmationWitness(
                location,
                emptyMap(),
                client::replay,
                { expected, fence, kind, body ->
                    // The host service verifies the journal when it starts, so it can only start over a provisioned one.
                    val host = service ?: DirectoryTransitionWriter(location, identity, Files.getOwner(root).name).also { service = it }
                    val served = CompletableFuture.supplyAsync(host::serveOne)
                    try {
                        client.advance(expected, fence, kind, body)
                    } finally {
                        served.join()
                    }
                },
                WorkspaceAuthority(history),
                history::provision,
                history::advance,
            ) {
                service?.close()
                root.toFile().deleteRecursively()
            }
        }
    }
}

/** One independent PostgreSQL primary for this module's witness suites; every installation gets a schema of its own. */
internal object PostgresWitnessServer {
    private const val RUNTIME = "pages_runtime_test"
    private const val OPERATOR = "pages_operator_test"
    private const val OWNER = "pages_deployer_test"
    private const val PARTICIPANT = "123"
    private val credentials = UUID.randomUUID().toString()

    private val server: PostgreSQLContainer by lazy {
        PostgreSQLContainer("postgres:16-alpine")
            .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on", "-c", "synchronous_commit=on")
            .also {
                it.start()
                provision(it)
            }
    }

    private val system: String by lazy {
        login(server.username).connection.use { db ->
            db.createStatement().executeQuery("SELECT system_identifier FROM pg_control_system()").use { rows ->
                check(rows.next())
                rows.getString(1)
            }
        }
    }

    fun open(identity: WitnessIdentity): ConfirmationWitness {
        val schema = "w" + identity.witness.toString().replace("-", "")
        install(schema, identity)
        val location = WitnessLocation.Postgres(server.host, server.firstMappedPort, server.databaseName, schema)

        fun client(name: String) =
            PostgresWitness(login(name), PrimaryWitnessPin(identity, location, system, name, name == OPERATOR, setOf(PARTICIPANT)))

        val runtime = client(RUNTIME)
        val operator = client(OPERATOR)
        return ConfirmationWitness(
            location,
            mapOf("system_identifier" to system, "participant_primaries" to listOf(PARTICIPANT), "role" to RUNTIME),
            runtime::replay,
            runtime::advance,
            WorkspaceAuthority(client(RUNTIME)),
            operator::provision,
            operator::advance,
        )
    }

    private fun provision(started: PostgreSQLContainer) {
        login(started.username, started).connection.use { db ->
            db.createStatement().use { sql ->
                sql.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
                listOf(RUNTIME, OPERATOR, OWNER).forEach { role ->
                    sql.execute("CREATE ROLE $role LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD '$credentials'")
                }
                sql.execute("GRANT CREATE ON DATABASE \"${started.databaseName}\" TO $OWNER")
                sql.execute("GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO $OWNER")
            }
        }
    }

    private fun install(
        schema: String,
        identity: WitnessIdentity,
    ) {
        val bindings =
            mapOf(
                "witnessSchema" to schema,
                "witnessRuntime" to RUNTIME,
                "witnessOperator" to OPERATOR,
                "installation" to identity.installation.toString(),
                "witness" to identity.witness.toString(),
            )
        val bootstrap = TestRepoFiles.read("modules/pages-store/src/main/resources/witness/v1/bootstrap.sql")
        val script = bindings.entries.fold(bootstrap) { sql, (key, value) -> sql.replace("\${$key}", value) }
        login(OWNER).connection.use { db -> db.createStatement().use { it.execute(script) } }
    }

    private fun login(
        name: String,
        target: PostgreSQLContainer = server,
    ) = PGSimpleDataSource().apply {
        setURL(target.jdbcUrl)
        user = name
        password = if (name == target.username) target.password else credentials
    }
}
