package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.PromotionSendRecord
import co.datapipelines.application.promotion.PromotionSendRepository
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.web.api.ApiException
import org.slf4j.LoggerFactory
import java.util.UUID

/** The sender's revision-guarded writes of one `promotion_send` row, and the lake warnings a verified receipt reports. */
internal class PromotionSendProgress(
    private val sendRepository: PromotionSendRepository?,
    private val targetBaseUrl: () -> String,
) {
    private val log = LoggerFactory.getLogger(PromotionService::class.java)

    /** Records [receipt] as step [stepId]'s result, once: the next revision expects the step after it. */
    @Suppress("LongParameterList")
    fun committed(
        workspaceId: UUID,
        record: PromotionSendRecord,
        stepId: Int,
        receipt: PromotionWire.StepReceipt,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
    ): PromotionSendRecord {
        allReceipts[stepId] = receipt
        val complete = stepId >= totalSteps
        return update(
            workspaceId = workspaceId,
            record = record,
            nextStep = stepId + 1,
            pendingStep = null,
            pendingIntent = null,
            status = if (complete) PromotionSendRecord.STATUS_COMPLETE else PromotionSendRecord.STATUS_RUNNING,
            receipts = allReceipts,
            compactPushes = complete,
        )
    }

    /** Writes the row if its revision is still the one read; a concurrent press refuses `target_changed`. */
    @Suppress("LongParameterList")
    fun update(
        workspaceId: UUID,
        record: PromotionSendRecord,
        nextStep: Int,
        pendingStep: Int?,
        pendingIntent: String?,
        status: String,
        receipts: Map<Int, PromotionWire.StepReceipt>,
        compactPushes: Boolean = false,
    ): PromotionSendRecord {
        val repo = sendRepository ?: return record
        val receiptsJson = PromotionSendState.encodeReceiptsJson(receipts)
        val pushesJson = if (compactPushes) "[]" else null
        val ok =
            repo.updateProgress(
                workspaceId = workspaceId,
                operationId = record.operationId,
                expectedRevision = record.revision,
                nextStep = nextStep,
                pendingStep = pendingStep,
                pendingIntent = pendingIntent,
                status = status,
                receiptsJson = receiptsJson,
                stepPushesJson = pushesJson,
            )
        if (!ok) {
            throw ApiException(
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
                "Operation ${record.operationId} was updated concurrently by another press. Reload the promotion page.",
                linkedMapOf("operation_id" to record.operationId.toString()),
            )
        }
        return record.copy(
            nextStep = nextStep,
            pendingStep = pendingStep,
            pendingIntent = pendingIntent,
            status = status,
            receiptsJson = receiptsJson,
            stepPushesJson = pushesJson ?: record.stepPushesJson,
            revision = record.revision + 1,
        )
    }

    fun logLakeWarnings(
        warnings: PromotionWire.LakeWarnings?,
        workspaceName: String,
    ) {
        if (warnings == null || warnings.total <= 0) return
        log.warn(
            "event=pipeline.promotion.lake_warnings target={} workspace={} total={} listed={} rows={}",
            targetBaseUrl(),
            workspaceName,
            warnings.total,
            warnings.rows.size,
            MAPPER.writeValueAsString(warnings.rows),
        )
    }

    private companion object {
        val MAPPER = PipelineJson.objectMapper()
    }
}
