package co.datapipelines.application.pages

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.util.UUID

/**
 * A starting peer over a pending reservation (#1431; B 392): it is admitted exactly when the reserved slot is free over the
 * witnessed predecessor, or holds this very reservation's receipt with the marker that receipt names. Each refusal differs from
 * an admitted case in one stored fact, writes nothing, and never keeps a running peer from its healthy sibling.
 */
class ReceiptEnrolledPeersPostgresTest {
    @TempDir
    lateinit var root: Path

    private lateinit var rig: EnrolledPeerRig
    private lateinit var active: EnrolledPeerRig.Peer
    private lateinit var sibling: UUID

    @BeforeEach
    fun enroll() {
        rig = EnrolledPeerRig(root).also { it.enroll() }
        active = rig.Peer("a").also { it.start() }
        sibling = rig.workspace("sibling")
        active.write("Healthy", sibling)
    }

    @AfterEach
    fun drop() {
        rig.drop()
    }

    /**
     * What the metadata holds for a pending reservation: no receipt, or one with [written]. With [same] the reservation keeps
     * the predecessor's epoch, so its committed and its cancelled marker are equal.
     */
    internal enum class Slot(
        val written: OperationOutcome?,
        val same: Boolean = false,
        val first: Boolean = false,
    ) {
        FREE(null),
        FREE_FIRST_USE(null, first = true),
        COMMITTED(OperationOutcome.COMMITTED),
        REFUSED(OperationOutcome.REFUSED),
        CANCELLED(OperationOutcome.CANCELLED),
        CANCELLED_FIRST_USE(OperationOutcome.CANCELLED, first = true),
        SAME_MARKER_COMMITTED(OperationOutcome.COMMITTED, same = true),
        SAME_MARKER_REFUSED(OperationOutcome.REFUSED, same = true),
        SAME_MARKER_CANCELLED(OperationOutcome.CANCELLED, same = true),
    }

    @ParameterizedTest
    @EnumSource(Slot::class)
    internal fun `a peer starts over every slot that recovery can finish and settles exactly what it holds`(slot: Slot) {
        val reserved = pending(slot)
        val receipts = rig.rows("site_operations")
        val starting = rig.Peer("c").also { it.start() }

        starting.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
        starting.admitted(sibling)
        rig.aged(starting.sweep(), SWEEPS).sumOf { it.recovered } shouldBe 1
        val settled = rig.prefix()
        settled.state shouldBe WorkspacePrefix.State.READY
        settled.settledOutcome(reserved) shouldBe (slot.written ?: OperationOutcome.CANCELLED)
        rig.rows("site_operations") shouldBe if (slot.written == null) receipts + 1 else receipts
        starting.write("Next")
        rig.committed() shouldBe reserved.target.metadata.committedSequence + 1
    }

    /** One changed fact of an otherwise recoverable [slot]. */
    internal enum class Contradiction(
        val slot: Slot,
        val damage: Damage.() -> Unit,
    ) {
        LOST_RECEIPT(Slot.COMMITTED, { lose() }),
        OTHER_OPERATION(Slot.COMMITTED, { receipt("operation_id = gen_random_uuid()") }),
        CANCELLED_AT_THE_COMMITTED_MARKER(Slot.COMMITTED, { receipt("status = 'CANCELLED'") }),
        COMMITTED_AT_THE_CANCELLED_MARKER(Slot.CANCELLED, { receipt("status = 'COMMITTED'") }),
        OTHER_EPOCH(Slot.SAME_MARKER_COMMITTED, { json("metadata_epoch", "7") }),
        STORE_IN_THE_RECEIPT(Slot.SAME_MARKER_COMMITTED, { json("binding_id", "\"${UUID.randomUUID()}\"") }),
        NO_EPOCH(Slot.COMMITTED, { json("metadata_epoch", "null") }),
        NO_EPOCH_WHERE_ZERO_IS_DUE(Slot.CANCELLED_FIRST_USE, { json("metadata_epoch", "null") }),
        FOREIGN_RECEIPT(Slot.COMMITTED, { json("installation_id", "\"${UUID.randomUUID()}\"") }),
        MARKER_BEHIND_ITS_RECEIPT(Slot.COMMITTED, { marker("committed_sequence = 2, metadata_epoch = 2") }),
        MARKER_AHEAD_OF_ITS_RECEIPT(Slot.COMMITTED, { marker("committed_sequence = 4, metadata_epoch = 4") }),
        OCCUPIED_BY_ANOTHER_OPERATION(Slot.FREE, { occupy(UUID.randomUUID(), installation) }),
        OCCUPIED_BY_ANOTHER_INSTALLATION(Slot.FREE, { occupy(reservation.operationId, UUID.randomUUID()) }),
        RECORD_OF_ANOTHER_FENCE(Slot.FREE_FIRST_USE, { marker("first_use_fence = 2") }),
        RECORD_OF_ANOTHER_OPERATION(Slot.FREE_FIRST_USE, { marker("first_use_operation_id = gen_random_uuid()") }),
    }

    @ParameterizedTest
    @EnumSource(Contradiction::class)
    internal fun `one stored fact that contradicts the reservation refuses the start and is never written over`(case: Contradiction) {
        val reserved = pending(case.slot)
        Damage(rig, reserved).apply(case.damage).changed shouldBe 1

        refusedUnwritten(PagesErrorCodes.PAGE_UNAVAILABLE, deferred = 1)
        rig.prefix().pending shouldBe reserved
    }

    /** One root of the workspace that a first use cannot have left behind. */
    internal enum class Dirt(
        val insert: String,
        val remove: String,
    ) {
        SITE(
            "INSERT INTO sites(id, workspace_id, name, revision, policies_json, branding_json) " +
                "VALUES (gen_random_uuid(), ?, 'kept', 1, '{}', '{}')",
            "DELETE FROM sites WHERE workspace_id = ?",
        ),
        STORE(STORE_ROW, "DELETE FROM site_content_stores WHERE workspace_id = ?"),
        OPERATION(
            "INSERT INTO site_operations(workspace_id, operation_id, reserved_sequence, status, receipt_json) " +
                "VALUES (?, gen_random_uuid(), 9, 'CANCELLED', '{}')",
            "DELETE FROM site_operations WHERE workspace_id = ?",
        ),
    }

    @ParameterizedTest
    @EnumSource(Dirt::class)
    internal fun `a record beside one other row of its workspace is refused, and finished once that row is gone`(dirt: Dirt) {
        rig.killed(active) { rig.recorded() }
        rig.owner.update(dirt.insert, rig.workspace) shouldBe 1

        refusedUnwritten(PagesErrorCodes.PAGE_RECOVERY_HOLD, deferred = 0)

        rig.owner.update(dirt.remove, rig.workspace) shouldBe 1
        val starting = rig.Peer("d").also { it.start() }
        starting.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
        rig.aged(starting.sweep(), SWEEPS).sumOf { it.recovered } shouldBe 1
        rig.committed() shouldBe 1L
    }

    /** No content store can be read before P4, so a store in either witnessed marker is not something a peer may start over. */
    @Test
    fun `a pending first attachment of a store refuses the start`() {
        active.write("One")
        val reserved = attach()

        refusedUnwritten(PagesErrorCodes.PAGE_UNAVAILABLE, deferred = 1)
        rig.prefix().pending shouldBe reserved
    }

    @Test
    fun `a member with an attached store refuses the start even when both stores agree on it`() {
        active.write("One")
        val reserved = attach()
        val receipt = WorkspaceReceipt(reserved.operationId, reserved.target.metadata, OperationOutcome.COMMITTED)
        val store = checkNotNull(reserved.target.metadata.store)
        rig.owner.update(STORE_ROW, rig.workspace) shouldBe 1
        rig.owner.update("UPDATE site_content_stores SET binding_id = ?", store.bindingId) shouldBe 1
        val marker = "UPDATE site_continuity SET committed_sequence = 2, metadata_epoch = 2, binding_id = ?, binding_generation = 1"
        rig.owner.update("$marker WHERE workspace_id = ?", store.bindingId, rig.workspace) shouldBe 1
        val settled = rig.authority.settle(rig.prefix(), receipt, reserved.target)
        settled.markers?.metadata shouldBe rig.journal { checkNotNull(it.observe(rig.scope())) }

        refusedUnwritten(PagesErrorCodes.PAGE_RECOVERY_HOLD, deferred = 0)
    }

    private fun attach(): WorkspaceReservation {
        val before = checkNotNull(rig.prefix().markers).metadata
        val store = StoreParticipant(UUID.randomUUID(), 1L)
        val metadata = before.copy(committedSequence = 2L, epoch = 2L, store = store)
        val markers = ParticipantMarkers(metadata, ContentMarker(before.scope, store, 2L, 1L))
        return rig.authority.reserve(rig.prefix(), UUID.randomUUID(), markers)
    }

    /** The damage of one stored row, counted, for the workspace whose [reservation] is pending. */
    internal class Damage(
        private val rig: EnrolledPeerRig,
        val reservation: WorkspaceReservation,
    ) {
        val installation: UUID = rig.identity.installation
        var changed = 0
            private set
        private val sequence = reservation.target.metadata.committedSequence

        fun lose() {
            changed += rig.owner.update("DELETE FROM site_operations $RESERVED", rig.workspace, sequence)
        }

        fun receipt(change: String) {
            changed += rig.owner.update("UPDATE site_operations SET $change $RESERVED", rig.workspace, sequence)
        }

        fun json(
            member: String,
            value: String,
        ) {
            val update = "UPDATE site_operations SET receipt_json = jsonb_set(receipt_json, ?::text[], ?::jsonb) $RESERVED"
            changed += rig.owner.update(update, "{$member}", value, rig.workspace, sequence)
        }

        fun marker(change: String) {
            changed += rig.owner.update("UPDATE site_continuity SET $change WHERE workspace_id = ?", rig.workspace)
        }

        /** A receipt in the reserved slot over the untouched predecessor and its older receipts. */
        fun occupy(
            operation: UUID,
            owner: UUID,
        ) {
            val insert =
                "INSERT INTO site_operations(workspace_id, operation_id, reserved_sequence, status, receipt_json) VALUES " +
                    "(?, ?, ?, 'COMMITTED', jsonb_build_object('writer', 1, 'installation_id', ?::uuid, 'metadata_epoch', 3))"
            changed += rig.owner.update(insert, rig.workspace, operation, sequence, owner)
        }
    }

    /** Two settled changes, then a reservation of sequence 3 whose metadata is left as [slot] says; or a first use at 1. */
    private fun pending(slot: Slot): WorkspaceReservation {
        val reserved = if (slot.first) firstUse() else third(slot.same)
        if (slot.written == OperationOutcome.CANCELLED) {
            rig.journal { it.recover(reserved, 1L) }
        } else if (slot.written != null) {
            rig.journal { journal -> journal.write(reserved, 1L) { null } }
            Damage(rig, reserved).receipt("status = '${slot.written}'")
        }
        return reserved
    }

    private fun firstUse(): WorkspaceReservation {
        rig.killed(active) { rig.prefix().state == WorkspacePrefix.State.PENDING }
        return checkNotNull(rig.prefix().pending)
    }

    private fun third(sameEpoch: Boolean): WorkspaceReservation {
        active.write("One")
        active.write("Two")
        val before = checkNotNull(rig.prefix().markers).metadata
        val target = before.copy(committedSequence = 3L, epoch = if (sameEpoch) before.epoch else before.epoch + 1)
        return rig.authority.reserve(rig.prefix(), UUID.randomUUID(), ParticipantMarkers(target, null))
    }

    /** The running peer keeps serving the sibling; a start is refused; [SWEEPS] sweeps change nothing in either store. */
    private fun refusedUnwritten(
        code: String,
        deferred: Int,
    ) {
        val before = rig.evidence()
        active.refused(code)
        active.admitted(sibling)
        shouldThrow<IllegalStateException> { rig.Peer("c").start() }
        val reports = rig.aged(active.sweep(), SWEEPS)
        reports.sumOf { it.recovered } shouldBe 0
        reports.sumOf { it.deferred } shouldBe deferred
        rig.evidence() shouldBe before
    }

    private companion object {
        const val SWEEPS = 3
        const val RESERVED = "WHERE workspace_id = ? AND reserved_sequence = ?"
        const val STORE_ROW =
            "INSERT INTO site_content_stores(workspace_id, binding_id, database_identity, schema_name, schema_level, " +
                "reader_envelope, writer_envelope, credential_generation, epoch) " +
                "VALUES (?, gen_random_uuid(), 'database', 'content', 1, 'r'::bytea, 'w'::bytea, 1, 0)"
    }
}
