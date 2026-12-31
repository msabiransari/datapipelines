package co.datapipelines.integration

import ch.qos.logback.classic.Logger
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.ReconcileAuthority
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.logcapture.SnapshotListAppender
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.ExtractableResponse
import io.restassured.response.Response
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import java.io.File
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Stock-boot DP Pages P8 authoring, lifecycle, redaction, pin-concealment, and B §9 acceptance suite (#1354).
 *
 * Extends [SharedTwoProviderHighRateLimitE2eBase] so it reuses the shared Tier-2 application context.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass")
class PagesAuthoringIntegrationTest : SharedTwoProviderHighRateLimitE2eBase() {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var policyPort: PolicyPort

    @Autowired
    private lateinit var selectionPort: ProtectedSelectionPort

    @Autowired
    private lateinit var reconcileAuthority: ReconcileAuthority

    @Autowired
    private lateinit var designWriter: DesignWriter

    private val mapper = ObjectMapper()

    @BeforeAll
    fun seedWorkspace() {
        val pg = SharedE2e.postgres
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO workspaces (id, name, display_name) VALUES ('$wsId', '$WS_NAME', 'Pages Authoring') " +
                        "ON CONFLICT (id) DO NOTHING",
                )
                st.execute(
                    "INSERT INTO workspaces (id, name, display_name) VALUES ('$foreignWsId', '$FOREIGN_WS_NAME', 'Foreign Pages') " +
                        "ON CONFLICT (id) DO NOTHING",
                )
                seedUser(st, authorId, "author@pages1354.test", "Author", false)
                seedUser(st, viewerId, "viewer@pages1354.test", "Viewer", false)
                seedUser(st, adminId, "wsadmin@pages1354.test", "WS Admin", false)
                seedUser(st, superAdminId, "super@pages1354.test", "Super Admin", true)
                seedMember(st, wsId, authorId, "author")
                seedMember(st, wsId, viewerId, "viewer")
                seedMember(st, wsId, adminId, "workspace_admin")
                seedMember(st, foreignWsId, adminId, "workspace_admin")
            }
        }
    }

    @Test
    fun `normalAuthoringBindings - stock boot keeps PolicyPort, ProtectedSelectionPort, and ReconcileAuthority closed`() {
        PagesAuthorityFixtures.assertPolicyRefuses(policyPort)
        PagesAuthorityFixtures.assertSelectionRefuses(selectionPort)
        reconcileAuthority.decide(wsId) shouldBe ReconcileAuthority.Decision.UNAVAILABLE
    }

    @Test
    fun `catalog returns shipped vocabulary with private no-store and docs rest-api example round-trips cleanly`() {
        val cat =
            given()
                .port(port)
                .asSession(authorJwt())
                .get("/api/system/v1/workspaces/$wsId/pages/catalog")
                .then()
                .extract()
        cat.statusCode() shouldBe 200
        cat.header("Cache-Control") shouldContain "no-store"
        val catData = mapper.readTree(cat.asString()).path("data")
        catData.path("layouts").map { it.path("id").asText() } shouldContain "single-column@1"
        catData.path("components").map { it.path("id").asText() } shouldContain "heading@1"

        val exampleJson = extractRestApiPagesExample()
        val created = systemPost("/pages", exampleJson, authorJwt())
        created.statusCode() shouldBe 201
        val createdData = mapper.readTree(created.asString()).path("data")
        val pageId = createdData.path("id").asText()
        createdData.path("version").asInt() shouldBe 1

        val detail =
            given()
                .port(port)
                .asSession(viewerJwt())
                .get("/api/system/v1/workspaces/$wsId/pages/$pageId")
                .then()
                .extract()
        detail.statusCode() shouldBe 200
        val detailData = mapper.readTree(detail.asString()).path("data")
        detailData.path("name").asText() shouldBe "ExampleWelcome"
        detailData.path("hash").asText() shouldBe createdData.path("hash").asText()

        val uiDetail =
            given()
                .port(port)
                .asSession(viewerJwt())
                .get("/pages-admin/$wsId/pages/$pageId")
                .then()
                .extract()
        uiDetail.statusCode() shouldBe 200
        uiDetail.asString() shouldContain "ExampleWelcome"
    }

    @Test
    fun `page and shape CRUD, validate, and full lifecycle work across System JSON and UI plain-form POSTs`() {
        val shapeBody =
            """{"name":"FaqItem1354","fields":[{"id":"q","label":"Question","type":"STRING","nullable":false}],""" +
                """"projections":{"public":["q"],"editor":["q"]}}"""
        val validated = systemPost("/shapes/validate", """{"body":$shapeBody}""", authorJwt())
        validated.statusCode() shouldBe 200
        mapper
            .readTree(validated.asString())
            .path("data")
            .path("valid")
            .asBoolean() shouldBe true

        val createdShape = systemPost("/shapes", """{"body":$shapeBody}""", authorJwt())
        createdShape.statusCode() shouldBe 201
        val shapeData = mapper.readTree(createdShape.asString()).path("data")
        exerciseShapeLifecycle(
            shapeId = shapeData.path("id").asText(),
            shapeHash = shapeData.path("hash").asText(),
            initialRev = shapeData.path("revision").asLong(),
        )
        exerciseUiPageCreateAndPurge()
    }

    private fun exerciseShapeLifecycle(
        shapeId: String,
        shapeHash: String,
        initialRev: Long,
    ) {
        val relRev = postLifecycle("/shapes/$shapeId/release", shapeHash, initialRev)
        val discRev = postLifecycle("/shapes/$shapeId/discard", shapeHash, relRev)
        postLifecycle("/shapes/$shapeId/restore", shapeHash, discRev)
    }

    private fun postLifecycle(
        path: String,
        hash: String,
        expectedRevision: Long,
        version: Int = 1,
    ): Long {
        val resp =
            systemPost(
                path,
                """{"version":$version,"expected_hash":"$hash","expected_revision":$expectedRevision}""",
                authorJwt(),
            )
        resp.statusCode() shouldBe 200
        return mapper
            .readTree(resp.asString())
            .path("data")
            .path("design_revision")
            .asLong()
    }

    private fun exerciseUiPageCreateAndPurge() {
        val pageJson =
            """{"name":"UiFormPage1354","site":"community","route":"/ui-form-1354","title":"UI Form",""" +
                """"metadata":{"description":"Synthetic","index":true},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Hello"}}]},""" +
                """"parameters":{},"bindings":{}}"""
        val uiCreate =
            given()
                .port(port)
                .asSession(authorJwt())
                .redirects()
                .follow(false)
                .contentType(ContentType.URLENC)
                .formParam("body", pageJson)
                .post("/pages-admin/$wsId/pages")
                .then()
                .extract()
        uiCreate.statusCode() shouldBe 303
        val location = uiCreate.header("Location")
        location shouldContain "/pages-admin/$wsId/pages/"
        val uiPageId = location.substringAfterLast("/").substringBefore("?")

        val pageDetail = mapper.readTree(systemGet("/pages/$uiPageId", authorJwt()).asString()).path("data")
        val uiPurge =
            given()
                .port(port)
                .asSession(authorJwt())
                .redirects()
                .follow(false)
                .contentType(ContentType.URLENC)
                .formParam("version", "1")
                .formParam("expected_hash", pageDetail.path("hash").asText())
                .formParam("expected_revision", pageDetail.path("revision").asText())
                .post("/pages-admin/$wsId/pages/$uiPageId/purge")
                .then()
                .extract()
        uiPurge.statusCode() shouldBe 303
        uiPurge.header("Location") shouldBe "/pages-admin/$wsId/pages"
    }

    @Test
    fun `B 521 corpus, reserved selectors, stale hash conflict, stock enrollment refusals, and MFA gates hold`() {
        // Reserved selector parameter -> 400 page.reserved_selector
        val reservedParamBody =
            """{"name":"BadSel1354","site":"community","route":"/ok-1354","title":"Bad",""" +
                """"metadata":{"description":"Bad","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Hi"}}]},""" +
                """"parameters":{"actor_id":{"from":"query","type":"STRING","label":"Actor","nullable":true}},"bindings":{}}"""
        val reservedParamResp = systemPost("/pages", """{"body":$reservedParamBody}""", authorJwt())
        reservedParamResp.statusCode() shouldBe 400
        reservedParamResp.asString() shouldContain PagesErrorCodes.PAGE_RESERVED_SELECTOR

        // Reserved platform path -> 400 page.invalid_design
        val reservedBody =
            """{"name":"BadRoute1354","site":"community","route":"/admin/secret","title":"Bad",""" +
                """"metadata":{"description":"Bad","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Hi"}}]},""" +
                """"parameters":{},"bindings":{}}"""
        val reservedResp = systemPost("/pages", """{"body":$reservedBody}""", authorJwt())
        reservedResp.statusCode() shouldBe 400
        reservedResp.asString() shouldContain PagesErrorCodes.PAGE_INVALID_DESIGN

        // Stock site management -> 409 page.enrollment_required
        val siteCreate = systemPost("/sites", """{"name":"stock-site"}""", adminJwt())
        siteCreate.statusCode() shouldBe 409
        siteCreate.asString() shouldContain PagesErrorCodes.PAGE_ENROLLMENT_REQUIRED

        // Stock UI preview form -> 409 page.requirement_missing
        val previewGet =
            given()
                .port(port)
                .asSession(authorJwt())
                .get("/pages-admin/$wsId/pages/${UUID.randomUUID()}/preview")
                .then()
                .extract()
        previewGet.statusCode() shouldBe 409
        previewGet.asString() shouldContain PagesErrorCodes.PAGE_REQUIREMENT_MISSING

        // Missing MFA assurance on human-only site management -> 401 auth.mfa_required
        val noMfaJwt =
            E2eSession.jwt(
                SharedApp.jwtSecret,
                adminId.toString(),
                "wsadmin@pages1354.test",
                workspace = WS_NAME,
                includeMfaClaims = false,
                seedAuthenticator = false,
            )
        val noMfaResp = systemPost("/sites", """{"name":"no-mfa-site"}""", noMfaJwt)
        noMfaResp.statusCode() shouldBe 401
        noMfaResp.asString() shouldContain "auth.mfa_required"

        // Mismatched workspaceId refuses 404 workspace.not_found even for super admin
        val wrongWs =
            given()
                .port(port)
                .asSession(superAdminJwt())
                .get("/api/system/v1/workspaces/$foreignWsId/pages")
                .then()
                .extract()
        wrongWs.statusCode() shouldBe 404
        wrongWs.asString() shouldContain "workspace.not_found"
    }

    @Test
    fun `B 532 local-money page releases privately and reports unmet datapipelines org currency code in detail`() {
        val moneyShape =
            """{"name":"PriceRow1354","fields":[{"id":"amount","label":"Amount","type":"DECIMAL","precision":10,"scale":2,""" +
                """"nullable":false,"display":{"money":"local"}}],"projections":{"public":["amount"],"editor":["amount"]}}"""
        val sResp = systemPost("/shapes", """{"body":$moneyShape}""", authorJwt())
        sResp.statusCode() shouldBe 201
        val sData = mapper.readTree(sResp.asString()).path("data")
        val sId = sData.path("id").asText()
        systemPost(
            "/shapes/$sId/release",
            """{"version":1,"expected_hash":"${sData.path("hash").asText()}","expected_revision":${sData.path("revision").asLong()}}""",
            authorJwt(),
        ).statusCode() shouldBe 200

        val moneyPage =
            """{"name":"PriceList1354","site":"community","route":"/prices-1354","title":"Prices",""" +
                """"metadata":{"description":"Synthetic prices","index":true},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"tbl","component":"table@1","binding":"prices",""" +
                """"props":{"caption":"Prices","columns":[{"field":"amount","label":"Amount"}]}}]},""" +
                """"parameters":{},"bindings":{"prices":{"type":"prices","records":"PriceRow1354@1/public",""" +
                """"cardinality":"many","required":true}},"demo":{"inputs":{},"rows":{"prices":[{"amount":12.50}]}}}"""
        val pResp = systemPost("/pages", """{"body":$moneyPage}""", authorJwt())
        pResp.statusCode() shouldBe 201
        val pData = mapper.readTree(pResp.asString()).path("data")
        val pId = pData.path("id").asText()

        // Private release succeeds even without datapipelines.org.currency.code
        val relResp =
            systemPost(
                "/pages/$pId/release",
                """{"version":1,"expected_hash":"${pData.path("hash").asText()}","expected_revision":${pData.path("revision").asLong()}}""",
                authorJwt(),
            )
        relResp.statusCode() shouldBe 200

        // Detail pane surfaces unmet datapipelines.org.currency.code
        val detResp = systemGet("/pages/$pId", viewerJwt())
        detResp.statusCode() shouldBe 200
        val unmet =
            mapper
                .readTree(detResp.asString())
                .path("data")
                .path("unmet_requirements")
                .map { it.asText() }
        unmet shouldContain "datapipelines.org.currency.code"
    }

    @Test
    fun `authoringEventRedaction - rejected payloads never leak secret markers into application logs`() {
        val marker = "SUPER_SECRET_MARKER_1354_${UUID.randomUUID()}"
        val logger = LoggerFactory.getLogger("co.datapipelines") as Logger
        val appender = SnapshotListAppender()
        appender.start()
        logger.addAppender(appender)
        try {
            val bad = systemPost("/pages", """{"body":{"name":"$marker","broken":true}}""", authorJwt())
            bad.statusCode() shouldBe 400
            val badJson = systemPost("/pages", """{"broken":"$marker" """, authorJwt())
            badJson.statusCode() shouldBe 400
            val logged = appender.messages().joinToString("\n")
            logged shouldNotContain marker
            // Reversible negative control: verify SnapshotListAppender detects an injected sentinel on this logger!
            val sentinel = "LEAK_PLANT_SENTINEL_1354_${UUID.randomUUID()}"
            logger.info("sentinel_check={}", sentinel)
            appender.messages().joinToString("\n") shouldContain sentinel
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `lifecycleWriterContention - held workspace writer lock refuses lifecycle verb with 409 release busy`() {
        val pageJson =
            """{"name":"BusyPage1354","site":"community","route":"/busy-1354","title":"Busy",""" +
                """"metadata":{"description":"Busy","index":true},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Busy"}}]},""" +
                """"parameters":{},"bindings":{}}"""
        val created = systemPost("/pages", """{"body":$pageJson}""", authorJwt())
        created.statusCode() shouldBe 201
        val data = mapper.readTree(created.asString()).path("data")
        val pageId = data.path("id").asText()

        val locked = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val future =
            executor.submit {
                designWriter.locked(DesignAddress(wsId, DesignKind.PAGE, UUID.fromString(pageId))) {
                    locked.countDown()
                    releaseLock.await(10, TimeUnit.SECONDS)
                }
            }
        try {
            locked.await(5, TimeUnit.SECONDS) shouldBe true
            val busy =
                systemPost(
                    "/pages/$pageId/release",
                    """{"version":1,"expected_hash":"${data.path(
                        "hash",
                    ).asText()}","expected_revision":${data.path("revision").asLong()}}""",
                    authorJwt(),
                )
            busy.statusCode() shouldBe 409
            busy.asString() shouldContain PagesErrorCodes.PAGE_RELEASE_BUSY
        } finally {
            releaseLock.countDown()
            future.get(10, TimeUnit.SECONDS)
            executor.shutdownNow()
        }
    }

    @Test
    fun `pipeline removal conceals site exposure grants from author and reveals them only to verified site manage admin`() {
        val (pipeId, siteId, grantId) = seedPinnedSiteExposureGrant()
        try {
            // Author lacks site.manage -> 409 pipeline.version.pinned with pins_hidden=true and NO referencing_site_grants
            val authorDel =
                given()
                    .port(port)
                    .asSession(authorJwt())
                    .delete("/api/v1/pipelines/$pipeId")
                    .then()
                    .extract()
            authorDel.statusCode() shouldBe 409
            val authorDetails = mapper.readTree(authorDel.asString()).path("error").path("details")
            authorDetails.path("pins_hidden").asBoolean() shouldBe true
            authorDetails.has("referencing_site_grants") shouldBe false

            // Workspace Admin holds verified site.manage + live MFA -> 409 pipeline.version.pinned reveals referencing_site_grants
            val adminDel =
                given()
                    .port(port)
                    .asSession(adminJwt())
                    .delete("/api/v1/pipelines/$pipeId")
                    .then()
                    .extract()
            adminDel.statusCode() shouldBe 409
            val grants =
                mapper
                    .readTree(adminDel.asString())
                    .path("error")
                    .path("details")
                    .path("referencing_site_grants")
            grants.size() shouldBe 1
            grants[0].path("site_id").asText() shouldBe siteId.toString()
            grants[0].path("grant_id").asText() shouldBe grantId.toString()
        } finally {
            cleanupPinnedSiteExposureGrant(pipeId, siteId, grantId)
        }
    }

    @Test
    fun `warm AuthCache two-peer demotion and deactivation immediately refuse authoring writes and forms without cache eviction`() {
        val peerUserId = UUID.randomUUID()
        val peerEmail = "warm-cache-peer-${peerUserId.toString().take(8)}@pages1354.test"
        val pg = SharedE2e.postgres
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                seedUser(st, peerUserId, peerEmail, "Warm Peer", false)
                seedMember(st, wsId, peerUserId, "author")
            }
        }
        val peerJwt = E2eSession.jwt(SharedApp.jwtSecret, peerUserId.toString(), peerEmail, workspace = WS_NAME)
        val body =
            """{"name":"WarmCachePage1354","site":"community","route":"/warm-cache-1354","title":"Warm",""" +
                """"metadata":{"description":"Warm","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Warm"}}]},"parameters":{},"bindings":{}}"""

        // Warm AuthCache via normal reads and form GET.
        systemGet("/pages", peerJwt).statusCode() shouldBe 200
        given()
            .port(port)
            .asSession(peerJwt)
            .get("/pages-admin/$wsId/pages/new")
            .statusCode() shouldBe 200

        // Peer B directly demotes role in primary PostgreSQL WITHOUT evicting AuthCache!
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("UPDATE workspace_members SET role = 'viewer' WHERE workspace_id = '$wsId' AND user_id = '$peerUserId'")
            }
        }
        val demotedPost = systemPost("/pages", """{"body":$body}""", peerJwt)
        demotedPost.statusCode() shouldBe 403
        given()
            .port(port)
            .asSession(peerJwt)
            .get("/pages-admin/$wsId/pages/new")
            .statusCode() shouldBe 403
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT count(*) FROM pages WHERE workspace_id = '$wsId' AND name = 'WarmCachePage1354'").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 0
                }
                // Deactivate user in primary PostgreSQL while AuthCache still holds active entry.
                st.execute("UPDATE users SET is_active = false WHERE id = '$peerUserId'")
            }
        }
        val deactivatedGet = systemGet("/pages", peerJwt)
        (deactivatedGet.statusCode() in listOf(401, 403)) shouldBe true
        deactivatedGet.asString() shouldNotContain "ExampleWelcome"
    }

    @Test
    fun `addressed discarded page and shape restore confirmation form works while ordinary reads remain 404`() {
        verifyAddressedRestoreLifecycle(
            family = "pages",
            v1Body =
                """{"name":"RestorePage1354","site":"community","route":"/restore-1354","title":"V1",""" +
                    """"metadata":{"description":"V1","index":false},"layout":"single-column@1",""" +
                    """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                    """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"V1"}}]},"parameters":{},"bindings":{}}""",
            v2Body =
                """{"name":"RestorePage1354","site":"community","route":"/restore-1354-v2","title":"V2",""" +
                    """"metadata":{"description":"V2","index":false},"layout":"single-column@1",""" +
                    """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                    """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"V2"}}]},"parameters":{},"bindings":{}}""",
        )
        verifyAddressedRestoreLifecycle(
            family = "shapes",
            v1Body =
                """{"name":"RestoreShape1354","fields":[{"id":"q","label":"Q","type":"STRING","nullable":false}],""" +
                    """"projections":{"public":["q"],"editor":["q"]}}""",
            v2Body =
                """{"name":"RestoreShape1354","fields":[{"id":"q","label":"Q2","type":"STRING","nullable":false}],""" +
                    """"projections":{"public":["q"],"editor":["q"]}}""",
        )
    }

    @Suppress("LongMethod")
    private fun verifyAddressedRestoreLifecycle(
        family: String,
        v1Body: String,
        v2Body: String,
    ) {
        val c1 = mapper.readTree(systemPost("/$family", """{"body":$v1Body}""", authorJwt()).asString()).path("data")
        val id = c1.path("id").asText()
        val h1 = c1.path("hash").asText()
        postLifecycle("/$family/$id/release", h1, c1.path("revision").asLong())

        val c2Resp =
            given()
                .port(port)
                .asSession(authorJwt())
                .contentType(ContentType.JSON)
                .body("""{"body":$v2Body}""")
                .put("/api/system/v1/workspaces/$wsId/$family/$id")
                .then()
                .extract()
        c2Resp.statusCode() shouldBe 200
        val c2 = mapper.readTree(c2Resp.asString()).path("data")
        val r2 = postLifecycle("/$family/$id/release", c2.path("hash").asText(), c2.path("revision").asLong(), version = 2)
        val rDiscard = postLifecycle("/$family/$id/discard", h1, r2, version = 1)

        // Ordinary JSON & UI reads of DISCARDED version 1 MUST remain opaque 404.
        systemGet("/$family/$id?version=1", authorJwt()).statusCode() shouldBe 404
        given()
            .port(port)
            .asSession(authorJwt())
            .get("/pages-admin/$wsId/$family/$id?version=1")
            .statusCode() shouldBe 404

        // Addressed GET .../restore?version=1 returns 200 confirmation form with hidden expected_hash & expected_revision!
        val restoreForm =
            given()
                .port(port)
                .asSession(authorJwt())
                .get("/pages-admin/$wsId/$family/$id/restore?version=1")
                .then()
                .extract()
        restoreForm.statusCode() shouldBe 200
        val html = restoreForm.asString()
        val renderedHash = Regex("""name="expected_hash"\s+value="([0-9a-f]{64})"""").find(html)?.groupValues?.get(1)
        val renderedRev = Regex("""name="expected_revision"\s+value="(\d+)"""").find(html)?.groupValues?.get(1)
        renderedHash shouldBe h1
        renderedRev shouldBe rDiscard.toString()

        // Stale hash & competing revision refuse 409.
        systemPost(
            "/$family/$id/restore",
            """{"version":1,"expected_hash":"${"0".repeat(64)}","expected_revision":$renderedRev}""",
            authorJwt(),
        ).statusCode() shouldBe 409
        systemPost(
            "/$family/$id/restore",
            """{"version":1,"expected_hash":"$h1","expected_revision":999}""",
            authorJwt(),
        ).statusCode() shouldBe 409

        // Real UI CSRF form POST restore using extracted hidden inputs succeeds (303) and restores version 1 readback!
        val restorePost =
            given()
                .port(port)
                .asSession(authorJwt())
                .redirects()
                .follow(false)
                .contentType(ContentType.URLENC)
                .formParam("version", "1")
                .formParam("expected_hash", renderedHash)
                .formParam("expected_revision", renderedRev)
                .post("/pages-admin/$wsId/$family/$id/restore")
                .then()
                .extract()
        restorePost.statusCode() shouldBe 303
        systemGet("/$family/$id?version=1", viewerJwt()).statusCode() shouldBe 200
    }

    private fun cleanupPinnedSiteExposureGrant(
        pipeId: UUID,
        siteId: UUID,
        grantId: UUID,
    ) {
        val pg = SharedE2e.postgres
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("DELETE FROM site_exposure_grants WHERE grant_id = '$grantId'")
                st.execute("DELETE FROM sites WHERE id = '$siteId'")
                st.execute("DELETE FROM pipeline_versions WHERE pipeline_id = '$pipeId'")
                st.execute("DELETE FROM pipelines WHERE id = '$pipeId'")
            }
        }
    }

    private fun seedPinnedSiteExposureGrant(): Triple<UUID, UUID, UUID> {
        val shapeBody =
            """{"name":"GrantPinShape1354","fields":[{"id":"id","label":"Id","type":"INTEGER","nullable":false}],""" +
                """"projections":{"public":["id"],"editor":["id"]}}"""
        val sResp = systemPost("/shapes", """{"body":$shapeBody}""", authorJwt())
        sResp.statusCode() shouldBe 201
        val shapeId =
            UUID.fromString(
                mapper
                    .readTree(sResp.asString())
                    .path("data")
                    .path("id")
                    .asText(),
            )

        val pipeName = "pages1354/grant_pinned"
        val pipeId = UUID.randomUUID()
        val siteId = UUID.randomUUID()
        val grantId = UUID.randomUUID()
        val pg = SharedE2e.postgres
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version) " +
                        "VALUES ('$pipeId', '$pipeName', 'Grant Pinned', '', '$authorId', '$wsId', NULL)",
                )
                st.execute(
                    "INSERT INTO pipeline_versions (pipeline_id, version, status, body_json, body_hash, created_by) " +
                        """VALUES ('$pipeId', 1, 'DRAFT', '{"schema_version":1,"name":"$pipeName","nodes":[]}'::jsonb, '${"b".repeat(
                            64,
                        )}', '$authorId')""",
                )
                st.execute(
                    "INSERT INTO sites (id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                        "VALUES ('$siteId', '$wsId', 'pin-site-1354', false, 1, '{}'::jsonb, '{}'::jsonb)",
                )
                st.execute(
                    "INSERT INTO site_exposure_grants (workspace_id, site_id, grant_id, sources_json, shape_id, " +
                        "shape_version, fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                        "VALUES ('$wsId', '$siteId', '$grantId', '[]'::jsonb, '$shapeId', 1, '[\"id\"]'::jsonb, " +
                        """'{"family":"pipeline","name":"$pipeName","version":1,"digest":"${"a".repeat(64)}"}'::jsonb, """ +
                        "'{}'::jsonb, 'public', true, 1)",
                )
            }
        }
        return Triple(pipeId, siteId, grantId)
    }

    private fun systemGet(
        suffix: String,
        jwt: String,
    ): ExtractableResponse<Response> =
        given()
            .port(port)
            .asSession(jwt)
            .get("/api/system/v1/workspaces/$wsId$suffix")
            .then()
            .extract()

    private fun systemPost(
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

    private fun extractRestApiPagesExample(): String {
        var dir = File(".").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile ?: error("repo root not found")
        val doc = File(dir, "docs/rest-api.md").readText()
        val section = doc.substringAfter("## 27. Pages authoring (System JSON)").substringBefore("## Appendix A:")
        section shouldContain
            "Use synthetic values. Anyone entitled to this design, including a promotion receiver, can read the saved samples."
        val json = section.substringAfter("```json").substringBefore("```").trim()
        json.isNotEmpty() shouldBe true
        return json
    }

    private fun seedUser(
        st: java.sql.Statement,
        id: UUID,
        email: String,
        name: String,
        isAdmin: Boolean,
    ) {
        st.execute(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                "VALUES ('$id', '$email', '$name', 'test', '$email', TRUE, $isAdmin) " +
                "ON CONFLICT (id) DO NOTHING",
        )
    }

    private fun seedMember(
        st: java.sql.Statement,
        workspace: UUID,
        user: UUID,
        role: String,
    ) {
        st.execute(
            "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$workspace', '$user', '$role') " +
                "ON CONFLICT (workspace_id, user_id) DO NOTHING",
        )
    }

    private fun authorJwt(): String = E2eSession.jwt(SharedApp.jwtSecret, authorId.toString(), "author@pages1354.test", workspace = WS_NAME)

    private fun viewerJwt(): String = E2eSession.jwt(SharedApp.jwtSecret, viewerId.toString(), "viewer@pages1354.test", workspace = WS_NAME)

    private fun adminJwt(): String = E2eSession.jwt(SharedApp.jwtSecret, adminId.toString(), "wsadmin@pages1354.test", workspace = WS_NAME)

    private fun superAdminJwt(): String =
        E2eSession.jwt(SharedApp.jwtSecret, superAdminId.toString(), "super@pages1354.test", workspace = WS_NAME)

    private companion object {
        const val WS_NAME = "pages-authoring-1354"
        const val FOREIGN_WS_NAME = "pages-foreign-1354"
        val wsId: UUID = UUID.fromString("13540000-0000-4000-8000-000000000001")
        val foreignWsId: UUID = UUID.fromString("13540000-0000-4000-8000-000000000002")
        val authorId: UUID = UUID.fromString("13540000-0000-4000-8000-000000000010")
        val viewerId: UUID = UUID.fromString("13540000-0000-4000-8000-000000000011")
        val adminId: UUID = UUID.fromString("13540000-0000-4000-8000-000000000012")
        val superAdminId: UUID = UUID.fromString("13540000-0000-4000-8000-000000000013")
    }
}
