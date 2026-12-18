package co.datapipelines.application.admission

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteFence
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.ConnectionHolder
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * JDBC persistence for `write_fences`, `write_admissions`, and `write_admission_fences` (#1285 §A.1).
 *
 * Append-only and guarded-update invariants (checked by `WriteAdmissionSqlAppendOnlyTest`):
 * - No DELETE or TRUNCATE on any of the three tables.
 * - No UPDATE on `write_admission_fences` or any immutable column of `write_admissions`.
 * - Guarded UPDATE on `write_fences` only at matching `fence_key`, `epoch`, and `closed = FALSE`, except the one
 *   takeover of a fence a failed transition left closed ([takeoverFailedFenceAtEpoch]).
 * - Guarded UPDATE on `write_admissions` only to `state`, `receipt_ref`, `settled_at` where
 *   `state = 'admitted'` and both `decision_id` and `command_digest` match.
 */
class WriteAdmissionRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /**
     * Bounds the rest of the current transaction by [remainingMs]: transaction-local `lock_timeout` and
     * `statement_timeout` on the server, and the JDBC query timeout of every statement on this connection.
     */
    fun applyLocalBudget(remainingMs: Long) {
        boundConnection()?.setTimeoutInMillis(remainingMs.coerceAtLeast(1L))
        jdbc.queryForObject(
            "SELECT pg_catalog.set_config('lock_timeout', :lock, true) || pg_catalog.set_config('statement_timeout', :statement, true)",
            mapOf(
                "lock" to "${OperationBudget.lockTimeoutMs(remainingMs)}ms",
                "statement" to "${OperationBudget.statementTimeoutMs(remainingMs)}ms",
            ),
            String::class.java,
        )
    }

    /** The transaction's connection holder; Spring derives each statement's query timeout from its deadline. */
    private fun boundConnection(): ConnectionHolder? =
        jdbc.jdbcTemplate.dataSource?.let { TransactionSynchronizationManager.getResource(it) as? ConnectionHolder }

    /** Reads the primary's wall clock. `now()` would return the transaction's start, however long it has waited. */
    fun currentDatabaseTime(): Instant =
        requireNotNull(
            jdbc.queryForObject("SELECT pg_catalog.clock_timestamp()", emptyMap<String, Any>(), OffsetDateTime::class.java),
        ).toInstant()

    /** Provisions a fence at initial epoch 1 inside a trusted provisioning transaction. */
    fun insertFence(fenceKey: Digest32): Boolean =
        jdbc.update(
            """
            INSERT INTO write_fences (fence_key, epoch, closed, transition_id)
            VALUES (:fenceKey, 1, FALSE, NULL)
            ON CONFLICT (fence_key) DO NOTHING
            """.trimIndent(),
            byteaParam("fenceKey", fenceKey),
        ) == 1

    /** Acquires shared row locks (`FOR SHARE`) on [sortedKeys] in unsigned byte order. */
    fun lockFencesForShare(sortedKeys: List<Digest32>): List<WriteFence> {
        if (sortedKeys.isEmpty()) return emptyList()
        return jdbc.query(
            """
            SELECT fence_key, epoch, closed, transition_id
              FROM write_fences
             WHERE fence_key IN (:fenceKeys)
             ORDER BY fence_key ASC
               FOR SHARE
            """.trimIndent(),
            mapOf("fenceKeys" to sortedKeys.map(Digest32::bytes)),
            FENCE_MAPPER,
        )
    }

    /** Acquires exclusive row locks (`FOR UPDATE`) on [sortedKeys] in unsigned byte order. */
    fun lockFencesForUpdate(sortedKeys: List<Digest32>): List<WriteFence> {
        if (sortedKeys.isEmpty()) return emptyList()
        return jdbc.query(
            """
            SELECT fence_key, epoch, closed, transition_id
              FROM write_fences
             WHERE fence_key IN (:fenceKeys)
             ORDER BY fence_key ASC
               FOR UPDATE
            """.trimIndent(),
            mapOf("fenceKeys" to sortedKeys.map(Digest32::bytes)),
            FENCE_MAPPER,
        )
    }

    /** Guarded single-step fence advance and closure at matching epoch. */
    fun closeFenceAtEpoch(
        fenceKey: Digest32,
        expectedEpoch: Long,
        transitionId: UUID,
    ): Int =
        jdbc.update(
            """
            UPDATE write_fences
               SET epoch = epoch + 1,
                   closed = TRUE,
                   transition_id = :transitionId
             WHERE fence_key = :fenceKey
               AND epoch = :expectedEpoch
               AND closed = FALSE
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("fenceKey", fenceKey.bytes(), Types.BINARY)
                .addValue("expectedEpoch", expectedEpoch)
                .addValue("transitionId", transitionId),
        )

    /**
     * Moves a closed fence from the failed transition that holds it to [transitionId], advancing its epoch. It never
     * opens the fence and never matches one held by a transition in any other state (#1286 D3).
     */
    fun takeoverFailedFenceAtEpoch(
        fenceKey: Digest32,
        expectedEpoch: Long,
        failedTransitionId: UUID,
        transitionId: UUID,
    ): Int =
        jdbc.update(
            """
            UPDATE write_fences
               SET epoch = epoch + 1,
                   closed = TRUE,
                   transition_id = :transitionId
             WHERE fence_key = :fenceKey
               AND epoch = :expectedEpoch
               AND closed = TRUE
               AND transition_id = :failedTransitionId
               AND EXISTS (
                   SELECT 1
                     FROM write_transitions t
                    WHERE t.transition_id = :failedTransitionId
                      AND t.state = 'failed'
               )
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("fenceKey", fenceKey.bytes(), Types.BINARY)
                .addValue("expectedEpoch", expectedEpoch)
                .addValue("failedTransitionId", failedTransitionId)
                .addValue("transitionId", transitionId),
        )

    /**
     * Post-settlement fence reactivation (#1325, #1293 §A.3): reopens a closed authority fence ONLY
     * after its closing transition reached `completed` AND zero unsettled `admitted` writes remain on
     * the fence. Advances `epoch = epoch + 1` so every prior admission's epoch stays strictly stale
     * (`f.epoch <> l.epoch`) and old admissions, sessions, or terminal rows can never reopen.
     */
    fun reactivateSettledFenceAtEpoch(
        fenceKey: Digest32,
        expectedEpoch: Long,
        closedTransitionId: UUID,
    ): Int =
        jdbc.update(
            """
            UPDATE write_fences
               SET epoch = epoch + 1,
                   closed = FALSE,
                   transition_id = NULL
             WHERE fence_key = :fenceKey
               AND epoch = :expectedEpoch
               AND closed = TRUE
               AND transition_id = :closedTransitionId
               AND EXISTS (
                   SELECT 1
                     FROM write_transitions t
                    WHERE t.transition_id = :closedTransitionId
                      AND t.state = 'completed'
               )
               AND NOT EXISTS (
                   SELECT 1
                     FROM write_admission_fences l
                     JOIN write_admissions a ON a.decision_id = l.decision_id
                    WHERE l.fence_key = :fenceKey
                      AND a.state = 'admitted'
               )
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("fenceKey", fenceKey.bytes(), Types.BINARY)
                .addValue("expectedEpoch", expectedEpoch)
                .addValue("closedTransitionId", closedTransitionId),
        )

    /**
     * Inserts a new `admitted` row using DB time for `admitted_at`. Returns the database-stamped
     * `admitted_at` when elected, or `null` when `command_id` already exists.
     */
    fun insertAdmission(
        decisionId: UUID,
        commandId: Digest32,
        commandDigest: Digest32,
        deadlineAt: Instant,
        authority: WriteAuthorityContext,
    ): Instant? {
        val params = admissionParams(decisionId, commandId, commandDigest, deadlineAt, authority)
        return jdbc
            .query(INSERT_ADMISSION_SQL, params) { rs, _ ->
                rs.getObject("admitted_at", OffsetDateTime::class.java).toInstant()
            }.firstOrNull()
    }

    /** Persists immutable `(decision_id, fence_key, epoch)` links in unsigned byte order. */
    fun insertAdmissionFences(
        decisionId: UUID,
        lockedEpochs: Map<Digest32, Long>,
    ) {
        val ordered = lockedEpochs.entries.sortedBy { it.key }
        for ((fenceKey, epoch) in ordered) {
            jdbc.update(
                """
                INSERT INTO write_admission_fences (decision_id, fence_key, epoch)
                VALUES (:decisionId, :fenceKey, :epoch)
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("decisionId", decisionId)
                    .addValue("fenceKey", fenceKey.bytes(), Types.BINARY)
                    .addValue("epoch", epoch),
            )
        }
    }

    /** Reads an admission and its fence links by unique `command_id` from the primary. */
    fun findByCommandId(commandId: Digest32): WriteAdmissionRecord? {
        val row =
            jdbc
                .query(
                    "$SELECT_ADMISSION_SQL WHERE command_id = :commandId",
                    byteaParam("commandId", commandId),
                    ADMISSION_ROW_MAPPER,
                ).firstOrNull() ?: return null
        return row.withFences(findFenceEpochs(row.decisionId))
    }

    /** Reads an admission and its fence links by `decision_id` from the primary. */
    fun findByDecisionId(decisionId: UUID): WriteAdmissionRecord? {
        val row =
            jdbc
                .query(
                    "$SELECT_ADMISSION_SQL WHERE decision_id = :decisionId",
                    mapOf("decisionId" to decisionId),
                    ADMISSION_ROW_MAPPER,
                ).firstOrNull() ?: return null
        return row.withFences(findFenceEpochs(row.decisionId))
    }

    /** True when any fence [decisionId] was admitted under has been closed since. */
    fun hasAnyClosedFence(decisionId: UUID): Boolean =
        requireNotNull(
            jdbc.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1
                      FROM write_admission_fences l
                      JOIN write_fences f ON f.fence_key = l.fence_key
                     WHERE l.decision_id = :decisionId
                       AND (f.closed OR f.epoch <> l.epoch)
                )
                """.trimIndent(),
                mapOf("decisionId" to decisionId),
                Boolean::class.java,
            ),
        )

    /** Returns all unsettled (`state = 'admitted'`) decision IDs linked to any key in [fenceKeys]. */
    fun findAdmittedDecisionIdsForFences(fenceKeys: List<Digest32>): Set<UUID> {
        if (fenceKeys.isEmpty()) return emptySet()
        return jdbc
            .query(
                """
                SELECT DISTINCT l.decision_id
                  FROM write_admission_fences l
                  JOIN write_admissions a ON a.decision_id = l.decision_id
                 WHERE l.fence_key IN (:fenceKeys)
                   AND a.state = 'admitted'
                 ORDER BY l.decision_id ASC
                """.trimIndent(),
                mapOf("fenceKeys" to fenceKeys.map(Digest32::bytes)),
            ) { rs, _ -> rs.getObject("decision_id", UUID::class.java) }
            .toCollection(LinkedHashSet())
    }

    /**
     * Single guarded compare-and-set from `admitted` to a verified terminal outcome (`committed`,
     * `refused`, or `cancelled`) with matching `decision_id` and `command_digest`.
     */
    fun settleAdmission(
        decisionId: UUID,
        commandDigest: Digest32,
        state: WriteAdmissionState,
        receiptRef: UUID?,
    ): Int {
        require(state.isTerminal) { "Target settlement state must be terminal, got ${state.wire}" }
        require((state == WriteAdmissionState.CANCELLED) == (receiptRef == null)) {
            "receiptRef must be null iff settling to cancelled"
        }
        return jdbc.update(
            """
            UPDATE write_admissions
               SET state = :state,
                   receipt_ref = :receiptRef,
                   settled_at = pg_catalog.clock_timestamp()
             WHERE decision_id = :decisionId
               AND command_digest = :commandDigest
               AND state = 'admitted'
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("decisionId", decisionId)
                .addValue("commandDigest", commandDigest.bytes(), Types.BINARY)
                .addValue("state", state.wire)
                .addValue("receiptRef", receiptRef),
        )
    }

    private fun findFenceEpochs(decisionId: UUID): Map<Digest32, Long> {
        val pairs =
            jdbc.query(
                """
                SELECT fence_key, epoch
                  FROM write_admission_fences
                 WHERE decision_id = :decisionId
                 ORDER BY fence_key ASC
                """.trimIndent(),
                mapOf("decisionId" to decisionId),
            ) { rs, _ -> Digest32.of(rs.getBytes("fence_key")) to rs.getLong("epoch") }
        return linkedMapOf<Digest32, Long>().apply {
            for ((key, epoch) in pairs) {
                put(key, epoch)
            }
        }
    }

    private fun admissionParams(
        decisionId: UUID,
        commandId: Digest32,
        commandDigest: Digest32,
        deadlineAt: Instant,
        auth: WriteAuthorityContext,
    ): MapSqlParameterSource =
        MapSqlParameterSource()
            .addValue("decisionId", decisionId)
            .addValue("commandId", commandId.bytes(), Types.BINARY)
            .addValue("commandDigest", commandDigest.bytes(), Types.BINARY)
            .addValue("deadlineAt", Timestamp.from(deadlineAt))
            .addValue("callerKind", auth.callerKind.wire)
            .addValue("callerId", auth.callerId)
            .addValue("clientId", auth.clientId)
            .addValue("subjectId", auth.subjectId)
            .addValue("subjectKind", auth.subjectKind.wire)
            .addValue("acting", auth.acting)
            .addValue("actorId", auth.actorId)
            .addValue("channel", auth.channel.wire)
            .addValue("audience", auth.audience)
            .addValue("scope", auth.scope.wire)
            .addValue("tenantId", auth.tenantId)
            .addValue("workspaceId", auth.workspaceId)
            .addValue("resourceWorkspaceId", auth.resourceWorkspaceId)
            .addValue("datasourceId", auth.datasourceId)
            .addValue("operationId", auth.operationId)
            .addValue("resourceId", auth.resourceId)
            .addValue("policyId", auth.policyId)
            .addValue("roleId", auth.roleId)
            .addValue("action", auth.action)
            .addValue("version", auth.version)
            .addValue("resourceVersion", auth.resourceVersion)
            .addValue("policyVersion", auth.policyVersion)
            .addValue("grantRevision", auth.grantRevision)
            .addValue("sid", auth.sid)
            .addValue("sessionRevision", auth.sessionRevision)
            .addValue("contextRevision", auth.contextRevision)

    private fun byteaParam(
        name: String,
        digest: Digest32,
    ): MapSqlParameterSource = MapSqlParameterSource().addValue(name, digest.bytes(), Types.BINARY)

    private data class AdmissionRow(
        val decisionId: UUID,
        val commandId: Digest32,
        val commandDigest: Digest32,
        val admittedAt: Instant,
        val deadlineAt: Instant,
        val state: WriteAdmissionState,
        val receiptRef: UUID?,
        val settledAt: Instant?,
        val authority: WriteAuthorityContext,
    ) {
        fun withFences(fences: Map<Digest32, Long>): WriteAdmissionRecord =
            WriteAdmissionRecord(
                decisionId = decisionId,
                commandId = commandId,
                commandDigest = commandDigest,
                admittedAt = admittedAt,
                deadlineAt = deadlineAt,
                state = state,
                receiptRef = receiptRef,
                settledAt = settledAt,
                authority = authority,
                fenceEpochs = fences,
            )
    }

    private companion object {
        val INSERT_ADMISSION_SQL =
            """
            INSERT INTO write_admissions (
                decision_id, command_id, command_digest, admitted_at, deadline_at, state, receipt_ref, settled_at,
                caller_kind, caller_id, client_id, subject_id, subject_kind, acting, actor_id, channel, audience,
                scope, tenant_id, workspace_id, resource_workspace_id, datasource_id, operation_id, resource_id,
                policy_id, role_id, action, version, resource_version, policy_version, grant_revision,
                sid, session_revision, context_revision
            )
            VALUES (
                :decisionId, :commandId, :commandDigest, pg_catalog.clock_timestamp(), :deadlineAt, 'admitted', NULL, NULL,
                :callerKind, :callerId, :clientId, :subjectId, :subjectKind, :acting, :actorId, :channel, :audience,
                :scope, :tenantId, :workspaceId, :resourceWorkspaceId, :datasourceId, :operationId, :resourceId,
                :policyId, :roleId, :action, :version, :resourceVersion, :policyVersion, :grantRevision,
                :sid, :sessionRevision, :contextRevision
            )
            ON CONFLICT (command_id) DO NOTHING
            RETURNING admitted_at
            """.trimIndent()

        const val SELECT_ADMISSION_SQL =
            "SELECT decision_id, command_id, command_digest, admitted_at, deadline_at, state, receipt_ref, settled_at, " +
                "caller_kind, caller_id, client_id, subject_id, subject_kind, acting, actor_id, channel, audience, " +
                "scope, tenant_id, workspace_id, resource_workspace_id, datasource_id, operation_id, resource_id, " +
                "policy_id, role_id, action, version, resource_version, policy_version, grant_revision, " +
                "sid, session_revision, context_revision FROM write_admissions"

        val FENCE_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                WriteFence(
                    fenceKey = Digest32.of(rs.getBytes("fence_key")),
                    epoch = rs.getLong("epoch"),
                    closed = rs.getBoolean("closed"),
                    transitionId = rs.getObject("transition_id", UUID::class.java),
                )
            }

        val ADMISSION_ROW_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                AdmissionRow(
                    decisionId = rs.getObject("decision_id", UUID::class.java),
                    commandId = Digest32.of(rs.getBytes("command_id")),
                    commandDigest = Digest32.of(rs.getBytes("command_digest")),
                    admittedAt = rs.getObject("admitted_at", OffsetDateTime::class.java).toInstant(),
                    deadlineAt = rs.getObject("deadline_at", OffsetDateTime::class.java).toInstant(),
                    state = WriteAdmissionState.fromWire(rs.getString("state")),
                    receiptRef = rs.getObject("receipt_ref", UUID::class.java),
                    settledAt = rs.getObject("settled_at", OffsetDateTime::class.java)?.toInstant(),
                    authority = mapAuthority(rs),
                )
            }

        private fun mapAuthority(rs: ResultSet): WriteAuthorityContext =
            WriteAuthorityContext(
                callerKind = WriteCallerKind.fromWire(rs.getString("caller_kind")),
                callerId = rs.getString("caller_id"),
                clientId = rs.getString("client_id"),
                subjectId = rs.getString("subject_id"),
                subjectKind = WriteSubjectKind.fromWire(rs.getString("subject_kind")),
                acting = rs.getBoolean("acting"),
                actorId = rs.getString("actor_id"),
                channel = WriteChannel.fromWire(rs.getString("channel")),
                audience = rs.getString("audience"),
                scope = WriteScopeKind.fromWire(rs.getString("scope")),
                tenantId = rs.getString("tenant_id"),
                workspaceId = rs.getString("workspace_id"),
                resourceWorkspaceId = rs.getString("resource_workspace_id"),
                datasourceId = rs.getString("datasource_id"),
                operationId = rs.getString("operation_id"),
                version = rs.getInt("version"),
                resourceId = rs.getString("resource_id"),
                resourceVersion = rs.getInt("resource_version"),
                policyId = rs.getString("policy_id"),
                policyVersion = rs.getInt("policy_version"),
                roleId = rs.getString("role_id"),
                action = rs.getString("action"),
                grantRevision = rs.getLong("grant_revision"),
                sid = rs.getObject("sid", UUID::class.java),
                sessionRevision = rs.getObject("session_revision") as Long?,
                contextRevision = rs.getObject("context_revision") as Long?,
            )
    }
}
