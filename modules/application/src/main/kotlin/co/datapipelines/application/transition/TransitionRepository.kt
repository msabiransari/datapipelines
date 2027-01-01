package co.datapipelines.application.transition

import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosedAuthority
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionLifecycle
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** The public continuation proof a transition issued: its purpose, keyed digest and expiry. */
internal data class StoredProof(
    val kind: TransitionProofKind,
    val digest: Digest32,
    val expiresAt: Instant,
)

/** The public proof of a transition to record; the primary stamps its expiry [ttl] after creation. */
internal data class NewProof(
    val kind: TransitionProofKind,
    val digest: Digest32,
    val ttl: Duration,
)

/**
 * One persisted `write_transitions` row. [proof] is null for a private OAuth closure (`oauth_internal`, #1239): nobody
 * was given a proof for it, so no presented credential can ever match it.
 */
internal data class TransitionRow(
    val view: TransitionView,
    val commandId: Digest32,
    val commandDigest: Digest32,
    val originalProofDigest: Digest32,
    val proof: StoredProof?,
    val state: TransitionLifecycle,
    val activeRevision: Long,
    val completedAt: Instant?,
    val exchangedAt: Instant?,
    /** The acting session's fence, present only on a completed acting start. */
    val provisionedFenceKey: Digest32? = null,
) {
    val transitionId: UUID get() = view.transitionId
}

/** A row and the primary's clock at the moment it was read; a proof is judged by that clock, never this process's. */
internal data class TimedTransition(
    val row: TransitionRow,
    val databaseNow: Instant,
)

/** Values of a new pending transition; the primary stamps its times. A null [proof] records an `oauth_internal` row. */
internal data class NewTransition(
    val view: TransitionView,
    val commandId: Digest32,
    val commandDigest: Digest32,
    val pinsJson: String,
    val originalProofDigest: Digest32,
    val proof: NewProof?,
)

/** A recorded fence of a transition and the epoch it holds. */
internal data class TransitionFence(
    val fenceKey: Digest32,
    val advancedEpoch: Long,
)

/**
 * JDBC persistence for `write_transitions`, `write_transition_fences` and `write_transition_decisions` (#1286 §A.1).
 *
 * Guarded writes only (checked by `WriteTransitionSqlAppendOnlyTest`): no DELETE or TRUNCATE on these tables, fences
 * and decisions are insert-only, and a transition row changes only from `pending` once, or gains `exchanged_at` once.
 * The single fence reopen requires the fence's own transition id, its advanced epoch and `closed = TRUE`.
 */
internal class TransitionRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** Serializes one transition command for the rest of the transaction. */
    fun lockCommand(key: Int) {
        jdbc.queryForObject(
            "SELECT pg_catalog.pg_advisory_xact_lock(:namespace, :key)::text",
            mapOf("namespace" to ADVISORY_NAMESPACE, "key" to key),
            String::class.java,
        )
    }

    fun findByCommandId(commandId: Digest32): TransitionRow? =
        jdbc.query("$SELECT_TRANSITION WHERE command_id = :commandId", bytes("commandId", commandId), ROW_MAPPER).firstOrNull()

    fun findById(
        transitionId: UUID,
        forUpdate: Boolean = false,
    ): TransitionRow? {
        val lock = if (forUpdate) " FOR UPDATE" else ""
        return jdbc.query("$SELECT_TRANSITION WHERE transition_id = :id$lock", mapOf("id" to transitionId), ROW_MAPPER).firstOrNull()
    }

    /** Reads a transition and the primary's clock in one statement. */
    fun findTimed(transitionId: UUID): TimedTransition? =
        jdbc
            .query("$SELECT_TRANSITION WHERE transition_id = :id", mapOf("id" to transitionId)) { rs, index ->
                TimedTransition(
                    requireNotNull(ROW_MAPPER.mapRow(rs, index)),
                    rs.getObject("db_now", OffsetDateTime::class.java).toInstant(),
                )
            }.firstOrNull()

    fun insertTransition(row: NewTransition): Instant {
        val v = row.view
        val params =
            MapSqlParameterSource()
                .addValue("id", v.transitionId)
                .addValue("commandId", row.commandId.bytes(), Types.BINARY)
                .addValue("commandDigest", row.commandDigest.bytes(), Types.BINARY)
                .addValue("callerKind", v.callerKind.wire)
                .addValue("callerId", v.callerId)
                .addValue("clientId", v.clientId)
                .addValue("subjectId", v.subjectId)
                .addValue("action", v.action.wire)
                .addValue("namespace", v.namespace)
                .addValue("scope", v.scope.wire)
                .addValue("targetRef", v.targetRef)
                .addValue("actorId", v.actorId)
                .addValue("tenantId", v.tenantId)
                .addValue("workspaceId", v.workspaceId)
                .addValue("sid", v.sid)
                .addValue("pins", row.pinsJson)
                .addValue("original", row.originalProofDigest.bytes(), Types.BINARY)
                .addValue("proofKind", row.proof?.kind?.wire ?: OAUTH_INTERNAL)
                .addValue("proofDigest", row.proof?.digest?.bytes(), Types.BINARY)
                .addValue("proofTtlMs", row.proof?.ttl?.toMillis(), Types.BIGINT)
                .addValue("expected", v.expectedRevision)
                .addValue("authorityNamespace", v.closedAuthority?.namespace)
                .addValue("authorityKind", v.closedAuthority?.kind?.wire)
                .addValue("authorityId", v.closedAuthority?.id)
        return requireNotNull(jdbc.queryForObject(INSERT_TRANSITION, params, OffsetDateTime::class.java)).toInstant()
    }

    fun insertFence(
        transitionId: UUID,
        fence: TransitionFence,
    ) {
        jdbc.update(
            "INSERT INTO write_transition_fences (transition_id, fence_key, advanced_epoch) VALUES (:id, :fenceKey, :epoch)",
            MapSqlParameterSource()
                .addValue("id", transitionId)
                .addValue("fenceKey", fence.fenceKey.bytes(), Types.BINARY)
                .addValue("epoch", fence.advancedEpoch),
        )
    }

    fun insertDecision(
        transitionId: UUID,
        decisionId: UUID,
    ) {
        jdbc.update(
            "INSERT INTO write_transition_decisions (transition_id, decision_id) VALUES (:id, :decisionId)",
            mapOf("id" to transitionId, "decisionId" to decisionId),
        )
    }

    fun fencesOf(transitionId: UUID): List<TransitionFence> =
        jdbc.query(
            "SELECT fence_key, advanced_epoch FROM write_transition_fences WHERE transition_id = :id ORDER BY fence_key",
            mapOf("id" to transitionId),
        ) { rs, _ -> TransitionFence(Digest32.of(rs.getBytes("fence_key")), rs.getLong("advanced_epoch")) }

    fun decisionsOf(transitionId: UUID): List<UUID> =
        jdbc.query(
            "SELECT decision_id FROM write_transition_decisions WHERE transition_id = :id ORDER BY decision_id",
            mapOf("id" to transitionId),
        ) { rs, _ -> rs.getObject("decision_id", UUID::class.java) }

    /** Share-locks the admissions in decision id order and returns their states. */
    fun lockAdmissionStates(sortedIds: List<UUID>): Map<UUID, WriteAdmissionState> {
        if (sortedIds.isEmpty()) return emptyMap()
        return jdbc
            .query(
                "SELECT decision_id, state FROM write_admissions WHERE decision_id IN (:ids) ORDER BY decision_id FOR SHARE",
                mapOf("ids" to sortedIds),
            ) { rs, _ -> rs.getObject("decision_id", UUID::class.java) to WriteAdmissionState.fromWire(rs.getString("state")) }
            .toMap()
    }

    /** Every transition recorded on one of [fenceKeys] at or after that fence's current epoch. */
    fun claimsOn(fenceKeys: List<Digest32>): List<FenceClaim> {
        if (fenceKeys.isEmpty()) return emptyList()
        return jdbc.query(
            """
            SELECT l.fence_key, t.transition_id, t.state
              FROM write_transition_fences l
              JOIN write_fences f ON f.fence_key = l.fence_key
              JOIN write_transitions t ON t.transition_id = l.transition_id
             WHERE l.fence_key IN (:keys)
               AND l.advanced_epoch >= f.epoch
             ORDER BY l.fence_key, t.transition_id
            """.trimIndent(),
            mapOf("keys" to fenceKeys.map(Digest32::bytes)),
        ) { rs, _ ->
            FenceClaim(
                Digest32.of(rs.getBytes("fence_key")),
                rs.getObject("transition_id", UUID::class.java),
                TransitionLifecycle.fromWire(rs.getString("state")),
            )
        }
    }

    /**
     * True when a transition recorded after [transitionId] holds any of [fenceKeys]: a later revocation joined them. A
     * failed one holds nothing.
     */
    fun hasLaterClaim(
        transitionId: UUID,
        fenceKeys: List<Digest32>,
    ): Boolean {
        if (fenceKeys.isEmpty()) return false
        return requireNotNull(
            jdbc.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1
                      FROM write_transition_fences f
                      JOIN write_transition_fences mine_f
                        ON mine_f.transition_id = :id
                       AND mine_f.fence_key = f.fence_key
                      JOIN write_transitions other ON other.transition_id = f.transition_id
                      JOIN write_transitions mine ON mine.transition_id = :id
                     WHERE f.fence_key IN (:keys)
                       AND f.transition_id <> :id
                       AND f.advanced_epoch >= mine_f.advanced_epoch
                       AND other.created_at >= mine.created_at
                       AND other.state <> 'failed'
                )
                """.trimIndent(),
                mapOf("id" to transitionId, "keys" to fenceKeys.map(Digest32::bytes)),
                Boolean::class.java,
            ),
        )
    }

    /**
     * Moves a pending transition to its one terminal state; completed also advances the active revision. A completed
     * acting start records the session fence it provisioned.
     */
    fun finish(
        transitionId: UUID,
        state: TransitionLifecycle,
        provisionedFenceKey: Digest32? = null,
    ): Int {
        require(state != TransitionLifecycle.PENDING) { "finish requires a terminal state" }
        return jdbc.update(
            """
            UPDATE write_transitions
               SET state = :state,
                   active_revision = CASE WHEN :state = 'completed' THEN pending_revision ELSE expected_revision END,
                   completed_at = pg_catalog.clock_timestamp(),
                   provisioned_fence_key = :provisionedFenceKey
             WHERE transition_id = :id
               AND state = 'pending'
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", transitionId)
                .addValue("state", state.wire)
                .addValue("provisionedFenceKey", provisionedFenceKey?.bytes(), Types.BINARY),
        )
    }

    /** The single exchange compare-and-set: from NULL, on a completed switch or acting start, while its proof is valid. */
    fun markExchanged(transitionId: UUID): Int =
        jdbc.update(
            """
            UPDATE write_transitions
               SET exchanged_at = pg_catalog.clock_timestamp()
             WHERE transition_id = :id
               AND state = 'completed'
               AND exchanged_at IS NULL
               AND proof_kind = 'browser'
               AND action IN ('context.select', 'acting.start')
               AND pg_catalog.clock_timestamp() < proof_expires_at
            """.trimIndent(),
            mapOf("id" to transitionId),
        )

    /** Reopens one continuing fence this transition closed, at its advanced epoch. */
    fun reopenFence(
        transitionId: UUID,
        fence: TransitionFence,
    ): Int =
        jdbc.update(
            """
            UPDATE write_fences
               SET closed = FALSE,
                   transition_id = NULL
             WHERE fence_key = :fenceKey
               AND epoch = :advancedEpoch
               AND closed = TRUE
               AND transition_id = :id
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("fenceKey", fence.fenceKey.bytes(), Types.BINARY)
                .addValue("advancedEpoch", fence.advancedEpoch)
                .addValue("id", transitionId),
        )

    /** Pending transitions whose recorded decisions are all terminal (or that have none), oldest first after a cursor. */
    fun readyAfter(
        cursor: PendingCursor?,
        limit: Int,
    ): List<PendingCursor> =
        jdbc.query(
            """
            SELECT t.transition_id, t.created_at
              FROM write_transitions t
             WHERE t.state = 'pending'
               AND (CAST(:created AS timestamptz) IS NULL OR (t.created_at, t.transition_id) > (CAST(:created AS timestamptz), :id))
               AND NOT EXISTS (
                   SELECT 1
                     FROM write_transition_decisions d
                     JOIN write_admissions a ON a.decision_id = d.decision_id
                    WHERE d.transition_id = t.transition_id
                      AND a.state = 'admitted'
               )
             ORDER BY t.created_at, t.transition_id
             LIMIT :limit
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("created", cursor?.createdAt?.atOffset(java.time.ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("id", cursor?.transitionId ?: ZERO_UUID)
                .addValue("limit", limit),
        ) { rs, _ ->
            PendingCursor(
                rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                rs.getObject("transition_id", UUID::class.java),
            )
        }

    /** Age in milliseconds of the oldest pending transition, or null when none is pending. */
    fun oldestPendingAgeMs(): Long? =
        jdbc.queryForObject(
            "SELECT (EXTRACT(EPOCH FROM pg_catalog.clock_timestamp() - MIN(created_at)) * 1000)::bigint " +
                "FROM write_transitions WHERE state = 'pending'",
            emptyMap<String, Any>(),
            Long::class.javaObjectType,
        )

    private fun bytes(
        name: String,
        digest: Digest32,
    ): MapSqlParameterSource = MapSqlParameterSource().addValue(name, digest.bytes(), Types.BINARY)

    companion object {
        /** Advisory lock namespace of transition commands; the second key is the command id's first four bytes. */
        const val ADVISORY_NAMESPACE = 1286

        /** The stored-only proof discriminator of a private OAuth closure (V81); never a [TransitionProofKind]. */
        const val OAUTH_INTERNAL = "oauth_internal"
        private val ZERO_UUID = UUID(0L, 0L)

        private val INSERT_TRANSITION =
            """
            WITH now_ AS (SELECT pg_catalog.clock_timestamp() AS at)
            INSERT INTO write_transitions (
                transition_id, command_id, command_digest, caller_kind, caller_id, client_id, subject_id, action,
                namespace, scope, target_ref, actor_id, tenant_id, workspace_id, sid, target_pins_json,
                original_proof_digest, proof_kind, proof_digest, proof_expires_at,
                expected_revision, pending_revision, active_revision, state, created_at,
                authority_namespace, authority_kind, authority_id
            )
            SELECT :id, :commandId, :commandDigest, :callerKind, :callerId, :clientId, :subjectId, :action,
                   :namespace, :scope, :targetRef, :actorId, :tenantId, :workspaceId, :sid, CAST(:pins AS jsonb),
                   :original, :proofKind, :proofDigest, now_.at + CAST(:proofTtlMs AS bigint) * INTERVAL '1 millisecond',
                   :expected, :expected + 1, :expected, 'pending', now_.at,
                   :authorityNamespace, :authorityKind, :authorityId
              FROM now_
            RETURNING created_at
            """.trimIndent()

        private const val SELECT_TRANSITION =
            "SELECT transition_id, command_id, command_digest, caller_kind, caller_id, client_id, subject_id, action, " +
                "namespace, scope, target_ref, actor_id, tenant_id, workspace_id, sid, target_pins_json::text AS pins, " +
                "original_proof_digest, proof_kind, proof_digest, proof_expires_at, expected_revision, pending_revision, " +
                "active_revision, state, created_at, completed_at, exchanged_at, provisioned_fence_key, " +
                "authority_namespace, authority_kind, authority_id, pg_catalog.clock_timestamp() AS db_now FROM write_transitions"

        val ROW_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                val action = TransitionAction.fromWire(rs.getString("action"))
                val clientId = rs.getString("client_id")
                TransitionRow(
                    view =
                        TransitionView(
                            transitionId = rs.getObject("transition_id", UUID::class.java),
                            action = action,
                            namespace = rs.getString("namespace"),
                            callerKind = WriteCallerKind.fromWire(rs.getString("caller_kind")),
                            callerId = rs.getString("caller_id"),
                            clientId = clientId,
                            subjectId = rs.getString("subject_id"),
                            actorId = rs.getString("actor_id"),
                            sid = rs.getObject("sid", UUID::class.java),
                            scope = WriteScopeKind.fromWire(rs.getString("scope")),
                            tenantId = rs.getString("tenant_id"),
                            workspaceId = rs.getString("workspace_id"),
                            targetRef = rs.getString("target_ref"),
                            pins = TransitionPinsCodec.decode(action, clientId, rs.getString("pins")),
                            expectedRevision = rs.getLong("expected_revision"),
                            pendingRevision = rs.getLong("pending_revision"),
                            createdAt = instant(rs, "created_at")!!,
                            closedAuthority = closedAuthority(rs),
                        ),
                    commandId = Digest32.of(rs.getBytes("command_id")),
                    commandDigest = Digest32.of(rs.getBytes("command_digest")),
                    originalProofDigest = Digest32.of(rs.getBytes("original_proof_digest")),
                    proof = storedProof(rs),
                    state = TransitionLifecycle.fromWire(rs.getString("state")),
                    activeRevision = rs.getLong("active_revision"),
                    completedAt = instant(rs, "completed_at"),
                    exchangedAt = instant(rs, "exchanged_at"),
                    provisionedFenceKey = rs.getBytes("provisioned_fence_key")?.let(Digest32::of),
                )
            }

        private fun storedProof(rs: ResultSet): StoredProof? {
            val kind = rs.getString("proof_kind")
            if (kind == OAUTH_INTERNAL) return null
            return StoredProof(
                kind = TransitionProofKind.fromWire(kind),
                digest = Digest32.of(rs.getBytes("proof_digest")),
                expiresAt = requireNotNull(instant(rs, "proof_expires_at")) { "a public proof has an expiry" },
            )
        }

        private fun closedAuthority(rs: ResultSet): ClosedAuthority? =
            rs.getString("authority_namespace")?.let { namespace ->
                ClosedAuthority(namespace, AuthorityKind.fromWire(rs.getString("authority_kind")), rs.getString("authority_id"))
            }

        private fun instant(
            rs: ResultSet,
            column: String,
        ): Instant? = rs.getObject(column, OffsetDateTime::class.java)?.toInstant()
    }
}

/** Keyset position over pending transitions, oldest first. */
internal data class PendingCursor(
    val createdAt: Instant,
    val transitionId: UUID,
)
