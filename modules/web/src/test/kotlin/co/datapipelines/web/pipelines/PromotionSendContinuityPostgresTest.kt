package co.datapipelines.web.pipelines

import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.PromotionSendRecord
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.pages.EnrolledWriterRig
import co.datapipelines.web.pages.StatementTap
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.nio.file.Path
import java.util.UUID

/**
 * #1349 A2 (original line 241) through the sender's real entries on an enrolled source: the listing, a press, a resume and the
 * resubmission of an unanswered step. A page or shape release is read only under a Pages pin, and a page or shape step reaches
 * the peer client only after the promoter's authority and that pin were checked again. The plan of every case is the shape,
 * then the page that pins it. After every case the probe proves that no witness read ran inside a metadata transaction.
 */
class PromotionSendContinuityPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = StatementTap(SharedPostgres.dataSource())
    private lateinit var enrolled: EnrolledWriterRig
    private lateinit var sender: EnrolledSenderRig
    private val workspace: UUID get() = sender.home.workspace

    @BeforeEach
    fun enroll() {
        enrolled = EnrolledWriterRig(root, JdbcTemplate(source), TransactionTemplate(DataSourceTransactionManager(source)))
        sender = EnrolledSenderRig(source, enrolled)
        sender.releaseDesigns()
        enrolled.probe.reset()
        source.clear()
    }

    @AfterEach
    fun `no witness read held a metadata transaction`() {
        enrolled.probe.insideTransaction shouldBe 0
    }

    @Test
    fun `a ready source sends the shape and the page, fresh and resumed`() {
        sender.onPush = { step -> if (step.family == PAGE) unreachable() else sender.applied(step) }
        sender.press(EnrolledSenderRig.PAGE).state shouldBe PromotionRun.STATE_STOPPED
        paused(2, setOf(1))
        sender.pushed shouldBe listOf(SHAPE, PAGE)
        sender.onPush = sender::applied
        sender.resume().state shouldBe PromotionRun.STATE_COMPLETED
        sender.pushed shouldBe listOf(SHAPE, PAGE, PAGE)
        sender.record().status shouldBe PromotionSendRecord.STATUS_COMPLETE
        enrolled.probe.reads shouldNotBe 0
    }

    @Test
    fun `a held source refuses the press and the listing before any page or shape is read`() {
        enrolled.hold(workspace)
        refusal { sender.press(EnrolledSenderRig.PAGE) } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        refusal { list() } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        source.designStatements() shouldBe emptyList()
        nothingSent()
    }

    @Test
    fun `a pending or unreadable source refuses the press and the listing with 503 before any page or shape is read`() {
        val pending = enrolled.pending(workspace)
        source.clear()
        refusal { sender.press(EnrolledSenderRig.PAGE) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        refusal { list() } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        source.designStatements() shouldBe emptyList()
        enrolled.recover(pending)
        enrolled.probe.failure = IOException("the journal cannot be read")
        source.clear()
        refusal { sender.press(EnrolledSenderRig.PAGE) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        refusal { list() } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        source.designStatements() shouldBe emptyList()
        nothingSent()
    }

    @Test
    fun `a hold before the first step is handed over leaves the saved operation paused with nothing sent`() {
        beforeHandOver(1) { enrolled.hold(workspace) }
        val refused = shouldThrow<DatapipelinesException> { sender.press(EnrolledSenderRig.PAGE) }
        refused.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        sender.pushed shouldBe emptyList()
        paused(1, emptySet())
        refused.details["operation_id"] shouldBe sender.record().operationId.toString()
        refused.details[PromotionSendFence.PAUSED_STEP] shouldBe 1
        refused.message.orEmpty() shouldContain "Step 1 was not handed to the target"
    }

    @Test
    fun `a hold after the first step was saved keeps its receipt, sends nothing more and stays resumable`() {
        sender.onPush = { step -> sender.applied(step).also { enrolled.hold(workspace) } }
        refusal { sender.press(EnrolledSenderRig.PAGE) } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        sender.pushed shouldBe listOf(SHAPE)
        paused(2, setOf(1))
        val saved = sender.record()
        source.clear()
        refusal { sender.resume() } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        source.designStatements() shouldBe emptyList()
        sender.pushed shouldBe listOf(SHAPE)
        sender.record() shouldBe saved
    }

    @Test
    fun `an unfinished write before the second step answers 503, and the resume sends it once the write is resolved`() {
        lateinit var pending: WorkspaceReservation
        sender.onPush = { step -> sender.applied(step).also { pending = enrolled.pending(workspace) } }
        refusal { sender.press(EnrolledSenderRig.PAGE) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        sender.pushed shouldBe listOf(SHAPE)
        paused(2, setOf(1))
        enrolled.recover(pending)
        sender.onPush = sender::applied
        sender.resume().state shouldBe PromotionRun.STATE_COMPLETED
        sender.pushed shouldBe listOf(SHAPE, PAGE)
        sender.receipts() shouldBe setOf(1, 2)
    }

    @Test
    fun `an unreadable witness before the second step answers 503 and sends nothing more`() {
        sender.onPush = { step -> sender.applied(step).also { enrolled.probe.failure = IOException("the journal cannot be read") } }
        refusal { sender.press(EnrolledSenderRig.PAGE) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        sender.pushed shouldBe listOf(SHAPE)
        paused(2, setOf(1))
    }

    @Test
    fun `a change of the workspace while the press runs is pinned again, and the unchanged saved steps are sent`() {
        sender.onPush = { step -> sender.applied(step).also { if (step.family == SHAPE) enrolled.change(workspace) } }
        beforeHandOver(1) { enrolled.change(workspace) }
        sender.press(EnrolledSenderRig.PAGE).state shouldBe PromotionRun.STATE_COMPLETED
        sender.pushed shouldBe listOf(SHAPE, PAGE)
    }

    @Test
    fun `a workspace that changes at every check answers 503 instead of sending an unproved step`() {
        sender.onPush = { step ->
            // A change before the first read of a pin lands between two pins and never inside one.
            enrolled.probe.reset()
            enrolled.probe.onRead = { if (it % READS_PER_PIN == 1 && atTheLastCheck()) enrolled.change(workspace) }
            sender.applied(step)
        }
        refusal { sender.press(EnrolledSenderRig.PAGE) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        sender.pushed shouldBe listOf(SHAPE)
        paused(2, setOf(1))
    }

    @Test
    fun `a promoter who lost the role sends no further page or shape step`() {
        sender.onPush = { step -> sender.applied(step).also { sender.authorized = false } }
        refusal { sender.press(EnrolledSenderRig.PAGE) } shouldBe AuthErrorCodes.ROLE_REQUIRED
        sender.pushed shouldBe listOf(SHAPE)
        paused(2, setOf(1))
    }

    @Test
    fun `an unanswered step is not sent again from a held source and keeps its pending send`() {
        val saved = unanswered()
        enrolled.hold(workspace)
        source.clear()
        refusal { sender.resume() } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        source.designStatements() shouldBe emptyList()
        sender.pushed shouldBe listOf(SHAPE)
        sender.settlements shouldBe 0
        sender.record() shouldBe saved
    }

    @Test
    fun `a hold between the recheck and the second sending of an unanswered step keeps its pending send`() {
        val saved = unanswered()
        enrolled.probe.onRead = { if (atTheLastCheck()) once { enrolled.hold(workspace) } }
        refusal { sender.resume() } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        sender.pushed shouldBe listOf(SHAPE)
        sender.settlements shouldBe 0
        sender.record() shouldBe saved
    }

    @Test
    fun `an unanswered step is sent again from a ready source, and a found receipt needs no pin`() {
        unanswered()
        sender.onPush = { step -> if (step.family == PAGE) PromotionTargetClient.Pushed.Unknown("no_answer") else sender.applied(step) }
        sender.resume().state shouldBe PromotionRun.STATE_UNKNOWN
        sender.pushed shouldBe listOf(SHAPE, SHAPE, PAGE)
        val record = sender.record()
        record.pendingStep shouldBe 2
        val step = PromotionSendState.decodeStepPushes(record.stepPushesJson)[1].step
        sender.found = PromotionWireParser.EXACT_STRICT_MAPPER.valueToTree(sender.receiptOf(step))
        enrolled.hold(workspace)
        enrolled.probe.reset()
        sender.resume().state shouldBe PromotionRun.STATE_COMPLETED
        sender.pushed shouldBe listOf(SHAPE, SHAPE, PAGE)
        enrolled.probe.reads shouldBe 0
    }

    @Test
    fun `a press of another family is sent from a ready, a held and a pending source without a witness read`() {
        val names = listOf("ready", "held").map { sender.releasePipeline("shared/${it}_${workspace.toString().take(8)}") }
        enrolled.probe.reset()
        source.clear()
        sender.press(FamilyKey.PIPELINE to names[0]).state shouldBe PromotionRun.STATE_COMPLETED
        enrolled.hold(workspace)
        sender.press(FamilyKey.PIPELINE to names[1]).state shouldBe PromotionRun.STATE_COMPLETED
        sender.pushed shouldBe listOf("pipeline", "pipeline")
        enrolled.probe.reads shouldBe 0
        source.designStatements().filterNot { "promotion_staged_version" in it } shouldBe emptyList()
    }

    @Test
    fun `the listing answers a ready source and reads again when the workspace changes under it`() {
        list().familySections.filter { it.candidates.isNotEmpty() }.map { it.familyKey } shouldBe listOf(SHAPE, PAGE)
        var computed = 0
        sender.onInventory = { if (++computed == 1) enrolled.change(workspace) }
        list().hasAnyPromotable shouldBe true
        computed shouldBe 2
        sender.onInventory = { enrolled.change(workspace) }
        refusal { list() } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        sender.onInventory = { enrolled.hold(workspace) }
        refusal { list() } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
    }

    /** The receiver's own hold reaches the sender at the inventory it reads first, or at the receipt lookup of a resume. */
    @Test
    fun `a target that withholds its inventory fails the press before a save and leaves an unanswered step uncertain`() {
        val withheld = DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Workspace admission held")
        sender.onInventory = { throw withheld }
        refusal { sender.press(EnrolledSenderRig.PAGE) } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        nothingSent()
        sender.onInventory = {}
        val saved = unanswered()
        sender.onInventory = { throw withheld }
        sender.resume().state shouldBe PromotionRun.STATE_UNKNOWN
        sender.record() shouldBe saved
        sender.pushed shouldBe listOf(SHAPE)
    }

    @Test
    fun `a stock source lists, sends and resumes the same releases with no witness`() {
        enrolled.probe.reset()
        val stock = EnrolledSenderRig(source, null)
        stock.releaseDesigns()
        stock.service.plan(stock.home.workspace, stock.home.workspaceName).hasAnyPromotable shouldBe true
        stock.onPush = { step -> if (step.family == PAGE) unreachable() else stock.applied(step) }
        stock.press(EnrolledSenderRig.PAGE).state shouldBe PromotionRun.STATE_STOPPED
        stock.onPush = stock::applied
        stock.authorized = false
        stock.resume().state shouldBe PromotionRun.STATE_COMPLETED
        stock.pushed shouldBe listOf(SHAPE, PAGE, PAGE)
        enrolled.probe.reads shouldBe 0
    }

    /** The first step's push got no answer: the record waits on it with intent `send`. */
    private fun unanswered(): PromotionSendRecord {
        sender.onPush = { PromotionTargetClient.Pushed.Unknown("no_answer") }
        sender.press(EnrolledSenderRig.PAGE).state shouldBe PromotionRun.STATE_UNKNOWN
        sender.pushed shouldBe listOf(SHAPE)
        return sender.record().also {
            it.pendingStep shouldBe 1
            it.pendingIntent shouldBe PromotionSendRecord.INTENT_SEND
            it.status shouldBe PromotionSendRecord.STATUS_UNKNOWN
        }
    }

    private fun paused(
        step: Int,
        receipts: Set<Int>,
    ) = withClue("the withheld step is not a pending send, and the operation resumes at it") {
        val record = sender.record()
        record.status shouldBe PromotionSendRecord.STATUS_PAUSED
        record.nextStep shouldBe step
        record.pendingStep shouldBe null
        record.pendingIntent shouldBe null
        sender.receipts() shouldBe receipts
        sender.resumable() shouldBe true
    }

    /** Runs [change] at the first witness read after the operation of [step] steps was saved: the check before the bytes. */
    private fun beforeHandOver(
        step: Int,
        change: () -> Unit,
    ) {
        enrolled.probe.onRead = {
            if (sender.recordOrNull()?.nextStep == step) once(change)
        }
    }

    /**
     * True inside the check just before the bytes. The storage read of a release content pins on its own (it is the shared
     * read of every caller), so a change that merely arrives late could be refused there and leave this check unproved.
     */
    private fun atTheLastCheck(): Boolean {
        val frames = Throwable().stackTrace
        return frames.any { it.className == PromotionSendAdmission::class.java.name && it.methodName == "handOver" } &&
            frames.none { it.className == DesignWriter::class.java.name }
    }

    /** Runs [change] once: the seam is disarmed first. */
    private fun once(change: () -> Unit) {
        enrolled.probe.onRead = {}
        change()
    }

    private fun nothingSent() {
        sender.pushed shouldBe emptyList()
        sender.recordOrNull() shouldBe null
        enrolled.state(workspace) shouldNotBe WorkspacePrefix.State.UNUSED
    }

    private fun list() = sender.service.plan(workspace, sender.home.workspaceName)

    private fun unreachable() = PromotionTargetClient.Pushed.Unreachable("no answer")

    private fun refusal(call: () -> Any): String = shouldThrow<DatapipelinesException> { call() }.code

    private companion object {
        val SHAPE = BuiltInPromotableFamilies.SHAPE.key.wire
        val PAGE = BuiltInPromotableFamilies.PAGE.key.wire
        const val READS_PER_PIN = 2
    }
}
