package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryReadback
import co.datapipelines.pages.witness.DirectoryRuntime
import co.datapipelines.pages.witness.DirectoryTransitionWriter
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.PostgresCustodyExtension
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.ServingAdmission
import co.datapipelines.pages.witness.ServingReceipt
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessCustodyWriter
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import com.sun.jdi.Bootstrap
import com.sun.jdi.event.BreakpointEvent
import com.sun.jdi.event.ClassPrepareEvent
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.images.builder.Transferable
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.MountableFile
import java.io.File
import java.net.ServerSocket
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class MatrixWitnessBackend { DIRECTORY, POSTGRES }

internal data class CliResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

/** Shared migrated metadata PostgreSQL container for the installed-operator matrix. */
internal object MatrixMetadataDb {
    private const val DATABASE = "datapipelines_pages_store_matrix"
    private const val ADMIN = "dp"
    private const val PASSWORD = "dp"
    const val RUNTIME = "dp_runtime"
    const val MIGRATOR = "dp_migrator"

    val repoRoot: File by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        requireNotNull(dir) { "Could not locate repository root" }
    }

    val container: PostgreSQLContainer by lazy {
        PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName(DATABASE)
            .withUsername(ADMIN)
            .withPassword(PASSWORD)
            .withCopyToContainer(ReplicationAccess.script, ReplicationAccess.PATH)
            .also(::migrate)
    }

    val systemIdentifier: String by lazy {
        DriverManager.getConnection(container.jdbcUrl, ADMIN, PASSWORD).use { db ->
            db.createStatement().use { st ->
                st.executeQuery("SELECT system_identifier::text FROM pg_control_system()").use { rs ->
                    check(rs.next())
                    rs.getString(1)
                }
            }
        }
    }

    fun adminConnection(): Connection = DriverManager.getConnection(container.jdbcUrl, ADMIN, PASSWORD)

    fun runtimeConnection(): Connection = DriverManager.getConnection(container.jdbcUrl, RUNTIME, PASSWORD)

    fun resetOperationalTables() {
        adminConnection().use { db ->
            db.createStatement().use { st ->
                st.execute(
                    "TRUNCATE TABLE public.site_operations, public.site_continuity, " +
                        "public.sites, public.site_content_stores CASCADE",
                )
            }
        }
    }

    fun seedWorkspace(id: UUID) {
        adminConnection().use { db ->
            db
                .prepareStatement(
                    "INSERT INTO public.workspaces(id, name, display_name) VALUES (?, ?, 'Matrix') ON CONFLICT DO NOTHING",
                ).use { ps ->
                    ps.setObject(1, id)
                    ps.setString(2, "ws-$id")
                    ps.executeUpdate()
                }
        }
    }

    private fun migrate(pg: PostgreSQLContainer) {
        pg.start()
        provisionLogins(pg)
        DriverManager.getConnection(pg.jdbcUrl, MIGRATOR, PASSWORD).use { db ->
            val dir = File(repoRoot, "modules/app/src/main/resources/db/migration")
            val pattern = Regex("""^V(\d+)__.*\.sql$""")
            val scripts =
                dir
                    .listFiles { f -> f.isFile && f.name.endsWith(".sql") }
                    .orEmpty()
                    .map { f -> pattern.matchEntire(f.name)!!.groupValues[1].toInt() to f }
                    .sortedBy { it.first }
            scripts.forEach { (_, file) ->
                db.createStatement().use { it.execute(file.readText().replace("\${runtimeRole}", RUNTIME)) }
            }
        }
    }

    private fun provisionLogins(pg: PostgreSQLContainer) {
        DriverManager.getConnection(pg.jdbcUrl, ADMIN, PASSWORD).use { db ->
            fun set(
                key: String,
                value: String,
            ) = db.prepareStatement("SELECT set_config(?, ?, false)").use {
                it.setString(1, "dp.$key")
                it.setString(2, value)
                it.execute()
            }
            set("kind", "application")
            set("password", PASSWORD)
            listOf(RUNTIME, MIGRATOR).forEach { login ->
                set("login", login)
                db.createStatement().use { it.execute(File(repoRoot, "deploy/postgres/login.sql").readText()) }
            }
            set("owner", MIGRATOR)
            db.createStatement().use { it.execute(File(repoRoot, "deploy/postgres/ownership.sql").readText()) }
        }
    }
}

/** The stock image admits no remote replication client. Every participant primary of this rig does. */
internal object ReplicationAccess {
    const val PATH = "/docker-entrypoint-initdb.d/10-replication.sh"
    val script: Transferable = Transferable.of("echo 'host replication all all scram-sha-256' >> \"\$PGDATA/pg_hba.conf\"\n", 0b111_101_101)
}

/** TLS-enabled PostgreSQL 16 witness primary shared across the matrix's POSTGRES runs. */
internal object MatrixWitnessDb {
    private const val DATABASE = "dp_matrix_witness"
    private const val ADMIN = "witness_admin"
    private const val PASSWORD = "witness-password"

    private val tlsDir: Path by lazy { generateTls() }
    val caCert: Path get() = tlsDir.resolve("ca.crt")

    val container: PostgreSQLContainer by lazy {
        val dir = tlsDir
        PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName(DATABASE)
            .withUsername(ADMIN)
            .withPassword(PASSWORD)
            .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("server.crt")), "/tmp/tls/server.crt")
            .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("server.key")), "/tmp/tls/server.key")
            .withCommand(
                "sh",
                "-c",
                "cp /tmp/tls/server.crt /tmp/tls/server.key /var/lib/postgresql/ && " +
                    "chown postgres:postgres /var/lib/postgresql/server.crt /var/lib/postgresql/server.key && " +
                    "chmod 600 /var/lib/postgresql/server.key && " +
                    "exec docker-entrypoint.sh postgres -c fsync=on -c full_page_writes=on -c synchronous_commit=on " +
                    "-c ssl=on -c ssl_cert_file=/var/lib/postgresql/server.crt -c ssl_key_file=/var/lib/postgresql/server.key",
            ).also { it.start() }
    }

    val systemIdentifier: String by lazy {
        DriverManager.getConnection(container.jdbcUrl, ADMIN, PASSWORD).use { db ->
            db.createStatement().use { st ->
                st.executeQuery("SELECT system_identifier::text FROM pg_control_system()").use { rs ->
                    check(rs.next())
                    rs.getString(1)
                }
            }
        }
    }

    fun provisionSchema(
        schema: String,
        identity: WitnessIdentity,
        owner: String,
        operator: String,
        runtime: String,
        secret: String,
    ) {
        DriverManager.getConnection(container.jdbcUrl, ADMIN, PASSWORD).use { db ->
            db.createStatement().use { st ->
                st.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
                listOf(owner, operator, runtime).forEach { role ->
                    st.execute("CREATE ROLE \"$role\" LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD '$secret'")
                }
                st.execute("GRANT CREATE ON DATABASE \"$DATABASE\" TO \"$owner\"")
                st.execute("GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO \"$owner\"")
            }
        }
        val raw =
            requireNotNull(MatrixWitnessDb::class.java.getResourceAsStream("/witness/v1/bootstrap.sql"))
                .use { it.readBytes().decodeToString() }
        val sql =
            mapOf(
                "witnessSchema" to schema,
                "witnessRuntime" to runtime,
                "witnessOperator" to operator,
                "installation" to identity.installation.toString(),
                "witness" to identity.witness.toString(),
            ).entries.fold(raw) { acc, (k, v) -> acc.replace("\${$k}", v) }
        DriverManager.getConnection(container.jdbcUrl, owner, secret).use { db ->
            db.createStatement().use { it.execute(sql) }
        }
    }

    fun admin(): Connection = DriverManager.getConnection(container.jdbcUrl, ADMIN, PASSWORD)

    /** A witness database holds one installation, so the next one needs this one gone. */
    fun dropSchema(schema: String) {
        DriverManager.getConnection(container.jdbcUrl, ADMIN, PASSWORD).use { db ->
            db.createStatement().use { it.execute("DROP SCHEMA IF EXISTS \"${schema}_custody_v1\", \"$schema\" CASCADE") }
        }
    }

    private fun generateTls(): Path {
        val dir = Files.createTempDirectory("dp-matrix-tls-").toRealPath()
        val ext =
            Files.writeString(
                dir.resolve("san.cnf"),
                "[v3_req]\nsubjectAltName=DNS:localhost,IP:127.0.0.1\n",
            )
        runOpenssl(
            dir,
            "req",
            "-x509",
            "-newkey",
            "rsa:2048",
            "-nodes",
            "-days",
            "2",
            "-subj",
            "/CN=dp-matrix-ca",
            "-keyout",
            "ca.key",
            "-out",
            "ca.crt",
        )
        runOpenssl(dir, "req", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=localhost", "-keyout", "server.key", "-out", "server.csr")
        runOpenssl(
            dir,
            "x509",
            "-req",
            "-in",
            "server.csr",
            "-CA",
            "ca.crt",
            "-CAkey",
            "ca.key",
            "-CAcreateserial",
            "-out",
            "server.crt",
            "-days",
            "2",
            "-extfile",
            ext.toString(),
            "-extensions",
            "v3_req",
        )
        return dir
    }

    private fun runOpenssl(
        dir: Path,
        vararg args: String,
    ) {
        val process = ProcessBuilder(listOf("openssl") + args.toList()).directory(dir.toFile()).redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "openssl failed: $out" }
    }
}

/** Complete isolated installed-CLI fixture for one backend run of [PagesOperatorMatrixTest]. */
internal class OperatorMatrixFixture(
    val backend: MatrixWitnessBackend,
    rawRoot: Path,
) : AutoCloseable {
    val root: Path = rawRoot.toRealPath()
    private val shortTmp: Path = Files.createTempDirectory(Path.of("/tmp"), "dpm-").toRealPath()
    val installation: UUID = UUID.randomUUID()
    val witnessId: UUID = UUID.randomUUID()
    val identity = WitnessIdentity(installation, witnessId)
    val operatorRef = "matrix_op"
    val secretsDir: Path = Files.createDirectories(root.resolve("secrets"))
    val operatorHome: Path = Files.createDirectories(root.resolve("home"))
    val jvmTmp: Path = Files.createDirectories(root.resolve("jvm-tmp"))
    val lockDir: Path =
        Files.createDirectories(root.resolve("lock")).also {
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------"))
        }
    val lockFile: Path = lockDir.resolve("enrollment.lock")
    val registry: Path = root.resolve("enrollment.json")
    val peer1: Path = Files.createDirectories(root.resolve("peer1")).resolve("enrollment.json")
    val peer2: Path = Files.createDirectories(root.resolve("peer2")).resolve("enrollment.json")
    val profilePath: Path = root.resolve("profile.json")
    val environment = mutableMapOf<String, String>()

    /** The address the operator profile names for the metadata primary. A recovery test puts its own endpoint here. */
    var metadataAddress: Pair<String, Int> = MatrixMetadataDb.container.host to MatrixMetadataDb.container.firstMappedPort
    val fleetFile: Path = root.resolve("fleet.json")
    val historyDir: Path = Files.createDirectories(shortTmp.resolve("w"))
    val pgSchema = "mw_${installation.toString().replace("-", "").take(12)}"
    val pgOwner = "ow_${installation.toString().replace("-", "").take(10)}"
    val pgOperator = "op_${installation.toString().replace("-", "").take(10)}"
    val pgRuntime = "rt_${installation.toString().replace("-", "").take(10)}"
    val pgSecret = "pw-${UUID.randomUUID().toString().take(8)}"

    private var dirWriter: DirectoryTransitionWriter? = null
    private val dirWriterPool = Executors.newSingleThreadExecutor()
    private val runScript: Path =
        MatrixMetadataDb.repoRoot.toPath().resolve("modules/pages-store/src/test/resources/operator-matrix/run-operator.sh")
    private val custodyScript: Path = MatrixMetadataDb.repoRoot.toPath().resolve("deploy/pages/custody.sh")
    private val distHome: Path = MatrixMetadataDb.repoRoot.toPath().resolve("modules/pages-store/build/install/dp-pages-store")

    val location: WitnessLocation =
        when (backend) {
            MatrixWitnessBackend.DIRECTORY -> {
                WitnessLocation.Directory(historyDir)
            }

            MatrixWitnessBackend.POSTGRES -> {
                WitnessLocation.Postgres(
                    MatrixWitnessDb.container.host,
                    MatrixWitnessDb.container.firstMappedPort,
                    MatrixWitnessDb.container.databaseName,
                    pgSchema,
                )
            }
        }

    init {
        MatrixMetadataDb.resetOperationalTables()
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
        Files.setPosixFilePermissions(shortTmp, PosixFilePermissions.fromString("rwx------"))
        Files.setPosixFilePermissions(historyDir, PosixFilePermissions.fromString("rwx------"))
        val buildCaps = requireNotNull(javaClass.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
        Files.write(fleetFile, buildCaps)
        writeSecret(CredentialPurpose.METADATA, "meta_op", mapOf("username" to MatrixMetadataDb.RUNTIME, "password" to "dp"))
        if (backend == MatrixWitnessBackend.DIRECTORY) {
            Files.createFile(historyDir.resolve("writer.lock"))
        } else {
            MatrixWitnessDb.provisionSchema(pgSchema, identity, pgOwner, pgOperator, pgRuntime, pgSecret)
            writeSecret(CredentialPurpose.WITNESS, "witness_op", mapOf("username" to pgOperator, "password" to pgSecret))
            val pgTls = Files.createDirectories(operatorHome.resolve(".postgresql"))
            Files.copy(MatrixWitnessDb.caCert, pgTls.resolve("root.crt"))
            Files.setPosixFilePermissions(pgTls.resolve("root.crt"), PosixFilePermissions.fromString("rw-------"))
        }
        writeProfile()
        writeVirginAuthority(epoch = 1L)
    }

    fun writeSecret(
        purpose: CredentialPurpose,
        ref: String,
        fields: Map<String, Any?>,
    ) {
        val dir = Files.createDirectories(secretsDir.resolve(purpose.directory))
        val target = dir.resolve(ref)
        Files.write(target, WitnessCoordinates.encode(fields))
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"))
    }

    fun writeVirginAuthority(epoch: Long) = writeAuthority(history = "virgin", pin = null, epoch = epoch)

    fun writeActiveAuthority(
        pin: RegistryPin,
        epoch: Long,
    ) = writeAuthority(history = "enrolled", pin = pin, epoch = epoch)

    fun writeAuthority(
        history: String,
        pin: RegistryPin?,
        epoch: Long,
        admission: Long = 1L,
    ) {
        val witnessPin =
            mutableMapOf<String, Any?>(
                "installation_id" to installation.toString(),
                "witness_id" to witnessId.toString(),
                "witness_target" to WitnessCoordinates.fields(location),
            )
        if (backend == MatrixWitnessBackend.POSTGRES) {
            witnessPin["system_identifier"] = MatrixWitnessDb.systemIdentifier
            witnessPin["participant_primaries"] = listOf(MatrixMetadataDb.systemIdentifier)
            witnessPin["role"] = pgOperator
        }
        val fields =
            mutableMapOf<String, Any?>(
                "format" to 1L,
                "history" to history,
                "generation" to pin?.generation,
                "digest" to pin?.digest,
                "epoch" to epoch,
                "admission" to admission,
                "fenced" to true,
                "enrollment_file" to registry.toString(),
                "peers" to listOf(peer1.toString(), peer2.toString()),
                "witness_pin" to witnessPin,
            )
        if (backend == MatrixWitnessBackend.POSTGRES) fields["serving_role"] = pgRuntime
        writeSecret(CredentialPurpose.OPERATOR, operatorRef, fields)
    }

    fun publishPeerReceipts(
        pin: RegistryPin,
        epoch: Long,
        admission: Long = 1L,
    ) {
        val witnessPin =
            mutableMapOf<String, Any?>(
                "installation_id" to installation.toString(),
                "witness_id" to witnessId.toString(),
                "witness_target" to WitnessCoordinates.fields(location),
            )
        if (backend == MatrixWitnessBackend.POSTGRES) {
            witnessPin["system_identifier"] = MatrixWitnessDb.systemIdentifier
            witnessPin["participant_primaries"] = listOf(MatrixMetadataDb.systemIdentifier)
            witnessPin["role"] = pgRuntime
        }
        val bytes =
            WitnessCoordinates.encode(
                witnessPin +
                    mapOf(
                        "format" to 1L,
                        "epoch" to epoch,
                        "admission" to admission,
                        "generation" to pin.generation,
                        "digest" to pin.digest,
                    ),
            )
        listOf(peer1, peer2).forEach { peer -> Files.write(peer.resolveSibling("${peer.fileName}.admission"), bytes) }
    }

    fun writeIsolationEvidence(
        pin: RegistryPin,
        receiptId: UUID = UUID.randomUUID(),
        revoked: Boolean = true,
    ) {
        writeSecret(
            CredentialPurpose.OPERATOR,
            "${operatorRef}_retirement",
            mapOf(
                "format" to 1L,
                "installation_id" to installation.toString(),
                "generation" to pin.generation,
                "digest" to pin.digest,
                "operator" to operatorRef,
                "epoch" to 1L,
                "admission" to 1L,
                "blocked_ingress" to true,
                "quarantined" to true,
                "writer_access_revoked" to revoked,
                "isolated_peers" to listOf(peer1.toString(), peer2.toString()),
                "isolated_bindings" to emptyList<String>(),
                "receipt_id" to receiptId.toString(),
                "verified_at" to "2026-12-28T00:00:00Z",
                "evidence_ref" to "matrix-isolation-ref",
                "reason" to "matrix retirement test",
            ),
        )
    }

    fun removeIsolationEvidence() {
        Files.deleteIfExists(secretsDir.resolve("operator/${operatorRef}_retirement"))
    }

    fun runCli(
        argv: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
        javaOptsExtra: String = "",
        limitSeconds: Long = CLI_LIMIT_SECONDS,
    ): CliResult {
        val process = startCli(argv, extraEnv, javaOptsExtra)
        return finishCli(process, limitSeconds)
    }

    fun startCli(
        argv: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
        javaOptsExtra: String = "",
    ): Process {
        val cmd = listOf("bash", runScript.toString(), custodyScript.toString(), secretsDir.toString()) + argv
        val pb = ProcessBuilder(cmd)
        val env = pb.environment()
        env.keys.retainAll(setOf("PATH", "JAVA_HOME"))
        env["HOME"] = operatorHome.toString()
        env["PAGES_STORE_HOME"] = distHome.toString()
        env["DP_PAGES_STORE_PROFILE"] = profilePath.toString()
        env["DP_PAGES_CUSTODY_LOCK_FILE"] = lockFile.toString()
        val opts =
            (listOf("-Djava.io.tmpdir=$jvmTmp", "-Duser.home=$operatorHome", javaOptsExtra) + ChildCoverage.options)
                .filter { it.isNotBlank() }
                .joinToString(" ")
        env["JAVA_OPTS"] = opts
        env.putAll(environment)
        env.putAll(extraEnv)
        return pb.start().also { it.outputStream.close() }
    }

    fun finishCli(
        process: Process,
        limitSeconds: Long = CLI_LIMIT_SECONDS,
    ): CliResult {
        try {
            check(process.waitFor(limitSeconds, TimeUnit.SECONDS)) { "CLI timed out" }
            val out = process.inputStream.readAllBytes().decodeToString()
            val err = process.errorStream.readAllBytes().decodeToString()
            return CliResult(process.exitValue(), out, err)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    fun enrollWithSocket(extraEnv: Map<String, String> = emptyMap()): CliResult {
        val sockDir = Files.createDirectories(shortTmp.resolve("s-${UUID.randomUUID().toString().take(6)}"))
        Files.setPosixFilePermissions(sockDir, PosixFilePermissions.fromString("rwx------"))
        val socket = sockDir.resolve("enroll.sock")
        val fleetBytes = Files.readAllBytes(fleetFile)
        val fleetEnv =
            mapOf(
                "DP_PAGES_ENROLLMENT_SOCKET" to socket.toString(),
                "DP_PAGES_FLEET_CAPABILITIES_FILE" to fleetFile.toString(),
                "DP_PAGES_FLEET_CAPABILITIES_SHA256" to sha256(fleetBytes),
            ) + extraEnv
        ServerSocketChannel.open(UNIX).use { listener ->
            listener.bind(UnixDomainSocketAddress.of(socket))
            val pool = Executors.newSingleThreadExecutor()
            try {
                val responder =
                    pool.submit {
                        listener.accept().use { ch ->
                            val req = Channels.newInputStream(ch).readNBytes(1025)
                            val payload =
                                WitnessCoordinates.encode(
                                    WitnessCoordinates.document(req) +
                                        mapOf(
                                            "required_ids" to emptyList<String>(),
                                            "schema_floors" to emptyMap<String, Long>(),
                                            "writer_floors" to emptyMap<String, Long>(),
                                            "active_pins" to emptyList<String>(),
                                            "rollback_pins" to emptyList<String>(),
                                        ),
                                )
                            Channels.newOutputStream(ch).write(payload + "\n${sha256(payload)}\n".toByteArray())
                        }
                    }
                val result = runCli(listOf("enroll", "--installation", installation.toString()), fleetEnv)
                if (result.exitCode == 0) responder.get(5, TimeUnit.SECONDS) else responder.cancel(true)
                return result
            } finally {
                pool.shutdownNow()
                Files.deleteIfExists(socket)
                Files.deleteIfExists(sockDir)
            }
        }
    }

    fun startDirectoryWriterIfNeeded() {
        if (backend != MatrixWitnessBackend.DIRECTORY || dirWriter != null) return
        val user = System.getProperty("user.name")
        val writer = DirectoryTransitionWriter(location as WitnessLocation.Directory, identity, user)
        dirWriter = writer
        dirWriterPool.submit {
            while (!Thread.currentThread().isInterrupted) {
                if (!runCatching { writer.serveOne() }.getOrDefault(false)) break
            }
        }
    }

    /** The witness service of another account takes the socket over. */
    fun stopDirectoryWriter() {
        dirWriter?.close()
        dirWriter = null
    }

    /** The custody extension an operator installs once the witness holds its enrollment. The directory form needs none. */
    fun installCustodyExtension() {
        if (backend == MatrixWitnessBackend.DIRECTORY) return
        DriverManager.getConnection(MatrixWitnessDb.container.jdbcUrl, pgOwner, pgSecret).use { db ->
            listOf("install.sql", "verify.sql").forEach { name ->
                val sql = requireNotNull(javaClass.getResourceAsStream("/witness/custody-v1/$name")).use { it.readBytes().decodeToString() }
                db.createStatement().use { it.execute(sql) }
            }
        }
    }

    /** The custody port of one serving peer. The directory form acts through its own extension. */
    fun reconciliationPort(): WitnessReconciliationPort =
        when (backend) {
            MatrixWitnessBackend.DIRECTORY -> {
                DirectoryCustodyExtension(historyDir, identity)
            }

            MatrixWitnessBackend.POSTGRES -> {
                val (source, pin) = postgresAccess(pgRuntime, custodian = false)
                PostgresCustodyExtension(source, pin)
            }
        }

    /** The witness as the host operator holds it. */
    fun custodyAuthority(): WorkspaceAuthority =
        when (backend) {
            MatrixWitnessBackend.DIRECTORY -> WorkspaceAuthority(DirectoryWitness(historyDir, identity))
            MatrixWitnessBackend.POSTGRES -> WorkspaceAuthority(postgresWitness(pgOperator, custodian = true))
        }

    fun custodyWriter(): WitnessCustodyWriter =
        when (backend) {
            MatrixWitnessBackend.DIRECTORY -> {
                DirectoryCustodyExtension(historyDir, identity)
            }

            MatrixWitnessBackend.POSTGRES -> {
                val (source, pin) = postgresAccess(pgOperator, custodian = true)
                PostgresCustodyExtension(source, pin)
            }
        }

    fun fleetEnvironment(): Map<String, String> =
        mapOf(
            "DP_PAGES_FLEET_CAPABILITIES_FILE" to fleetFile.toString(),
            "DP_PAGES_FLEET_CAPABILITIES_SHA256" to sha256(Files.readAllBytes(fleetFile)),
        )

    fun runtimeAuthority(): WorkspaceAuthority =
        when (backend) {
            MatrixWitnessBackend.DIRECTORY -> {
                startDirectoryWriterIfNeeded()
                WorkspaceAuthority(DirectoryRuntime(location as WitnessLocation.Directory, identity))
            }

            MatrixWitnessBackend.POSTGRES -> {
                WorkspaceAuthority(postgresWitness(pgRuntime, custodian = false))
            }
        }

    fun readWitnessHead(): WitnessEntry =
        when (backend) {
            MatrixWitnessBackend.DIRECTORY -> DirectoryWitness(historyDir, identity).read()
            MatrixWitnessBackend.POSTGRES -> postgresWitness(pgOperator, custodian = true).read()
        }

    fun replayEntries(): List<WitnessEntry> {
        val list = mutableListOf<WitnessEntry>()
        when (backend) {
            MatrixWitnessBackend.DIRECTORY -> DirectoryReadback.replay(location as WitnessLocation.Directory, identity) { list += it }
            MatrixWitnessBackend.POSTGRES -> postgresWitness(pgOperator, custodian = true).replay { list += it }
        }
        return list
    }

    fun verifyPeer(
        peer: Path,
        scope: ContinuityScope,
    ): WorkspacePrefix {
        val build = PagesCapabilities.decode(Files.readAllBytes(fleetFile))
        val receipt = ServingReceipt.read(peer, installation, location)
        val replayFn: ((WitnessEntry) -> Unit) -> WitnessHead =
            when (backend) {
                MatrixWitnessBackend.DIRECTORY -> receipt.directory()
                MatrixWitnessBackend.POSTGRES -> postgresWitness(pgRuntime, custodian = false)::replay
            }
        val admission = ServingAdmission(peer, receipt.pin, receipt.identity, receipt.witness, receipt.epoch, receipt.admission, replayFn)
        val tip = admission.verify(build) { _, _ -> }
        return admission.prefix(scope, tip)
    }

    fun seedSettledMember(
        workspaceId: UUID,
        auth: WorkspaceAuthority = runtimeAuthority(),
    ): ContinuityScope {
        MatrixMetadataDb.seedWorkspace(workspaceId)
        val scope = ContinuityScope(installation, workspaceId)
        val joined = auth.join(auth.observe(scope))
        val next = ParticipantMarkers(MetadataMarker(scope, 1L, 1L, null), null)
        val res = auth.reserve(joined, UUID.randomUUID(), next)
        MatrixMetadataDb.runtimeConnection().use { db ->
            db.autoCommit = false
            val journal = WorkspaceJournal(db)
            journal.initialize(scope)
            val receipt = journal.write(res) { null }
            db.commit()
            auth.settle(auth.observe(scope), receipt, ParticipantMarkers(receipt.metadata, null))
        }
        return scope
    }

    fun interruptRestoreWitnessWithJdi(): Pair<WitnessEntry, CliResult?> {
        val port = ServerSocket(0).use { it.localPort }
        val jdwp = "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:$port"
        val process = startCli(listOf("restore-witness", "--installation", installation.toString()), javaOptsExtra = jdwp)
        val attached = attachJdi(port)
        try {
            waitForRebuildBreakpoint(attached)
            val incompleteHead = readWitnessHead()
            val children = process.toHandle().descendants().toList()
            runCatching { attached.exit(1) }
            children.forEach { runCatching { it.destroyForcibly() } }
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
            children.forEach { runCatching { it.onExit().get(5, TimeUnit.SECONDS) } }
            return incompleteHead to null
        } finally {
            runCatching { attached.dispose() }
            process.toHandle().descendants().forEach { runCatching { it.destroyForcibly() } }
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun attachJdi(port: Int): com.sun.jdi.VirtualMachine {
        val connector = Bootstrap.virtualMachineManager().attachingConnectors().first { it.name() == "com.sun.jdi.SocketAttach" }
        val args =
            connector.defaultArguments().apply {
                getValue("hostname").setValue("127.0.0.1")
                getValue("port").setValue(port.toString())
            }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            val vm = runCatching { connector.attach(args) }.getOrNull()
            if (vm != null) return vm
            Thread.sleep(50)
        }
        error("JDI attach failed on port $port")
    }

    private fun waitForRebuildBreakpoint(attached: com.sun.jdi.VirtualMachine) {
        val req = attached.eventRequestManager().createClassPrepareRequest()
        req.addClassFilter("co.datapipelines.pages.witness.WitnessReconstruction")
        req.enable()
        attached.resume()
        val queue = attached.eventQueue()
        while (true) {
            val events = queue.remove(15_000) ?: error("Timed out waiting for WitnessReconstruction breakpoint")
            val hit = handleJdiEvents(attached, events)
            if (hit) return
            events.resume()
        }
    }

    private fun handleJdiEvents(
        attached: com.sun.jdi.VirtualMachine,
        events: com.sun.jdi.event.EventSet,
    ): Boolean {
        for (event in events) {
            if (event is ClassPrepareEvent) {
                val loc = event.referenceType().locationsOfLine(34).first()
                attached.eventRequestManager().createBreakpointRequest(loc).enable()
            } else if (event is BreakpointEvent) {
                return true
            }
        }
        return false
    }

    fun currentPin(): RegistryPin = RegistryReader.pin(RegistryCodec.decode(Files.readAllBytes(registry)))

    private fun postgresWitness(
        login: String,
        custodian: Boolean,
    ): PostgresWitness = postgresAccess(login, custodian).let { (source, pin) -> PostgresWitness(source, pin) }

    private fun postgresAccess(
        login: String,
        custodian: Boolean,
    ): Pair<PGSimpleDataSource, PrimaryWitnessPin> {
        val pg = location as WitnessLocation.Postgres
        val ds =
            PGSimpleDataSource().apply {
                serverNames = arrayOf(pg.host)
                portNumbers = intArrayOf(pg.port)
                databaseName = pg.database
                user = login
                password = pgSecret
                sslMode = "verify-full"
                sslRootCert = MatrixWitnessDb.caCert.toString()
                targetServerType = "primary"
                connectTimeout = 5
                socketTimeout = 5
            }
        val pin =
            PrimaryWitnessPin(
                identity,
                pg,
                MatrixWitnessDb.systemIdentifier,
                login,
                custodian,
                setOf(MatrixMetadataDb.systemIdentifier),
            )
        return ds to pin
    }

    /** Rewrites the operator profile, optionally with content targets, an archive and metadata credentials. */
    fun writeProfile(
        extra: Map<String, Any?> = emptyMap(),
        metadata: Map<String, Any?> = emptyMap(),
    ) {
        val witnessFields =
            when (val loc = location) {
                is WitnessLocation.Directory -> WitnessCoordinates.fields(loc)
                is WitnessLocation.Postgres -> WitnessCoordinates.fields(loc) + ("credential_ref" to "witness_op")
            }
        val profile =
            mapOf(
                "installation_id" to installation.toString(),
                "enrollment_file" to registry.toString(),
                "operator_secret_ref" to operatorRef,
                "witness_target" to witnessFields,
                "metadata_target" to
                    mapOf(
                        "host" to metadataAddress.first,
                        "port" to metadataAddress.second.toLong(),
                        "database" to MatrixMetadataDb.container.databaseName,
                        "schema" to "public",
                        "credential_ref" to "meta_op",
                    ) + metadata,
            )
        Files.write(profilePath, WitnessCoordinates.encode(profile + extra))
        Files.setPosixFilePermissions(profilePath, PosixFilePermissions.fromString("rw-------"))
    }

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    override fun close() {
        runCatching { dirWriter?.close() }
        dirWriterPool.shutdownNow()
        runCatching { shortTmp.toFile().deleteRecursively() }
        if (backend == MatrixWitnessBackend.POSTGRES) MatrixWitnessDb.dropSchema(pgSchema)
    }

    private companion object {
        const val CLI_LIMIT_SECONDS = 30L
    }
}
