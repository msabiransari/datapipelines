package co.datapipelines.web.pipelines

import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.NavigationFamily
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.SharedPostgres
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.Proxy
import java.util.UUID
import javax.sql.DataSource

/**
 * §A's stored-release read (#523, R10) at the JDBC boundary: ONE grouped statement per family, whatever the number of
 * objects — 5 statements for the member at 3 objects per family and at 30, and since level 2 ONE more for the API arm
 * (6 at 3 APIs and at 30: the sixth family's grouped read, re-pinned by exactly that family). Each family holds objects with several
 * RELEASED versions, one whose pointer sits on a DRAFT and one with no pointer at all (written by SQL: no route leaves
 * one), so the three pointer words are read, not merely present. The older inventory lists are counted APART — printed
 * at both sizes and reported, never pinned (they read per object today).
 */
class PromotionStoredReleasesStatementCountTest {
    private val jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
    private val counting = CountingDataSource(SharedPostgres.dataSource())
    private val actor = UUID.randomUUID()
    private val small = UUID.randomUUID()
    private val large = UUID.randomUUID()

    @BeforeEach
    fun seedContext() {
        SharedPostgres.insertHumanUser(
            jdbc,
            id = actor,
            email = "$actor@counts.test",
            displayName = "Counts",
            provider = "google",
            providerSubject = "$actor@counts.test",
        )
        listOf(small, large).forEach { id ->
            jdbc.update(
                "INSERT INTO workspaces (id, name, display_name) VALUES (:id, :name, 'Counts')",
                mapOf(
                    "id" to id,
                    "name" to "counts_$id",
                ),
            )
        }
    }

    @AfterEach
    fun cleanOwnRows() {
        val params = mapOf("ids" to listOf(small, large))
        jdbc.update("UPDATE published_endpoints SET current_version = NULL WHERE workspace_id IN (:ids)", params)
        jdbc.update(
            "DELETE FROM published_endpoint_versions" +
                " WHERE endpoint_id IN (SELECT id FROM published_endpoints WHERE workspace_id IN (:ids))",
            params,
        )
        jdbc.update("DELETE FROM published_endpoints WHERE workspace_id IN (:ids)", params)
        (NavigationFamily.entries - NavigationFamily.PAGES).forEach { family ->
            jdbc.update("DELETE FROM ${family.table} WHERE workspace_id IN (:ids)", params)
        }
        jdbc.update("DELETE FROM workspaces WHERE id IN (:ids)", params)
        jdbc.update("DELETE FROM users WHERE id = :id", mapOf("id" to actor))
    }

    @Test
    fun `five statements at 3 objects per family and at 30, one more for the API arm - with the three pointer words read`() {
        seed(small, SMALL)
        seed(large, LARGE)
        seedApis(small, SMALL)
        seedApis(large, LARGE)

        // Each size reports by itself, and the content assertions are read whatever the count says.
        assertSoftly {
            listOf(small to SMALL, large to LARGE).forEach { (workspace, size) ->
                withClue("$size objects per family") {
                    counting.statements = 0
                    val projection = stored().projection(workspace)
                    counting.statements shouldBe FAMILIES + API_ARM

                    withClue("the API arm") {
                        projection.endpoints.size shouldBe size
                        projection.endpoints.count { it.pointer == StoredReleaseRow.POINTER_OTHER } shouldBe 1
                        projection.endpoints.count { it.pointer == StoredReleaseRow.POINTER_NONE } shouldBe 1
                        projection.endpoints.filter { it.pointer == StoredReleaseRow.POINTER_RELEASE }.forEach {
                            it.newestVersion shouldBe RELEASES
                            it.currentVersion shouldBe RELEASES
                        }
                    }

                    PromotionFamilies.RANKED.forEach { family ->
                        val rows = projection.of(family)
                        withClue(family.wire) {
                            rows.size shouldBe size
                            rows.count { it.pointer == StoredReleaseRow.POINTER_OTHER } shouldBe 1
                            rows.count { it.pointer == StoredReleaseRow.POINTER_NONE } shouldBe 1
                            rows.filter { it.pointer == StoredReleaseRow.POINTER_RELEASE }.forEach {
                                it.newestVersion shouldBe RELEASES
                                it.currentVersion shouldBe RELEASES
                            }
                        }
                    }
                    println("event=promotion.stored_releases.statements objects_per_family=$size statements=${counting.statements}")
                    println("event=promotion.inventory.older_lists objects_per_family=$size statements=${olderLists(workspace)}")
                }
            }
        }
    }

    /** The older lists' reads, as `PromotionInventoryService` makes them today: printed and reported, not pinned. */
    private fun olderLists(workspace: UUID): Int {
        val template = NamedParameterJdbcTemplate(counting)
        counting.statements = 0
        val pipelines = PipelineRepository(template)
        pipelines.findAll(workspace).forEach { pipelines.findCurrentVersionDetail(workspace, it.id) }
        TemplateRepository(template).list(workspaceId = workspace, offset = 0, limit = TEMPLATE_PAGE, releasedOnly = true)
        ParameterSetRepository(template).findCurrentVersions(workspace)
        VisualizationRepository(template).findCurrentVersions(workspace)
        DashboardRepository(template).findCurrentVersions(workspace)
        return counting.statements
    }

    private fun stored(): PromotionStoredReleases =
        NamedParameterJdbcTemplate(counting).let {
            PromotionStoredReleases(
                PipelineRepository(it),
                TemplateRepository(it),
                ParameterSetRepository(it),
                VisualizationRepository(it),
                DashboardRepository(it),
                co.datapipelines.application.endpoints
                    .PublishedEndpointVersionRepository(it),
            )
        }

    /**
     * [size] objects per family, seeded on the UNCOUNTED data source: [RELEASES] released versions each, the pointer on
     * the newest; object 1's pointer then moves to a DRAFT above them; object 2 loses its pointer.
     */
    private fun seed(
        workspace: UUID,
        size: Int,
    ) {
        (NavigationFamily.entries - NavigationFamily.PAGES).forEach { family ->
            (1..size).forEach { index ->
                val statuses = List(RELEASES) { "RELEASED" } + if (index == 1) listOf("DRAFT") else emptyList()
                val current =
                    when (index) {
                        1 -> RELEASES + 1
                        2 -> null
                        else -> RELEASES
                    }
                insert(family, workspace, "counts/${family.name.lowercase()}_%03d".format(index), statuses, current)
            }
        }
    }

    /**
     * [size] GET routes over the workspace's first pipeline (paths carry the workspace: a route's path and method are unique
     * across workspaces), [RELEASES] released versions each with the pointer on the
     * newest; route 1's pointer then moves to a DRAFT above them; route 2 has no pointer.
     */
    private fun seedApis(
        workspace: UUID,
        size: Int,
    ) {
        val pipeline =
            jdbc.queryForObject(
                "SELECT id FROM pipelines WHERE workspace_id = :ws ORDER BY name LIMIT 1",
                mapOf("ws" to workspace),
                UUID::class.java,
            )
        (1..size).forEach { index ->
            val id = UUID.randomUUID()
            jdbc.update(
                "INSERT INTO published_endpoints (id, workspace_id, path_pattern, method, pipeline_id, timeout_seconds, description," +
                    " is_enabled, created_by) VALUES (:id, :ws, :path, 'GET', :pipeline, 30, '', TRUE, :actor)",
                mapOf(
                    "id" to id,
                    "ws" to workspace,
                    "path" to "/counts-${workspace.toString().take(8)}/v1/api_%03d".format(index),
                    "pipeline" to pipeline,
                    "actor" to actor,
                ),
            )
            val statuses = List(RELEASES) { "RELEASED" } + if (index == 1) listOf("DRAFT") else emptyList()
            statuses.forEachIndexed { at, status ->
                jdbc.update(
                    "INSERT INTO published_endpoint_versions (endpoint_id, version, status, pipeline_name, pipeline_version," +
                        " timeout_seconds, description, body_hash, released_at, released_by, created_by)" +
                        " VALUES (:id, :version, :status, 'counts/p', 1, 30, '', :hash," +
                        " CASE WHEN :status = 'RELEASED' THEN NOW() END," +
                        " CASE WHEN :status = 'RELEASED' THEN CAST(:actor AS UUID) END, :actor)",
                    mapOf("id" to id, "version" to at + 1, "status" to status, "hash" to "%064d".format(at + 1), "actor" to actor),
                )
            }
            val current =
                when (index) {
                    1 -> RELEASES + 1
                    2 -> null
                    else -> RELEASES
                }
            jdbc.update("UPDATE published_endpoints SET current_version = :current WHERE id = :id", mapOf("id" to id, "current" to current))
        }
    }

    private fun insert(
        family: NavigationFamily,
        workspace: UUID,
        name: String,
        statuses: List<String>,
        current: Int?,
    ) {
        val id = UUID.randomUUID()
        val owner = if (family == NavigationFamily.PIPELINES) "owner_id" else "created_by"
        jdbc.update(
            "INSERT INTO ${family.table} (id, workspace_id, name, display_name, current_version, $owner) " +
                "VALUES (:id, :workspace, :name, :name, NULL, :actor)",
            mapOf("id" to id, "workspace" to workspace, "name" to name, "actor" to actor),
        )
        statuses.forEachIndexed { index, status -> version(family, id, index + 1, status) }
        jdbc.update("UPDATE ${family.table} SET current_version = :current WHERE id = :id", mapOf("id" to id, "current" to current))
    }

    private fun version(
        family: NavigationFamily,
        id: UUID,
        number: Int,
        status: String,
    ) {
        val contentColumns = if (family == NavigationFamily.TEMPLATES) "body, dialect" else "body_json"
        val content = if (family == NavigationFamily.TEMPLATES) "'select 1', 'POSTGRES'" else "CAST('{}' AS jsonb)"
        val versions = family.table.removeSuffix("s") + "_versions"
        jdbc.update(
            "INSERT INTO $versions (${family.foreignKey}, version, $contentColumns, status, body_hash, " +
                "created_by, released_at, released_by) " +
                "VALUES (:id, :version, $content, :status, :hash, :actor, CASE WHEN :status <> 'DRAFT' THEN NOW() END, " +
                "CASE WHEN :status <> 'DRAFT' THEN :actor END)",
            mapOf("id" to id, "version" to number, "status" to status, "hash" to "%064d".format(number), "actor" to actor),
        )
    }

    /** The statement counter at the JDBC boundary — the house `CountingDataSource` shape, no library. */
    private class CountingDataSource(
        private val target: DataSource,
    ) : DelegatingDataSource(target) {
        var statements = 0

        override fun getConnection(): java.sql.Connection = wrap(target.connection)

        private fun wrap(connection: java.sql.Connection): java.sql.Connection =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(java.sql.Connection::class.java)) { _, method, args ->
                val result = method.invoke(connection, *(args ?: emptyArray()))
                if (result is java.sql.PreparedStatement) statement(result) else result
            } as java.sql.Connection

        private fun statement(ps: java.sql.PreparedStatement): java.sql.PreparedStatement =
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(java.sql.PreparedStatement::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "executeBatch", "executeLargeBatch" -> statements++
                }
                method.invoke(ps, *(args ?: emptyArray()))
            } as java.sql.PreparedStatement
    }

    private companion object {
        const val SMALL = 3
        const val LARGE = 30
        const val RELEASES = 3
        const val FAMILIES = 5

        /** Level 2: the API arm's ONE grouped statement. */
        const val API_ARM = 1
        const val TEMPLATE_PAGE = 200
    }
}
