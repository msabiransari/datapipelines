package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DesignReceiveFence
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.api.ApiExceptionHandler
import co.datapipelines.web.pages.EnrolledWriterRig
import co.datapipelines.web.pages.StatementTap
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.nio.file.Path
import java.util.UUID

/**
 * #1349 A2 (original lines 231 to 247, 275) through the receiver's real entries on an enrolled installation, with the
 * production lock guard. A page or shape step settles one witnessed operation; a held (409 page.recovery_hold), pending or
 * unreadable (503 page.unavailable) workspace refuses before the first ordinary or staged lookup, and the inventory withholds
 * its whole answer. A step of another family is not checked against Pages continuity. After every case the probe proves that no
 * witness read ran inside a metadata transaction.
 */
class PromotionContinuityPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = StatementTap(SharedPostgres.dataSource())
    private lateinit var enrolled: EnrolledWriterRig
    private lateinit var rig: EnrolledReceiverRig

    @BeforeEach
    fun enroll() {
        enrolled = EnrolledWriterRig(root, JdbcTemplate(source), TransactionTemplate(DataSourceTransactionManager(source)))
        rig = EnrolledReceiverRig(source, enrolled)
    }

    @AfterEach
    fun `no witness read held a metadata transaction`() {
        SecurityContextHolder.clearContext()
        enrolled.probe.insideTransaction shouldBe 0
    }

    @Test
    fun `a fresh shape step and a fresh page step each settle once and store their release`() {
        val shapeStep = rig.designStep(EnrolledReceiverRig.shape, stamp = rig.stamp())
        push(shapeStep)
        enrolled.committed(rig.workspace) shouldBe 1L
        enrolled.state(rig.workspace) shouldBe WorkspacePrefix.State.READY
        stored(EnrolledReceiverRig.shape) shouldBe true
        val stamp = rig.stamp()
        stamp shouldNotBe null
        push(rig.designStep(EnrolledReceiverRig.recordPage(), stamp = stamp))
        enrolled.committed(rig.workspace) shouldBe 2L
        enrolled.state(rig.workspace) shouldBe WorkspacePrefix.State.READY
        stored(EnrolledReceiverRig.recordPage()) shouldBe true
        enrolled.outcomes(rig.workspace) shouldBe listOf("COMMITTED", "COMMITTED")
        rig.count("promotion_receipt") shouldBe 2L
        rig.stamp() shouldNotBe null
    }

    @Test
    fun `a step of another family is saved on a ready, a held and a pending workspace without a witness read`() {
        push(rig.designStep(EnrolledReceiverRig.shape))
        enrolled.probe.reset()
        push(rig.pipelineStep("shared/ready_${tag()}"))
        val pending = enrolled.pending(rig.workspace)
        push(rig.pipelineStep("shared/pending_${tag()}"))
        enrolled.peer.observe(enrolled.scope(rig.workspace)).pending shouldBe pending
        enrolled.recover(pending)
        enrolled.hold(rig.workspace)
        push(rig.pipelineStep("shared/held_${tag()}"))
        enrolled.probe.reads shouldBe 0
        rig.count("pipelines") shouldBe 3L
    }

    @Test
    fun `a held workspace refuses every page step before a lookup, and replays the receipt of a step it already saved`() {
        val saved = rig.designStep(EnrolledReceiverRig.page())
        val receipt = push(saved)
        val head = enrolled.hold(rig.workspace).let { enrolled.head() }
        val steps =
            listOf(
                rig.designStep(EnrolledReceiverRig.page(), step = 2),
                rig.designStep(EnrolledReceiverRig.page("Another title")),
                rig.designStep(EnrolledReceiverRig.recordPage()),
                rig.designStep(EnrolledReceiverRig.shape),
            )
        source.clear()
        for (step in steps) refused(step) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        source.designStatements() shouldBe emptyList()
        push(saved) shouldBe receipt
        source.designStatements() shouldBe emptyList()
        enrolled.head() shouldBe head
        rig.count("promotion_receipt") shouldBe 1L
        rig.count("pages") shouldBe 1L
        rig.count("shapes") shouldBe 0L
        rig.count("promotion_staged_version") shouldBe 0L
    }

    /** #1431: the record of an interrupted first use refuses like a reservation does, before any design row is read. */
    @Test
    fun `a recorded first use refuses the inventory, a lookup and a fresh page step with 503 and saves other families`() {
        for (step in listOf(WitnessKind.MEMBERSHIP, WitnessKind.RESERVE)) {
            val round = EnrolledReceiverRig(source, enrolled)
            enrolled.interrupted(round.workspace, step)
            val head = enrolled.head()
            val push = round.designStep(EnrolledReceiverRig.page())
            source.clear()
            refusal { round.receiver.applyPush(push, round.peer) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            refusal { round.inventory.inventoryOf(round.workspaceName) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            refusal { lookup(push, round) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            source.designStatements() shouldBe emptyList()
            round.receiver.applyPush(round.pipelineStep("shared/first_use_${tag()}"), round.peer)
            round.count("pipelines") shouldBe 1L
            round.count("site_operations") shouldBe 0L
            enrolled.head() shouldBe head

            enrolled.resume(round.workspace)
            round.receiver.applyPush(push, round.peer)
            enrolled.outcomes(round.workspace) shouldBe listOf("CANCELLED", "COMMITTED")
            round.count("pages") shouldBe 1L
        }
    }

    /** A receipt written before the server was enrolled answers its own retry, whatever the witness says about the workspace. */
    @Test
    fun `an exact retry of a page step saved before enrollment returns its receipt and touches no design row`() {
        val stock = EnrolledReceiverRig(source, null)
        val saved = stock.designStep(EnrolledReceiverRig.page(), stamp = stock.stamp())
        val receipt = stock.receiver.applyPush(saved, stock.peer)
        val same = EnrolledReceiverRig(source, enrolled, stock.workspace)
        val head = enrolled.head()

        fun retried() {
            source.clear()
            same.receiver.applyPush(saved, stock.peer) shouldBe receipt
            source.designStatements() shouldBe emptyList()
        }
        retried()
        enrolled.head() shouldBe head
        enrolled.interrupted(same.workspace, WitnessKind.MEMBERSHIP)
        retried()
        refusal { same.receiver.applyPush(same.designStep(EnrolledReceiverRig.page(), step = 2), same.peer) } shouldBe
            PagesErrorCodes.PAGE_UNAVAILABLE
        enrolled.head() shouldBe head
        same.count("promotion_receipt") shouldBe 1L
        same.count("pages") shouldBe 1L
        same.count("site_operations") shouldBe 0L
    }

    @Test
    fun `the same conflicting and unresolved steps answer their own refusals on a ready workspace`() {
        push(rig.designStep(EnrolledReceiverRig.page()))
        refused(rig.designStep(EnrolledReceiverRig.page("Another title"))) shouldBe PagesErrorCodes.PAGE_CONFLICT
        refused(rig.designStep(EnrolledReceiverRig.recordPage())) shouldNotBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        enrolled.state(rig.workspace) shouldBe WorkspacePrefix.State.READY
        rig.count("promotion_receipt") shouldBe 1L
    }

    /** The route itself, over its production mapping and advice; the peer key filter has its own suite. */
    @Test
    fun `the push route answers the receipt, 409 on a held workspace and 503 on a pending one`() {
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(rig.peer, null, emptyList())
        val controller = PromotionController(rig.inventory, rig.receiver, mockk())
        val mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(ApiExceptionHandler()).build()

        fun answer(step: PromotionWire.PushStep): MockHttpServletResponse =
            mvc
                .post("/api/v1/promotion/push") {
                    contentType = MediaType.APPLICATION_JSON
                    content = PromotionWireParser.EXACT_STRICT_MAPPER.writeValueAsBytes(step)
                }.andReturn()
                .response

        fun refusedWith(
            status: Int,
            code: String,
            step: PromotionWire.PushStep,
        ) {
            val response = answer(step)
            response.status shouldBe status
            val error = PromotionWireParser.EXACT_STRICT_MAPPER.readTree(response.contentAsByteArray).path("error")
            error.path("code").asText() shouldBe code
        }
        val saved = answer(rig.designStep(EnrolledReceiverRig.shape))
        saved.status shouldBe 200
        enrolled.committed(rig.workspace) shouldBe 1L
        val pending = enrolled.pending(rig.workspace)
        refusedWith(503, PagesErrorCodes.PAGE_UNAVAILABLE, rig.designStep(EnrolledReceiverRig.page()))
        enrolled.recover(pending)
        enrolled.hold(rig.workspace)
        refusedWith(409, PagesErrorCodes.PAGE_RECOVERY_HOLD, rig.designStep(EnrolledReceiverRig.page()))
        rig.count("pages") shouldBe 0L
        rig.count("promotion_receipt") shouldBe 1L
    }

    @Test
    fun `a pending or unreadable workspace refuses a page step with 503 before a lookup`() {
        push(rig.designStep(EnrolledReceiverRig.page()))
        val conflicting = rig.designStep(EnrolledReceiverRig.page("Another title"))
        val pending = enrolled.pending(rig.workspace)
        source.clear()
        refused(conflicting) shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        source.designStatements() shouldBe emptyList()
        enrolled.peer.observe(enrolled.scope(rig.workspace)).pending shouldBe pending
        enrolled.recover(pending)
        enrolled.probe.failure = IOException("the journal cannot be read")
        refused(conflicting) shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        enrolled.probe.failure = null
        refused(conflicting) shouldBe PagesErrorCodes.PAGE_CONFLICT
        source.designStatements() shouldNotBe emptyList<String>()
    }

    @Test
    fun `the inventory answers a ready workspace and withholds everything from a held, pending or unreadable one`() {
        val step = rig.designStep(EnrolledReceiverRig.page())
        push(step)
        rig.inventory
            .inventoryOf(rig.workspaceName)
            .families
            .getValue("page")
            .storedReleases.size shouldBe 1
        lookup(step).receipt shouldNotBe null
        val pending = enrolled.pending(rig.workspace)
        bothRefuse(step, PagesErrorCodes.PAGE_UNAVAILABLE)
        enrolled.recover(pending)
        enrolled.probe.failure = IOException("the journal cannot be read")
        bothRefuse(step, PagesErrorCodes.PAGE_UNAVAILABLE)
        enrolled.probe.failure = null
        enrolled.hold(rig.workspace)
        bothRefuse(step, PagesErrorCodes.PAGE_RECOVERY_HOLD)
    }

    @Test
    fun `a hold placed after the pin and before the revalidation withholds the answer`() {
        val step = rig.designStep(EnrolledReceiverRig.page())
        push(step)
        // A pin reads the witness twice; the third read is the first of the revalidation, after the snapshot closed.
        enrolled.probe.reset()
        enrolled.probe.onRead = { if (it == 3) enrolled.hold(rig.workspace) }
        refusal { rig.inventory.inventoryOf(rig.workspaceName) } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        enrolled.probe.reads shouldBe 3
    }

    @Test
    fun `a hold placed after the pin of a receipt lookup withholds the receipt`() {
        val step = rig.designStep(EnrolledReceiverRig.page())
        push(step)
        enrolled.probe.reset()
        enrolled.probe.onRead = { if (it == 3) enrolled.hold(rig.workspace) }
        refusal { lookup(step) } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
    }

    @Test
    fun `a stock server saves the same steps and answers its inventory with no witness`() {
        val stock = EnrolledReceiverRig(source, null)
        stock.receiver.applyPush(stock.designStep(EnrolledReceiverRig.shape, stamp = stock.stamp()), stock.peer)
        stock.receiver.applyPush(stock.designStep(EnrolledReceiverRig.recordPage(), stamp = stock.stamp()), stock.peer)
        stock.count("promotion_receipt") shouldBe 2L
        stock.count("site_operations") shouldBe 0L
        enrolled.probe.reads shouldBe 0
    }

    /** The first reproduction case of the landing review, with its assertions unchanged. */
    @Test
    fun `the retained read inside the receive fence answers instead of refusing itself`() {
        val exposure =
            DesignReceiveFence(rig.writer).around(rig.workspace, BuiltInPromotableFamilies.SHAPE.key) {
                rig.inventory.retainedUnderLock(rig.workspace, BuiltInPromotableFamilies.SHAPE.key) != null
            }
        exposure shouldBe true
        enrolled.state(rig.workspace) shouldBe WorkspacePrefix.State.READY
    }

    private fun push(step: PromotionWire.PushStep) = rig.receiver.applyPush(step, rig.peer)

    private fun refused(step: PromotionWire.PushStep): String = refusal { push(step) }

    private fun refusal(call: () -> Any): String = shouldThrow<DatapipelinesException> { call() }.code

    private fun lookup(
        step: PromotionWire.PushStep,
        at: EnrolledReceiverRig = rig,
    ): PromotionWire.InventoryLookup =
        at.inventory.inventoryWithReceipt(at.workspaceName, UUID.fromString(step.operationId), step.stepId, at.peer)

    private fun bothRefuse(
        step: PromotionWire.PushStep,
        code: String,
    ) {
        refusal { rig.inventory.inventoryOf(rig.workspaceName) } shouldBe code
        refusal { lookup(step) } shouldBe code
    }

    /** Read back on a connection of its own, through the family's storage. */
    private fun stored(design: PortableDesign): Boolean {
        val family = if (design.pins.isEmpty() && design.name == EnrolledReceiverRig.shape.name) rig.shapes else rig.pages
        val scope = OwnerScope.Workspace(rig.workspace)
        val key = family.identity(scope, design)
        return family.storage.readReleased(scope, key, design.version)?.digest == design.digest &&
            family.storage.findPointer(scope, key)?.currentVersion == design.version
    }

    private fun tag() = UUID.randomUUID().toString().take(8)
}
