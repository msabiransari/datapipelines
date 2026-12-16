package co.datapipelines.executor

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/** One waiter whose own instance missed three heartbeats. */
data class StrandedWaiter(
    val executionId: UUID,
    val pins: ResultAccessPins,
    val attempt: FillAttempt,
    val overdue: Boolean,
    /** Another instance reports a waiter of the same attempt, and will continue it. */
    val attended: Boolean,
    val running: Boolean,
    val pipelineId: UUID,
    val pipelineVersion: Int,
    val triggeredVia: String,
    val correlationId: UUID?,
    val keyKind: String?,
    val startedAt: Instant,
    val minEvictionGeneration: Long = 1L,
) {
    val parked: Boolean get() = attempt.evictionGeneration < minEvictionGeneration
}

/** How many rows one cleanup pass removed, per table. */
data class FillCleanupCounts(
    val waiters: Int,
    val targets: Int,
    val markers: Int,
    val attempts: Int,
    val heads: Int,
) {
    val total: Int get() = waiters + targets + markers + attempts + heads
}

/**
 * What happens to shared results from outside a run (#1289): invalidation, removal for good, the settlement of waiters
 * whose instance is gone, and the bounded deletion of records nothing needs any more. Same locks and same conditional
 * changes as [ResultFillRepository].
 */
@Suppress("TooManyFunctions") // the maintenance half of the one state machine
class ResultFillMaintenance(
    jdbc: NamedParameterJdbcTemplate,
    private val missedBeatsMs: Long,
    timeoutSeconds: Int = 0,
) {
    private val rows = ResultFillRows(BoundedJdbc.bounded(jdbc, timeoutSeconds, "timeoutSeconds"))
    private val db get() = rows.jdbc
    private val transaction = requireNotNull(BoundedJdbc.readCommitted(jdbc, timeoutSeconds)) { "shared fills need a DataSource" }

    private fun <T : Any> transition(block: () -> T): T = requireNotNull(transaction.execute { block() })

    /** The invalidation of a scope: the generation in force now, and the fills whose pointers may go. */
    data class Invalidation(
        val generation: Long,
        val outdated: List<FillAttempt>,
    )

    /**
     * Moves every result of [scope] past [expectedGeneration]. Repeating a call that already took effect changes
     * nothing and returns the same generation; a caller that is behind is told the later one.
     */
    fun invalidate(
        scope: ResultCacheScope,
        restore: ResultRestoreState,
        expectedGeneration: Long,
    ): Invalidation =
        transition {
            rows.requireEpoch(restore.epoch, restore.namespaceId)
            val digests =
                db
                    .query(
                        """
                        SELECT DISTINCT digest FROM result_fill_attempts
                         WHERE workspace_id = :workspace AND scope_hash = :scope AND restore_epoch = :epoch
                        """.trimIndent(),
                        mapOf("workspace" to scope.workspaceId, "scope" to scope.hash().bytes, "epoch" to restore.epoch),
                    ) { row, _ ->
                        ResultDigest(
                            java.util.HexFormat
                                .of()
                                .formatHex(row.getBytes("digest")),
                        )
                    }
            val heads = rows.lockHeads(restore.epoch, digests).values
            val latest = heads.maxOfOrNull { it.evictionGeneration } ?: 0
            val next = expectedGeneration + 1
            if (latest > next) return@transition Invalidation(latest, emptyList())
            val behind = heads.filter { it.evictionGeneration < next }
            Invalidation(next, behind.mapNotNull { advance(it, next) })
        }

    /** The head's current attempt when it has finished: a running one stays, and finds out when it wants to publish. */
    private fun advance(
        head: FillHead,
        generation: Long,
    ): FillAttempt? {
        val current = head.currentAttemptId?.let(rows::attempt)
        db.update(
            """
            UPDATE result_fill_heads SET eviction_generation = :generation
             WHERE restore_epoch = :epoch AND digest = :digest
            """.trimIndent(),
            mapOf("generation" to generation, "epoch" to head.epoch, "digest" to head.digest.toBytes()),
        )
        if (current != null && !current.state.active) rows.point(head, null)
        return current
    }

    /**
     * Commits the removal of at most [limit] fills made for [target]: a marker each, the end of every computation among
     * them, and no head that names one. The bytes are the caller's to delete, afterwards.
     */
    fun mark(
        workspaceId: UUID,
        target: TrustedHash,
        reason: PurgeReason,
        limit: Int,
    ): List<FillAttempt> =
        transition {
            rows.lockTargets(listOf(target))
            val fills =
                db.query(
                    """
                    SELECT ${ResultFillRows.ATTEMPT_COLUMNS}
                      FROM result_purge_targets t JOIN result_fill_attempts a ON a.attempt_id = t.attempt_id
                     WHERE t.workspace_id = :workspace AND t.target_hash = :target
                       AND NOT EXISTS (SELECT 1 FROM result_purge_markers m WHERE m.fill_id = t.fill_id)
                     ORDER BY t.fill_id LIMIT :limit
                    """.trimIndent(),
                    mapOf("workspace" to workspaceId, "target" to target.bytes, "limit" to limit),
                    ResultFillRows.ATTEMPT,
                )
            fills.groupBy { it.epoch }.toSortedMap().forEach { (epoch, inEpoch) ->
                val heads = rows.lockHeads(epoch, inEpoch.map { it.digest })
                inEpoch.forEach { withdraw(it, heads.getValue(it.digest), reason) }
            }
            fills
        }

    private fun withdraw(
        fill: FillAttempt,
        head: FillHead,
        reason: PurgeReason,
    ) {
        db.update(
            """
            INSERT INTO result_purge_markers (fill_id, restore_epoch, purged_at, retain_until, reason)
            SELECT fill_id, restore_epoch, clock_timestamp(), retain_until, :reason
              FROM result_fill_attempts WHERE attempt_id = :attempt
            ON CONFLICT (fill_id) DO NOTHING
            """.trimIndent(),
            mapOf("reason" to reason.name, "attempt" to fill.attemptId),
        )
        val current = rows.attempt(fill.attemptId) ?: return
        if (current.state.active) rows.end(current, FillAttemptState.FAILED, ResultFailure.EXPIRED)
        if (head.currentAttemptId == fill.attemptId) rows.point(head, null)
    }

    /** The fill's bytes are gone; its marker stays. A target row that is left says the deletion is still owed. */
    fun removed(fill: FillAttempt) {
        db.update("DELETE FROM result_purge_targets WHERE attempt_id = :attempt", mapOf("attempt" to fill.attemptId))
    }

    /** Marked fills whose bytes may still be there, oldest first. */
    fun owedRemovals(limit: Int): List<FillAttempt> =
        db.query(
            """
            SELECT ${ResultFillRows.ATTEMPT_COLUMNS}
              FROM result_fill_attempts a JOIN result_purge_markers m ON m.fill_id = a.fill_id
             WHERE EXISTS (SELECT 1 FROM result_purge_targets t WHERE t.attempt_id = a.attempt_id)
             ORDER BY m.purged_at, a.fill_id LIMIT :limit
            """.trimIndent(),
            mapOf("limit" to limit),
            ResultFillRows.ATTEMPT,
        )

    /** What the primary says about serving [reference] at this moment. */
    fun authorityOf(
        reference: ResultReference.Reusable,
        restore: ResultRestoreState,
    ): FillAuthority {
        if (rows.purged(reference.fillId)) return FillAuthority.GONE
        val attempt =
            db
                .query(
                    "SELECT ${ResultFillRows.ATTEMPT_COLUMNS} FROM result_fill_attempts a WHERE a.fill_id = :fill",
                    mapOf("fill" to reference.fillId),
                    ResultFillRows.ATTEMPT,
                ).singleOrNull()
        return when {
            attempt == null || attempt.digest != reference.digest -> FillAuthority.UNPROVEN
            attempt.epoch < restore.epoch -> FillAuthority.GONE
            attempt.epoch != restore.epoch || attempt.namespaceId != restore.namespaceId -> FillAuthority.UNPROVEN
            attempt.state != FillAttemptState.SUCCEEDED -> FillAuthority.UNPROVEN
            else -> FillAuthority.SERVABLE
        }
    }

    /** Up to [limit] unsettled waiters nobody reports for. One that is reported for settles itself, its deadline included. */
    fun stranded(limit: Int): List<StrandedWaiter> =
        db.query(
            """
            SELECT w.execution_id, w.original_context_json::TEXT AS context, w.deadline <= clock_timestamp() AS overdue,
                   w.min_eviction_generation, e.status = 'RUNNING' AS running,
                   EXISTS (SELECT 1 FROM result_waiters o
                            WHERE o.attempt_id = w.attempt_id AND o.state = 'WAITING' AND o.heartbeat_at >= $SILENT_SINCE) AS attended,
                   e.pipeline_id, e.pipeline_version, e.triggered_via, e.correlation_id,
                   e.executed_by_key_kind, e.started_at, ${ResultFillRows.ATTEMPT_COLUMNS}
              FROM result_waiters w
              JOIN result_fill_attempts a ON a.attempt_id = w.attempt_id
              JOIN pipeline_executions e ON e.execution_id = w.execution_id
             WHERE w.state = 'WAITING' AND w.heartbeat_at < $SILENT_SINCE
             ORDER BY w.deadline, w.execution_id LIMIT :limit
            """.trimIndent(),
            mapOf("silentMs" to missedBeatsMs, "limit" to limit),
        ) { row, index ->
            StrandedWaiter(
                executionId = row.getObject("execution_id", UUID::class.java),
                pins = ExecutorJson.mapper.readValue(row.getString("context"), ResultAccessPins::class.java),
                attempt = requireNotNull(ResultFillRows.ATTEMPT.mapRow(row, index)),
                overdue = row.getBoolean("overdue"),
                attended = row.getBoolean("attended"),
                running = row.getBoolean("running"),
                pipelineId = row.getObject("pipeline_id", UUID::class.java),
                pipelineVersion = row.getInt("pipeline_version"),
                triggeredVia = row.getString("triggered_via"),
                correlationId = row.getObject("correlation_id", UUID::class.java),
                keyKind = row.getString("executed_by_key_kind"),
                startedAt = row.getTimestamp("started_at").toInstant(),
                minEvictionGeneration = row.getLong("min_eviction_generation"),
            )
        }

    /** Ends a stranded waiter and its execution with the one [failure], and a computation nobody else waits for. */
    fun settleFailed(
        waiter: StrandedWaiter,
        failure: ResultFailure,
    ): Boolean =
        transition {
            val locked = rows.lockAttempt(waiter.attempt)
            val settled =
                db.update(
                    """
                    UPDATE result_waiters SET state = 'FAILED', failure_code = :failure
                     WHERE execution_id = :execution AND attempt_id = :attempt AND state = 'WAITING'
                    """.trimIndent(),
                    mapOf("failure" to failure.stored, "execution" to waiter.executionId, "attempt" to waiter.attempt.attemptId),
                ) == 1
            val error = failure.exception(waiter.executionId)
            if (settled) {
                db.update(
                    """
                    UPDATE pipeline_executions
                       SET status = 'FAILED', completed_at = NOW(), error_json = CAST(:error AS jsonb),
                           duration_ms = EXTRACT(EPOCH FROM (NOW() - started_at)) * 1000
                     WHERE execution_id = :execution AND status = 'RUNNING' AND NOT settlement_pending
                    """.trimIndent(),
                    mapOf(
                        "execution" to waiter.executionId,
                        "error" to ExecutorJson.write(MappedError(error.code, error.message.orEmpty(), error.details)),
                    ),
                )
                locked?.let { (head, attempt) -> endIfUnattended(head, attempt) }
            }
            settled
        }

    private fun endIfUnattended(
        head: FillHead,
        attempt: FillAttempt,
    ) {
        if (attempt.state != FillAttemptState.PRODUCING || rows.waiting(attempt.attemptId) > 0) return
        rows.end(attempt, FillAttemptState.FAILED, ResultFailure.ABANDONED)
        if (head.currentAttemptId == attempt.attemptId) rows.point(head, null)
    }

    /** Active attempts no one renews and no one waits for, oldest first. */
    fun orphans(limit: Int): List<FillAttempt> =
        db.query(
            """
            SELECT ${ResultFillRows.ATTEMPT_COLUMNS} FROM result_fill_attempts a
             WHERE a.state IN ('PRODUCING', 'PUBLISHING') AND a.lease_until < clock_timestamp()
               AND NOT EXISTS (SELECT 1 FROM result_waiters w WHERE w.attempt_id = a.attempt_id AND w.state = 'WAITING')
             ORDER BY a.lease_until, a.attempt_id LIMIT :limit
            """.trimIndent(),
            mapOf("limit" to limit),
            ResultFillRows.ATTEMPT,
        )

    /**
     * One pass: at most [limit] rows of each table, in the order their references allow. Heads go last, once no
     * attempt of theirs is left; the rows of a running or still referenced result never match.
     */
    fun cleanUp(limit: Int): FillCleanupCounts {
        val bound = mapOf("limit" to limit)
        return FillCleanupCounts(
            waiters = transition { db.update(deletion("result_waiters", "execution_id", "r.state <> 'WAITING'"), bound) },
            targets = transition { db.update(TARGETS_SQL, bound) },
            markers = transition { db.update(deletion("result_purge_markers", "fill_id", "TRUE"), bound) },
            attempts = transition { db.update(deletion("result_fill_attempts", "attempt_id", UNREFERENCED), bound) },
            heads = transition { deleteIdleHeads(limit) },
        )
    }

    /**
     * An idle head: nothing of it is left to fence, so its counters may start over; attempt ids are never reused. It is
     * locked first and looked at again afterwards, because an admission may have used it in between.
     */
    private fun deleteIdleHeads(limit: Int): Int {
        val idle =
            db.query(
                """
                SELECT h.restore_epoch, h.digest FROM result_fill_heads h WHERE $IDLE
                 ORDER BY h.restore_epoch, h.digest LIMIT :limit FOR UPDATE SKIP LOCKED
                """.trimIndent(),
                mapOf("limit" to limit),
            ) { row, _ -> row.getLong("restore_epoch") to row.getBytes("digest") }
        return idle.sumOf { (epoch, digest) ->
            db.update(
                "DELETE FROM result_fill_heads h WHERE h.restore_epoch = :epoch AND h.digest = :digest AND $IDLE",
                mapOf("epoch" to epoch, "digest" to digest),
            )
        }
    }

    private companion object {
        const val SILENT_SINCE = "(clock_timestamp() - CAST(:silentMs AS bigint) * INTERVAL '1 millisecond')"

        const val UNREFERENCED =
            "r.state IN ('SUCCEEDED', 'FAILED', 'SUPERSEDED') " +
                "AND NOT EXISTS (SELECT 1 FROM result_waiters w WHERE w.attempt_id = r.attempt_id) " +
                "AND NOT EXISTS (SELECT 1 FROM result_purge_targets t WHERE t.attempt_id = r.attempt_id)"

        fun deletion(
            table: String,
            key: String,
            condition: String,
        ) = """
            DELETE FROM $table WHERE $key IN (
                SELECT r.$key FROM $table r WHERE r.retain_until < clock_timestamp() AND $condition
                 ORDER BY r.retain_until, r.$key LIMIT :limit FOR UPDATE SKIP LOCKED)
            """.trimIndent()

        val TARGETS_SQL =
            """
            DELETE FROM result_purge_targets WHERE (workspace_id, target_hash, fill_id) IN (
                SELECT r.workspace_id, r.target_hash, r.fill_id FROM result_purge_targets r
                 WHERE r.retain_until < clock_timestamp()
                 ORDER BY r.retain_until, r.fill_id, r.target_hash LIMIT :limit FOR UPDATE SKIP LOCKED)
            """.trimIndent()

        const val IDLE =
            "NOT EXISTS (SELECT 1 FROM result_fill_attempts a WHERE a.restore_epoch = h.restore_epoch AND a.digest = h.digest)"
    }
}
