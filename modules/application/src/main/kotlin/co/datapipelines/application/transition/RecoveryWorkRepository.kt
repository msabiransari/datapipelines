package co.datapipelines.application.transition

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriteAdmissionState
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** One claimed work row. */
internal data class ClaimedWork(
    val decisionId: UUID,
    val datasourceId: String,
    val attempts: Int,
    val leaseId: UUID,
)

/** Keyset position over admitted rows, for the missing-work repair. */
internal data class AdmissionCursor(
    val admittedAt: Instant,
    val decisionId: UUID,
)

/**
 * JDBC persistence for `write_recovery_work`, the persistent primary queue of admitted decisions (#1286 §A.1–§A.2).
 *
 * Every update after a claim carries the claim's lease token, so a worker whose lease expired and was taken over can
 * never move the row again; a row is deleted only by the terminal comparison, under that token.
 */
internal class RecoveryWorkRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** Enqueues one admitted decision, due at its execution deadline. Idempotent. */
    fun enqueue(
        decisionId: UUID,
        datasourceId: String,
        deadlineAt: Instant,
    ): Int =
        jdbc.update(
            """
            INSERT INTO write_recovery_work (decision_id, datasource_id, next_attempt_at, attempts)
            VALUES (:id, :ds, :due, 0)
            ON CONFLICT (decision_id) DO NOTHING
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", decisionId)
                .addValue("ds", datasourceId)
                .addValue("due", deadlineAt.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE),
        )

    /** Locks the work rows of [sortedIds] in decision id order, then makes every unleased or expired one due now. */
    fun expedite(sortedIds: List<UUID>): Int {
        if (sortedIds.isEmpty()) return 0
        jdbc.query(
            "SELECT decision_id FROM write_recovery_work WHERE decision_id IN (:ids) ORDER BY decision_id FOR UPDATE",
            mapOf("ids" to sortedIds),
        ) { rs, _ -> rs.getObject(1, UUID::class.java) }
        return jdbc.update(
            """
            UPDATE write_recovery_work
               SET next_attempt_at = pg_catalog.clock_timestamp()
             WHERE decision_id IN (:ids)
               AND (lease_id IS NULL OR lease_until < pg_catalog.clock_timestamp())
            """.trimIndent(),
            mapOf("ids" to sortedIds),
        )
    }

    /** Datasources with claimable due work after [cursor], in id order. */
    fun dueSourcesAfter(
        cursor: String?,
        limit: Int,
    ): List<String> =
        jdbc
            .queryForList(
                """
                SELECT DISTINCT datasource_id
                  FROM write_recovery_work
                 WHERE next_attempt_at <= pg_catalog.clock_timestamp()
                   AND (lease_id IS NULL OR lease_until < pg_catalog.clock_timestamp())
                   AND (CAST(:cursor AS text) IS NULL OR datasource_id > CAST(:cursor AS text))
                 ORDER BY datasource_id
                 LIMIT :limit
                """.trimIndent(),
                MapSqlParameterSource().addValue("cursor", cursor, Types.VARCHAR).addValue("limit", limit),
                String::class.java,
            ).map { requireNotNull(it) { "write_recovery_work.datasource_id is NOT NULL" } }

    /** Claims up to [limit] of the oldest due rows of one datasource under a fresh lease, skipping rows another worker holds. */
    fun claim(
        datasourceId: String,
        limit: Int,
        leaseId: UUID,
        leaseSeconds: Long,
    ): List<ClaimedWork> =
        jdbc
            .query(
                """
                WITH due AS (
                    SELECT decision_id
                      FROM write_recovery_work
                     WHERE datasource_id = :ds
                       AND next_attempt_at <= pg_catalog.clock_timestamp()
                       AND (lease_id IS NULL OR lease_until < pg_catalog.clock_timestamp())
                     ORDER BY next_attempt_at, decision_id
                     LIMIT :limit
                       FOR UPDATE SKIP LOCKED
                )
                UPDATE write_recovery_work w
                   SET lease_id = :lease,
                       lease_until = pg_catalog.clock_timestamp() + pg_catalog.make_interval(secs => :seconds)
                  FROM due
                 WHERE w.decision_id = due.decision_id
                RETURNING w.decision_id, w.datasource_id, w.attempts, w.next_attempt_at
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("ds", datasourceId)
                    .addValue("limit", limit)
                    .addValue("lease", leaseId)
                    .addValue("seconds", leaseSeconds.toDouble()),
            ) { rs, _ ->
                rs.getObject("next_attempt_at", OffsetDateTime::class.java).toInstant() to
                    ClaimedWork(
                        rs.getObject("decision_id", UUID::class.java),
                        rs.getString("datasource_id"),
                        rs.getInt("attempts"),
                        leaseId,
                    )
            }.sortedWith(compareBy({ it.first }, { it.second.decisionId }))
            .map { it.second }

    /** Backs off one attempt under its lease and releases it. */
    fun defer(
        work: ClaimedWork,
        delaySeconds: Long,
    ): Int =
        jdbc.update(
            """
            UPDATE write_recovery_work
               SET attempts = LEAST(attempts + 1, $MAX_ATTEMPTS),
                   next_attempt_at = pg_catalog.clock_timestamp() + pg_catalog.make_interval(secs => :seconds),
                   lease_id = NULL,
                   lease_until = NULL
             WHERE decision_id = :id
               AND lease_id = :lease
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", work.decisionId)
                .addValue("lease", work.leaseId)
                .addValue("seconds", delaySeconds.toDouble()),
        )

    /** Releases an unstarted claim without counting an attempt. */
    fun release(work: ClaimedWork): Int =
        jdbc.update(
            "UPDATE write_recovery_work SET lease_id = NULL, lease_until = NULL WHERE decision_id = :id AND lease_id = :lease",
            mapOf("id" to work.decisionId, "lease" to work.leaseId),
        )

    /** Moves a not-yet-due decision to its execution deadline under its lease. */
    fun deferToDeadline(work: ClaimedWork): Int =
        jdbc.update(
            """
            UPDATE write_recovery_work w
               SET next_attempt_at = GREATEST(a.deadline_at, pg_catalog.clock_timestamp()),
                   lease_id = NULL,
                   lease_until = NULL
              FROM write_admissions a
             WHERE w.decision_id = :id
               AND a.decision_id = w.decision_id
               AND w.lease_id = :lease
            """.trimIndent(),
            mapOf("id" to work.decisionId, "lease" to work.leaseId),
        )

    /** Locks one work row (after its admission) and returns its current lease token, or null when the row is gone. */
    fun lockLease(decisionId: UUID): LeaseState? =
        jdbc
            .query(
                "SELECT lease_id FROM write_recovery_work WHERE decision_id = :id FOR UPDATE",
                mapOf("id" to decisionId),
            ) { rs, _ -> LeaseState(rs.getObject("lease_id", UUID::class.java)) }
            .firstOrNull()

    /** Locks one admission row for its terminal comparison; always taken before its work row. */
    fun lockAdmission(decisionId: UUID): LockedAdmission? =
        jdbc
            .query(
                "SELECT state, command_digest, receipt_ref FROM write_admissions WHERE decision_id = :id FOR UPDATE",
                mapOf("id" to decisionId),
            ) { rs, _ ->
                LockedAdmission(
                    WriteAdmissionState.fromWire(rs.getString("state")),
                    Digest32.of(rs.getBytes("command_digest")),
                    rs.getObject("receipt_ref", UUID::class.java),
                )
            }.firstOrNull()

    /** Removes one work row under its lease, after the terminal comparison succeeded. */
    fun complete(work: ClaimedWork): Int =
        jdbc.update(
            "DELETE FROM write_recovery_work WHERE decision_id = :id AND lease_id = :lease",
            mapOf("id" to work.decisionId, "lease" to work.leaseId),
        )

    /** Admitted rows without work after [cursor], oldest first: what the repair pass re-enqueues. */
    fun missingAfter(
        cursor: AdmissionCursor?,
        limit: Int,
    ): List<MissingWork> =
        jdbc.query(
            """
            SELECT a.decision_id, a.datasource_id, a.deadline_at, a.admitted_at
              FROM write_admissions a
             WHERE a.state = 'admitted'
               AND (CAST(:at AS timestamptz) IS NULL OR (a.admitted_at, a.decision_id) > (CAST(:at AS timestamptz), :id))
               AND NOT EXISTS (SELECT 1 FROM write_recovery_work w WHERE w.decision_id = a.decision_id)
             ORDER BY a.admitted_at, a.decision_id
             LIMIT :limit
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("at", cursor?.admittedAt?.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("id", cursor?.decisionId ?: UUID(0L, 0L))
                .addValue("limit", limit),
        ) { rs, _ ->
            MissingWork(
                rs.getObject("decision_id", UUID::class.java),
                rs.getString("datasource_id"),
                rs.getObject("deadline_at", OffsetDateTime::class.java).toInstant(),
                AdmissionCursor(
                    rs.getObject("admitted_at", OffsetDateTime::class.java).toInstant(),
                    rs.getObject("decision_id", UUID::class.java),
                ),
            )
        }

    /**
     * Age in milliseconds of the oldest decision recovery owes an answer for: work whose deadline passed or that already
     * failed an attempt. Null when there is none.
     */
    fun oldestPendingAgeMs(): Long? =
        jdbc.queryForObject(
            """
            SELECT (EXTRACT(EPOCH FROM pg_catalog.clock_timestamp() - MIN(a.admitted_at)) * 1000)::bigint
              FROM write_recovery_work w
              JOIN write_admissions a ON a.decision_id = w.decision_id
             WHERE a.deadline_at <= pg_catalog.clock_timestamp() OR w.attempts > 0
            """.trimIndent(),
            emptyMap<String, Any>(),
            Long::class.javaObjectType,
        )

    companion object {
        const val MAX_ATTEMPTS = 1_000_000
    }
}

/** An admission row locked for its terminal comparison. */
internal data class LockedAdmission(
    val state: WriteAdmissionState,
    val commandDigest: Digest32,
    val receiptRef: UUID?,
)

/** The current lease token of a locked work row. */
internal data class LeaseState(
    val leaseId: UUID?,
)

/** An admitted row with no work, and its cursor position. */
internal data class MissingWork(
    val decisionId: UUID,
    val datasourceId: String,
    val deadlineAt: Instant,
    val cursor: AdmissionCursor,
)
