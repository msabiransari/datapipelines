package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID

/**
 * #1431 C3 (iv): one datasource definition over two members commits once and loses its reply. The change is acknowledged only
 * when BOTH members are proven; with one unproven member the caller gets the lost reply itself, whichever of the two is
 * visited first. Acknowledging a proven part (#1437) and an installation retired in between (#1438) stay out of it.
 */
class SharedWorkspaceSettlementPostgresTest {
    @TempDir
    lateinit var root: Path

    private lateinit var rig: ConfirmationRig

    /** The two members in the order in which a definition reserves, settles and confirms them. */
    private lateinit var members: List<UUID>
    private val reservations = mutableMapOf<UUID, WorkspaceReservation>()
    private val before = mutableMapOf<UUID, WorkspacePrefix>()

    @BeforeEach
    fun enroll() {
        rig = ConfirmationRig(root)
        members = listOf(rig.workspace(), rig.workspace()).sorted()
        members.forEach { rig.change(it, null) }
    }

    @AfterEach
    fun close() {
        rig.close()
    }

    @Test
    fun `both members proven by their own settlement answer the shared change`() {
        change().getOrThrow() shouldBe "shared"
        committedOnce()
        members.forEach { observations(it) shouldBe PASS }
        members.forEach { rig.prefix(it).state shouldBe WorkspacePrefix.State.READY }
        rig.sweep() shouldBe 0
    }

    /** The first member settled before the second one's own completion failed, so its proof is history. */
    @Test
    fun `a member settled before the failure is proven from history beside one that settles now`() {
        change(after = 2).getOrThrow() shouldBe "shared"
        committedOnce()
        members.map(::observations) shouldBe listOf(2, PASS)
        members.forEach { rig.prefix(it).state shouldBe WorkspacePrefix.State.READY }
        rig.sweep() shouldBe 0
    }

    /** What keeps the second member unproven, and what the witness still says about it afterwards. */
    internal enum class Obstacle(
        val state: WorkspacePrefix.State,
        val settled: OperationOutcome?,
        val swept: Int,
        val plant: SharedWorkspaceSettlementPostgresTest.(UUID) -> Unit,
    ) {
        HOLD(WorkspacePrefix.State.HELD, null, 0, { id -> at(id, At.OBSERVE, 1) { rig.witness.peer.close(rig.prefix(id)) } }),
        WITNESS_OUTAGE(WorkspacePrefix.State.PENDING, null, 1, { id -> at(id, At.OBSERVE, 1) { throw IOException("no witness") } }),
        METADATA_OUTAGE(WorkspacePrefix.State.PENDING, null, 1, { id -> at(id, At.TRANSACTION, 1) { throw SQLException("no metadata") } }),
        REFUSED_THEN_OUTAGE(WorkspacePrefix.State.READY, OperationOutcome.REFUSED, 0, { id ->
            at(id, At.OBSERVE, 1) { refuse(id) }
            at(id, At.RECEIPTS, 1) { throw SQLException("no metadata") }
        }),
        LOCKED_REFUSAL_THEN_OUTAGE(WorkspacePrefix.State.PENDING, null, 1, { id ->
            at(id, At.OBSERVE, 1) { owner("UPDATE site_operations SET status = 'REFUSED' WHERE operation_id = ?", operation(id)) }
            at(id, At.OBSERVE, PASS) { throw IOException("no witness") }
        }),
        CHANGED_MARKER(WorkspacePrefix.State.PENDING, null, 0, { id -> at(id, At.OBSERVE, PASS) { epoch(id, WRONG) } }),
        LOST_RESERVATION(WorkspacePrefix.State.PENDING, null, 1, { id ->
            at(id, At.APPEND, 1) { throw IOException("no witness") }
            at(id, At.OBSERVE, PASS + 1) { rig.standIn = before.getValue(id) }
        }),
        UNWITNESSED(WorkspacePrefix.State.PENDING, null, 1, { id -> at(id, At.OBSERVE, 1) { rig.standIn = before.getValue(id) } }),
        FOREIGN_RECEIPT(WorkspacePrefix.State.READY, OperationOutcome.COMMITTED, 0, { id ->
            at(id, At.OBSERVE, 1) {
                rig.peer.recover(reservations.getValue(id))
                owner(
                    "UPDATE site_operations SET receipt_json = jsonb_set(receipt_json, '{installation_id}', to_jsonb(gen_random_uuid())) " +
                        "WHERE operation_id = ?",
                    operation(id),
                )
            }
        }),
        CONTRADICTED_MARKER(WorkspacePrefix.State.READY, OperationOutcome.COMMITTED, 0, { id ->
            at(id, At.OBSERVE, 1) {
                rig.peer.recover(reservations.getValue(id))
                epoch(id, WRONG)
            }
        }),
    }

    @ParameterizedTest
    @MethodSource("obstacles")
    internal fun `one unproven member refuses the whole change in either order`(
        obstacle: Obstacle,
        unprovenFirst: Boolean,
    ) {
        val unproven = if (unprovenFirst) members.first() else members.last()
        val proven = (members - unproven).single()
        change { obstacle.plant(this, unproven) }.unacknowledged()
        rig.rejection.suppressed.size shouldBe 1
        committedOnce()

        observations(proven) shouldBe PASS
        settled(proven) shouldBe OperationOutcome.COMMITTED
        val left = rig.prefix(unproven)
        left.state shouldBe obstacle.state
        settled(unproven) shouldBe obstacle.settled
        left.pending shouldBe reservations.getValue(unproven).takeIf { obstacle.settled == null }
        (left.holdGeneration != null) shouldBe (obstacle == Obstacle.HOLD)
        rig.sweep() shouldBe obstacle.swept
        if (obstacle.swept == 1) rig.prefix(unproven).state shouldBe WorkspacePrefix.State.READY
        rig.effects shouldBe 1
    }

    /** #1438: the installation retires while the second look at one member's settlement is still to come. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a retirement at one member's settlement refuses the whole change in either order`(retiredFirst: Boolean) {
        val at = if (retiredFirst) members.first() else members.last()
        val other = (members - at).single()
        change { at(at, At.APPENDED, 1) { rig.witness.retire() } }.unacknowledged()
        committedOnce()
        observations(at) shouldBe PASS
        observations(other) shouldBe if (retiredFirst) 1 else PASS
        rig.rejection.suppressed.size shouldBe if (retiredFirst) 2 else 1
        members.forEach { rig.prefix(it).state shouldBe WorkspacePrefix.State.RETIRED }
        settled(at) shouldBe OperationOutcome.COMMITTED
        settled(other) shouldBe if (retiredFirst) null else OperationOutcome.COMMITTED
    }

    @Test
    fun `members that cannot be read keep one cause each on the lost reply`() {
        val causes = members.map { IOException("no witness for $it") }
        change { members.zip(causes).forEach { (id, cause) -> at(id, At.OBSERVE, 1) { throw cause } } }.unacknowledged()
        rig.rejection.suppressed.toList() shouldBe causes
        committedOnce()
        members.forEach { rig.prefix(it).state shouldBe WorkspacePrefix.State.PENDING }
        rig.sweep() shouldBe 2
    }

    @Test
    fun `a member refused at its reservation cancels the one already taken and nothing is changed`() {
        rig.beforeTransaction = {
            rig.beforeTransaction = {}
            rig.witness.peer.close(rig.prefix(members.last()))
        }
        shouldThrow<DatapipelinesException> { rig.shared(members.toSet()) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        rig.effects shouldBe 0
        rig.receipts(members.first()).map { it.status } shouldBe listOf("COMMITTED", "CANCELLED")
        rig.receipts(members.last()).map { it.status } shouldBe listOf("COMMITTED")
        rig.prefix(members.first()).state shouldBe WorkspacePrefix.State.READY
        rig.prefix(members.last()).pending shouldBe null
    }

    private fun change(
        after: Int = 0,
        plant: SharedWorkspaceSettlementPostgresTest.() -> Unit = {},
    ): Result<String> {
        members.associateWithTo(before) { rig.prefix(it) }
        plant()
        rig.beforeTransaction = {
            members.forEach { id -> rig.prefix(id).pending?.let { reservations.putIfAbsent(id, it) } }
            if (reservations.size == members.size) rig.beforeTransaction = {}
        }
        return rig.lost(after) { rig.shared(members.toSet()) }.also { rig.seams.unreached() shouldBe emptySet() }
    }

    private fun Result<String>.unacknowledged() {
        checkNotNull(exceptionOrNull()) shouldBeSameInstanceAs rig.rejection
    }

    /** One effect, and in each member the receipt of the operation that its writer reserved. */
    private fun committedOnce() {
        rig.effects shouldBe 1
        members.forEach { id ->
            withClue(id) {
                rig.receipts(id).map { it.sequence } shouldBe listOf(1L, 2L)
                rig.receipts(id).last().operation shouldBe operation(id)
            }
        }
    }

    private fun at(
        id: UUID,
        point: At,
        ordinal: Int,
        act: () -> Unit,
    ) = rig.seams.plant(point, id, ordinal, act)

    private fun observations(id: UUID) = rig.seams.count(At.OBSERVE, id)

    private fun operation(id: UUID): UUID = reservations.getValue(id).operationId

    private fun settled(id: UUID): OperationOutcome? = rig.prefix(id).settledOutcome(reservations.getValue(id))

    /** The witness records a refusal of the committed reservation. */
    private fun refuse(id: UUID) {
        val target = reservations.getValue(id).target.metadata
        val receipt = WorkspaceReceipt(operation(id), target, OperationOutcome.REFUSED)
        rig.witness.peer.settle(rig.prefix(id), receipt, ParticipantMarkers(target, null))
    }

    private fun epoch(
        id: UUID,
        value: Long,
    ) = owner("UPDATE site_continuity SET metadata_epoch = $value WHERE workspace_id = ?", id)

    /** A fault that no runtime login can make: receipts are append-only for it. */
    private fun owner(
        sql: String,
        key: UUID,
    ) {
        SharedPostgres.ownerJdbc.update(sql, key) shouldBe 1
    }

    private companion object {
        /** Observations of one undisturbed confirmation: L2, L3 and L5. */
        const val PASS = 3
        const val WRONG = 9L

        @JvmStatic
        fun obstacles(): List<Arguments> = Obstacle.entries.flatMap { listOf(Arguments.of(it, true), Arguments.of(it, false)) }
    }
}
