package co.datapipelines.web.pipelines

import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceNotFoundException
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.templates.Template
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Instant
import java.util.UUID

/**
 * [PromotionInventoryService] — the receiver's delta input (versioning §10.2, rest-api §18.1),
 * in the unit layer beside the PromotionTwoDeploymentE2e that exercises it end-to-end.
 *
 * What only this suite pins: the one-read shape (name/version/hash triples from the CURRENT
 * released version — a draft's hash must never appear), sorted deterministically so the
 * sender's diff is stable, template paging beyond the first page, the datasource names as
 * §10.5's pre-validation set, and the trusted-peer 404 for an unknown workspace NAME — the
 * deliberate exception to the no-oracle rule.
 */
class PromotionInventoryServiceTest {
    private val workspaces = mockk<WorkspaceRepository>()
    private val pipelines = mockk<PipelineRepository>()
    private val templates = mockk<TemplateRepository>()
    private val datasources = mockk<DatasourceRegistry>()

    // #300: required — the inventory's set arm is never silently empty.
    private val parameterSets = mockk<co.datapipelines.parameters.ParameterSetRepository>(relaxed = true)

    // #10 L1c — the two transfer families' arms (relaxed: the suite's assertions name the other families).
    private val visualizations = mockk<co.datapipelines.visualization.VisualizationService>(relaxed = true)
    private val dashboards = mockk<co.datapipelines.visualization.DashboardService>(relaxed = true)

    private val storedReleases =
        mockk<PromotionStoredReleases> {
            every { registry } returns
                co.datapipelines.application.promotion.BuiltInPromotableFamilies
                    .readOnlyRegistry(pipelines, templates, parameterSets, mockk(), mockk(), mockk())
            every { stagedVersions } returns null
            PromotionFamilies.ALL.forEach { fam -> every { inventoryReleases(any(), fam) } returns emptyList() }
        }
    private val service =
        PromotionInventoryService(
            workspaces = workspaces,
            datasources = datasources,
            deploymentName = "prod",
            authoringEnabled = false,
            storedReleases = storedReleases,
        )

    private val workspaceId = UUID.randomUUID()

    private fun workspace() =
        Workspace(
            id = workspaceId,
            name = "acme",
            displayName = "Acme",
            isPersonal = false,
            isDeleted = false,
            createdBy = null,
            createdAt = Instant.EPOCH,
        )

    @Test
    fun `one read carries envelope v1 posture, sorted datasources, and all registered portable families`() {
        every { workspaces.findByName("acme") } returns workspace()
        every { datasources.listVisible(dialect = null, workspaceId = workspaceId) } returns listOf(ds("pg2"), ds("pg1"))
        val p1 =
            PromotionWire.StoredRelease(
                identity = listOf("id-a"),
                name = "alpha",
                version = 3,
                bodyHash = "hash-of-current",
                formatVersion = 1,
                visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                currentVersion = 3,
                pointerState = PromotionWire.POINTER_RELEASED,
            )
        every { storedReleases.inventoryReleases(workspaceId, co.datapipelines.dependencies.FamilyKey.PIPELINE) } returns listOf(p1)

        val inventory = service.inventoryOf("acme")

        inventory.envelopeVersion shouldBe PromotionWire.ENVELOPE_VERSION
        inventory.deployment shouldBe "prod"
        inventory.authoringEnabled shouldBe false
        inventory.workspace shouldBe "acme"
        inventory.datasources shouldBe listOf("pg1", "pg2")
        inventory.lakeTableStates shouldBe true
        inventory.families.keys.toList() shouldBe
            listOf("template", "parameter_set", "pipeline", "visualization", "dashboard", "api_endpoint")
        inventory.families.getValue("pipeline").storedReleases shouldBe listOf(p1)
    }

    @Test
    fun `the envelope v1 inventory advertises transfer_classification, format_versions, capabilities, and stored_releases`() {
        every { workspaces.findByName("acme") } returns workspace()
        every { datasources.listVisible(dialect = null, workspaceId = workspaceId) } returns emptyList()
        val served =
            PromotionWire.StoredRelease(
                identity = listOf("7c1f"),
                name = "acme/a",
                version = 5,
                bodyHash = "h-a5",
                formatVersion = 1,
                visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                currentVersion = 2,
                pointerState = PromotionWire.POINTER_RELEASED,
            )
        val draft =
            PromotionWire.StoredRelease(
                identity = listOf("9e42"),
                name = "acme/b",
                version = 3,
                bodyHash = "h-b3",
                formatVersion = 1,
                visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                currentVersion = null,
                pointerState = PromotionWire.POINTER_DRAFT,
            )
        every { storedReleases.inventoryReleases(workspaceId, co.datapipelines.dependencies.FamilyKey.PIPELINE) } returns
            listOf(served, draft)

        val json =
            co.datapipelines.pipeline.PipelineJson
                .objectMapper()
                .valueToTree<com.fasterxml.jackson.databind.JsonNode>(service.inventoryOf("acme"))

        json["envelope_version"].intValue() shouldBe 1
        json["lake_table_states"].booleanValue() shouldBe true
        json.has("receipt") shouldBe false
        val families = json["families"]
        families.fieldNames().asSequence().toList() shouldBe
            listOf("template", "parameter_set", "pipeline", "visualization", "dashboard", "api_endpoint")
        families["template"]["stored_releases"].isArray shouldBe true
        families["template"]["stored_releases"].size() shouldBe 0
        families["api_endpoint"]["capabilities"]["exact_pin"].booleanValue() shouldBe true
        families["pipeline"]["stored_releases"][0]["current_version"].intValue() shouldBe 2
        families["pipeline"]["stored_releases"][1]["current_version"].isNull shouldBe true
        families["pipeline"]["stored_releases"][1]["pointer_state"].asText() shouldBe "draft"
    }

    /**
     * The API family's stored_releases from the real grouped read: X with releases 1 and 2 and a draft 3,
     * serving 1; Y with a draft only; a legacy route L (its stored path holds a space) with a RELEASED version; the pipeline
     * X pins. The rows' order is the stored path's UTF-8 bytes, then the method's.
     */
    @Test
    fun `the api_endpoint family - one envelope v1 row per route with a release, in path then method order`() {
        val db = InventoryDatabase()
        try {
            db.seed()
            every { workspaces.findByName("acme") } returns workspace().copy(id = db.workspace)
            every { datasources.listVisible(dialect = null, workspaceId = db.workspace) } returns emptyList()
            val real =
                PromotionInventoryService(
                    workspaces = workspaces,
                    datasources = datasources,
                    deploymentName = "prod",
                    authoringEnabled = false,
                    storedReleases = db.storedReleases(),
                )

            val json =
                co.datapipelines.pipeline.PipelineJson
                    .objectMapper()
                    .readTree(
                        co.datapipelines.pipeline.PipelineJson
                            .objectMapper()
                            .writeValueAsString(real.inventoryOf("acme")),
                    )

            val rows = json.at("/families/api_endpoint/stored_releases").toList()
            assertSoftly {
                rows.map { Triple(it.path("identity")[0].asText(), it.path("identity")[1].asText(), it.path("version").asInt()) } shouldBe
                    listOf(
                        Triple("${db.root}/v1/a b", "GET", 1),
                        Triple("${db.root}/v1/x", "DELETE", 1),
                        Triple("${db.root}/v1/x", "GET", 1),
                        Triple("${db.root}/v1/x", "GET", 2),
                        Triple("${db.root}/v1/y", "GET", 1),
                    )
                val x = rows[3]
                x.path("version").asInt() shouldBe 2
                x.path("body_hash").asText() shouldBe db.hashOf(db.xRelease2)
                x.path("current_version").asInt() shouldBe 1
                x.path("pointer_state").asText() shouldBe "released"
                withClue("Z holds a draft only: no row") {
                    rows.none { it.path("identity")[0].asText() == "${db.root}/v1/z" } shouldBe true
                }
                withClue("the legacy row's path is the stored string byte for byte, the space included") {
                    rows[0].path("identity")[0].asText() shouldBe "${db.root}/v1/a b"
                }
                withClue("the pipeline family still names X's pipeline") {
                    json.at("/families/pipeline/stored_releases").map { it.path("name").asText() } shouldBe
                        listOf(InventoryDatabase.PIPELINE)
                }
            }
        } finally {
            db.clean()
        }
    }

    @Test
    fun `an unknown workspace name is the trusted-peer 404, not the no-oracle 403`() {
        every { workspaces.findByName("ghost") } returns null

        shouldThrow<WorkspaceNotFoundException> { service.inventoryOf("ghost") }
    }

    @Test
    fun `contextFor resolves the workspace a promotion principal is stamped with`() {
        every { workspaces.findByName("acme") } returns workspace()

        val context = service.contextFor("acme")

        context.id shouldBe workspaceId
        context.name shouldBe "acme"
    }

    private fun ds(name: String) =
        Datasource(
            name = name,
            displayName = name,
            dialect = Dialect.POSTGRES,
            jdbcUrl = "jdbc:postgresql://h/$name",
            username = "u",
            ownerWorkspaceId = workspaceId,
        )
}

/** The real metadata database behind the API arm's case: one workspace, one pipeline, four routes and Y's draft. */
private class InventoryDatabase {
    private val jdbc =
        org.springframework.jdbc.core.namedparam
            .NamedParameterJdbcTemplate(
                co.datapipelines.web.SharedPostgres
                    .dataSource(),
            )
    private val versions =
        co.datapipelines.application.endpoints
            .PublishedEndpointVersionRepository(jdbc)
    val workspace: UUID = UUID.randomUUID()

    /** The routes' first segment, unique to this workspace: a route's path and method are unique across workspaces. */
    val root = "/ord-${workspace.toString().take(8)}"
    private val actor = UUID.randomUUID()
    private val pipelineId = UUID.randomUUID()
    val xRelease2 =
        co.datapipelines.application.endpoints
            .EndpointVersionBody(PIPELINE, 1, 30, "x two")

    fun seed() {
        jdbc.update(
            "INSERT INTO users (id, email, display_name, provider, provider_subject) VALUES (:id, :email, 'Inv', 'google', :email)",
            mapOf("id" to actor, "email" to "$actor@inventory.test"),
        )
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name) VALUES (:id, :name, 'Inv')",
            mapOf("id" to workspace, "name" to "inv_${workspace.toString().replace("-", "")}"),
        )
        jdbc.update(
            "INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id)" +
                " VALUES (:id, :name, 'P', :owner, 1, :ws)",
            mapOf("id" to pipelineId, "name" to PIPELINE, "owner" to actor, "ws" to workspace),
        )
        jdbc.update(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)" +
                " VALUES (:id, 1, CAST(:body AS jsonb), 'h-pipe', 'RELEASED', :owner, :owner, NOW())",
            mapOf("id" to pipelineId, "body" to """{"name":"$PIPELINE"}""", "owner" to actor),
        )
        val body = { text: String ->
            co.datapipelines.application.endpoints
                .EndpointVersionBody(PIPELINE, 1, 30, text)
        }
        val released = co.datapipelines.pipeline.PipelineVersionStatus.RELEASED
        val draft = co.datapipelines.pipeline.PipelineVersionStatus.DRAFT
        route("$root/v1/x", "GET", enabled = true).let {
            versions.insert(it, 1, released, body("x one"), actor)
            versions.insert(it, 2, released, xRelease2, actor)
            versions.insert(it, 3, draft, body("x three"), actor)
            versions.setCurrent(it, 1)
        }
        route("$root/v1/x", "DELETE", enabled = true).let { versions.insert(it, 1, released, body("x delete"), actor) }
        route("$root/v1/y", "GET", enabled = true).let {
            versions.insert(it, 1, released, body("y"), actor)
            versions.setCurrent(it, 1)
        }
        route("$root/v1/z", "GET", enabled = true).let { versions.insert(it, 1, draft, body("z draft"), actor) }
        route("$root/v1/a b", "GET", enabled = false).let { versions.insert(it, 1, released, body("legacy"), actor) }
    }

    fun storedReleases(): PromotionStoredReleases =
        PromotionStoredReleases(
            PipelineRepository(jdbc),
            TemplateRepository(jdbc),
            co.datapipelines.parameters.ParameterSetRepository(jdbc),
            co.datapipelines.visualization.VisualizationRepository(jdbc),
            co.datapipelines.visualization.DashboardRepository(jdbc),
            versions,
        )

    fun hashOf(body: co.datapipelines.application.endpoints.EndpointVersionBody): String = versions.hashOf(body)

    fun clean() {
        val params = mapOf("ws" to workspace)
        jdbc.update("UPDATE published_endpoints SET current_version = NULL WHERE workspace_id = :ws", params)
        jdbc.update(
            "DELETE FROM published_endpoint_versions WHERE endpoint_id IN (SELECT id FROM published_endpoints WHERE workspace_id = :ws)",
            params,
        )
        jdbc.update("DELETE FROM published_endpoints WHERE workspace_id = :ws", params)
        jdbc.update("DELETE FROM pipeline_versions WHERE pipeline_id IN (SELECT id FROM pipelines WHERE workspace_id = :ws)", params)
        jdbc.update("DELETE FROM pipelines WHERE workspace_id = :ws", params)
        jdbc.update("DELETE FROM workspaces WHERE id = :ws", params)
        jdbc.update("DELETE FROM users WHERE id = :id", mapOf("id" to actor))
    }

    /** A route row written by SQL, as a legacy row is seeded (`LegacyEndpointRowE2eTest`): no grammar check on the way. */
    private fun route(
        path: String,
        method: String,
        enabled: Boolean,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO published_endpoints (id, workspace_id, path_pattern, method, pipeline_id, timeout_seconds, description," +
                " is_enabled, retired_reason, created_by)" +
                " VALUES (:id, :ws, :path, :method, :pipeline, 30, '', :enabled," +
                " CASE WHEN :enabled THEN NULL ELSE 'pre-R-EP5 path' END, :actor)",
            mapOf(
                "id" to id,
                "ws" to workspace,
                "path" to path,
                "method" to method,
                "pipeline" to pipelineId,
                "enabled" to enabled,
                "actor" to actor,
            ),
        )
        return id
    }

    companion object {
        const val PIPELINE = "ord/pipes/orders"
    }
}
