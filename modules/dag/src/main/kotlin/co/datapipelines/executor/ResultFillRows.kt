package co.datapipelines.executor

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.HexFormat
import java.util.UUID

/** One locked `result_fill_heads` row. */
internal data class FillHead(
    val epoch: Long,
    val digest: ResultDigest,
    val fence: Long,
    val evictionGeneration: Long,
    val currentAttemptId: UUID?,
)

/**
 * The locks and reads every transition of a shared result is built from (#1289).
 *
 * ## The one lock order
 * Target hashes (advisory, sorted) → the restore row (shared) → heads (sorted by digest) → attempts → the waiter →
 * the execution's own row. Every caller takes a subset of it in that order, so two transitions can wait for each
 * other and never deadlock. Nothing talks to Redis while it holds a head.
 */
internal class ResultFillRows(
    val jdbc: NamedParameterJdbcTemplate,
) {
    /** Waits for every purge and admission of the same targets; released with the transaction. */
    fun lockTargets(targets: Collection<TrustedHash>) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "a result transition needs a transaction" }
        targets.toSortedSet().forEach { target ->
            jdbc.query("SELECT pg_advisory_xact_lock(:key)", mapOf("key" to target.lockKey)) { _ -> }
        }
    }

    /** Holds the restore state still for this transaction; refuses when [epoch] and [namespaceId] are not the open ones. */
    fun requireEpoch(
        epoch: Long,
        namespaceId: UUID,
    ) {
        if (!epochOpen(epoch, namespaceId)) throw JdbcResultRestoreGuard.unavailable()
    }

    fun epochOpen(
        epoch: Long,
        namespaceId: UUID,
    ): Boolean =
        jdbc
            .query(
                """
                SELECT restore_epoch = :epoch AND namespace_id = :namespace AND mode = 'READY' AS open
                  FROM result_restore_state FOR SHARE
                """.trimIndent(),
                mapOf("epoch" to epoch, "namespace" to namespaceId),
            ) { row, _ -> row.getBoolean("open") }
            .singleOrNull() == true

    fun lockHeads(
        epoch: Long,
        digests: Collection<ResultDigest>,
    ): Map<ResultDigest, FillHead> = digests.distinct().sortedBy { it.hex }.associateWith { lockHead(epoch, it) }

    fun lockHead(
        epoch: Long,
        digest: ResultDigest,
    ): FillHead {
        val key = mapOf("epoch" to epoch, "digest" to digest.toBytes())
        jdbc.update("INSERT INTO result_fill_heads (restore_epoch, digest) VALUES (:epoch, :digest) ON CONFLICT DO NOTHING", key)
        return jdbc
            .query(
                """
                SELECT fence, eviction_generation, current_attempt_id
                  FROM result_fill_heads WHERE restore_epoch = :epoch AND digest = :digest FOR UPDATE
                """.trimIndent(),
                key,
            ) { row, _ ->
                FillHead(
                    epoch,
                    digest,
                    row.getLong("fence"),
                    row.getLong("eviction_generation"),
                    row.getObject("current_attempt_id", UUID::class.java),
                )
            }.single()
    }

    /** The head of [attempt]'s result, locked, with the attempt as it reads under that lock. */
    fun lockAttempt(attempt: FillAttempt): Pair<FillHead, FillAttempt>? {
        val head = lockHead(attempt.epoch, attempt.digest)
        return attempt(attempt.attemptId)?.let { head to it }
    }

    fun attempt(attemptId: UUID): FillAttempt? =
        jdbc
            .query(
                "SELECT $ATTEMPT_COLUMNS FROM result_fill_attempts a WHERE a.attempt_id = :attempt",
                mapOf("attempt" to attemptId),
                ATTEMPT,
            ).singleOrNull()

    fun point(
        head: FillHead,
        attemptId: UUID?,
    ) {
        jdbc.update(
            """
            UPDATE result_fill_heads SET current_attempt_id = CAST(:attempt AS uuid)
             WHERE restore_epoch = :epoch AND digest = :digest
            """.trimIndent(),
            mapOf("attempt" to attemptId, "epoch" to head.epoch, "digest" to head.digest.toBytes()),
        )
    }

    /**
     * Ends an active attempt. Only an attempt that still is in the state it was read in changes, so an outcome that is
     * already recorded is never replaced.
     */
    fun end(
        attempt: FillAttempt,
        state: FillAttemptState,
        failure: ResultFailure,
    ): Boolean =
        jdbc.update(
            """
            UPDATE result_fill_attempts SET state = :state, expires_at = NULL, failure_code = :failure
             WHERE attempt_id = :attempt AND state = :expected AND fence = :fence
            """.trimIndent(),
            mapOf(
                "state" to state.name,
                "failure" to failure.stored,
                "attempt" to attempt.attemptId,
                "expected" to attempt.state.name,
                "fence" to attempt.fence,
            ),
        ) == 1

    fun purged(fillId: UUID): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM result_purge_markers WHERE fill_id = :fill)",
            mapOf("fill" to fillId),
            Boolean::class.java,
        ) == true

    fun waiting(attemptId: UUID): Long =
        jdbc.queryForObject(
            "SELECT count(*) FROM result_waiters WHERE attempt_id = :attempt AND state = 'WAITING'",
            mapOf("attempt" to attemptId),
            Long::class.java,
        ) ?: 0

    companion object {
        val ATTEMPT_COLUMNS =
            """
            a.attempt_id, a.restore_epoch, a.namespace_id, a.digest, a.workspace_id, a.fill_id, a.fence,
            a.eviction_generation, a.owner_id, a.retry_count, a.state AS attempt_state, a.expires_at,
            a.failure_code AS attempt_failure,
            CAST(EXTRACT(EPOCH FROM a.lease_until - clock_timestamp()) * 1000 AS bigint) AS lease_left_ms,
            CAST(EXTRACT(EPOCH FROM a.deadline - clock_timestamp()) * 1000 AS bigint) AS deadline_left_ms,
            CAST(COALESCE(EXTRACT(EPOCH FROM a.expires_at - clock_timestamp()) * 1000, 0) AS bigint) AS expires_left_ms
            """.trimIndent()

        val ATTEMPT =
            RowMapper { row, _ ->
                FillAttempt(
                    attemptId = row.getObject("attempt_id", UUID::class.java),
                    epoch = row.getLong("restore_epoch"),
                    namespaceId = row.getObject("namespace_id", UUID::class.java),
                    digest = ResultDigest(HexFormat.of().formatHex(row.getBytes("digest"))),
                    workspaceId = row.getObject("workspace_id", UUID::class.java),
                    fillId = row.getObject("fill_id", UUID::class.java),
                    fence = row.getLong("fence"),
                    evictionGeneration = row.getLong("eviction_generation"),
                    ownerId = row.getObject("owner_id", UUID::class.java),
                    retryCount = row.getInt("retry_count"),
                    state = FillAttemptState.valueOf(row.getString("attempt_state")),
                    expiresAt = row.getTimestamp("expires_at")?.toInstant(),
                    failure = row.getString("attempt_failure")?.let(ResultFailure::parse),
                    leaseLeftMs = row.getLong("lease_left_ms"),
                    deadlineLeftMs = row.getLong("deadline_left_ms"),
                    expiresLeftMs = row.getLong("expires_left_ms"),
                )
            }
    }
}

internal fun ResultDigest.toBytes(): ByteArray = HexFormat.of().parseHex(hex)
