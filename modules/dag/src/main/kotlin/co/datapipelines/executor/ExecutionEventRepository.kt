package co.datapipelines.executor

import co.datapipelines.datasources.IdentityStatementScope
import co.datapipelines.events.SseEventType
import com.fasterxml.jackson.annotation.JsonIgnore
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * One `execution_events` row (metadata-db §4.7).
 *
 * [eventId] is monotonic **per execution** (1, 2, 3…) and is what `UNIQUE (execution_id,
 * event_id)` enforces — it is the SSE `id:` clients use for gap detection (rest-api §6.7), not a
 * surrogate key.
 */
data class ExecutionEventRecord(
    val executionId: UUID,
    val eventId: Int,
    val eventType: String,
    val timestamp: Instant,
    val payloadJson: String,
    /** Write-side metadata carried with the row through batching and retry. */
    @get:JsonIgnore val protectIdentity: Boolean = false,
)

/**
 * Persistence for `execution_events` (metadata-db §4.7) — the **durable 7-day** event record.
 *
 * This is not the store a live or just-finished consumer reads from: that is the 1-hour Redis
 * event log, which `web` owns (module-structure §5.9). Both are written; only this one survives
 * past the hour, and they expire on different clocks by design (D9).
 *
 * Append-only and immutable: no `updated_at`, and the only DELETE is the retention job.
 */
class ExecutionEventRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    /**
     * #326 — the retention DELETE's statement bound ([deleteOlderThan], the only statement on it): a
     * code constant beside the retention's cadence in `web` (`ExecutionEventRetentionScheduler`), never
     * a key. The appends and reads stay unbounded ([BoundedJdbc]'s dedicated template). 0 (every direct
     * construction, tests) means unbounded.
     */
    statementTimeoutSeconds: Int = 0,
) {
    private val retentionJdbc: NamedParameterJdbcTemplate =
        BoundedJdbc.bounded(jdbc, statementTimeoutSeconds, "statementTimeoutSeconds")

    /**
     * Appends one event.
     *
     * A duplicate `(execution_id, event_id)` violates `uq_events_execution_event` and surfaces as
     * a `DuplicateKeyException` — deliberately not swallowed: a repeated sequence number means the
     * emitter lost count, and silently dropping the row would hide it while corrupting replay.
     */
    fun append(record: ExecutionEventRecord) {
        IdentityStatementScope.aroundJdbc(record.protectIdentity) {
            jdbc.update(
                """
                INSERT INTO execution_events (execution_id, event_id, event_type, timestamp, payload_json)
                VALUES (:executionId, :eventId, :eventType, :timestamp, CAST(:payloadJson AS jsonb))
                """.trimIndent(),
                mapOf(
                    "executionId" to record.executionId,
                    "eventId" to record.eventId,
                    "eventType" to record.eventType,
                    "timestamp" to Timestamp.from(record.timestamp),
                    "payloadJson" to record.payloadJson,
                ),
            )
        }
    }

    /**
     * Appends [records] as ONE JDBC batch in ONE transaction — one statement text, one commit — for
     * the batching writer's group commit (#266, dag-executor §10).
     *
     * **One transaction, explicitly.** In autocommit mode PgJDBC does NOT run a large batch as one
     * transaction: it syncs every ~256 statements, and each chunk commits on its own (measured:
     * a 500-row batch refused at row 500 left 255 rows behind — `ExecutionRepositoriesIntegrationTest`
     * pins it). So the batch runs on one connection with autocommit off and commits once: all of it
     * lands or none of it does, and the store pays one commit for N rows. Called inside a caller's
     * transaction (none does today) it joins that transaction and leaves the commit to it.
     *
     * **Retry dedup.** Each row is `INSERT … ON CONFLICT (execution_id, event_id) DO NOTHING`, so a
     * row the store already holds — a batch re-sent after an indeterminate commit — is a no-op.
     * What a no-op may NOT do is hide the case [append] refuses: a DIFFERENT event claiming a taken
     * sequence number (the emitter lost count). So every row the conflict clause skipped is compared,
     * by content, with the row that holds its key — type, timestamp and payload (as JSONB, so key
     * order and whitespace do not count) — and a mismatch rolls the batch back and throws the same
     * `DuplicateKeyException` [append] would. The writer then retries the batch one row at a time,
     * which commits the others and isolates the clash as its poison row.
     *
     * A row the store refuses outright (a foreign key, a payload JSONB cannot hold) rolls the batch
     * back the same way.
     */
    fun appendAll(records: List<ExecutionEventRecord>) {
        if (records.isEmpty()) return
        IdentityStatementScope.aroundJdbc(records.any { it.protectIdentity }) { appendBatch(records) }
    }

    private fun appendBatch(records: List<ExecutionEventRecord>) {
        jdbc.jdbcTemplate.execute(
            ConnectionCallback { connection ->
                val owned = connection.autoCommit
                if (owned) connection.autoCommit = false
                try {
                    val onConnection = NamedParameterJdbcTemplate(SingleConnectionDataSource(connection, true))
                    val counts = onConnection.batchUpdate(APPEND_OR_SKIP, records.map(::params).toTypedArray())
                    records.forEachIndexed { i, record ->
                        // PgJDBC reports each row's count: 0 means the conflict clause skipped it.
                        if (counts.getOrNull(i) == 0 && !storedAs(onConnection, record)) {
                            throw DuplicateKeyException(
                                "execution_events already holds a different event ${record.eventId} for execution " +
                                    "${record.executionId}; a repeated sequence number means the emitter lost count",
                            )
                        }
                    }
                    if (owned) connection.commit()
                } catch (
                    // Any failure leaves nothing behind — the batch's atomicity is the contract.
                    @Suppress("TooGenericExceptionCaught") e: Exception,
                ) {
                    if (owned) connection.rollback()
                    throw e
                } finally {
                    if (owned) connection.autoCommit = true
                }
            },
        )
    }

    /** True when the row holding [record]'s key IS [record] — the same event re-sent. */
    private fun storedAs(
        onConnection: NamedParameterJdbcTemplate,
        record: ExecutionEventRecord,
    ): Boolean =
        onConnection.queryForObject(
            """
            SELECT COUNT(*) FROM execution_events
             WHERE execution_id = :executionId AND event_id = :eventId
               AND event_type = :eventType AND timestamp = :timestamp
               AND payload_json = CAST(:payloadJson AS jsonb)
            """.trimIndent(),
            params(record),
            Int::class.java,
        ) == 1

    private fun params(record: ExecutionEventRecord): MapSqlParameterSource =
        MapSqlParameterSource()
            .addValue("executionId", record.executionId)
            .addValue("eventId", record.eventId)
            .addValue("eventType", record.eventType)
            .addValue("timestamp", Timestamp.from(record.timestamp))
            .addValue("payloadJson", record.payloadJson)

    /** Appends [event] with the next sequence number, as [SseEventType]'s wire name. */
    fun append(
        executionId: UUID,
        eventId: Int,
        type: SseEventType,
        timestamp: Instant,
        payloadJson: String,
        protectIdentity: Boolean = false,
    ) = append(ExecutionEventRecord(executionId, eventId, type.wire, timestamp, payloadJson, protectIdentity))

    /**
     * Every event for one execution, in sequence order — the replay query of
     * `GET /api/v1/executions/{id}/events` (rest-api §10.3).
     *
     * The access path is the UNIQUE constraint's own index on `(execution_id, event_id)`; there is
     * deliberately no second index on the same columns (metadata-db §4.7).
     */
    fun findByExecution(executionId: UUID): List<ExecutionEventRecord> =
        jdbc.query(
            """
            SELECT execution_id, event_id, event_type, timestamp, payload_json::TEXT AS payload_json
              FROM execution_events
             WHERE execution_id = :executionId
             ORDER BY event_id
            """.trimIndent(),
            mapOf("executionId" to executionId),
            MAPPER,
        )

    /**
     * One PAGE of an execution's durable events, in sequence order, strictly after [afterEventId]
     * — `GET /api/v1/executions/{id}/events?format=json` (rest-api §10.3A, scheduler design
     * revision §5.4): the durable record readable for its whole retention, after the Redis hour.
     * The same UNIQUE-constraint index serves the range.
     */
    fun findPage(
        executionId: UUID,
        afterEventId: Int,
        limit: Int,
    ): List<ExecutionEventRecord> =
        jdbc.query(
            """
            SELECT execution_id, event_id, event_type, timestamp, payload_json::TEXT AS payload_json
              FROM execution_events
             WHERE execution_id = :executionId AND event_id > :after
             ORDER BY event_id
             LIMIT :limit
            """.trimIndent(),
            mapOf("executionId" to executionId, "after" to afterEventId, "limit" to limit),
            MAPPER,
        )

    /** The highest sequence number stored for [executionId], or 0 when it has no events yet. */
    fun lastEventId(executionId: UUID): Int =
        jdbc.queryForObject(
            "SELECT COALESCE(MAX(event_id), 0) FROM execution_events WHERE execution_id = :executionId",
            mapOf("executionId" to executionId),
            Int::class.java,
        ) ?: 0

    /**
     * The retention job (metadata-db §8.1), parameterized from
     * `datapipelines.executions.event-retention-days` — no interval literal lives here (D8).
     *
     * Retention is decided per **execution**, on its `completed_at`, not per event on its own
     * timestamp (F3). Deleting by event timestamp opened a front-gap: a long-running — or a stuck
     * `RUNNING` — execution would lose its early events while keeping its late ones, so a replay
     * would start mid-stream with no `execution_started` and no way to tell that from a real gap.
     * An execution that has not completed keeps every event it has.
     *
     * On the retention's bound (#326): one statement, so a cancel at the bound (SQLState `57014`)
     * rolls the whole DELETE back — nothing purged, the next tick retries the same predicate.
     *
     * @return rows purged.
     */
    fun deleteOlderThan(cutoff: Instant): Int =
        retentionJdbc.update(
            """
            DELETE FROM execution_events
             WHERE execution_id IN (
                       SELECT execution_id
                         FROM pipeline_executions
                        WHERE completed_at IS NOT NULL AND completed_at < :cutoff
                   )
            """.trimIndent(),
            mapOf("cutoff" to Timestamp.from(cutoff)),
        )

    private companion object {
        /** [append]'s statement text plus the retry-dedup clause — the only difference, on purpose. */
        val APPEND_OR_SKIP =
            """
            INSERT INTO execution_events (execution_id, event_id, event_type, timestamp, payload_json)
            VALUES (:executionId, :eventId, :eventType, :timestamp, CAST(:payloadJson AS jsonb))
            ON CONFLICT (execution_id, event_id) DO NOTHING
            """.trimIndent()

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                ExecutionEventRecord(
                    executionId = rs.getObject("execution_id", UUID::class.java),
                    eventId = rs.getInt("event_id"),
                    eventType = rs.getString("event_type"),
                    timestamp = rs.getTimestamp("timestamp").toInstant(),
                    payloadJson = rs.getString("payload_json"),
                )
            }
    }
}
