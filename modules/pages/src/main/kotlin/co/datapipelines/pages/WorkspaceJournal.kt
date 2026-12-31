package co.datapipelines.pages

import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/** The participant could not establish the exact reserved predecessor or terminal state. */
class ContinuityHold : IllegalStateException("page.unavailable")

/**
 * A receipt row exactly as stored, before anything about it is believed. Its JSON members are text, so an absent or foreign
 * value is seen as itself instead of being filtered out or coerced to zero.
 */
data class ReceiptRow(
    val operationId: UUID,
    val sequence: Long,
    val status: String,
    val siteRevision: Long?,
    val writer: String?,
    val installation: String?,
    val epoch: String?,
    val binding: String?,
    val generation: String?,
) {
    /** The receipt this row proves for [scope], or null when any member is malformed or belongs to another installation. */
    fun strict(scope: ContinuityScope): WorkspaceReceipt? {
        val outcome = OperationOutcome.entries.find { it.name == status }
        val metadataEpoch = epoch?.toLongOrNull()?.takeIf { it >= 0 }
        val owned = writer?.toIntOrNull() == WorkspaceJournal.WRITER && installation == scope.installationId.toString()
        val revised = siteRevision == null || (outcome == OperationOutcome.COMMITTED && siteRevision > 0)
        val store = participant()
        val stored = store != null || (binding == null && generation == null)
        val sound = owned && revised && stored
        if (outcome == null || metadataEpoch == null || !sound) return null
        return WorkspaceReceipt(operationId, MetadataMarker(scope, sequence, metadataEpoch, store), outcome, siteRevision)
    }

    private fun participant(): StoreParticipant? {
        val identity = binding?.let { text -> runCatching { UUID.fromString(text) }.getOrNull() }
        val number = generation?.toLongOrNull()?.takeIf { it > 0 }
        return if (identity == null || number == null) null else StoreParticipant(identity, number)
    }
}

/**
 * The application supplies the current metadata writer transaction. Verify the independent
 * reservation before acquiring it. Settle the witness only after this transaction commits.
 */
class WorkspaceJournal(
    private val db: Connection,
) {
    internal companion object {
        const val WRITER = 1

        /**
         * True while the workspace of the site_continuity row aliased `m` has no site, content store or receipt. One text for
         * every reader of a first-use record.
         */
        const val CLEAN_FIRST_USE_SQL =
            "NOT EXISTS (SELECT 1 FROM public.sites s WHERE s.workspace_id = m.workspace_id) " +
                "AND NOT EXISTS (SELECT 1 FROM public.site_content_stores c WHERE c.workspace_id = m.workspace_id) " +
                "AND NOT EXISTS (SELECT 1 FROM public.site_operations o WHERE o.workspace_id = m.workspace_id)"

        const val RECEIPT_COLUMNS =
            "operation_id, reserved_sequence, status, resulting_site_revision, receipt_json->>'writer' AS writer_raw, " +
                "receipt_json->>'installation_id' AS installation_raw, receipt_json->>'metadata_epoch' AS epoch_raw, " +
                "receipt_json->>'binding_id' AS binding_raw, receipt_json->>'binding_generation' AS generation_raw"

        /** The record of a row read with [CLEAN_FIRST_USE_SQL] as `first_use_clean`; null on a confirmed marker. */
        fun ResultSet.firstUse(): FirstUseIntent? {
            val fence = getObject("first_use_fence", Long::class.javaObjectType) ?: return null
            return FirstUseIntent(fence, getObject("first_use_operation_id", UUID::class.java), getBoolean("first_use_clean"))
        }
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

    /**
     * The first durable step of a first use: its fence and its operation, before the witness learns of the workspace. The
     * caller holds the workspace lock and has proved in this transaction that the workspace has no metadata participant.
     */
    fun initializeFirstUse(
        scope: ContinuityScope,
        fence: Long,
        operation: UUID,
    ) {
        check(!db.autoCommit)
        val sql =
            """
            INSERT INTO site_continuity
                (workspace_id, installation_id, committed_sequence, metadata_epoch, first_use_fence, first_use_operation_id)
            VALUES (?, ?, 0, 0, ?, ?)
            """.trimIndent()
        execute(sql, scope.workspaceId, scope.installationId, fence, operation)
    }

    /** Read from the same snapshot as the application rows. */
    fun observe(scope: ContinuityScope): MetadataMarker? = marker(scope, lock = false)

    /**
     * Execute once, returning the durable outcome even when a recovery tombstone won the lock. [expectedFence] is the witness
     * fence that holds the reservation; sequence 1 of a first use is written only over the record of that fence.
     */
    fun write(
        reservation: WorkspaceReservation,
        expectedFence: Long? = null,
        effect: () -> Long?,
    ): WorkspaceReceipt = applyReservation(reservation, expectedFence, recovering = false, effect)

    /** Read the durable reply by operation even if another change has already advanced the site. A malformed row holds. */
    fun readback(
        scope: ContinuityScope,
        operation: UUID,
    ): WorkspaceReceipt? {
        val sql = "SELECT $RECEIPT_COLUMNS FROM public.site_operations WHERE workspace_id = ? AND operation_id = ?"
        val row = receipts(sql, scope.workspaceId, operation).singleOrNull() ?: return null
        return row.strict(scope) ?: throw ContinuityHold()
    }

    /** Every receipt row that shares the operation or the sequence of [reservation], whichever installation wrote it. */
    fun receipts(reservation: WorkspaceReservation): List<ReceiptRow> {
        val target = reservation.target.metadata
        val sql =
            "SELECT $RECEIPT_COLUMNS FROM public.site_operations " +
                "WHERE workspace_id = ? AND (operation_id = ? OR reserved_sequence = ?)"
        return receipts(sql, target.scope.workspaceId, reservation.operationId, target.committedSequence)
    }

    /** Compete on the same row as the writer. An absent receipt after taking the lock consumes the slot. */
    fun recover(
        reservation: WorkspaceReservation,
        expectedFence: Long? = null,
    ): WorkspaceReceipt = applyReservation(reservation, expectedFence, recovering = true) { error("Recovery cannot execute a writer") }

    private fun applyReservation(
        reservation: WorkspaceReservation,
        expectedFence: Long?,
        recovering: Boolean,
        effect: () -> Long?,
    ): WorkspaceReceipt {
        check(!db.autoCommit)
        val scope = reservation.target.metadata.scope
        val locked = marker(scope, lock = true)
        val confirmed = locked?.confirmed(reservation, expectedFence)
        val existing = receipts(reservation).occupant(reservation)
        return when (reservation.decide(confirmed, existing, recovering)) {
            MarkerDecision.REPLAY -> {
                checkNotNull(existing)
            }

            MarkerDecision.HOLD -> {
                throw ContinuityHold()
            }

            MarkerDecision.CANCEL -> {
                append(WorkspaceReceipt(reservation.operationId, reservation.cancelledMarker(), OperationOutcome.CANCELLED))
                    .also { followContent(scope, reservation.predecessor.markers.content) }
            }

            MarkerDecision.WRITE -> {
                append(WorkspaceReceipt(reservation.operationId, reservation.target.metadata, OperationOutcome.COMMITTED, effect()))
                    .also { followContent(scope, reservation.target.content) }
            }
        }
    }

    /** The marker the reservation competes for: a first-use record counts only for its own operation and fence, while clean. */
    private fun MetadataMarker.confirmed(
        reservation: WorkspaceReservation,
        expectedFence: Long?,
    ): MetadataMarker {
        val intent = firstUse ?: return this
        val owned = intent.operationId == reservation.operationId && intent.clean
        if (expectedFence == null || intent.fence != expectedFence || !owned) throw ContinuityHold()
        return copy(firstUse = null)
    }

    /** The receipt in the reserved slot; null while the slot is free. A slot or an operation used by anything else holds. */
    private fun List<ReceiptRow>.occupant(reservation: WorkspaceReservation): WorkspaceReceipt? {
        if (isEmpty()) return null
        val receipt = singleOrNull()?.strict(reservation.target.metadata.scope)
        val sequence = reservation.target.metadata.committedSequence
        val exact = receipt?.operationId == reservation.operationId && receipt.metadata.committedSequence == sequence
        return receipt?.takeIf { exact } ?: throw ContinuityHold()
    }

    private fun marker(
        scope: ContinuityScope,
        lock: Boolean,
    ): MetadataMarker? {
        val suffix = if (lock) " FOR UPDATE" else ""
        val sql =
            "SELECT committed_sequence, metadata_epoch, binding_id, binding_generation, first_use_fence, first_use_operation_id, " +
                "($CLEAN_FIRST_USE_SQL) AS first_use_clean " +
                "FROM site_continuity m WHERE workspace_id = ? AND installation_id = ?" + suffix
        return db.prepareStatement(sql).use { statement ->
            statement.setObject(1, scope.workspaceId)
            statement.setObject(2, scope.installationId)
            statement.executeQuery().use { rows ->
                if (rows.next()) rows.readMarker(scope) else null
            }
        }
    }

    private fun receipts(
        sql: String,
        vararg keys: Any,
    ): List<ReceiptRow> =
        db.prepareStatement(sql).use { statement ->
            keys.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.receiptRow()) } }
        }

    private fun ResultSet.receiptRow() =
        ReceiptRow(
            getObject("operation_id", UUID::class.java),
            getLong("reserved_sequence"),
            getString("status"),
            getObject("resulting_site_revision", Long::class.javaObjectType),
            getString("writer_raw"),
            getString("installation_raw"),
            getString("epoch_raw"),
            getString("binding_raw"),
            getString("generation_raw"),
        )

    private fun ResultSet.readMarker(scope: ContinuityScope): MetadataMarker {
        val binding = getObject("binding_id", UUID::class.java)
        val generation = getObject("binding_generation", Long::class.javaObjectType)
        if ((binding == null) != (generation == null)) throw ContinuityHold()
        return MetadataMarker(
            scope,
            getLong("committed_sequence"),
            getLong("metadata_epoch"),
            binding?.let { StoreParticipant(it, checkNotNull(generation)) },
            firstUse(),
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

    /** The binding row carries the epoch of the settled content marker; a reconciliation compares the two. */
    private fun followContent(
        scope: ContinuityScope,
        settled: ContentMarker?,
    ) {
        if (settled == null) return
        val sql = "UPDATE site_content_stores SET epoch = ? WHERE workspace_id = ? AND binding_id = ?"
        execute(sql, settled.epoch, scope.workspaceId, settled.store.bindingId)
    }

    private fun advance(marker: MetadataMarker) {
        val sql =
            """
            UPDATE site_continuity SET committed_sequence = ?, metadata_epoch = ?, binding_id = ?, binding_generation = ?,
                                       first_use_fence = NULL, first_use_operation_id = NULL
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
