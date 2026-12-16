package co.datapipelines.web.executions

import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutorJson
import co.datapipelines.executor.ResultReader
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.StoredResultView
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.typesystem.DatapipelinesException
import java.util.UUID

/**
 * The §10.2 execution-metadata projection — ONE spelling for every reader of
 * `GET …/executions/{id}`: the framework route ([ExecutionsController]) and the business-path
 * paging route (keys v2 A16/B3, [co.datapipelines.web.endpoints.PublishedExecutionPagingService]).
 * Extracted from the controller the day a second reader appeared, because two projections of
 * the same record is exactly the drift the cursor's visibility rule was extracted to prevent.
 */
class ExecutionMetadataProjection(
    private val executions: PipelineRepository,
    private val results: ExecutionResults,
    private val resultUrls: ResultUrlFactory,
) {
    /**
     * The §10.2 projection for ONE record, its draft marker computed here. [reader] is judged against the run's own
     * access pins first (#1288): a reader who may not have the result may not learn the run's outcome from it either.
     */
    fun project(
        record: ExecutionRecord,
        workspaceId: UUID,
        reader: ResultReader,
        includeResult: Boolean,
    ): Map<String, Any?> {
        results.requireAuthorized(record.executionId, reader)
        val releasedAt = executions.releasedAtFor(workspaceId, listOf(record.pipelineId to record.pipelineVersion))
        return record.toMetadata(draftRun(record, releasedAt), if (includeResult) fetchable(record, reader) else null)
    }

    /** The §10.2 projection with a precomputed draft marker — the listing's bulk read; it never names a result. */
    fun project(
        record: ExecutionRecord,
        draftRun: Boolean,
    ): Map<String, Any?> = record.toMetadata(draftRun, result = null)

    /**
     * The stored result while it is actually fetchable (§10.2). One that is alive and cannot be read (#1288) is not:
     * the metadata, which the store does not hold, is still answered, and the cursor says why the rows are missing.
     */
    private fun fetchable(
        record: ExecutionRecord,
        reader: ResultReader,
    ): StoredResultView? {
        if (record.status != ExecutionStatus.SUCCESS || record.resultUnavailable || record.resultRowCount == null) return null
        return try {
            results.describe(record.executionId, reader)
        } catch (e: DatapipelinesException) {
            if (e.code != PipelineErrorCodes.Result.STORAGE_UNAVAILABLE) throw e
            null
        }
    }

    /** versioning §8: draft run ⇔ `started_at < released_at`, or no `released_at` at all. */
    fun draftRun(
        record: ExecutionRecord,
        releasedAt: Map<Pair<UUID, Int>, java.time.Instant?>,
    ): Boolean {
        val at = releasedAt[record.pipelineId to record.pipelineVersion]
        return at == null || record.startedAt.isBefore(at)
    }

    private fun ExecutionRecord.toMetadata(
        draftRun: Boolean,
        result: StoredResultView?,
    ): Map<String, Any?> =
        buildMap {
            put("execution_id", executionId.toString())
            put("pipeline_id", pipelineId.toString())
            put("pipeline_version", pipelineVersion)
            put("status", status.name)
            // The §8 draft marker: this execution ran a version that was a draft at the time
            // (or still is / was discarded). Informational — a label in history, nothing more.
            put("draft_run", draftRun)
            put("parameters", ExecutorJson.mapper.readTree(parametersJson))
            put("started_at", startedAt.toString())
            put("completed_at", completedAt?.toString())
            put("duration_ms", durationMs)
            put("node_stats", nodeStatsJson?.let { ExecutorJson.mapper.readTree(it) })
            put("error", errorJson?.let { ExecutorJson.mapper.readTree(it) })
            put("failed_node_id", failedNodeId)
            put("correlation_id", correlationId?.toString())
            // D11 (2026-09-20, rest-api §10.2): `executed_by` replaced `triggered_by`; the key kind
            // says whether a key ran it and which kind (null = a signed-in session).
            put("executed_by", executedBy.toString())
            put("executed_by_key_kind", executedByKeyKind?.wire)
            put("triggered_via", triggeredVia.name)
            put("result_row_count", resultRowCount)
            put("result_size_bytes", resultSizeBytes)
            // #1035: SUCCESS whose commit is confirmed but whose caller result was never delivered.
            // A separate flag, never a status: a transport failure does not change an outcome.
            put("result_unavailable", resultUnavailable)
            // The composition lineage V3 added (metadata-db §4.6). The history UI renders it and
            // the repository has always selected it; only this projection dropped it, so an API
            // client could see a child execution but never learn it was one (T1). Null parents mark
            // a root; `root_execution_id` is NOT NULL since V3's backfill and equals `execution_id`
            // for a root, so `?root_execution_id=` grouping needs no special case.
            put("parent_execution_id", parentExecutionId?.toString())
            put("parent_node_id", parentNodeId)
            put("root_execution_id", rootExecutionId?.toString())
            if (result != null) {
                put("result_url", resultUrls.urlFor(executionId))
                put("result_expires_at", result.expiresAt.toString())
            }
        }
}
