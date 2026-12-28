package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.ContinuityHold
import co.datapipelines.pages.OperationOutcome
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
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.util.UUID

/**
 * The races of one first use (#1431): another initializer, a head that other workspaces move, and a hold at every step. A
 * marker row that is gone is never written again, and a marker that the previous schema left at zero is an ordinary member.
 */
class FirstUseWorkspaceSettlementPostgresTest {
    @TempDir
    lateinit var root: Path
    private lateinit var rig: FirstUseRig
    private lateinit var workspace: UUID

    @BeforeEach
    fun enroll() {
        rig = FirstUseRig(root)
        workspace = rig.base.workspace()
    }

    @AfterEach
    fun close() = rig.close()

    @Test
    fun `a reservation whose marker row is gone is never recovered over a new one`() {
        val twin = rig.base.workspace()
        val lost = rig.base.reserve(workspace)
        val kept = rig.base.reserve(twin)
        SharedPostgres.ownerJdbc.update("DELETE FROM public.site_continuity WHERE workspace_id = ?", workspace) shouldBe 1
        val head = rig.base.witness.head()

        shouldThrow<ContinuityHold> { rig.settlement.recover(lost) }

        rows(workspace) shouldBe 0
        rig.receipts(workspace) shouldBe emptyList()
        rig.base.prefix(workspace).pending shouldBe lost
        rig.base.witness.head() shouldBe head

        rig.settlement.recover(kept).outcome shouldBe OperationOutcome.CANCELLED
        rig.base.prefix(twin).state shouldBe WorkspacePrefix.State.READY
        rig.marker(twin) shouldBe (1L to 0L)
        rig.receipts(twin) shouldBe listOf("CANCELLED" to kept.operationId)
    }

    @Test
    fun `a member that the previous schema confirmed at zero reserves, commits and cancels like any other`() {
        rig.confirmedZero(workspace)
        rig.continuity.pin(workspace).ready shouldNotBe null
        rig.change(workspace) shouldBe "done"
        rig.marker(workspace) shouldBe (1L to 1L)
        rig.receipts(workspace).map { it.first } shouldBe listOf("COMMITTED")

        val other = rig.base.workspace()
        rig.confirmedZero(other)
        shouldThrow<IllegalStateException> { rig.change(other) { error("before commit") } }
        rig.marker(other) shouldBe (1L to 0L)
        rig.receipts(other).map { it.first } shouldBe listOf("CANCELLED")
        rig.base.name(other) shouldBe "Before"
        rig.attempted(workspace, WitnessKind.MEMBERSHIP) shouldBe 0
    }

    @Test
    fun `an initializer that finishes first leaves the other one refused, and its retry is the second change`() {
        var transactions = 0
        rig.transactions.before = {
            // The preview is the first transaction and the record is the second.
            if (++transactions == RECORDING) rig.base.change(workspace, null)
        }
        refused { rig.change(workspace) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        rig.attempts shouldBe emptyList()
        rig.effects shouldBe 0
        rig.marker(workspace) shouldBe (1L to 1L)
        rig.clearSeams()
        rig.change(workspace) shouldBe "done"
        rig.marker(workspace) shouldBe (2L to 2L)
    }

    @ParameterizedTest
    @EnumSource(Stopped::class)
    fun `an initializer that is still running refuses the other one at every step and commits itself`(at: Stopped) {
        val other = mutableListOf<String>()
        val attempt = { other += refused { rig.base.change(workspace, null) } }
        val before = mapOf(Stopped.RECORDED to WitnessKind.MEMBERSHIP, Stopped.JOINED to WitnessKind.RESERVE)
        rig.beforeAppend = { _, kind -> if (before[at] == kind) attempt() }
        rig.afterAppend = { _, kind -> if (at == Stopped.RESERVED && kind == WitnessKind.RESERVE) attempt() }
        rig.change(workspace) shouldBe "done"
        other shouldBe listOf(PagesErrorCodes.PAGE_UNAVAILABLE)
        rig.marker(workspace) shouldBe (1L to 1L)
        rig.attempted(workspace, WitnessKind.MEMBERSHIP) shouldBe 1
        rig.base
            .change(workspace, null)
            .metadata.committedSequence shouldBe 2L
    }

    @ParameterizedTest
    @EnumSource(WitnessKind::class, names = ["MEMBERSHIP", "RESERVE"])
    fun `one move of the head costs a first use one more attempt`(kind: WitnessKind) {
        moving(kind, times = 1)
        rig.change(workspace) shouldBe "done"
        rig.attempted(workspace, kind) shouldBe 2
        rig.marker(workspace) shouldBe (1L to 1L)
        rig.receipts(workspace).map { it.first } shouldBe listOf("COMMITTED")
        rig.base.name(workspace) shouldBe "After"
    }

    @ParameterizedTest
    @EnumSource(WitnessKind::class, names = ["MEMBERSHIP", "RESERVE"])
    fun `a head that keeps moving refuses a first use after three attempts and leaves its record`(kind: WitnessKind) {
        moving(kind, times = Int.MAX_VALUE)
        refused { rig.change(workspace) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        rig.attempted(workspace, kind) shouldBe WorkspaceSettlement.MAX_HEAD_ATTEMPTS
        WorkspaceSettlement.MAX_HEAD_ATTEMPTS shouldBe 3
        rig.base.prefix(workspace).joined shouldBe (kind == WitnessKind.RESERVE)
        rig.recorded(workspace) shouldNotBe null
        rig.receipts(workspace) shouldBe emptyList()
        rig.base.name(workspace) shouldBe "Before"
        rig.effects shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(WitnessKind::class, names = ["MEMBERSHIP", "RESERVE"])
    fun `a moved head over a changed fence stops the first use before another append`(kind: WitnessKind) {
        stopsUnder(kind) { rig.refence(workspace, fence = 2) }
    }

    @ParameterizedTest
    @EnumSource(WitnessKind::class, names = ["MEMBERSHIP", "RESERVE"])
    fun `a moved head over a workspace that became dirty under the same operation stops the first use`(kind: WitnessKind) {
        stopsUnder(kind) { rig.dirty(workspace) }
    }

    /**
     * At the first [kind] append another workspace moves the head and another process makes [change] to this record, its
     * operation kept: the writer answers 503 after that one attempt, and both stores stay where the change left them.
     */
    private fun stopsUnder(
        kind: WitnessKind,
        change: () -> Unit,
    ) {
        var before: List<Any?> = emptyList()
        var injected: List<Any?> = emptyList()
        rig.beforeAppend = { id, attempted ->
            if (id == workspace && attempted == kind && rig.attempted(workspace, kind) == 1) {
                before = rig.position(workspace)
                rig.move()
                change()
                injected = rig.position(workspace)
            }
        }
        val refusal = runCatching { rig.change(workspace) }.exceptionOrNull()
        injected shouldNotBe before
        rig.attempted(workspace, kind) shouldBe 1
        rig.attempted(workspace, WitnessKind.RESERVE) shouldBe if (kind == WitnessKind.RESERVE) 1 else 0
        (refusal as? DatapipelinesException)?.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        rig.position(workspace) shouldBe injected
        rig.receipts(workspace) shouldBe emptyList()
        rig.effects shouldBe 0
    }

    /** Where a hold lands in a running first use whose effect it must stop. */
    enum class Early { RECORDING, MEMBERSHIP, RESERVE, ADMITTED, WRITING }

    @ParameterizedTest
    @EnumSource(Early::class)
    fun `a hold before the write is admitted leaves the record and no receipt`(at: Early) {
        plant(at)
        refused { rig.change(workspace) } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        val held = held()
        held.joined shouldBe (at > Early.MEMBERSHIP)
        (held.pending != null) shouldBe (at > Early.RESERVE)
        held.pending?.operationId shouldBe rig.recorded(workspace).takeIf { at > Early.RESERVE }
        rig.recorded(workspace) shouldNotBe null
        rig.marker(workspace) shouldBe (0L to 0L)
        rig.receipts(workspace) shouldBe emptyList()
        rig.effects shouldBe 0
        rig.base.name(workspace) shouldBe "Before"
        startsHeld()
    }

    private fun plant(at: Early) {
        when (at) {
            Early.RECORDING -> {
                var transactions = 0
                rig.transactions.beforeCommit = { if (++transactions == RECORDING) close(workspace) }
            }

            Early.MEMBERSHIP -> {
                rig.beforeAppend = { id, kind -> if (kind == WitnessKind.MEMBERSHIP) close(id) }
            }

            Early.RESERVE -> {
                rig.beforeAppend = { id, kind -> if (kind == WitnessKind.RESERVE) close(id) }
            }

            Early.ADMITTED -> {
                afterReservation(observation = 1)
            }

            Early.WRITING -> {
                afterReservation(observation = 2)
            }
        }
    }

    /** Where a hold lands after the write was admitted: its transaction may still commit, and nothing may settle. */
    enum class Late { COMMITTING, FINISHING }

    @ParameterizedTest
    @EnumSource(Late::class)
    fun `a hold after the write is admitted keeps its committed effect and never settles it`(at: Late) {
        if (at == Late.FINISHING) afterReservation(observation = 3)
        refused { rig.change(workspace) { if (at == Late.COMMITTING) close(workspace) } } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        val pending = checkNotNull(held().pending)
        rig.recorded(workspace) shouldBe null
        rig.marker(workspace) shouldBe (1L to 1L)
        rig.receipts(workspace) shouldBe listOf("COMMITTED" to pending.operationId)
        rig.effects shouldBe 1
        rig.base.name(workspace) shouldBe "After"
        startsHeld()
    }

    private lateinit var closed: WorkspacePrefix

    private fun close(id: UUID) {
        closed = rig.hold(id)
    }

    /** The hold lands before the given observation of this workspace after its reservation landed. */
    private fun afterReservation(observation: Int) {
        var observed = 0
        rig.afterAppend = { _, kind ->
            if (kind == WitnessKind.RESERVE) rig.beforeObserve = { if (++observed == observation) close(it) }
        }
    }

    /** Exactly the hold that was planted: nothing was appended behind it. */
    private fun held(): WorkspacePrefix {
        rig.clearSeams()
        val now = rig.base.prefix(workspace)
        now.state shouldBe WorkspacePrefix.State.HELD
        now.holdGeneration shouldNotBe null
        rig.witnessed(now) shouldBe rig.witnessed(closed)
        return now
    }

    private fun startsHeld() {
        rig.base.start()
        refused { rig.base.continuity.pin(workspace) } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        refused { rig.change(workspace) } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        val sweep = rig.sweep()
        repeat(3) { rig.tick(sweep) shouldBe PagesRecoveryReport(true, 1, 0, 0, 0) }
        rig.witnessed(rig.base.prefix(workspace)) shouldBe rig.witnessed(closed)
    }

    private fun moving(
        kind: WitnessKind,
        times: Int,
    ) {
        var left = times
        rig.beforeAppend = { _, attempted -> if (attempted == kind && left-- > 0) rig.move() }
    }

    private fun refused(command: () -> Any): String = shouldThrow<DatapipelinesException> { command() }.code

    private fun rows(id: UUID): Int =
        checkNotNull(rig.base.jdbc.queryForObject("SELECT count(*) FROM site_continuity WHERE workspace_id = ?", Int::class.java, id))

    private companion object {
        /** The transaction of a first use that records it: the preview is the first. */
        const val RECORDING = 2
    }
}
