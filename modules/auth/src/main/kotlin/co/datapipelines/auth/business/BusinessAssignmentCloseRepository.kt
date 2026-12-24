package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.ResultSetExtractor
import org.springframework.jdbc.core.RowMapper
import java.util.UUID

/** Read and retain the exact F02 records linked to a Business assignment. The caller owns its fence lock. */
class BusinessAssignmentCloseRepository internal constructor(
    private val jdbc: JdbcTemplate,
) {
    fun closesOf(assignmentId: UUID): List<BusinessAssignmentClose> =
        jdbc.query(
            """
            SELECT t.transition_id, t.state, t.target_ref, t.pending_revision, r.id AS receipt_id, l.advanced_epoch,
                   l.fence_key, p.result_ref AS original_pin, p.source_revision AS original_source_revision
              FROM public.write_transitions t
              LEFT JOIN public.write_transition_fences l ON l.transition_id = t.transition_id
              LEFT JOIN business_auth.command_receipts r ON r.transition_id = t.transition_id
              LEFT JOIN business_auth.assignment_reduction_pins p ON p.receipt_id = r.id AND p.transition_id = t.transition_id
                  AND p.assignment_id::text = t.authority_id
             WHERE t.namespace = 'business' AND t.action = 'grant.remove' AND t.authority_namespace = 'business'
               AND t.authority_kind = 'grant' AND t.authority_id = ?
             ORDER BY t.created_at, t.transition_id
            """,
            CLOSE_MAPPER,
            assignmentId.toString(),
        )

    fun decisionsOf(transitionId: UUID): List<BusinessAssignmentCloseDecision> =
        jdbc.query(
            """
            SELECT d.decision_id, a.state, a.datasource_id, a.command_digest, a.receipt_ref
              FROM public.write_transition_decisions d LEFT JOIN public.write_admissions a ON a.decision_id = d.decision_id
             WHERE d.transition_id = ? ORDER BY d.decision_id
            """,
            { rs, _ ->
                BusinessAssignmentCloseDecision(
                    rs.getObject("decision_id", UUID::class.java),
                    rs.getString("state"),
                    rs.getString("datasource_id"),
                    rs.getBytes("command_digest"),
                    rs.getObject("receipt_ref", UUID::class.java),
                )
            },
            transitionId,
        )

    fun fence(key: ByteArray): BusinessAssignmentClosedFence? =
        jdbc
            .query(
                "SELECT epoch, transition_id FROM public.write_fences WHERE fence_key = ? AND closed",
                { rs, _ -> BusinessAssignmentClosedFence(rs.getLong(1), rs.getObject(2, UUID::class.java)) },
                key,
            ).singleOrNull()

    /** Preserve the original pin before rejection replaces the existing result reference. */
    fun preserveReductionPin(
        receiptId: UUID,
        transitionId: UUID,
        assignmentId: UUID,
        pin: String,
        sourceRevision: Long,
    ) {
        jdbc.update(
            """
            INSERT INTO business_auth.assignment_reduction_pins (receipt_id, assignment_id, transition_id, result_ref, source_revision)
            VALUES (?, ?, ?, ?, ?) ON CONFLICT (receipt_id) DO NOTHING
            """,
            receiptId,
            assignmentId,
            transitionId,
            pin,
            sourceRevision,
        )
    }

    /** Save a legacy pending receipt's pin before replay. An advanced row cannot supply the earlier source revision. */
    fun preservePendingPin(receipt: BusinessCommandReceiptRow) {
        val transitionId = receipt.transitionId ?: return
        val pin = BusinessReductionPin.parse(receipt.resultRef)?.takeIf { it.target == BusinessReductionTarget.ASSIGNMENT } ?: return
        jdbc.update(
            """
            INSERT INTO business_auth.assignment_reduction_pins (receipt_id, assignment_id, transition_id, result_ref, source_revision)
            SELECT ?, a.id, ?, ?, CASE WHEN a.status = ? AND a.grant_revision = ? THEN a.source_revision END
              FROM business_auth.assignments a WHERE a.id = ?
            ON CONFLICT (receipt_id) DO NOTHING
            """,
            receipt.id,
            transitionId,
            receipt.resultRef,
            pin.state,
            pin.revision,
            pin.id,
        )
    }

    /** The completed attempt remains bound to the predecessor and restoration that authorized it. */
    fun recordContinuation(
        receipt: BusinessCommandReceiptRow,
        installationId: UUID,
        binding: BusinessAssignmentContinuationRow,
    ) {
        jdbc.update(
            """
            INSERT INTO business_auth.assignment_restore_continuations (
                receipt_id, installation_id, boundary_receipt_id, assignment_id, transition_id, allocation_id,
                recovery_epoch_id, source_revision, grant_revision, history_ref
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            receipt.id,
            installationId,
            binding.boundaryReceiptId,
            binding.assignmentId,
            checkNotNull(receipt.transitionId),
            binding.allocationId,
            binding.epochId,
            binding.sourceRevision,
            binding.grantRevision,
            binding.historyRef,
        )
    }

    /** Insert an immutable discharge, or verify the previously committed discharge with the same identity. */
    fun recordDischarge(discharge: BusinessAssignmentDischargeRow): Boolean {
        val parameters = discharge.parameters()
        val bind =
            PreparedStatementSetter { statement ->
                parameters.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            }
        val inserted =
            jdbc.update(
                """
            INSERT INTO business_auth.assignment_restore_discharges (
                release_receipt_id, assignment_id, failed_transition_id, completed_transition_id, failed_receipt_id,
                completed_receipt_id, fence_key, failed_epoch, completed_epoch, allocation_id, recovery_epoch_id,
                restore_epoch, boundary_receipt_id, release_revision, history_end, original_pin, original_source_revision,
                terminal_writes_json
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
            ON CONFLICT DO NOTHING
            """,
                bind,
            )
        return inserted == 1 || jdbc.query(
            """
            SELECT EXISTS (SELECT 1 FROM business_auth.assignment_restore_discharges
             WHERE release_receipt_id = ? AND assignment_id = ? AND failed_transition_id = ? AND completed_transition_id = ?
               AND failed_receipt_id = ? AND completed_receipt_id = ? AND fence_key = ? AND failed_epoch = ? AND completed_epoch = ?
               AND allocation_id = ? AND recovery_epoch_id = ? AND restore_epoch = ? AND boundary_receipt_id IS NOT DISTINCT FROM ?::uuid
               AND release_revision = ? AND history_end = ? AND original_pin = ? AND original_source_revision = ?
               AND terminal_writes_json = ?::jsonb)
            """,
            bind,
            ResultSetExtractor { rs -> rs.next() && rs.getBoolean(1) },
        ) == true
    }

    private companion object {
        val CLOSE_MAPPER =
            RowMapper { rs, _ ->
                BusinessAssignmentClose(
                    transitionId = rs.getObject("transition_id", UUID::class.java),
                    state = rs.getString("state"),
                    targetRef = rs.getString("target_ref"),
                    pendingRevision = rs.getLong("pending_revision"),
                    receiptId = rs.getObject("receipt_id", UUID::class.java),
                    epoch = rs.getObject("advanced_epoch", Long::class.javaObjectType),
                    key = rs.getBytes("fence_key"),
                    originalPin = rs.getString("original_pin"),
                    sourceRevision = rs.getObject("original_source_revision", Long::class.javaObjectType),
                )
            }
    }
}

/** One immutable transition binding, read with its current lifecycle and matching Business receipt ID. */
data class BusinessAssignmentClose(
    val transitionId: UUID,
    val state: String,
    val targetRef: String,
    val pendingRevision: Long,
    val receiptId: UUID?,
    val epoch: Long?,
    val key: ByteArray?,
    val originalPin: String?,
    val sourceRevision: Long?,
)

/** The decision as this primary knows it. Independent proof may include decisions absent from this list. */
data class BusinessAssignmentCloseDecision(
    val decisionId: UUID,
    val state: String?,
    val datasourceId: String?,
    val commandDigest: ByteArray?,
    val receiptRef: UUID?,
)

/** Current epoch and owner of the canonical closed grant fence. */
data class BusinessAssignmentClosedFence(
    val epoch: Long,
    val owner: UUID?,
)

/** Local bindings of an independently authorized protective continuation. */
data class BusinessAssignmentContinuationRow(
    val assignmentId: UUID,
    val boundaryReceiptId: UUID?,
    val allocationId: UUID,
    val epochId: UUID,
    val sourceRevision: Long,
    val grantRevision: Long,
    val historyRef: String,
)

/** Immutable audit evidence for one failed close discharged by an independently verified successor close. */
data class BusinessAssignmentDischargeRow(
    val releaseReceiptId: UUID,
    val assignmentId: UUID,
    val failedTransitionId: UUID,
    val completedTransitionId: UUID,
    val failedReceiptId: UUID,
    val completedReceiptId: UUID,
    val fenceKey: ByteArray,
    val failedEpoch: Long,
    val completedEpoch: Long,
    val allocationId: UUID,
    val recoveryEpochId: UUID,
    val restoreEpoch: Long,
    val boundaryReceiptId: UUID?,
    val releaseRevision: Long,
    val historyEnd: String,
    val originalPin: String,
    val originalSourceRevision: Long,
    val terminalWrites: String,
) {
    internal fun parameters(): Array<Any?> =
        arrayOf(
            releaseReceiptId,
            assignmentId,
            failedTransitionId,
            completedTransitionId,
            failedReceiptId,
            completedReceiptId,
            fenceKey,
            failedEpoch,
            completedEpoch,
            allocationId,
            recoveryEpochId,
            restoreEpoch,
            boundaryReceiptId,
            releaseRevision,
            historyEnd,
            originalPin,
            originalSourceRevision,
            terminalWrites,
        )
}
