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
        selections: List<String>? = null,
        submissionId: String? = null,
        operationId: String? = null,
        request: MockHttpServletRequest = request(),
    ): String = controller.promote(request, selections, submissionId, operationId)

    private fun held(): PromotionRunFlash.Entry? = session.getAttribute(PromotionRunFlash.SESSION_KEY) as? PromotionRunFlash.Entry

    private fun tokenOf(redirect: String): String = redirect.substringAfter("&result=")

    private val step =
        PlannedStep(
            FamilyKey.PIPELINE,
            listOf(PlannedObject(ID, "acme/p1")),
            listOf(PlannedRelease(ID, 3, "h3", "acme/p1", emptyList())),
        )

    private fun receipt(warnings: PromotionWire.LakeWarnings? = null) =
        PromotionWire.StepReceipt(
            operationId = "00000000-0000-4000-8000-000000000001",
            stepId = 1,
            planSha256 = "0".repeat(64),
            payloadSha256 = "0".repeat(64),
            workspace = "acme",
            family = "pipeline",
            formatVersion = 1,
            objects =
                listOf(
                    PromotionWire.ReceiptObject(
                        identity = listOf(ID),
                        objectCreated = false,
                        outcomes =
                            listOf(
                                PromotionWire.ReceiptOutcome(3, "h3", PromotionWire.RESULT_ADDED, PromotionWire.VISIBILITY_ELIGIBLE),
                            ),
                    ),
                ),
            counts = PromotionWire.ReceiptCounts(1, 1, 0, 0),
            lakeWarnings = warnings ?: PromotionWire.LakeWarnings(true, 0, emptyList()),
        )

    private fun run(
        state: String,
        warnings: PromotionWire.LakeWarnings? = null,
    ): PromotionRun {
        val plan = PromotionPlan(listOf(step, step.copy(family = FamilyKey.DASHBOARD)))
        val applied = listOf(PromotionRun.AppliedStep(1, step, receipt(warnings)))
        return when (state) {
            PromotionRun.STATE_COMPLETED -> {
                PromotionRun(state, "00000000-0000-4000-8000-000000000001", PromotionPlan(listOf(step)), applied, null, emptyList())
            }

            PromotionRun.STATE_PAUSED -> {
                PromotionRun(state, "00000000-0000-4000-8000-000000000001", plan, applied, null, plan.steps.drop(1))
            }

            else -> {
                val stopped =
                    PromotionRun.StoppedStep(
                        2,
                        plan.steps[1],
                        PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER),
                    )
                PromotionRun(state, "00000000-0000-4000-8000-000000000001", plan, applied, stopped, emptyList())
            }
        }
    }

    private fun promotes(
        selection: Map<FamilyKey, List<String>>,
        lensed: Boolean = false,
        submissionId: UUID? = null,
        answer: PromotionRun,
    ) {
        every {
            promotionService.promoteSelection(workspaceId, "acme", userId, lensed, selection, submissionId)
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
        every { promotionService.incompleteOperations(workspaceId, userId) } returns emptyList()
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
        every { promotionService.incompleteOperations(workspaceId, userId) } returns emptyList()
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
        every { promotionService.incompleteOperations(workspaceId, userId) } returns emptyList()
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
        press(selections = listOf("  ", "")) shouldBe "redirect:/promotion?error=nothing_selected"
        press(selections = listOf("badtoken")) shouldBe "redirect:/promotion?error=nothing_selected"
        press() shouldBe "redirect:/promotion?error=nothing_selected"
        held().shouldBeNull()
    }

    @Test
    fun `an api-key principal gets today's session_required answer, holds nothing and never reaches the service`() {
        authenticate(method = AuthMethod.API_KEY)

        press(selections = listOf("pipeline|p1")) shouldBe "redirect:/promotion?error=session_required"
        // The session comes first: even an empty selection answers session_required.
        press() shouldBe "redirect:/promotion?error=session_required"

        held().shouldBeNull()
        verify(exactly = 0) { promotionService.promoteSelection(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a completed run is held as its tree - ok=promoted with the token and nothing else`() {
        authenticate()
        promotes(mapOf(FamilyKey.PIPELINE to listOf("p1", "p2")), answer = run(PromotionRun.STATE_COMPLETED))

        val redirect = press(selections = listOf(" pipeline|p1 ", "pipeline|p2"))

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
        promotes(mapOf(FamilyKey.PIPELINE to listOf("p1")), answer = run(PromotionRun.STATE_PAUSED))
        val paused = press(selections = listOf("pipeline|p1"))
        paused shouldBe "redirect:/promotion?ok=paused&result=${held()!!.token}"

        promotes(mapOf(FamilyKey.PIPELINE to listOf("p1")), answer = run(PromotionRun.STATE_STOPPED))
        val stopped = press(selections = listOf("pipeline|p1"))
        stopped shouldBe "redirect:/promotion?error=stopped&result=${held()!!.token}"
        (held()!!.content as PromotionRunFlash.Content.Run).tree["stopped"].shouldNotBeNull()
    }

    @Test
    fun `a refusal before the first push is held as a refusal - its code's last segment and the token`() {
        authenticate()
        every { promotionService.promoteSelection(any(), any(), any(), any(), any(), any()) } throws
            DatapipelinesException("pipeline.promotion.name_held", "held", mapOf("total" to 1))

        val redirect = press(selections = listOf("pipeline|p1"))

        redirect shouldBe "redirect:/promotion?error=name_held&result=${held()!!.token}"
        held()!!.content shouldBe PromotionRunFlash.Content.Refusal("pipeline.promotion.name_held", "held", mapOf("total" to 1))
    }

    @Test
    fun `point 9 - the held result's token travels in the redirect alone - random per press, never a log line`() {
        authenticate()
        promotes(mapOf(FamilyKey.PIPELINE to listOf("p1")), answer = run(PromotionRun.STATE_COMPLETED))
        val completed = mutableListOf<String>()
        val first = capturedEverywhere { completed += press(selections = listOf("pipeline|p1")) }
        every { promotionService.promoteSelection(any(), any(), any(), any(), any(), any()) } throws
            DatapipelinesException("pipeline.promotion.name_held", "held", mapOf("total" to 1))
        val refused = mutableListOf<String>()
        val second = capturedEverywhere { refused += press(selections = listOf("pipeline|p1")) }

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
    fun `uniform selection tokens decode every family including extension families and route to promoteSelection`() {
        authenticate()
        val subId = UUID.randomUUID()
        val sel =
            mapOf(
                FamilyKey.TEMPLATE to listOf("acme/sql/t"),
                FamilyKey("composite_rule") to listOf("ns/rule"),
            )
        promotes(sel, submissionId = subId, answer = run(PromotionRun.STATE_COMPLETED))
        press(
            selections = listOf("template|acme/sql/t", "composite_rule|ns/rule"),
            submissionId = subId.toString(),
        ) shouldStartWith "redirect:/promotion?ok=promoted&result="
        verify(exactly = 1) { promotionService.promoteSelection(workspaceId, "acme", userId, false, sel, subId) }
    }

    @Test
    fun `operation_id routes to resumeOperation without requiring selection tokens`() {
        authenticate()
        val opId = UUID.randomUUID()
        every { promotionService.resumeOperation(workspaceId, "acme", userId, opId) } returns run(PromotionRun.STATE_COMPLETED)
        press(operationId = opId.toString()) shouldStartWith "redirect:/promotion?ok=promoted&result="
        verify(exactly = 1) { promotionService.resumeOperation(workspaceId, "acme", userId, opId) }
    }

    @Test
    fun `a lensed request parameter on the press changes nothing - the promoter stays lensed, the admin unlensed`() {
        val sel = mapOf(FamilyKey.PIPELINE to listOf("p1"))
        every {
            promotionService.promoteSelection(workspaceId, "acme", userId, any(), sel, null)
        } returns run(PromotionRun.STATE_COMPLETED)

        authenticate(role = WorkspaceRole.PROMOTER)
        press(selections = listOf("pipeline|p1"), request = request().also { it.setParameter("lensed", "false") })
        verify(exactly = 1) { promotionService.promoteSelection(workspaceId, "acme", userId, true, sel, null) }

        authenticate(role = WorkspaceRole.WORKSPACE_ADMIN)
        press(selections = listOf("pipeline|p1"), request = request().also { it.setParameter("lensed", "true") })
        verify(exactly = 1) { promotionService.promoteSelection(workspaceId, "acme", userId, false, sel, null) }
    }

    @Test
    fun `actor and lensed are the session principal's - a promoter is lensed, an admin is not`() {
        val sel = mapOf(FamilyKey.PIPELINE to listOf("p1"))
        authenticate(role = WorkspaceRole.PROMOTER)
        promotes(sel, lensed = true, answer = run(PromotionRun.STATE_COMPLETED))
        press(selections = listOf("pipeline|p1"))
        verify { promotionService.promoteSelection(workspaceId, "acme", userId, true, sel, null) }

        authenticate(role = WorkspaceRole.WORKSPACE_ADMIN)
        promotes(sel, lensed = false, answer = run(PromotionRun.STATE_COMPLETED))
        press(selections = listOf("pipeline|p1"))
        verify { promotionService.promoteSelection(workspaceId, "acme", userId, false, sel, null) }
    }

    @Test
    fun `#791 - a completed run's lake warnings ride the held tree, never the URL`() {
        authenticate()
        val warnings = PromotionWire.LakeWarnings(true, 60, List(50) { warning() })
        promotes(mapOf(FamilyKey.PIPELINE to listOf("p1")), answer = run(PromotionRun.STATE_COMPLETED, warnings))

        val redirect = press(selections = listOf("pipeline|p1"))

        redirect shouldNotContain "lake_warning"
        val tree = (held()!!.content as PromotionRunFlash.Content.Run).tree
        val lake = ((tree["applied"] as List<*>).single() as Map<*, *>)["lake_warnings"] as Map<*, *>
        lake["total"] shouldBe 60
        (lake["rows"] as List<*>).size shouldBe 50
    }

    @Test
    fun `#791 - no lake member and total 0 leave the held tree without warnings and the toast a success`() {
        authenticate()
        promotes(mapOf(FamilyKey.PIPELINE to listOf("p1")), answer = run(PromotionRun.STATE_COMPLETED))
        press(selections = listOf("pipeline|p1"))
        PromotionResultView.of(held()!!.content).toast.variant shouldBe "success"

        promotes(
            mapOf(FamilyKey.PIPELINE to listOf("p1")),
            answer = run(PromotionRun.STATE_COMPLETED, PromotionWire.LakeWarnings(true, 0, emptyList())),
        )
        press(selections = listOf("pipeline|p1"))
        PromotionResultView.of(held()!!.content).toast.variant shouldBe "success"
    }

    @Test
    fun `the next GET of the same session renders the taken entry once - a second GET and a crafted ok render nothing`() {
        authenticate()
        every { themeResolver.resolve(any()) } returns "saas"
        every { client.hasTarget } returns false
        every { client.targetBaseUrl } returns ""
        promotes(mapOf(FamilyKey.PIPELINE to listOf("p1")), answer = run(PromotionRun.STATE_COMPLETED))
        val token = tokenOf(press(selections = listOf("pipeline|p1")))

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
