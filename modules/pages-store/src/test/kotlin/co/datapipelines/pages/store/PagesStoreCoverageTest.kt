package co.datapipelines.pages.store

import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory

/**
 * Direct `:modules:pages-store` tests exercising `PermitHelperMain`, `S3ArchiveStore`,
 * `S3PermitControlStore`, `WalCustodianMain` (`DP_PAGES_WAL_ONESHOT`), and `OffHostCustodyMain` (`reinstate-prefix`).
 */
class PagesStoreCoverageTest {
    @Test
    fun `PermitHelperMain exercises all subcommands, serve-receiver, and Kubernetes pod inspection`(
        @TempDir temp: Path,
    ) {
        val controlDir = Files.createDirectory(temp.resolve("control"))
        val baseEnv = mapOf("DP_PAGES_PERMIT_CONTROL_DIR" to controlDir.toString())
        val sysId = "7500000000000000001"
        verifyPermitCliSubcommands(baseEnv, sysId)
        verifyPermitServeReceiver(baseEnv, sysId)
        verifyPermitKubePodInspect(temp)
    }

    private fun verifyPermitCliSubcommands(
        baseEnv: Map<String, String>,
        sysId: String,
    ) {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()

        fun run(vararg args: String): Int = PermitHelperMain.execute(arrayOf(*args), baseEnv, out::add, err::add)

        run() shouldBe 2
        run("unknown") shouldBe 1
        run(
            "provision-reservation",
            "--system-identifier",
            sysId,
            "--generation",
            "1",
            "--usable-connections",
            "14",
            "--usable-wal-senders",
            "3",
            "--runtime-allowance",
            "8",
            "--cli-allowance",
            "2",
        ) shouldBe 0
        run("read-reservation", "--system-identifier", sysId) shouldBe 0
        val op = UUID.randomUUID().toString()
        run("acquire-cli", "--system-identifier", sysId, "--operation-id", op, "--incarnation-id", "c1") shouldBe 0
        val cliGrant = WitnessCoordinates.document(out.last().toByteArray())["grant_id"] as String
        run("release", "--system-identifier", sysId, "--grant-id", cliGrant) shouldBe 0
        run(
            "acquire-streamed-base",
            "--system-identifier",
            sysId,
            "--operation-id",
            UUID.randomUUID().toString(),
            "--incarnation-id",
            "b1",
        ) shouldBe 0
        run(
            "acquire-drain-probe",
            "--system-identifier",
            sysId,
            "--operation-id",
            UUID.randomUUID().toString(),
            "--incarnation-id",
            "d1",
        ) shouldBe 0
    }

    private fun verifyPermitServeReceiver(
        baseEnv: Map<String, String>,
        sysId: String,
    ) {
        val sockDir = Files.createTempDirectory(Path.of("/tmp"), "phm-")
        try {
            val sock = sockDir.resolve("helper.sock")
            val me = Files.getOwner(Path.of("/proc/self").toRealPath()).name
            val exec = Executors.newFixedThreadPool(2)
            val engine = sockDir.resolve("engine.sock")
            val daemon = exec.submit { serveEngine(engine, requests = 2) }
            val env =
                baseEnv +
                    mapOf(
                        "DP_PAGES_RECEIVER_CONTAINER" to "wal-1",
                        "DP_PAGES_DOCKER_SOCKET" to engine.toString(),
                        "DP_PAGES_DRAIN_PROBE_HOST" to pg.host,
                        "DP_PAGES_DRAIN_PROBE_PORT" to pg.firstMappedPort.toString(),
                        "DP_PAGES_DRAIN_PROBE_DB" to pg.databaseName,
                        "DP_PAGES_DRAIN_PROBE_USER" to pg.username,
                        "DP_PAGES_DRAIN_PROBE_PASSWORD" to pg.password,
                    )
            val srv =
                exec.submit<Int> {
                    PermitHelperMain.execute(
                        arrayOf("serve-receiver", "--socket", sock.toString(), "--allowed-user", me, "--max-requests", "1"),
                        env,
                        {},
                        {},
                    )
                }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!Files.exists(sock) && System.nanoTime() < deadline) Thread.sleep(20)
            val reply =
                PermitSocketServer.requestGrant(
                    sock,
                    mapOf("system_identifier" to sysId, "start_uuid" to UUID.randomUUID().toString()),
                    Duration.ofSeconds(5),
                )
            reply["status"] shouldBe "ok"
            val grant = PermitGrant.fromMap(reply["grant"] as Map<*, *>)
            grant.hostOrPod shouldBe "engine-1"
            grant.containerId shouldBe "cid-1"
            grant.containerStartedAt shouldBe "2026-12-28T00:00:00Z"
            srv.get(5, TimeUnit.SECONDS) shouldBe 0
            daemon.get(5, TimeUnit.SECONDS)
            exec.shutdownNow()
        } finally {
            sockDir.toFile().deleteRecursively()
        }
    }

    /** The two reads the helper makes of a container engine: the assigned container, then the engine's own identity. */
    private fun serveEngine(
        socket: Path,
        requests: Int,
    ) = ServerSocketChannel.open(UNIX).use { server ->
        server.bind(UnixDomainSocketAddress.of(socket))
        repeat(requests) {
            server.accept().use { client ->
                val request = ByteBuffer.allocate(1024)
                client.read(request)
                val path = String(request.array(), 0, request.position()).substringAfter("GET ").substringBefore(' ')
                val body =
                    when (path) {
                        "/containers/wal-1/json" -> """{"Id":"cid-1","State":{"Running":true,"StartedAt":"2026-12-28T00:00:00Z"}}"""
                        "/info" -> """{"ID":"engine-1"}"""
                        else -> error("Unexpected engine request $path")
                    }
                client.write(ByteBuffer.wrap("HTTP/1.0 200 OK\r\n\r\n$body".toByteArray()))
            }
        }
    }

    private fun verifyPermitKubePodInspect(temp: Path) {
        val tls = createSelfSignedTls(temp)
        val kubeSrv =
            startHttpsStub(tls.sslContext) { ex ->
                val body =
                    (
                        """{"metadata":{"uid":"pod-uid-9"},"status":{"containerStatuses":[""" +
                            """{"name":"pages-wal-custodian","containerID":"ctr-2","state":{"running":{}},""" +
                            """"lastState":{"terminated":{"containerID":"ctr-1"}}}]}}"""
                    ).toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        try {
            val tokenFile = Files.writeString(temp.resolve("token"), "tok-1")
            val kubeEnv =
                mapOf(
                    "DP_PAGES_RECEIVER_POD_NAME" to "wal-0",
                    "DP_PAGES_RECEIVER_POD_NAMESPACE" to "dp",
                    "KUBERNETES_SERVICE_HOST" to "127.0.0.1",
                    "KUBERNETES_SERVICE_PORT" to kubeSrv.address.port.toString(),
                    "DP_PAGES_KUBE_TOKEN_FILE" to tokenFile.toString(),
                    "DP_PAGES_KUBE_CA_FILE" to tls.certPem.toString(),
                )
            val obs = ReceiverRuntime.from(kubeEnv).current()
            obs.podOrHost shouldBe "pod-uid-9"
            obs.containerId shouldBe "ctr-2"
            obs.lastTerminatedContainerId shouldBe "ctr-1"
        } finally {
            kubeSrv.stop(0)
        }
    }

    @Test
    fun `S3ArchiveStore and S3PermitControlStore exercise single, multipart, conditional CAS, and listing over HTTPS`() {
        val endpoint = ObjectArchive.endpoint
        val bucket = ObjectArchive.bucket("coverage-${UUID.randomUUID()}")
        val deadline = OperationDeadline(Duration.ofSeconds(60))
        val archive = ObjectArchive.archive(bucket, "pref")
        val inst = UUID.randomUUID()
        val ws = UUID.randomUUID()

        val c1 = archive.reservePublication(inst, ws, "/m1.jws", null, UUID.randomUUID(), "a".repeat(64), 1L, 1L, deadline)
        val single = archive.putImmutableObject("manifests/a.jws", ByteArrayInputStream("hello".toByteArray()), 5L, deadline)
        archive.putImmutableObject("manifests/a.jws", ByteArrayInputStream("hello".toByteArray()), 5L, deadline) shouldBe single
        shouldThrow<StoreRefusal> {
            archive.putImmutableObject("manifests/a.jws", ByteArrayInputStream("other".toByteArray()), 5L, deadline)
        }
        archive.completePublication(c1.claim, single.objectId, single.versionId, single.sha256, deadline)
        archive.findCompletion(ws, single.sha256, deadline)?.manifestVersion shouldBe single.versionId
        archive.listPrefix("manifests/", deadline) shouldBe listOf("manifests/a.jws")
        shouldThrow<StoreRefusal> { archive.readObjectBytes("manifests/missing.jws", null, deadline) }.message shouldBe "page.recovery_hold"
        shouldThrow<StoreRefusal> { archive.readObjectBytes("manifests/a.jws", null, deadline, "not-a-version") }.message shouldBe
            "page.recovery_hold"

        val big = ByteArray(5 * 1024 * 1024 + 128) { (it % 251).toByte() }
        val multi = archive.putImmutableObject("backups/big.bin", ByteArrayInputStream(big), big.size.toLong(), deadline)
        multi.sizeBytes shouldBe big.size.toLong()
        archive.readObjectBytes("backups/big.bin", multi.sha256, deadline, multi.versionId) shouldBe big

        val unversioned = ObjectArchive.archive(ObjectArchive.bucket("unversioned-${UUID.randomUUID()}", versioned = false), "pref")
        shouldThrow<StoreRefusal> {
            unversioned.putImmutableObject("a", ByteArrayInputStream("hello".toByteArray()), 5L, deadline)
        }.message shouldBe "page.unavailable"

        val permitStore =
            S3PermitControlStore(
                endpoint,
                bucket,
                "pref",
                ObjectArchive.ACCESS_KEY,
                ObjectArchive.SECRET_KEY,
                trustManagersProvider = { ObjectArchive.trustManagers },
            )
        val coord = PermitCoordinator(permitStore)
        val sysId = "7600000000000000001"
        coord.provision(SourceReservation(sysId, 1L, 14, 3, 8, 2))
        permitStore.sources() shouldBe listOf(sysId)
        val g = coord.acquireCli(sysId, UUID.randomUUID(), "s3-cli")
        coord.release(sysId, g.grantId) shouldBe true
    }

    @Test
    fun `S3PermitControlStore refuses a cleartext endpoint before it sends anything`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 200
            val env =
                mapOf(
                    "DP_PAGES_PERMIT_S3_ENDPOINT" to "http://127.0.0.1:${listener.localPort}",
                    "DP_PAGES_PERMIT_S3_BUCKET" to "b",
                    "DP_PAGES_PERMIT_S3_ACCESS_KEY" to "ak",
                    "DP_PAGES_PERMIT_S3_SECRET_KEY" to "sk",
                )
            val err = mutableListOf<String>()
            PermitHelperMain.execute(arrayOf("read-reservation", "--system-identifier", "7"), env, {}, err::add) shouldBe 1
            err.single() shouldBe """{"code":"page.unavailable"}"""
            shouldThrow<StoreRefusal> { SourceGrants.open(env) }.message shouldBe "page.unavailable"
            shouldThrow<SocketTimeoutException> { listener.accept() }
        }
    }

    @Test
    fun `WalCustodianMain oneshot and OffHostCustodyMain reinstate-prefix cover end-to-end execution`(
        @TempDir temp: Path,
    ) {
        val inst = UUID.randomUUID()
        val wit = UUID.randomUUID()
        val witDir = Files.createDirectory(temp.resolve("wit"))
        Files.createFile(witDir.resolve("writer.lock"))
        val identity = WitnessIdentity(inst, wit)
        val dw = DirectoryWitness(witDir, identity)
        val h0 = dw.provision(1L, "enrolled".toByteArray())
        DirectoryCustodyExtension(witDir, identity).writeCutoverOnce(h0)
        val offHost = Files.createDirectory(temp.resolve("offhost"))
        val baseArgs = arrayOf("--off-host-root", offHost.toString(), "--installation", inst.toString(), "--witness", wit.toString())
        val out = mutableListOf<String>()
        OffHostCustodyMain.execute(emptyArray(), out::add, {}) shouldBe 2
        OffHostCustodyMain.execute(arrayOf("bad-cmd", *baseArgs), out::add, {}) shouldBe 1
        OffHostCustodyMain.execute(arrayOf("open-interval", *baseArgs), out::add, {}) shouldBe 0
        OffHostCustodyMain.execute(
            arrayOf("close-interval", *baseArgs, "--witness-root", witDir.toString(), "--capture-id", "c1", "--exclusion-record", "f"),
            out::add,
            {},
        ) shouldBe 0
        OffHostCustodyMain.execute(
            arrayOf(
                "reinstate-prefix",
                *baseArgs,
                "--witness-root",
                witDir.toString(),
                "--capture-id",
                "c1",
                "--exclusion-proof",
                "uninterrupted",
            ),
            out::add,
            {},
        ) shouldBe 0
        out.last() shouldContain "\"copied\":true"

        verifyWalCustodianOneShot(temp, inst, witDir)
    }

    private fun verifyWalCustodianOneShot(
        temp: Path,
        inst: UUID,
        witDir: Path,
    ) {
        val secrets = Files.createDirectory(temp.resolve("secrets"))
        val replDir = Files.createDirectory(secrets.resolve("replication"))
        Files.write(replDir.resolve("repl"), WitnessCoordinates.encode(mapOf("username" to pg.username, "password" to pg.password)))
        val archiveDir = Files.createDirectory(temp.resolve("wal-archive"))
        val spoolDir = Files.createDirectory(temp.resolve("wal-spool"))
        val sourceSpool = Files.createDirectory(spoolDir.resolve(readPgSysId()))
        Files.writeString(sourceSpool.resolve("000000010000000000000001"), "wal-segment-bytes")
        Files.writeString(sourceSpool.resolve("000000010000000000000002.partial"), "partial-ignored")
        val profileFile = writeWalProfile(temp, inst, witDir, archiveDir)
        runWalCustodianAgainstSocket(temp, profileFile, secrets, spoolDir, archiveDir)
        WalCustodianMain.execute(emptyMap(), {}, {}) shouldBe 1
    }

    private fun writeWalProfile(
        temp: Path,
        inst: UUID,
        witDir: Path,
        archiveDir: Path,
    ): Path =
        Files.write(
            temp.resolve("profile.json"),
            WitnessCoordinates.encode(
                mapOf(
                    "installation_id" to inst.toString(),
                    "enrollment_file" to temp.resolve("enrollment.json").toString(),
                    "operator_secret_ref" to "op",
                    "witness_target" to mapOf("kind" to "directory", "path" to witDir.toString()),
                    "metadata_target" to
                        mapOf(
                            "host" to pg.host,
                            "port" to pg.firstMappedPort.toLong(),
                            "database" to pg.databaseName,
                            "schema" to "public",
                            "credential_ref" to "repl",
                            "replication_secret_ref" to "repl",
                        ),
                    "targets" to emptyMap<String, Any>(),
                    "archive_target" to mapOf("kind" to "directory", "path" to archiveDir.toString()),
                ),
            ),
        )

    private fun runWalCustodianAgainstSocket(
        temp: Path,
        profileFile: Path,
        secrets: Path,
        spoolDir: Path,
        archiveDir: Path,
    ) {
        val sockDir = Files.createTempDirectory(Path.of("/tmp"), "walc-")
        try {
            val sock = sockDir.resolve("permit.sock")
            val me = Files.getOwner(Path.of("/proc/self").toRealPath()).name
            val coord = PermitCoordinator(DirectoryPermitControlStore(temp.resolve("wal-ctrl")))
            val sysId = readPgSysId()
            val aliases = listOf(SourceAlias.of(pg.host, pg.firstMappedPort))
            coord.provision(SourceReservation(sysId, 1L, 14, 3, 8, 2, allowedAliases = aliases))
            val exec = Executors.newSingleThreadExecutor()
            PermitSocketServer(sock, me) { req ->
                val sid = coord.sourceOf(req["target"] as String)
                val su = UUID.fromString(req["start_uuid"] as String)
                val g = coord.acquireReceiver(sid, su, "host", "c1", null, { true }, { true })
                mapOf("status" to "ok", "grant" to g.toMap())
            }.use { srv ->
                val t = exec.submit { srv.serveOne() }
                val walOut = mutableListOf<String>()
                val rc =
                    WalCustodianMain.execute(
                        mapOf(
                            TimeoutEnv.UPLOAD_CYCLE_ENV to "30",
                            "DP_PAGES_STORE_PROFILE" to profileFile.toRealPath().toString(),
                            "DP_PAGES_SECRETS_ROOT" to secrets.toString(),
                            "DP_PAGES_WAL_SPOOL_DIR" to spoolDir.toString(),
                            "DP_PAGES_PERMIT_SOCKET" to sock.toString(),
                            "DP_PAGES_WAL_ONESHOT" to "true",
                        ),
                        walOut::add,
                        {},
                    )
                rc shouldBe 0
                walOut.single() shouldContain sysId
                DirectoryArchiveStore(archiveDir).listPrefix("wal/", OperationDeadline(Duration.ofSeconds(10))) shouldBe
                    listOf("wal/$sysId/000000010000000000000001")
                Files.list(spoolDir.resolve(sysId)).use { left -> left.map { "${it.fileName}" }.toList() } shouldBe
                    listOf("000000010000000000000002.partial")
                t.get(5, TimeUnit.SECONDS)
            }
            exec.shutdownNow()
        } finally {
            sockDir.toFile().deleteRecursively()
        }
    }

    private fun readPgSysId(): String =
        java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
            db.prepareStatement("SELECT system_identifier::text FROM pg_catalog.pg_control_system()").use { st ->
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.getString(1)
                }
            }
        }

    private companion object {
        val pg: PostgreSQLContainer by lazy {
            PostgreSQLContainer("postgres:16-alpine")
                .withCommand("postgres", "-c", "wal_level=replica", "-c", "max_replication_slots=4", "-c", "max_wal_senders=4")
                .also { it.start() }
        }
    }
}

private data class TlsBundle(
    val sslContext: SSLContext,
    val certPem: Path,
    val trustManagers: Array<TrustManager>,
)

private fun createSelfSignedTls(temp: Path): TlsBundle {
    val ksPath = temp.resolve("stub.p12")
    val certPem = temp.resolve("stub.crt")
    val keyPem = temp.resolve("stub.key")
    runOpenssl(
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        keyPem.toString(),
        "-out",
        certPem.toString(),
        "-days",
        "1",
        "-subj",
        "/CN=127.0.0.1",
        "-addext",
        "subjectAltName=IP:127.0.0.1",
    )
    runOpenssl(
        "pkcs12",
        "-export",
        "-in",
        certPem.toString(),
        "-inkey",
        keyPem.toString(),
        "-out",
        ksPath.toString(),
        "-passout",
        "pass:changeit",
    )
    val ks = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(ksPath).use { load(it, "changeit".toCharArray()) } }
    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, "changeit".toCharArray()) }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
    val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, tmf.trustManagers, null) }
    return TlsBundle(ctx, certPem, tmf.trustManagers)
}

private fun runOpenssl(vararg args: String) {
    val p = ProcessBuilder("openssl", *args).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    check(p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0) { "openssl failed: $out" }
}

private fun startHttpsStub(
    sslContext: SSLContext,
    handler: (com.sun.net.httpserver.HttpExchange) -> Unit,
): HttpsServer =
    HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        httpsConfigurator = HttpsConfigurator(sslContext)
        createContext("/") { ex -> handler(ex) }
        executor = Executors.newCachedThreadPool()
        start()
    }
