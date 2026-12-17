package co.datapipelines.application.promotion

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** Durable sender-side promotion operation record (`public.promotion_send`, V76 #1291 A2/A3). */
data class PromotionSendRecord(
    val workspaceId: UUID,
    val operationId: UUID,
    val submissionId: UUID,
    val actorId: UUID,
    val targetIdentity: String,
    val selectedRootsJson: String,
    val planSha256: String,
    val stepPushesJson: String,
    val receiptsJson: String,
    val planSummaryJson: String,
    val nextStep: Int,
    val pendingStep: Int?,
    val pendingIntent: String?,
    val status: String,
    val revision: Long,
    val updatedAt: Instant,
) {
    companion object {
        const val STATUS_RUNNING = "running"
        const val STATUS_PAUSED = "paused"
        const val STATUS_STOPPED = "stopped"
        const val STATUS_UNKNOWN = "unknown"
        const val STATUS_COMPLETE = "complete"
        const val INTENT_SEND = "send"
        const val INTENT_SETTLE = "settle"
    }
}

/**
 * Parameterized JDBC repository for `public.promotion_send` (#1291 A2/A3).
 *
 * Every mutation uses an explicit revision predicate (`WHERE revision = :expectedRevision`) so concurrent or stale
 * presses can never regress operation status or count an acknowledgement twice.
 */
class PromotionSendRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun insertInitial(record: PromotionSendRecord) {
        val params =
            MapSqlParameterSource()
                .addValue("workspaceId", record.workspaceId)
                .addValue("operationId", record.operationId)
                .addValue("submissionId", record.submissionId)
                .addValue("actorId", record.actorId)
                .addValue("targetIdentity", record.targetIdentity)
                .addValue("selectedRootsJson", record.selectedRootsJson)
                .addValue("planSha256", record.planSha256)
                .addValue("stepPushesJson", record.stepPushesJson)
                .addValue("receiptsJson", record.receiptsJson)
                .addValue("planSummaryJson", record.planSummaryJson)
                .addValue("nextStep", record.nextStep)
                .addValue("pendingStep", record.pendingStep)
                .addValue("pendingIntent", record.pendingIntent)
                .addValue("status", record.status)
                .addValue("revision", record.revision)
        jdbc.update(
            """
            INSERT INTO public.promotion_send (
                workspace_id, operation_id, submission_id, actor_id, target_identity,
                selected_roots_json, plan_sha256, step_pushes_json, receipts_json, plan_summary_json,
                next_step, pending_step, pending_intent, status, revision, updated_at
            ) VALUES (
                :workspaceId, :operationId, :submissionId, :actorId, :targetIdentity,
                CAST(:selectedRootsJson AS jsonb), :planSha256, CAST(:stepPushesJson AS jsonb),
                CAST(:receiptsJson AS jsonb), CAST(:planSummaryJson AS jsonb),
                :nextStep, :pendingStep, :pendingIntent, :status, :revision, NOW()
            )
            """.trimIndent(),
            params,
        )
    }

    fun findByOperation(
        workspaceId: UUID,
        operationId: UUID,
    ): PromotionSendRecord? =
        jdbc
            .query(
                "$SELECT_COLUMNS FROM public.promotion_send WHERE workspace_id = :workspaceId AND operation_id = :operationId",
                mapOf("workspaceId" to workspaceId, "operationId" to operationId),
                ::mapRow,
            ).firstOrNull()

    fun findBySubmission(
        workspaceId: UUID,
        submissionId: UUID,
    ): PromotionSendRecord? =
        jdbc
            .query(
                "$SELECT_COLUMNS FROM public.promotion_send WHERE workspace_id = :workspaceId AND submission_id = :submissionId",
                mapOf("workspaceId" to workspaceId, "submissionId" to submissionId),
                ::mapRow,
            ).firstOrNull()

    fun findIncompleteForActor(
        workspaceId: UUID,
        actorId: UUID,
        targetIdentity: String,
    ): List<PromotionSendRecord> =
        jdbc.query(
            """
            $SELECT_COLUMNS
            FROM public.promotion_send
            WHERE workspace_id = :workspaceId
              AND actor_id = :actorId
              AND target_identity = :targetIdentity
              AND status IN ('running', 'paused', 'unknown')
            ORDER BY updated_at DESC
            LIMIT 20
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId, "actorId" to actorId, "targetIdentity" to targetIdentity),
            ::mapRow,
        )

    @Suppress("LongParameterList")
    fun updateProgress(
        workspaceId: UUID,
        operationId: UUID,
        expectedRevision: Long,
        nextStep: Int,
        pendingStep: Int?,
        pendingIntent: String?,
        status: String,
        receiptsJson: String,
        stepPushesJson: String? = null,
    ): Boolean {
        val params =
            MapSqlParameterSource()
                .addValue("workspaceId", workspaceId)
                .addValue("operationId", operationId)
                .addValue("expectedRevision", expectedRevision)
                .addValue("nextStep", nextStep)
                .addValue("pendingStep", pendingStep)
                .addValue("pendingIntent", pendingIntent)
                .addValue("status", status)
                .addValue("receiptsJson", receiptsJson)
                .addValue("stepPushesJson", stepPushesJson)
        val pushesSql = if (stepPushesJson != null) ", step_pushes_json = CAST(:stepPushesJson AS jsonb)" else ""
        val updated =
            jdbc.update(
                """
                UPDATE public.promotion_send
                SET next_step = :nextStep,
                    pending_step = :pendingStep,
                    pending_intent = :pendingIntent,
                    status = :status,
                    receipts_json = CAST(:receiptsJson AS jsonb)$pushesSql,
                    revision = revision + 1,
                    updated_at = NOW()
                WHERE workspace_id = :workspaceId
                  AND operation_id = :operationId
                  AND revision = :expectedRevision
                """.trimIndent(),
                params,
            )
        return updated == 1
    }

    private fun mapRow(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") rowNum: Int,
    ): PromotionSendRecord =
        PromotionSendRecord(
            workspaceId = rs.getObject("workspace_id", UUID::class.java),
            operationId = rs.getObject("operation_id", UUID::class.java),
            submissionId = rs.getObject("submission_id", UUID::class.java),
            actorId = rs.getObject("actor_id", UUID::class.java),
            targetIdentity = rs.getString("target_identity"),
            selectedRootsJson = rs.getString("selected_roots_json"),
            planSha256 = rs.getString("plan_sha256"),
            stepPushesJson = rs.getString("step_pushes_json"),
            receiptsJson = rs.getString("receipts_json"),
            planSummaryJson = rs.getString("plan_summary_json"),
            nextStep = rs.getInt("next_step"),
            pendingStep = rs.getObject("pending_step")?.let { (it as Number).toInt() },
            pendingIntent = rs.getString("pending_intent"),
            status = rs.getString("status"),
            revision = rs.getLong("revision"),
            updatedAt = rs.getTimestamp("updated_at").toInstant(),
        )

    private companion object {
        const val SELECT_COLUMNS =
            "SELECT workspace_id, operation_id, submission_id, actor_id, target_identity, " +
                "selected_roots_json::text AS selected_roots_json, plan_sha256, " +
                "step_pushes_json::text AS step_pushes_json, receipts_json::text AS receipts_json, " +
                "plan_summary_json::text AS plan_summary_json, next_step, pending_step, pending_intent, " +
                "status, revision, updated_at"
    }
}
