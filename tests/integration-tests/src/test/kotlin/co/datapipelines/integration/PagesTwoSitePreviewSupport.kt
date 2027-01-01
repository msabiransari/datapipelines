package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EditorialRecordService
import co.datapipelines.application.pages.PagesDeliveryService
import co.datapipelines.auth.Permission
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.CustomerOriginEntry
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesIngressCodec
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.ScopedActor
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.WitnessLocation
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import kotlin.reflect.full.primaryConstructor

/**
 * Full `#1354-r2.2` enrolled mixed-mode two-site preview proof with BOTH a released read-only pipeline
 * binding (backed by a registered PostgreSQL datasource incarnation) AND a real content-store record
 * binding (`working` vs `published`), using production [SessionLivePreviewAuthorizationPort] across
 * BOTH System JSON `POST` and UI CSRF `POST` callers.
 */
@Suppress("TooManyFunctions", "LargeClass")
internal object PagesTwoSitePreviewSupport {
    private const val JWT_SECRET = "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE="
    private const val PLATFORM_HOST = "platform.pages1353.test"
    private const val PREVIEW_HOST = "preview.pages1353.test"
    private const val CUSTOMER_HOST = "twosite.pages1353.test"
    private const val PIPE_MARKER = "PipeMarker1354TwoSite"
    private const val PUBLISHED_REC_MARKER = "PublishedRecord1354"
    private const val WORKING_REC_MARKER = "WorkingDraftRecord1354"
    private const val WS_NAME = "two-site-ws"
    private val mapper = ObjectMapper()
    private val HANDOFF_REGEX = Regex("""name="handoff"\s+value="([^"]+)"""")
    internal val activeLogins = AtomicReference<Map<String, StoreLogin>>(emptyMap())

    @TestConfiguration(proxyBeanMethods = false)
    class TwoSiteCredentialsOnlyConfig {
        @Bean
        @Primary
        fun twoSiteContentStoreCredentials(): ContentStoreCredentials =
            PagesHostDispatchBudgetSeeding.inMemoryCredentials { activeLogins.get() }
    }

    private data class TwoSiteFixture(
        val app: ServletWebServerApplicationContext,
        val port: Int,
        val jdbc: JdbcOperations,
        val recordService: RecordService,
        val fingerprint: String,
        val redisHost: String,
        val redisPort: Int,
        val workspaceId: UUID,
        val siteAId: UUID,
        val siteBId: UUID,
        val bindingA: UUID,
        val shapeId: UUID,
        val pageId: UUID,
        val pageHash: String,
        val authorId: UUID,
        val authorJwt: String,
        val adminJwt: String,
        val dsName: String,
        val pipeName: String,
        val pipeGrantId: UUID,
        val recGrantId: UUID,
        val dbUrl: String,
        val itemJdbcUrl: String,
        val postgres: PostgreSQLContainer,
        val budgetDb: String,
    )

    @Suppress("LongMethod")
    fun verifyTwoSitePipelineAndRecordPreview(
        postgres: PostgreSQLContainer,
        redis: GenericContainer<*>,
        handoffPwFile: Path,
        recoveryFile: Path,
        installationId: UUID,
    ) {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val tempDir = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir")).resolve("ts$tag")).toRealPath()
        val dbName = "dp_ts_$tag"
        val dbUrl = "jdbc:postgresql://${postgres.host}:${postgres.firstMappedPort}/$dbName"
        val schema = "cs_ts_$tag"
        val migRole = "dp_mig_ts_$tag"
        val rdrRole = "dp_rdr_ts_$tag"
        val wtrRole = "dp_wtr_ts_$tag"
        val workspaceId = UUID.randomUUID()
        val siteAId = UUID.randomUUID()
        val siteBId = UUID.randomUUID()
        val bindingA = UUID.randomUUID()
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
                workspaceId,
                bindingA,
            )
            val witnessDir = Files.createDirectories(tempDir.resolve("w"))
            val custodyDir = Files.createDirectories(tempDir.resolve("c"))
            val enrollFile = custodyDir.resolve("enrollment.json")
            val fleetFile = tempDir.resolve("fleet.json")
            val ingressFile = tempDir.resolve("pages-ingress.json")
            val fleetBytes = Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)!!.use { it.readBytes() }
            Files.write(fleetFile, fleetBytes)
            val fleetSha = PagesHostDispatchBudgetSeeding.sha256Hex(fleetBytes)
            val sysId = PagesHostDispatchBudgetSeeding.querySystemIdentifier(postgres)
            val tuple =
                BindingTuple(
                    installationId,
                    workspaceId,
                    bindingA,
                    PhysicalTarget(WitnessLocation.Postgres(postgres.host, postgres.firstMappedPort, dbName, schema), sysId),
                )
            val (witnessTargetJson, writer) =
                PagesHostDispatchBudgetSeeding.provisionEnrolledWitness(installationId, witnessDir, enrollFile, tuple)
            witnessWriter = writer
            writeIngressFile(ingressFile, installationId, workspaceId, siteAId)
            val logins = mapOf("r1" to StoreLogin(rdrRole, "p".toCharArray()), "w1" to StoreLogin(wtrRole, "p".toCharArray()))
            app =
                bootEnrolledProductionPreviewApp(
                    postgres,
                    dbUrl,
                    redis,
                    installationId,
                    witnessTargetJson,
                    enrollFile,
                    fleetFile,
                    fleetSha,
                    ingressFile,
                    handoffPwFile,
                    recoveryFile,
                    logins,
                )
            val f = seedTwoSiteFixture(app, fleetBytes, postgres, redis, dbName, dbUrl, schema, workspaceId, siteAId, siteBId, bindingA)
            runTwoSiteMatrix(f)
        } finally {
            runCatching { app?.close() }
            runCatching { witnessWriter?.close() }
            runCatching {
                DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
                    conn.createStatement().use { st ->
                        runCatching { st.execute("""DROP DATABASE IF EXISTS "$dbName" WITH (FORCE)""") }
                        runCatching { st.execute("""DROP DATABASE IF EXISTS "${dbName}_items" WITH (FORCE)""") }
                        listOf(rdrRole, wtrRole, migRole).forEach { r -> runCatching { st.execute("""DROP ROLE IF EXISTS "$r"""") } }
                    }
                }
            }
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    @Suppress("LongMethod")
    private fun runTwoSiteMatrix(f: TwoSiteFixture) {
        val scope = "/preview/${f.pageId}/${f.pageHash}"

        // (i) Missing grants -> JSON 404 page.not_found & UI 404 without <form>, 0 Redis writes, 0 live reads.
        assertZeroHandoffsAndReads(f) {
            val j = mintJson(f, "published", f.authorJwt)
            j.status shouldBe 404
            j.body shouldContain PagesErrorCodes.PAGE_NOT_FOUND
            val u = mintUi(f, "published", f.authorJwt)
            u.status shouldBe 404
            u.body shouldNotContain "data-pages-preview-form"
            u.body shouldNotContain "data-preview-exchange-form"
        }

        // Seed active pipeline grant + record grant on siteA (NO site_editor_shapes mapping yet!).
        enableBothGrants(f)

        // (i) records=published succeeds WITHOUT CONTENT_READ and WITHOUT site_editor_shapes on BOTH callers,
        // even with DISCARDED v2 pointing at siteB (proving omitted site_id resolves from selected visible v1)!
        PagesTwoPeerHelpers.withWorkspacePermissionOverride(
            f.workspaceId,
            { prev, ws, role, superAdmin, perm ->
                if (perm == Permission.CONTENT_READ) false else prev.holds(ws, role, superAdmin, perm)
            },
        ) {
            val pubJson = mintJson(f, "published", f.authorJwt)
            pubJson.status shouldBe 200
            val pubCookie = exchangeToCookie(f.port, extractJsonToken(pubJson.body))
            val fullPub = getPreview(f.port, scope, pubCookie)
            fullPub.status shouldBe 200
            fullPub.body shouldContain PIPE_MARKER
            fullPub.body shouldContain PUBLISHED_REC_MARKER
            fullPub.body shouldNotContain WORKING_REC_MARKER
            val fragPub = getPreview(f.port, "$scope/fragment/rec_tbl/${f.fingerprint}", pubCookie)
            fragPub.status shouldBe 200
            fragPub.body shouldContain PUBLISHED_REC_MARKER

            val pubUi = mintUi(f, "published", f.authorJwt)
            pubUi.status shouldBe 200
            val pubUiCookie = exchangeToCookie(f.port, extractHtmlHandoff(pubUi.body))
            getPreview(f.port, scope, pubUiCookie).status shouldBe 200
        }

        // (ii) records=working with sibling siteB-only editor mapping -> 404 JSON / no-form 404 UI, 0 handoffs, 0 reads.
        f.jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'article', ?, 1)",
            f.workspaceId,
            f.siteBId,
            f.shapeId,
        )
        assertZeroHandoffsAndReads(f) {
            val j = mintJson(f, "working", f.authorJwt)
            j.status shouldBe 404
            j.body shouldContain PagesErrorCodes.PAGE_NOT_FOUND
            val u = mintUi(f, "working", f.authorJwt)
            u.status shouldBe 404
            u.body shouldNotContain "data-pages-preview-form"
            u.body shouldNotContain "data-preview-exchange-form"
        }

        // Add exact (siteA, 'article') mapping -> working succeeds on BOTH JSON and UI CSRF, rendering working record + pipeline marker!
        f.jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'article', ?, 1)",
            f.workspaceId,
            f.siteAId,
            f.shapeId,
        )
        val workJson = mintJson(f, "working", f.authorJwt)
        workJson.status shouldBe 200
        val workCookie = exchangeToCookie(f.port, extractJsonToken(workJson.body))
        val fullWork = getPreview(f.port, scope, workCookie)
        fullWork.status shouldBe 200
        fullWork.body shouldContain PIPE_MARKER
        fullWork.body shouldContain WORKING_REC_MARKER
        val fragWork = getPreview(f.port, "$scope/fragment/rec_tbl/${f.fingerprint}", workCookie)
        fragWork.status shouldBe 200
        fragWork.body shouldContain WORKING_REC_MARKER

        val workUi = mintUi(f, "working", f.authorJwt)
        workUi.status shouldBe 200
        val workUiCookie = exchangeToCookie(f.port, extractHtmlHandoff(workUi.body))
        getPreview(f.port, scope, workUiCookie).body shouldContain WORKING_REC_MARKER

        // (iii) Mismatched explicit site_id=siteB -> 404 page.not_found JSON & no-form 404 UI, 0 handoffs, 0 reads.
        assertZeroHandoffsAndReads(f) {
            val j = mintJson(f, "published", f.authorJwt, explicitSiteId = f.siteBId)
            j.status shouldBe 404
            j.body shouldContain PagesErrorCodes.PAGE_NOT_FOUND
            val u = mintUi(f, "published", f.authorJwt, explicitSiteId = f.siteBId)
            u.status shouldBe 404
            u.body shouldNotContain "data-pages-preview-form"
            u.body shouldNotContain "data-preview-exchange-form"
        }

        verifySameNameReplacementAndB269Renewal(f, scope, workCookie)
        verifyDisabledGrantAndPermissionToggles(f, scope)
    }

    @Suppress("LongMethod")
    private fun verifySameNameReplacementAndB269Renewal(
        f: TwoSiteFixture,
        scope: String,
        activeWorkCookie: String,
    ) {
        // (iv) Replace same-name datasource (new incarnation_id UUID + certification) without reapproving grant.
        val newIncarnation = UUID.randomUUID()
        f.jdbc.update(
            "UPDATE datasources SET incarnation_id = ?, generation = generation + 1 WHERE name = ?",
            newIncarnation,
            f.dsName,
        )
        val newGen = f.jdbc.queryForObject("SELECT generation FROM datasources WHERE name = ?", Long::class.java, f.dsName) ?: 2L
        insertCertificationAsOwner(f.dbUrl, f.postgres, newIncarnation, newGen, "replaced-1354")

        // Stale pipeline incarnation refuses BOTH JSON & UI mint (0 handoffs, 0 reads) AND post-exchange full/fragment delivery!
        assertZeroHandoffsAndReads(f) {
            mintJson(f, "published", f.authorJwt).status shouldBe 404
            mintUi(f, "published", f.authorJwt).status shouldBe 404
            mintJson(f, "working", f.authorJwt).status shouldBe 404
            mintUi(f, "working", f.authorJwt).status shouldBe 404
        }
        getPreview(f.port, scope, activeWorkCookie).status shouldBe 404
        getPreview(f.port, "$scope/fragment/pipe_tbl/${f.fingerprint}", activeWorkCookie).status shouldBe 404

        // B:269: PUT .../grants/{pipeGrantId} on expired incarnation returns 409 page.conflict!
        val revBefore = currentSiteRevision(f, f.siteAId)
        val grantPayload =
            """{"expected_revision":$revBefore,"value":{"source":"${f.pipeName}@1","datasources":["${f.dsName}"],""" +
                """"shape":"TwoSiteItem@1","fields":["title"],"predicate":"all","audience":"public","enabled":true}}"""
        val putExpired =
            PagesHostDispatchTestSupport.rawHttp(
                port = f.port,
                method = "PUT",
                target = "/api/system/v1/workspaces/${f.workspaceId}/sites/${f.siteAId}/grants/${f.pipeGrantId}",
                host = PLATFORM_HOST,
                contentType = "application/json",
                body = grantPayload,
                extraHeaders = sessionHeaders(f.adminJwt),
            )
        putExpired.status shouldBe 409
        putExpired.body shouldContain PagesErrorCodes.PAGE_CONFLICT

        // B:269 renewal: remove stale grant (value: null) -> 200, then approve replacement against resulting site_revision -> 200!
        val removeResp =
            PagesHostDispatchTestSupport.rawHttp(
                port = f.port,
                method = "PUT",
                target = "/api/system/v1/workspaces/${f.workspaceId}/sites/${f.siteAId}/grants/${f.pipeGrantId}",
                host = PLATFORM_HOST,
                contentType = "application/json",
                body = """{"expected_revision":$revBefore,"value":null}""",
                extraHeaders = sessionHeaders(f.adminJwt),
            )
        removeResp.status shouldBe 200
        val revAfterRemove = currentSiteRevision(f, f.siteAId)
        revAfterRemove shouldBe revBefore + 1L

        val newGrantId = UUID.randomUUID()
        val reapproveBody =
            """{"expected_revision":$revAfterRemove,"value":{"source":"${f.pipeName}@1","datasources":["${f.dsName}"],""" +
                """"shape":"TwoSiteItem@1","fields":["title"],"predicate":"all","audience":"public","enabled":true}}"""
        val reapproveResp =
            PagesHostDispatchTestSupport.rawHttp(
                port = f.port,
                method = "PUT",
                target = "/api/system/v1/workspaces/${f.workspaceId}/sites/${f.siteAId}/grants/$newGrantId",
                host = PLATFORM_HOST,
                contentType = "application/json",
                body = reapproveBody,
                extraHeaders = sessionHeaders(f.adminJwt),
            )
        reapproveResp.status shouldBe 200

        // Restored! Both JSON & UI CSRF mints and full/fragment delivery succeed (200).
        val restoredJson = mintJson(f, "working", f.authorJwt)
        restoredJson.status shouldBe 200
        val restoredCookie = exchangeToCookie(f.port, extractJsonToken(restoredJson.body))
        getPreview(f.port, scope, restoredCookie).status shouldBe 200
        getPreview(f.port, "$scope/fragment/pipe_tbl/${f.fingerprint}", restoredCookie).status shouldBe 200
        mintUi(f, "working", f.authorJwt).status shouldBe 200
    }

    @Suppress("LongMethod")
    private fun verifyDisabledGrantAndPermissionToggles(
        f: TwoSiteFixture,
        scope: String,
    ) {
        val pubCookie = exchangeToCookie(f.port, extractJsonToken(mintJson(f, "published", f.authorJwt).body))
        val workCookie = exchangeToCookie(f.port, extractJsonToken(mintJson(f, "working", f.authorJwt).body))

        // (v) Disable record grant -> refused on JSON & UI mint (0 handoffs) + post-exchange full/fragment -> re-enable -> restored!
        f.jdbc.update("UPDATE site_exposure_grants SET enabled = false WHERE grant_id = ?", f.recGrantId)
        try {
            assertZeroHandoffsAndReads(f) {
                mintJson(f, "published", f.authorJwt).status shouldBe 404
                mintUi(f, "published", f.authorJwt).status shouldBe 404
                mintJson(f, "working", f.authorJwt).status shouldBe 404
                mintUi(f, "working", f.authorJwt).status shouldBe 404
            }
            getPreview(f.port, scope, pubCookie).status shouldBe 404
            getPreview(f.port, scope, workCookie).status shouldBe 404
        } finally {
            f.jdbc.update("UPDATE site_exposure_grants SET enabled = true WHERE grant_id = ?", f.recGrantId)
        }
        getPreview(f.port, scope, pubCookie).status shouldBe 200
        getPreview(f.port, scope, workCookie).status shouldBe 200

        // (vi-a) Separate loss of CONTENT_READ (retaining PAGE_PREVIEW):
        // working mint refuses 403 auth.role_required on BOTH JSON & UI (0 handoffs, 0 reads) & active working cookie returns 404,
        // while published mint & active published cookie stay 200!
        PagesTwoPeerHelpers.withWorkspacePermissionOverride(
            f.workspaceId,
            { prev, ws, role, superAdmin, perm ->
                if (perm == Permission.CONTENT_READ) false else prev.holds(ws, role, superAdmin, perm)
            },
        ) {
            assertZeroHandoffsAndReads(f) {
                val jw = mintJson(f, "working", f.authorJwt)
                jw.status shouldBe 403
                jw.body shouldContain "auth.role_required"
                val uw = mintUi(f, "working", f.authorJwt)
                uw.status shouldBe 403
                uw.body shouldContain "auth.role_required"
                uw.body shouldNotContain "data-preview-exchange-form"
            }
            getPreview(f.port, scope, workCookie).status shouldBe 404
            getPreview(f.port, scope, pubCookie).status shouldBe 200
            mintJson(f, "published", f.authorJwt).status shouldBe 200
            mintUi(f, "published", f.authorJwt).status shouldBe 200
        }
        // Restoring CONTENT_READ restores working mint + delivery.
        mintJson(f, "working", f.authorJwt).status shouldBe 200
        getPreview(f.port, scope, workCookie).status shouldBe 200

        // (vi-b) Separate loss of PAGE_PREVIEW (retaining CONTENT_READ):
        // BOTH published & working mint refuse 403 auth.role_required on JSON & UI (0 handoffs, 0 reads) & active cookies return 404!
        PagesTwoPeerHelpers.withWorkspacePermissionOverride(
            f.workspaceId,
            { prev, ws, role, superAdmin, perm ->
                if (perm == Permission.PAGE_PREVIEW) false else prev.holds(ws, role, superAdmin, perm)
            },
        ) {
            assertZeroHandoffsAndReads(f) {
                for (mode in listOf("published", "working")) {
                    val j = mintJson(f, mode, f.authorJwt)
                    j.status shouldBe 403
                    j.body shouldContain "auth.role_required"
                    val u = mintUi(f, mode, f.authorJwt)
                    u.status shouldBe 403
                    u.body shouldNotContain "data-pages-preview-form"
                    u.body shouldNotContain "data-preview-exchange-form"
                }
            }
            getPreview(f.port, scope, pubCookie).status shouldBe 404
            getPreview(f.port, scope, workCookie).status shouldBe 404
        }
        // Restoring PAGE_PREVIEW restores both!
        mintJson(f, "published", f.authorJwt).status shouldBe 200
        mintUi(f, "working", f.authorJwt).status shouldBe 200
    }

    private fun enableBothGrants(f: TwoSiteFixture) {
        val incarnation =
            f.jdbc.queryForObject("SELECT incarnation_id FROM datasources WHERE name = ?", UUID::class.java, f.dsName)
        f.jdbc.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version, " +
                "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                "VALUES (?, ?, ?, ?::jsonb, NULL, ?, 1, '[\"title\"]'::jsonb, ?::jsonb, " +
                "'{\"predicate\":\"all\"}'::jsonb, 'public', true, 1)",
            f.workspaceId,
            f.siteAId,
            f.pipeGrantId,
            """{"${f.dsName}":"$incarnation"}""",
            f.shapeId,
            """{"family":"pipeline","name":"${f.pipeName}","version":1,"digest":"${"1".repeat(64)}"}""",
        )
        f.jdbc.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version, " +
                "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                "VALUES (?, ?, ?, '{\"type\":\"article\"}'::jsonb, ?, ?, 1, '[\"title\"]'::jsonb, NULL, " +
                "'{\"predicate\":\"published_records\",\"record_type\":\"article\"}'::jsonb, 'public', true, 1)",
            f.workspaceId,
            f.siteAId,
            f.recGrantId,
            f.bindingA,
            f.shapeId,
        )
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun seedTwoSiteFixture(
        app: ServletWebServerApplicationContext,
        fleetBytes: ByteArray,
        postgres: PostgreSQLContainer,
        redis: GenericContainer<*>,
        dbName: String,
        dbUrl: String,
        schema: String,
        workspaceId: UUID,
        siteAId: UUID,
        siteBId: UUID,
        bindingA: UUID,
    ): TwoSiteFixture {
        val port = requireNotNull(app.webServer).port
        val jdbc = app.getBean(JdbcOperations::class.java)
        val dataSource = app.getBean(DataSource::class.java)
        val compilation = app.getBean(DesignCompilation::class.java)
        val designWriter = app.getBean(DesignWriter::class.java)
        val stores = requireNotNull(app.getBean(DesignCompatibility::class.java).contentStores)
        val editorial = app.getBean(EditorialRecordService::class.java)
        val recordService = app.getBean(RecordService::class.java)
        val fingerprint = app.getBean(PagesDeliveryService::class.java).currentFingerprint
        val supported = PagesCapabilities.verifyBuild(fleetBytes)

        PagesHostDispatchBudgetSeeding.seedWorkspaceSiteAndStore(
            jdbc,
            designWriter,
            stores,
            supported,
            workspaceId,
            siteAId,
            bindingA,
            postgres,
            dbName,
            schema,
            CUSTOMER_HOST,
        )
        jdbc.update("UPDATE workspaces SET name = ? WHERE id = ?", WS_NAME, workspaceId)
        jdbc.update("UPDATE sites SET name = 'two-site-a' WHERE id = ?", siteAId)
        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'two-site-b', false, 1, '{}'::jsonb, '{}'::jsonb)",
            siteBId,
            workspaceId,
        )

        val authorId = UUID.randomUUID()
        val adminId = UUID.randomUUID()
        val authorEmail = "ts-author-${authorId.toString().take(8)}@pages1354.test"
        val adminEmail = "ts-admin-${adminId.toString().take(8)}@pages1354.test"
        seedUser(jdbc, dbUrl, postgres, workspaceId, authorId, authorEmail, "author")
        seedUser(jdbc, dbUrl, postgres, workspaceId, adminId, adminEmail, "workspace_admin")
        val now = Instant.now().epochSecond
        val authorJwt =
            E2eSession.jwt(
                JWT_SECRET,
                authorId.toString(),
                authorEmail,
                workspace = WS_NAME,
                mfaAt = now,
                mfaEpoch = 1,
                seedAuthenticator = false,
            )
        val adminJwt =
            E2eSession.jwt(
                JWT_SECRET,
                adminId.toString(),
                adminEmail,
                workspace = WS_NAME,
                mfaAt = now,
                mfaEpoch = 1,
                seedAuthenticator = false,
            )

        val shapeId = UUID.randomUUID()
        val shapeJson =
            """{"fields":[{"id":"title","label":"Title","nullable":false,"type":"STRING"}],""" +
                """"name":"TwoSiteItem","projections":{"editor":["title"],"public":["title"]}}"""
        val shapeHash = PagesHostDispatchBudgetSeeding.sha256Hex(shapeJson.toByteArray())
        jdbc.update(
            "INSERT INTO shapes(id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, 'TwoSiteItem', NULL, 1, 2)",
            shapeId,
            workspaceId,
        )
        jdbc.update(
            "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, released_at, released_by) " +
                "VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), ?)",
            workspaceId,
            shapeId,
            shapeJson,
            shapeHash,
            authorId,
            authorId,
        )
        jdbc.update("UPDATE shapes SET current_version = 1 WHERE workspace_id = ? AND id = ?", workspaceId, shapeId)

        // Seed distinct published AND working record rows on siteA!
        val shapePin = RecordShapePin(shapeId, 1, "TwoSiteItem", shapeHash)
        seedPublishedAndWorkingRecords(jdbc, editorial, workspaceId, siteAId, shapePin)

        // Seed real PostgreSQL datasource + released pipeline returning PIPE_MARKER!
        HttpBudgetSource.createTable(postgres, dbName, PIPE_MARKER)
        val itemUrl = "jdbc:postgresql://${postgres.host}:${postgres.firstMappedPort}/${dbName}_items"
        val dsName = "ts_pg_${authorId.toString().take(8)}"
        registerDatasourceAndPipeline(app, jdbc, workspaceId, authorId, dsName, postgres, itemUrl, dbUrl)

        // Compile TwoSiteComboPage with BOTH pipeline binding (pipe_tbl) AND record binding (rec_tbl),
        // PLUS a DISCARDED v2 referencing siteB to prove omitted site_id resolves from selected visible v1!
        val comboBody =
            """{"name":"TwoSiteComboPage","site":"two-site-a","route":"/two-site-combo","title":"TwoSiteCombo",""" +
                """"metadata":{"description":"Combo","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[""" +
                """{"id":"pipe_tbl","component":"table@1","binding":"pipe_items",""" +
                """"props":{"caption":"Pipe","columns":[{"field":"title","label":"Title"}]}},""" +
                """{"id":"rec_tbl","component":"table@1","binding":"rec_items",""" +
                """"props":{"caption":"Rec","columns":[{"field":"title","label":"Title"}]}}]},""" +
                """"parameters":{},"bindings":{""" +
                """"pipe_items":{"pipeline":"twosite/items@1","shape":"TwoSiteItem@1/public","cardinality":"many","required":true,""" +
                """"inputs":{},"fields":{"title":"title_col"},""" +
                """"paging":{"size":10,"offset_input":"start_row","limit_input":"fetch_rows","order":["item_id"]}},""" +
                """"rec_items":{"type":"article","records":"TwoSiteItem@1/public","cardinality":"many","required":true}},""" +
                """"demo":{"inputs":{},"rows":{"pipe_items":[{"title":"DemoPipe"}],"rec_items":[{"title":"DemoRec"}]}}}"""
        val (pageId, pageHash) = insertPageWithDiscardedSiteBV2(dataSource, jdbc, compilation, workspaceId, authorId, comboBody)
        return TwoSiteFixture(
            app = app,
            port = port,
            jdbc = jdbc,
            recordService = recordService,
            fingerprint = fingerprint,
            redisHost = redis.host,
            redisPort = redis.getMappedPort(6379),
            workspaceId = workspaceId,
            siteAId = siteAId,
            siteBId = siteBId,
            bindingA = bindingA,
            shapeId = shapeId,
            pageId = pageId,
            pageHash = pageHash,
            authorId = authorId,
            authorJwt = authorJwt,
            adminJwt = adminJwt,
            dsName = dsName,
            pipeName = "twosite/items",
            pipeGrantId = UUID.randomUUID(),
            recGrantId = UUID.randomUUID(),
            dbUrl = dbUrl,
            itemJdbcUrl = itemUrl,
            postgres = postgres,
            budgetDb = dbName,
        )
    }

    private fun seedPublishedAndWorkingRecords(
        jdbc: JdbcOperations,
        editorial: EditorialRecordService,
        workspaceId: UUID,
        siteAId: UUID,
        shapePin: RecordShapePin,
    ) {
        // Temporarily insert site_editor_shapes to seed the record, then remove it so the test starts without mapping!
        jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'article', ?, 1)",
            workspaceId,
            siteAId,
            shapePin.shapeId,
        )
        val actor =
            ScopedActor(
                workspaceId,
                siteAId,
                "article",
                "seed-ts",
                "session",
                setOf(EditorialCapability.READ, EditorialCapability.EDIT, EditorialCapability.PUBLISH),
                true,
            )
        val created =
            editorial.executeDirect(
                actor,
                RecordCommand.Create("rec-1", shapePin, mapOf("title" to PUBLISHED_REC_MARKER), "ts-seed-1"),
            )
        val published = editorial.executeDirect(actor, RecordCommand.Publish(created.id, created.editRevision))
        // Edit working version without republishing so published != working!
        editorial.executeDirect(
            actor,
            RecordCommand.Replace(created.id, published.editRevision, "rec-1", shapePin, mapOf("title" to WORKING_REC_MARKER)),
        )
        jdbc.update("DELETE FROM site_editor_shapes WHERE workspace_id = ? AND site_id = ?", workspaceId, siteAId)
    }

    @Suppress("LongMethod", "LongParameterList")
    private fun registerDatasourceAndPipeline(
        app: ApplicationContext,
        jdbc: JdbcOperations,
        workspaceId: UUID,
        actorId: UUID,
        dsName: String,
        postgres: PostgreSQLContainer,
        itemUrl: String,
        dbUrl: String,
    ) {
        val type = Class.forName("co.datapipelines.datasources.Datasource")
        val ctor = requireNotNull(type.kotlin.primaryConstructor)
        val dialect = Class.forName("co.datapipelines.typesystem.Dialect").enumConstants.single { (it as Enum<*>).name == "POSTGRES" }
        val args =
            mapOf(
                "name" to dsName,
                "displayName" to "TwoSite PG",
                "dialect" to dialect,
                "jdbcUrl" to itemUrl,
                "username" to postgres.username,
                "secret" to postgres.password,
                "isReadonly" to true,
                "ownerWorkspaceId" to workspaceId,
            )
        val ds = ctor.callBy(ctor.parameters.filter { it.name in args }.associateWith { args[it.name] })
        val api = Class.forName("co.datapipelines.datasources.DatasourceRegistry")
        api.getMethod("save", type, UUID::class.java).invoke(app.getBean(api), ds, actorId)
        jdbc.update(
            "INSERT INTO datasource_workspaces(datasource_name, workspace_id, granted_by) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            dsName,
            workspaceId,
            actorId,
        )
        val facts = jdbc.queryForMap("SELECT incarnation_id, generation FROM datasources WHERE name = ?", dsName)
        insertCertificationAsOwner(
            dbUrl,
            postgres,
            facts["incarnation_id"] as UUID,
            (facts["generation"] as Number).toLong(),
            "twosite-cert",
        )
        val tplId = UUID.randomUUID()
        val tplName = "twosite/items-q"
        val sql = "SELECT item_id, title_col FROM budget_items ORDER BY item_id OFFSET :start_row LIMIT :fetch_rows"
        jdbc.update(
            "INSERT INTO templates(id, name, display_name, description, current_version, workspace_id, created_by) " +
                "VALUES (?, ?, 'TwoSite Items', '', 1, ?, ?)",
            tplId,
            tplName,
            workspaceId,
            actorId,
        )
        jdbc.update(
            "INSERT INTO template_versions(template_id, version, engine, dialect, is_library, imports_json, body, body_hash, status, " +
                "created_by, released_by, released_at) " +
                "VALUES (?, 1, 'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, ?, ?, 'RELEASED', ?, ?, NOW())",
            tplId,
            sql,
            PagesHostDispatchBudgetSeeding.sha256Hex(sql.toByteArray()),
            actorId,
            actorId,
        )
        val pipeBody =
            """{"schema_version":1,"name":"twosite/items","display_name":"TwoSite Items","description":"Paged","settings":{},""" +
                """"parameters":{"start_row":{"type":"INTEGER","required":true},"fetch_rows":{"type":"INTEGER","required":true}},""" +
                """"nodes":[{"id":"q","type":"DQL","description":"Read","source":"$dsName","template":{"id":"$tplName","version":1},""" +
                """"depends_on":[],"output":{"target":"caller"}}]}"""
        app.getBean(co.datapipelines.pipeline.PipelineRepository::class.java).create(
            workspaceId = workspaceId,
            pipeline = co.datapipelines.pipeline.NewPipeline(UUID.randomUUID(), "twosite/items", "TwoSite Items", "Paged", actorId),
            bodyJson = pipeBody,
            createdBy = actorId,
            lifecycle = co.datapipelines.pipeline.CreateLifecycle.RELEASED,
            via = co.datapipelines.pipeline.WriteSurface.SESSION,
        )
        check(dbUrl.isNotBlank())
    }

    @Suppress("LongParameterList")
    private fun insertPageWithDiscardedSiteBV2(
        dataSource: DataSource,
        jdbc: JdbcOperations,
        compilation: DesignCompilation,
        workspaceId: UUID,
        actorId: UUID,
        v1RawJson: String,
    ): Pair<UUID, String> {
        val pageId = UUID.randomUUID()
        val c1 = compile(dataSource, compilation, workspaceId, pageId, v1RawJson)
        val c2 = compile(dataSource, compilation, workspaceId, pageId, v1RawJson.replace("two-site-a", "two-site-b"))
        jdbc.update(
            "INSERT INTO pages(id, workspace_id, name, current_version, revision, next_version) " +
                "VALUES (?, ?, 'TwoSiteComboPage', NULL, 2, 3)",
            pageId,
            workspaceId,
        )
        insertPageVer(jdbc, workspaceId, pageId, 1, "RELEASED", c1, actorId)
        insertPageVer(jdbc, workspaceId, pageId, 2, "DISCARDED", c2, actorId)
        jdbc.update("UPDATE pages SET current_version = 1 WHERE workspace_id = ? AND id = ?", workspaceId, pageId)
        return pageId to c1.design.digest
    }

    private fun compile(
        dataSource: DataSource,
        compilation: DesignCompilation,
        workspaceId: UUID,
        pageId: UUID,
        rawJson: String,
    ): CompileResult.Compiled =
        dataSource.connection.use { conn ->
            compilation.compile(
                conn,
                DesignAddress(workspaceId, DesignKind.PAGE, pageId),
                DesignOperation.VALIDATE,
                BodyOrigin.SUBMITTED,
                rawJson.toByteArray(StandardCharsets.UTF_8),
            ) as CompileResult.Compiled
        }

    private fun insertCertificationAsOwner(
        dbUrl: String,
        postgres: PostgreSQLContainer,
        incarnationId: UUID,
        generation: Long,
        evidenceRef: String,
    ) {
        DriverManager.getConnection(dbUrl, postgres.username, postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO public.pages_source_certifications(incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
                ).use { ps ->
                    ps.setObject(1, incarnationId)
                    ps.setLong(2, generation)
                    ps.setString(3, evidenceRef)
                    ps.executeUpdate()
                }
        }
    }

    @Suppress("LongParameterList")
    private fun insertPageVer(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        pageId: UUID,
        ver: Int,
        status: String,
        compiled: CompileResult.Compiled,
        actorId: UUID,
    ) {
        val pinsJson =
            mapper.writeValueAsString(
                compiled.pins.map { p ->
                    mapOf("family" to p.family, "name" to p.name, "version" to p.version, "released" to p.released, "digest" to p.digest)
                },
            )
        jdbc.update(
            "INSERT INTO page_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, created_at, released_at, released_by, discarded_at, discarded_by) " +
                "VALUES (?, ?, ?, ?, 2, ?::jsonb, ?, ?::jsonb, '[]'::jsonb, ?, now(), now(), ?, " +
                "CASE WHEN ? = 'DISCARDED' THEN now() ELSE NULL END, CASE WHEN ? = 'DISCARDED' THEN ? ELSE NULL END)",
            workspaceId,
            pageId,
            ver,
            status,
            compiled.design.canonical.toString(StandardCharsets.UTF_8),
            compiled.design.digest,
            pinsJson,
            actorId,
            actorId,
            status,
            status,
            actorId,
        )
    }

    @Suppress("LongParameterList")
    private fun seedUser(
        jdbc: JdbcOperations,
        dbUrl: String,
        postgres: PostgreSQLContainer,
        workspaceId: UUID,
        userId: UUID,
        email: String,
        role: String,
    ) {
        jdbc.execute(
            ConnectionCallback { conn ->
                SharedE2e.insertHumanUser(
                    connection = conn,
                    id = userId,
                    email = email,
                    displayName = role,
                    provider = "local",
                    providerSubject = email,
                    isActive = true,
                    isAdmin = false,
                )
            },
        )
        jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, ?)", workspaceId, userId, role)
        E2eSession.seedAuthenticator(dbUrl, postgres.username, postgres.password, userId.toString(), epoch = 1)
    }

    private fun writeIngressFile(
        ingressFile: Path,
        installationId: UUID,
        workspaceId: UUID,
        siteAId: UUID,
    ) {
        val cfg =
            PagesIngressCodec.create(
                installationId = installationId,
                generation = 1L,
                platformOrigin = NormalizedOrigin.parse("https://$PLATFORM_HOST"),
                previewOrigin = NormalizedOrigin.parse("https://$PREVIEW_HOST"),
                customerOrigins = listOf(CustomerOriginEntry(workspaceId, siteAId, NormalizedOrigin.parse("https://$CUSTOMER_HOST"))),
                listeners =
                    listOf(
                        IngressListener("probe", IngressListener.ListenerRole.PROBE, "127.0.0.1", 8080, listOf("127.0.0.1/32")),
                        IngressListener("external", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("127.0.0.1/32")),
                    ),
            )
        Files.write(ingressFile, PagesIngressCodec.encode(cfg))
    }

    @Suppress("LongParameterList")
    private fun bootEnrolledProductionPreviewApp(
        postgres: PostgreSQLContainer,
        jdbcUrl: String,
        redis: GenericContainer<*>,
        installationId: UUID,
        witnessTargetJson: String,
        enrollFile: Path,
        fleetFile: Path,
        fleetSha: String,
        ingressFile: Path,
        handoffPwFile: Path,
        recoveryFile: Path,
        logins: Map<String, StoreLogin>,
    ): ServletWebServerApplicationContext {
        activeLogins.set(logins)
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
                "DATAPIPELINES_PAGES_INSTALLATION_ID" to installationId.toString(),
                "DATAPIPELINES_PAGES_WITNESS_TARGET" to witnessTargetJson,
                "DATAPIPELINES_PAGES_ENROLLMENT_FILE" to enrollFile.toAbsolutePath().toString(),
                "datapipelines.pages.installation-id" to installationId.toString(),
                "datapipelines.pages.witness-target" to witnessTargetJson,
                "datapipelines.pages.enrollment-file" to enrollFile.toAbsolutePath().toString(),
                "DP_PAGES_ADMISSION_MODE" to "enrolled",
                "DP_PAGES_INGRESS_FILE" to ingressFile.toAbsolutePath().toString(),
                "DP_PAGES_HANDOFF_PASSWORD_FILE" to handoffPwFile.toAbsolutePath().toString(),
                "DP_PAGES_PREVIEW_RECOVERY_FILE" to recoveryFile.toAbsolutePath().toString(),
                "DP_PAGES_FLEET_CAPABILITIES_FILE" to fleetFile.toAbsolutePath().toString(),
                "DP_PAGES_FLEET_CAPABILITIES_SHA256" to fleetSha,
            ),
        )
        return SpringApplicationBuilder(DatapipelinesApplication::class.java, TwoSiteCredentialsOnlyConfig::class.java)
            .properties(props)
            .run("--server.port=0", "--management.server.port=0") as ServletWebServerApplicationContext
    }

    private fun assertZeroHandoffsAndReads(
        f: TwoSiteFixture,
        block: () -> Unit,
    ) {
        val redisBefore = PagesTwoPeerHelpers.listRedisKeys(f.redisHost, f.redisPort)
        val pubBefore =
            f.recordService.counters.publishedReads
                .get()
        val workBefore =
            f.recordService.counters.workingReads
                .get()
        block()
        (PagesTwoPeerHelpers.listRedisKeys(f.redisHost, f.redisPort) - redisBefore) shouldBe emptySet()
        f.recordService.counters.publishedReads
            .get() shouldBe pubBefore
        f.recordService.counters.workingReads
            .get() shouldBe workBefore
    }

    private fun currentSiteRevision(
        f: TwoSiteFixture,
        siteId: UUID,
    ): Long =
        requireNotNull(
            f.jdbc.queryForObject("SELECT revision FROM sites WHERE workspace_id = ? AND id = ?", Long::class.java, f.workspaceId, siteId),
        )

    private fun mintJson(
        f: TwoSiteFixture,
        recordsMode: String,
        jwt: String,
        explicitSiteId: UUID? = null,
    ): RawHttpResponse {
        val siteField = explicitSiteId?.let { ""","site_id":"$it"""" }.orEmpty()
        return PagesHostDispatchTestSupport.rawHttp(
            port = f.port,
            method = "POST",
            target = "/api/system/v1/workspaces/${f.workspaceId}/pages/${f.pageId}/preview",
            host = PLATFORM_HOST,
            contentType = "application/json",
            body = """{"expected_hash":"${f.pageHash}","records":"$recordsMode"$siteField}""",
            extraHeaders = sessionHeaders(jwt),
        )
    }

    private fun mintUi(
        f: TwoSiteFixture,
        recordsMode: String,
        jwt: String,
        explicitSiteId: UUID? = null,
    ): RawHttpResponse {
        val siteParam = explicitSiteId?.let { "&site_id=$it" }.orEmpty()
        return PagesHostDispatchTestSupport.rawHttp(
            port = f.port,
            method = "POST",
            target = "/pages-admin/${f.workspaceId}/pages/${f.pageId}/preview",
            host = PLATFORM_HOST,
            contentType = "application/x-www-form-urlencoded",
            body =
                "expected_hash=${URLEncoder.encode(f.pageHash, StandardCharsets.UTF_8)}" +
                    "&records=$recordsMode$siteParam&_csrf=${E2eSession.CSRF_TOKEN}",
            extraHeaders = sessionHeaders(jwt),
        )
    }

    private fun exchangeToCookie(
        port: Int,
        token: String,
    ): String {
        val ex =
            PagesHostDispatchTestSupport.rawHttp(
                port = port,
                method = "POST",
                target = "/preview/exchange",
                host = PREVIEW_HOST,
                contentType = "application/x-www-form-urlencoded",
                body = "handoff=$token",
            )
        ex.status shouldBe 303
        return requireNotNull(ex.header("set-cookie")).substringBefore(';')
    }

    private fun getPreview(
        port: Int,
        path: String,
        cookie: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = port,
            method = "GET",
            target = path,
            host = PREVIEW_HOST,
            extraHeaders = mapOf("Cookie" to cookie),
        )

    private fun sessionHeaders(jwt: String): Map<String, String> =
        mapOf(
            "Cookie" to "${E2eSession.COOKIE}=$jwt; ${E2eSession.CSRF_COOKIE}=${E2eSession.CSRF_TOKEN}",
            E2eSession.CSRF_HEADER to E2eSession.CSRF_TOKEN,
            "Origin" to "https://$PLATFORM_HOST",
        )

    private fun extractJsonToken(body: String): String =
        mapper
            .readTree(body)
            .path("data")
            .path("handoff")
            .asText()

    private fun extractHtmlHandoff(html: String): String =
        requireNotNull(HANDOFF_REGEX.find(html)?.groupValues?.get(1)) { "Expected handoff input in preview shell" }
}
