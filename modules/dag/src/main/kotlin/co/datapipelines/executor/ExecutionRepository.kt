package co.datapipelines.executor

import co.datapipelines.datasources.IdentityStatementScope
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.ColumnSchema
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** How an execution was initiated (enums.md §18) — the `triggered_via` CHECK constraint's values. */
enum class ExecutionTrigger {
    UI,
    REST,
    MCP,

    /** Spawned by a parent execution's PIPELINE node (metadata-db §4.6 lineage columns). */
    PIPELINE,

    /**
     * A published endpoint served a `GET` request (074). The execution runs in-process
     * as the endpoint's workspace; `executed_by` is the key's owner, and the serve's audit row
     * carries the key id — which is what lets an endpoint key read its own result and no other.
     */
    ENDPOINT,

    /**
     * A schedule fired (#9, scheduler design revision §4, §7). `executed_by` is the SYSTEM identity
     * (R2) and `executed_by_key_kind` is NULL; the schedule and any requesting person are on the
     * scheduler's own `schedule_runs` row, which is the attribution. Visible to every member whose
     * role reaches `execution.read` (R3) — [ExecutionRepository.findByUser]'s scheduled arm.
     */
    SCHEDULE,

    /**
     * A dashboard refresh started a source (#10 L2, dashboards spec §9 step 4). Delegated execution (D50): `executed_by`
     * is the refreshing principal and the run happens WITHOUT consulting that principal's `pipeline.execute` —
     * `dashboard.execute` is the one authorization event. The run has a `directSink` collector, so it writes NO stored
     * result; it is linked to its refresh by `dashboard_refresh_executions` and cancelled only through the refresh's abort.
     */
    DASHBOARD,
}

/**
 * Which KIND of credential started an execution, when a key did (D11, V30 —
 * `pipeline_executions.executed_by_key_kind`; enums.md §18A). Null on the record means a
 * signed-in session.
 *
 * Its own enum in `dag` rather than auth's `ApiKeyKind`, because this module does not depend
 * on auth and the executor does not care what a key IS — only what the run should be
 * attributed as. The values mirror `ApiKeyKind`'s wire names so the surfaces map one-to-one.
 */
enum class ExecutedByKeyKind {
    /** A user API key (REST or MCP): the run is the key owner's, listed as their own. */
    USER,

    /**
     * A published endpoint's key. `executed_by` still names the key's OWNER (the concurrency
     * slot and the audit trail need a user), but the run is NOT that person's: the own-runs
     * filter excludes it, so it lists for workspace admins only — and for the endpoint key
     * itself through the serve audit row (auth.md §7.7).
     */
    ENDPOINT,

    /** Reserved for the promotion peer's credential; nothing writes it today. */
    SERVER,

    /**
     * A `dashboard` key's delegated run (L5, D50): the refresh's executions attribute the KEY
     * (the runtime's own authorization was `dashboard.execute`; the run names the credential
     * that held it), listed as the key identity's own — like every transport kind's runs.
     */
    DASHBOARD,
    ;

    /** The database and wire token — the CHECK constraint's values. */
    val wire: String get() = name.lowercase()

    companion object {
        fun fromWire(token: String?): ExecutedByKeyKind? = token?.let { t -> entries.firstOrNull { it.wire == t } }
    }
}

/**
 * #328 — the record bounds (metadata-db §4.6): a result schema is recorded only WHOLE. 256
 * columns and 128 characters per name are far above every real cursor (the widest staging
 * table the product itself builds is tens of columns); past either, the record is NULL with a
 * `warn` — a release later reads `not_observed`, never a lie. ONE spelling for every writer
 * and reader: the execution write ([ExecutionRepository.recordResult]) and the promotion
 * receiver's validation (`PipelineImportService`, web) both read these constants.
 */
const val MAX_RECORDED_SCHEMA_COLUMNS = 256

/** #328 — the per-column-name half of the record bounds; see [MAX_RECORDED_SCHEMA_COLUMNS]. */
const val MAX_RECORDED_COLUMN_NAME_LENGTH = 128

/** One root the crash sweep moved out of `RUNNING` (#1035), with the final status the evidence decided. */
data class SweptExecution(
    val executionId: UUID,
    val status: ExecutionStatus,
)

/** A provisional child that [ExecutionRepository.settleFamiliesDetailed] just settled, as its row now reads (#1035 R2). */
data class SettledChild(
    val executionId: UUID,
    val pipelineId: UUID,
    val pipelineVersion: Int,
    val correlationId: UUID?,
    val startedAt: Instant,
    val completedAt: Instant,
    val durationMs: Long,
    val failedNodeId: String?,
    val nodeStatsJson: String?,
    val status: ExecutionStatus,
    val errorJson: String?,
)

/**
 * One `pipeline_executions` row (metadata-db §4.6).
 *
 * `result_row_count` / `result_size_bytes` are **history, not availability**: a row saying
 * `resultSizeBytes = 4200` says nothing about whether that result is still fetchable — that is a
 * Redis TTL question, and past the TTL the cursor returns `result.expired`. Both are null for a
 * pipeline with zero caller nodes (legal under D1).
 *
 * The lineage fields (V3) link a composition family: a PIPELINE node's child execution records
 * [parentExecutionId]/[parentNodeId]; [rootExecutionId] is the top ancestor, equal to
 * [executionId] for roots — a null [rootExecutionId] on the record means "I am the root" and the
 * repository persists [executionId] itself (the column is NOT NULL since V3's backfill).
 */
data class ExecutionRecord(
    val executionId: UUID,
    val pipelineId: UUID,
    val pipelineVersion: Int,
    val status: ExecutionStatus,
    val parametersJson: String,
    /** Who ran it (D11): the session's user, or a key's OWNER. The own-runs filter reads it. */
    val executedBy: UUID,
    val triggeredVia: ExecutionTrigger,
    val correlationId: UUID? = null,
    val startedAt: Instant = Instant.now(),
    val completedAt: Instant? = null,
    val durationMs: Long? = null,
    val failedNodeId: String? = null,
    val errorJson: String? = null,
    val nodeStatsJson: String? = null,
    val resultRowCount: Long? = null,
    val resultSizeBytes: Long? = null,
    /**
     * #328 — the caller node's result schema at execution time, the D2 array of
     * `{name, type, nullable}` (ExecutorJson's serialization of the stored
     * `List<ColumnSchema>`). History, exactly like [resultRowCount]: it says what the run
     * PRODUCED, never whether the result is still fetchable. Null for a run with no caller
     * node, a run whose schema was never recorded, and a schema past the record bounds —
     * `pipeline_executions` §4.6; the release flip reads it (versioning §5.3).
     */
    val resultSchemaJson: String? = null,
    val parentExecutionId: UUID? = null,
    val parentNodeId: String? = null,
    val rootExecutionId: UUID? = null,
    /** The credential kind behind [executedBy] when a key started the run; null for a session (D11, V30). */
    val executedByKeyKind: ExecutedByKeyKind? = null,
    /**
     * #1035 (V66) — the commit is durably confirmed (the status says [ExecutionStatus.SUCCESS]) but the caller
     * result could not be delivered. Separate from the status: a delivery failure never changes it.
     */
    val resultUnavailable: Boolean = false,
    /**
     * #1288 (V74) — this run stores a caller result, so it needs an `execution_result_references` row before it can
     * succeed and is never read through its own UUID locator without one.
     */
    val resultReferenceRequired: Boolean = false,
    /** Authorization recorded on admission, independent of content and reference retention. */
    val resultAccess: ResultAccessPins? = null,
) {
    /**
     * D11 — is this run [userId]'s OWN, as the own-runs filter defines it.
     *
     * - For a PERSON: they executed it, and not through an endpoint key. Before #215 an endpoint
     *   key's run was stamped with the key's creator; such a run belongs to the endpoint, not to
     *   that person, and stays out of their own runs forever.
     * - For a KEY's own identity ([byKeyIdentity], #215 record §3.3 / C5): every run stamped with
     *   the identity is the key's — since V34 an endpoint key's runs carry its identity in
     *   `executed_by`, and the identity is nobody else. This is what lets an `api_caller` read
     *   its own results.
     *
     * The SQL twin is [ExecutionRepository.OWN_RUN_PREDICATE], which answers the PERSON form: the
     * own-runs LIST is a person's question — no key reaches a list route (auth `ScopeInterceptor`
     * confines an endpoint key to the serve paths and single-execution reads).
     */
    fun isOwnRunOf(
        userId: UUID,
        byKeyIdentity: Boolean = false,
    ): Boolean = executedBy == userId && (byKeyIdentity || executedByKeyKind != ExecutedByKeyKind.ENDPOINT)
}

/**
 * Persistence for `pipeline_executions` (metadata-db §4.6, module-structure §3.1).
 *
 * `NamedParameterJdbcTemplate` exclusively (§8.1) — explicit SQL, no ORM. The row's lifecycle is
 * INSERT-on-start then exactly one terminal UPDATE, which is why the table has no `updated_at`:
 * `completed_at` already carries that timestamp (metadata-db §4.6).
 *
 * The repository lives in `dag` because `dag` owns the entity; schema creation belongs to `app`'s
 * Flyway alone (§3.1 rule 2) and nothing here creates or alters a table.
 *
 * ## Workspace scoping (slice 2, design §5.3)
 *
 * Executions have no `workspace_id` column — visibility scopes **via a join to the execution's
 * pipeline** (`executions inherit their pipeline's workspace`). Every read takes the active
 * workspace explicitly as `workspaceId` — no default anywhere — so an execution UUID from
 * another workspace simply does not resolve (404 at the surface, never a cross-workspace read).
 * Writes take no workspace: the row's workspace is already implied by its pipeline.
 */
class ExecutionRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    /**
     * #311 — `datapipelines.executor.lifecycle-write-timeout-seconds`: a JDBC `queryTimeout` on
     * exactly the two lifecycle statements ([create], [complete]), the tier that cancels a
     * statement at the driver when the database answers slowly and frees its thread. The bound
     * rides a dedicated `JdbcTemplate` on the same DataSource ([BoundedJdbc]) so no other statement
     * in this repository inherits it — the reads stay unbounded, and the sweep has its own bound
     * ([sweepStatementTimeoutSeconds]). 0 (every direct construction, tests) means unbounded. A
     * server that never answers cannot be reached by a statement timeout at all (measured: pgjdbc's
     * cancel cannot be delivered to a paused Postgres); that case is the CALLER-side bound in `WebEventEmitter`, which reads the same
     * key through `ExecutorConfig`.
     */
    lifecycleWriteTimeoutSeconds: Int = 0,
    /**
     * #326 — the crash sweep's statement bound ([sweepStaleRunning], the only statement on it): a
     * code constant beside the sweep's cadence in `web` (`StaleExecutionSweepScheduler`), never a
     * key. The sweep runs on the one thread every `@Scheduled` job shares (`dp-scheduled`, #316), so
     * an `UPDATE` queued behind an operator's lock would otherwise hold that thread for the lock's
     * whole life. A cancel rolls the `UPDATE` back whole (one statement) and the next tick retries the
     * same predicate. 0 (every direct construction, tests) means unbounded.
     */
    sweepStatementTimeoutSeconds: Int = 0,
) {
    private val lifecycleJdbc: NamedParameterJdbcTemplate =
        BoundedJdbc.bounded(jdbc, lifecycleWriteTimeoutSeconds, "lifecycleWriteTimeoutSeconds")

    private val terminalTransaction = BoundedJdbc.readCommitted(jdbc, lifecycleWriteTimeoutSeconds)

    private val sweepJdbc: NamedParameterJdbcTemplate =
        BoundedJdbc.bounded(jdbc, sweepStatementTimeoutSeconds, "sweepStatementTimeoutSeconds")

    /**
     * Inserts the `RUNNING` row at execution start. [admission] (#1289) runs in the same transaction, after the insert:
     * the execution and its place in line for a shared result exist together or not at all.
     */
    fun create(
        record: ExecutionRecord,
        protectIdentity: Boolean = false,
        admission: ExecutionAdmission? = null,
    ): ExecutionRecord =
        IdentityStatementScope.aroundJdbc(protectIdentity) {
            if (admission == null) {
                insert(record)
            } else {
                val transaction = requireNotNull(terminalTransaction) { "an admission needs a DataSource" }
                transaction.executeWithoutResult {
                    insert(record)
                    admission.admit(record.executionId)
                }
            }
            record
        }

    private fun insert(record: ExecutionRecord) {
        lifecycleJdbc.update(
            """
            INSERT INTO pipeline_executions (
                execution_id, pipeline_id, pipeline_version, status, parameters_json,
                executed_by, executed_by_key_kind, triggered_via, correlation_id, started_at,
                parent_execution_id, parent_node_id, root_execution_id, result_reference_required, result_access_json
            ) VALUES (
                :executionId, :pipelineId, :pipelineVersion, :status, CAST(:parametersJson AS jsonb),
                :executedBy, :executedByKeyKind, :triggeredVia, :correlationId, :startedAt,
                :parentExecutionId, :parentNodeId, :rootExecutionId, :resultReferenceRequired, CAST(:resultAccessJson AS jsonb)
            )
            """.trimIndent(),
            mapOf(
                "executionId" to record.executionId,
                "pipelineId" to record.pipelineId,
                "pipelineVersion" to record.pipelineVersion,
                "status" to record.status.name,
                "parametersJson" to record.parametersJson,
                "executedBy" to record.executedBy,
                "executedByKeyKind" to record.executedByKeyKind?.wire,
                "triggeredVia" to record.triggeredVia.name,
                "correlationId" to record.correlationId,
                "startedAt" to java.sql.Timestamp.from(record.startedAt),
                "parentExecutionId" to record.parentExecutionId,
                "parentNodeId" to record.parentNodeId,
                // NOT NULL since V3: a null rootExecutionId on the record means "I am the root".
                "rootExecutionId" to (record.rootExecutionId ?: record.executionId),
                "resultReferenceRequired" to record.resultReferenceRequired,
                "resultAccessJson" to record.resultAccess?.let(ExecutorJson::write),
            ),
        )
    }

    /**
     * The single terminal UPDATE: status, timings, stats, the resolved Context and — when the
     * pipeline had a caller node — the result's history columns.
     *
     * [contextJson] overwrites `parameters_json` with the FULLY RESOLVED Context the nodes saw:
     * org config, platform keys, parameters, execute-time inputs and every calculator output
     * (calculators design §0.5). The column name is historical — it held the request's parameter
     * object as sent — and `dag-executor.md` §8 says so. `COALESCE` keeps the insert-time value
     * when no snapshot is supplied, so a caller that does not pass one changes nothing.
     *
     * #905 — the result columns take the same `COALESCE`: [resultRowCount] / [resultSizeBytes] are
     * written when passed and otherwise keep what the row holds. The emitter's terminal UPDATE passes
     * neither, and it can land AFTER [recordResult] (it is deferred behind an unconfirmed RUNNING
     * insert, #325) — a plain assignment would overwrite the recorded result with NULL, which every
     * reader takes for "no caller result". `result_schema_json` is [recordResult]'s alone.
     *
     * @return true when a compatible row was updated.
     */
    @Suppress("LongParameterList")
    fun complete(
        executionId: UUID,
        status: ExecutionStatus,
        completedAt: Instant,
        durationMs: Long,
        nodeStatsJson: String,
        failedNodeId: String? = null,
        errorJson: String? = null,
        resultRowCount: Long? = null,
        resultSizeBytes: Long? = null,
        contextJson: String? = null,
        resultUnavailable: Boolean = false,
        protectIdentity: Boolean = false,
    ): Boolean =
        IdentityStatementScope.aroundJdbc(protectIdentity) {
            val parameters =
                mapOf(
                    "executionId" to executionId,
                    "resultUnavailable" to resultUnavailable,
                    "status" to status.name,
                    "completedAt" to java.sql.Timestamp.from(completedAt),
                    "durationMs" to durationMs,
                    "nodeStatsJson" to nodeStatsJson,
                    "failedNodeId" to failedNodeId,
                    "errorJson" to errorJson,
                    "resultRowCount" to resultRowCount,
                    "resultSizeBytes" to resultSizeBytes,
                    "contextJson" to contextJson,
                )
            if ((status != ExecutionStatus.SUCCESS || resultUnavailable) && terminalTransaction != null) {
                terminalTransaction.execute {
                    lifecycleJdbc.query(
                        "SELECT status FROM pipeline_executions WHERE execution_id = :executionId FOR UPDATE",
                        parameters,
                    ) { row, _ -> row.getString("status") }
                    completeLocked(parameters)
                } == true
            } else {
                completeLocked(parameters)
            }
        }

    private fun completeLocked(parameters: Map<String, Any?>): Boolean =
        lifecycleJdbc.update(
            """
            UPDATE pipeline_executions
               SET status = :status,
                   parameters_json = COALESCE(CAST(:contextJson AS jsonb), parameters_json),
                   completed_at = :completedAt,
                   duration_ms = :durationMs,
                   node_stats_json = CAST(:nodeStatsJson AS jsonb),
                   failed_node_id = :failedNodeId,
                   error_json = CAST(:errorJson AS jsonb),
                   result_row_count = COALESCE(CAST(:resultRowCount AS BIGINT), result_row_count),
                   result_size_bytes = COALESCE(CAST(:resultSizeBytes AS BIGINT), result_size_bytes),
                   result_unavailable = result_unavailable OR (:resultUnavailable AND NOT EXISTS (
                       SELECT 1 FROM execution_result_references r WHERE r.execution_id = :executionId
                   ))
             WHERE execution_id = :executionId
               AND ((:status = 'SUCCESS' AND (
                       status IN ('RUNNING', 'SUCCESS')
                       OR (status = 'ABORTED' AND error_json ->> 'code' = '${PipelineErrorCodes.Execution.INSTANCE_LOST}')
                   )) OR (:status <> 'SUCCESS' AND (
                       status IN ('RUNNING', :status)
                       OR (status = 'ABORTED' AND error_json ->> 'code' = '${PipelineErrorCodes.Execution.INSTANCE_LOST}')
                   ) AND NOT EXISTS (SELECT 1 FROM execution_result_references r WHERE r.execution_id = :executionId)))
            """.trimIndent(),
            parameters,
        ) == 1

    /**
     * #1035 — the provisional terminal write of a CHILD in an enrolled family: its work finished,
     * its writes are not durable until the root settles. The row stays `RUNNING` (every reader
     * withholds it) with `settlement_pending` set; the stats and resolved Context the terminal
     * UPDATE would have written are kept so the settled row loses nothing. `completed_at`,
     * `duration_ms` and the final status arrive with [settleFamilies].
     *
     * @return true when a row was updated; false when the execution is unknown or already terminal.
     */
    fun completeProvisionally(
        executionId: UUID,
        nodeStatsJson: String,
        contextJson: String? = null,
        protectIdentity: Boolean = false,
    ): Boolean =
        IdentityStatementScope.aroundJdbc(protectIdentity) {
            lifecycleJdbc.update(
                """
                UPDATE pipeline_executions
                   SET settlement_pending = TRUE,
                       parameters_json = COALESCE(CAST(:contextJson AS jsonb), parameters_json),
                       node_stats_json = CAST(:nodeStatsJson AS jsonb)
                 WHERE execution_id = :executionId AND status = 'RUNNING'
                """.trimIndent(),
                mapOf("executionId" to executionId, "nodeStatsJson" to nodeStatsJson, "contextJson" to contextJson),
            ) == 1
        }

    /**
     * #1035 — the commit-attempt boundary, written by its own autocommit statement BEFORE the root
     * calls the customer database's commit (no metadata transaction spans customer I/O). Once this
     * returns true a stale sweep may no longer label the execution `ABORTED`: the commit may have
     * landed.
     *
     * @return true when the stamp is durable; false when the row is missing or no longer `RUNNING`
     *   (the caller must then refuse to commit).
     */
    fun markCommitAttempt(executionId: UUID): Boolean =
        lifecycleJdbc.update(
            "UPDATE pipeline_executions SET commit_attempted_at = NOW() WHERE execution_id = :executionId AND status = 'RUNNING'",
            mapOf("executionId" to executionId),
        ) == 1

    /** #1035 — stamps the driver's confirmation of the commit; the sweep reads it as SUCCESS evidence. */
    fun markCommitConfirmed(executionId: UUID): Boolean =
        lifecycleJdbc.update(
            """
            UPDATE pipeline_executions SET commit_confirmed_at = NOW()
             WHERE execution_id = :executionId AND status = 'RUNNING' AND commit_attempted_at IS NOT NULL
            """.trimIndent(),
            mapOf("executionId" to executionId),
        ) == 1

    /** #1035 — the confirmed commit's result could not be delivered; the status is unchanged. */
    fun markResultUnavailable(executionId: UUID): Boolean =
        lifecycleJdbc.update(
            "UPDATE pipeline_executions SET result_unavailable = TRUE WHERE execution_id = :executionId",
            mapOf("executionId" to executionId),
        ) == 1

    /**
     * #1035 — settles the provisional children of every family whose ROOT has reached a terminal
     * status: each pending child inherits the root's final status and error record, is stamped with
     * the root's completion time and stops being pending. One statement, idempotent — the emitter
     * calls it right after a root's terminal write, and the stale sweep calls it for a root that a
     * dead instance never got to settle ([rootExecutionId] null).
     *
     * @return the number of children settled.
     */
    fun settleFamilies(rootExecutionId: UUID? = null): Int = settleFamiliesDetailed(rootExecutionId).size

    /**
     * The same settlement, returning every child it settled with the row as it now stands. The emitter
     * publishes each child's terminal history event from this, so a child's history never claims a terminal
     * outcome before its root has decided it (#1035 R2).
     */
    fun settleFamiliesDetailed(rootExecutionId: UUID? = null): List<SettledChild> =
        lifecycleJdbc.query(
            """
            UPDATE pipeline_executions c
               SET status = r.status,
                   settlement_pending = FALSE,
                   completed_at = COALESCE(r.completed_at, NOW()),
                   duration_ms = EXTRACT(EPOCH FROM (COALESCE(r.completed_at, NOW()) - c.started_at)) * 1000,
                   error_json = r.error_json,
                   failed_node_id = CASE WHEN r.status = 'SUCCESS' THEN NULL ELSE c.failed_node_id END
              FROM pipeline_executions r
             WHERE c.settlement_pending
               AND r.execution_id = c.root_execution_id
               AND r.status <> 'RUNNING'
               AND (CAST(:root AS uuid) IS NULL OR c.root_execution_id = CAST(:root AS uuid))
            RETURNING c.execution_id, c.pipeline_id, c.pipeline_version, c.correlation_id, c.started_at, c.completed_at,
                      c.duration_ms, c.failed_node_id, c.node_stats_json::TEXT AS node_stats_json, c.status,
                      c.error_json::TEXT AS error_json
            """.trimIndent(),
            mapOf("root" to rootExecutionId),
        ) { rs, _ ->
            SettledChild(
                executionId = rs.getObject("execution_id", UUID::class.java),
                pipelineId = rs.getObject("pipeline_id", UUID::class.java),
                pipelineVersion = rs.getInt("pipeline_version"),
                correlationId = rs.getObject("correlation_id", UUID::class.java),
                startedAt = rs.getTimestamp("started_at").toInstant(),
                completedAt = rs.getTimestamp("completed_at").toInstant(),
                durationMs = rs.getLong("duration_ms"),
                failedNodeId = rs.getString("failed_node_id"),
                nodeStatsJson = rs.getString("node_stats_json"),
                status = ExecutionStatus.valueOf(rs.getString("status")),
                errorJson = rs.getString("error_json"),
            )
        }

    /**
     * Fills the §4.6 result-history columns (P7 additive API), before or after [complete] — the
     * terminal update keeps what this writes (#905), so the two need no order between them.
     *
     * The terminal event that completes the row carries no result size, and the emitter
     * fires before `PipelineExecutor.execute` returns the `resultRef` — so the surface
     * that receives the `ExecutionResult` describes the stored result and lands
     * `result_row_count` / `result_size_bytes` here. The row must exist: behind a RUNNING insert
     * that outlived its bound the web surfaces order this write behind it
     * (`WebEventEmitter.writeBehindUnconfirmedInsert`, #905). Without them the REST cursor and
     * the §10.2 metadata cannot distinguish "succeeded with a result" from "zero caller
     * nodes" — both would read as NULL.
     *
     * #328 — [resultSchema] rides the same write: the stored result's columns, serialized
     * to the §4.6 `result_schema_json` record. **Bookkeeping, never a gate**: a schema past
     * [MAX_RECORDED_SCHEMA_COLUMNS] columns or [MAX_RECORDED_COLUMN_NAME_LENGTH] per name is
     * recorded as NULL with a `warn` — the execution's completion is never failed for it, and
     * the release of the version simply has nothing recorded (`not_observed`).
     *
     * @return true when a row was updated; false when [executionId] is unknown.
     */
    fun recordResult(
        executionId: UUID,
        resultRowCount: Long,
        resultSizeBytes: Long,
        resultSchema: List<ColumnSchema>? = null,
    ): Boolean =
        jdbc.update(
            """
            UPDATE pipeline_executions
               SET result_row_count = :resultRowCount,
                   result_size_bytes = :resultSizeBytes,
                   result_schema_json = CAST(:resultSchemaJson AS jsonb)
             WHERE execution_id = :executionId
            """.trimIndent(),
            mapOf(
                "executionId" to executionId,
                "resultRowCount" to resultRowCount,
                "resultSizeBytes" to resultSizeBytes,
                "resultSchemaJson" to resultSchema?.let(RecordedResultSchema::jsonOrNull),
            ),
        ) == 1

    /**
     * Writes the LIVE per-node progress of a still-running execution (108 §D, metadata-db §8.3).
     *
     * The same column and the same shape as the terminal write — `node_stats_json` — so every
     * reader that already renders node stats renders progress for free, and nothing new has to be
     * taught to `GET /api/v1/executions/{id}`, the run detail page or `executions_get`.
     *
     * **`AND status = 'RUNNING'` is the whole safety of this method.** Progress is written from a
     * throttled ticker and from node boundaries; a terminal write can land between one of those
     * deciding to write and its UPDATE reaching the database. Without the guard that late progress
     * write would overwrite the FINAL stats of a finished execution with a snapshot that still
     * says a node is running — a corrupted terminal record produced by an observability feature,
     * which is the worst trade in the system. With it, the late write updates zero rows.
     *
     * @return true when a row was updated; false when the execution is unknown or already terminal
     *   (both ordinary, neither an error).
     */
    fun recordProgress(
        executionId: UUID,
        nodeStatsJson: String,
    ): Boolean =
        jdbc.update(
            """
            UPDATE pipeline_executions
               SET node_stats_json = CAST(:nodeStatsJson AS jsonb),
                   heartbeat_at = NOW()
             WHERE execution_id = :executionId AND status = 'RUNNING' AND NOT settlement_pending
            """.trimIndent(),
            mapOf("executionId" to executionId, "nodeStatsJson" to nodeStatsJson),
        ) == 1

    /**
     * Stamps `heartbeat_at` for a running execution (108 §D, V21).
     *
     * The signal is "the instance that owns this row is alive and still working on it". Same
     * `status = 'RUNNING'` guard as [recordProgress] and for a weaker version of the same reason:
     * beating on a terminal row writes nothing anyone reads, and the sweep only looks at RUNNING
     * rows anyway — but a heartbeat that could touch a finished row would make "when did this
     * execution last do anything" unanswerable.
     *
     * @return true when a row was updated; false when the execution is unknown or terminal.
     */
    fun heartbeat(executionId: UUID): Boolean =
        jdbc.update(
            "UPDATE pipeline_executions SET heartbeat_at = NOW() WHERE execution_id = :executionId AND status = 'RUNNING'",
            mapOf("executionId" to executionId),
        ) == 1

    /**
     * One execution's metadata — `GET /api/v1/executions/{id}` (rest-api §10.2). Scoped to
     * [workspaceId] via its pipeline (design §5.3).
     */
    fun findById(
        workspaceId: UUID,
        executionId: UUID,
    ): ExecutionRecord? =
        jdbc
            .query(
                "$SELECT_COLUMNS WHERE execution_id = :executionId AND $WORKSPACE_PREDICATE",
                mapOf("executionId" to executionId, "workspaceId" to workspaceId),
                MAPPER,
            ).singleOrNull()

    /** Executions for one pipeline, newest first — the `idx_executions_pipeline` access path. Scoped to [workspaceId]. */
    fun findByPipeline(
        workspaceId: UUID,
        pipelineId: UUID,
        limit: Int = DEFAULT_PAGE,
        offset: Int = 0,
    ): List<ExecutionRecord> =
        jdbc.query(
            "$SELECT_COLUMNS WHERE pipeline_id = :pipelineId AND $WORKSPACE_PREDICATE" +
                " ORDER BY started_at DESC LIMIT :limit OFFSET :offset",
            mapOf("pipelineId" to pipelineId, "workspaceId" to workspaceId, "limit" to limit, "offset" to offset),
            MAPPER,
        )

    /**
     * The whole execution family (root + descendants), newest first — the `idx_executions_root`
     * access path. A composition family lives entirely in its root pipeline's workspace (a
     * PIPELINE node's child resolves in the parent's workspace), so one predicate scopes it.
     */
    fun findByRoot(
        workspaceId: UUID,
        rootExecutionId: UUID,
    ): List<ExecutionRecord> =
        jdbc.query(
            "$SELECT_COLUMNS WHERE root_execution_id = :root AND $WORKSPACE_PREDICATE ORDER BY started_at DESC",
            mapOf("root" to rootExecutionId, "workspaceId" to workspaceId),
            MAPPER,
        )

    /**
     * Executions triggered by one user within [workspaceId], newest first — the
     * `idx_executions_user` access path.
     *
     * The optional predicates are evaluated **in SQL**: a surface that paginates (rest-api §10.1)
     * must cut the page after filtering, or `has_more` and page fullness are wrong — filtering in
     * memory after `LIMIT` was exactly that bug (gate C, B4). [pipelineId] narrows to one
     * pipeline; it is not an authorization dimension — [userId] is always required, so no null
     * can widen the scope onto another user's history.
     */
    @Suppress("LongParameterList")
    fun findByUser(
        workspaceId: UUID,
        userId: UUID,
        pipelineId: UUID? = null,
        status: ExecutionStatus? = null,
        startedAfter: Instant? = null,
        startedBefore: Instant? = null,
        limit: Int = DEFAULT_PAGE,
        offset: Int = 0,
    ): List<ExecutionRecord> {
        val (where, params) =
            filteredQuery(
                "$OWN_RUN_PREDICATE AND $WORKSPACE_PREDICATE",
                mapOf("userId" to userId, "workspaceId" to workspaceId),
                pipelineId,
                status,
                startedAfter,
                startedBefore,
            )
        return jdbc.query(
            "$SELECT_COLUMNS $where ORDER BY started_at DESC LIMIT :limit OFFSET :offset",
            params + mapOf("limit" to limit, "offset" to offset),
            MAPPER,
        )
    }

    /**
     * #9 R3 — the runs a member WITHOUT `execution.read_all` may see: their OWN runs
     * ([findByUser]'s predicate) **plus every scheduled run of the workspace**
     * ([SCHEDULED_RUN_PREDICATE]) — a scheduled run is attributed to its schedule and visible to
     * every member whose role reaches `execution.read`. Every list a member without
     * `execution.read_all` reads comes through here (#250, #275): the REST listing, the executions
     * screen and the dashboard, the search palette and the explorers' Runs tabs, MCP's
     * `executions_list` and its executions resource — decided in SQL, so a scheduled run never
     * takes a page slot a later visibility filter drops. [findByUser] remains the read for a role
     * WITHOUT `execution.read` that still reaches a runs pane (the promoter, through
     * `pipeline.read`): R3's scheduled arm is that row's, never the pane's.
     */
    @Suppress("LongParameterList")
    fun findVisible(
        workspaceId: UUID,
        userId: UUID,
        pipelineId: UUID? = null,
        status: ExecutionStatus? = null,
        startedAfter: Instant? = null,
        startedBefore: Instant? = null,
        limit: Int = DEFAULT_PAGE,
        offset: Int = 0,
    ): List<ExecutionRecord> {
        val (where, params) =
            filteredQuery(
                "($OWN_RUN_PREDICATE OR $SCHEDULED_RUN_PREDICATE) AND $WORKSPACE_PREDICATE",
                mapOf("userId" to userId, "workspaceId" to workspaceId),
                pipelineId,
                status,
                startedAfter,
                startedBefore,
            )
        return jdbc.query(
            "$SELECT_COLUMNS $where ORDER BY started_at DESC LIMIT :limit OFFSET :offset",
            params + mapOf("limit" to limit, "offset" to offset),
            MAPPER,
        )
    }

    /**
     * Every execution **in [workspaceId]**, newest first — the **admin** listing behind
     * `GET /executions` (rest-api §10.1) when the principal holds `admin` and is therefore not
     * confined to their own runs (auth §7.6). Deliberately a separate method rather than a
     * nullable `userId` on [findByUser]: "list across all users" is an authorization decision,
     * and a method whose scoping vanishes when an argument happens to be null is one null away
     * from leaking another user's history. The workspace scope, by contrast, is never nullable —
     * an admin's listing spans the workspace's users, never other workspaces (design §5.3).
     *
     * @param pipelineId when set, the same `pipeline_id` filter §10.1 documents — served by
     *   `idx_executions_pipeline (pipeline_id, started_at DESC)`. Unfiltered, this sorts on
     *   `started_at` with no index of its own to lean on (metadata-db §4.6 indexes all lead with
     *   another column); that is acceptable for a paginated admin-only path and is the reason
     *   [limit] is bounded by default rather than optional.
     *
     * The optional status/time predicates are SQL-level for the same reason as [findByUser]'s
     * (gate C, B4): pagination must happen after filtering, not before it.
     */
    @Suppress("LongParameterList")
    fun findAll(
        workspaceId: UUID,
        pipelineId: UUID? = null,
        status: ExecutionStatus? = null,
        startedAfter: Instant? = null,
        startedBefore: Instant? = null,
        limit: Int = DEFAULT_PAGE,
        offset: Int = 0,
    ): List<ExecutionRecord> {
        val (where, params) =
            filteredQuery(
                WORKSPACE_PREDICATE,
                mapOf("workspaceId" to workspaceId),
                pipelineId,
                status,
                startedAfter,
                startedBefore,
            )
        return jdbc.query(
            "$SELECT_COLUMNS $where ORDER BY started_at DESC LIMIT :limit OFFSET :offset",
            params + mapOf("limit" to limit, "offset" to offset),
            MAPPER,
        )
    }

    /**
     * Builds the WHERE clause and its parameters from the optional §10.1 filters. Every value is
     * bound, never interpolated — only the clause *shape* is composed.
     */
    private fun filteredQuery(
        baseClause: String?,
        baseParams: Map<String, Any?>,
        pipelineId: UUID?,
        status: ExecutionStatus?,
        startedAfter: Instant?,
        startedBefore: Instant?,
    ): Pair<String, Map<String, Any?>> {
        val clauses = mutableListOf<String>()
        listOfNotNull(baseClause).forEach(clauses::add)
        val params = baseParams.toMutableMap()
        if (pipelineId != null) {
            clauses += "pipeline_id = :pipelineId"
            params["pipelineId"] = pipelineId
        }
        if (status != null) {
            clauses += "status = :status"
            params["status"] = status.name
        }
        if (startedAfter != null) {
            clauses += "started_at >= :startedAfter"
            params["startedAfter"] = java.sql.Timestamp.from(startedAfter)
        }
        if (startedBefore != null) {
            clauses += "started_at <= :startedBefore"
            params["startedBefore"] = java.sql.Timestamp.from(startedBefore)
        }
        val where = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        return where to params
    }

    /**
     * The crash sweep (metadata-db §8.3): `RUNNING` rows older than
     * `datapipelines.executions.stale-timeout-minutes` belong to an instance that died.
     *
     * This is **not** a cancellation (§8.3): nothing is running any more, so there is no statement
     * to cancel and no `execution_aborted` event — only the persisted status changes, recorded
     * with `pipeline.execution.instance_lost`.
     *
     * `duration_ms` is written like every other terminal transition (F1, metadata-db §8.3): a swept
     * row that carried `completed_at` but a null duration was the one terminal shape a consumer had
     * to special-case, for no reason.
     *
     * The error envelope is built **here** (F2) rather than taken from the caller. The code is
     * `pipeline.execution.instance_lost` and there is exactly one correct spelling of it; letting
     * each caller pass a string invited two.
     *
     * ## Two conditions, OR'd, and neither replaces the other (108 §D)
     *
     * `heartbeat_at` (V21) is stamped every `heartbeat-seconds` by the instance that owns the row,
     * so a stamp older than three beats (~45 s) means that instance is gone. That is the condition
     * that matters: before it, a row a crashed instance left behind stayed RUNNING for
     * `stale-timeout-minutes` — sixty of them — and the agent in T199 waited the full hour not
     * knowing its run was dead.
     *
     * The age condition stays, restricted to rows with NO stamp. A pre-V21 instance never writes
     * one, and reaping its live executions after 45 s on the strength of a column it does not know
     * about would abort perfectly healthy runs during a rolling upgrade. So: stamped rows are
     * judged by the stamp, unstamped rows by their age, and the sweep is safe across the version
     * boundary in both directions.
     *
     * The one statement on the sweep's bound (#326, [sweepStatementTimeoutSeconds]): cancelled at the
     * bound it surfaces as the caller's `DataAccessException` with SQLState `57014`, nothing swept.
     *
     * @return the number of stale rows swept; a pending child settled together with its root is not counted.
     */
    fun sweepStaleRunning(
        olderThan: Instant,
        heartbeatOlderThan: Instant,
    ): Int = sweepStaleRunningDetailed(olderThan, heartbeatOlderThan).size

    /**
     * [sweepStaleRunning] with each swept root's final status (#1035): the caller raises one alert per
     * [ExecutionStatus.OUTCOME_UNKNOWN] it finds.
     *
     * ## One statement decides (#1035 R1)
     *
     * The three-way label (confirmed → SUCCESS, attempted but unconfirmed → OUTCOME_UNKNOWN, neither →
     * ABORTED) is ONE `UPDATE` whose `CASE` reads the row's commit stamps. Three ordered statements let a
     * stamp written between them classify the row on the evidence of an earlier instant: an attempt stamped
     * after the "unknown" statement and before the "aborted" one ended ABORTED, a confirmation stamped after
     * the "success" statement ended unknown. Inside one statement Postgres (READ COMMITTED) re-reads a row a
     * concurrent writer changed, re-checks the `WHERE` and computes the `SET` list from that NEWEST version —
     * the label always matches the evidence the row held when it was written, whichever stamp lands first.
     *
     * The stamps themselves are written only while the row is `RUNNING` ([markCommitAttempt],
     * [markCommitConfirmed]), so a stamp that arrives AFTER this statement changed the status updates nothing:
     * the executing instance sees `false`, refuses to commit (attempt) or leaves the sweep's honest
     * "may have committed" label standing until its own terminal write (confirmation). A row whose heartbeat
     * resumed after the scan is no longer stale when the statement re-checks it and is left `RUNNING`.
     *
     * @return the swept roots with their final status; a pending child settled together with its root is
     *   not listed.
     */
    fun sweepStaleRunningDetailed(
        olderThan: Instant,
        heartbeatOlderThan: Instant,
    ): List<SweptExecution> {
        val params =
            mapOf(
                "olderThan" to java.sql.Timestamp.from(olderThan),
                "heartbeatOlderThan" to java.sql.Timestamp.from(heartbeatOlderThan),
                "unknownJson" to OUTCOME_UNKNOWN_JSON,
                "lostJson" to INSTANCE_LOST_JSON,
            )
        val swept =
            sweepJdbc.query(
                """
                UPDATE pipeline_executions
                   SET status = CASE WHEN commit_confirmed_at IS NOT NULL THEN 'SUCCESS'
                                     WHEN commit_attempted_at IS NOT NULL THEN 'OUTCOME_UNKNOWN'
                                     ELSE 'ABORTED' END,
                       completed_at = COALESCE(commit_confirmed_at, NOW()),
                       duration_ms = EXTRACT(EPOCH FROM (COALESCE(commit_confirmed_at, NOW()) - started_at)) * 1000,
                       error_json = CASE WHEN commit_confirmed_at IS NOT NULL THEN error_json
                                         WHEN commit_attempted_at IS NOT NULL THEN CAST(:unknownJson AS jsonb)
                                         ELSE CAST(:lostJson AS jsonb) END,
                       result_unavailable = result_unavailable OR commit_confirmed_at IS NOT NULL
                 WHERE status = 'RUNNING' AND NOT settlement_pending
                   AND $STALE_PREDICATE
                   AND $NOT_WAITING
                RETURNING execution_id, status
                """.trimIndent(),
                params,
            ) { rs, _ -> SweptExecution(rs.getObject("execution_id", UUID::class.java), ExecutionStatus.valueOf(rs.getString("status"))) }
        settleFamilies()
        return swept
    }

    private companion object {
        const val DEFAULT_PAGE = 50

        /**
         * Executions inherit their pipeline's workspace (design §5.3) — the scoping predicate
         * every read shares. An EXISTS subquery rather than a JOIN, so the unchanged,
         * unqualified `SELECT_COLUMNS` above keeps working and no column can become ambiguous.
         */
        const val WORKSPACE_PREDICATE =
            "EXISTS(SELECT 1 FROM pipelines p WHERE p.id = pipeline_executions.pipeline_id AND p.workspace_id = :workspaceId)"

        /**
         * D11 — "the caller's OWN runs": executed by them, and not through an endpoint key (the
         * pre-#215 endpoint runs stamped with a key's creator). The Kotlin twin is
         * [ExecutionRecord.isOwnRunOf] in its person form; both must say the same thing, because
         * the list filters in SQL and the single-record reads filter in memory. The twin's
         * key-identity form has no SQL counterpart because no key lists executions.
         */
        const val OWN_RUN_PREDICATE =
            "executed_by = :userId AND (executed_by_key_kind IS NULL OR executed_by_key_kind <> 'endpoint')"

        /**
         * #9 R3 — a SCHEDULED run is visible to every member whose role reaches `execution.read`,
         * not only to its executor (the system identity, who reads nothing). The Kotlin twin is the
         * schedule branch of `ExecutionRecord.visibleTo` (web). It lifts visibility, never
         * ownership: cancelling a scheduled run still needs `execution.cancel_all`.
         */
        const val SCHEDULED_RUN_PREDICATE = "triggered_via = 'SCHEDULE'"

        /** The one place the crash sweep's error envelope is written (F2). */
        val INSTANCE_LOST_JSON = """{"code":"${PipelineErrorCodes.Execution.INSTANCE_LOST}"}"""

        /** #1035 — the envelope of an execution the sweep found inside its commit window. */
        val OUTCOME_UNKNOWN_JSON = """{"code":"${PipelineErrorCodes.Execution.LOCAL_WRITE_COMMIT_FAILED}"}"""

        /** The two abandonment conditions of the crash sweep (108 §D), shared by its three branches. */
        const val STALE_PREDICATE =
            "(heartbeat_at < :heartbeatOlderThan OR (heartbeat_at IS NULL AND started_at < :olderThan))"

        /** #1289 — an execution still waiting for a shared result, inside its deadline, is not abandoned. */
        const val NOT_WAITING =
            "NOT EXISTS (SELECT 1 FROM result_waiters w WHERE w.execution_id = pipeline_executions.execution_id " +
                "AND w.state = 'WAITING' AND w.deadline > clock_timestamp())"

        val SELECT_COLUMNS =
            """
            SELECT execution_id, pipeline_id, pipeline_version, status, parameters_json::TEXT AS parameters_json,
                   executed_by, executed_by_key_kind, triggered_via, correlation_id, started_at, completed_at, duration_ms,
                   failed_node_id, error_json::TEXT AS error_json, node_stats_json::TEXT AS node_stats_json,
                   result_row_count, result_size_bytes, result_schema_json::TEXT AS result_schema_json,
                   parent_execution_id, parent_node_id, root_execution_id, result_unavailable, result_reference_required,
                   result_access_json::TEXT AS result_access_json
              FROM pipeline_executions
            """.trimIndent()

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                ExecutionRecord(
                    executionId = rs.getObject("execution_id", UUID::class.java),
                    pipelineId = rs.getObject("pipeline_id", UUID::class.java),
                    pipelineVersion = rs.getInt("pipeline_version"),
                    status = ExecutionStatus.valueOf(rs.getString("status")),
                    parametersJson = rs.getString("parameters_json"),
                    executedBy = rs.getObject("executed_by", UUID::class.java),
                    executedByKeyKind = ExecutedByKeyKind.fromWire(rs.getString("executed_by_key_kind")),
                    triggeredVia = ExecutionTrigger.valueOf(rs.getString("triggered_via")),
                    correlationId = rs.getObject("correlation_id", UUID::class.java),
                    startedAt = rs.getTimestamp("started_at").toInstant(),
                    completedAt = rs.getTimestamp("completed_at")?.toInstant(),
                    durationMs = rs.getObject("duration_ms")?.let { (it as Number).toLong() },
                    failedNodeId = rs.getString("failed_node_id"),
                    errorJson = rs.getString("error_json"),
                    nodeStatsJson = rs.getString("node_stats_json"),
                    resultRowCount = rs.getObject("result_row_count")?.let { (it as Number).toLong() },
                    resultSizeBytes = rs.getObject("result_size_bytes")?.let { (it as Number).toLong() },
                    resultSchemaJson = rs.getString("result_schema_json"),
                    parentExecutionId = rs.getObject("parent_execution_id", UUID::class.java),
                    parentNodeId = rs.getString("parent_node_id"),
                    rootExecutionId = rs.getObject("root_execution_id", UUID::class.java),
                    resultUnavailable = rs.getBoolean("result_unavailable"),
                    resultReferenceRequired = rs.getBoolean("result_reference_required"),
                    resultAccess = rs.getString("result_access_json")?.let { ExecutorJson.mapper.readValue<ResultAccessPins>(it) },
                )
            }
    }
}
