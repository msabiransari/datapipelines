package co.datapipelines.web.pipelines

import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.ArtifactRef
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardLayout
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.DashboardService
import co.datapipelines.visualization.DashboardSource
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.SharedPostgres
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.security.core.context.SecurityContextHolder
import java.lang.reflect.Proxy
import java.util.UUID
import javax.sql.DataSource

/**
 * #330's acceptance under R2a (#523 §E), at the JDBC boundary: the lens of a lensed principal is computed from the
 * source projection — ONE grouped stored-release read per family. The three families every read asks derive when the
 * view is created, and since level 2 the API arm with them (4 statements: the sixth family's ONE grouped read, re-pinned
 * by exactly that family); the two artifact arms wait for a reader, ONE thunk whose two grouped reads run on the
 * first read of either (6 in all), never again. The reads are real statements against the module's migrated
 * [SharedPostgres]; the workspace holds [SEEDED_DASHBOARDS] RELEASED dashboards, so the arm admits rows that exist.
 * Red if the arms are built eagerly (6 on creation), once per arm (8), or on every read.
 */
class PromotableViewsStatementCountTest {
    private val workspace = UUID.randomUUID()
    private val counting = CountingDataSource(SharedPostgres.dataSource())

    private val storedReleases =
        NamedParameterJdbcTemplate(counting).let { jdbc ->
            PromotionStoredReleases(
                PipelineRepository(jdbc),
                TemplateRepository(jdbc),
                co.datapipelines.parameters.ParameterSetRepository(jdbc),
                VisualizationRepository(jdbc),
                DashboardRepository(jdbc),
                co.datapipelines.application.endpoints
                    .PublishedEndpointVersionRepository(jdbc),
            )
        }

    @BeforeEach
    fun seedReleasedDashboards() {
        // Seeded on the UNCOUNTED data source: the counter measures the request, never the fixture.
        val jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
        val author = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name) VALUES (:id, :name, 'Ops')",
            mapOf("id" to workspace, "name" to "ops-$workspace"),
        )
        jdbc.update(
            "INSERT INTO users (id, email, display_name, provider, provider_subject) VALUES (:id, :email, 'P', 'google', :sub)",
            mapOf("id" to author, "email" to "p$author@example.com", "sub" to "sub-$author"),
        )
        val repository = DashboardRepository(jdbc)
        SEEDED_NAMES.forEach { name ->
            repository.create(
                workspace,
                UUID.randomUUID(),
                name,
                DashboardBody(
                    displayName = name.substringAfterLast('/'),
                    sources = listOf(DashboardSource("a", ArtifactRef("ops/pipelines/a", 1))),
                    visualizations = emptyList(),
                    layout = DashboardLayout(),
                ),
                author,
                CreateLifecycle.RELEASED,
                WriteSurface.MCP,
            )
        }
    }

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    @Test
    fun `created 4, visualizations read 6, dashboards read 6, both again 6 - one thunk, two grouped reads`() {
        counting.statements = 0
        val view = views().viewFor(promoter())
        counting.statements shouldBe 4

        view.visualizations shouldBe ReadLens.Only(emptySet())
        counting.statements shouldBe 6
        // The seeded dashboards are SEEN (an empty target: N above T), not merely present.
        view.dashboards shouldBe ReadLens.Only(SEEDED_NAMES.toSet())
        counting.statements shouldBe 6
        view.visualizations
        view.dashboards
        counting.statements shouldBe 6
    }

    @Test
    fun `a second view on which dashboards is read first - 4, 6, and 6 after visualizations`() {
        counting.statements = 0
        val view = views().viewFor(promoter())
        counting.statements shouldBe 4
        view.dashboards shouldBe ReadLens.Only(SEEDED_NAMES.toSet())
        counting.statements shouldBe 6
        view.visualizations
        counting.statements shouldBe 6
    }

    @Test
    fun `an older target - unsupported envelope_version - reads nothing`() {
        val client = mockk<PromotionTargetClient>()
        every { client.cachedInventory("ops") } returns
            PromotionTargetClient.CachedInventory.Present(
                PromotionWire.Inventory(envelopeVersion = 0, deployment = "uat", authoringEnabled = false, workspace = "ops"),
            )
        every { client.targetBaseUrl } returns "https://uat.example.test"

        counting.statements = 0
        val view = views(client).viewFor(promoter())

        view.dashboards shouldBe ReadLens.NOTHING
        view.unavailable?.reason shouldBe "steps_unsupported"
        counting.statements shouldBe 0
    }

    @Test
    fun `an unreachable target fails closed with no read at all`() {
        val client = mockk<PromotionTargetClient>()
        every { client.cachedInventory("ops") } returns PromotionTargetClient.CachedInventory.Unreachable("connect_refused", "x")
        every { client.targetBaseUrl } returns "https://uat.example.test"

        counting.statements = 0
        val view = views(client).viewFor(promoter())

        view.visualizations shouldBe ReadLens.NOTHING
        view.dashboards shouldBe ReadLens.NOTHING
        view.unavailable?.reason shouldBe "connect_refused"
        counting.statements shouldBe 0
    }

    // ---- fixtures --------------------------------------------------------------------------------------

    private companion object {
        /** More than one, so a per-dashboard read cannot pass as the one grouped statement. */
        const val SEEDED_DASHBOARDS = 3
        val SEEDED_NAMES = (1..SEEDED_DASHBOARDS).map { "ops/dashboards/board_$it" }
    }

    // a promoter never reaches the key arm (L5): a strict mock proves no binding read runs
    private fun views(client: PromotionTargetClient = defaultClient()): PromotableViews =
        PromotableViews(storedReleases, client, mockk<DashboardService>(), mockk<DashboardKeyBindingRepository>())

    private fun defaultClient(): PromotionTargetClient {
        val client = mockk<PromotionTargetClient>()
        every { client.cachedInventory("ops") } returns
            PromotionTargetClient.CachedInventory.Present(
                PromotionWire.Inventory(
                    envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                    deployment = "uat",
                    authoringEnabled = false,
                    workspace = "ops",
                    families =
                        linkedMapOf(
                            "template" to PromotionWire.FamilyInventory(),
                            "parameter_set" to PromotionWire.FamilyInventory(),
                            "pipeline" to PromotionWire.FamilyInventory(),
                            "visualization" to PromotionWire.FamilyInventory(),
                            "dashboard" to PromotionWire.FamilyInventory(),
                            "api_endpoint" to PromotionWire.FamilyInventory(),
                        ),
                ),
            )
        return client
    }

    private fun promoter() =
        AuthenticatedPrincipal(
            UUID.randomUUID(),
            "p@e.test",
            "P",
            AuthMethod.OIDC,
            workspace = WorkspaceContext(workspace, "ops", role = WorkspaceRole.PROMOTER),
        )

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
}
