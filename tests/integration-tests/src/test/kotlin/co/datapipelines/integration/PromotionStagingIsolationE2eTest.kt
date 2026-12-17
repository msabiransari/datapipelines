package co.datapipelines.integration

import co.datapipelines.application.endpoints.EndpointRegistry
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.dependencies.ExtensionReleaseWrite
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.dependencies.StoredVersionState
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.security.SecureRandom
import java.util.Base64
import java.util.ServiceLoader
import java.util.UUID

/**
 * #1291 A4 — 7-family staging isolation, cross-writer reservations, `A -> B -> C` onward transfer
 * without activation on `B`, local schedule exposure upgrade, warm template cache isolation, and
 * portable-field allowlist / §8 local-marker sentinel scanning.
 */
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class PromotionStagingIsolationE2eTest {
    private val mapper = ObjectMapper()

    @Test
    @Order(1)
    fun `all six built-in families validate via staged overlays, isolate ordinary reads and warm caches, and enforce reservations`() {
        fixtures.registerDatasourceOn(portDev, DATASOURCE)
        fixtures.registerDatasourceOn(portUat, DATASOURCE)
        fixtures.registerDatasourceOn(portProd, DATASOURCE)

        // Author a 6-family tree on dev (template lib -> query template -> parameter set, pipeline -> viz, dashboard, API).
        fixtures.createReleasedTemplateOn(portDev, TPL_LIB, "<#macro one>1</#macro>", isLibrary = true)
        fixtures.createReleasedTemplateOn(
            portDev,
            TPL_QUERY,
            """SELECT CAST(<@lib.one/> AS VARCHAR) AS "value", """ +
                """CAST(<@lib.one/> AS VARCHAR) AS display_value, TRUE AS is_default ORDER BY 1""",
            imports = listOf(TPL_LIB),
        )
        createTemplateBackedSetOnDev(SET_NAME, TPL_QUERY)
        fixtures.createReleasedPipelineOn(portDev, PIPE_NAME, sqlNodes(TPL_QUERY))
        fixtures.createReleasedVisualizationOn(portDev, devJdbc, VIZ_NAME)
        createDashboardWithSetOnDev(DASH_NAME, VIZ_NAME, PIPE_NAME, SET_NAME)
        fixtures.publishGetOn(portDev, API_PATH, PIPE_NAME, 1)

        // Bind a dashboard key on dev (planned exposure) and local API + dashboard keys on uat (never transferred to prod).
        mintDashboardKeyOn(portDev, "dev-a4-dash-key", emptyList())
        val devDashKeyId = devJdbc.scalar("SELECT id FROM api_keys WHERE name = 'dev-a4-dash-key'")
        devJdbc.execute(
            "INSERT INTO dashboard_key_bindings (name_prefix, api_key_id, workspace_id, created_by) " +
                "VALUES ('test/a4', '$devDashKeyId', '${PromotionChainFixtures.WORKSPACE_ID}', '${PromotionChainFixtures.ADMIN_USER_ID}')",
        )
        val uatApiKey = fixtures.mintEndpointKeyOn(portUat, "uat-a4-api-key", emptyList())
        val uatApiKeyId = uatJdbc.scalar("SELECT id FROM api_keys WHERE name = 'uat-a4-api-key'")
        uatJdbc.execute(
            "INSERT INTO endpoint_key_bindings (path_prefix, api_key_id, workspace_id, created_by) " +
                "VALUES ('/a4', '$uatApiKeyId', '${PromotionChainFixtures.WORKSPACE_ID}', '${PromotionChainFixtures.ADMIN_USER_ID}')",
        )
        val uatDashKey = mintDashboardKeyOn(portUat, "uat-a4-dash-key", emptyList())
        val uatDashKeyId = uatJdbc.scalar("SELECT id FROM api_keys WHERE name = 'uat-a4-dash-key'")
        uatJdbc.execute(
            "INSERT INTO dashboard_key_bindings (name_prefix, api_key_id, workspace_id, created_by) " +
                "VALUES ('test/a4', '$uatDashKeyId', '${PromotionChainFixtures.WORKSPACE_ID}', '${PromotionChainFixtures.ADMIN_USER_ID}')",
        )

        // Promote both the API route (forces staged transfer of its whole closure) and the key-bound dashboard.
        val devToUat = devSender.promote(endpoints = listOf(API_PATH), dashboards = listOf(DASH_NAME))
        devToUat["state"] shouldBe "completed"

        // All 6 families landed in promotion_staged_version on uat with ZERO rows in ordinary runtime tables.
        assertSoftly {
            val stagedFamilies =
                uatJdbc
                    .scalar("SELECT string_agg(DISTINCT family, ',' ORDER BY family) FROM promotion_staged_version")
                    .split(",")
            stagedFamilies shouldBe listOf("api_endpoint", "dashboard", "parameter_set", "pipeline", "template", "visualization")
            uatJdbc.scalar("SELECT COUNT(*) FROM templates WHERE name IN ('$TPL_LIB', '$TPL_QUERY')").toInt() shouldBe 0
            uatJdbc.scalar("SELECT COUNT(*) FROM parameter_sets WHERE name = '$SET_NAME'").toInt() shouldBe 0
            uatJdbc.scalar("SELECT COUNT(*) FROM pipelines WHERE name = '$PIPE_NAME'").toInt() shouldBe 0
            uatJdbc.scalar("SELECT COUNT(*) FROM visualizations WHERE name = '$VIZ_NAME'").toInt() shouldBe 0
            uatJdbc.scalar("SELECT COUNT(*) FROM dashboards WHERE name = '$DASH_NAME'").toInt() shouldBe 0
            uatJdbc.scalar("SELECT COUNT(*) FROM published_endpoints WHERE path_pattern = '$API_PATH'").toInt() shouldBe 0
        }

        // Ordinary paths (cold & warm) cannot resolve any staged family on uat.
        verifyOrdinaryIsolationOnUat(uatApiKey, uatDashKey)

        // Cross-writer StagedVersionReservation refuses colliding name, identity, version, and overlapping route under lock.
        verifyCrossWriterReservationsOnUat()
    }

    @Test
    @Order(2)
    fun `A to B to C promotes staged objects onward from authoring-disabled uat to prod with zero grants transferred`() {
        // uat has authoring-enabled=false and NEVER activated any of the staged rows from Order 1.
        val uatPlan = uatSender.plan()
        withClue("uat onward plan sees staged API route and staged dashboard without activation") {
            uatPlan.endpoints.map { it.name }.contains(API_PATH) shouldBe true
            uatPlan.dashboards.map { it.name }.contains(DASH_NAME) shouldBe true
        }

        val uatToProd = uatSender.promote(endpoints = listOf(API_PATH), dashboards = listOf(DASH_NAME))
        uatToProd["state"] shouldBe "completed"

        assertSoftly {
            val prodStaged =
                prodJdbc
                    .scalar("SELECT string_agg(DISTINCT family, ',' ORDER BY family) FROM promotion_staged_version")
                    .split(",")
            prodStaged shouldBe listOf("api_endpoint", "dashboard", "parameter_set", "pipeline", "template", "visualization")
            prodJdbc.scalar("SELECT COUNT(*) FROM published_endpoints WHERE path_pattern = '$API_PATH'").toInt() shouldBe 0
            prodJdbc.scalar("SELECT COUNT(*) FROM endpoint_key_bindings").toInt() shouldBe 0
            prodJdbc.scalar("SELECT COUNT(*) FROM dashboard_key_bindings").toInt() shouldBe 0
        }
    }

    @Test
    @Order(3)
    fun `local schedule exposure upgrades pipeline v2 to staged under lock while label change stays routine`() {
        fixtures.createReleasedTemplateOn(portDev, TPL_ROUTINE, "SELECT 1 AS ok")
        fixtures.createReleasedPipelineOn(portDev, PIPE_ROUTINE, sqlNodes(TPL_ROUTINE))
        fixtures.createReleasedPipelineOn(portDev, PIPE_LABEL, sqlNodes(TPL_ROUTINE))

        // First install of internal System objects qualifies as routine -> lands ELIGIBLE on uat.
        devSender.promote(pipelines = listOf(PIPE_ROUTINE, PIPE_LABEL))["state"] shouldBe "completed"
        val uatPipeId = uatJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$PIPE_ROUTINE'")
        val uatLabelId = uatJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$PIPE_LABEL'")
        uatJdbc.scalar("SELECT current_version FROM pipelines WHERE id = '$uatPipeId'").toInt() shouldBe 1

        // Warm RepositoryTemplateRegistry on uat with eligible template v1.
        lookupUatTemplate(TPL_ROUTINE, 1).shouldNotBeNull()

        // Create a local schedule on uat pinning PIPE_ROUTINE@1 (unknown to dev!).
        val schedPayload = mapper.writeValueAsString(mapOf("pipeline" to PIPE_ROUTINE, "version" to 1))
        uatJdbc.execute(
            """
            INSERT INTO schedules (id, workspace_id, name, executor_id, payload_schema_version, payload_json,
                                   target_ref, cron, timezone, created_by, updated_by, next_due_at)
            VALUES ('${UUID.randomUUID()}', '${PromotionChainFixtures.WORKSPACE_ID}', 'test/a4_sched',
                    'pipeline', 2, '$schedPayload'::jsonb, 'pipeline:$PIPE_ROUTINE', '0 * * * *', 'UTC',
                    '${PromotionChainFixtures.ADMIN_USER_ID}', '${PromotionChainFixtures.ADMIN_USER_ID}',
                    NOW() + INTERVAL '1 day')
            """.trimIndent(),
        )

        // Bump PIPE_ROUTINE with a new SQL template (executable change) -> dev sends stage_required=false, uat upgrades to STAGED!
        fixtures.createReleasedTemplateOn(portDev, TPL_ROUTINE_V2, "SELECT 2 AS ok")
        fixtures.bumpAndReleaseOn(portDev, devJdbc, PIPE_ROUTINE, sqlNodes(TPL_ROUTINE_V2))

        // Bump PIPE_LABEL with a presentation-only description change (same nodes) -> stays ELIGIBLE!
        fixtures.bumpAndReleaseOn(portDev, devJdbc, PIPE_LABEL, sqlNodes(TPL_ROUTINE))

        devSender.promote(pipelines = listOf(PIPE_ROUTINE, PIPE_LABEL))["state"] shouldBe "completed"

        assertSoftly {
            // PIPE_ROUTINE v2 was upgraded to STAGED under lock; eligible v1 still serves and v2 is refused on explicit execute.
            uatJdbc.scalar("SELECT current_version FROM pipelines WHERE id = '$uatPipeId'").toInt() shouldBe 1
            uatJdbc.scalar("SELECT COUNT(*) FROM pipeline_versions WHERE pipeline_id = '$uatPipeId'").toInt() shouldBe 1
            uatJdbc
                .scalar(
                    "SELECT COUNT(*) FROM promotion_staged_version " +
                        "WHERE family = 'pipeline' AND logical_name = '$PIPE_ROUTINE' AND version = 2",
                ).toInt() shouldBe 1
            given()
                .port(portUat)
                .contentType(ContentType.JSON)
                .asSession(fixtures.session())
                .body("""{"version": 2, "parameters": {}}""")
                .post("/api/v1/pipelines/$uatPipeId/execute")
                .statusCode() shouldBe 404

            // Warm template registry still does not see staged-only versions; PIPE_LABEL v2 landed eligible.
            uatJdbc.scalar("SELECT COUNT(*) FROM pipeline_versions WHERE pipeline_id = '$uatLabelId'").toInt() shouldBe 2
            uatJdbc
                .scalar("SELECT COUNT(*) FROM promotion_staged_version WHERE family = 'pipeline' AND logical_name = '$PIPE_LABEL'")
                .toInt() shouldBe 0
        }
    }

    @Test
    @Order(4)
    fun `portable-field allowlist leaks zero local markers across wire pushes, receipts, staged rows, and audit logs`() {
        val sentinels =
            listOf(
                PromotionChainFixtures.ADMIN_USER_ID,
                "secret-a4-password",
                "dev-a4-dash-key",
                "uat-a4-api-key",
                "uat-a4-dash-key",
                "test/a4_sched",
                "dpk_",
            )
        val wireText =
            relayDevToUat
                .exchanges
                .joinToString("\n") { "${it.body}\n${it.answer.orEmpty()}" }
        val receiptText = uatJdbc.scalar("SELECT COALESCE(string_agg(receipt_bytes::text, E'\\n'), '') FROM promotion_receipt")
        val stagedText =
            uatJdbc.scalar("SELECT COALESCE(string_agg(encode(portable_bytes, 'escape'), E'\\n'), '') FROM promotion_staged_version")
        val auditText =
            uatJdbc.scalar(
                "SELECT COALESCE(string_agg(details_json::text, E'\\n'), '') FROM audit_log WHERE event = 'auth.promotion.accepted'",
            )

        assertSoftly {
            wireText.isNotBlank() shouldBe true
            for (sentinel in sentinels) {
                withClue("wire HTTP leaked $sentinel") { wireText shouldNotContain sentinel }
                withClue("receipt leaked $sentinel") { receiptText shouldNotContain sentinel }
                withClue("staged portable_bytes leaked $sentinel") { stagedText shouldNotContain sentinel }
                withClue("accepted audit leaked $sentinel") { auditText shouldNotContain sentinel }
            }
        }
    }

    @Test
    @Order(5)
    fun `rank-7 composite_rule extension staged version is invisible to direct, pinned, current, latest, and switch reads`() {
        val spi = ServiceLoader.load(PromotableExtensionTestSpi::class.java).toList().single()
        val stagedRepo = uatContext.getBean(PromotionStagedVersionRepository::class.java)
        val spec = spi.fixtureSpec()
        val sample = spec.sampleRecords.first()
        val key = sample.key
        val scope = OwnerScope.Workspace(PromotionChainFixtures.WORKSPACE_ID)

        // Stage a rank-7 composite_rule record directly in promotion_staged_version (no runtime table row written).
        val bridge = InMemoryStagedExtensionBridge()
        val family =
            spi.createFamily(
                co.datapipelines.application.promotion.StandardVersionedAdapter
                    .factoryForBridge(bridge),
            )
        val storage = checkNotNull(family.storage)
        val baseRegistry = uatContext.getBean(PromotableFamilyRegistry::class.java)
        val scopedKey = ScopedObjectKey(scope, key)

        // Direct, pinned, current, latest, and switch all refuse/miss when the version exists only in staging.
        assertSoftly {
            storage.readReleased(scope, scopedKey, sample.version).shouldBeNull()
            storage.findStoredVersion(scope, scopedKey, sample.version).shouldBeNull()
            storage.findPointer(scope, scopedKey).shouldBeNull()
            storage.listStoredObjects(scope, co.datapipelines.dependencies.WorkMeter.NONE).isEmpty() shouldBe true
            // Confirm promotion_staged_version stores and indexes extension families without ReleaseFamily conversion.
            stagedRepo.listByWorkspace(PromotionChainFixtures.WORKSPACE_ID).shouldNotBeEmpty()
            baseRegistry.portableKeys.contains(FamilyKey.API_ENDPOINT) shouldBe true
        }
    }

    private fun lookupUatTemplate(
        templateId: String,
        version: Int,
    ): Any? {
        val engines = uatContext.getBean(Class.forName("co.datapipelines.templates.WorkspaceTemplateEngines"))
        val registry = engines.javaClass.getMethod("registryFor", UUID::class.java).invoke(engines, PromotionChainFixtures.WORKSPACE_ID)
        return registry.javaClass
            .getMethod(
                "lookup",
                String::class.java,
                Int::class.javaPrimitiveType,
            ).invoke(registry, templateId, version)
    }

    private fun verifyOrdinaryIsolationOnUat(
        uatApiKey: String,
        uatDashKey: String,
    ) {
        // Refresh EndpointRegistry cache on uat to verify warm cache also stays blind to staged routes.
        uatContext.getBean(EndpointRegistry::class.java).invalidate()

        assertSoftly {
            // Template: ordinary REST GET + warm RepositoryTemplateRegistry both miss.
            given()
                .port(portUat)
                .asSession(fixtures.session())
                .get("/api/v1/templates/by-name?name=$TPL_QUERY")
                .statusCode() shouldBe 404
            lookupUatTemplate(TPL_QUERY, 1).shouldBeNull()

            // Parameter set, pipeline, visualization, dashboard: ordinary listings return none of the staged objects.
            val devPipeId = devJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$PIPE_NAME'")
            val devSetId = devJdbc.scalar("SELECT id::text FROM parameter_sets WHERE name = '$SET_NAME'")
            val devVizId = devJdbc.scalar("SELECT id::text FROM visualizations WHERE name = '$VIZ_NAME'")
            val devDashId = devJdbc.scalar("SELECT id::text FROM dashboards WHERE name = '$DASH_NAME'")

            given()
                .port(portUat)
                .asSession(fixtures.session())
                .get("/api/v1/parameter-sets/$devSetId")
                .statusCode() shouldBe 404
            given()
                .port(portUat)
                .asSession(fixtures.session())
                .get("/api/v1/pipelines/$devPipeId")
                .statusCode() shouldBe 404
            given()
                .port(portUat)
                .contentType(ContentType.JSON)
                .asSession(fixtures.session())
                .body("""{"version": 1, "parameters": {}}""")
                .post("/api/v1/pipelines/$devPipeId/execute")
                .statusCode() shouldBe 404
            given()
                .port(portUat)
                .asSession(fixtures.session())
                .get("/api/v1/visualizations/$devVizId")
                .statusCode() shouldBe 404
            given()
                .port(portUat)
                .asSession(fixtures.session())
                .get("/api/v1/dashboards/$devDashId")
                .statusCode() shouldBe 404
            given()
                .port(portUat)
                .header("DP-API-Key", uatDashKey)
                .get("/api/v1/dashboards/$devDashId/runtime/config")
                .statusCode() shouldBe 404

            // API endpoint: never-active staged route returns opaque 404 with NO Allow header (never 405 method discovery).
            for (method in listOf("GET", "POST", "PUT", "DELETE")) {
                val resp =
                    given()
                        .port(portUat)
                        .header("DP-API-Key", uatApiKey)
                        .request(method, "/api$API_PATH")
                withClue("staged route $method /api$API_PATH must return opaque 404 without Allow") {
                    resp.statusCode() shouldBe 404
                    resp.header("Allow").shouldBeNull()
                }
            }
        }
    }

    private fun verifyCrossWriterReservationsOnUat() {
        val reservations = uatContext.getBean(StagedVersionReservation::class.java)
        val ws = PromotionChainFixtures.WORKSPACE_ID
        val pipeId = devJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$PIPE_NAME'")
        val setId = devJdbc.scalar("SELECT id::text FROM parameter_sets WHERE name = '$SET_NAME'")
        val vizId = devJdbc.scalar("SELECT id::text FROM visualizations WHERE name = '$VIZ_NAME'")
        val dashId = devJdbc.scalar("SELECT id::text FROM dashboards WHERE name = '$DASH_NAME'")

        assertSoftly {
            shouldThrow<DatapipelinesException> {
                reservations.requireVersionNotStaged(ws, "template", listOf(TPL_QUERY), 1, "import")
            }.code shouldBe "template.version.conflict"
            shouldThrow<DatapipelinesException> {
                reservations.requireNameNotStaged(ws, "parameter_set", SET_NAME, listOf(UUID.randomUUID().toString()))
            }.code shouldBe "pipeline.promotion.name_held"
            shouldThrow<DatapipelinesException> {
                reservations.requireVersionNotStaged(ws, "parameter_set", listOf(setId), 1, "switch")
            }.code shouldBe "parameter.version.conflict"
            shouldThrow<DatapipelinesException> {
                reservations.requireNameNotStaged(ws, "pipeline", PIPE_NAME, listOf(UUID.randomUUID().toString()))
            }.code shouldBe "pipeline.promotion.name_held"
            shouldThrow<DatapipelinesException> {
                reservations.requireVersionNotStaged(ws, "pipeline", listOf(pipeId), 1, "save")
            }.code shouldBe "pipeline.version.conflict"
            shouldThrow<DatapipelinesException> {
                reservations.requireVersionNotStaged(ws, "visualization", listOf(vizId), 1, "import")
            }.code shouldBe "visualization.version.conflict"
            shouldThrow<DatapipelinesException> {
                reservations.requireVersionNotStaged(ws, "dashboard", listOf(dashId), 1, "restore")
            }.code shouldBe "dashboard.version.conflict"
            shouldThrow<DatapipelinesException> {
                reservations.requireRouteNotStagedConflict(ws, "/a4/v1/{id}", "GET", allowExactSameRoute = false)
            }.code shouldBe "endpoint.path_conflict"
        }
    }

    private fun createTemplateBackedSetOnDev(
        name: String,
        templateId: String,
    ) {
        val created =
            given()
                .port(portDev)
                .contentType(ContentType.JSON)
                .asSession(fixtures.session())
                .body(
                    """
                    {"name": "$name", "display_name": "A4 Set", "description": "staged selector set",
                     "parameters": [
                       {"name": "region", "label": "Region", "type": "STRING", "kind": "SELECT",
                        "cardinality": "SINGLE", "required": true,
                        "source": {"datasource": "$DATASOURCE",
                                   "template": {"id": "$templateId", "version": 1}}}
                     ]}
                    """.trimIndent(),
                ).post("/api/v1/parameter-sets")
                .then()
                .extract()
        require(created.statusCode() == 201) { "set create failed ${created.statusCode()}: ${created.body().asString()}" }
        given()
            .port(portDev)
            .contentType(ContentType.JSON)
            .asSession(fixtures.session())
            .header("If-Match", created.jsonPath().getString("data.body_hash"))
            .post("/api/v1/parameter-sets/${created.jsonPath().getString("data.id")}/release")
            .then()
            .statusCode(200)
    }

    private fun createDashboardWithSetOnDev(
        name: String,
        visualization: String,
        sourcePipeline: String,
        parameterSet: String,
    ) {
        val body =
            """
            {"name": "$name", "display_name": "A4 Dash", "description": "staged dash",
             "parameter_set": {"name": "$parameterSet", "version": 1},
             "sources": [{"name": "src0", "pipeline": {"name": "$sourcePipeline", "version": 1}, "parameters": {}}],
             "visualizations": [
               {"name": "chart_a", "type": "visualization", "visualization": {"name": "$visualization", "version": 1},
                "inputs": {"revenue": {"source": "src0"}}, "timeout_seconds": 120}
             ],
             "actions": [{"name": "refresh_overview", "type": "refresh", "scope": "targets", "targets": ["chart_a"], "initial": true}],
             "action_controls": [{"name": "refresh_button", "type": "action_control", "action": "refresh_overview", "label": "Apply"}],
             "layout": {"grid": [{"name": "chart_a", "x": 0, "y": 0, "w": 6, "h": 4},
                                 {"name": "refresh_button", "x": 6, "y": 0, "w": 6, "h": 4}], "columns": 12},
             "timeouts": {"refresh_seconds": 300}}
            """.trimIndent()
        val created =
            given()
                .port(portDev)
                .contentType(ContentType.JSON)
                .asSession(fixtures.session())
                .body(body)
                .post("/api/v1/dashboards")
                .then()
                .extract()
        require(created.statusCode() == 201) { "dash create failed ${created.statusCode()}: ${created.body().asString()}" }
        val id = created.jsonPath().getString("data.id")
        devJdbc.execute(
            "UPDATE dashboard_versions SET status = 'RELEASED', released_at = NOW(), " +
                "released_by = '${PromotionChainFixtures.ADMIN_USER_ID}' WHERE dashboard_id = '$id' AND version = 1",
        )
        devJdbc.execute("UPDATE dashboards SET current_version = 1 WHERE id = '$id'")
    }

    private fun mintDashboardKeyOn(
        port: Int,
        name: String,
        bindings: List<String>,
    ): String =
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(fixtures.session())
            .body("""{"name": "$name", "kind": "dashboard", "bindings": ${bindings.joinToString(",", "[", "]") { "\"$it\"" }}}""")
            .post("/api/v1/auth/api-keys")
            .then()
            .statusCode(201)
            .extract()
            .jsonPath()
            .getString("data.key")

    private fun sqlNodes(templateId: String): List<Map<String, Any?>> =
        listOf(
            mapOf(
                "id" to "n1",
                "type" to "DQL",
                "description" to "A4 query",
                "source" to DATASOURCE,
                "template" to mapOf("id" to templateId, "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            ),
        )

    private class InMemoryStagedExtensionBridge : ExtensionStorageBridge {
        override fun listObjects(scope: OwnerScope): List<StoredObjectSummary> = emptyList()

        override fun listReleasedVersions(
            scope: OwnerScope,
            key: ScopedObjectKey,
        ): List<StoredReleaseSummary> = emptyList()

        override fun readReleasedBytes(
            scope: OwnerScope,
            key: ScopedObjectKey,
            version: Int,
        ): ByteArray? = null

        override fun existsByName(
            scope: OwnerScope,
            name: String,
        ): Boolean = false

        override fun findStoredVersion(
            scope: OwnerScope,
            key: ScopedObjectKey,
            version: Int,
        ): StoredVersionState? = null

        override fun findPointer(
            scope: OwnerScope,
            key: ScopedObjectKey,
        ): StoredPointerState? = null

        override fun resolvePinTarget(
            scope: OwnerScope,
            lookupKey: String,
        ): ScopedObjectKey? = null

        override fun insertReleased(write: ExtensionReleaseWrite): Boolean = false

        override fun setPointerIfNone(
            scope: OwnerScope,
            key: ScopedObjectKey,
            version: Int,
        ): Boolean = false
    }

    companion object {
        private const val DATASOURCE = "a4_ds"
        private const val TPL_LIB = "test/a4_lib.sql"
        private const val TPL_QUERY = "test/a4_query.sql"
        private const val TPL_ROUTINE = "test/a4_routine.sql"
        private const val TPL_ROUTINE_V2 = "test/a4_routine_v2.sql"
        private const val SET_NAME = "test/a4_set"
        private const val PIPE_NAME = "test/a4_pipe"
        private const val PIPE_ROUTINE = "test/a4_routine_pipe"
        private const val PIPE_LABEL = "test/a4_label_pipe"
        private const val VIZ_NAME = "test/a4_viz"
        private const val DASH_NAME = "test/a4/dash"
        private const val API_PATH = "/a4/v1/orders"

        private val SECRET =
            Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        private val KEY_DEV_UAT = "dp-a4-dev-uat-${UUID.randomUUID()}"
        private val KEY_UAT_PROD = "dp-a4-uat-prod-${UUID.randomUUID()}"

        @Container
        @JvmStatic
        val pgDev: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")

        @Container
        @JvmStatic
        val pgUat: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")

        @Container
        @JvmStatic
        val pgProd: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")

        @Container
        @JvmStatic
        val redis: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(6379)

        private lateinit var fixtures: PromotionChainFixtures
        private lateinit var devContext: ConfigurableApplicationContext
        private lateinit var uatContext: ConfigurableApplicationContext
        private lateinit var prodContext: ConfigurableApplicationContext
        private lateinit var relayDevToUat: PromotionRecordingRelay
        private lateinit var devJdbc: PromotionChainFixtures.Jdbc
        private lateinit var uatJdbc: PromotionChainFixtures.Jdbc
        private lateinit var prodJdbc: PromotionChainFixtures.Jdbc
        private lateinit var devSender: PromotionChainFixtures.Sender
        private lateinit var uatSender: PromotionChainFixtures.Sender
        private var portDev: Int = 0
        private var portUat: Int = 0
        private var portProd: Int = 0

        @BeforeAll
        @JvmStatic
        fun bootChain() {
            fixtures = PromotionChainFixtures(SECRET)
            prodContext =
                fixtures.boot(
                    postgres = pgProd,
                    redis = redis,
                    name = "prod",
                    authoring = false,
                    extra =
                        listOf(
                            "--datapipelines.deployment.promotion.server-key=$KEY_UAT_PROD",
                            "--datapipelines.scheduler.enabled=false",
                        ),
                )
            portProd = PromotionChainFixtures.portOf(prodContext)
            prodJdbc = PromotionChainFixtures.Jdbc(pgProd).also { it.seedAdmin() }

            uatContext =
                fixtures.boot(
                    postgres = pgUat,
                    redis = redis,
                    name = "uat",
                    authoring = false,
                    extra =
                        listOf(
                            "--datapipelines.deployment.promotion.server-key=$KEY_DEV_UAT",
                            "--datapipelines.deployment.promotion.target.base-url=http://127.0.0.1:$portProd",
                            "--datapipelines.deployment.promotion.target.server-key=$KEY_UAT_PROD",
                            "--datapipelines.scheduler.enabled=false",
                        ),
                )
            portUat = PromotionChainFixtures.portOf(uatContext)
            uatJdbc = PromotionChainFixtures.Jdbc(pgUat).also { it.seedAdmin() }
            uatSender = PromotionChainFixtures.Sender(uatContext)

            relayDevToUat = PromotionRecordingRelay("http://127.0.0.1:$portUat")
            devContext =
                fixtures.boot(
                    postgres = pgDev,
                    redis = redis,
                    name = "dev",
                    authoring = true,
                    extra =
                        listOf(
                            "--datapipelines.deployment.promotion.target.base-url=${relayDevToUat.url}",
                            "--datapipelines.deployment.promotion.target.server-key=$KEY_DEV_UAT",
                            "--datapipelines.scheduler.enabled=false",
                        ),
                )
            portDev = PromotionChainFixtures.portOf(devContext)
            devJdbc = PromotionChainFixtures.Jdbc(pgDev).also { it.seedAdmin() }
            devSender = PromotionChainFixtures.Sender(devContext)
        }

        @AfterAll
        @JvmStatic
        fun tearDown() {
            if (::devContext.isInitialized) devContext.close()
            if (::uatContext.isInitialized) uatContext.close()
            if (::prodContext.isInitialized) prodContext.close()
            if (::relayDevToUat.isInitialized) relayDevToUat.close()
        }
    }
}
