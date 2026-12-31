package co.datapipelines.integration

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.PagesContentStorePools
import co.datapipelines.application.pages.WitnessRecoveryEvidenceAdapter
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.logcapture.SnapshotListAppender
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.PostgresCustodyExtension
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspaceAuthority
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.slf4j.LoggerFactory
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * Acceptance helpers for `#1354-r2.10`:
 * 1. Real `PostgresWitness` backend (`bootstrap.sql` + distinct runtime/operator/owner roles) exercising
 *    `B 512` ready reads and `B 537` first workspace reservation + disappeared-marker `409 page.recovery_hold`
 *    on both pre-captured UI CSRF form and System JSON POSTs;
 * 2. P5 HTTP editorial record quota `409 content.quota` and writer-pool saturation `429 page.busy` (`Retry-After: 1`)
 *    over both System JSON and UI CSRF forms;
 * 3. `B 532` currency restart (`datapipelines.org.currency.code=USD`) unblocking exposure of a previously blocked money page;
 * 4. Comprehensive `authoringEventRedaction`: a design created through both transports, record writes on both transports,
 *    a bound validation error, a branding write, a wire-cap refusal, a missing preview requirement, and, through
 *    [PagesRedactionJourney], held mints, lost mint replies, preview recovery and the mints and exchanges after them.
 */
@Suppress("TooManyFunctions", "LargeClass")
internal object PagesWitnessAndAcceptanceSupport {
    private const val JWT_SECRET = "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTQtcm8="
    private const val PLATFORM_HOST = "platform.pages1353.test"
    private val mapper = ObjectMapper()
    private val activePgWitness = AtomicReference<PgWitnessFixture?>(null)

    private data class PgWitnessFixture(
        val installationId: UUID,
        val runtimeWitness: PostgresWitness,
        val custodyExt: PostgresCustodyExtension,
    )

    @TestConfiguration(proxyBeanMethods = false)
    class PostgresWitnessPeerConfig {
        @Bean
        @Primary
        fun pgWitnessDesignCompatibility(jdbc: NamedParameterJdbcTemplate): DesignCompatibility {
            val fx = checkNotNull(activePgWitness.get())
            val authority = WorkspaceAuthority(fx.runtimeWitness)
            val continuity =
                WorkspaceContinuity(
                    fx.installationId,
                    { scope -> authority.observe(scope) },
                    { scope ->
                        checkNotNull(
                            jdbc.jdbcOperations.execute(
                                ConnectionCallback { db -> ServingParticipants.captured(db, fx.installationId, scope.workspaceId) },
                            ),
                        )
                    },
                )
            return DesignCompatibility(
                fleet =
                    PagesCapabilities.decode(
                        requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() },
                    ),
                continuity = continuity,
                authority = authority,
                reconciliationPort = fx.custodyExt,
                recoveryEvidence = WitnessRecoveryEvidenceAdapter(fx.custodyExt),
                contentStores = null,
            )
        }

        @Bean
        @Primary
        fun pgWitnessPolicyPort(): PolicyPort = PolicyPort { PolicyDecision.Approved }

        @Bean
        @Primary
        fun pgWitnessSelectionPort(): ProtectedSelectionPort = ProtectedSelectionPort { SelectionDecision.Allowed }
    }

    /**
     * Proves `B 512` ready reads and `B 537` first workspace reservation + disappeared-marker `409 page.recovery_hold`
     * on BOTH pre-captured UI CSRF form POST and System JSON POST backed by a real [PostgresWitness].
     */
    @Suppress("LongMethod")
    fun verifyPostgresWitnessBackendB512AndB537(metadataPostgres: PostgreSQLContainer) {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val metaDb = "dp_pgw_$tag"
        val metaUrl = "jdbc:postgresql://${metadataPostgres.host}:${metadataPostgres.firstMappedPort}/$metaDb"
        val installationId = UUID.randomUUID()
        val witnessId = UUID.randomUUID()
        val wsId = UUID.randomUUID()
        val authorId = UUID.randomUUID()
        val email = "pgw-$tag@pages1354.test"
        val schema = "pgw_$tag"
        val runtimeRole = "pgw_rt_$tag"
        val operatorRole = "pgw_op_$tag"
        val ownerRole = "pgw_own_$tag"
        val creds = "PgwPass1354!$tag"

        val witnessContainer =
            PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
                .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on", "-c", "synchronous_commit=on")
        var peer: ServletWebServerApplicationContext? = null
        try {
            DriverManager.getConnection(metadataPostgres.jdbcUrl, metadataPostgres.username, metadataPostgres.password).use { conn ->
                conn.createStatement().use { it.execute("""CREATE DATABASE "$metaDb"""") }
            }
            witnessContainer.start()
            val witnessSysId =
                provisionPostgresWitness(witnessContainer, schema, runtimeRole, operatorRole, ownerRole, creds, installationId, witnessId)
            val metaSysId = PagesHostDispatchBudgetSeeding.querySystemIdentifier(metadataPostgres)
            val identity = WitnessIdentity(installationId, witnessId)
            val location =
                WitnessLocation.Postgres(witnessContainer.host, witnessContainer.firstMappedPort, witnessContainer.databaseName, schema)
            val opWitness =
                PostgresWitness(
                    pgDs(witnessContainer, operatorRole, creds),
                    PrimaryWitnessPin(identity, location, witnessSysId, operatorRole, true, setOf(metaSysId)),
                )
            val rtPin = PrimaryWitnessPin(identity, location, witnessSysId, runtimeRole, false, setOf(metaSysId))
            val rtDs = pgDs(witnessContainer, runtimeRole, creds)
            val rtWitness = PostgresWitness(rtDs, rtPin)
            opWitness.provision(1L, "pgw-enroll-$tag".toByteArray())

            activePgWitness.set(PgWitnessFixture(installationId, rtWitness, PostgresCustodyExtension(rtDs, rtPin)))
            val pgwProps =
                PagesTwoPeerHelpers.baseSpringProps(
                    jdbcUrl = metaUrl,
                    pgUser = metadataPostgres.username,
                    pgPass = metadataPostgres.password,
                    jwtSecret = JWT_SECRET,
                )
            peer =
                SpringApplicationBuilder(DatapipelinesApplication::class.java, PostgresWitnessPeerConfig::class.java)
                    .properties(pgwProps)
                    .run("--server.port=0", "--management.server.port=0") as ServletWebServerApplicationContext
            val port = peer.webServer!!.port

            DriverManager.getConnection(metaUrl, metadataPostgres.username, metadataPostgres.password).use { conn ->
                conn.createStatement().use { st ->
                    st.execute("INSERT INTO workspaces(id, name, display_name) VALUES ('$wsId', 'pgw-$tag', 'PG Witness WS')")
                    SharedE2e.insertHumanUser(
                        connection = conn,
                        id = authorId,
                        email = email,
                        displayName = "PGW Author",
                        provider = "local",
                        providerSubject = email,
                        isActive = true,
                        isAdmin = false,
                    )
                    st.execute("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES ('$wsId', '$authorId', 'author')")
                }
            }
            val jwt = E2eSession.jwt(JWT_SECRET, authorId.toString(), email, workspace = "pgw-$tag")

            // B 512: Ready reads on unused site-less workspace backed by PostgresWitness!
            given()
                .port(port)
                .asSession(jwt)
                .get("/api/system/v1/workspaces/$wsId/pages/catalog")
                .statusCode() shouldBe 200
            given()
                .port(port)
                .asSession(jwt)
                .get("/api/system/v1/workspaces/$wsId/pages")
                .statusCode() shouldBe 200
            given()
                .port(port)
                .asSession(jwt)
                .get("/api/system/v1/workspaces/$wsId/shapes")
                .statusCode() shouldBe 200
            given()
                .port(port)
                .asSession(jwt)
                .get("/pages-admin/$wsId/pages")
                .statusCode() shouldBe 200

            // B 537: First workspace reservation advances PostgreSQL witness (sequence > 0) and commits page!
            val pageBody =
                """{"name":"PgwPage$tag","site":"community","route":"/pgw-$tag","title":"PGW",""" +
                    """"metadata":{"description":"PGW","index":false},"layout":"single-column@1",""" +
                    """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                    """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"PGW"}}]},"parameters":{},"bindings":{}}"""
            val created =
                given()
                    .port(port)
                    .asSession(jwt)
                    .contentType(ContentType.JSON)
                    .body("""{"body":$pageBody}""")
                    .post("/api/system/v1/workspaces/$wsId/pages")
                    .then()
                    .extract()
            created.statusCode() shouldBe 201
            val createdData = mapper.readTree(created.asString()).path("data")
            val pageId = createdData.path("id").asText()
            val hash = createdData.path("hash").asText()
            (rtWitness.read().head.sequence >= 3L) shouldBe true
            given()
                .port(port)
                .asSession(jwt)
                .get("/api/system/v1/workspaces/$wsId/pages/$pageId?version=1")
                .statusCode() shouldBe 200

            // Pre-capture UI edit form BEFORE disappearing the metadata continuity marker!
            val editForm =
                given()
                    .port(port)
                    .asSession(jwt)
                    .get("/pages-admin/$wsId/pages/$pageId/edit")
                    .then()
                    .extract()
            editForm.statusCode() shouldBe 200

            // Disappear the workspace continuity marker in metadata DB -> PostgresWitness prefix now detects disappeared marker (HOLD)!
            DriverManager.getConnection(metaUrl, metadataPostgres.username, metadataPostgres.password).use { conn ->
                conn.createStatement().use { st ->
                    st.execute("DELETE FROM site_operations WHERE workspace_id = '$wsId'")
                    st.execute("DELETE FROM site_continuity WHERE installation_id = '$installationId' AND workspace_id = '$wsId'")
                }
            }
            val seqBefore = rtWitness.read().head.sequence
            val pageBody2 = pageBody.replace("PGW", "PGW2")
            // Pre-captured UI CSRF form POST -> 409 page.recovery_hold!
            val uiHold =
                given()
                    .port(port)
                    .asSession(jwt)
                    .contentType(ContentType.URLENC)
                    .formParam("expected_hash", hash)
                    .formParam("body", pageBody2)
                    .post("/pages-admin/$wsId/pages/$pageId/save")
                    .then()
                    .extract()
            uiHold.statusCode() shouldBe 409
            uiHold.asString() shouldContain PagesErrorCodes.PAGE_RECOVERY_HOLD
            // System JSON PUT -> 409 page.recovery_hold!
            val jsonHold =
                given()
                    .port(port)
                    .asSession(jwt)
                    .contentType(ContentType.JSON)
                    .body("""{"expected_hash":"$hash","body":$pageBody2}""")
                    .put("/api/system/v1/workspaces/$wsId/pages/$pageId")
                    .then()
                    .extract()
            jsonHold.statusCode() shouldBe 409
            jsonHold.asString() shouldContain PagesErrorCodes.PAGE_RECOVERY_HOLD
            rtWitness.read().head.sequence shouldBe seqBefore
        } finally {
            activePgWitness.set(null)
            runCatching { peer?.close() }
            runCatching { witnessContainer.stop() }
            runCatching {
                DriverManager.getConnection(metadataPostgres.jdbcUrl, metadataPostgres.username, metadataPostgres.password).use { conn ->
                    conn.createStatement().use { it.execute("""DROP DATABASE IF EXISTS "$metaDb" WITH (FORCE)""") }
                }
            }
        }
    }

    /**
     * Proves P5 HTTP editorial record quota `409 content.quota` and writer-pool saturation `429 page.busy`
     * (`Retry-After: 1`) over BOTH System JSON and UI CSRF forms on an enrolled peer.
     */
    @Suppress("LongMethod")
    fun verifyHttpEditorialQuotaAndWriterPoolBusy(cluster: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        val schema =
            cluster.jdbc.queryForObject(
                "SELECT schema_name FROM site_content_stores WHERE workspace_id = ? AND binding_id = ?",
                String::class.java,
                cluster.wsA,
                cluster.bindingA,
            )!!

        // 1. Writer-pool saturation -> 429 page.busy + Retry-After: 1 over BOTH JSON & UI CSRF POST!
        val pools = cluster.peerA.getBean(PagesContentStorePools::class.java)
        val maxConns = checkNotNull(pools.poolSettings(cluster.bindingA, StoreRole.WRITER)).maximumPoolSize
        val releasePool = CountDownLatch(1)
        val acquired = CountDownLatch(maxConns)
        val exec = Executors.newFixedThreadPool(maxConns)
        try {
            repeat(maxConns) {
                exec.submit {
                    pools.withConnection(cluster.bindingA, StoreRole.WRITER, 10_000L) {
                        acquired.countDown()
                        releasePool.await(15, TimeUnit.SECONDS)
                    }
                }
            }
            acquired.await(10, TimeUnit.SECONDS) shouldBe true

            val busyJson =
                given()
                    .port(cluster.portA)
                    .asSession(cluster.authorJwt)
                    .header("Idempotency-Key", "busy-j-${UUID.randomUUID()}")
                    .contentType(ContentType.JSON)
                    .body("""{"slug":"busy-j","shape_version":"PeerFaq@1","values":{"title":"Busy Q"}}""")
                    .post("/api/system/v1/workspaces/${cluster.wsA}/sites/${cluster.siteA}/types/faq/records")
                    .then()
                    .extract()
            busyJson.statusCode() shouldBe 429
            busyJson.asString() shouldContain PagesErrorCodes.PAGE_BUSY
            busyJson.header("Retry-After") shouldBe "1"

            val busyUi =
                given()
                    .port(cluster.portA)
                    .asSession(cluster.authorJwt)
                    .contentType(ContentType.URLENC)
                    .formParam("idempotency_key", "busy-u-${UUID.randomUUID()}")
                    .formParam("slug", "busy-u")
                    .formParam("shape_version", "PeerFaq@1")
                    .formParam("field_title", "Busy UI Q")
                    .post("/pages-admin/${cluster.wsA}/sites/${cluster.siteA}/types/faq/records")
                    .then()
                    .extract()
            busyUi.statusCode() shouldBe 429
            busyUi.asString() shouldContain PagesErrorCodes.PAGE_BUSY
            busyUi.header("Retry-After") shouldBe "1"
        } finally {
            releasePool.countDown()
            exec.shutdown()
            exec.awaitTermination(10, TimeUnit.SECONDS)
        }

        // After pool release, normal create succeeds (201)!
        val recovered =
            given()
                .port(cluster.portA)
                .asSession(cluster.authorJwt)
                .header("Idempotency-Key", "rec-ok-${UUID.randomUUID()}")
                .contentType(ContentType.JSON)
                .body("""{"slug":"rec-ok","shape_version":"PeerFaq@1","values":{"title":"After Busy"}}""")
                .post("/api/system/v1/workspaces/${cluster.wsA}/sites/${cluster.siteA}/types/faq/records")
                .then()
                .extract()
        recovered.statusCode() shouldBe 201

        // 2. Site-wide record ceiling (10,000) -> 409 content.quota over BOTH JSON & UI CSRF POST!
        val currentCount =
            DriverManager.getConnection(cluster.dbUrl, cluster.postgres.username, cluster.postgres.password).use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("""SELECT count(*) FROM "$schema".content_records""").use { rs ->
                        check(rs.next())
                        rs.getInt(1)
                    }
                }
            }
        val toInsert = 10_000 - currentCount
        DriverManager.getConnection(cluster.dbUrl, cluster.postgres.username, cluster.postgres.password).use { conn ->
            conn.autoCommit = false
            conn.createStatement().use { st ->
                st.execute("SET CONSTRAINTS ALL DEFERRED")
                st.execute(
                    """WITH ids AS (SELECT gen_random_uuid() AS id FROM generate_series(1, $toInsert)), """ +
                        """ins AS (INSERT INTO "$schema".content_records """ +
                        """(id, site_id, record_type, working_revision, published_revision, edit_revision, """ +
                        """archived, created_by, created_at, updated_by, updated_at) """ +
                        """SELECT id, '${cluster.siteA}', 'seed', 1, NULL, 1, FALSE, 'seed', NOW(), """ +
                        """'seed', NOW() FROM ids RETURNING id) """ +
                        """INSERT INTO "$schema".content_record_revisions """ +
                        """(record_id, revision, shape_id, shape_version, working_slug, payload_json, author, created_at) """ +
                        """SELECT id, 1, '${cluster.shapeId}', 1, 's-' || row_number() OVER (), """ +
                        """'{"title":"t"}'::jsonb, 'seed', NOW() FROM ins""",
                )
            }
            conn.commit()
        }
        try {
            val quotaJson =
                given()
                    .port(cluster.portA)
                    .asSession(cluster.authorJwt)
                    .header("Idempotency-Key", "quota-j-${UUID.randomUUID()}")
                    .contentType(ContentType.JSON)
                    .body("""{"slug":"quota-j","shape_version":"PeerFaq@1","values":{"title":"Over Quota"}}""")
                    .post("/api/system/v1/workspaces/${cluster.wsA}/sites/${cluster.siteA}/types/faq/records")
                    .then()
                    .extract()
            quotaJson.statusCode() shouldBe 409
            quotaJson.asString() shouldContain PagesErrorCodes.CONTENT_QUOTA

            val quotaUi =
                given()
                    .port(cluster.portA)
                    .asSession(cluster.authorJwt)
                    .contentType(ContentType.URLENC)
                    .formParam("idempotency_key", "quota-u-${UUID.randomUUID()}")
                    .formParam("slug", "quota-u")
                    .formParam("shape_version", "PeerFaq@1")
                    .formParam("field_title", "Over Quota UI")
                    .post("/pages-admin/${cluster.wsA}/sites/${cluster.siteA}/types/faq/records")
                    .then()
                    .extract()
            quotaUi.statusCode() shouldBe 409
            quotaUi.asString() shouldContain PagesErrorCodes.CONTENT_QUOTA
        } finally {
            DriverManager.getConnection(cluster.dbUrl, cluster.postgres.username, cluster.postgres.password).use { conn ->
                conn.createStatement().use { st ->
                    st.execute(
                        """TRUNCATE TABLE "$schema".published_content_records, "$schema".content_record_revisions, """ +
                            """"$schema".content_create_requests, "$schema".content_records CASCADE""",
                    )
                }
            }
        }
    }

    /**
     * Proves `B 532` currency restart: peer booted WITHOUT `datapipelines.org.currency.code` privately releases a
     * local-money page (`200`), reports unmet `datapipelines.org.currency.code`, and refuses exposure (`409`);
     * booting a restarted peer on the same DB WITH `datapipelines.org.currency.code=USD` clears the unmet requirement
     * and admits site exposure (`200`)!
     */
    @Suppress("LongMethod")
    fun verifyB532CurrencyRestartAndExposure(cluster: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val moneyShape =
            """{"name":"RestartPrice$tag","fields":[{"id":"amount","label":"Amount","type":"DECIMAL","precision":10,"scale":2,""" +
                """"nullable":false,"display":{"money":"local"}}],"projections":{"public":["amount"],"editor":["amount"]}}"""
        val sData =
            mapper
                .readTree(
                    PagesTwoPeerEnrolledRig
                        .postSys(
                            cluster.portA,
                            cluster.wsA,
                            "/shapes",
                            """{"body":$moneyShape}""",
                            cluster.authorJwt,
                        ).asString(),
                ).path("data")
        val sId = sData.path("id").asText()
        PagesTwoPeerEnrolledRig
            .postSys(
                cluster.portA,
                cluster.wsA,
                "/shapes/$sId/release",
                """{"version":1,"expected_hash":"${sData.path("hash").asText()}","expected_revision":${sData.path("revision").asLong()}}""",
                cluster.authorJwt,
            ).statusCode() shouldBe 200

        val moneyPage =
            """{"name":"RestartMoneyPage$tag","site":"site-a","route":"/money-$tag","title":"Money $tag",""" +
                """"metadata":{"description":"Money","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"tbl","component":"table@1","binding":"prices",""" +
                """"props":{"caption":"Prices","columns":[{"field":"amount","label":"Amount"}]}}]},""" +
                """"parameters":{},"bindings":{"prices":{"type":"prices","records":"RestartPrice$tag@1/public",""" +
                """"cardinality":"many","required":true}},"demo":{"inputs":{},"rows":{"prices":[{"amount":19.95}]}}}"""
        val pResp = PagesTwoPeerEnrolledRig.postSys(cluster.portA, cluster.wsA, "/pages", """{"body":$moneyPage}""", cluster.authorJwt)
        pResp.statusCode() shouldBe 201
        val pData = mapper.readTree(pResp.asString()).path("data")
        val pId = pData.path("id").asText()
        val pHash = pData.path("hash").asText()
        val pRev = pData.path("revision").asLong()

        // Peer A has NO currency configured -> private release succeeds (200), detail lists unmet currency, activate refuses 409!
        PagesTwoPeerEnrolledRig
            .postSys(
                cluster.portA,
                cluster.wsA,
                "/pages/$pId/release",
                """{"version":1,"expected_hash":"$pHash","expected_revision":$pRev}""",
                cluster.authorJwt,
            ).statusCode() shouldBe 200
        val detBefore =
            mapper.readTree(
                PagesTwoPeerEnrolledRig.getSys(cluster.portA, cluster.wsA, "/pages/$pId", cluster.authorJwt).asString(),
            )
        detBefore.path("data").path("unmet_requirements").map { it.asText() } shouldContain "datapipelines.org.currency.code"

        val siteRevBefore =
            mapper
                .readTree(
                    PagesTwoPeerEnrolledRig.getSys(cluster.portA, cluster.wsA, "/sites/${cluster.siteA}", cluster.adminJwt).asString(),
                ).path("data")
                .path("revision")
                .asLong()
        val blockedAct =
            PagesTwoPeerEnrolledRig.postSys(
                cluster.portA,
                cluster.wsA,
                "/sites/${cluster.siteA}/pages/$pId/activate",
                """{"version":1,"expected_revision":$siteRevBefore}""",
                cluster.adminJwt,
            )
        blockedAct.statusCode() shouldBe 409
        blockedAct.asString() shouldContain PagesErrorCodes.PAGE_REQUIREMENT_MISSING

        // Boot a restarted peer on the SAME DB + witness WITH datapipelines.org.currency.code=USD!
        val enrollFile =
            cluster.witnessDir.parent
                .resolve("c")
                .resolve("enrollment.json")
        val fleetFile = cluster.witnessDir.parent.resolve("fleet.json")
        val fleetSha = PagesHostDispatchBudgetSeeding.sha256Hex(Files.readAllBytes(fleetFile))
        val targetJson = """{"kind":"directory","path":"${cluster.witnessDir.toAbsolutePath()}"}"""
        val usdProps =
            PagesTwoPeerHelpers.baseSpringProps(
                jdbcUrl = cluster.dbUrl,
                pgUser = cluster.postgres.username,
                pgPass = cluster.postgres.password,
                jwtSecret = JWT_SECRET,
            )
        usdProps.putAll(
            mapOf(
                "datapipelines.org.currency.code" to "USD",
                "DATAPIPELINES_ORG_CURRENCY_CODE" to "USD",
                "DATAPIPELINES_PAGES_INSTALLATION_ID" to cluster.installationId.toString(),
                "DATAPIPELINES_PAGES_WITNESS_TARGET" to targetJson,
                "DATAPIPELINES_PAGES_ENROLLMENT_FILE" to enrollFile.toAbsolutePath().toString(),
                "datapipelines.pages.installation-id" to cluster.installationId.toString(),
                "datapipelines.pages.witness-target" to targetJson,
                "datapipelines.pages.enrollment-file" to enrollFile.toAbsolutePath().toString(),
                "DP_PAGES_ADMISSION_MODE" to "enrolled",
                "DP_PAGES_FLEET_CAPABILITIES_FILE" to fleetFile.toAbsolutePath().toString(),
                "DP_PAGES_FLEET_CAPABILITIES_SHA256" to fleetSha,
            ),
        )
        val usdPeer =
            SpringApplicationBuilder(DatapipelinesApplication::class.java, PagesTwoPeerEnrolledRig.PeerAConfig::class.java)
                .properties(usdProps)
                .run("--server.port=0", "--management.server.port=0") as ServletWebServerApplicationContext
        try {
            val usdPort = usdPeer.webServer!!.port
            val detAfter =
                mapper.readTree(
                    PagesTwoPeerEnrolledRig.getSys(usdPort, cluster.wsA, "/pages/$pId", cluster.authorJwt).asString(),
                )
            detAfter
                .path("data")
                .path("unmet_requirements")
                .map { it.asText() }
                .shouldBeEmpty()

            val siteRevAfter =
                mapper
                    .readTree(PagesTwoPeerEnrolledRig.getSys(usdPort, cluster.wsA, "/sites/${cluster.siteA}", cluster.adminJwt).asString())
                    .path("data")
                    .path("revision")
                    .asLong()
            val okAct =
                PagesTwoPeerEnrolledRig.postSys(
                    usdPort,
                    cluster.wsA,
                    "/sites/${cluster.siteA}/pages/$pId/activate",
                    """{"version":1,"expected_revision":$siteRevAfter}""",
                    cluster.adminJwt,
                )
            okAct.statusCode() shouldBe 200
        } finally {
            runCatching { usdPeer.close() }
        }
    }

    /**
     * Comprehensive `authoringEventRedaction` (`1354:241-245`): one capture spans a page created through System JSON and
     * through the form, a bound validation error, a branding write, a wire-cap refusal, a record created and published
     * through System JSON, a mint, a missing preview requirement, and the whole of [journey]: a record created, saved and
     * published through forms, mints with inputs, held mints, lost mint replies, preview recovery, and the mints and
     * exchanges after them. The formatted messages, logger arguments, MDC properties, key-value pairs and throwable
     * chains must carry none of the submitted texts, store passwords or handoffs.
     */
    @Suppress("LongMethod")
    fun verifyComprehensiveAuthoringEventRedaction(
        env: PagesHostDispatchProductionPreviewSupport.Env,
        cluster: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        journey: PagesRedactionJourney,
    ) {
        val bodyMarker = "SECRET_BODY_1354_${UUID.randomUUID()}"
        val demoMarker = "SECRET_DEMO_1354_${UUID.randomUUID()}"
        val recordMarker = "SECRET_REC_1354_${UUID.randomUUID()}"
        val pngMarker = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNgYGAAAAAEAAH2FzhVAAAAAElFTkSuQmCC"
        val secrets = mutableListOf(bodyMarker, demoMarker, recordMarker, pngMarker)

        val logger = LoggerFactory.getLogger("co.datapipelines") as Logger
        val appender = SnapshotListAppender()
        appender.start()
        logger.addAppender(appender)
        try {
            // 1. JSON & UI valid create/save carrying body & demo markers
            val pageJson =
                """{"name":"RedactPage1354","site":"site-a","route":"/redact-1354","title":"$bodyMarker",""" +
                    """"metadata":{"description":"$demoMarker","index":false},"layout":"single-column@1",""" +
                    """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                    """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"$bodyMarker"}}]},""" +
                    """"parameters":{},"bindings":{}}"""
            PagesTwoPeerEnrolledRig
                .postSys(
                    cluster.portA,
                    cluster.wsA,
                    "/pages",
                    """{"body":$pageJson}""",
                    cluster.authorJwt,
                ).statusCode() shouldBe
                201
            given()
                .port(cluster.portA)
                .asSession(cluster.authorJwt)
                .redirects()
                .follow(false)
                .contentType(ContentType.URLENC)
                .formParam("body", pageJson.replace("RedactPage1354", "RedactUi1354").replace("/redact-1354", "/redact-ui-1354"))
                .post("/pages-admin/${cluster.wsA}/pages")
                .statusCode() shouldBe 303

            // 2. Validation error + structural branding refusal + wire cap refusal carrying markers
            PagesTwoPeerEnrolledRig
                .postSys(
                    cluster.portA,
                    cluster.wsA,
                    "/pages",
                    """{"body":{"name":"$bodyMarker","bad":true}}""",
                    cluster.authorJwt,
                ).statusCode() shouldBe
                400
            val rev =
                mapper
                    .readTree(
                        PagesTwoPeerEnrolledRig.getSys(cluster.portA, cluster.wsA, "/sites/${cluster.siteA}", cluster.adminJwt).asString(),
                    ).path("data")
                    .path("revision")
                    .asLong()
            PagesTwoPeerEnrolledRig
                .putSys(
                    cluster.portA,
                    cluster.wsA,
                    "/sites/${cluster.siteA}/branding",
                    """{"expected_revision":$rev,"value":{"alt":"$bodyMarker","png_base64":"$pngMarker"}}""",
                    cluster.adminJwt,
                ).statusCode() shouldBe 200
            PagesHostDispatchTestSupport
                .rawHttp(
                    env.port,
                    "PUT",
                    "/api/system/v1/workspaces/${env.workspaceId}/pages/${env.pageId}",
                    PLATFORM_HOST,
                    "application/json",
                    null,
                    mapOf("Content-Length" to "5000000"),
                ).status shouldBe 413

            // 3. Editorial record create + publish via JSON & UI carrying recordMarker
            val recResp =
                given()
                    .port(cluster.portA)
                    .asSession(cluster.authorJwt)
                    .header("Idempotency-Key", "red-${UUID.randomUUID()}")
                    .contentType(ContentType.JSON)
                    .body("""{"slug":"red-rec","shape_version":"PeerFaq@1","values":{"title":"$recordMarker"}}""")
                    .post("/api/system/v1/workspaces/${cluster.wsA}/sites/${cluster.siteA}/types/faq/records")
                    .then()
                    .extract()
            recResp.statusCode() shouldBe 201
            val recData = mapper.readTree(recResp.asString()).path("data")
            PagesTwoPeerEnrolledRig
                .postSys(
                    cluster.portA,
                    cluster.wsA,
                    "/sites/${cluster.siteA}/types/faq/records/${recData.path("id").asText()}/publish",
                    """{"expected_revision":${recData.path("edit_revision").asLong()}}""",
                    cluster.authorJwt,
                ).statusCode() shouldBe 200

            // 4. Preview mint success on mixed host -> capture handoff token and verify ZERO leakage in logs!
            val pvAuthor = UUID.randomUUID()
            val pvEmail = "red-pv-${pvAuthor.toString().take(8)}@pages1354.test"
            env.jdbc.execute(
                ConnectionCallback { conn ->
                    SharedE2e.insertHumanUser(
                        connection = conn,
                        id = pvAuthor,
                        email = pvEmail,
                        displayName = "Redact PV",
                        provider = "local",
                        providerSubject = pvEmail,
                        isActive = true,
                        isAdmin = false,
                        onConflictDoNothing = true,
                    )
                },
            )
            env.jdbc.update(
                "INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'author') ON CONFLICT DO NOTHING",
                env.workspaceId,
                pvAuthor,
            )
            val pvJwt =
                E2eSession.jwt("dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE=", pvAuthor.toString(), pvEmail, workspace = "pages-mixed-ws")
            val pvMint =
                PagesHostDispatchTestSupport.rawHttp(
                    env.port,
                    "POST",
                    "/api/system/v1/workspaces/${env.workspaceId}/pages/${env.pageId}/preview",
                    PLATFORM_HOST,
                    "application/json",
                    """{"expected_hash":"${env.bodyHash}","records":"published"}""",
                    mapOf("Cookie" to "dp_session=$pvJwt; dp_csrf=red-c", "DP-CSRF-Token" to "red-c"),
                )
            pvMint.status shouldBe 200
            val handoffToken =
                mapper
                    .readTree(pvMint.body)
                    .path("data")
                    .path("handoff")
                    .asText()
            handoffToken.shouldNotBeBlank()
            secrets.add(handoffToken)

            // 5. Missing preview requirement 409 on non-mixed cluster peer
            PagesTwoPeerEnrolledRig
                .postSys(
                    cluster.portA,
                    cluster.wsA,
                    "/pages/${UUID.randomUUID()}/preview",
                    """{"expected_hash":"${"a".repeat(64)}","records":"published"}""",
                    cluster.authorJwt,
                ).statusCode() shouldBe 409

            // 6. Record forms, held mints, lost replies, recovery and the exchanges after them, on peers of their own.
            journey.run()
            secrets += journey.secrets()

            // Scan EVERY captured event: formattedMessage, argumentArray, MDC, keyValuePairs, and throwableProxy!
            val dump = serializeAllLogEvents(appender.events())
            for (secret in secrets) {
                dump shouldNotContain secret
            }
            journey.lostHandoffsIn(dump).shouldBeEmpty()
            // Negative control: sentinel emitted to logger IS caught by this exact serializer!
            val sentinel = "REDACTION_SENTINEL_1354_${UUID.randomUUID()}"
            logger.info("redaction_probe={}", sentinel)
            serializeAllLogEvents(appender.events()) shouldContain sentinel
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    private fun serializeAllLogEvents(events: List<ILoggingEvent>): String =
        buildString {
            for (ev in events) {
                append(ev.formattedMessage.orEmpty()).append('\n')
                ev.argumentArray?.forEach { append(it?.toString().orEmpty()).append('\n') }
                ev.mdcPropertyMap?.forEach { (k, v) -> append(k).append('=').append(v).append('\n') }
                ev.keyValuePairs?.forEach { kv -> append(kv.key).append('=').append(kv.value).append('\n') }
                var t = ev.throwableProxy
                while (t != null) {
                    append(t.message.orEmpty()).append('\n')
                    t = t.cause
                }
            }
        }

    @Suppress("LongParameterList")
    private fun provisionPostgresWitness(
        container: PostgreSQLContainer,
        schema: String,
        runtime: String,
        operator: String,
        owner: String,
        creds: String,
        installationId: UUID,
        witnessId: UUID,
    ): String {
        val sysId =
            DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { conn ->
                conn.createStatement().use { st ->
                    st.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
                    listOf(runtime, operator, owner).forEach { r ->
                        st.execute("CREATE ROLE $r LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD '$creds'")
                    }
                    st.execute("""GRANT CREATE ON DATABASE "${container.databaseName}" TO $owner""")
                    st.execute("GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO $owner")
                    st.executeQuery("SELECT system_identifier FROM pg_control_system()").use { rs ->
                        check(rs.next())
                        rs.getString(1)
                    }
                }
            }
        var root = File(".").absoluteFile
        while (!File(root, "settings.gradle.kts").isFile) root = root.parentFile ?: error("repo root not found")
        val bootstrap = File(root, "modules/pages-store/src/main/resources/witness/v1/bootstrap.sql").readText()
        val script =
            mapOf(
                "witnessSchema" to schema,
                "witnessRuntime" to runtime,
                "witnessOperator" to operator,
                "installation" to installationId.toString(),
                "witness" to witnessId.toString(),
            ).entries.fold(bootstrap) { sql, (k, v) -> sql.replace("\${$k}", v) }
        pgDs(container, owner, creds).connection.use { conn ->
            conn.createStatement().use { it.execute(script) }
        }
        return sysId
    }

    private fun pgDs(
        container: PostgreSQLContainer,
        user: String,
        password: String,
    ): DataSource = DriverManagerDataSource(container.jdbcUrl, user, password)
}
