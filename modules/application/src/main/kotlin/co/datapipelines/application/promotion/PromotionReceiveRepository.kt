package co.datapipelines.application.promotion

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** Receiver-side operation binding row (`public.promotion_receive`, V76 #1291 A2/A3). */
data class PromotionReceiveRecord(
    val workspaceId: UUID,
    val operationId: UUID,
    val peerActorId: UUID,
    val peerKeyId: String,
    val targetDeployment: String,
    val planSha256: String,
    val nextExpectedStep: Int,
    val stoppedStep: Int?,
    val stoppedPayloadSha256: String?,
    val createdAt: Instant,
)

/** Receiver-side immutable per-step receipt row (`public.promotion_receipt`, V76 #1291 A2). */
data class PromotionReceiptRecord(
    val workspaceId: UUID,
    val operationId: UUID,
    val stepId: Int,
    val family: String,
    val formatVersion: Int,
    val payloadSha256: String,
    val receiptBytes: ByteArray,
    val committedAt: Instant,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is PromotionReceiptRecord &&
                    workspaceId == other.workspaceId &&
                    operationId == other.operationId &&
                    stepId == other.stepId &&
                    family == other.family &&
                    formatVersion == other.formatVersion &&
                    payloadSha256 == other.payloadSha256 &&
                    receiptBytes.contentEquals(other.receiptBytes) &&
                    committedAt == other.committedAt
            )

    override fun hashCode(): Int {
        var result = workspaceId.hashCode()
        result = 31 * result + operationId.hashCode()
        result = 31 * result + stepId
        result = 31 * result + payloadSha256.hashCode()
        result = 31 * result + receiptBytes.contentHashCode()
        return result
    }
}

/**
 * Parameterized JDBC repository for `public.promotion_receive` and `public.promotion_receipt` (#1291 A2/A3).
 */
class PromotionReceiveRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun findReceive(
        workspaceId: UUID,
        operationId: UUID,
    ): PromotionReceiveRecord? =
        jdbc
            .query(
                "$SELECT_RECEIVE FROM public.promotion_receive WHERE workspace_id = :workspaceId AND operation_id = :operationId",
                mapOf("workspaceId" to workspaceId, "operationId" to operationId),
                ::mapReceive,
            ).firstOrNull()

    fun findReceiveForUpdate(
        workspaceId: UUID,
        operationId: UUID,
    ): PromotionReceiveRecord? =
        jdbc
            .query(
                "$SELECT_RECEIVE FROM public.promotion_receive " +
                    "WHERE workspace_id = :workspaceId AND operation_id = :operationId FOR UPDATE",
                mapOf("workspaceId" to workspaceId, "operationId" to operationId),
                ::mapReceive,
            ).firstOrNull()

    @Suppress("LongParameterList")
    fun insertReceive(
        workspaceId: UUID,
        operationId: UUID,
        peerActorId: UUID,
        peerKeyId: String,
        targetDeployment: String,
        planSha256: String,
        nextExpectedStep: Int = 1,
        stoppedStep: Int? = null,
        stoppedPayloadSha256: String? = null,
    ) {
        val params =
            MapSqlParameterSource()
                .addValue("workspaceId", workspaceId)
                .addValue("operationId", operationId)
                .addValue("peerActorId", peerActorId)
                .addValue("peerKeyId", peerKeyId)
                .addValue("targetDeployment", targetDeployment)
                .addValue("planSha256", planSha256)
                .addValue("nextExpectedStep", nextExpectedStep)
                .addValue("stoppedStep", stoppedStep)
                .addValue("stoppedPayloadSha256", stoppedPayloadSha256)
        jdbc.update(
            """
            INSERT INTO public.promotion_receive (
                workspace_id, operation_id, peer_actor_id, peer_key_id, target_deployment,
                plan_sha256, next_expected_step, stopped_step, stopped_payload_sha256, created_at
            ) VALUES (
                :workspaceId, :operationId, :peerActorId, :peerKeyId, :targetDeployment,
                :planSha256, :nextExpectedStep, :stoppedStep, :stoppedPayloadSha256, NOW()
            )
            """.trimIndent(),
            params,
        )
    }

    fun advanceNextStep(
        workspaceId: UUID,
        operationId: UUID,
        nextExpectedStep: Int,
    ) {
        jdbc.update(
            """
            UPDATE public.promotion_receive
            SET next_expected_step = :nextExpectedStep
            WHERE workspace_id = :workspaceId AND operation_id = :operationId
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId, "operationId" to operationId, "nextExpectedStep" to nextExpectedStep),
        )
    }

    fun markStopped(
        workspaceId: UUID,
        operationId: UUID,
        stoppedStep: Int,
        stoppedPayloadSha256: String,
    ) {
        jdbc.update(
            """
            UPDATE public.promotion_receive
            SET stopped_step = :stoppedStep, stopped_payload_sha256 = :stoppedPayloadSha256
            WHERE workspace_id = :workspaceId AND operation_id = :operationId
            """.trimIndent(),
            mapOf(
                "workspaceId" to workspaceId,
                "operationId" to operationId,
                "stoppedStep" to stoppedStep,
                "stoppedPayloadSha256" to stoppedPayloadSha256,
            ),
        )
    }

    fun findReceipt(
        workspaceId: UUID,
        operationId: UUID,
        stepId: Int,
    ): PromotionReceiptRecord? =
        jdbc
            .query(
                """
                SELECT workspace_id, operation_id, step_id, family, format_version, payload_sha256, receipt_bytes, committed_at
                FROM public.promotion_receipt
                WHERE workspace_id = :workspaceId AND operation_id = :operationId AND step_id = :stepId
                """.trimIndent(),
                mapOf("workspaceId" to workspaceId, "operationId" to operationId, "stepId" to stepId),
                ::mapReceipt,
            ).firstOrNull()

    @Suppress("LongParameterList")
    fun insertReceipt(
        workspaceId: UUID,
        operationId: UUID,
        stepId: Int,
        family: String,
        formatVersion: Int,
        payloadSha256: String,
        receiptBytes: ByteArray,
    ) {
        val params =
            MapSqlParameterSource()
                .addValue("workspaceId", workspaceId)
                .addValue("operationId", operationId)
                .addValue("stepId", stepId)
                .addValue("family", family)
                .addValue("formatVersion", formatVersion)
                .addValue("payloadSha256", payloadSha256)
                .addValue("receiptBytes", receiptBytes)
        jdbc.update(
            """
            INSERT INTO public.promotion_receipt (
                workspace_id, operation_id, step_id, family, format_version, payload_sha256, receipt_bytes, committed_at
            ) VALUES (
                :workspaceId, :operationId, :stepId, :family, :formatVersion, :payloadSha256, :receiptBytes, NOW()
            )
            """.trimIndent(),
            params,
        )
    }

    private fun mapReceive(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") rowNum: Int,
    ): PromotionReceiveRecord =
        PromotionReceiveRecord(
            workspaceId = rs.getObject("workspace_id", UUID::class.java),
            operationId = rs.getObject("operation_id", UUID::class.java),
            peerActorId = rs.getObject("peer_actor_id", UUID::class.java),
            peerKeyId = rs.getString("peer_key_id"),
            targetDeployment = rs.getString("target_deployment"),
            planSha256 = rs.getString("plan_sha256"),
            nextExpectedStep = rs.getInt("next_expected_step"),
            stoppedStep = rs.getObject("stopped_step")?.let { (it as Number).toInt() },
            stoppedPayloadSha256 = rs.getString("stopped_payload_sha256"),
            createdAt = rs.getTimestamp("created_at").toInstant(),
        )

    private fun mapReceipt(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") rowNum: Int,
    ): PromotionReceiptRecord =
        PromotionReceiptRecord(
            workspaceId = rs.getObject("workspace_id", UUID::class.java),
            operationId = rs.getObject("operation_id", UUID::class.java),
            stepId = rs.getInt("step_id"),
            family = rs.getString("family"),
            formatVersion = rs.getInt("format_version"),
            payloadSha256 = rs.getString("payload_sha256"),
            receiptBytes = rs.getBytes("receipt_bytes"),
            committedAt = rs.getTimestamp("committed_at").toInstant(),
        )

    private companion object {
        const val SELECT_RECEIVE =
            "SELECT workspace_id, operation_id, peer_actor_id, peer_key_id, target_deployment, " +
                "plan_sha256, next_expected_step, stopped_step, stopped_payload_sha256, created_at"
    }
}
