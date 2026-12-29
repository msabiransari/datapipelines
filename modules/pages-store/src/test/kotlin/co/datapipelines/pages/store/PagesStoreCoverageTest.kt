package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.DirectoryCustodyClosure
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspaceAuthority
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory

/**
 * Direct `:modules:pages-store` tests exercising `MigrationCustody`, `PermitHelperMain`, `S3ArchiveStore`,
 * `S3PermitControlStore`, `WalCustodianMain` (`DP_PAGES_WAL_ONESHOT`), and `OffHostCustodyMain` (`reinstate-prefix`).
 */
class PagesStoreCoverageTest {
    @Test
    fun `MigrationCustody covers proposal, confirm consumption, crash recovery, and supersession`(
        @TempDir temp: Path,
    ) {
        val inst = UUID.randomUUID()
        val ws = UUID.randomUUID()
        val bid = UUID.randomUUID()
        val witLoc = WitnessLocation.Directory(temp.resolve("wit"))
        val tuple = BindingTuple(inst, ws, bid, PhysicalTarget(WitnessLocation.Postgres("127.0.0.1", 5432, "db", "cs"), "7001"))
        val registry = temp.resolve("enrollment.json")
        val enrollingRec =
            EnrollmentRecord(
                1L,
                inst,
                EnrollmentPhase.ENROLLING,
                false,
                witLoc,
                emptyMap(),
                emptyList(),
            )
        val pin0 = RegistryCustodian(registry).first(enrollingRec)
        val activeEmpty = EnrollmentRecord(2L, inst, EnrollmentPhase.ACTIVE, false, witLoc, emptyMap(), emptyList())
        val pinActive = RegistryCustodian(registry).update(pin0) { activeEmpty }
        val initRec = MigrationCustody.addReservation(activeEmpty, tuple, SettlementPackage.ORDINARY)
        val pin1 = RegistryCustodian(registry).update(pinActive) { initRec }
        val mc = MigrationCustody(registry)
        val rep1 = MigrationCustody.updateSelection(initRec, tuple, SettlementPackage.V1)

        val publish: (RegistryPin, EnrollmentRecord) -> RegistryPin = { p, r ->
            MigrationCustody.publishConfirmedSelection(registry, p, r)
        }
        // 1. No confirmation -> publishes proposal and refuses code-only page.conflict.
        shouldThrow<StoreRefusal> {
            mc.authorizeOrPublish(pin1, rep1, bid, false, publish) {}
        }.envelope() shouldBe """{"code":"page.conflict"}"""
        Files.isRegularFile(mc.proposalFile) shouldBe true

        // 2. Copy proposal -> confirm -> consumes to accepted, publishes gen 4, cleans sidecars.
        Files.copy(mc.proposalFile, mc.confirmFile)
        val pin2 = mc.authorizeOrPublish(pin1, rep1, bid, false, publish) {}
        pin2.generation shouldBe 4L
        Files.notExists(mc.proposalFile) shouldBe true
        Files.notExists(mc.acceptedFile) shouldBe true

        // 3. Crash recovery before publish (acceptedFile present at currentPin.generation == expectedGeneration).
        val rep2 = MigrationCustody.updateSelection(RegistryReader.verified(registry, pin2), tuple, SettlementPackage.ORDINARY)
        shouldThrow<StoreRefusal> {
            mc.authorizeOrPublish(pin2, rep2, bid, false, publish) {}
        }
        Files.move(mc.proposalFile, mc.acceptedFile)
        val pin3 = mc.authorizeOrPublish(pin2, rep2, bid, false, publish) {}
        pin3.generation shouldBe 5L

        // 4. Crash recovery after landed generation advance & after superseded generation advance.
        verifyMigrationCustodyLandedAndSuperseded(registry, mc, tuple, pin3)
    }

    private fun verifyMigrationCustodyLandedAndSuperseded(
        registry: Path,
        mc: MigrationCustody,
        tuple: BindingTuple,
        pin3: RegistryPin,
    ) {
        val bid = tuple.bindingId
        val publish: (RegistryPin, EnrollmentRecord) -> RegistryPin = { p, r ->
            MigrationCustody.publishConfirmedSelection(registry, p, r)
        }
        val rep3 = MigrationCustody.updateSelection(RegistryReader.verified(registry, pin3), tuple, SettlementPackage.V1)
        shouldThrow<StoreRefusal> {
            mc.authorizeOrPublish(pin3, rep3, bid, false, publish) {}
        }
        Files.copy(mc.proposalFile, mc.acceptedFile)
        val pin4 = MigrationCustody.publishConfirmedSelection(registry, pin3, rep3)
        mc.authorizeOrPublish(pin4, rep3, bid, false, publish) {} shouldBe pin4

        val repBack = MigrationCustody.updateSelection(RegistryReader.verified(registry, pin4), tuple, SettlementPackage.ORDINARY)
        val pin5 = MigrationCustody.publishConfirmedSelection(registry, pin4, repBack)
        shouldThrow<StoreRefusal> {
            mc.authorizeOrPublish(pin3, rep3, bid, false, publish) {}
        }
        Files.move(mc.proposalFile, mc.acceptedFile)
        shouldThrow<StoreRefusal> {
            mc.authorizeOrPublish(pin5, rep3, bid, false, publish) {}
        }.envelope() shouldBe """{"code":"page.conflict"}"""
        Files.isRegularFile(mc.supersededFile) shouldBe true
    }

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
            val exec = Executors.newSingleThreadExecutor()
            val env =
                baseEnv +
                    mapOf(
                        "DP_PAGES_RECEIVER_HOST" to "h1",
                        "DP_PAGES_RECEIVER_CONTAINER_ID" to "cid-1",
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
            srv.get(5, TimeUnit.SECONDS) shouldBe 0
            exec.shutdownNow()
        } finally {
            sockDir.toFile().deleteRecursively()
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
            val obs = PermitHelperMain.inspectReceiverRuntime(kubeEnv)
            obs.podOrHost shouldBe "pod-uid-9"
            obs.runningContainerId shouldBe "ctr-2"
            obs.lastTerminatedContainerId shouldBe "ctr-1"
        } finally {
            kubeSrv.stop(0)
        }
    }

    @Test
    fun `S3ArchiveStore and S3PermitControlStore exercise single, multipart, conditional CAS, and listing over HTTPS`(
        @TempDir temp: Path,
    ) {
        val tls = createSelfSignedTls(temp)
        val objects = ConcurrentHashMap<String, ByteArray>()
        val multiparts = ConcurrentHashMap<String, ConcurrentHashMap<Int, ByteArray>>()
        val srv = startS3HttpsStub(tls.sslContext, objects, multiparts)
        try {
            val endpoint = URI("https://127.0.0.1:${srv.address.port}")
            val deadline = OperationDeadline(Duration.ofSeconds(30))
            val archive = S3ArchiveStore(endpoint, "dp-bucket", "pref", "ak", "sk", trustManagersProvider = { tls.trustManagers })
            val inst = UUID.randomUUID()
            val ws = UUID.randomUUID()
            val op1 = UUID.randomUUID()

            val c1 = archive.reservePublication(inst, ws, "/m1.jws", null, op1, "a".repeat(64), 1L, 1L, deadline)
            val single = archive.putImmutableObject("manifests/a.jws", ByteArrayInputStream("hello".toByteArray()), 5L, deadline)
            archive.putImmutableObject("manifests/a.jws", ByteArrayInputStream("hello".toByteArray()), 5L, deadline).sha256 shouldBe
                single.sha256
            shouldThrow<StoreRefusal> {
                archive.putImmutableObject("manifests/a.jws", ByteArrayInputStream("other".toByteArray()), 5L, deadline)
            }
            archive.completePublication(c1.claim, single.objectId, single.versionId, single.sha256, deadline)
            archive.listPrefix("manifests/", deadline) shouldBe listOf("manifests/a.jws")
            shouldThrow<StoreRefusal> { archive.readObjectBytes("manifests/missing.jws", null, deadline) }

            val big = ByteArray(5 * 1024 * 1024 + 128) { (it % 251).toByte() }
            val multi = archive.putImmutableObject("backups/big.bin", ByteArrayInputStream(big), big.size.toLong(), deadline)
            multi.sizeBytes shouldBe big.size.toLong()
            archive.readObjectBytes("backups/big.bin", multi.sha256, deadline).size shouldBe big.size

            val permitStore = S3PermitControlStore(endpoint, "dp-bucket", "pref", "ak", "sk", trustManagersProvider = { tls.trustManagers })
            val coord = PermitCoordinator(permitStore)
            val sysId = "7600000000000000001"
            coord.provision(SourceReservation(sysId, 1L, 14, 3, 8, 2))
            val g = coord.acquireCli(sysId, UUID.randomUUID(), "s3-cli")
            coord.release(sysId, g.grantId) shouldBe true
        } finally {
            srv.stop(0)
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
        Files.writeString(spoolDir.resolve("000000010000000000000001"), "wal-segment-bytes")
        Files.writeString(spoolDir.resolve("000000010000000000000002.partial"), "partial-ignored")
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
            coord.provision(SourceReservation(sysId, 1L, 14, 3, 8, 2))
            val exec = Executors.newSingleThreadExecutor()
            PermitSocketServer(sock, me) { req ->
                val sid = req["system_identifier"] as String
                val su = UUID.fromString(req["start_uuid"] as String)
                val g = coord.acquireReceiver(sid, su, "host", "c1", { true }, { true })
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
                    listOf("wal/000000010000000000000001")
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

private fun startS3HttpsStub(
    sslContext: SSLContext,
    objects: ConcurrentHashMap<String, ByteArray>,
    multiparts: ConcurrentHashMap<String, ConcurrentHashMap<Int, ByteArray>>,
): HttpsServer =
    startHttpsStub(sslContext) { ex ->
        val path = ex.requestURI.path.removePrefix("/")
        val query = ex.requestURI.rawQuery.orEmpty()
        val key = path.substringAfter('/', "")
        when (ex.requestMethod) {
            "GET" -> handleS3Get(ex, key, query, objects)
            "POST" -> handleS3Post(ex, key, query, objects, multiparts)
            "PUT" -> handleS3Put(ex, key, query, objects, multiparts)
            else -> ex.sendResponseHeaders(405, -1)
        }
        ex.close()
    }

private fun handleS3Get(
    ex: com.sun.net.httpserver.HttpExchange,
    key: String,
    query: String,
    objects: ConcurrentHashMap<String, ByteArray>,
) {
    if (query.contains("list-type=2")) {
        val rawPref = query.split('&').firstOrNull { it.startsWith("prefix=") }?.substringAfter('=')
        val pref = rawPref?.let { java.net.URLDecoder.decode(it, "UTF-8") }.orEmpty()
        val items = objects.keys.filter { it.startsWith(pref) }.sorted()
        val xml =
            buildString {
                append("""<ListBucketResult><IsTruncated>false</IsTruncated>""")
                items.forEach { append("<Contents><Key>$it</Key></Contents>") }
                append("</ListBucketResult>")
            }.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/xml")
        ex.sendResponseHeaders(200, xml.size.toLong())
        ex.responseBody.use { it.write(xml) }
        return
    }
    val data = objects[key]
    if (data == null) {
        ex.sendResponseHeaders(404, -1)
    } else {
        ex.sendResponseHeaders(200, data.size.toLong())
        ex.responseBody.use { it.write(data) }
    }
}

private fun handleS3Post(
    ex: com.sun.net.httpserver.HttpExchange,
    key: String,
    query: String,
    objects: ConcurrentHashMap<String, ByteArray>,
    multiparts: ConcurrentHashMap<String, ConcurrentHashMap<Int, ByteArray>>,
) {
    if (query.contains("uploads")) {
        val uploadId = UUID.randomUUID().toString()
        multiparts[uploadId] = ConcurrentHashMap()
        val xml = "<InitiateMultipartUploadResult><UploadId>$uploadId</UploadId></InitiateMultipartUploadResult>".toByteArray()
        ex.sendResponseHeaders(200, xml.size.toLong())
        ex.responseBody.use { it.write(xml) }
        return
    }
    val uploadId = query.split('&').first { it.startsWith("uploadId=") }.substringAfter('=')
    val parts = multiparts.remove(uploadId) ?: ConcurrentHashMap()
    val merged = java.io.ByteArrayOutputStream()
    parts.keys.sorted().forEach { merged.write(parts.getValue(it)) }
    objects[key] = merged.toByteArray()
    val xml = "<CompleteMultipartUploadResult><ETag>\"done\"</ETag></CompleteMultipartUploadResult>".toByteArray()
    ex.responseHeaders.add("x-amz-version-id", "v1")
    ex.sendResponseHeaders(200, xml.size.toLong())
    ex.responseBody.use { it.write(xml) }
}

private fun handleS3Put(
    ex: com.sun.net.httpserver.HttpExchange,
    key: String,
    query: String,
    objects: ConcurrentHashMap<String, ByteArray>,
    multiparts: ConcurrentHashMap<String, ConcurrentHashMap<Int, ByteArray>>,
) {
    val rawBody = ex.requestBody.readAllBytes()
    val shaHdr = ex.requestHeaders.getFirst("x-amz-content-sha256").orEmpty()
    val encHdr = ex.requestHeaders.getFirst("Content-Encoding").orEmpty()
    val body =
        if (shaHdr.startsWith("STREAMING-") || encHdr.contains("aws-chunked")) {
            decodeAwsChunked(rawBody)
        } else {
            rawBody
        }
    if (query.contains("uploadId=")) {
        val params = query.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
        multiparts.getValue(params.getValue("uploadId"))[params.getValue("partNumber").toInt()] = body
        ex.responseHeaders.add("ETag", "\"p${params["partNumber"]}\"")
        ex.sendResponseHeaders(200, -1)
        return
    }
    if (ex.requestHeaders.getFirst("If-None-Match") == "*" && objects.containsKey(key)) {
        ex.sendResponseHeaders(412, -1)
        return
    }
    objects[key] = body
    ex.responseHeaders.add("x-amz-version-id", "v1")
    ex.sendResponseHeaders(200, -1)
}

private fun decodeAwsChunked(raw: ByteArray): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    var i = 0
    while (i < raw.size) {
        var eol = i
        while (eol + 1 < raw.size && !(raw[eol] == '\r'.code.toByte() && raw[eol + 1] == '\n'.code.toByte())) eol++
        val header = String(raw, i, eol - i, Charsets.US_ASCII)
        val size = header.substringBefore(';').trim().toInt(16)
        i = eol + 2
        if (size == 0) break
        out.write(raw, i, size)
        i += size + 2
    }
    return out.toByteArray()
}
