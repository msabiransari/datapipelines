package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * `execution_result_references` (metadata-db §4.74, V74): which stored content an execution's caller result is.
 *
 * The success and its binding are ONE statement — a data-modifying CTE that moves the row from `RUNNING` to `SUCCESS`
 * and inserts the binding from what it updated — so they commit or roll back together without a transaction manager in
 * this module, and a lost connection can never leave one without the other. The status guard is what orders it against
 * a competing terminal write: whichever lands second finds nothing to do. One terminal status is not a decision of the
 * run but another instance's guess — the crash sweep's `instance_lost` — and the run that turns out to be alive
 * corrects it, as its terminal write always could.
 *
 * [writeTimeoutSeconds] is the lifecycle writes' bound (`datapipelines.executor.lifecycle-write-timeout-seconds`).
 */
class ExecutionResultReferenceRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    writeTimeoutSeconds: Int = 0,
) : ResultBindings {
    private val writeJdbc: NamedParameterJdbcTemplate = BoundedJdbc.bounded(jdbc, writeTimeoutSeconds, "writeTimeoutSeconds")
    private val settlement = BoundedJdbc.readCommitted(jdbc, writeTimeoutSeconds)

    override fun bindSuccess(
        binding: ExecutionResultBinding,
        success: BoundSuccess,
    ): Boolean = writeJdbc.update(BIND_SQL, parametersOf(binding) + successParametersOf(success)) == 1

    override fun settleBinding(
        executionId: UUID,
        success: BoundSuccess,
        commitConfirmed: Boolean,
    ): BindingSettlement =
        try {
            settlement?.execute {
                settleLocked(executionId, success, commitConfirmed)
            } ?: BindingSettlement.Unconfirmed
        } catch (_: DataAccessException) {
            BindingSettlement.Unconfirmed
        } catch (_: org.springframework.transaction.TransactionException) {
            BindingSettlement.Unconfirmed
        }

    private fun settleLocked(
        executionId: UUID,
        success: BoundSuccess,
        commitConfirmed: Boolean,
    ): BindingSettlement {
        val timings = successParametersOf(success) + ("executionId" to executionId)
        val locked =
            writeJdbc
                .query(
                    "SELECT status, result_unavailable, commit_confirmed_at FROM pipeline_executions " +
                        "WHERE execution_id = :executionId FOR UPDATE",
                    timings,
                ) { row, _ -> row.getTimestamp("commit_confirmed_at") != null }
                .singleOrNull()
                ?: return BindingSettlement.FencedFailed
        val bound =
            writeJdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM execution_result_references WHERE execution_id = :executionId)",
                timings,
                Boolean::class.java,
            ) == true
        if (bound) {
            if (success.settlesStatus) writeJdbc.update(RECONCILE_SQL, timings)
            return BindingSettlement.Bound
        }
        val unavailable = success.settlesStatus && (commitConfirmed || locked)
        val error = ResultFailureSanitizer.unavailable(executionId, "binding_unconfirmed")
        val errorJson = ExecutorJson.write(MappedError(error.code, error.message.orEmpty(), error.details))
        writeJdbc.update(FENCE_SQL, timings + mapOf("unavailable" to unavailable, "errorJson" to errorJson))
        return if (unavailable) BindingSettlement.FencedUnavailable else BindingSettlement.FencedFailed
    }

    private fun successParametersOf(success: BoundSuccess): Map<String, Any?> =
        mapOf(
            "settles" to success.settlesStatus,
            "completedAt" to Timestamp.from(success.completedAt),
            "durationMs" to success.durationMs,
            "rowCount" to success.rowCount,
            "sizeBytes" to success.sizeBytes,
            "schemaJson" to RecordedResultSchema.jsonOrNull(success.schema),
        )

    private fun parametersOf(binding: ExecutionResultBinding): Map<String, Any?> =
        mapOf(
            "executionId" to binding.executionId,
            "kind" to binding.reference.kind.name,
            "locator" to binding.reference.locator,
            "fillId" to (binding.reference as? ResultReference.Reusable)?.fillId,
            "callerId" to binding.pins.callerId,
            "actorId" to binding.pins.actorId,
            "workspaceId" to binding.pins.workspaceId,
            "audience" to binding.pins.audience.wire,
            "method" to binding.pins.method,
            "route" to binding.pins.normalizedRoute,
            "operationId" to binding.pins.operationId,
            "operationVersion" to binding.pins.operationVersion,
            "resourceJson" to ExecutorJson.write(binding.resource),
            "scopeJson" to ExecutorJson.write(binding.pins.scope),
            "revisionsJson" to ExecutorJson.write(binding.pins.revisions),
            "resultAccessJson" to ExecutorJson.write(binding.pins),
            "attributionJson" to ExecutorJson.write(binding.attribution),
            "expiresAt" to Timestamp.from(binding.expiresAt),
        )

    override fun locate(executionId: UUID): ResultLocation =
        jdbc
            .query(LOCATE_SQL, mapOf("executionId" to executionId), LOCATION_MAPPER)
            .singleOrNull()
            // No such execution: nothing was ever admitted under the id, so nothing may be read by it.
            ?: ResultLocation.Unbound

    override fun deleteExpiredBefore(
        cutoff: Instant,
        limit: Int,
    ): Int =
        writeJdbc.update(
            """
            DELETE FROM execution_result_references
             WHERE execution_id IN (
                   SELECT execution_id FROM execution_result_references
                    WHERE expires_at < :cutoff ORDER BY expires_at LIMIT :limit)
            """.trimIndent(),
            mapOf("cutoff" to Timestamp.from(cutoff), "limit" to limit),
        )

    private companion object {
        val BIND_SQL =
            """
            WITH settled AS (
                UPDATE pipeline_executions
                   SET status = CASE WHEN :settles THEN 'SUCCESS' ELSE status END,
                       completed_at = CASE WHEN :settles THEN CAST(:completedAt AS timestamptz) ELSE completed_at END,
                       duration_ms = CASE WHEN :settles THEN :durationMs ELSE duration_ms END,
                       result_row_count = :rowCount,
                       result_size_bytes = :sizeBytes,
                       result_schema_json = CAST(:schemaJson AS jsonb),
                       result_access_json = COALESCE(result_access_json, CAST(:resultAccessJson AS jsonb)),
                       error_json = CASE WHEN :settles THEN NULL ELSE error_json END
                 WHERE execution_id = :executionId AND result_reference_required AND NOT result_unavailable
                   AND (status = 'RUNNING'
                        OR (:settles AND status = 'ABORTED' AND error_json ->> 'code' = '${PipelineErrorCodes.Execution.INSTANCE_LOST}'))
                RETURNING execution_id
            )
            INSERT INTO execution_result_references (
                execution_id, kind, locator, fill_id, caller_id, actor_id, workspace_id, audience, method,
                normalized_route, operation_id, operation_version, resource_json, scope_json, revisions_json,
                attribution_json, expires_at)
            SELECT execution_id, :kind, :locator, CAST(:fillId AS uuid), :callerId, :actorId, :workspaceId, :audience, :method,
                   :route, :operationId, :operationVersion, CAST(:resourceJson AS jsonb), CAST(:scopeJson AS jsonb),
                   CAST(:revisionsJson AS jsonb), CAST(:attributionJson AS jsonb), CAST(:expiresAt AS timestamptz)
              FROM settled
            """.trimIndent()

        val RECONCILE_SQL =
            """
            UPDATE pipeline_executions
               SET status = 'SUCCESS', result_unavailable = FALSE, error_json = NULL,
                   completed_at = COALESCE(completed_at, CAST(:completedAt AS timestamptz)),
                   duration_ms = COALESCE(duration_ms, :durationMs)
             WHERE execution_id = :executionId
            """.trimIndent()

        val FENCE_SQL =
            """
            UPDATE pipeline_executions
               SET status = CASE WHEN :unavailable THEN 'SUCCESS' ELSE 'FAILED' END,
                   result_unavailable = :unavailable, settlement_pending = FALSE,
                   completed_at = CAST(:completedAt AS timestamptz), duration_ms = :durationMs,
                   error_json = CASE WHEN :unavailable THEN NULL ELSE CAST(:errorJson AS jsonb) END
             WHERE execution_id = :executionId
               AND (status = 'RUNNING' OR (status = 'ABORTED' AND error_json ->> 'code' = '${PipelineErrorCodes.Execution.INSTANCE_LOST}'))
            """.trimIndent()

        val LOCATE_SQL =
            """
            SELECT e.execution_id, e.result_reference_required, e.result_access_json::TEXT AS result_access_json,
                   r.locator, r.caller_id, r.actor_id, r.workspace_id, r.audience,
                   r.method, r.normalized_route, r.operation_id, r.operation_version, r.resource_json::TEXT AS resource_json,
                   r.scope_json::TEXT AS scope_json, r.revisions_json::TEXT AS revisions_json,
                   r.attribution_json::TEXT AS attribution_json, r.expires_at
              FROM pipeline_executions e
              LEFT JOIN execution_result_references r ON r.execution_id = e.execution_id
             WHERE e.execution_id = :executionId
            """.trimIndent()

        val LOCATION_MAPPER =
            RowMapper { rs, _ ->
                val executionId = rs.getObject("execution_id", UUID::class.java)
                val pins = rs.getString("result_access_json")?.let { ExecutorJson.mapper.readValue<ResultAccessPins>(it) }
                val required = rs.getBoolean("result_reference_required")
                when {
                    rs.getString("locator") != null -> {
                        ResultLocation.Bound(bindingOf(rs, executionId, pins ?: legacyPinsOf(rs)))
                    }

                    pins != null -> {
                        ResultLocation.Admitted(executionId, pins, required)
                    }

                    required -> {
                        ResultLocation.Unbound
                    }

                    else -> {
                        ResultLocation.Legacy(ResultReference.ExecutionSpecific(executionId))
                    }
                }
            }

        private fun bindingOf(
            rs: ResultSet,
            executionId: UUID,
            pins: ResultAccessPins,
        ) = ExecutionResultBinding(
            executionId = executionId,
            reference = ResultReference.parse(rs.getString("locator")),
            pins = pins,
            resource = ExecutorJson.mapper.readValue(rs.getString("resource_json")),
            attribution = ExecutorJson.mapper.readValue(rs.getString("attribution_json")),
            expiresAt = rs.getTimestamp("expires_at").toInstant(),
        )

        private fun legacyPinsOf(rs: ResultSet) =
            ResultAccessPins(
                callerId = rs.getObject("caller_id", UUID::class.java),
                actorId = rs.getObject("actor_id", UUID::class.java),
                workspaceId = rs.getObject("workspace_id", UUID::class.java),
                audience = ResultAudience.fromWire(rs.getString("audience")),
                method = rs.getString("method"),
                normalizedRoute = rs.getString("normalized_route"),
                operationId = rs.getString("operation_id"),
                operationVersion = rs.getInt("operation_version"),
                scope = ExecutorJson.mapper.readValue(rs.getString("scope_json")),
                revisions = ExecutorJson.mapper.readValue(rs.getString("revisions_json")),
            )
    }
}
