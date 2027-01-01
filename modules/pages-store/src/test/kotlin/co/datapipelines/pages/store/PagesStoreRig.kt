package co.datapipelines.pages.store

import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.WitnessCoordinates
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.sql.Connection
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID

/** One PostgreSQL 16 content primary, physically distinct from the metadata and witness primaries. */
internal object MatrixContentDb {
    const val DATABASE = "datapipelines_pages_content"
    const val ADMIN = "content_admin"
    const val PASSWORD = "content-password"

    val container: PostgreSQLContainer by lazy {
        PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName(DATABASE)
            .withUsername(ADMIN)
            .withPassword(PASSWORD)
            .withCopyToContainer(ReplicationAccess.script, ReplicationAccess.PATH)
            .also { it.start() }
    }

    val systemIdentifier: String by lazy {
        admin().use { it.single("SELECT system_identifier::text FROM pg_control_system()") }
    }

    fun admin(): Connection = DriverManager.getConnection(container.jdbcUrl, ADMIN, PASSWORD)
}

internal fun Connection.single(sql: String): String =
    createStatement().use { st ->
        st.executeQuery(sql).use { rs ->
            check(rs.next())
            rs.getString(1)
        }
    }

/**
 * The installed operator over one enrolled installation with a content target `t1`, its role logins, a signer and a
 * private archive. Everything a command needs is mounted, so a test varies exactly one input.
 */
internal class PagesStoreRig(
    backend: MatrixWitnessBackend,
    root: Path,
    private val database: PostgreSQLContainer = MatrixContentDb.container,
) : AutoCloseable {
    val shared = database === MatrixMetadataDb.container
    val fx = OperatorMatrixFixture(backend, root)
    val workspace: UUID = UUID.randomUUID()
    val binding: UUID = UUID.randomUUID()
    private val suffix =
        fx.installation
            .toString()
            .replace("-", "")
            .take(8)
    val schema = "cs_$suffix"
    val reader = "cr_$suffix"
    val writer = "cw_$suffix"
    val migrator = "cm_$suffix"
    val replicator = "rp_$suffix"
    private val password = "pw-$suffix"
    val archive: Path = Files.createDirectories(fx.root.resolve("archive"))
    private val signer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val script = ConfirmationScript(fx.profilePath, fx.lockFile)
    val metadataEndpoint = SwitchableEndpoint(MatrixMetadataDb.container.host, MatrixMetadataDb.container.firstMappedPort)
    val contentEndpoint = if (shared) metadataEndpoint else SwitchableEndpoint(database.host, database.firstMappedPort)
    val permits = PermitCoordinator(DirectoryPermitControlStore(fx.root.resolve("permits")))
    val contentSource: String by lazy { admin().use { it.single("SELECT system_identifier::text FROM pg_control_system()") } }
    val metadataSource: String get() = MatrixMetadataDb.systemIdentifier

    private val socket = Files.createTempDirectory("p4-").resolve("helper.sock")
    private val helper = fx.root.resolve("helper.log")
    private val process: Process

    private fun startHelper(): Process {
        val dist = MatrixMetadataDb.repoRoot.toPath().resolve("modules/pages-store/build/install/dp-pages-store")
        val arguments = listOf("serve-receiver", "--socket", socket.toString(), "--allowed-user", System.getProperty("user.name"))
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val command =
            listOf(java, "-Djava.io.tmpdir=${fx.jvmTmp}") + ChildCoverage.options +
                listOf("-cp", "${dist.resolve("lib")}/*", PermitHelperMain::class.java.name) + arguments
        val builder = ProcessBuilder(command)
        builder.environment().clear()
        builder.environment()["PATH"] = System.getenv("PATH")
        builder.environment()["DP_PAGES_PERMIT_CONTROL_DIR"] = fx.root.resolve("permits").toString()
        val child = builder.redirectErrorStream(true).redirectOutput(helper.toFile()).start()
        try {
            repeat(200) {
                if (Files.exists(socket)) return child
                check(child.isAlive) { Files.readString(helper) }
                Thread.sleep(50)
            }
            error("Permit server did not bind")
        } catch (failure: Exception) {
            child.destroyForcibly()
            throw failure
        }
    }

    init {
        fx.metadataAddress = SwitchableEndpoint.HOST to metadataEndpoint.port
        fx.environment += "DP_PAGES_PERMIT_SOCKET" to socket.toString()
        if (!shared) reserve(contentSource, contentEndpoint)
        reserve(metadataSource, metadataEndpoint)
        process = startHelper()
        provisionContentRoles()
        provisionReplication()
        listOf(CredentialPurpose.READER to reader, CredentialPurpose.WRITER to writer, CredentialPurpose.MIGRATOR to migrator)
            .forEach { (purpose, login) -> fx.writeSecret(purpose, purpose.directory, credential(login)) }
        fx.writeSecret(CredentialPurpose.REPLICATION, "replication", credential(replicator))
        val key = Files.createDirectories(fx.secretsDir.resolve(CredentialPurpose.SIGNER.directory)).resolve("signer")
        Files.write(key, signer.private.encoded)
        selectSettlement(null)
        fx.environment += TimeoutEnv.JOB_TIMEOUT_ENV to "60"
        fx.environment += fx.fleetEnvironment()
    }

    val record: EnrollmentRecord get() = RegistryCodec.decode(Files.readAllBytes(fx.registry))

    /** Enrolls through the installed command, then pins the active registry in the operator authority. */
    fun enroll() {
        val result = fx.enrollWithSocket()
        check(result.exitCode == 0) { result.stderr }
        fx.installCustodyExtension()
        repin()
        MatrixMetadataDb.seedWorkspace(workspace)
    }

    /** What the custodian does after each registry change: pin the new registry for the next command. */
    fun repin() = fx.writeActiveAuthority(fx.currentPin(), epoch = 1L)

    fun selectSettlement(
        version: Long?,
        overrides: Map<String, Any?> = emptyMap(),
    ) {
        val target =
            mapOf(
                "host" to SwitchableEndpoint.HOST,
                "port" to contentEndpoint.port.toLong(),
                "database" to database.databaseName,
                "schema" to schema,
                "reader_role" to reader,
                "writer_role" to writer,
                "reader_secret_ref" to CredentialPurpose.READER.directory,
                "writer_secret_ref" to CredentialPurpose.WRITER.directory,
                "replication_secret_ref" to "replication",
            ) + (if (version == null) emptyMap() else mapOf("settlement_version" to version))
        fx.writeProfile(
            mapOf(
                "targets" to mapOf("t1" to target),
                "archive_target" to mapOf("kind" to "directory", "path" to archive.toString()),
                "backup_signer_ref" to "signer",
                "backup_key_id" to "k1",
                "backup_verification_keys" to mapOf("k1" to Base64.getEncoder().encodeToString(signer.public.encoded)),
            ) + overrides,
            mapOf("replication_secret_ref" to "replication"),
        )
    }

    fun migrateVirgin(): CliResult =
        fx.runCli(
            listOf("migrate", "--workspace", "$workspace", "--binding", "$binding", "--target", "t1") + MIGRATOR_ARGS,
        )

    fun migrateRegistered(environment: Map<String, String> = emptyMap()): CliResult =
        fx.runCli(listOf("migrate", "--binding", "$binding") + MIGRATOR_ARGS, environment)

    /** Where the custodian and the command leave a proposal and its approval, beside the registry. */
    fun sidecar(name: String): Path = fx.registry.resolveSibling("${fx.registry.fileName}.migration-$name.json")

    fun contentLogin(login: String) = StoreLogin(login, password.toCharArray())

    fun contentConnection(login: String): Connection = DriverManager.getConnection(database.jdbcUrl, login, password)

    fun admin(): Connection = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)

    /** The deployment's own capacity record. It names the address before any command may contact it. */
    private fun reserve(
        source: String,
        endpoint: SwitchableEndpoint,
    ) = permits.provision(
        SourceReservation(source, 1L, 14, 3, 8, 2, allowedAliases = listOf(SourceAlias.of(SwitchableEndpoint.HOST, endpoint.port))),
    )

    private fun credential(login: String) = mapOf("username" to login, "password" to password)

    private fun provisionContentRoles() {
        admin().use { db ->
            db.createStatement().use { st ->
                listOf(migrator, reader, writer).forEach { st.execute("CREATE ROLE \"$it\" LOGIN PASSWORD '$password'") }
                st.execute("GRANT CREATE ON DATABASE \"${database.databaseName}\" TO \"$migrator\"")
                st.execute(
                    "DO \$\$ BEGIN CREATE ROLE dp_settlement_runtime NOLOGIN; EXCEPTION WHEN duplicate_object THEN NULL; END \$\$",
                )
                st.execute("GRANT dp_settlement_runtime TO \"$writer\"")
            }
        }
    }

    private fun provisionReplication() {
        val primary = if (shared) listOf(::admin) else listOf(::admin, MatrixMetadataDb::adminConnection)
        primary.forEach { connect ->
            val connection = connect()
            connection.use { db ->
                db.createStatement().use { st ->
                    st.execute("CREATE ROLE \"$replicator\" LOGIN REPLICATION PASSWORD '$password'")
                    st.execute("GRANT pg_monitor TO \"$replicator\"")
                    st.execute("GRANT EXECUTE ON FUNCTION pg_catalog.pg_switch_wal() TO \"$replicator\"")
                }
            }
        }
    }

    /** Drops this installation's content so the next one starts from the primary's own shared objects. */
    override fun close() {
        process.destroy()
        if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        Files.deleteIfExists(socket)
        Files.deleteIfExists(socket.parent)
        runCatching {
            admin().use { db ->
                db.createStatement().use { st ->
                    st.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE")
                    st.execute("DROP SCHEMA IF EXISTS dp_settlement CASCADE")
                    st.execute("REVOKE dp_settlement_runtime FROM \"$writer\"")
                }
            }
        }
        if (!shared) contentEndpoint.close()
        metadataEndpoint.close()
        fx.close()
    }

    companion object {
        val MIGRATOR_ARGS = listOf("--migrator-secret-ref", CredentialPurpose.MIGRATOR.directory)

        fun document(result: CliResult): Map<String, Any?> = WitnessCoordinates.document(result.stdout.trim().toByteArray())
    }
}
