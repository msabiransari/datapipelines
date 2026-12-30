package co.datapipelines.pages

import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.util.UUID

/**
 * Pure JDBC operations over a provisioned DP Pages content-store schema (B §5, P4 A1).
 * The caller supplies the connection from the scoped reader or writer role and owns transactions.
 */
class ContentStoreJournal(
    private val db: Connection,
    private val schema: String,
) {
    /** Reads the restricted singleton marker view (usable by both reader and writer roles). */
    fun observeMarker(
        scope: ContinuityScope,
        participant: StoreParticipant,
    ): ContentMarker? {
        val view = ContentStoreContract.qualified(schema, ContentStoreContract.MARKER_VIEW)
        val sql = "SELECT workspace_id, binding_id, epoch, committed_sequence FROM $view"
        return db.prepareStatement(sql).use { st ->
            st.executeQuery().use { rs ->
                if (!rs.next()) return null
                val ws = rs.getObject("workspace_id", UUID::class.java)
                val bid = rs.getObject("binding_id", UUID::class.java)
                if (ws != scope.workspaceId || bid != participant.bindingId) throw ContinuityHold()
                val marker = ContentMarker(scope, participant, rs.getLong("committed_sequence"), rs.getLong("epoch"))
                if (rs.next()) throw ContinuityHold()
                marker
            }
        }
    }

    /** Locks `content_store_state` FOR UPDATE and verifies workspace/binding identity (writer role). */
    fun lockState(
        scope: ContinuityScope,
        participant: StoreParticipant,
    ): ContentMarker? {
        check(!db.autoCommit)
        val table = ContentStoreContract.qualified(schema, "content_store_state")
        val sql = "SELECT workspace_id, binding_id, epoch, committed_sequence FROM $table WHERE singleton FOR UPDATE"
        return db.prepareStatement(sql).use { st ->
            st.executeQuery().use { rs ->
                if (!rs.next()) return null
                val ws = rs.getObject("workspace_id", UUID::class.java)
                val bid = rs.getObject("binding_id", UUID::class.java)
                if (ws != scope.workspaceId || bid != participant.bindingId) throw ContinuityHold()
                ContentMarker(scope, participant, rs.getLong("committed_sequence"), rs.getLong("epoch"))
            }
        }
    }

    /** Advances a pristine `(0, 0)` content store to its first-attach reserved sequence and epoch. */
    fun advanceFirstAttach(
        scope: ContinuityScope,
        participant: StoreParticipant,
        sequence: Long,
        epoch: Long,
        operationId: UUID,
    ): ContentOperationReceipt {
        check(!db.autoCommit && sequence > 0 && epoch > 0)
        val locked = requireLockedState(scope, participant)
        val existing = readOperation(operationId)
        if (existing != null) {
            requireContinuity(existing.reservedSequence == sequence && locked.committedSequence == sequence && locked.epoch == epoch)
            return existing
        }
        requireContinuity(locked.committedSequence == 0L && locked.epoch == 0L)
        val receipt = ContentOperationReceipt(operationId, sequence, epoch, OperationOutcome.COMMITTED)
        insertOperation(receipt)
        updateState(sequence, epoch, expectedSequence = 0L)
        return receipt
    }

    /**
     * Executes an ordinary session effect under the content-store marker lock, or replays an already committed/cancelled
     * receipt for the same reservation. A delayed writer observing a recovery cancellation tombstone returns it unchanged.
     */
    fun write(
        reservation: WorkspaceReservation,
        auditActor: String? = null,
        effect: (Connection) -> Pair<UUID?, Long?>,
    ): ContentOperationReceipt {
        check(!db.autoCommit)
        val target = checkNotNull(reservation.target.content)
        val prior = checkNotNull(reservation.predecessor.markers.content)
        val locked = lockState(target.scope, target.store) ?: throw ContinuityHold()
        val occupant = findOccupant(reservation.operationId, target.committedSequence)
        if (occupant != null) {
            return verifyOccupant(occupant, reservation, prior, target, locked)
        }
        if (locked != prior) throw ContinuityHold()
        val (recordId, resultRevision) = effect(db)
        val receipt =
            ContentOperationReceipt(
                operationId = reservation.operationId,
                reservedSequence = target.committedSequence,
                committedEpoch = target.epoch,
                outcome = OperationOutcome.COMMITTED,
                auditActor = auditActor,
                recordId = recordId,
                resultRevision = resultRevision,
            )
        insertOperation(receipt)
        updateState(target.committedSequence, target.epoch, expectedSequence = prior.committedSequence)
        return receipt
    }

    /**
     * Recovery competes on `content_store_state FOR UPDATE`. If the reserved slot is free, inserts a terminal cancellation
     * tombstone with nullable effect and delegated fields; if occupied by this reservation, replays it verbatim.
     */
    fun recover(reservation: WorkspaceReservation): ContentOperationReceipt {
        check(!db.autoCommit)
        val prior = checkNotNull(reservation.predecessor.markers.content)
        val targetSeq = reservation.target.metadata.committedSequence
        val targetEpoch = reservation.target.content?.epoch ?: prior.epoch
        val targetMarker = prior.copy(committedSequence = targetSeq, epoch = targetEpoch)
        val locked = lockState(prior.scope, prior.store) ?: throw ContinuityHold()
        val occupant = findOccupant(reservation.operationId, targetSeq)
        if (occupant != null) {
            return verifyOccupant(occupant, reservation, prior, targetMarker, locked)
        }
        if (locked != prior) throw ContinuityHold()
        val tombstone =
            ContentOperationReceipt(
                operationId = reservation.operationId,
                reservedSequence = targetSeq,
                committedEpoch = prior.epoch,
                outcome = OperationOutcome.CANCELLED,
            )
        insertOperation(tombstone)
        updateState(targetSeq, prior.epoch, expectedSequence = prior.committedSequence)
        return tombstone
    }

    /**
     * Advances the peer content marker after a metadata-owned operation committed or cancelled on metadata
     * (P5 P-10b: editor-shape mapping, SelectionService shape discard/purge, site settings, detach refusal).
     */
    fun settlePeer(
        reservation: WorkspaceReservation,
        outcome: OperationOutcome,
    ): ContentOperationReceipt {
        check(!db.autoCommit)
        val prior = checkNotNull(reservation.predecessor.markers.content)
        val targetSeq = reservation.target.metadata.committedSequence
        val targetEpoch = if (outcome == OperationOutcome.CANCELLED) prior.epoch else (reservation.target.content?.epoch ?: prior.epoch)
        val targetMarker = prior.copy(committedSequence = targetSeq, epoch = targetEpoch)
        val locked = lockState(prior.scope, prior.store) ?: throw ContinuityHold()
        val occupant = findOccupant(reservation.operationId, targetSeq)
        if (occupant != null) {
            return verifyOccupant(occupant, reservation, prior, targetMarker, locked)
        }
        if (locked != prior) throw ContinuityHold()
        val receipt =
            ContentOperationReceipt(
                operationId = reservation.operationId,
                reservedSequence = targetSeq,
                committedEpoch = targetEpoch,
                outcome = outcome,
            )
        insertOperation(receipt)
        updateState(targetSeq, targetEpoch, expectedSequence = prior.committedSequence)
        return receipt
    }

    /** Looks up a durable content operation receipt by original operation ID (works across peers). */
    fun readOperation(operationId: UUID): ContentOperationReceipt? {
        val table = ContentStoreContract.qualified(schema, "content_operations")
        val sql =
            "SELECT operation_id, reserved_sequence, committed_epoch, outcome, audit_actor, client_id, " +
                "delegated_actor, command_id, decision_id, command_digest, record_id, result_revision, " +
                "refusal_code, receipt_ref FROM $table WHERE operation_id = ?"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, operationId)
            st.executeQuery().use { rs -> if (rs.next()) rs.toOperationReceipt() else null }
        }
    }

    /** True if the site has any row in `content_records` (including archived) or `content_record_revisions`. */
    fun hasRetainedRecords(siteId: UUID): Boolean {
        val records = ContentStoreContract.qualified(schema, "content_records")
        val sql = "SELECT 1 FROM $records WHERE site_id = ? LIMIT 1"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, siteId)
            st.executeQuery().use { it.next() }
        }
    }

    /** Inserts one six-part create receipt row into `content_create_requests`. */
    fun insertCreateReceipt(receipt: ContentCreateReceipt) {
        val table = ContentStoreContract.qualified(schema, "content_create_requests")
        val sql =
            """
            INSERT INTO $table (
                binding_id, site_id, record_type, stable_actor, channel_actor_revision,
                idempotency_key, command_digest, record_id, original_revision
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        db.prepareStatement(sql).use { st ->
            var idx = 1
            st.setObject(idx++, receipt.bindingId)
            st.setObject(idx++, receipt.siteId)
            st.setString(idx++, receipt.recordType)
            st.setString(idx++, receipt.stableActor)
            st.setString(idx++, receipt.channelActorRevision)
            st.setString(idx++, receipt.idempotencyKey)
            st.setString(idx++, receipt.commandDigest)
            st.setObject(idx++, receipt.recordId)
            st.setLong(idx, receipt.originalRevision)
            check(st.executeUpdate() == 1)
        }
    }

    /** Looks up a create receipt by its exact six-part composite key. */
    @Suppress("LongParameterList")
    fun findCreateReceipt(
        bindingId: UUID,
        siteId: UUID,
        recordType: String,
        stableActor: String,
        channelActorRevision: String,
        idempotencyKey: String,
    ): ContentCreateReceipt? {
        val table = ContentStoreContract.qualified(schema, "content_create_requests")
        val sql =
            """
            SELECT binding_id, site_id, record_type, stable_actor, channel_actor_revision,
                   idempotency_key, command_digest, record_id, original_revision
              FROM $table
             WHERE binding_id = ? AND site_id = ? AND record_type = ?
               AND stable_actor = ? AND channel_actor_revision = ? AND idempotency_key = ?
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            var idx = 1
            st.setObject(idx++, bindingId)
            st.setObject(idx++, siteId)
            st.setString(idx++, recordType)
            st.setString(idx++, stableActor)
            st.setString(idx++, channelActorRevision)
            st.setString(idx, idempotencyKey)
            st.executeQuery().use { rs ->
                if (!rs.next()) return null
                ContentCreateReceipt(
                    rs.getObject("binding_id", UUID::class.java),
                    rs.getObject("site_id", UUID::class.java),
                    rs.getString("record_type"),
                    rs.getString("stable_actor"),
                    rs.getString("channel_actor_revision"),
                    rs.getString("idempotency_key"),
                    rs.getString("command_digest"),
                    rs.getObject("record_id", UUID::class.java),
                    rs.getLong("original_revision"),
                )
            }
        }
    }

    private fun findOccupant(
        operationId: UUID,
        sequence: Long,
    ): ContentOperationReceipt? {
        val table = ContentStoreContract.qualified(schema, "content_operations")
        val sql =
            "SELECT operation_id, reserved_sequence, committed_epoch, outcome, audit_actor, client_id, " +
                "delegated_actor, command_id, decision_id, command_digest, record_id, result_revision, " +
                "refusal_code, receipt_ref FROM $table WHERE operation_id = ? OR reserved_sequence = ?"
        val rows =
            db.prepareStatement(sql).use { st ->
                st.setObject(1, operationId)
                st.setLong(2, sequence)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toOperationReceipt()) } }
            }
        if (rows.isEmpty()) return null
        return rows.singleOrNull() ?: throw ContinuityHold()
    }

    private fun verifyOccupant(
        occupant: ContentOperationReceipt,
        reservation: WorkspaceReservation,
        prior: ContentMarker,
        target: ContentMarker,
        locked: ContentMarker,
    ): ContentOperationReceipt {
        val expectedEpoch = if (occupant.outcome == OperationOutcome.CANCELLED) prior.epoch else target.epoch
        val matches =
            occupant.operationId == reservation.operationId &&
                occupant.reservedSequence == target.committedSequence &&
                occupant.committedEpoch == expectedEpoch &&
                locked.committedSequence == target.committedSequence &&
                locked.epoch == expectedEpoch
        if (!matches) throw ContinuityHold()
        return occupant
    }

    private fun insertOperation(receipt: ContentOperationReceipt) {
        val table = ContentStoreContract.qualified(schema, "content_operations")
        val sql =
            """
            INSERT INTO $table (
                operation_id, reserved_sequence, committed_epoch, outcome, audit_actor, client_id,
                delegated_actor, command_id, decision_id, command_digest, record_id, result_revision,
                refusal_code, receipt_ref
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        db.prepareStatement(sql).use { st ->
            var idx = 1
            st.setObject(idx++, receipt.operationId)
            st.setLong(idx++, receipt.reservedSequence)
            st.setLong(idx++, receipt.committedEpoch)
            st.setString(idx++, receipt.outcome.name)
            st.setString(idx++, receipt.auditActor)
            st.setString(idx++, receipt.clientId)
            st.setString(idx++, receipt.delegatedActor)
            st.setString(idx++, receipt.commandId)
            st.setObject(idx++, receipt.decisionId)
            st.setString(idx++, receipt.commandDigest)
            st.setObject(idx++, receipt.recordId)
            if (receipt.resultRevision == null) st.setNull(idx++, Types.BIGINT) else st.setLong(idx++, receipt.resultRevision)
            st.setString(idx++, receipt.refusalCode)
            st.setObject(idx, receipt.receiptRef)
            check(st.executeUpdate() == 1)
        }
    }

    private fun updateState(
        sequence: Long,
        epoch: Long,
        expectedSequence: Long,
    ) {
        val table = ContentStoreContract.qualified(schema, "content_store_state")
        val sql = "UPDATE $table SET committed_sequence = ?, epoch = ? WHERE singleton AND committed_sequence = ?"
        db.prepareStatement(sql).use { st ->
            var idx = 1
            st.setLong(idx++, sequence)
            st.setLong(idx++, epoch)
            st.setLong(idx, expectedSequence)
            check(st.executeUpdate() == 1)
        }
    }

    private fun requireLockedState(
        scope: ContinuityScope,
        participant: StoreParticipant,
    ): ContentMarker = lockState(scope, participant) ?: throw ContinuityHold()

    private fun requireContinuity(condition: Boolean) {
        if (!condition) throw ContinuityHold()
    }

    private fun ResultSet.toOperationReceipt(): ContentOperationReceipt =
        ContentOperationReceipt(
            operationId = getObject("operation_id", UUID::class.java),
            reservedSequence = getLong("reserved_sequence"),
            committedEpoch = getLong("committed_epoch"),
            outcome = OperationOutcome.valueOf(getString("outcome")),
            auditActor = getString("audit_actor"),
            clientId = getString("client_id"),
            delegatedActor = getString("delegated_actor"),
            commandId = getString("command_id"),
            decisionId = getObject("decision_id", UUID::class.java),
            commandDigest = getString("command_digest"),
            recordId = getObject("record_id", UUID::class.java),
            resultRevision = getObject("result_revision", Long::class.javaObjectType),
            refusalCode = getString("refusal_code"),
            receiptRef = getObject("receipt_ref", UUID::class.java),
        )
}
