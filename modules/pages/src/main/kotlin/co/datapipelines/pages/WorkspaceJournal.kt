package co.datapipelines.pages

import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/** The participant could not establish the exact reserved predecessor or terminal state. */
class ContinuityHold : IllegalStateException("page.unavailable")

/**
 * The application supplies the current metadata writer transaction. Verify the independent
 * reservation before acquiring it. Settle the witness only after this transaction commits.
 */
class WorkspaceJournal(
    private val db: Connection,
) {
    internal companion object {
        const val WRITER = 1
    }

    /** Only enrollment or a proven new workspace can establish sequence zero. */
    fun initialize(scope: ContinuityScope) {
        check(!db.autoCommit)
        db
            .prepareStatement(
                "INSERT INTO site_continuity(workspace_id, installation_id, committed_sequence, metadata_epoch) VALUES (?, ?, 0, 0)",
            ).use {
                it.setObject(1, scope.workspaceId)
                it.setObject(2, scope.installationId)
                it.executeUpdate()
            }
    }

    /** Read from the same snapshot as the application rows. */
    fun observe(scope: ContinuityScope): MetadataMarker? = marker(scope, lock = false)

    /** Execute once, returning the durable outcome even when a recovery tombstone won the lock. */
    fun write(
        reservation: WorkspaceReservation,
        effect: () -> Long?,
    ): WorkspaceReceipt = applyReservation(reservation, recovering = false, effect)

    /** Read the durable reply by operation even if another change has already advanced the site. */
    fun readback(
        scope: ContinuityScope,
        operation: UUID,
    ): WorkspaceReceipt? = receipt(scope, operation)

    /** Compete on the same row as the writer. An absent receipt after taking the lock consumes the slot. */
    fun recover(reservation: WorkspaceReservation): WorkspaceReceipt =
        applyReservation(reservation, recovering = true) { error("Recovery cannot execute a writer") }

    private fun applyReservation(
        reservation: WorkspaceReservation,
        recovering: Boolean,
        effect: () -> Long?,
    ): WorkspaceReceipt {
        check(!db.autoCommit)
        val scope = reservation.target.metadata.scope
        val locked = marker(scope, lock = true)
        val existing = receipt(scope, reservation.operationId)
        return when (reservation.decide(locked, existing, recovering)) {
            MarkerDecision.REPLAY -> {
                checkNotNull(existing)
            }

            MarkerDecision.HOLD -> {
                throw ContinuityHold()
            }

            MarkerDecision.CANCEL -> {
                append(WorkspaceReceipt(reservation.operationId, reservation.cancelledMarker(), OperationOutcome.CANCELLED))
            }

            MarkerDecision.WRITE -> {
                append(WorkspaceReceipt(reservation.operationId, reservation.target.metadata, OperationOutcome.COMMITTED, effect()))
            }
        }
    }

    private fun marker(
        scope: ContinuityScope,
        lock: Boolean,
    ): MetadataMarker? {
        val suffix = if (lock) " FOR UPDATE" else ""
        val sql =
            "SELECT committed_sequence, metadata_epoch, binding_id, binding_generation FROM site_continuity " +
                "WHERE workspace_id = ? AND installation_id = ?" + suffix
        return db.prepareStatement(sql).use { statement ->
            statement.setObject(1, scope.workspaceId)
            statement.setObject(2, scope.installationId)
            statement.executeQuery().use { rows ->
                if (rows.next()) rows.readMarker(scope) else null
            }
        }
    }

    private fun receipt(
        scope: ContinuityScope,
        operation: UUID,
    ): WorkspaceReceipt? {
        val sql =
            """
            SELECT reserved_sequence AS committed_sequence, status, resulting_site_revision,
                   (receipt_json->>'writer')::integer AS writer,
                   (receipt_json->>'metadata_epoch')::bigint AS metadata_epoch,
                   (receipt_json->>'binding_id')::uuid AS binding_id,
                   (receipt_json->>'binding_generation')::bigint AS binding_generation
              FROM site_operations
             WHERE workspace_id = ? AND operation_id = ? AND (receipt_json->>'installation_id')::uuid = ?
            """.trimIndent()
        return db.prepareStatement(sql).use { statement ->
            listOf(scope.workspaceId, operation, scope.installationId).forEachIndexed { index, value ->
                statement.setObject(index + 1, value)
            }
            statement.executeQuery().use { rows ->
                if (rows.next()) {
                    check(rows.getInt("writer") == WRITER)
                    WorkspaceReceipt(
                        operation,
                        rows.readMarker(scope),
                        OperationOutcome.valueOf(rows.getString("status")),
                        rows.getObject("resulting_site_revision", Long::class.javaObjectType),
                    )
                } else {
                    null
                }
            }
        }
    }

    private fun ResultSet.readMarker(scope: ContinuityScope): MetadataMarker {
        val binding = getObject("binding_id", UUID::class.java)
        val generation = getObject("binding_generation", Long::class.javaObjectType)
        if ((binding == null) != (generation == null)) throw ContinuityHold()
        return MetadataMarker(
            scope,
            getLong("committed_sequence"),
            getLong("metadata_epoch"),
            binding?.let { StoreParticipant(it, checkNotNull(generation)) },
        )
    }

    private fun append(receipt: WorkspaceReceipt): WorkspaceReceipt {
        val insert =
            """
            INSERT INTO site_operations
                (workspace_id, operation_id, reserved_sequence, status, receipt_json, resulting_site_revision)
            VALUES (?, ?, ?, ?, jsonb_build_object('writer', ?::integer, 'installation_id', ?::uuid,
                                                  'metadata_epoch', ?::bigint,
                                                  'binding_id', ?::uuid, 'binding_generation', ?::bigint), ?)
            """.trimIndent()
        val marker = receipt.metadata
        execute(
            insert,
            marker.scope.workspaceId,
            receipt.operationId,
            marker.committedSequence,
            receipt.outcome.name,
            WRITER,
            marker.scope.installationId,
            marker.epoch,
            marker.store?.bindingId,
            marker.store?.generation,
            receipt.resultingSiteRevision,
        )
        advance(marker)
        return receipt
    }

    private fun advance(marker: MetadataMarker) {
        val sql =
            """
            UPDATE site_continuity SET committed_sequence = ?, metadata_epoch = ?, binding_id = ?, binding_generation = ?
            WHERE workspace_id = ? AND installation_id = ? AND committed_sequence = ?
            """.trimIndent()
        execute(
            sql,
            marker.committedSequence,
            marker.epoch,
            marker.store?.bindingId,
            marker.store?.generation,
            marker.scope.workspaceId,
            marker.scope.installationId,
            marker.committedSequence - 1,
        )
    }

    private fun execute(
        sql: String,
        vararg values: Any?,
    ) {
        db.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            check(statement.executeUpdate() == 1)
        }
    }
}
