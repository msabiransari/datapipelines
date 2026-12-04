package co.datapipelines.web.pipelines

import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.application.lens.LensedView
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.visualization.DashboardService
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.util.UUID

/**
 * The dashboard and visualization arms of the promoter lens under R2a (#523 §E, A22): each arm is its family's ROWS —
 * newer than the target and on a released pointer — and nothing else. The two conditions the arms carried before
 * (a dashboard admitted only when every pipeline it sources is; a visualization only when an admitted dashboard pins
 * it) are deleted: a promoter can promote a dashboard whose pipelines are already on the target, and the walk sends
 * what the dashboard uses first. The fail-closed branch still admits nothing; the arms still derive lazily (#330).
 */
class PromotableViewDashboardLensTest {
    @Test
    fun `A22 - a dashboard whose pipelines are not listed is still a row, and so is a visualization no listed dashboard pins`() {
        val view =
            view(
                pipelines = emptyList(),
                visualizations = listOf(row("ops/visualizations/unpinned", "v1", 1)),
                dashboards = listOf(row("ops/dashboards/pipelines_elsewhere", "d1", 1)),
            )

        assertAll(
            { view.dashboardsLens shouldBe ReadLens.Only(setOf("ops/dashboards/pipelines_elsewhere")) },
            { view.visualizationsLens shouldBe ReadLens.Only(setOf("ops/visualizations/unpinned")) },
            { view.pipelineLens shouldBe ReadLens.Only(emptySet()) },
        )
    }

    @Test
    fun `a dashboard the target stores at the same number is not a row - N equal to T`() {
        val view =
            view(
                pipelines = emptyList(),
                visualizations = emptyList(),
                dashboards = listOf(row("ops/dashboards/already_there", "d1", 3)),
                dashboardsOnTarget = listOf(stored("d1", "ops/dashboards/already_there", 3)),
            )

        view.dashboardsLens shouldBe ReadLens.Only(emptySet())
    }

    @Test
    fun `a dashboard the target stores at a LOWER number stays a row with that T`() {
        val view =
            view(
                pipelines = emptyList(),
                visualizations = emptyList(),
                dashboards = listOf(row("ops/dashboards/ahead", "d1", 3)),
                dashboardsOnTarget = listOf(stored("d1", "ops/dashboards/ahead", 2)),
            )

        assertAll(
            { view.dashboardsLens shouldBe ReadLens.Only(setOf("ops/dashboards/ahead")) },
            { view.dashboards.single().targetVersion shouldBe 2 },
        )
    }

    @Test
    fun `the lensed view reads the five families' rows and hands both artifact arms to the promoter's view`() {
        val workspace = UUID.randomUUID()
        val (views, stored) = views(workspace)

        val view = views.viewFor(promoter(workspace))

        assertAll(
            { view.pipelines shouldBe ReadLens.Only(setOf("ops/pipelines/a")) },
            { view.dashboards shouldBe ReadLens.Only(setOf("ops/dashboards/shown")) },
            { view.visualizations shouldBe ReadLens.Only(setOf("ops/visualizations/shown")) },
            { view.isLensed shouldBe true },
        )
        verify(exactly = 1) { stored.rowsOf(workspace, FamilyKey.DASHBOARD) }
    }

    @Test
    fun `a view that never reads a dashboard arm runs no artifact read - the arms are lazy (#330)`() {
        val workspace = UUID.randomUUID()
        val (views, stored) = views(workspace)

        val view = views.viewFor(promoter(workspace))

        view.pipelines shouldBe ReadLens.Only(setOf("ops/pipelines/a"))
        verify(exactly = 0) { stored.rowsOf(any(), FamilyKey.VISUALIZATION) }
        verify(exactly = 0) { stored.rowsOf(any(), FamilyKey.DASHBOARD) }
        view.dashboards shouldBe ReadLens.Only(setOf("ops/dashboards/shown"))
        view.visualizations shouldBe ReadLens.Only(setOf("ops/visualizations/shown"))
        verify(exactly = 1) { stored.rowsOf(workspace, FamilyKey.VISUALIZATION) }
        verify(exactly = 1) { stored.rowsOf(workspace, FamilyKey.DASHBOARD) }
    }

    @Test
    fun `isLensed on a lazy-armed view asks the eager arms first - a narrowing pipeline arm never derives the dashboards`() {
        var derivations = 0
        val narrowed =
            LensedView.withLazyDashboardArms(
                pipelines = ReadLens.Only(setOf("ops/pipelines/a")),
                templates = ReadLens.Everything,
                parameterSets = ReadLens.Everything,
                endpoints = ReadLens.Everything,
            ) {
                derivations++
                ReadLens.Only(emptySet<String>()) to ReadLens.Only(emptySet<String>())
            }

        narrowed.isLensed shouldBe true
        derivations shouldBe 0

        val wide =
            LensedView.withLazyDashboardArms(ReadLens.Everything, ReadLens.Everything, ReadLens.Everything, ReadLens.Everything) {
                derivations++
                ReadLens.Only(setOf("ops/visualizations/one")) to ReadLens.Only(setOf("ops/dashboards/one"))
            }
        wide.isLensed shouldBe true
        wide.isLensed shouldBe true
        derivations shouldBe 1
    }

    @Test
    fun `fail closed - an unreachable target admits NOTHING on the dashboard and visualization arms too`() {
        val client = mockk<PromotionTargetClient>()
        val stored = mockk<PromotionStoredReleases>()
        every { client.cachedInventory("ops") } returns PromotionTargetClient.CachedInventory.Unreachable("connect_refused", "x")
        every { client.targetBaseUrl } returns "https://uat.example.test"

        val view = PromotableViews(stored, client, mockk(), mockk(relaxed = true)).viewFor(promoter(UUID.randomUUID()))

        assertAll(
            { view.dashboards shouldBe ReadLens.NOTHING },
            { view.visualizations shouldBe ReadLens.NOTHING },
            { view.unavailable?.reason shouldBe "connect_refused" },
        )
        PromotionFamilies.RANKED.forEach { family -> verify(exactly = 0) { stored.rowsOf(any(), family) } }
    }

    @Test
    fun `an older target - no promotion_steps - admits nothing, with the reason steps_unsupported, and reads no row`() {
        val client = mockk<PromotionTargetClient>()
        val stored = mockk<PromotionStoredReleases>()
        every { client.cachedInventory("ops") } returns
            PromotionTargetClient.CachedInventory.Present(PromotionWire.Inventory("uat", false, "ops"))
        every { client.targetBaseUrl } returns "https://uat.example.test"

        val view = PromotableViews(stored, client, mockk(), mockk(relaxed = true)).viewFor(promoter(UUID.randomUUID()))

        assertAll(
            { view.pipelines shouldBe ReadLens.NOTHING },
            { view.dashboards shouldBe ReadLens.NOTHING },
            { view.unavailable?.reason shouldBe "steps_unsupported" },
        )
        PromotionFamilies.RANKED.forEach { family -> verify(exactly = 0) { stored.rowsOf(any(), family) } }
    }

    @Test
    fun `a non-lensed principal sees EVERYTHING and pays no read`() {
        val stored = mockk<PromotionStoredReleases>()
        val client = mockk<PromotionTargetClient>()

        val view = PromotableViews(stored, client, mockk(), mockk(relaxed = true)).viewFor(author(UUID.randomUUID()))

        view shouldBe LensedView.EVERYTHING
        PromotionFamilies.RANKED.forEach { family -> verify(exactly = 0) { stored.rowsOf(any(), family) } }
        verify(exactly = 0) { client.cachedInventory(any()) }
    }

    // ---- fixtures -------------------------------------------------------------------------------------

    private fun view(
        pipelines: List<StoredReleaseRow>,
        visualizations: List<StoredReleaseRow>,
        dashboards: List<StoredReleaseRow>,
        dashboardsOnTarget: List<PromotionWire.StoredRelease> = emptyList(),
    ): PromotableView =
        PromotableView.of(
            PromotionStoredReleases.Projection(emptyList(), emptyList(), pipelines, visualizations, dashboards),
            PromotionWire.Inventory(
                "uat",
                false,
                "ops",
                promotionSteps = 1,
                storedReleases = PromotionWire.StoredReleases(emptyList(), emptyList(), emptyList(), emptyList(), dashboardsOnTarget),
            ),
        )

    /** Views over a mocked projection: pipeline `a`, visualization `shown`, dashboard `shown`; an empty target. */
    private fun views(workspace: UUID): Pair<PromotableViews, PromotionStoredReleases> {
        val client = mockk<PromotionTargetClient>()
        val stored = mockk<PromotionStoredReleases>()
        every { client.cachedInventory("ops") } returns
            PromotionTargetClient.CachedInventory.Present(
                PromotionWire.Inventory(
                    "uat",
                    false,
                    "ops",
                    promotionSteps = 1,
                    storedReleases = PromotionWire.StoredReleases(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
                ),
            )
        every { stored.rowsOf(workspace, FamilyKey.TEMPLATE) } returns emptyList()
        every { stored.rowsOf(workspace, FamilyKey.PARAMETER_SET) } returns emptyList()
        every { stored.rowsOf(workspace, FamilyKey.PIPELINE) } returns listOf(row("ops/pipelines/a", "p1", 1))
        every { stored.rowsOf(workspace, FamilyKey.VISUALIZATION) } returns listOf(row("ops/visualizations/shown", "v1", 1))
        every { stored.rowsOf(workspace, FamilyKey.DASHBOARD) } returns listOf(row("ops/dashboards/shown", "d1", 1))
        every { stored.endpointRows(workspace) } returns emptyList()
        // a promoter never reaches the key arm (L5): a strict mock proves no binding read runs
        return PromotableViews(stored, client, mockk<DashboardService>(), mockk<DashboardKeyBindingRepository>()) to stored
    }

    private fun row(
        name: String,
        id: String,
        newest: Int,
    ) = StoredReleaseRow(id, name, "D", newest, "h-$id-$newest", StoredReleaseRow.POINTER_RELEASE, newest)

    private fun stored(
        id: String,
        name: String,
        newest: Int,
    ) = PromotionWire.StoredRelease(id, name, newest, "h-$id-$newest", PromotionWire.Pointer.RELEASE, newest)

    private fun promoter(workspace: UUID) =
        AuthenticatedPrincipal(
            UUID.randomUUID(),
            "p@e.test",
            "P",
            AuthMethod.OIDC,
            workspace = WorkspaceContext(workspace, "ops", role = WorkspaceRole.PROMOTER),
        )

    /** The non-lensed control: an author holds the workspace and pays no lens read (roles design §3.1). */
    private fun author(workspace: UUID) =
        AuthenticatedPrincipal(
            UUID.randomUUID(),
            "a@e.test",
            "A",
            AuthMethod.OIDC,
            workspace = WorkspaceContext(workspace, "ops", role = WorkspaceRole.AUTHOR),
        )
}
