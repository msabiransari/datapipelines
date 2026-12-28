package co.datapipelines.application.pages

import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.io.IOException
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID

/**
 * The sweep over interrupted first uses (#1431): each step of one starts a new age, a restarted sweep knows no age, and a
 * fault, a moving head or a hold inside the sweep's own steps defers that workspace alone and loses nothing it had reached.
 */
class FirstUsePagesRecoverySweepPostgresTest {
    @TempDir
    lateinit var root: Path
    private lateinit var rig: FirstUseRig

    @BeforeEach
    fun enroll() {
        rig = FirstUseRig(root)
    }

    @AfterEach
    fun close() = rig.close()

    @Test
    fun `a first use that advanced between two sightings starts a new age while its unchanged twin is recovered`() {
        val workspaces = List(4) { rig.base.workspace() }.sortedBy(UUID::toString)
        workspaces.take(2).forEach { rig.base.change(it, null) }
        val (advancing, unchanged) = workspaces.drop(2)
        val operations = listOf(advancing, unchanged).associateWith { rig.stopped(it, Stopped.RECORDED) }
        val sweep = rig.sweep(batch = 2)
        sweep.tick() shouldBe report(scanned = 2)
        rig.tick(sweep, STEP) shouldBe report(scanned = 2, awaiting = 2)
        rig.join(advancing)
        rig.tick(sweep, STEP) shouldBe report(scanned = 0)
        rig.tick(sweep, STEP) shouldBe report(scanned = 2)
        rig.tick(sweep, STEP) shouldBe report(scanned = 2, awaiting = 1, recovered = 1)
        cancelled(unchanged, operations.getValue(unchanged))
        rig.receipts(advancing) shouldBe emptyList()
        rig.recorded(advancing) shouldBe operations.getValue(advancing)
        rig.tick(sweep, STEP) shouldBe report(scanned = 0)
        rig.tick(sweep, STEP) shouldBe report(scanned = 2)
        rig.tick(sweep, STEP) shouldBe report(scanned = 2, recovered = 1)
        cancelled(advancing, operations.getValue(advancing))
    }

    @Test
    fun `a restarted sweep forgets every sighting and waits its own minimum age`() {
        val ids = List(2) { rig.base.workspace() }
        val operations = ids.associateWith { rig.stopped(it, Stopped.RECORDED) }
        rig.sweep().tick() shouldBe report(scanned = 2, awaiting = 2)
        val restarted = rig.sweep()
        rig.tick(restarted, FirstUseRig.AGE * 2) shouldBe report(scanned = 2, awaiting = 2)
        rig.tick(restarted, FirstUseRig.AGE - 1) shouldBe report(scanned = 2, awaiting = 2)
        ids.forEach { rig.receipts(it) shouldBe emptyList() }
        rig.tick(restarted, 1) shouldBe report(scanned = 2, recovered = 2)
        ids.forEach { cancelled(it, operations.getValue(it)) }
    }

    /** The sweep's own steps of a first use that stopped at its record. */
    enum class Step { MEMBERSHIP, RESERVE, CANCELLATION }

    @ParameterizedTest
    @MethodSource("faults")
    fun `a fault in one step of the sweep defers that workspace, keeps what it reached and finishes later`(
        step: Step,
        fault: () -> Exception,
    ) {
        val broken = rig.base.workspace()
        val healthy = rig.base.workspace()
        val operation = rig.stopped(broken, Stopped.RECORDED)
        val sibling = rig.stopped(healthy, Stopped.RECORDED)
        val sweep = rig.sweep()
        sweep.tick() shouldBe report(scanned = 2, awaiting = 2)
        plant(step, broken, fault)

        rig.tick(sweep) shouldBe report(scanned = 2, recovered = 1, deferred = 1)

        cancelled(healthy, sibling)
        val reached = rig.base.prefix(broken)
        reached.joined shouldBe (step != Step.MEMBERSHIP)
        reached.pending?.operationId shouldBe operation.takeIf { step == Step.CANCELLATION }
        rig.recorded(broken) shouldBe operation
        rig.receipts(broken) shouldBe emptyList()

        rig.clearSeams()
        rig.tick(sweep) shouldBe report(scanned = 2, awaiting = 1)
        rig.tick(sweep) shouldBe report(scanned = 2, recovered = 1)
        cancelled(broken, operation)
        rig.attempted(broken, WitnessKind.MEMBERSHIP) shouldBe if (step == Step.MEMBERSHIP) 2 else 1
        rig.tick(sweep) shouldBe report(scanned = 2)
    }

    private fun plant(
        step: Step,
        broken: UUID,
        fault: () -> Exception,
    ) {
        if (step != Step.CANCELLATION) {
            rig.beforeAppend = { id, kind -> if (id == broken && kind.name == step.name) throw fault() }
            return
        }
        rig.afterAppend = { id, kind ->
            if (id == broken && kind == WitnessKind.RESERVE) {
                rig.transactions.before = {
                    rig.transactions.before = {}
                    throw fault()
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(WitnessKind::class, names = ["MEMBERSHIP", "RESERVE"])
    fun `a head that keeps moving under one first use defers it after three attempts while its sibling is recovered`(kind: WitnessKind) {
        val churned = rig.base.workspace()
        val healthy = rig.base.workspace()
        val operation = rig.stopped(churned, Stopped.RECORDED)
        val sibling = rig.stopped(healthy, Stopped.RECORDED)
        val sweep = rig.sweep()
        sweep.tick()
        rig.beforeAppend = { id, attempted -> if (id == churned && attempted == kind) rig.move() }

        rig.tick(sweep) shouldBe report(scanned = 2, recovered = 1, deferred = 1)

        rig.attempted(churned, kind) shouldBe WorkspaceSettlement.MAX_HEAD_ATTEMPTS
        cancelled(healthy, sibling)
        rig.recorded(churned) shouldBe operation
        rig.receipts(churned) shouldBe emptyList()
        rig.clearSeams()
        rig.tick(sweep) shouldBe report(scanned = 2, awaiting = 1)
        rig.tick(sweep) shouldBe report(scanned = 2, recovered = 1)
        cancelled(churned, operation)
    }

    @ParameterizedTest
    @EnumSource(WitnessKind::class, names = ["MEMBERSHIP", "RESERVE"])
    fun `a moved head over a changed fence defers the first use once while its sibling is recovered`(kind: WitnessKind) {
        defersUnder(kind) { rig.refence(it, fence = 2) }
    }

    @ParameterizedTest
    @EnumSource(WitnessKind::class, names = ["MEMBERSHIP", "RESERVE"])
    fun `a moved head over a workspace that became dirty under the same operation defers it once`(kind: WitnessKind) {
        defersUnder(kind) { rig.dirty(it) }
    }

    /**
     * On the aged tick, at the first [kind] append of the target, another workspace moves the head and another process makes
     * [change] to the target's record, its operation kept: the target is deferred after that one attempt and stays where the
     * change left it, and its healthy sibling is recovered in the same tick.
     */
    private fun defersUnder(
        kind: WitnessKind,
        change: (UUID) -> Unit,
    ) {
        val target = rig.base.workspace()
        val healthy = rig.base.workspace()
        val operation = rig.stopped(target, Stopped.RECORDED)
        val sibling = rig.stopped(healthy, Stopped.RECORDED)
        val sweep = rig.sweep()
        sweep.tick() shouldBe report(scanned = 2, awaiting = 2)
        var before: List<Any?> = emptyList()
        var injected: List<Any?> = emptyList()
        rig.beforeAppend = { id, attempted ->
            if (id == target && attempted == kind && rig.attempted(target, kind) == 1) {
                before = rig.position(target)
                rig.move()
                change(target)
                injected = rig.position(target)
            }
        }

        rig.tick(sweep) shouldBe report(scanned = 2, recovered = 1, deferred = 1)

        injected shouldNotBe before
        rig.attempted(target, kind) shouldBe 1
        rig.attempted(target, WitnessKind.RESERVE) shouldBe if (kind == WitnessKind.RESERVE) 1 else 0
        rig.position(target) shouldBe injected
        rig.recorded(target) shouldBe operation
        rig.receipts(target) shouldBe emptyList()
        cancelled(healthy, sibling)
        rig.effects shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stopped::class)
    fun `a hold before the sweep's recovery is admitted leaves the record and defers once`(from: Stopped) {
        val id = rig.base.workspace()
        val operation = rig.stopped(id, from)
        val sweep = rig.sweep()
        sweep.tick() shouldBe report(scanned = 1, awaiting = 1)
        // From a reservation the visit itself is the first observation and the admission of its recovery the second.
        if (from == Stopped.RESERVED) holdAtObservation(2) else afterReservation { holdAtObservation(1) }

        rig.tick(sweep) shouldBe report(scanned = 1, deferred = 1)

        rig.recorded(id) shouldBe operation
        rig.marker(id) shouldBe (0L to 0L)
        rig.receipts(id) shouldBe emptyList()
        staysHeld(id, operation, sweep)
    }

    @ParameterizedTest
    @EnumSource(Stopped::class)
    fun `a hold after the sweep's recovery is admitted keeps its cancellation and never settles it`(from: Stopped) {
        val id = rig.base.workspace()
        val operation = rig.stopped(id, from)
        val sweep = rig.sweep()
        sweep.tick()
        val inTransaction = { rig.transactions.beforeCommit = { rig.transactions.beforeCommit = {}.also { closed = rig.hold(id) } } }
        if (from == Stopped.RESERVED) inTransaction() else afterReservation(inTransaction)

        rig.tick(sweep) shouldBe report(scanned = 1, deferred = 1)

        rig.recorded(id) shouldBe null
        rig.marker(id) shouldBe (1L to 0L)
        rig.receipts(id) shouldBe listOf("CANCELLED" to operation)
        staysHeld(id, operation, sweep)
    }

    private lateinit var closed: WorkspacePrefix

    private fun holdAtObservation(ordinal: Int) {
        var observed = 0
        rig.beforeObserve = { if (++observed == ordinal) closed = rig.hold(it) }
    }

    private fun afterReservation(act: () -> Unit) {
        rig.afterAppend = { _, kind -> if (kind == WitnessKind.RESERVE) act() }
    }

    /** The hold and the reservation it covers are the last word: nothing is appended behind it and a peer starts into it. */
    private fun staysHeld(
        id: UUID,
        operation: UUID,
        sweep: PagesRecoverySweep,
    ) {
        rig.clearSeams()
        closed.holdGeneration shouldNotBe null
        closed.pending?.operationId shouldBe operation
        val receipts = rig.receipts(id)
        rig.base.start()
        shouldThrow<DatapipelinesException> { rig.base.continuity.pin(id) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        repeat(3) { rig.tick(sweep) shouldBe report(scanned = 1) }
        rig.witnessed(rig.base.prefix(id)) shouldBe rig.witnessed(closed)
        rig.receipts(id) shouldBe receipts
        rig.base.name(id) shouldBe "Before"
    }

    /** Settled at one with the recorded operation, and the workspace takes its next change at two. */
    private fun cancelled(
        id: UUID,
        operation: UUID,
    ) {
        rig.receipts(id) shouldBe listOf("CANCELLED" to operation)
        rig.recorded(id) shouldBe null
        rig.marker(id) shouldBe (1L to 0L)
        val settled = rig.base.prefix(id)
        settled.state shouldBe WorkspacePrefix.State.READY
        settled.markers?.metadata?.committedSequence shouldBe 1L
        rig.base.name(id) shouldBe "Before"
    }

    private fun report(
        scanned: Int,
        awaiting: Int = 0,
        recovered: Int = 0,
        deferred: Int = 0,
    ) = PagesRecoveryReport(true, scanned, awaiting, recovered, deferred)

    private companion object {
        /** One tick; four of them cover the minimum age only for what was seen three batches ago. */
        const val STEP = 10L

        @JvmStatic
        fun faults(): List<Arguments> =
            Step.entries.flatMap { step ->
                listOf<() -> Exception>({ IOException("injected") }, { SQLException("injected") }).map { Arguments.of(step, it) }
            }
    }
}
