package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EditorialRecheckObserver
import co.datapipelines.application.pages.ReconcileAuthority
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryTransitionWriter
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.ExtractableResponse
import io.restassured.response.Response
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Reusable two-peer real-Tomcat enrolled cluster sharing one PostgreSQL metadata DB, one content-store
 * DB, and one DirectoryWitness (`DirectoryCustodyExtension`) for `#1354-r2.3` (4-boundary warm-`AuthCache`
 * in-flight authority schedule) and `#1354-r2.4` (real HTTP JSON & CSRF reconciliation matrix).
 */
@Suppress("TooManyFunctions", "LargeClass")
internal object PagesTwoPeerEnrolledRig {
    private const val JWT_SECRET = "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTQtcm8="
    private const val WS_A_NAME = "peer-ws-a"
    private const val WS_B_NAME = "peer-ws-b"
    private val mapper = ObjectMapper()

    internal data class PausePlan(
        val targetUserId: UUID,
        val targetCallIndex: Int,
        val entered: CountDownLatch = CountDownLatch(1),
        val release: CountDownLatch = CountDownLatch(1),
        val count: AtomicInteger = AtomicInteger(0),
    )

    private val activePause = AtomicReference<PausePlan?>(null)
    private val activeReconcile = AtomicReference<(UUID) -> ReconcileAuthority.Decision>({ ReconcileAuthority.Decision.UNAVAILABLE })
    private val activeLogins = AtomicReference<Map<String, StoreLogin>>(emptyMap())
    private val activeWitnessDir = AtomicReference<Path?>(null)
    private val activeWitnessId = AtomicReference<WitnessIdentity?>(null)
    internal val admissionAcquires = AtomicInteger(0)
    internal val admissionCloses = AtomicInteger(0)
    internal val admissionOverride =
        AtomicReference<co.datapipelines.application.pages.PagesAdmissionAcquireResult?>(null)

    @TestConfiguration(proxyBeanMethods = false)
    class PeerAConfig {
        @Bean
        @Primary
        fun peerAContentStoreCredentials(): ContentStoreCredentials =
            PagesHostDispatchBudgetSeeding.inMemoryCredentials { activeLogins.get() }

        @Bean
        @Primary
        fun peerAExecutionAdmission(): co.datapipelines.application.pages.PagesExecutionAdmission =
            co.datapipelines.application.pages.PagesExecutionAdmission { scope ->
                admissionAcquires.incrementAndGet()
                val forced = admissionOverride.get()
                if (forced != null) {
                    forced
                } else {
                    val id = "adm-${UUID.randomUUID().toString().take(8)}"
                    val closed =
                        java.util.concurrent.atomic
                            .AtomicBoolean(false)
                    co.datapipelines.application.pages.PagesAdmissionAcquireResult.Admitted(
                        object : co.datapipelines.application.pages.PagesExecutionAdmissionHandle {
                            override val admissionId: String = id
                            override val deadlineNanos: Long = scope.deadlineNanos

                            override fun isCurrent(): Boolean = !closed.get()

                            override fun close() {
                                if (closed.compareAndSet(false, true)) admissionCloses.incrementAndGet()
                            }
                        },
                    )
                }
            }

        @Bean
        @Primary
        fun peerARecheckObserver(): EditorialRecheckObserver =
            EditorialRecheckObserver { userId, _, _ ->
                val plan = activePause.get() ?: return@EditorialRecheckObserver
                if (plan.targetUserId != userId) return@EditorialRecheckObserver
                val hit = plan.count.incrementAndGet()
                if (hit == plan.targetCallIndex) {
                    plan.entered.countDown()
                    plan.release.await(10, TimeUnit.SECONDS)
                }
            }

        @Bean
        @Primary
        fun peerAReconcileAuthority(): ReconcileAuthority = ReconcileAuthority { ws -> activeReconcile.get().invoke(ws) }

        @Bean
        @Primary
        fun peerASiteReconciliation(
            compatibility: DesignCompatibility,
            txMgr: org.springframework.transaction.PlatformTransactionManager,
            jdbc: JdbcOperations,
            reconcileAuthority: ReconcileAuthority,
            properties: co.datapipelines.web.config.PagesProperties,
        ): co.datapipelines.application.pages.SiteReconciliation {
            val custody = DirectoryCustodyExtension(checkNotNull(activeWitnessDir.get()), checkNotNull(activeWitnessId.get()))
            return reconciliation(custody, compatibility, txMgr, jdbc, reconcileAuthority, properties.deadlineMs)
        }

        @Bean
        @Primary
        fun peerAPolicyPort(): PolicyPort = PolicyPort { PolicyDecision.Approved }

        @Bean
        @Primary
        fun peerASelectionPort(): ProtectedSelectionPort = ProtectedSelectionPort { SelectionDecision.Allowed }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class PeerBStockAuthorityConfig {
        @Bean
        @Primary
        fun peerBContentStoreCredentials(): ContentStoreCredentials =
            PagesHostDispatchBudgetSeeding.inMemoryCredentials { activeLogins.get() }
    }

    internal data class TwoPeerCluster(
        val peerA: ServletWebServerApplicationContext,
        val peerB: ServletWebServerApplicationContext,
        val portA: Int,
        val portB: Int,
        val jdbc: JdbcOperations,
        val dbUrl: String,
        val postgres: PostgreSQLContainer,
        val installationId: UUID,
        val witnessIdentity: WitnessIdentity,
        val witnessDir: Path,
        val wsA: UUID,
        val wsB: UUID,
        val siteA: UUID,
        val siteB: UUID,
        val bindingA: UUID,
        val shapeId: UUID,
        val authorId: UUID,
        val adminId: UUID,
        val authorEmail: String,
        val adminEmail: String,
        val authorJwt: String,
        val adminJwt: String,
        val adminWsBJwt: String,
        val cleanup: () -> Unit,
    ) : AutoCloseable {
        override fun close() = cleanup()
    }

    @Suppress("LongMethod")
    fun withTwoPeerCluster(
        postgres: PostgreSQLContainer,
        deadlineMs: Long = 800L,
        block: (TwoPeerCluster) -> Unit,
    ) {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val tempDir = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir")).resolve("tp$tag")).toRealPath()
        val dbName = "dp_tp_$tag"
        val dbUrl = "jdbc:postgresql://${postgres.host}:${postgres.firstMappedPort}/$dbName"
        val schema = "cs_tp_$tag"
        val migRole = "dp_mig_tp_$tag"
        val rdrRole = "dp_rdr_tp_$tag"
        val wtrRole = "dp_wtr_tp_$tag"
        val installationId = UUID.randomUUID()
        val witnessId = UUID.randomUUID()
        val wsA = UUID.randomUUID()
        val wsB = UUID.randomUUID()
        val siteA = UUID.randomUUID()
        val siteB = UUID.randomUUID()
        val bindingA = UUID.randomUUID()

        var peerA: ServletWebServerApplicationContext? = null
        var peerB: ServletWebServerApplicationContext? = null
        var witnessWriter: AutoCloseable? = null
        try {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
                conn.createStatement().use { it.execute("""CREATE DATABASE "$dbName"""") }
            }
            val distDir = Path.of(requireNotNull(System.getProperty("dp.pagesStore.distDir")))
            val rawSql = Files.readString(distDir.resolve("share/content-store/v1/install.sql"), Charsets.UTF_8)
            PagesHostDispatchBudgetSeeding.provisionContentStoreSchema(
                postgres,
                dbName,
                dbUrl,
                rawSql,
                schema,
                migRole,
                rdrRole,
                wtrRole,
                wsA,
                bindingA,
            )
            val witnessDir = Files.createDirectories(tempDir.resolve("w"))
            val custodyDir = Files.createDirectories(tempDir.resolve("c"))
            val enrollFile = custodyDir.resolve("enrollment.json")
            val fleetFile = tempDir.resolve("fleet.json")
            val fleetBytes = Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)!!.use { it.readBytes() }
            Files.write(fleetFile, fleetBytes)
            val fleetSha = PagesHostDispatchBudgetSeeding.sha256Hex(fleetBytes)
            val sysId = PagesHostDispatchBudgetSeeding.querySystemIdentifier(postgres)
            val tuple =
                BindingTuple(
                    installationId,
                    wsA,
                    bindingA,
                    PhysicalTarget(WitnessLocation.Postgres(postgres.host, postgres.firstMappedPort, dbName, schema), sysId),
                )
            val identity = WitnessIdentity(installationId, witnessId)
            val (witnessTargetJson, writer) = provisionWitnessWithCutover(installationId, identity, witnessDir, enrollFile, tuple)
            witnessWriter = writer
            activeWitnessDir.set(witnessDir)
            activeWitnessId.set(identity)
            activeLogins.set(mapOf("r1" to StoreLogin(rdrRole, "p".toCharArray()), "w1" to StoreLogin(wtrRole, "p".toCharArray())))

            peerA =
                bootEnrolledPeer(
                    postgres,
                    dbUrl,
                    installationId,
                    witnessTargetJson,
                    enrollFile,
                    fleetFile,
                    fleetSha,
                    deadlineMs,
                    PeerAConfig::class.java,
                )
            peerB =
                bootEnrolledPeer(
                    postgres,
                    dbUrl,
                    installationId,
                    witnessTargetJson,
                    enrollFile,
                    fleetFile,
                    fleetSha,
                    deadlineMs,
                    PeerBStockAuthorityConfig::class.java,
                )
            val cluster =
                seedTwoPeerData(
                    peerA,
                    peerB,
                    fleetBytes,
                    postgres,
                    dbName,
                    dbUrl,
                    schema,
                    installationId,
                    identity,
                    witnessDir,
                    wsA,
                    wsB,
                    siteA,
                    siteB,
                    bindingA,
                ) {
                    activePause.set(null)
                    activeReconcile.set { ReconcileAuthority.Decision.UNAVAILABLE }
                }
            block(cluster)
        } finally {
            activePause.set(null)
            activeReconcile.set { ReconcileAuthority.Decision.UNAVAILABLE }
            activeWitnessDir.set(null)
            activeWitnessId.set(null)
            admissionOverride.set(null)
            admissionAcquires.set(0)
            admissionCloses.set(0)
            runCatching { peerA?.close() }
            runCatching { peerB?.close() }
            runCatching { witnessWriter?.close() }
            runCatching {
                DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
                    conn.createStatement().use { st ->
                        runCatching { st.execute("""DROP DATABASE IF EXISTS "$dbName" WITH (FORCE)""") }
                        listOf(rdrRole, wtrRole, migRole).forEach { r -> runCatching { st.execute("""DROP ROLE IF EXISTS "$r"""") } }
                    }
                }
            }
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    /**
     * Full `#1354-r2.3` two-peer warm-`AuthCache` 4-boundary in-flight barrier schedule:
     * pauses real HTTP callers on Peer A at (1) writer reservation, (2) pre-effect commit,
     * (3) idempotent receipt replay, and (4) final output disclosure while Peer B mutates standing.
     */
    fun verifyTwoPeerFourBoundaryAuthoritySchedule(c: TwoPeerCluster) {
        verifyBoundary1WriterReservation(c)
        verifyBoundary2PreEffectCommit(c)
        verifyBoundary3IdempotentReceiptReplay(c)
        verifyBoundary4FinalDisclosure(c)
    }

    @Suppress("LongMethod")
    private fun verifyBoundary1WriterReservation(c: TwoPeerCluster) {
        // Warm AuthCache on Peer A before each case.
        getSys(c.portA, c.wsA, "/pages", c.authorJwt).statusCode() shouldBe 200
        getSys(c.portA, c.wsA, "/sites/${c.siteA}", c.adminJwt).statusCode() shouldBe 200

        // (a) Design create (JSON & UI CSRF): pause at reservation (recheck #2) -> Peer B demotes author -> viewer -> 403, 0 pages!
        val pageJson = pageJson("ResPause1354", "/res-pause-1354")
        val jsonRes =
            runPaused(c.authorId, targetCall = 2, onPaused = {
                setRole(c.jdbc, c.wsA, c.authorId, "viewer")
            }) {
                postSys(c.portA, c.wsA, "/pages", """{"body":$pageJson}""", c.authorJwt)
            }
        jsonRes.statusCode() shouldBe 403
        countPagesByName(c.jdbc, c.wsA, "ResPause1354") shouldBe 0
        setRole(c.jdbc, c.wsA, c.authorId, "author")
        postSys(c.portA, c.wsA, "/pages", """{"body":$pageJson}""", c.authorJwt).statusCode() shouldBe 201

        // UI CSRF create paused at reservation -> demote -> 403 -> restore -> 303!
        val uiPageJson = pageJson("ResPauseUi1354", "/res-pause-ui-1354")
        val uiRes =
            runPaused(c.authorId, targetCall = 2, onPaused = {
                setRole(c.jdbc, c.wsA, c.authorId, "viewer")
            }) {
                given()
                    .port(c.portA)
                    .asSession(c.authorJwt)
                    .redirects()
                    .follow(false)
                    .contentType(ContentType.URLENC)
                    .formParam("body", uiPageJson)
                    .post("/pages-admin/${c.wsA}/pages")
                    .then()
                    .extract()
            }
        uiRes.statusCode() shouldBe 403
        countPagesByName(c.jdbc, c.wsA, "ResPauseUi1354") shouldBe 0
        setRole(c.jdbc, c.wsA, c.authorId, "author")
        given()
            .port(c.portA)
            .asSession(c.authorJwt)
            .redirects()
            .follow(false)
            .contentType(ContentType.URLENC)
            .formParam("body", uiPageJson)
            .post("/pages-admin/${c.wsA}/pages")
            .statusCode() shouldBe 303

        // (b1) Site setGrant paused at reservation (recheck #2) -> Peer B demotes admin -> author -> 403, 0 grants!
        val grantId = UUID.randomUUID()
        val siteRev = readSiteRev(c.jdbc, c.wsA, c.siteA)
        val grantBody =
            """{"expected_revision":$siteRev,"value":{"source":"faq","store_binding_id":"${c.bindingA}",""" +
                """"shape":"PeerFaq@1","fields":["title"],"predicate":"published_records","audience":"public","enabled":true}}"""
        val grantRes =
            runPaused(c.adminId, targetCall = 2, onPaused = {
                setRole(c.jdbc, c.wsA, c.adminId, "author")
            }) {
                putSys(c.portA, c.wsA, "/sites/${c.siteA}/grants/$grantId", grantBody, c.adminJwt)
            }
        grantRes.statusCode() shouldBe 403
        readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe siteRev
        setRole(c.jdbc, c.wsA, c.adminId, "workspace_admin")
        putSys(c.portA, c.wsA, "/sites/${c.siteA}/grants/$grantId", grantBody, c.adminJwt).statusCode() shouldBe 200

        // (b2) Sibling site verb setPolicy paused at reservation -> Peer B bumps MFA epoch -> 401, revision unchanged -> restore -> 200!
        val polRev = readSiteRev(c.jdbc, c.wsA, c.siteA)
        val polBody = """{"expected_revision":$polRev,"value":{"mode":"public"}}"""
        val polRes =
            runPaused(c.adminId, targetCall = 2, onPaused = {
                c.jdbc.update("UPDATE member_authenticators SET epoch = 2 WHERE member_id = ?", c.adminId)
            }) {
                putSys(c.portA, c.wsA, "/sites/${c.siteA}/policies/public-directory", polBody, c.adminJwt)
            }
        polRes.statusCode() shouldBe 401
        readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe polRev
        c.jdbc.update("UPDATE member_authenticators SET epoch = 1 WHERE member_id = ?", c.adminId)
        putSys(c.portA, c.wsA, "/sites/${c.siteA}/policies/public-directory", polBody, c.adminJwt).statusCode() shouldBe 200
    }

    @Suppress("LongMethod")
    private fun verifyBoundary2PreEffectCommit(c: TwoPeerCluster) {
        // Warm AuthCache on Peer A.
        val created = postSys(c.portA, c.wsA, "/pages", """{"body":${pageJson("CommitPause1354", "/commit-p")}}""", c.authorJwt)
        created.statusCode() shouldBe 201
        val pageData = mapper.readTree(created.asString()).path("data")
        val pageId = pageData.path("id").asText()
        val origHash = pageData.path("hash").asText()

        // (a) Design replace paused at pre-effect commit (recheck #3 inside writer lock) ->
        // remove membership -> 403, hash unchanged on Peer B!
        val replBody = """{"expected_hash":"$origHash","body":${pageJson("CommitPause1354", "/commit-p-v2")}}"""
        val replRes =
            runPaused(c.authorId, targetCall = 3, onPaused = {
                c.jdbc.update("DELETE FROM workspace_members WHERE workspace_id = ? AND user_id = ?", c.wsA, c.authorId)
            }) {
                putSys(c.portA, c.wsA, "/pages/$pageId", replBody, c.authorJwt)
            }
        replRes.statusCode() shouldBe 403
        c.jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'author')", c.wsA, c.authorId)
        mapper
            .readTree(getSys(c.portB, c.wsA, "/pages/$pageId", c.authorJwt).asString())
            .path("data")
            .path("hash")
            .asText() shouldBe origHash
        putSys(c.portA, c.wsA, "/pages/$pageId", replBody, c.authorJwt).statusCode() shouldBe 200

        // (b) Sibling site verb setOrigin paused at pre-effect commit (recheck #3) -> demote admin -> 403, origin unchanged on Peer B!
        val origSiteRev = readSiteRev(c.jdbc, c.wsA, c.siteA)
        val originBody = """{"expected_revision":$origSiteRev,"value":"https://changed-origin.pages1354.test"}"""
        val originRes =
            runPaused(c.adminId, targetCall = 3, onPaused = {
                setRole(c.jdbc, c.wsA, c.adminId, "viewer")
            }) {
                putSys(c.portA, c.wsA, "/sites/${c.siteA}/origin", originBody, c.adminJwt)
            }
        originRes.statusCode() shouldBe 403
        readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe origSiteRev
        setRole(c.jdbc, c.wsA, c.adminId, "workspace_admin")
        putSys(c.portA, c.wsA, "/sites/${c.siteA}/origin", originBody, c.adminJwt).statusCode() shouldBe 200

        // (c) Editorial record publish paused at pre-effect commit (recheck #3) -> demote author -> 403, stays unpublished on Peer B!
        val recCreated =
            given()
                .port(c.portA)
                .asSession(c.authorJwt)
                .header("Idempotency-Key", "pub-pause-seed")
                .contentType(ContentType.JSON)
                .body("""{"slug":"pub-pause","shape_version":"PeerFaq@1","values":{"title":"PubPauseSecret"}}""")
                .post("/api/system/v1/workspaces/${c.wsA}/sites/${c.siteA}/types/faq/records")
                .then()
                .extract()
        recCreated.statusCode() shouldBe 201
        val recId =
            mapper
                .readTree(recCreated.asString())
                .path("data")
                .path("id")
                .asText()
        val pubRes =
            runPaused(c.authorId, targetCall = 3, onPaused = {
                setRole(c.jdbc, c.wsA, c.authorId, "viewer")
            }) {
                postSys(c.portA, c.wsA, "/sites/${c.siteA}/types/faq/records/$recId/publish", """{"expected_revision":1}""", c.authorJwt)
            }
        pubRes.statusCode() shouldBe 403
        setRole(c.jdbc, c.wsA, c.authorId, "author")
        val afterRec =
            mapper
                .readTree(
                    getSys(c.portB, c.wsA, "/sites/${c.siteA}/types/faq/records/$recId", c.authorJwt).asString(),
                ).path("data")
        afterRec.path("published_revision").let { it.isMissingNode || it.isNull } shouldBe true
        postSys(c.portA, c.wsA, "/sites/${c.siteA}/types/faq/records/$recId/publish", """{"expected_revision":1}""", c.authorJwt)
            .statusCode() shouldBe 200
    }

    private fun verifyBoundary3IdempotentReceiptReplay(c: TwoPeerCluster) {
        val idemKey = "idem-replay-${UUID.randomUUID().toString().take(8)}"
        val payload = """{"slug":"replay-rec","shape_version":"PeerFaq@1","values":{"title":"ReplaySecret1354"}}"""
        val first =
            given()
                .port(c.portA)
                .asSession(c.authorJwt)
                .header("Idempotency-Key", idemKey)
                .contentType(ContentType.JSON)
                .body(payload)
                .post("/api/system/v1/workspaces/${c.wsA}/sites/${c.siteA}/types/faq/records")
                .then()
                .extract()
        first.statusCode() shouldBe 201
        val firstId =
            mapper
                .readTree(first.asString())
                .path("data")
                .path("id")
                .asText()

        // Pause replay POST at replay disclosure recheck
        // (call #4 in executeSessionCreateWire -> checkSettledCreateReplay) -> demote -> 403!
        val replayDenied =
            runPaused(c.authorId, targetCall = 4, onPaused = {
                setRole(c.jdbc, c.wsA, c.authorId, "viewer")
            }) {
                given()
                    .port(c.portA)
                    .asSession(c.authorJwt)
                    .header("Idempotency-Key", idemKey)
                    .contentType(ContentType.JSON)
                    .body(payload)
                    .post("/api/system/v1/workspaces/${c.wsA}/sites/${c.siteA}/types/faq/records")
                    .then()
                    .extract()
            }
        replayDenied.statusCode() shouldBe 403
        replayDenied.asString() shouldNotContain firstId
        replayDenied.asString() shouldNotContain "ReplaySecret1354"

        // Restore author on Peer B -> idempotent replay succeeds (200) returning the same record ID!
        setRole(c.jdbc, c.wsA, c.authorId, "author")
        val replayOk =
            given()
                .port(c.portA)
                .asSession(c.authorJwt)
                .header("Idempotency-Key", idemKey)
                .contentType(ContentType.JSON)
                .body(payload)
                .post("/api/system/v1/workspaces/${c.wsA}/sites/${c.siteA}/types/faq/records")
                .then()
                .extract()
        replayOk.statusCode() shouldBe 200
        mapper
            .readTree(replayOk.asString())
            .path("data")
            .path("id")
            .asText() shouldBe firstId
    }

    private fun verifyBoundary4FinalDisclosure(c: TwoPeerCluster) {
        val created = postSys(c.portA, c.wsA, "/pages", """{"body":${pageJson("DisclosePage1354", "/disc-p")}}""", c.authorJwt)
        created.statusCode() shouldBe 201
        val pageId =
            mapper
                .readTree(created.asString())
                .path("data")
                .path("id")
                .asText()
        val recResp =
            given()
                .port(c.portA)
                .asSession(c.authorJwt)
                .header("Idempotency-Key", "disc-rec-seed")
                .contentType(ContentType.JSON)
                .body("""{"slug":"disc-rec","shape_version":"PeerFaq@1","values":{"title":"DiscloseSecretValue"}}""")
                .post("/api/system/v1/workspaces/${c.wsA}/sites/${c.siteA}/types/faq/records")
                .then()
                .extract()
        recResp.statusCode() shouldBe 201
        val recId =
            mapper
                .readTree(recResp.asString())
                .path("data")
                .path("id")
                .asText()

        // (a) Design read final disclosure (recheck #2) -> remove membership -> 403, 0 private fields!
        val pageDisc =
            runPaused(c.authorId, targetCall = 2, onPaused = {
                c.jdbc.update("DELETE FROM workspace_members WHERE workspace_id = ? AND user_id = ?", c.wsA, c.authorId)
            }) {
                getSys(c.portA, c.wsA, "/pages/$pageId", c.authorJwt)
            }
        pageDisc.statusCode() shouldBe 403
        pageDisc.asString() shouldNotContain "DisclosePage1354"
        c.jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'author')", c.wsA, c.authorId)
        getSys(c.portA, c.wsA, "/pages/$pageId", c.authorJwt).statusCode() shouldBe 200

        // (b) Site status GET final disclosure (recheck #2) -> demote admin -> 403, 0 private site fields!
        val siteDisc =
            runPaused(c.adminId, targetCall = 2, onPaused = {
                setRole(c.jdbc, c.wsA, c.adminId, "viewer")
            }) {
                getSys(c.portA, c.wsA, "/sites/${c.siteA}", c.adminJwt)
            }
        siteDisc.statusCode() shouldBe 403
        siteDisc.asString() shouldNotContain "changed-origin.pages1354.test"
        setRole(c.jdbc, c.wsA, c.adminId, "workspace_admin")
        getSys(c.portA, c.wsA, "/sites/${c.siteA}", c.adminJwt).statusCode() shouldBe 200

        // (c) Editorial record GET final disclosure (recheck #2) -> remove membership -> 403, 0 record values!
        val recDisc =
            runPaused(c.authorId, targetCall = 2, onPaused = {
                c.jdbc.update("DELETE FROM workspace_members WHERE workspace_id = ? AND user_id = ?", c.wsA, c.authorId)
            }) {
                getSys(c.portA, c.wsA, "/sites/${c.siteA}/types/faq/records/$recId", c.authorJwt)
            }
        recDisc.statusCode() shouldBe 403
        recDisc.asString() shouldNotContain "DiscloseSecretValue"
        c.jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'author')", c.wsA, c.authorId)
        getSys(c.portA, c.wsA, "/sites/${c.siteA}/types/faq/records/$recId", c.authorJwt).statusCode() shouldBe 200
    }

    /**
     * Full `#1354-r2.4` real two-peer HTTP JSON & CSRF reconciliation matrix:
     * stock `503`, non-admin `403`, foreign held site vs absent UUID opaque `404` with `0` authority/evidence
     * calls and unchanged Peer B witness/markers/hold/revision, failed/timed-out `503`, and delayed affirmative
     * `200` JSON + `303` UI recovery + lost-reply retry.
     */
    @Suppress("LongMethod")
    fun verifyTwoPeerReconcileHttpMatrix(c: TwoPeerCluster) {
        val witnessAuthB = requireNotNull(c.peerB.getBean(DesignCompatibility::class.java).authority)
        val custody = DirectoryCustodyExtension(c.witnessDir, c.witnessIdentity)

        // Hold BOTH wsA (siteA) and wsB (siteB) on the shared DirectoryWitness and record valid custody R1 reports!
        val evidenceA = holdWorkspaceAndRecordReport(c.installationId, c.witnessDir, c.witnessIdentity, custody, c.wsA)
        val evidenceB = holdWorkspaceAndRecordReport(c.installationId, c.witnessDir, c.witnessIdentity, custody, c.wsB)
        val revA = readSiteRev(c.jdbc, c.wsA, c.siteA)
        val revB = readSiteRev(c.jdbc, c.wsB, c.siteB)
        val headB = witnessAuthB.observe(ContinuityScope(c.installationId, c.wsB))
        headB.state shouldBe WorkspacePrefix.State.HELD

        // 1. Stock boot refusal on Peer B (default ReconcileAuthority { UNAVAILABLE }): owned held siteA -> 503 page.unavailable;
        //    non-admin (author) -> 403 auth.role_required.
        val stockJson =
            postSys(c.portB, c.wsA, "/sites/${c.siteA}/reconcile", """{"expected_revision":$revA,"evidence_id":"$evidenceA"}""", c.adminJwt)
        stockJson.statusCode() shouldBe 503
        stockJson.asString() shouldContain PagesErrorCodes.PAGE_UNAVAILABLE
        getUi(c.portB, c.wsA, "/sites/${c.siteA}/reconcile", c.adminJwt).statusCode() shouldBe 503
        postUiReconcile(c.portB, c.wsA, c.siteA, revA, evidenceA.toString(), c.adminJwt).statusCode() shouldBe 503
        postSys(c.portB, c.wsA, "/sites/${c.siteA}/reconcile", """{"expected_revision":$revA,"evidence_id":"$evidenceA"}""", c.authorJwt)
            .statusCode() shouldBe 403

        // 2. Foreign held siteB vs absent UUID confinement on Peer A with counting affirmative ReconcileAuthority:
        //    identical opaque 404 across JSON POST and UI GET/POST, 0 authority calls, 0 evidence consumption, unchanged Peer B state!
        val authCalls = AtomicInteger(0)
        activeReconcile.set {
            authCalls.incrementAndGet()
            ReconcileAuthority.Decision.ADMINISTRATOR
        }
        val absentId = UUID.randomUUID()
        val foreignJson =
            postSys(c.portA, c.wsA, "/sites/${c.siteB}/reconcile", """{"expected_revision":$revB,"evidence_id":"$evidenceB"}""", c.adminJwt)
        val absentJson =
            postSys(c.portA, c.wsA, "/sites/$absentId/reconcile", """{"expected_revision":$revB,"evidence_id":"$evidenceB"}""", c.adminJwt)
        foreignJson.statusCode() shouldBe 404
        absentJson.statusCode() shouldBe 404
        foreignJson.asString() shouldContain PagesErrorCodes.PAGE_NOT_FOUND
        absentJson.asString() shouldContain PagesErrorCodes.PAGE_NOT_FOUND

        val foreignUiGet = getUi(c.portA, c.wsA, "/sites/${c.siteB}/reconcile", c.adminJwt)
        val absentUiGet = getUi(c.portA, c.wsA, "/sites/$absentId/reconcile", c.adminJwt)
        foreignUiGet.statusCode() shouldBe 404
        absentUiGet.statusCode() shouldBe 404
        val foreignUiPost = postUiReconcile(c.portA, c.wsA, c.siteB, revB, evidenceB.toString(), c.adminJwt)
        val absentUiPost = postUiReconcile(c.portA, c.wsA, absentId, revB, evidenceB.toString(), c.adminJwt)
        foreignUiPost.statusCode() shouldBe 404
        absentUiPost.statusCode() shouldBe 404

        authCalls.get() shouldBe 0
        custody.findReport(evidenceB)?.consumedBy shouldBe null
        assertPrefixUnchanged(witnessAuthB.observe(ContinuityScope(c.installationId, c.wsB)), headB)
        readSiteRev(c.jdbc, c.wsB, c.siteB) shouldBe revB

        // 3. Owned held siteA: NOT_ADMINISTRATOR (403), thrown failure (503), and deadline timeout (503) leave Peer B state untouched!
        val headA = witnessAuthB.observe(ContinuityScope(c.installationId, c.wsA))
        activeReconcile.set { ReconcileAuthority.Decision.NOT_ADMINISTRATOR }
        postSys(c.portA, c.wsA, "/sites/${c.siteA}/reconcile", """{"expected_revision":$revA,"evidence_id":"$evidenceA"}""", c.adminJwt)
            .statusCode() shouldBe 403
        getUi(c.portA, c.wsA, "/sites/${c.siteA}/reconcile", c.adminJwt).statusCode() shouldBe 403
        postUiReconcile(c.portA, c.wsA, c.siteA, revA, evidenceA.toString(), c.adminJwt).statusCode() shouldBe 403

        activeReconcile.set { throw IllegalStateException("authority-backend-fault") }
        postSys(c.portA, c.wsA, "/sites/${c.siteA}/reconcile", """{"expected_revision":$revA,"evidence_id":"$evidenceA"}""", c.adminJwt)
            .statusCode() shouldBe 503
        getUi(c.portA, c.wsA, "/sites/${c.siteA}/reconcile", c.adminJwt).statusCode() shouldBe 503
        postUiReconcile(c.portA, c.wsA, c.siteA, revA, evidenceA.toString(), c.adminJwt).statusCode() shouldBe 503

        // Slow authority exceeding deadline-ms (800ms -> sleeps 2500ms) returns bounded 503 page.unavailable!
        val slow = SlowAuthority(2_500L)
        activeReconcile.set { slow.decide() }
        val timedOutJson =
            postSys(c.portA, c.wsA, "/sites/${c.siteA}/reconcile", """{"expected_revision":$revA,"evidence_id":"$evidenceA"}""", c.adminJwt)
        timedOutJson.statusCode() shouldBe 503
        timedOutJson.asString() shouldContain PagesErrorCodes.PAGE_UNAVAILABLE
        slow.awaitInterrupted(1)
        postUiReconcile(c.portA, c.wsA, c.siteA, revA, evidenceA.toString(), c.adminJwt).statusCode() shouldBe 503
        // The refused form asks twice: the command, then the recovery view it redisplays.
        slow.awaitInterrupted(3)
        custody.findReport(evidenceA)?.consumedBy shouldBe null
        assertPrefixUnchanged(witnessAuthB.observe(ContinuityScope(c.installationId, c.wsA)), headA)
        readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe revA

        // 4. Delayed affirmative ADMINISTRATOR within deadline (200ms < 800ms):
        //    (a) JSON POST settles wsA (200), lifts hold on Peer B, advances witness, and replays cleanly;
        //    (b) UI CSRF POST settles wsB (303 redirect to /pages-admin/{wsB}/sites/{siteB}) and lifts hold on Peer B!
        activeReconcile.set {
            Thread.sleep(200L)
            ReconcileAuthority.Decision.ADMINISTRATOR
        }
        val settledJson =
            postSys(c.portA, c.wsA, "/sites/${c.siteA}/reconcile", """{"expected_revision":$revA,"evidence_id":"$evidenceA"}""", c.adminJwt)
        settledJson.statusCode() shouldBe 200
        witnessAuthB.observe(ContinuityScope(c.installationId, c.wsA)).state shouldBe WorkspacePrefix.State.READY
        getSys(c.portB, c.wsA, "/sites/${c.siteA}", c.adminJwt).statusCode() shouldBe 200
        // Already-released retry refuses 409 page.recovery_hold (no double release!).
        postSys(c.portA, c.wsA, "/sites/${c.siteA}/reconcile", """{"expected_revision":$revA,"evidence_id":"$evidenceA"}""", c.adminJwt)
            .statusCode() shouldBe 409

        val uiGetB = getUi(c.portA, c.wsB, "/sites/${c.siteB}/reconcile", c.adminWsBJwt)
        uiGetB.statusCode() shouldBe 200
        val settledUi = postUiReconcile(c.portA, c.wsB, c.siteB, revB, evidenceB.toString(), c.adminWsBJwt)
        settledUi.statusCode() shouldBe 303
        settledUi.header("Location") shouldBe "/pages-admin/${c.wsB}/sites/${c.siteB}"
        witnessAuthB.observe(ContinuityScope(c.installationId, c.wsB)).state shouldBe WorkspacePrefix.State.READY
        getSys(c.portB, c.wsB, "/sites/${c.siteB}", c.adminWsBJwt).statusCode() shouldBe 200
    }

    /** An authority slower than the deadline that records whether the timed-out request stopped it (#1354-r6.1). */
    private class SlowAuthority(
        private val sleepMs: Long,
    ) {
        private val interrupted = AtomicInteger()
        private val inside = AtomicInteger()

        fun decide(): ReconcileAuthority.Decision {
            inside.incrementAndGet()
            try {
                Thread.sleep(sleepMs)
                return ReconcileAuthority.Decision.ADMINISTRATOR
            } catch (stopped: InterruptedException) {
                interrupted.incrementAndGet()
                throw stopped
            } finally {
                inside.decrementAndGet()
            }
        }

        /** Within one second of the answer [count] checks were interrupted and no check thread is still in here. */
        fun awaitInterrupted(count: Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (System.nanoTime() < deadline && (interrupted.get() < count || inside.get() > 0)) Thread.sleep(5)
            interrupted.get() shouldBe count
            inside.get() shouldBe 0
            Thread
                .getAllStackTraces()
                .filterKeys { it.name == "dp-pages-reconcile-auth" }
                .values
                .count { frames -> frames.any { it.className == SlowAuthority::class.java.name } } shouldBe 0
        }
    }

    private fun assertPrefixUnchanged(
        actual: WorkspacePrefix,
        expected: WorkspacePrefix,
    ) {
        actual.state shouldBe expected.state
        actual.deployment shouldBe expected.deployment
        actual.holdGeneration shouldBe expected.holdGeneration
        actual.position shouldBe expected.position
        actual.markers shouldBe expected.markers
    }

    /**
     * The production reconciliation over the custody files themselves. The packaged witness writer serves those files only
     * when another operating-system user owns them, which one test process cannot arrange.
     */
    @Suppress("LongParameterList")
    internal fun reconciliation(
        custody: DirectoryCustodyExtension,
        compatibility: DesignCompatibility,
        transactions: org.springframework.transaction.PlatformTransactionManager,
        jdbc: JdbcOperations,
        authority: ReconcileAuthority,
        authorityTimeoutMs: Long,
    ) = co.datapipelines.application.pages.SiteReconciliation(
        continuity = checkNotNull(compatibility.continuity),
        witness = checkNotNull(compatibility.authority),
        transaction =
            org.springframework.transaction.support
                .TransactionTemplate(transactions),
        jdbc = jdbc,
        authority = authority,
        evidence =
            co.datapipelines.application.pages
                .WitnessRecoveryEvidenceAdapter(custody),
        reconciliationPort = custody,
        contentProbe =
            compatibility.contentStores?.asLazyMarkerProbe()
                ?: co.datapipelines.pages.ContentMarkerProbe { _, _ -> null },
        authorityTimeoutMs = authorityTimeoutMs,
    )

    /** Closes a workspace as a confirmed hold and records the custody report that a reconciliation must name. */
    internal fun holdWorkspaceAndRecordReport(
        installationId: UUID,
        witnessDir: Path,
        identity: WitnessIdentity,
        custody: DirectoryCustodyExtension,
        wsId: UUID,
    ): UUID {
        val scope = ContinuityScope(installationId, wsId)
        val custodyAuth = WorkspaceAuthority(DirectoryWitness(witnessDir, identity))
        val before = custodyAuth.observe(scope)
        val ready = if (before.state == WorkspacePrefix.State.UNUSED) custodyAuth.join(before) else before
        val held = custodyAuth.close(ready)
        held.state shouldBe WorkspacePrefix.State.HELD
        val markers = requireNotNull(held.markers)
        val participants =
            buildList {
                add(ReportParticipant("metadata", null, 0L, true))
                markers.metadata.store?.let { store ->
                    add(ReportParticipant("content", store.bindingId, store.generation, true))
                }
            }
        val evidenceId = UUID.randomUUID()
        val head = DirectoryWitness(witnessDir, identity).read().head
        custody.recordReport(
            RecordReportRequest(
                expectedHead = head,
                evidenceId = evidenceId,
                workspaceId = wsId,
                holdGeneration = requireNotNull(held.holdGeneration),
                holdPosition = requireNotNull(held.position),
                markers = markers,
                participants = participants,
                manifestDigest = PagesHostDispatchBudgetSeeding.sha256Hex("manifest-$wsId".toByteArray()),
            ),
        )
        return evidenceId
    }

    internal fun <T> runPaused(
        targetUserId: UUID,
        targetCall: Int,
        onPaused: () -> Unit,
        action: () -> T,
    ): T {
        val plan = PausePlan(targetUserId, targetCall)
        activePause.set(plan)
        val exec = Executors.newSingleThreadExecutor()
        return try {
            val future = exec.submit(Callable { action() })
            plan.entered.await(10, TimeUnit.SECONDS) shouldBe true
            try {
                onPaused()
            } finally {
                plan.release.countDown()
            }
            future.get(15, TimeUnit.SECONDS)
        } finally {
            activePause.set(null)
            plan.release.countDown()
            exec.shutdownNow()
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun seedTwoPeerData(
        peerA: ServletWebServerApplicationContext,
        peerB: ServletWebServerApplicationContext,
        fleetBytes: ByteArray,
        postgres: PostgreSQLContainer,
        dbName: String,
        dbUrl: String,
        schema: String,
        installationId: UUID,
        identity: WitnessIdentity,
        witnessDir: Path,
        wsA: UUID,
        wsB: UUID,
        siteA: UUID,
        siteB: UUID,
        bindingA: UUID,
        cleanup: () -> Unit,
    ): TwoPeerCluster {
        val jdbc = peerA.getBean(JdbcOperations::class.java)
        val designWriter = peerA.getBean(DesignWriter::class.java)
        val stores = requireNotNull(peerA.getBean(DesignCompatibility::class.java).contentStores)
        val supported = PagesCapabilities.verifyBuild(fleetBytes)

        PagesHostDispatchBudgetSeeding.seedWorkspaceSiteAndStore(
            jdbc,
            designWriter,
            stores,
            supported,
            wsA,
            siteA,
            bindingA,
            postgres,
            dbName,
            schema,
            "peer-a.pages1354.test",
        )
        jdbc.update("UPDATE workspaces SET name = ? WHERE id = ?", WS_A_NAME, wsA)
        jdbc.update("UPDATE sites SET name = 'community', enabled = false WHERE id = ?", siteA)

        // Seed wsB + siteB via DesignWriter so wsB is also witness-enrolled!
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Peer WS B')", wsB, WS_B_NAME)
        designWriter.site(wsB, {}) { db ->
            db
                .prepareStatement(
                    "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                        "VALUES (?, ?, 'foreign-site', false, 1, '{}'::jsonb, '{}'::jsonb)",
                ).use { st ->
                    st.setObject(1, siteB)
                    st.setObject(2, wsB)
                    st.executeUpdate()
                }
            1L
        }

        val authorId = UUID.randomUUID()
        val adminId = UUID.randomUUID()
        val authorEmail = "tp-author-${authorId.toString().take(8)}@pages1354.test"
        val adminEmail = "tp-admin-${adminId.toString().take(8)}@pages1354.test"
        seedUser(jdbc, dbUrl, postgres, authorId, authorEmail)
        seedUser(jdbc, dbUrl, postgres, adminId, adminEmail)
        jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'author')", wsA, authorId)
        jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'workspace_admin')", wsA, adminId)
        jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'workspace_admin')", wsB, adminId)

        val shapeId = UUID.randomUUID()
        val shapeJson =
            """{"fields":[{"id":"title","label":"Title","nullable":false,"type":"STRING"}],""" +
                """"name":"PeerFaq","projections":{"editor":["title"],"public":["title"]}}"""
        val shapeHash = PagesHostDispatchBudgetSeeding.sha256Hex(shapeJson.toByteArray())
        jdbc.update(
            "INSERT INTO shapes(id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, 'PeerFaq', NULL, 1, 2)",
            shapeId,
            wsA,
        )
        jdbc.update(
            "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, released_at, released_by) " +
                "VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), ?)",
            wsA,
            shapeId,
            shapeJson,
            shapeHash,
            authorId,
            authorId,
        )
        jdbc.update("UPDATE shapes SET current_version = 1 WHERE workspace_id = ? AND id = ?", wsA, shapeId)
        jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'faq', ?, 1)",
            wsA,
            siteA,
            shapeId,
        )

        val now = Instant.now().epochSecond
        val authorJwt =
            E2eSession.jwt(
                JWT_SECRET,
                authorId.toString(),
                authorEmail,
                workspace = WS_A_NAME,
                mfaAt = now,
                mfaEpoch = 1,
                seedAuthenticator = false,
            )
        val adminJwt =
            E2eSession.jwt(
                JWT_SECRET,
                adminId.toString(),
                adminEmail,
                workspace = WS_A_NAME,
                mfaAt = now,
                mfaEpoch = 1,
                seedAuthenticator = false,
            )
        val adminWsBJwt =
            E2eSession.jwt(
                JWT_SECRET,
                adminId.toString(),
                adminEmail,
                workspace = WS_B_NAME,
                mfaAt = now,
                mfaEpoch = 1,
                seedAuthenticator = false,
            )
        return TwoPeerCluster(
            peerA = peerA,
            peerB = peerB,
            portA = requireNotNull(peerA.webServer).port,
            portB = requireNotNull(peerB.webServer).port,
            jdbc = jdbc,
            dbUrl = dbUrl,
            postgres = postgres,
            installationId = installationId,
            witnessIdentity = identity,
            witnessDir = witnessDir,
            wsA = wsA,
            wsB = wsB,
            siteA = siteA,
            siteB = siteB,
            bindingA = bindingA,
            shapeId = shapeId,
            authorId = authorId,
            adminId = adminId,
            authorEmail = authorEmail,
            adminEmail = adminEmail,
            authorJwt = authorJwt,
            adminJwt = adminJwt,
            adminWsBJwt = adminWsBJwt,
            cleanup = cleanup,
        )
    }

    private fun provisionWitnessWithCutover(
        installationId: UUID,
        identity: WitnessIdentity,
        witnessDir: Path,
        enrollFile: Path,
        tuple: BindingTuple,
    ): Pair<String, AutoCloseable> {
        Files.createFile(witnessDir.resolve("writer.lock"))
        val location = WitnessLocation.Directory(witnessDir)
        val custodian = RegistryCustodian(enrollFile)
        val virgin =
            custodian.first(EnrollmentRecord(1L, installationId, EnrollmentPhase.ENROLLING, false, location, emptyMap(), emptyList()))
        val active =
            custodian.update(virgin) { cur ->
                EnrollmentRecord(2L, cur.installation, EnrollmentPhase.ACTIVE, true, cur.witness, emptyMap(), emptyList())
            }
        val withStore =
            custodian.update(active) { cur ->
                EnrollmentRecord(
                    3L,
                    cur.installation,
                    EnrollmentPhase.ACTIVE,
                    true,
                    cur.witness,
                    mapOf(tuple to SettlementPackage.ORDINARY),
                    emptyList(),
                )
            }
        writeSeedAndReceipt(witnessDir, enrollFile, installationId, identity, location, virgin, active, withStore)
        val witness = DirectoryWitness(witnessDir, identity)
        DirectoryCustodyExtension(witnessDir, identity).writeCutoverOnce(witness.read().head)
        Files.setPosixFilePermissions(witnessDir, PosixFilePermissions.fromString("rwxr-xr-x"))
        val writer = DirectoryTransitionWriter(location, identity, System.getProperty("user.name"))
        Thread(
            {
                while (true) {
                    if (runCatching { writer.serveOne() }.isFailure) break
                }
            },
            "dp-tp-witness-writer",
        ).apply {
            isDaemon = true
            start()
        }
        val targetJson = WitnessCoordinates.encode(WitnessCoordinates.fields(location)).toString(Charsets.UTF_8)
        return targetJson to writer
    }

    @Suppress("LongParameterList")
    private fun writeSeedAndReceipt(
        witnessDir: Path,
        enrollFile: Path,
        installationId: UUID,
        identity: WitnessIdentity,
        location: WitnessLocation.Directory,
        virgin: RegistryPin,
        active: RegistryPin,
        withStore: RegistryPin,
    ) {
        val attempt =
            mapOf(
                "format" to 1L,
                "installation_id" to installationId.toString(),
                "attempt_id" to UUID.randomUUID().toString(),
                "predecessor_digest" to null,
            )
        val reqs =
            mapOf(
                "required_ids" to emptyList<String>(),
                "schema_floors" to emptyMap<String, Long>(),
                "writer_floors" to emptyMap<String, Long>(),
                "active_pins" to emptyList<String>(),
                "rollback_pins" to emptyList<String>(),
            )
        val seedBytes =
            WitnessCoordinates.encode(
                attempt +
                    mapOf(
                        "witness_id" to identity.witness.toString(),
                        "predecessor_sequence" to null,
                        "predecessor_fence" to null,
                        "epoch" to 1L,
                        "admission_generation" to 1L,
                        "before_generation" to virgin.generation,
                        "before_digest" to virgin.digest,
                        "after_generation" to active.generation,
                        "after_digest" to active.digest,
                        "seed" to (attempt + reqs),
                    ),
            )
        DirectoryWitness(witnessDir, identity).provision(1L, seedBytes)
        val receiptBytes =
            WitnessCoordinates.encode(
                mapOf(
                    "format" to 1L,
                    "installation_id" to installationId.toString(),
                    "witness_id" to identity.witness.toString(),
                    "witness_target" to WitnessCoordinates.fields(location),
                    "epoch" to 1L,
                    "admission" to 1L,
                    "generation" to withStore.generation,
                    "digest" to withStore.digest,
                ),
            )
        Files.write(enrollFile.resolveSibling("${enrollFile.fileName}.admission"), receiptBytes)
    }

    @Suppress("LongParameterList")
    private fun bootEnrolledPeer(
        postgres: PostgreSQLContainer,
        jdbcUrl: String,
        installationId: UUID,
        witnessTargetJson: String,
        enrollFile: Path,
        fleetFile: Path,
        fleetSha: String,
        deadlineMs: Long,
        configClass: Class<*>,
    ): ServletWebServerApplicationContext {
        val props =
            PagesTwoPeerHelpers.baseSpringProps(
                jdbcUrl = jdbcUrl,
                pgUser = postgres.username,
                pgPass = postgres.password,
                jwtSecret = JWT_SECRET,
            )
        props.putAll(
            mapOf(
                "DATAPIPELINES_PAGES_DEADLINE_MS" to deadlineMs.toString(),
                "DATAPIPELINES_PAGES_INSTALLATION_ID" to installationId.toString(),
                "DATAPIPELINES_PAGES_WITNESS_TARGET" to witnessTargetJson,
                "DATAPIPELINES_PAGES_ENROLLMENT_FILE" to enrollFile.toAbsolutePath().toString(),
                "datapipelines.pages.deadline-ms" to deadlineMs.toString(),
                "datapipelines.pages.installation-id" to installationId.toString(),
                "datapipelines.pages.witness-target" to witnessTargetJson,
                "datapipelines.pages.enrollment-file" to enrollFile.toAbsolutePath().toString(),
                "DP_PAGES_ADMISSION_MODE" to "enrolled",
                "DP_PAGES_FLEET_CAPABILITIES_FILE" to fleetFile.toAbsolutePath().toString(),
                "DP_PAGES_FLEET_CAPABILITIES_SHA256" to fleetSha,
            ),
        )
        return SpringApplicationBuilder(DatapipelinesApplication::class.java, configClass)
            .properties(props)
            .run("--server.port=0", "--management.server.port=0") as ServletWebServerApplicationContext
    }

    private fun seedUser(
        jdbc: JdbcOperations,
        dbUrl: String,
        postgres: PostgreSQLContainer,
        userId: UUID,
        email: String,
    ) {
        jdbc.execute(
            ConnectionCallback { conn ->
                SharedE2e.insertHumanUser(
                    connection = conn,
                    id = userId,
                    email = email,
                    displayName = "Peer User",
                    provider = "local",
                    providerSubject = email,
                    isActive = true,
                    isAdmin = false,
                )
            },
        )
        E2eSession.seedAuthenticator(dbUrl, postgres.username, postgres.password, userId.toString(), epoch = 1)
    }

    internal fun setReconcileDecision(fn: (UUID) -> ReconcileAuthority.Decision) {
        activeReconcile.set(fn)
    }

    internal fun setRole(
        jdbc: JdbcOperations,
        wsId: UUID,
        userId: UUID,
        role: String,
    ) {
        jdbc.update("UPDATE workspace_members SET role = ? WHERE workspace_id = ? AND user_id = ?", role, wsId, userId)
    }

    private fun countPagesByName(
        jdbc: JdbcOperations,
        wsId: UUID,
        name: String,
    ): Int = jdbc.queryForObject("SELECT count(*) FROM pages WHERE workspace_id = ? AND name = ?", Int::class.java, wsId, name) ?: 0

    internal fun readSiteRev(
        jdbc: JdbcOperations,
        wsId: UUID,
        siteId: UUID,
    ): Long =
        requireNotNull(jdbc.queryForObject("SELECT revision FROM sites WHERE workspace_id = ? AND id = ?", Long::class.java, wsId, siteId))

    internal fun pageJson(
        name: String,
        route: String,
    ): String =
        """{"name":"$name","site":"community","route":"$route","title":"$name",""" +
            """"metadata":{"description":"$name","index":false},"layout":"single-column@1",""" +
            """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
            """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"$name"}}]},"parameters":{},"bindings":{}}"""

    internal fun getSys(
        port: Int,
        wsId: UUID,
        suffix: String,
        jwt: String,
    ): ExtractableResponse<Response> =
        given()
            .port(port)
            .asSession(jwt)
            .get("/api/system/v1/workspaces/$wsId$suffix")
            .then()
            .extract()

    internal fun postSys(
        port: Int,
        wsId: UUID,
        suffix: String,
        body: String,
        jwt: String,
    ): ExtractableResponse<Response> =
        given()
            .port(port)
            .asSession(jwt)
            .contentType(ContentType.JSON)
            .body(body)
            .post("/api/system/v1/workspaces/$wsId$suffix")
            .then()
            .extract()

    internal fun putSys(
        port: Int,
        wsId: UUID,
        suffix: String,
        body: String,
        jwt: String,
    ): ExtractableResponse<Response> =
        given()
            .port(port)
            .asSession(jwt)
            .contentType(ContentType.JSON)
            .body(body)
            .put("/api/system/v1/workspaces/$wsId$suffix")
            .then()
            .extract()

    internal fun getUi(
        port: Int,
        wsId: UUID,
        suffix: String,
        jwt: String,
    ): ExtractableResponse<Response> =
        given()
            .port(port)
            .asSession(jwt)
            .get("/pages-admin/$wsId$suffix")
            .then()
            .extract()

    @Suppress("LongParameterList")
    private fun postUiReconcile(
        port: Int,
        wsId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        evidenceId: String,
        jwt: String,
    ): ExtractableResponse<Response> =
        given()
            .port(port)
            .asSession(jwt)
            .redirects()
            .follow(false)
            .contentType(ContentType.URLENC)
            .formParam("expected_revision", expectedRevision.toString())
            .formParam("evidence_id", evidenceId)
            .post("/pages-admin/$wsId/sites/$siteId/reconcile")
            .then()
            .extract()
}
