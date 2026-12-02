package co.datapipelines.web.ui

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceSessionRequiredException
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.pipelines.PromotionService
import co.datapipelines.web.pipelines.PromotionTargetClient
import co.datapipelines.web.pipelines.PromotionWire
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.ui.ExtendedModelMap
import java.util.UUID

/**
 * [PromotionUiController] — the screen's three plan states and the action's gate, beside
 * PromotionTwoDeploymentE2eTest's end-to-end coverage. Pins: no-target renders as a
 * CONFIG state, a target refusal renders its code in place (the operator's next step
 * depends on WHICH refusal), nothing-selected is a flash not a no-op, an API-key principal
 * cannot drive the promote post (the session-only rule), and a refusal's code's last
 * segment becomes the flash key.
 */
class PromotionUiControllerTest {
    private val promotionService = mockk<PromotionService>()
    private val client = mockk<PromotionTargetClient>()
    private val themeResolver = mockk<ThemeResolver>()
    private val controller = PromotionUiController(promotionService, client, themeResolver)

    private val userId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    private fun authenticate(method: AuthMethod = AuthMethod.OIDC) {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(
                AuthenticatedPrincipal(
                    userId,
                    "a@b.c",
                    "A",
                    method,
                    workspace = WorkspaceContext(workspaceId, "acme"),
                ),
                null,
                emptyList(),
            )
    }

    @Test
    fun `no target configured is a config state, not an error`() {
        authenticate()
        every { themeResolver.resolve(any()) } returns "saas"
        every { client.hasTarget } returns false
        every { client.targetBaseUrl } returns ""

        val model = ExtendedModelMap()
        controller.screen(model, MockHttpServletRequest()) shouldBe "promotion/index"

        model["hasTarget"] shouldBe false
        verify(exactly = 0) { promotionService.plan(any(), any()) }
    }

    @Test
    fun `a reachable target renders the plan`() {
        authenticate()
        every { themeResolver.resolve(any()) } returns "saas"
        every { client.hasTarget } returns true
        every { client.targetBaseUrl } returns "https://prod.example"
        val plan = mockk<co.datapipelines.web.pipelines.PromotionService.Plan>()
        every { promotionService.plan(workspaceId, "acme") } returns plan

        val model = ExtendedModelMap()
        controller.screen(model, MockHttpServletRequest())

        model["plan"] shouldBe plan
        model["targetBaseUrl"] shouldBe "https://prod.example"
    }

    @Test
    fun `a target refusal renders its code in place - which refusal matters`() {
        authenticate()
        every { themeResolver.resolve(any()) } returns "saas"
        every { client.hasTarget } returns true
        every { client.targetBaseUrl } returns "https://prod.example"
        every { promotionService.plan(any(), any()) } throws
            DatapipelinesException("promotion.target_unreachable", "connection refused")

        val model = ExtendedModelMap()
        controller.screen(model, MockHttpServletRequest()) shouldBe "promotion/index"

        model["planError"] shouldBe "promotion.target_unreachable"
        model["planErrorMessage"] shouldBe "connection refused"
    }

    @Test
    fun `nothing selected is the nothing_selected flash`() {
        authenticate()
        controller.promote(names = listOf("  ", ""), parameterSetNames = null, visualizationNames = null, dashboardNames = null) shouldBe
            "redirect:/promotion?error=nothing_selected"
        controller.promote(names = null, parameterSetNames = null, visualizationNames = listOf(" ", ""), dashboardNames = null) shouldBe
            "redirect:/promotion?error=nothing_selected"
        controller.promote(names = null, parameterSetNames = null, visualizationNames = null, dashboardNames = null) shouldBe
            "redirect:/promotion?error=nothing_selected"
    }

    @Test
    fun `an api-key principal cannot drive the promote post`() {
        authenticate(method = AuthMethod.API_KEY)

        controller.promote(names = listOf("p1"), parameterSetNames = null, visualizationNames = null, dashboardNames = null) shouldBe
            "redirect:/promotion?error=session_required"

        verify(exactly = 0) { promotionService.promote(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a session principal promotes the trimmed selection and flashes the counts`() {
        authenticate()
        val applied =
            co.datapipelines.web.pipelines.PromotionWire.Applied(
                workspace = "acme",
                sourceEnv = "staging",
                templates = 2,
                pipelines = 3,
            )
        every { promotionService.promote(workspaceId, "acme", listOf("p1", "p2"), emptyList(), emptyList(), emptyList()) } returns applied

        controller.promote(
            names = listOf(" p1 ", "p2"),
            parameterSetNames = null,
            visualizationNames = null,
            dashboardNames = null,
        ) shouldBe
            "redirect:/promotion?ok=promoted&pipelines=3&templates=2&parameter_sets=0&visualizations=0&dashboards=0"
    }

    // ------------------------------------------------------------- #791 §C, the lake warnings on the redirect

    private val today = "redirect:/promotion?ok=promoted&pipelines=3&templates=2&parameter_sets=0&visualizations=0&dashboards=0"

    private fun warning(
        name: String = "acme/p",
        table: String = "events",
    ) = PromotionWire.LakeWarning(
        family = "pipeline",
        name = name,
        version = 3,
        nodeId = "read",
        datasource = "lake_main",
        written = PromotionWire.LakeWrittenName(null, null, table),
        sender = PromotionWire.LakeIdentity(listOf("north"), table),
        target = PromotionWire.LakeIdentity(listOf("south"), table),
    )

    private fun promotedWith(warnings: PromotionWire.LakeWarnings?): String {
        authenticate()
        every { promotionService.promote(workspaceId, "acme", listOf("p1"), emptyList(), emptyList(), emptyList()) } returns
            PromotionWire.Applied(workspace = "acme", sourceEnv = "staging", templates = 2, pipelines = 3, lakeWarnings = warnings)
        return controller.promote(names = listOf("p1"), parameterSetNames = null, visualizationNames = null, dashboardNames = null)
    }

    private val sampleOf = "events%20in%20acme%2Fp%20v3%3A%20north.events%20here%2C%20south.events%20on%20the%20target"

    @Test
    fun `no lake member, and total 0 - today's redirect byte for byte`() {
        promotedWith(null) shouldBe today
        promotedWith(PromotionWire.LakeWarnings(compared = true, total = 0, rows = emptyList())) shouldBe today
        promotedWith(PromotionWire.LakeWarnings.NOT_COMPARED) shouldBe today
    }

    @Test
    fun `total 2 with two rows - the total, the listed count and two samples`() {
        promotedWith(PromotionWire.LakeWarnings(true, 2, listOf(warning(), warning(table = "zones")))) shouldBe
            "$today&lake_warnings=2&lake_warnings_listed=2&lake_warning=$sampleOf" +
            "&lake_warning=zones%20in%20acme%2Fp%20v3%3A%20north.zones%20here%2C%20south.zones%20on%20the%20target"
    }

    @Test
    fun `total 60 with fifty rows - lake_warnings 60, listed 50, three samples`() {
        promotedWith(PromotionWire.LakeWarnings(true, 60, List(50) { warning() })) shouldBe
            "$today&lake_warnings=60&lake_warnings_listed=50&lake_warning=$sampleOf&lake_warning=$sampleOf&lake_warning=$sampleOf"
    }

    @Test
    fun `a name holding ampersand, hash, space, line break and 500 characters - encoded, cut at 200, the break a space`() {
        val name = "a&b#c d\ne" + "x".repeat(491)
        name.length shouldBe 500

        promotedWith(PromotionWire.LakeWarnings(true, 1, listOf(warning(name = name)))) shouldBe
            "$today&lake_warnings=1&lake_warnings_listed=1&lake_warning=events%20in%20a%26b%23c%20d%20e" + "x".repeat(181)
    }

    @Test
    fun `a set-only selection reaches the four-argument promote and flashes the sets count (#313)`() {
        authenticate()
        val applied =
            co.datapipelines.web.pipelines.PromotionWire.Applied(
                workspace = "acme",
                sourceEnv = "staging",
                templates = 0,
                pipelines = 0,
                parameterSets = 1,
            )
        every {
            promotionService.promote(workspaceId, "acme", emptyList(), listOf("acme/sales/filters"), emptyList(), emptyList())
        } returns applied

        controller.promote(
            names = null,
            parameterSetNames = listOf(" acme/sales/filters "),
            visualizationNames = null,
            dashboardNames = null,
        ) shouldBe
            "redirect:/promotion?ok=promoted&pipelines=0&templates=0&parameter_sets=1&visualizations=0&dashboards=0"
    }

    @Test
    fun `a visualization-only selection reaches the six-argument promote and flashes the family counts (#10 L1c)`() {
        authenticate()
        val applied =
            co.datapipelines.web.pipelines.PromotionWire.Applied(
                workspace = "acme",
                sourceEnv = "staging",
                templates = 0,
                pipelines = 0,
                visualizations = 1,
                dashboards = 2,
            )
        every {
            promotionService.promote(workspaceId, "acme", emptyList(), emptyList(), listOf("finance/viz"), listOf("finance/dash"))
        } returns applied

        controller.promote(
            names = null,
            parameterSetNames = null,
            visualizationNames = listOf(" finance/viz "),
            dashboardNames = listOf("finance/dash"),
        ) shouldBe
            "redirect:/promotion?ok=promoted&pipelines=0&templates=0&parameter_sets=0&visualizations=1&dashboards=2"
    }

    @Test
    fun `a promote refusal's code last segment becomes the flash key`() {
        authenticate()
        every { promotionService.promote(any(), any(), any(), any(), any(), any()) } throws
            DatapipelinesException("promotion.receiver_conflict", "version mismatch")

        controller.promote(names = listOf("p1"), parameterSetNames = null, visualizationNames = null, dashboardNames = null) shouldBe
            "redirect:/promotion?error=receiver_conflict"
    }

    @Test
    fun `the session-required refusal is caught and flashed, not a 500`() {
        authenticate(method = AuthMethod.API_KEY)

        // The exact exception the gate throws, caught by the action's own handler.
        val view = controller.promote(names = listOf("p1"), parameterSetNames = null, visualizationNames = null, dashboardNames = null)
        view shouldBe "redirect:/promotion?error=session_required"
    }
}
