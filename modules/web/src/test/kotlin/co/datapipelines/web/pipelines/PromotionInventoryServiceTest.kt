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

    // #523 — the five grouped stored-release reads behind `stored_releases`.
    private val storedReleases =
        mockk<PromotionStoredReleases> { every { projection(any()) } returns PromotionStoredReleases.Projection.EMPTY }
    private val service =
        PromotionInventoryService(
            workspaces = workspaces,
            pipelines = pipelines,
            templates = templates,
            datasources = datasources,
            deploymentName = "prod",
            authoringEnabled = false,
            parameterSets = parameterSets,
            visualizations = visualizations,
            dashboards = dashboards,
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

    private fun pipelineRecord(name: String) =
        PipelineRecord(
            id = UUID.randomUUID(),
            name = name,
            displayName = name,
            description = "",
            ownerId = UUID.randomUUID(),
            currentVersion = 3,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )

    private fun detail(hash: String) =
        PipelineVersionDetail(
            pipelineId = UUID.randomUUID(),
            version = 3,
            status = PipelineVersionStatus.RELEASED,
            bodyHash = hash,
            createdAt = Instant.EPOCH,
            createdBy = UUID.randomUUID(),
        )

    private fun template(
        name: String,
        version: Int,
        hash: String,
    ) = Template(
        id = name,
        version = version,
        dialect = Dialect.POSTGRES,
        displayName = name,
        description = "",
        body = "",
        bodyHash = hash,
        createdAt = Instant.EPOCH,
        createdBy = UUID.randomUUID(),
    )

    @Test
    fun `one read carries the delta input - triples, datasource names, posture`() {
        every { workspaces.findByName("acme") } returns workspace()
        every { pipelines.findAll(workspaceId) } returns listOf(pipelineRecord("zeta"), pipelineRecord("alpha"))
        every { pipelines.findCurrentVersionDetail(workspaceId, any()) } returns detail("hash-of-current")
        every { templates.list(workspaceId = workspaceId, offset = 0, limit = 200, releasedOnly = true) } returns
            listOf(template("t_a", 2, "th1"))
        every { datasources.listVisible(dialect = null, workspaceId = workspaceId) } returns
            listOf(ds("pg2"), ds("pg1"))

        val inventory = service.inventoryOf("acme")

        inventory.deployment shouldBe "prod"
        inventory.authoringEnabled shouldBe false
        inventory.workspace shouldBe "acme"
        // Sorted by name — the sender's diff must be stable across calls.
        inventory.pipelines.map { it.name } shouldBe listOf("alpha", "zeta")
        inventory.pipelines.first().currentVersion shouldBe 3
        inventory.pipelines.first().bodyHash shouldBe "hash-of-current"
        inventory.templates.map { it.name } shouldBe listOf("t_a")
        inventory.datasources shouldBe listOf("pg1", "pg2")
    }

    /**
     * #792 §A.1 — the real service's output for the frozen fixture: its members are exactly the base's
     * (`inventory-before-792.json`'s top-level keys) and `lake_table_states`, whose value is the JSON boolean `true`.
     */
    @Test
    fun `the answer's members are the base's and lake_table_states, which is true`() {
        val mapper =
            co.datapipelines.pipeline.PipelineJson
                .objectMapper()
        val base =
            mapper
                .readTree(InventoryBefore792.frozenFile())
                .fieldNames()
                .asSequence()
                .toSet()

        val current = mapper.readTree(InventoryBefore792.bytes())

        current.fieldNames().asSequence().toSet() shouldBe base + "lake_table_states"
        current["lake_table_states"].isBoolean shouldBe true
        current["lake_table_states"].booleanValue() shouldBe true
    }

    @Test
    fun `the answer carries promotion_steps 2 and the six stored-release lists, each written when empty`() {
        every { workspaces.findByName("acme") } returns workspace()
        every { pipelines.findAll(workspaceId) } returns emptyList()
        every { templates.list(workspaceId = workspaceId, offset = 0, limit = 200, releasedOnly = true) } returns emptyList()
        every { datasources.listVisible(dialect = null, workspaceId = workspaceId) } returns emptyList()
        val served = StoredReleaseRow("7c1f", "acme/a", "A", 5, "h-a5", StoredReleaseRow.POINTER_RELEASE, 2)
        val draft = StoredReleaseRow("9e42", "acme/b", "B", 3, "h-b3", StoredReleaseRow.POINTER_OTHER, null)
        every { storedReleases.projection(workspaceId) } returns
            PromotionStoredReleases.Projection.EMPTY.copy(pipelines = listOf(served, draft))

        val json =
            co.datapipelines.pipeline.PipelineJson
                .objectMapper()
                .valueToTree<com.fasterxml.jackson.databind.JsonNode>(service.inventoryOf("acme"))

        json["promotion_steps"].intValue() shouldBe 2
        val stored = json["stored_releases"]
        stored.fieldNames().asSequence().toList() shouldBe
            listOf("templates", "parameter_sets", "pipelines", "visualizations", "dashboards", "endpoints")
        stored["templates"].isArray shouldBe true
        stored["templates"].size() shouldBe 0
        stored["endpoints"].isArray shouldBe true
        stored["endpoints"].size() shouldBe 0
        stored["pipelines"][0].toString() shouldBe
            """{"id":"7c1f","name":"acme/a","newest_version":5,"newest_hash":"h-a5","pointer":"release","current_version":2}"""
        // A pointer that names no release writes current_version null — written, not omitted — and no display name travels.
        stored["pipelines"][1].toString() shouldBe
            """{"id":"9e42","name":"acme/b","newest_version":3,"newest_hash":"h-b3","pointer":"other","current_version":null}"""
    }

    /**
     * The API arm at level 2, from the real grouped read, on DECODED documents: X with releases 1 and 2 and a draft 3,
     * serving 1; Y with a draft only; a legacy route L (its stored path holds a space) with a RELEASED version; the pipeline
     * X pins. The arm's order on FOUR rows is the stored path's UTF-8 bytes, then the method's.
     */
    @Test
    fun `the endpoints arm - one six-member row per route with a release, a legacy row included, in path then method order`() {
        val db = InventoryDatabase()
        try {
            db.seed()
            every { workspaces.findByName("acme") } returns workspace().copy(id = db.workspace)
            every { pipelines.findAll(db.workspace) } returns emptyList()
            every { templates.list(workspaceId = db.workspace, offset = 0, limit = 200, releasedOnly = true) } returns emptyList()
            every { datasources.listVisible(dialect = null, workspaceId = db.workspace) } returns emptyList()
            val real =
                PromotionInventoryService(
                    workspaces = workspaces,
                    pipelines = pipelines,
                    templates = templates,
                    datasources = datasources,
                    deploymentName = "prod",
                    authoringEnabled = false,
                    parameterSets = parameterSets,
                    visualizations = visualizations,
                    dashboards = dashboards,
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

            val rows = json.at("/stored_releases/endpoints").toList()
            // Each assertion reports by itself: a plant that moves the route list leaves the row's own assertions readable.
            assertSoftly {
                rows.map { it.path("path").asText() to it.path("method").asText() } shouldBe
                    listOf("a b" to "GET", "x" to "DELETE", "x" to "GET", "y" to "GET").map { (last, method) ->
                        "${db.root}/v1/$last" to method
                    }
                val x = rows[2]
                x.fieldNames().asSequence().toList() shouldBe
                    listOf("path", "method", "newest_version", "newest_hash", "pointer", "current_version")
                x.path("newest_version").asInt() shouldBe 2
                x.path("newest_hash").asText() shouldBe db.hashOf(db.xRelease2)
                x.path("current_version").asInt() shouldBe 1
                x.path("pointer").asText() shouldBe "release"
                withClue("Z holds a draft only: no row") { rows.none { it.path("path").asText() == "${db.root}/v1/z" } shouldBe true }
                withClue("the legacy row's path is the stored string byte for byte, the space included") {
                    rows[0].path("path").asText() shouldBe "${db.root}/v1/a b"
                }
                withClue("the pipelines arm still names X's pipeline: that arm's own row") {
                    json.at("/stored_releases/pipelines").map { it.path("name").asText() } shouldBe listOf(InventoryDatabase.PIPELINE)
                }
            }
        } finally {
            db.clean()
        }
    }

    @Test
    fun `a pipeline whose version detail is gone is skipped, not crashed`() {
        every { workspaces.findByName("acme") } returns workspace()
        every { pipelines.findAll(workspaceId) } returns listOf(pipelineRecord("kept"), pipelineRecord("ghost"))
        every { pipelines.findCurrentVersionDetail(workspaceId, any()) } returnsMany listOf(detail("h1"), null)
        every { templates.list(workspaceId = workspaceId, offset = 0, limit = 200, releasedOnly = true) } returns emptyList()
        every { datasources.listVisible(dialect = null, workspaceId = workspaceId) } returns emptyList()

        val inventory = service.inventoryOf("acme")

        inventory.pipelines.map { it.name } shouldBe listOf("kept")
    }

    @ParameterizedTest
    @EnumSource(PipelineVersionStatus::class, names = ["DRAFT", "DISCARDED"])
    fun `a non-released pipeline pointer is omitted while a released sibling is carried`(status: PipelineVersionStatus) {
        val released = pipelineRecord("released")
        val hidden = pipelineRecord("hidden")
        every { workspaces.findByName("acme") } returns workspace()
        every { pipelines.findAll(workspaceId) } returns listOf(released, hidden)
        every { pipelines.findCurrentVersionDetail(workspaceId, released.id) } returns detail("release-hash")
        every { pipelines.findCurrentVersionDetail(workspaceId, hidden.id) } returns detail("hidden-hash").copy(status = status)
        every { templates.list(workspaceId = workspaceId, offset = 0, limit = 200, releasedOnly = true) } returns emptyList()
        every { datasources.listVisible(dialect = null, workspaceId = workspaceId) } returns emptyList()

        val inventory = service.inventoryOf("acme")

        inventory.pipelines shouldBe listOf(PromotionWire.Entry("released", 3, "release-hash"))
    }

    @Test
    fun `template paging walks past the first page`() {
        every { workspaces.findByName("acme") } returns workspace()
        every { pipelines.findAll(workspaceId) } returns emptyList()
        every { templates.list(workspaceId = workspaceId, offset = 0, limit = 200, releasedOnly = true) } returns
            List(200) { template("t%03d".format(it), 1, "h") }
        every { templates.list(workspaceId = workspaceId, offset = 200, limit = 200, releasedOnly = true) } returns
            listOf(template("t_last", 2, "h2"))
        every { datasources.listVisible(dialect = null, workspaceId = workspaceId) } returns emptyList()

        val inventory = service.inventoryOf("acme")

        inventory.templates.size shouldBe 201
        inventory.templates.last().name shouldBe "t_last"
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
                " VALUES (:id, 1, CAST('{}' AS jsonb), 'h-pipe', 'RELEASED', :owner, :owner, NOW())",
            mapOf("id" to pipelineId, "owner" to actor),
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
