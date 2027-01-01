package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.JdbcWorkingEditorMappingLookup
import co.datapipelines.application.pages.PagesDeliveryService
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.CustomerOriginEntry
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesIngressCodec
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.WorkingEditorMappingLookup
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.WitnessLocation
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * Measured real-resource isolated-permission proofs for `PermissionSeamE2eTest` (`#1354-r2.3`, `1354:259-263`):
 * isolated `CONTENT_READ`, `CONTENT_EDIT`, `CONTENT_PUBLISH`, `SITE_MANAGE` (retained-record `409` vs empty
 * mapping removal `200`), and `PAGE_PREVIEW` (`published` vs `working` + fixture-local [WorkingEditorMappingLookup]
 * barrier switch before final authority check + mid-mint permission loss).
 */
@Suppress("TooManyFunctions", "LargeClass")
internal object PagesPermissionSeamSupport {
    internal const val JWT_SECRET = "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTQtc20="
    internal const val PLATFORM_HOST = "platform.seam1354.test"
    internal const val PREVIEW_HOST = "preview.seam1354.test"
    private const val CUSTOMER_HOST = "site.seam1354.test"
    private const val WS_NAME = "seam-pages-ws"
    internal const val HANDOFF_PW = "seam-handoff-1354"
    internal const val RECOVERY_PW = "seam-recovery-1354"
    private val mapper = ObjectMapper()
    private val HANDOFF_REGEX = Regex("""name="handoff"\s+value="([^"]+)"""")

    private val activeLogins = AtomicReference<Map<String, StoreLogin>>(emptyMap())
    private val flipMappingThreshold = AtomicInteger(0)
    private val mappingLookupCalls = AtomicInteger(0)

    @TestConfiguration(proxyBeanMethods = false)
    class SeamEnrolledConfig {
        @Bean
        @Primary
        fun seamContentStoreCredentials(): ContentStoreCredentials =
            PagesHostDispatchBudgetSeeding.inMemoryCredentials { activeLogins.get() }

        /**
         * Test-only fixture-local [WorkingEditorMappingLookup] binding (`1354:262`):
         * delegates normally to PostgreSQL, and when armed switches to sibling/absent at the configured threshold.
         */
        @Bean
        @Primary
        fun seamWorkingEditorMappingLookup(jdbc: NamedParameterJdbcTemplate): WorkingEditorMappingLookup {
            val delegate = JdbcWorkingEditorMappingLookup(jdbc.jdbcOperations)
            return WorkingEditorMappingLookup { ws, site, type ->
                val n = mappingLookupCalls.incrementAndGet()
                val threshold = flipMappingThreshold.get()
                if (threshold > 0 && n >= threshold) {
                    false
                } else {
                    delegate.hasActiveMapping(ws, site, type)
                }
            }
        }
    }

    @Suppress("LongMethod")
    fun verifyIsolatedPagesPermissions(
        postgres: PostgreSQLContainer,
        setWorkspacePermissions: (UUID, Set<String>?) -> Unit,
    ) {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val tempDir = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir")).resolve("s${tag.take(4)}")).toRealPath()
        val dbName = "dp_sm_$tag"
        val dbUrl = "jdbc:postgresql://${postgres.host}:${postgres.firstMappedPort}/$dbName"
        val schema = "cs_sm_$tag"
        val migRole = "dp_mig_sm_$tag"
        val rdrRole = "dp_rdr_sm_$tag"
        val wtrRole = "dp_wtr_sm_$tag"
        val instId = UUID.randomUUID()
        val wsId = UUID.randomUUID()
        val siteId = UUID.randomUUID()
        val bindingId = UUID.randomUUID()

        var redis: GenericContainer<*>? = null
        val outerResolver = co.datapipelines.auth.PermissionResolution.resolver
        var app: ServletWebServerApplicationContext? = null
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
                wsId,
                bindingId,
            )
            val witnessDir = Files.createDirectories(tempDir.resolve("w"))
            val custodyDir = Files.createDirectories(tempDir.resolve("c"))
            val enrollFile = custodyDir.resolve("enrollment.json")
            val fleetFile = tempDir.resolve("fleet.json")
            val ingressFile = tempDir.resolve("pages-ingress.json")
            val handoffPwFile = tempDir.resolve("handoff.pw")
            val recoveryPwFile = tempDir.resolve("recovery.pw")
            val recoveryFile = tempDir.resolve("preview-recovery.json")
            val aclFile = tempDir.resolve("pages-users.acl")
            writeRedisFiles(handoffPwFile, recoveryPwFile, aclFile)
            redis =
                GenericContainer(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379)
                    .withFileSystemBind(aclFile.toAbsolutePath().toString(), "/etc/redis/pages-users.acl", BindMode.READ_ONLY)
                    .withCommand("redis-server", "--aclfile", "/etc/redis/pages-users.acl")
            redis.start()
            runPreviewRecovery(tempDir, instId, redis, recoveryPwFile, recoveryFile)

            val fleetBytes = Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)!!.use { it.readBytes() }
            Files.write(fleetFile, fleetBytes)
            val fleetSha = PagesHostDispatchBudgetSeeding.sha256Hex(fleetBytes)
            val sysId = PagesHostDispatchBudgetSeeding.querySystemIdentifier(postgres)
            val tuple =
                BindingTuple(
                    instId,
                    wsId,
                    bindingId,
                    PhysicalTarget(WitnessLocation.Postgres(postgres.host, postgres.firstMappedPort, dbName, schema), sysId),
                )
            val (witnessTargetJson, writer) = PagesHostDispatchBudgetSeeding.provisionEnrolledWitness(instId, witnessDir, enrollFile, tuple)
            witnessWriter = writer
            writeIngressFile(ingressFile, instId, wsId, siteId)
            activeLogins.set(mapOf("r1" to StoreLogin(rdrRole, "p".toCharArray()), "w1" to StoreLogin(wtrRole, "p".toCharArray())))

            app =
                bootSeamApp(
                    postgres,
                    dbUrl,
                    redis,
                    instId,
                    witnessTargetJson,
                    enrollFile,
                    fleetFile,
                    fleetSha,
                    ingressFile,
                    handoffPwFile,
                    recoveryFile,
                    listOf(SeamEnrolledConfig::class.java, PermissionSeamE2eTest.SeamConfiguration::class.java),
                )
            runIsolatedChecks(app, fleetBytes, postgres, redis, dbName, dbUrl, schema, wsId, siteId, bindingId, setWorkspacePermissions)
        } finally {
            setWorkspacePermissions(wsId, null)
            flipMappingThreshold.set(0)
            runCatching { app?.close() }
            co.datapipelines.auth.PermissionResolverInstallation(outerResolver)
            runCatching { witnessWriter?.close() }
            runCatching { redis?.stop() }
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

    @Suppress("LongParameterList", "LongMethod")
    private fun runIsolatedChecks(
        app: ServletWebServerApplicationContext,
        fleetBytes: ByteArray,
        postgres: PostgreSQLContainer,
        redis: GenericContainer<*>,
        dbName: String,
        dbUrl: String,
        schema: String,
        wsId: UUID,
        siteId: UUID,
        bindingId: UUID,
        setWorkspacePermissions: (UUID, Set<String>?) -> Unit,
    ) {
        val port = requireNotNull(app.webServer).port
        val jdbc = app.getBean(JdbcOperations::class.java)
        val dataSource = app.getBean(DataSource::class.java)
        val compilation = app.getBean(DesignCompilation::class.java)
        val designWriter = app.getBean(DesignWriter::class.java)
        val stores = requireNotNull(app.getBean(DesignCompatibility::class.java).contentStores)
        val supported = PagesCapabilities.verifyBuild(fleetBytes)

        PagesHostDispatchBudgetSeeding.seedWorkspaceSiteAndStore(
            jdbc,
            designWriter,
            stores,
            supported,
            wsId,
            siteId,
            bindingId,
            postgres,
            dbName,
            schema,
            CUSTOMER_HOST,
        )
        jdbc.update("UPDATE workspaces SET name = ? WHERE id = ?", WS_NAME, wsId)
        jdbc.update("UPDATE sites SET name = 'seam-site' WHERE id = ?", siteId)

        val viewerId = UUID.randomUUID()
        val viewerEmail = "seam-viewer-${viewerId.toString().take(8)}@seam1354.test"
        jdbc.execute(
            ConnectionCallback { conn ->
                SharedE2e.insertHumanUser(
                    connection = conn,
                    id = viewerId,
                    email = viewerEmail,
                    displayName = "Seam Viewer",
                    provider = "local",
                    providerSubject = viewerEmail,
                    isActive = true,
                    isAdmin = false,
                )
            },
        )
        jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'viewer')", wsId, viewerId)
        E2eSession.seedAuthenticator(dbUrl, postgres.username, postgres.password, viewerId.toString(), epoch = 1)
        val viewerJwt =
            E2eSession.jwt(
                JWT_SECRET,
                viewerId.toString(),
                viewerEmail,
                workspace = WS_NAME,
                mfaAt = Instant.now().epochSecond,
                mfaEpoch = 1,
                seedAuthenticator = false,
            )

        val shapeId = UUID.randomUUID()
        val shapeJson =
            """{"fields":[{"id":"title","label":"Title","nullable":false,"type":"STRING"}],""" +
                """"name":"SeamFaq","projections":{"editor":["title"],"public":["title"]}}"""
        val compiledShape =
            dataSource.connection.use { conn ->
                compilation.compile(
                    conn,
                    DesignAddress(wsId, DesignKind.SHAPE, shapeId),
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    shapeJson.toByteArray(StandardCharsets.UTF_8),
                ) as CompileResult.Compiled
            }
        jdbc.update(
            "INSERT INTO shapes(id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, 'SeamFaq', NULL, 1, 2)",
            shapeId,
            wsId,
        )
        jdbc.update(
            "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, released_at, released_by) " +
                "VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), ?)",
            wsId,
            shapeId,
            compiledShape.design.canonical.toString(StandardCharsets.UTF_8),
            compiledShape.design.digest,
            viewerId,
            viewerId,
        )
        jdbc.update("UPDATE shapes SET current_version = 1 WHERE workspace_id = ? AND id = ?", wsId, shapeId)
        jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'faq', ?, 1)",
            wsId,
            siteId,
            shapeId,
        )
        jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'empty-type', ?, 1)",
            wsId,
            siteId,
            shapeId,
        )
        jdbc.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version, " +
                "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                "VALUES (?, ?, ?, '{\"type\":\"faq\"}'::jsonb, ?, ?, 1, '[\"title\"]'::jsonb, NULL, " +
                "'{\"predicate\":\"published_records\",\"record_type\":\"faq\"}'::jsonb, 'public', true, 1)",
            wsId,
            siteId,
            UUID.randomUUID(),
            bindingId,
            shapeId,
        )

        // 1. Isolated CONTENT_EDIT: create succeeds (201), read & publish refuse (403 auth.role_required)!
        setWorkspacePermissions(wsId, setOf("content.edit"))
        val createResp =
            given()
                .port(port)
                .asSession(viewerJwt)
                .header("Host", PLATFORM_HOST)
                .header("Idempotency-Key", "seam-rec-1")
                .contentType(ContentType.JSON)
                .body("""{"slug":"seam-1","shape_version":"SeamFaq@1","values":{"title":"SeamPublishedMarker"}}""")
                .post("/api/system/v1/workspaces/$wsId/sites/$siteId/types/faq/records")
                .then()
                .extract()
        createResp.statusCode() shouldBe 201
        val recId =
            mapper
                .readTree(createResp.asString())
                .path("data")
                .path("id")
                .asText()
        given()
            .port(port)
            .asSession(viewerJwt)
            .header("Host", PLATFORM_HOST)
            .get("/api/system/v1/workspaces/$wsId/sites/$siteId/types/faq/records/$recId")
            .statusCode() shouldBe 403
        given()
            .port(port)
            .asSession(viewerJwt)
            .header("Host", PLATFORM_HOST)
            .contentType(ContentType.JSON)
            .body("""{"expected_revision":1}""")
            .post("/api/system/v1/workspaces/$wsId/sites/$siteId/types/faq/records/$recId/publish")
            .statusCode() shouldBe 403

        // 2. Isolated CONTENT_PUBLISH: publish succeeds (200), read & replace refuse (403)!
        setWorkspacePermissions(wsId, setOf("content.publish"))
        given()
            .port(port)
            .asSession(viewerJwt)
            .header("Host", PLATFORM_HOST)
            .contentType(ContentType.JSON)
            .body("""{"expected_revision":1}""")
            .post("/api/system/v1/workspaces/$wsId/sites/$siteId/types/faq/records/$recId/publish")
            .statusCode() shouldBe 200
        given()
            .port(port)
            .asSession(viewerJwt)
            .header("Host", PLATFORM_HOST)
            .get("/api/system/v1/workspaces/$wsId/sites/$siteId/types/faq/records/$recId")
            .statusCode() shouldBe 403

        // Update working value via isolated CONTENT_EDIT so published != working! (publish bumped edit_revision 1 -> 2)
        setWorkspacePermissions(wsId, setOf("content.edit"))
        given()
            .port(port)
            .asSession(viewerJwt)
            .header("Host", PLATFORM_HOST)
            .contentType(ContentType.JSON)
            .body("""{"expected_revision":2,"slug":"seam-1","shape_version":"SeamFaq@1","values":{"title":"SeamWorkingMarker"}}""")
            .put("/api/system/v1/workspaces/$wsId/sites/$siteId/types/faq/records/$recId")
            .statusCode() shouldBe 200

        // 3. Isolated CONTENT_READ: list & detail succeed (200) reading back working & published revisions; publish refuses (403)!
        setWorkspacePermissions(wsId, setOf("content.read"))
        val detResp =
            given()
                .port(port)
                .asSession(viewerJwt)
                .header("Host", PLATFORM_HOST)
                .get("/api/system/v1/workspaces/$wsId/sites/$siteId/types/faq/records/$recId")
                .then()
                .extract()
        detResp.statusCode() shouldBe 200
        detResp.asString() shouldContain "SeamWorkingMarker"
        given()
            .port(port)
            .asSession(viewerJwt)
            .header("Host", PLATFORM_HOST)
            .contentType(ContentType.JSON)
            .body("""{"expected_revision":3}""")
            .post("/api/system/v1/workspaces/$wsId/sites/$siteId/types/faq/records/$recId/withdraw")
            .statusCode() shouldBe 403

        // 4. Isolated SITE_MANAGE: removing 'faq' mapping while retained record exists -> 409 page.conflict;
        //    removing empty mapped type 'empty_type' -> 200!
        setWorkspacePermissions(wsId, setOf("site.manage"))
        val siteRev = requireNotNull(jdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, siteId))
        val removeInUse =
            given()
                .port(port)
                .asSession(viewerJwt)
                .header("Host", PLATFORM_HOST)
                .contentType(ContentType.JSON)
                .body("""{"expected_revision":$siteRev,"value":null}""")
                .put("/api/system/v1/workspaces/$wsId/sites/$siteId/editor-shapes/faq")
                .then()
                .extract()
        removeInUse.statusCode() shouldBe 409
        removeInUse.asString() shouldContain PagesErrorCodes.PAGE_CONFLICT
        requireNotNull(jdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, siteId)) shouldBe siteRev

        val removeEmpty =
            given()
                .port(port)
                .asSession(viewerJwt)
                .header("Host", PLATFORM_HOST)
                .contentType(ContentType.JSON)
                .body("""{"expected_revision":$siteRev,"value":null}""")
                .put("/api/system/v1/workspaces/$wsId/sites/$siteId/editor-shapes/empty-type")
                .then()
                .extract()
        removeEmpty.statusCode() shouldBe 200

        // 5. Isolated PAGE_PREVIEW: published vs working + fixture-local WorkingEditorMappingLookup barrier switch!
        val pageBody =
            """{"name":"SeamPreviewPage","site":"seam-site","route":"/seam-faq","title":"SeamFAQ",""" +
                """"metadata":{"description":"Seam","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"t1","component":"table@1","binding":"items",""" +
                """"props":{"caption":"FAQ","columns":[{"field":"title","label":"Title"}]}}]},""" +
                """"parameters":{},"bindings":{"items":{"type":"faq","records":"SeamFaq@1/public",""" +
                """"cardinality":"many","required":true}},""" +
                """"demo":{"inputs":{},"rows":{"items":[{"title":"Demo"}]}}}"""
        val (pageId, pageHash) = seedReleasedPage(dataSource, jdbc, compilation, wsId, viewerId, pageBody)
        val scope = "/preview/$pageId/$pageHash"

        // Only PAGE_PREVIEW: published succeeds on BOTH callers & renders published marker; working refuses 403!
        setWorkspacePermissions(wsId, setOf("page.preview"))
        val pubJson = mintPreviewJson(port, wsId, pageId, pageHash, "published", viewerJwt)
        io.kotest.assertions.withClue("pubJson=${pubJson.body}") { pubJson.status shouldBe 200 }
        val pubCookie =
            exchangePreview(
                port,
                mapper
                    .readTree(pubJson.body)
                    .path("data")
                    .path("handoff")
                    .asText(),
            )
        val pubDoc = getPreview(port, scope, pubCookie)
        pubDoc.status shouldBe 200
        pubDoc.body shouldContain "SeamPublishedMarker"
        pubDoc.body shouldNotContain "SeamWorkingMarker"
        mintPreviewUi(port, wsId, pageId, pageHash, "published", viewerJwt).status shouldBe 200
        mintPreviewJson(port, wsId, pageId, pageHash, "working", viewerJwt).status shouldBe 403
        mintPreviewUi(port, wsId, pageId, pageHash, "working", viewerJwt).status shouldBe 403

        // Only CONTENT_READ: even published mint refuses 403!
        setWorkspacePermissions(wsId, setOf("content.read"))
        mintPreviewJson(port, wsId, pageId, pageHash, "published", viewerJwt).status shouldBe 403

        // PAGE_PREVIEW + CONTENT_READ: working succeeds on BOTH callers & renders working marker!
        setWorkspacePermissions(wsId, setOf("page.preview", "content.read"))
        val workJson = mintPreviewJson(port, wsId, pageId, pageHash, "working", viewerJwt)
        workJson.status shouldBe 200
        val workCookie =
            exchangePreview(
                port,
                mapper
                    .readTree(workJson.body)
                    .path("data")
                    .path("handoff")
                    .asText(),
            )
        getPreview(port, scope, workCookie).body shouldContain "SeamWorkingMarker"
        val workUi = mintPreviewUi(port, wsId, pageId, pageHash, "working", viewerJwt)
        workUi.status shouldBe 200
        val workUiToken = requireNotNull(HANDOFF_REGEX.find(workUi.body)?.groupValues?.get(1))
        getPreview(port, scope, exchangePreview(port, workUiToken)).body shouldContain "SeamWorkingMarker"

        // Fixture-local WorkingEditorMappingLookup barrier switch:
        // (a) pre-write mint switch (threshold = 1) -> opaque 404 page.not_found JSON & no-form 404 UI, 0 Redis handoffs!
        val redisBefore = PagesTwoPeerHelpers.countRedisKeys(redis.host, redis.getMappedPort(6379))
        mappingLookupCalls.set(0)
        flipMappingThreshold.set(1)
        try {
            val switchedJson = mintPreviewJson(port, wsId, pageId, pageHash, "working", viewerJwt)
            switchedJson.status shouldBe 404
            switchedJson.body shouldContain PagesErrorCodes.PAGE_NOT_FOUND
            mappingLookupCalls.set(0)
            val switchedUi = mintPreviewUi(port, wsId, pageId, pageHash, "working", viewerJwt)
            switchedUi.status shouldBe 404
            switchedUi.body shouldNotContain "data-pages-preview-form"
            switchedUi.body shouldNotContain "data-preview-exchange-form"
        } finally {
            flipMappingThreshold.set(0)
        }
        PagesTwoPeerHelpers.countRedisKeys(redis.host, redis.getMappedPort(6379)) shouldBe redisBefore

        // (b) post-mint / pre-exchange barrier switch (threshold = 2): mint succeeds at lookup #1, exchange refuses 404 at lookup #2!
        mappingLookupCalls.set(0)
        flipMappingThreshold.set(2)
        try {
            val barrierMint = mintPreviewJson(port, wsId, pageId, pageHash, "working", viewerJwt)
            barrierMint.status shouldBe 200
            val barrierTok =
                mapper
                    .readTree(barrierMint.body)
                    .path("data")
                    .path("handoff")
                    .asText()
            PagesHostDispatchTestSupport
                .rawHttp(port, "POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", "handoff=$barrierTok")
                .status shouldBe 404
        } finally {
            flipMappingThreshold.set(0)
        }

        // Restore mapping -> fresh working mint succeeds; withdraw CONTENT_READ before exchange -> 404!
        val preRevokeTok =
            mapper
                .readTree(
                    mintPreviewJson(port, wsId, pageId, pageHash, "working", viewerJwt).body,
                ).path("data")
                .path("handoff")
                .asText()
        setWorkspacePermissions(wsId, setOf("page.preview"))
        PagesHostDispatchTestSupport
            .rawHttp(port, "POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", "handoff=$preRevokeTok")
            .status shouldBe 404
        app.getBean(PagesDeliveryService::class.java).currentFingerprint.length shouldBe 64
    }

    @Suppress("LongParameterList")
    private fun seedReleasedPage(
        dataSource: DataSource,
        jdbc: JdbcOperations,
        compilation: DesignCompilation,
        wsId: UUID,
        actorId: UUID,
        rawJson: String,
    ): Pair<UUID, String> {
        val pageId = UUID.randomUUID()
        val compiled =
            dataSource.connection.use { conn ->
                compilation.compile(
                    conn,
                    DesignAddress(wsId, DesignKind.PAGE, pageId),
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    rawJson.toByteArray(),
                )
            } as CompileResult.Compiled
        val pinsJson =
            mapper.writeValueAsString(
                compiled.pins.map { p ->
                    mapOf("family" to p.family, "name" to p.name, "version" to p.version, "released" to p.released, "digest" to p.digest)
                },
            )
        jdbc.update(
            "INSERT INTO pages(id, workspace_id, name, current_version, revision, next_version) " +
                "VALUES (?, ?, 'SeamPreviewPage', NULL, 1, 2)",
            pageId,
            wsId,
        )
        jdbc.update(
            "INSERT INTO page_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, created_at, released_at, released_by) " +
                "VALUES (?, ?, 1, 'RELEASED', 2, ?::jsonb, ?, ?::jsonb, '[]'::jsonb, ?, now(), now(), ?)",
            wsId,
            pageId,
            compiled.design.canonical.toString(StandardCharsets.UTF_8),
            compiled.design.digest,
            pinsJson,
            actorId,
            actorId,
        )
        jdbc.update("UPDATE pages SET current_version = 1 WHERE workspace_id = ? AND id = ?", wsId, pageId)
        return pageId to compiled.design.digest
    }

    private fun mintPreviewJson(
        port: Int,
        wsId: UUID,
        pageId: UUID,
        hash: String,
        records: String,
        jwt: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port,
            "POST",
            "/api/system/v1/workspaces/$wsId/pages/$pageId/preview",
            PLATFORM_HOST,
            "application/json",
            """{"version":1,"expected_hash":"$hash","records":"$records"}""",
            sessionHeaders(jwt),
        )

    private fun mintPreviewUi(
        port: Int,
        wsId: UUID,
        pageId: UUID,
        hash: String,
        records: String,
        jwt: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port,
            "POST",
            "/pages-admin/$wsId/pages/$pageId/preview",
            PLATFORM_HOST,
            "application/x-www-form-urlencoded",
            "version=1&expected_hash=${URLEncoder.encode(hash, StandardCharsets.UTF_8)}&records=$records&_csrf=${E2eSession.CSRF_TOKEN}",
            sessionHeaders(jwt),
        )

    private fun exchangePreview(
        port: Int,
        token: String,
    ): String {
        val ex =
            PagesHostDispatchTestSupport.rawHttp(
                port,
                "POST",
                "/preview/exchange",
                PREVIEW_HOST,
                "application/x-www-form-urlencoded",
                "handoff=$token",
            )
        ex.status shouldBe 303
        return requireNotNull(ex.header("set-cookie")).substringBefore(';')
    }

    private fun getPreview(
        port: Int,
        path: String,
        cookie: String,
    ): RawHttpResponse = PagesHostDispatchTestSupport.rawHttp(port, "GET", path, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to cookie))

    private fun sessionHeaders(jwt: String): Map<String, String> =
        mapOf(
            "Cookie" to "${E2eSession.COOKIE}=$jwt; ${E2eSession.CSRF_COOKIE}=${E2eSession.CSRF_TOKEN}",
            E2eSession.CSRF_HEADER to E2eSession.CSRF_TOKEN,
            "Origin" to "https://$PLATFORM_HOST",
        )

    internal fun writeRedisFiles(
        handoffPwFile: Path,
        recoveryPwFile: Path,
        aclFile: Path,
    ) {
        Files.writeString(handoffPwFile, HANDOFF_PW)
        Files.writeString(recoveryPwFile, RECOVERY_PW)
        val hh = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(HANDOFF_PW.toByteArray()))
        val rh = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(RECOVERY_PW.toByteArray()))
        val acl =
            buildString {
                appendLine("user default on nopass ~* &* +@all")
                appendLine(
                    "user pages-handoff on #$hh %R~dp:pages:pv:gen:* %RW~dp:pages:pv:tok:* " +
                        "%RW~dp:pages:pv:ck:* -@all +evalsha +get +set +del +pexpire +pttl +exists +ping +role +info",
                )
                appendLine("user pages-recovery on #$rh ~dp:pages:pv:* -@all +script|load +scan +del +get +set +ping +role +info")
            }
        Files.writeString(aclFile, acl)
        aclFile.toFile().setReadable(true, false)
    }

    internal fun runPreviewRecovery(
        tempDir: Path,
        instId: UUID,
        redis: GenericContainer<*>,
        recoveryPwFile: Path,
        recoveryFile: Path,
        redisPort: Int = redis.getMappedPort(6379),
    ) {
        val distRaw = requireNotNull(System.getProperty("dp.prepareMixed.dist"))
        val stateDir = Files.createDirectories(tempDir.resolve("rec-state"))
        val jvmTmp = Files.createTempDirectory(tempDir, "pm-jvm-")
        val javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val cp =
            Files.list(Path.of(distRaw).resolve("lib")).use { s ->
                s
                    .filter {
                        it.fileName.toString().endsWith(".jar")
                    }.map { it.toAbsolutePath().toString() }
                    .toList()
                    .joinToString(java.io.File.pathSeparator)
            }
        val proc =
            ProcessBuilder(
                javaExe,
                "-Djava.io.tmpdir=${jvmTmp.toAbsolutePath()}",
                "-cp",
                cp,
                "co.datapipelines.pages.operator.PrepareMixedMain",
                "--recover-preview",
                "--installation-id",
                instId.toString(),
                "--redis-host",
                redis.host,
                "--redis-port",
                redisPort.toString(),
                "--recovery-password-file",
                recoveryPwFile.toString(),
                "--output-file",
                recoveryFile.toString(),
                "--state-dir",
                stateDir.toString(),
                "--wait-ms",
                "10",
            ).redirectErrorStream(true).start()
        val out = ByteArrayOutputStream()
        proc.inputStream.copyTo(out)
        check(proc.waitFor(30, TimeUnit.SECONDS) && proc.exitValue() == 0) { "Recovery failed: ${out.toString(Charsets.UTF_8)}" }
    }

    internal fun writeIngressFile(
        ingressFile: Path,
        instId: UUID,
        wsId: UUID,
        siteId: UUID,
        customerHost: String = CUSTOMER_HOST,
    ) {
        val cfg =
            PagesIngressCodec.create(
                installationId = instId,
                generation = 1L,
                platformOrigin = NormalizedOrigin.parse("https://$PLATFORM_HOST"),
                previewOrigin = NormalizedOrigin.parse("https://$PREVIEW_HOST"),
                customerOrigins = listOf(CustomerOriginEntry(wsId, siteId, NormalizedOrigin.parse("https://$customerHost"))),
                listeners =
                    listOf(
                        IngressListener("probe", IngressListener.ListenerRole.PROBE, "127.0.0.1", 8080, listOf("127.0.0.1/32")),
                        IngressListener("external", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("127.0.0.1/32")),
                    ),
            )
        Files.write(ingressFile, PagesIngressCodec.encode(cfg))
    }

    @Suppress("LongParameterList")
    internal fun bootSeamApp(
        postgres: PostgreSQLContainer,
        jdbcUrl: String,
        redis: GenericContainer<*>,
        instId: UUID,
        witnessTargetJson: String,
        enrollFile: Path,
        fleetFile: Path,
        fleetSha: String,
        ingressFile: Path,
        handoffPwFile: Path,
        recoveryFile: Path,
        configurations: List<Class<*>>,
        settings: Map<String, String> = emptyMap(),
    ): ServletWebServerApplicationContext {
        val props =
            PagesTwoPeerHelpers.baseSpringProps(
                jdbcUrl = jdbcUrl,
                pgUser = postgres.username,
                pgPass = postgres.password,
                jwtSecret = JWT_SECRET,
                redisHost = redis.host,
                redisPort = redis.getMappedPort(6379),
                baseUrl = "https://$PLATFORM_HOST",
            )
        props.putAll(
            mapOf(
                "datapipelines.pages.preview-origin" to "https://$PREVIEW_HOST",
                "DATAPIPELINES_PAGES_PREVIEW_ORIGIN" to "https://$PREVIEW_HOST",
                "datapipelines.pages.ingress-listeners" to
                    "probe|probe|127.0.0.1|8080|127.0.0.1/32;external|external|0.0.0.0|8080|127.0.0.1/32",
                "DATAPIPELINES_PAGES_INSTALLATION_ID" to instId.toString(),
                "DATAPIPELINES_PAGES_WITNESS_TARGET" to witnessTargetJson,
                "DATAPIPELINES_PAGES_ENROLLMENT_FILE" to enrollFile.toAbsolutePath().toString(),
                "datapipelines.pages.installation-id" to instId.toString(),
                "datapipelines.pages.witness-target" to witnessTargetJson,
                "datapipelines.pages.enrollment-file" to enrollFile.toAbsolutePath().toString(),
                "DP_PAGES_ADMISSION_MODE" to "enrolled",
                "DP_PAGES_INGRESS_FILE" to ingressFile.toAbsolutePath().toString(),
                "DP_PAGES_HANDOFF_PASSWORD_FILE" to handoffPwFile.toAbsolutePath().toString(),
                "DP_PAGES_PREVIEW_RECOVERY_FILE" to recoveryFile.toAbsolutePath().toString(),
                "DP_PAGES_FLEET_CAPABILITIES_FILE" to fleetFile.toAbsolutePath().toString(),
                "DP_PAGES_FLEET_CAPABILITIES_SHA256" to fleetSha,
            ) + settings,
        )
        return SpringApplicationBuilder(
            DatapipelinesApplication::class.java,
            *configurations.toTypedArray(),
        ).properties(props)
            .run("--server.port=0", "--management.server.port=0") as ServletWebServerApplicationContext
    }
}
