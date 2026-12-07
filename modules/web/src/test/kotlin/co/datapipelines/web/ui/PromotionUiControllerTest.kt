package co.datapipelines.web.ui

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.pipelines.PlannedObject
import co.datapipelines.web.pipelines.PlannedRelease
import co.datapipelines.web.pipelines.PlannedStep
import co.datapipelines.web.pipelines.PromotionPlan
import co.datapipelines.web.pipelines.PromotionRun
import co.datapipelines.web.pipelines.PromotionService
import co.datapipelines.web.pipelines.PromotionTargetClient
import co.datapipelines.web.pipelines.PromotionWire
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.ui.ExtendedModelMap
import java.util.UUID

/**
 * [PromotionUiController] — the screen's three plan states, and the press (#523 §F): the session principal first (an
 * API key gets today's `session_required` answer, holds nothing, never reaches the service), `nothing_selected` next,
 * then the service with the five selections and the caller's authority from the SESSION principal only. The outcome is
 * HELD and the redirect carries its token; the next GET of the same session renders the block from the taken entry.
 */
class PromotionUiControllerTest {
    private val promotionService = mockk<PromotionService>()
    private val client = mockk<PromotionTargetClient>()
    private val themeResolver = mockk<ThemeResolver>()
    private val flash = PromotionRunFlash()
    private val controller = PromotionUiController(promotionService, client, themeResolver, flash)

    private val userId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()
    private val session = MockHttpSession()

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    private fun authenticate(
        method: AuthMethod = AuthMethod.OIDC,
        role: WorkspaceRole = WorkspaceRole.WORKSPACE_ADMIN,
    ) {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(
                AuthenticatedPrincipal(userId, "a@b.c", "A", method, workspace = WorkspaceContext(workspaceId, "acme", role)),
                null,
                emptyList(),
            )
    }

    private fun request(): MockHttpServletRequest = MockHttpServletRequest().also { it.setSession(session) }

    private fun press(
        names: List<String>? = null,
        sets: List<String>? = null,
        visualizations: List<String>? = null,
        dashboards: List<String>? = null,
        templates: List<String>? = null,
        endpoints: List<String>? = null,
        request: MockHttpServletRequest = request(),
    ): String = controller.promote(request, names, sets, visualizations, dashboards, templates, endpoints)

    private fun held(): PromotionRunFlash.Entry? = session.getAttribute(PromotionRunFlash.SESSION_KEY) as? PromotionRunFlash.Entry

    private fun tokenOf(redirect: String): String = redirect.substringAfter("&result=")

    private val step =
        PlannedStep(
            FamilyKey.PIPELINE,
            listOf(PlannedObject(ID, "acme/p1")),
            listOf(PlannedRelease(ID, 3, "h3", "acme/p1", emptyList())),
        )

    private fun answer(warnings: PromotionWire.LakeWarnings? = null) =
        PromotionWire.Applied(
            workspace = "acme",
            sourceEnv = "staging",
            templates = 0,
            pipelines = 1,
            lakeWarnings = warnings,
            objects =
                listOf(
                    PromotionWire.AppliedObject("pipeline", ID, false, 2, listOf(PromotionWire.AppliedOutcome(3, "added"))),
                ),
        )

    private fun run(
        state: String,
        warnings: PromotionWire.LakeWarnings? = null,
    ): PromotionRun {
        val plan = PromotionPlan(listOf(step, step.copy(family = FamilyKey.DASHBOARD)))
        val applied = listOf(PromotionRun.AppliedStep(step, answer(warnings)))
        return when (state) {
            PromotionRun.STATE_COMPLETED -> {
                PromotionRun(state, "run-1", PromotionPlan(listOf(step)), applied, null, emptyList())
            }

            PromotionRun.STATE_PAUSED -> {
                PromotionRun(state, "run-1", plan, applied, null, plan.steps.drop(1))
            }

            else -> {
                val stopped =
                    PromotionRun.StoppedStep(
                        plan.steps[1],
                        PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER),
                    )
                PromotionRun(state, "run-1", plan, applied, stopped, emptyList())
            }
        }
    }

    private fun promotes(
        templates: List<String> = emptyList(),
        sets: List<String> = emptyList(),
        pipelines: List<String> = emptyList(),
        visualizations: List<String> = emptyList(),
        dashboards: List<String> = emptyList(),
        endpoints: List<String> = emptyList(),
        lensed: Boolean = false,
        answer: PromotionRun,
    ) {
        every {
            promotionService.promote(workspaceId, "acme", userId, lensed, templates, sets, pipelines, visualizations, dashboards, endpoints)
        } returns answer
    }

    @Test
    fun `no target configured is a config state, not an error`() {
        authenticate()
        every { themeResolver.resolve(any()) } returns "saas"
        every { client.hasTarget } returns false
        every { client.targetBaseUrl } returns ""

        val model = ExtendedModelMap()
        controller.screen(model, request(), null) shouldBe "promotion/index"

        model["pageOwnsFlash"] shouldBe true
        model["hasTarget"] shouldBe false
        verify(exactly = 0) { promotionService.plan(any(), any()) }
    }

    @Test
    fun `a reachable target renders the plan`() {
        authenticate()
        every { themeResolver.resolve(any()) } returns "saas"
        every { client.hasTarget } returns true
        every { client.targetBaseUrl } returns "https://prod.example"
        val plan = mockk<PromotionService.Plan>()
        every { promotionService.plan(workspaceId, "acme") } returns plan

        val model = ExtendedModelMap()
        controller.screen(model, request(), null)

        model["pageOwnsFlash"] shouldBe true
        model["plan"] shouldBe plan
        model["targetBaseUrl"] shouldBe "https://prod.example"
        model["result"].shouldBeNull()
    }

    @Test
    fun `a page view reads the plan once, for a promoter too, and a lensed query parameter changes nothing`() {
        authenticate(role = WorkspaceRole.PROMOTER)
        every { themeResolver.resolve(any()) } returns "saas"
        every { client.hasTarget } returns true
        every { client.targetBaseUrl } returns "https://prod.example"
        val plan = mockk<PromotionService.Plan>()
        every { promotionService.plan(workspaceId, "acme") } returns plan

        val crafted = request().also { it.setParameter("lensed", "false") }
        val model = ExtendedModelMap()
        controller.screen(model, crafted, null)

        model["plan"] shouldBe plan
        verify(exactly = 1) { promotionService.plan(any(), any()) }
        verify(exactly = 1) { promotionService.plan(workspaceId, "acme") }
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
        controller.screen(model, request(), null) shouldBe "promotion/index"

        model["planError"] shouldBe "promotion.target_unreachable"
        model["planErrorMessage"] shouldBe "connection refused"
    }

    @Test
    fun `nothing selected is the nothing_selected flash, with no token and nothing held`() {
        authenticate()
        press(names = listOf("  ", "")) shouldBe "redirect:/promotion?error=nothing_selected"
        press(visualizations = listOf(" ", "")) shouldBe "redirect:/promotion?error=nothing_selected"
        press(templates = listOf(" ")) shouldBe "redirect:/promotion?error=nothing_selected"
        press() shouldBe "redirect:/promotion?error=nothing_selected"
        held().shouldBeNull()
    }

    @Test
    fun `an api-key principal gets today's session_required answer, holds nothing and never reaches the service`() {
        authenticate(method = AuthMethod.API_KEY)

        press(names = listOf("p1")) shouldBe "redirect:/promotion?error=session_required"
        // The session comes first: even an empty selection answers session_required.
        press() shouldBe "redirect:/promotion?error=session_required"

        held().shouldBeNull()
        verify(exactly = 0) { promotionService.promote(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a completed run is held as its tree - ok=promoted with the token and nothing else`() {
        authenticate()
        promotes(pipelines = listOf("p1", "p2"), answer = run(PromotionRun.STATE_COMPLETED))

        val redirect = press(names = listOf(" p1 ", "p2"))

        redirect shouldStartWith "redirect:/promotion?ok=promoted&result="
        redirect shouldNotContain "pipelines="
        val entry = held().shouldNotBeNull()
        entry.token shouldBe tokenOf(redirect)
        entry.actor shouldBe userId
        entry.workspace shouldBe workspaceId
        (entry.content as PromotionRunFlash.Content.Run).state shouldBe "completed"
    }

    @Test
    fun `a paused run is ok=paused and a stopped run is error=stopped, each with its token`() {
        authenticate()
        promotes(pipelines = listOf("p1"), answer = run(PromotionRun.STATE_PAUSED))
        val paused = press(names = listOf("p1"))
        paused shouldBe "redirect:/promotion?ok=paused&result=${held()!!.token}"

        promotes(pipelines = listOf("p1"), answer = run(PromotionRun.STATE_STOPPED))
        val stopped = press(names = listOf("p1"))
        stopped shouldBe "redirect:/promotion?error=stopped&result=${held()!!.token}"
        (held()!!.content as PromotionRunFlash.Content.Run).tree["stopped"].shouldNotBeNull()
    }

    @Test
    fun `a refusal before the first push is held as a refusal - its code's last segment and the token`() {
        authenticate()
        every { promotionService.promote(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws
            DatapipelinesException("pipeline.promotion.name_held", "held", mapOf("total" to 1))

        val redirect = press(names = listOf("p1"))

        redirect shouldBe "redirect:/promotion?error=name_held&result=${held()!!.token}"
        held()!!.content shouldBe PromotionRunFlash.Content.Refusal("pipeline.promotion.name_held", "held", mapOf("total" to 1))
    }

    @Test
    fun `point 9 - the held result's token travels in the redirect alone - random per press, never a log line`() {
        authenticate()
        promotes(pipelines = listOf("p1"), answer = run(PromotionRun.STATE_COMPLETED))
        val completed = mutableListOf<String>()
        val first = capturedEverywhere { completed += press(names = listOf("p1")) }
        every { promotionService.promote(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws
            DatapipelinesException("pipeline.promotion.name_held", "held", mapOf("total" to 1))
        val refused = mutableListOf<String>()
        val second = capturedEverywhere { refused += press(names = listOf("p1")) }

        val tokens = (completed + refused).map(::tokenOf)
        val lines = (first + second).map { it.formattedMessage }
        assertSoftly {
            withClue("each press's token is a fresh random UUID") {
                tokens.map { UUID.fromString(it).version() } shouldBe listOf(RANDOM_UUID_VERSION, RANDOM_UUID_VERSION)
                tokens.toSet().size shouldBe 2
            }
            withClue("the capture sees the controller: the refusal's line is there") {
                lines.count { it == "event=ui.promotion.refused code=pipeline.promotion.name_held" } shouldBe 1
            }
            withClue("no log line of either press carries its token") {
                lines.filter { line -> tokens.any { it in line } } shouldBe emptyList()
            }
        }
    }

    /** Every event logged on the test thread, whatever its logger: the controller and the flash log there (synchronous). */
    private fun capturedEverywhere(block: () -> Unit): List<ILoggingEvent> {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        // raw-list-appender: synchronous — the controller and the flash log on the test thread
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            block()
        } finally {
            root.detachAppender(appender)
        }
        return appender.list.toList()
    }

    @Test
    fun `the fifth field reaches the service, and a POST with name only is served`() {
        authenticate()
        promotes(templates = listOf("acme/sql/t"), answer = run(PromotionRun.STATE_COMPLETED))
        press(templates = listOf(" acme/sql/t ")) shouldStartWith "redirect:/promotion?ok=promoted&result="

        promotes(pipelines = listOf("p1"), answer = run(PromotionRun.STATE_COMPLETED))
        press(names = listOf("p1")) shouldStartWith "redirect:/promotion?ok=promoted&result="
        verify {
            promotionService.promote(
                workspaceId,
                "acme",
                userId,
                false,
                emptyList(),
                emptyList(),
                listOf("p1"),
                emptyList(),
                emptyList(),
                emptyList(),
            )
        }
    }

    @Test
    fun `the sixth field reaches the service as its last list, in the submitted order, each route key trimmed`() {
        authenticate()
        val routes = listOf("POST /acme/v1/b", "/acme/v1/a", "DELETE /acme/v1/c")
        promotes(endpoints = routes, answer = run(PromotionRun.STATE_COMPLETED))
        press(endpoints = listOf(" POST /acme/v1/b", "/acme/v1/a ", "DELETE /acme/v1/c")) shouldStartWith
            "redirect:/promotion?ok=promoted&result="
        verify(exactly = 1) {
            promotionService.promote(
                workspaceId,
                "acme",
                userId,
                false,
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                routes,
            )
        }
    }

    @Test
    fun `a lensed request parameter on the press changes nothing - the promoter stays lensed, the admin unlensed`() {
        // The service answers either value of the lens argument, so a press that reached it with the wrong one is told
        // apart by the two verify lines below, never by a strict stub's missing answer.
        every {
            promotionService.promote(
                workspaceId,
                "acme",
                userId,
                any(),
                emptyList(),
                emptyList(),
                listOf("p1"),
                emptyList(),
                emptyList(),
                emptyList(),
            )
        } returns run(PromotionRun.STATE_COMPLETED)

        authenticate(role = WorkspaceRole.PROMOTER)
        press(names = listOf("p1"), request = request().also { it.setParameter("lensed", "false") })
        verify(exactly = 1) { promotionService.promote(workspaceId, "acme", userId, true, any(), any(), any(), any(), any(), any()) }

        authenticate(role = WorkspaceRole.WORKSPACE_ADMIN)
        press(names = listOf("p1"), request = request().also { it.setParameter("lensed", "true") })
        verify(exactly = 1) { promotionService.promote(workspaceId, "acme", userId, false, any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `actor and lensed are the session principal's - a promoter is lensed, an admin is not`() {
        authenticate(role = WorkspaceRole.PROMOTER)
        promotes(pipelines = listOf("p1"), lensed = true, answer = run(PromotionRun.STATE_COMPLETED))
        press(names = listOf("p1"))
        verify { promotionService.promote(workspaceId, "acme", userId, true, any(), any(), any(), any(), any(), any()) }

        authenticate(role = WorkspaceRole.WORKSPACE_ADMIN)
        promotes(pipelines = listOf("p1"), lensed = false, answer = run(PromotionRun.STATE_COMPLETED))
        press(names = listOf("p1"))
        verify { promotionService.promote(workspaceId, "acme", userId, false, any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `#791 - a completed run's lake warnings ride the held tree, never the URL`() {
        authenticate()
        val warnings = PromotionWire.LakeWarnings(true, 60, List(50) { warning() })
        promotes(pipelines = listOf("p1"), answer = run(PromotionRun.STATE_COMPLETED, warnings))

        val redirect = press(names = listOf("p1"))

        redirect shouldNotContain "lake_warning"
        val tree = (held()!!.content as PromotionRunFlash.Content.Run).tree
        val lake = ((tree["applied"] as List<*>).single() as Map<*, *>)["lake_warnings"] as Map<*, *>
        lake["total"] shouldBe 60
        (lake["rows"] as List<*>).size shouldBe 50
    }

    @Test
    fun `#791 - no lake member and total 0 leave the held tree without warnings and the toast a success`() {
        authenticate()
        promotes(pipelines = listOf("p1"), answer = run(PromotionRun.STATE_COMPLETED))
        press(names = listOf("p1"))
        PromotionResultView.of(held()!!.content).toast.variant shouldBe "success"

        promotes(pipelines = listOf("p1"), answer = run(PromotionRun.STATE_COMPLETED, PromotionWire.LakeWarnings(true, 0, emptyList())))
        press(names = listOf("p1"))
        PromotionResultView.of(held()!!.content).toast.variant shouldBe "success"
    }

    @Test
    fun `the next GET of the same session renders the taken entry once - a second GET and a crafted ok render nothing`() {
        authenticate()
        every { themeResolver.resolve(any()) } returns "saas"
        every { client.hasTarget } returns false
        every { client.targetBaseUrl } returns ""
        promotes(pipelines = listOf("p1"), answer = run(PromotionRun.STATE_COMPLETED))
        val token = tokenOf(press(names = listOf("p1")))

        val first = ExtendedModelMap()
        controller.screen(first, request(), token)
        first["pageOwnsFlash"] shouldBe true
        first["result"].shouldBeInstanceOf<PromotionResultView>().state shouldBe "completed"

        val second = ExtendedModelMap()
        controller.screen(second, request(), token)
        second["result"].shouldBeNull()

        val crafted = ExtendedModelMap()
        controller.screen(crafted, request(), UUID.randomUUID().toString())
        crafted["result"].shouldBeNull()
    }

    private fun warning() =
        PromotionWire.LakeWarning(
            family = "pipeline",
            name = "acme/p1",
            version = 3,
            nodeId = "read",
            datasource = "lake_main",
            written = PromotionWire.LakeWrittenName(null, null, "events"),
            sender = PromotionWire.LakeIdentity(listOf("north"), "events"),
            target = PromotionWire.LakeIdentity(listOf("south"), "events"),
        )

    private companion object {
        const val ID = "6f1c1c1e-0000-4000-8000-000000000001"
        const val RANDOM_UUID_VERSION = 4
    }
}
