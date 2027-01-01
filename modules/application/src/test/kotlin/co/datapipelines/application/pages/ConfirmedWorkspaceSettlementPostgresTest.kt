package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.ContinuityHold
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.WitnessHeadChangedException
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.EOFException
import java.io.IOException
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID

/**
 * #1431 C3 (i) to (iii) and (v): one writer commits its site change with revision 11, loses the reply and confirms the
 * change itself (lines L1 to L10). Every act planted at a point of that confirmation is another process of the installation.
 * Each case pins what the writer answers, in how many observations, and what the workspace does next.
 */
class ConfirmedWorkspaceSettlementPostgresTest {
    @TempDir
    lateinit var root: Path

    private var opened: ConfirmationRig? = null
    private val rig: ConfirmationRig get() = opened ?: ConfirmationRig(root).also { opened = it }
    private val workspace: UUID by lazy { rig.workspace() }

    @AfterEach
    fun close() {
        opened?.close()
    }

    // ------------------------------------------------------------------ stable controls

    @Test
    fun `a pending reservation is settled by its own writer in one pass`() {
        confirmed(observations = PASS)
        next(2L, swept = 0)
    }

    /** L7 to L9: the peer settled it before the first look, so the proof is history and one snapshot. */
    @Test
    fun `a settled reservation is proven from history in one bracket`() {
        plant(At.OBSERVE, 1) { rig.sweep() shouldBe 1 }
        confirmed(observations = 2)
        next(2L, swept = 0)
    }

    @Test
    fun `a change without a site revision is confirmed by its null revision`() {
        val shared = rig.workspace()
        rig.change(shared, null)
        rig.lost { rig.shared(setOf(shared)) }.getOrThrow() shouldBe "shared"
        rig.receipts(shared).last().revision shouldBe null
        rig.effects shouldBe 1
    }

    // ------------------------------------------------------------------ (i) somebody else settles or moves the head

    @Test
    fun `L3 a sweep that settles between the first two looks leaves the proof to history`() {
        plant(At.OBSERVE, 2) { rig.sweep() shouldBe 1 }
        confirmed(observations = 3)
        next(2L, swept = 0)
    }

    @ParameterizedTest
    @EnumSource(ConfirmationWitness.Transport::class)
    internal fun `L6 a sweep that settles first refuses the append and history proves the same change`(
        transport: ConfirmationWitness.Transport,
    ) {
        opened = ConfirmationRig(root, transport)
        plant(At.APPEND, 1) { rig.sweep() shouldBe 1 }
        confirmed(observations = PASS + 2)
        refusedBy(transport)
        next(2L, swept = 0)
    }

    @ParameterizedTest
    @EnumSource(ConfirmationWitness.Transport::class)
    internal fun `L6 another workspace's entry refuses the append and the second pass settles`(transport: ConfirmationWitness.Transport) {
        opened = ConfirmationRig(root, transport)
        plant(At.APPEND, 1) { rig.sibling() }
        confirmed(observations = PASS + 1 + PASS)
        refusedBy(transport)
        next(2L, swept = 0)
    }

    @Test
    fun `L6 a head that moves under all three passes is left to the sweep`() {
        (1..WorkspaceSettlement.MAX_HEAD_ATTEMPTS).forEach { plant(At.APPEND, it) { rig.sibling() } }
        refused(observations = (PASS + 1) * WorkspaceSettlement.MAX_HEAD_ATTEMPTS)
        rig.rejection.suppressed.map { it.javaClass } shouldBe listOf(WitnessHeadChangedException::class.java)
        next(2L, swept = 1)
    }

    @Test
    fun `L6 an append that fails over an unchanged head is not tried again`() {
        val failure = IOException("no witness")
        plant(At.APPEND, 1) { throw failure }
        refused(observations = PASS + 1)
        rig.rejection.suppressed.toList() shouldBe listOf(failure)
        next(2L, swept = 1)
    }

    /** The settlement landed, but the prefix it is read back from is retired: nothing may be acknowledged after that. */
    @Test
    fun `L6 a retirement between the settlement and its readback proves nothing`() {
        plant(At.APPENDED, 1) { rig.witness.retire() }
        refused(observations = PASS)
        codes() shouldBe listOf(PagesErrorCodes.PAGE_UNAVAILABLE)
        rig.prefix(workspace).state shouldBe WorkspacePrefix.State.RETIRED
        rig.prefix(workspace).settledOutcome(original) shouldBe OperationOutcome.COMMITTED
    }

    @Test
    fun `L4 a peer that settles and advances before the marker lock leaves the proof to history`() {
        plant(At.TRANSACTION, 1) {
            rig.sweep() shouldBe 1
            rig.change(workspace, 22L)
        }
        confirmed(observations = PASS + 1)
        next(3L, swept = 0)
    }

    @Test
    fun `L9 a peer that advances before the snapshot opens a second bracket`() {
        plant(At.OBSERVE, 1) { rig.sweep() shouldBe 1 }
        plant(At.SNAPSHOT, 1) { rig.change(workspace, 22L) }
        confirmed(observations = 4)
        next(3L, swept = 0)
    }

    // ------------------------------------------------------------------ (ii) the split read of L8

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `L8 a peer that commits between the snapshot's reads is not half seen`(settledByPeer: Boolean) {
        lateinit var other: WorkspaceReservation
        plant(At.OBSERVE, 1) {
            rig.sweep() shouldBe 1
            other = rig.reserve(workspace)
        }
        plant(At.RECEIPTS, 1) { rig.commit(other, 22L) }
        confirmed(observations = 2)
        rig.receipts(workspace).last() shouldBe ConfirmationRig.Stored(other.operationId, 2L, "COMMITTED", 22L)
        if (settledByPeer) rig.peer.recover(other).resultingSiteRevision shouldBe 22L
        next(3L, swept = if (settledByPeer) 0 else 1)
    }

    // ------------------------------------------------------------------ (iii) which failure is read again

    /** 1 is L2, 2 is the look before the marker lock and 3 the one before the settlement. */
    @ParameterizedTest
    @ValueSource(ints = [1, 2, 3])
    fun `L1 a head that moves inside one verified observation is read again`(look: Int) {
        plant(At.BETWEEN, look) { rig.sibling() }
        confirmed(observations = look + PASS)
        next(2L, swept = 0)
    }

    @Test
    fun `L1 a head that moves inside every observation stops after three passes`() {
        (1..WorkspaceSettlement.MAX_HEAD_ATTEMPTS).forEach { plant(At.BETWEEN, it) { rig.sibling() } }
        refused(observations = WorkspaceSettlement.MAX_HEAD_ATTEMPTS)
        rig.rejection.suppressed.map { it.javaClass } shouldBe listOf(WitnessHeadChangedException::class.java)
        next(2L, swept = 1)
    }

    /** The same moved head, but the registry does not verify either: that failure is not a moved head. */
    @ParameterizedTest
    @ValueSource(ints = [1, 2, 3])
    fun `L2 a registry that stops verifying is final even while the head moves`(look: Int) {
        plant(At.BETWEEN, look) {
            rig.sibling()
            rig.replaceRegistry()
        }
        refused(observations = look)
        rig.rejection.suppressed.map { it.javaClass } shouldBe listOf(IllegalStateException::class.java)
        next(2L, swept = 1)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2, 3])
    fun `L2 an unreadable serving receipt is final`(look: Int) {
        plant(At.OBSERVE, look) { rig.breakAdmission() }
        refused(observations = look)
        rig.rejection.suppressed
            .single()
            .let { it is IllegalArgumentException } shouldBe true
        next(2L, swept = 1)
    }

    @Test
    fun `L3 a metadata failure under the marker lock is final`() {
        val failure = SQLException("no metadata")
        plant(At.TRANSACTION, 1) { throw failure }
        refused(observations = 2)
        rig.rejection.suppressed.toList() shouldBe listOf(failure)
        next(2L, swept = 1)
    }

    @Test
    fun `L8 a metadata failure inside the snapshot is final`() {
        val failure = SQLException("no metadata")
        plant(At.OBSERVE, 1) { rig.sweep() shouldBe 1 }
        plant(At.RECEIPTS, 1) { throw failure }
        refused(observations = 1)
        generateSequence(rig.rejection.suppressed.single()) { it.cause }.last() shouldBeSameInstanceAs failure
        next(2L, swept = 0)
    }

    /** The second look after a failure may fail with the very same exception; it is reported once and never on itself. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `L4 and L6 a second look that fails is kept once on the first failure`(same: Boolean) {
        val first: Exception = if (same) ContinuityHold() else IOException("first")
        val second = if (same) first else IOException("second")
        plant(if (same) At.TRANSACTION else At.APPEND, 1) { throw first }
        plant(At.OBSERVE, if (same) PASS else PASS + 1) { throw second }
        refused(observations = if (same) PASS else PASS + 1)
        rig.rejection.suppressed.toList() shouldBe listOf(first)
        first.suppressed.toList() shouldBe if (same) emptyList() else listOf(second)
        next(2L, swept = 1)
    }

    @Test
    fun `L6 a second look that fails with the append's own exception is reported once`() {
        val failure = IOException("no witness")
        plant(At.APPEND, 1) { throw failure }
        plant(At.OBSERVE, PASS + 1) { throw failure }
        refused(observations = PASS + 1)
        rig.rejection.suppressed.toList() shouldBe listOf(failure)
        failure.suppressed.size shouldBe 0
        next(2L, swept = 1)
    }

    @Test
    fun `L5 a marker that changed after the lock was released is never witnessed`() {
        plant(At.OBSERVE, PASS) { epoch(9L) }
        refused(observations = PASS + 1)
        holds() shouldBe 1
        rig.prefix(workspace).pending shouldBe original
        rig.sweep() shouldBe 0
        epoch(1L)
        next(2L, swept = 1)
    }

    @Test
    fun `L10 a witnessed refusal of a committed receipt is a contradiction`() {
        plant(At.OBSERVE, 1) { settle(OperationOutcome.REFUSED, null) }
        refused(observations = 2)
        holds() shouldBe 1
        rig.prefix(workspace).settledOutcome(original) shouldBe OperationOutcome.REFUSED
        next(2L, swept = 0)
    }

    @ParameterizedTest
    @ValueSource(longs = [0L, 12L])
    fun `L10 a stored revision that is not the writer's own is a contradiction`(stored: Long) {
        plant(At.OBSERVE, 1) {
            SharedPostgres.ownerJdbc.update(
                "UPDATE site_operations SET resulting_site_revision = nullif(?, 0) WHERE workspace_id = ?",
                stored,
                workspace,
            ) shouldBe 1
        }
        refused(observations = PASS, revision = stored.takeIf { it > 0 })
        holds() shouldBe 1
        next(2L, swept = 0)
    }

    @Test
    fun `L10 a settled marker that the metadata contradicts is held until it is repaired`() {
        plant(At.OBSERVE, 1) {
            rig.sweep() shouldBe 1
            epoch(9L)
        }
        refused(observations = 2)
        holds() shouldBe 1
        shouldThrow<DatapipelinesException> { rig.continuity.pin(workspace) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        rig.sweep() shouldBe 0
        epoch(1L)
        next(2L, swept = 0)
    }

    // ------------------------------------------------------------------ (v) the recovery wins

    enum class Pause(
        val kind: WitnessKind,
    ) {
        /** S2: recorded and not yet joined. */
        INTENDED(WitnessKind.MEMBERSHIP),

        /** S4: joined and not yet reserved. */
        JOINED(WitnessKind.RESERVE),
    }

    @ParameterizedTest
    @EnumSource(Pause::class)
    fun `a recovery that finishes a paused first use wins and the writer retries at two`(pause: Pause) {
        rig.beforeAppend = {
            if (it == pause.kind) {
                rig.beforeAppend = {}
                rig.sweep() shouldBe 1
            }
        }
        loses()
    }

    /** S7 case A: the slot is reserved and free when the recovery takes the marker lock. */
    @Test
    fun `a recovery that takes the marker lock first cancels and the writer retries at two`() {
        reserved { rig.sweep() shouldBe 1 }
        loses()
    }

    /** S7 case B: the first recovery cancelled the slot and lost the witness, and a later one replays that receipt. */
    @Test
    fun `a recovery that failed to settle its cancellation replays it once`() {
        var failures = 0
        val flaky =
            WorkspaceAuthority(rig.witness.replay) { head, fence, kind, body ->
                if (kind == WitnessKind.SETTLE && failures++ == 0) throw IOException("no witness")
                rig.witness.append(head, fence, kind, body)
            }
        reserved {
            rig.sweep(flaky) shouldBe 0
            rig.receipts(workspace).single().status shouldBe "CANCELLED"
            rig.prefix(workspace).state shouldBe WorkspacePrefix.State.PENDING
            rig.sweep(flaky) shouldBe 1
        }
        loses()
        failures shouldBe 2
    }

    /** Runs [act] once the first use is reserved, before the writer's own metadata transaction. */
    private fun reserved(act: () -> Unit) {
        rig.beforeTransaction = {
            if (rig.prefix(workspace).state == WorkspacePrefix.State.PENDING) {
                rig.beforeTransaction = {}
                act()
            }
        }
    }

    private fun loses() {
        shouldThrow<DatapipelinesException> { rig.site(workspace) }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        rig.effects shouldBe 0
        rig.name(workspace) shouldBe "Before"
        rig.receipts(workspace).map { it.sequence to it.status } shouldBe listOf(1L to "CANCELLED")
        rig.sweep() shouldBe 0
        rig.site(workspace) shouldBe REVISION
        rig.receipts(workspace).map { it.sequence to it.status } shouldBe listOf(1L to "CANCELLED", 2L to "COMMITTED")
    }

    // ------------------------------------------------------------------ helpers

    /** The writer's reservation, read from the witness when its reply is lost. */
    private val original: WorkspaceReservation get() = checkNotNull(reservation)
    private var reservation: WorkspaceReservation? = null

    private fun plant(
        point: At,
        ordinal: Int,
        act: () -> Unit,
    ) = rig.seams.plant(point, workspace, ordinal, act)

    /** The writer answers its committed change. */
    private fun confirmed(observations: Int) {
        attempt().getOrThrow() shouldBe REVISION
        rig.rejection.suppressed.size shouldBe 0
        afterwards(observations, REVISION)
    }

    /** The writer's caller gets the lost reply itself; the change stays committed exactly once. */
    private fun refused(
        observations: Int,
        revision: Long? = REVISION,
    ) {
        checkNotNull(attempt().exceptionOrNull()) shouldBeSameInstanceAs rig.rejection
        afterwards(observations, revision)
    }

    private fun attempt(): Result<Long> {
        rig.beforeTransaction = {
            rig
                .prefix(workspace)
                .pending
                ?.let { reservation = it }
                .also { if (reservation != null) stopTracking() }
        }
        return rig.lost { rig.site(workspace) }
    }

    private fun stopTracking() {
        rig.beforeTransaction = {}
    }

    private fun afterwards(
        observations: Int,
        revision: Long?,
    ) {
        rig.seams.unreached() shouldBe emptySet()
        rig.seams.count(At.OBSERVE, workspace) shouldBe observations
        rig.effects shouldBe 1
        rig.name(workspace) shouldBe "After"
        rig.receipts(workspace).first() shouldBe ConfirmationRig.Stored(original.operationId, 1L, "COMMITTED", revision)
    }

    /** What is left recovers in [swept] settlements, once, and the next write takes [sequence]. */
    private fun next(
        sequence: Long,
        swept: Int,
    ) {
        rig.sweep() shouldBe swept
        rig.sweep() shouldBe 0
        rig.site(workspace, NEXT) shouldBe NEXT
        rig.receipts(workspace).last().let { it.sequence to it.revision } shouldBe (sequence to NEXT)
        rig.prefix(workspace).state shouldBe WorkspacePrefix.State.READY
        rig.receipts(workspace).size.toLong() shouldBe sequence
    }

    private fun refusedBy(transport: ConfirmationWitness.Transport) {
        val refusal = rig.refusals.single()
        when (transport) {
            ConfirmationWitness.Transport.DIRECT -> refusal.javaClass shouldBe IllegalStateException::class.java
            ConfirmationWitness.Transport.SERVICE -> refusal.javaClass shouldBe EOFException::class.java
            ConfirmationWitness.Transport.POSTGRES -> (refusal as SQLException).sqlState shouldBe "55000"
        }
    }

    private fun codes() = rig.rejection.suppressed.map { (it as DatapipelinesException).code }

    private fun holds(): Int = rig.rejection.suppressed.count { it is ContinuityHold }

    private fun epoch(value: Long) {
        rig.jdbc.update("UPDATE site_continuity SET metadata_epoch = ? WHERE workspace_id = ?", value, workspace) shouldBe 1
    }

    /** The witness records [outcome] for the writer's reservation, whatever its receipt says. */
    private fun settle(
        outcome: OperationOutcome,
        revision: Long?,
    ) {
        val target = original.target.metadata
        val receipt = WorkspaceReceipt(original.operationId, target, outcome, revision)
        rig.witness.peer.settle(rig.prefix(workspace), receipt, ParticipantMarkers(target, null))
    }

    private companion object {
        const val REVISION = 11L
        const val NEXT = 33L

        /** Observations of one undisturbed pass: L2, L3 and L5. */
        const val PASS = 3
    }
}
