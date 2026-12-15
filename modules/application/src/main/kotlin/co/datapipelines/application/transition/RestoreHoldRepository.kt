package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteCommitPermit
import co.datapipelines.application.admission.WriterHoldGate
import co.datapipelines.authorization.Digest32
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** An active hold; [heldAt] and [holdEpoch] identify it, so a hold placed again meanwhile is a different one. */
internal data class ActiveHold(
    val heldAt: Instant,
    val holdEpoch: Long,
)

/** One persisted `write_hold_permits` row together with its 32-byte command digest for read-only writer probes. */
internal data class StoredHoldPermit(
    val permit: UnresolvedHoldPermit,
    val commandDigest: Digest32,
)

/** Consistent snapshot of active hold state and remaining commit-window permits on the metadata primary clock. */
internal data class DrainSnapshot(
    val activeHold: ActiveHold?,
    val permits: List<StoredHoldPermit>,
    val databaseNow: Instant,
)

/** Where restore holds and commit-window permits are kept. */
internal interface RestoreHoldStore : RestoreHoldPermitStore {
    fun hold(
        datasourceId: String,
        reason: String,
    ): ActiveHold

    fun isHeld(datasourceId: String): Boolean

    /** Every datasource with an active hold. */
    fun heldDatasources(): List<String>

    /** The active hold and the decisions of [datasourceId] metadata still holds as admitted, or null when not held. */
    fun <T> inspect(
        datasourceId: String,
        block: (ActiveHold, Set<UUID>) -> T,
    ): T?

    /**
     * Releases [expected] when it is still the active hold, [refusal] finds nothing against admitted decisions, and
     * every remaining permit is reconciled; changes nothing otherwise.
     */
    fun release(
        datasourceId: String,
        expected: ActiveHold,
        evidence: PairedCheckpointEvidence,
        refusal: (Set<UUID>) -> ReactivationOutcome.Refused?,
    ): ReactivationOutcome

    /** Stage 1 check under shared advisory lock: open `hold_epoch` (`0` if never held) or `null` when active. */
    fun currentEpochIfOpen(datasourceId: String): Long?

    fun readDrainSnapshot(datasourceId: String): DrainSnapshot
}

/** Persists and resolves the writer's decision-linked commit windows. */
internal interface RestoreHoldPermitStore {
    /** Stage 2 check under shared advisory lock: persists a commit-window permit iff open at [expectedEpoch]. */
    fun enterCommitWindow(
        datasourceId: String,
        expectedEpoch: Long,
        decisionId: UUID,
        commandDigest: Digest32,
        operationKind: String,
        window: Duration,
    ): WriteCommitPermit?

    fun deletePermit(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    )

    fun markPermitUncertain(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    )

    fun markPermitQuiesced(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    )
}

/**
 * JDBC persistence of `write_restore_holds` and `write_hold_permits` (#1286 §A.2.4, D1).
 *
 * Every restore-hold mutation and writer-boundary check serializes on per-datasource two-key advisory locks
 * (`HOLD_ADVISORY_NAMESPACE`), in short bounded metadata transactions that never span writer I/O. Permits are
 * never expired or deleted by clock time (enforced by `WriteTransitionSqlAppendOnlyTest`).
 */
internal class RestoreHoldRepository(
    private val transactions: MetadataTransactions,
    private val jdbc: NamedParameterJdbcTemplate,
) : RestoreHoldStore {
    override fun hold(
        datasourceId: String,
        reason: String,
    ): ActiveHold =
        transactions.run {
            lockHoldExclusive(datasourceId)
            jdbc
                .query(
                    """
                    INSERT INTO write_restore_holds (datasource_id, active, hold_epoch, reason, held_at)
                    VALUES (:ds, TRUE, 1, :reason, pg_catalog.clock_timestamp())
                    ON CONFLICT (datasource_id) DO UPDATE
                       SET active = TRUE,
                           hold_epoch = write_restore_holds.hold_epoch + 1,
                           reason = EXCLUDED.reason,
                           held_at = EXCLUDED.held_at,
                           reactivated_at = NULL,
                           metadata_checkpoint_at = NULL,
                           writer_checkpoint_at = NULL,
                           key_pin_sha256 = NULL
                    RETURNING held_at, hold_epoch
                    """.trimIndent(),
                    mapOf("ds" to datasourceId, "reason" to reason),
                ) { rs, _ ->
                    ActiveHold(
                        heldAt = rs.getObject("held_at", OffsetDateTime::class.java).toInstant(),
                        holdEpoch = rs.getLong("hold_epoch"),
                    )
                }.single()
        }

    override fun isHeld(datasourceId: String): Boolean =
        transactions.run {
            requireNotNull(
                jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM write_restore_holds WHERE datasource_id = :ds AND active)",
                    mapOf("ds" to datasourceId),
                    Boolean::class.java,
                ),
            )
        }

    override fun heldDatasources(): List<String> =
        transactions.run {
            jdbc.query("SELECT datasource_id FROM write_restore_holds WHERE active ORDER BY datasource_id") { rs, _ ->
                rs.getString("datasource_id")
            }
        }

    override fun <T> inspect(
        datasourceId: String,
        block: (ActiveHold, Set<UUID>) -> T,
    ): T? = transactions.run { lockActive(datasourceId)?.let { block(it, admitted(datasourceId)) } }

    override fun release(
        datasourceId: String,
        expected: ActiveHold,
        evidence: PairedCheckpointEvidence,
        refusal: (Set<UUID>) -> ReactivationOutcome.Refused?,
    ): ReactivationOutcome =
        transactions.run {
            lockHoldExclusive(datasourceId)
            val active = lockActive(datasourceId)
            if (active != expected) {
                return@run ReactivationOutcome.Refused(WriteRestoreHolds.REASON_HOLD_CHANGED)
            }
            val currentAdmitted = admitted(datasourceId)
            refusal(currentAdmitted)?.let { return@run it }
            val permits = readPermits(datasourceId, forUpdate = true)
            if (permits.isNotEmpty()) {
                val blocking =
                    permits.count { stored ->
                        !permitReconciled(stored.permit, evidence, currentAdmitted)
                    }
                if (blocking > 0) {
                    return@run ReactivationOutcome.Refused(WriteRestoreHolds.REASON_DRAIN_PENDING, unreconciled = blocking)
                }
                val deleted = deleteReconciledPermits(datasourceId, permits.map { it.permit.permitId })
                check(deleted == permits.size) { "reconciled permits changed under their locks" }
            }
            check(markReleased(datasourceId, expected.holdEpoch, evidence) == 1) { "active hold changed under its lock" }
            ReactivationOutcome.Reactivated
        }

    override fun currentEpochIfOpen(datasourceId: String): Long? =
        transactions.run {
            lockHoldShared(datasourceId)
            val row = readHoldRow(datasourceId) ?: return@run 0L
            if (row.first) null else row.second
        }

    override fun enterCommitWindow(
        datasourceId: String,
        expectedEpoch: Long,
        decisionId: UUID,
        commandDigest: Digest32,
        operationKind: String,
        window: Duration,
    ): WriteCommitPermit? =
        transactions.run {
            lockHoldShared(datasourceId)
            val row = readHoldRow(datasourceId)
            val active = row?.first ?: false
            val currentEpoch = row?.second ?: 0L
            if (active || currentEpoch != expectedEpoch) return@run null
            val permitId = UUID.randomUUID()
            val windowMs = window.toMillis().coerceIn(1L, MAX_PERMIT_WINDOW_MS)
            jdbc.update(
                """
                WITH now_ts AS (SELECT pg_catalog.clock_timestamp() AS ts)
                INSERT INTO write_hold_permits (
                    permit_id, datasource_id, decision_id, command_digest,
                    operation_kind, hold_epoch, state, acquired_at, deadline_at
                )
                SELECT :permitId, :ds, :decisionId, :digest, :kind, :holdEpoch, 'in_flight',
                       ts, ts + (:windowMs * INTERVAL '1 millisecond')
                  FROM now_ts
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("permitId", permitId)
                    .addValue("ds", datasourceId)
                    .addValue("decisionId", decisionId)
                    .addValue("digest", commandDigest.bytes(), Types.BINARY)
                    .addValue("kind", operationKind)
                    .addValue("holdEpoch", currentEpoch)
                    .addValue("windowMs", windowMs),
            )
            WriteCommitPermit(permitId, datasourceId, decisionId, currentEpoch, operationKind)
        }

    override fun deletePermit(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    ) {
        transactions.run {
            jdbc.update(
                """
                DELETE FROM write_hold_permits
                 WHERE permit_id = :permitId
                   AND datasource_id = :ds
                   AND hold_epoch = :holdEpoch
                """.trimIndent(),
                mapOf("permitId" to permitId, "ds" to datasourceId, "holdEpoch" to holdEpoch),
            )
        }
    }

    override fun markPermitUncertain(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    ) {
        transactions.run {
            jdbc.update(
                """
                UPDATE write_hold_permits
                   SET state = 'uncertain'
                 WHERE permit_id = :permitId
                   AND datasource_id = :ds
                   AND hold_epoch = :holdEpoch
                   AND state = 'in_flight'
                """.trimIndent(),
                mapOf("permitId" to permitId, "ds" to datasourceId, "holdEpoch" to holdEpoch),
            )
        }
    }

    override fun markPermitQuiesced(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    ) {
        transactions.run {
            jdbc.update(
                """
                UPDATE write_hold_permits
                   SET state = 'quiesced', quiesced_at = pg_catalog.clock_timestamp()
                 WHERE permit_id = :permitId
                   AND datasource_id = :ds
                   AND hold_epoch = :holdEpoch
                   AND state IN ('in_flight', 'uncertain')
                """.trimIndent(),
                mapOf("permitId" to permitId, "ds" to datasourceId, "holdEpoch" to holdEpoch),
            )
        }
    }

    override fun readDrainSnapshot(datasourceId: String): DrainSnapshot =
        transactions.run {
            val active =
                jdbc
                    .query(
                        "SELECT held_at, hold_epoch FROM write_restore_holds WHERE datasource_id = :ds AND active",
                        mapOf("ds" to datasourceId),
                    ) { rs, _ ->
                        ActiveHold(
                            rs.getObject("held_at", OffsetDateTime::class.java).toInstant(),
                            rs.getLong("hold_epoch"),
                        )
                    }.firstOrNull()
            DrainSnapshot(active, if (active == null) emptyList() else readPermits(datasourceId), databaseNow())
        }

    private fun lockHoldExclusive(datasourceId: String) {
        jdbc.queryForObject(
            "SELECT pg_catalog.pg_advisory_xact_lock(:namespace, :key)::text",
            mapOf("namespace" to HOLD_ADVISORY_NAMESPACE, "key" to advisoryKey(datasourceId)),
            String::class.java,
        )
    }

    private fun lockHoldShared(datasourceId: String) {
        jdbc.queryForObject(
            "SELECT pg_catalog.pg_advisory_xact_lock_shared(:namespace, :key)::text",
            mapOf("namespace" to HOLD_ADVISORY_NAMESPACE, "key" to advisoryKey(datasourceId)),
            String::class.java,
        )
    }

    private fun readHoldRow(datasourceId: String): Pair<Boolean, Long>? =
        jdbc
            .query(
                "SELECT active, hold_epoch FROM write_restore_holds WHERE datasource_id = :ds",
                mapOf("ds" to datasourceId),
            ) { rs, _ -> rs.getBoolean("active") to rs.getLong("hold_epoch") }
            .firstOrNull()

    private fun lockActive(datasourceId: String): ActiveHold? =
        jdbc
            .query(
                "SELECT held_at, hold_epoch FROM write_restore_holds WHERE datasource_id = :ds AND active FOR UPDATE",
                mapOf("ds" to datasourceId),
            ) { rs, _ ->
                ActiveHold(
                    rs.getObject("held_at", OffsetDateTime::class.java).toInstant(),
                    rs.getLong("hold_epoch"),
                )
            }.firstOrNull()

    private fun admitted(datasourceId: String): Set<UUID> =
        jdbc
            .query(
                "SELECT decision_id FROM write_admissions WHERE datasource_id = :ds AND state = 'admitted'",
                mapOf("ds" to datasourceId),
            ) { rs, _ -> rs.getObject("decision_id", UUID::class.java) }
            .toSet()

    private fun readPermits(
        datasourceId: String,
        forUpdate: Boolean = false,
    ): List<StoredHoldPermit> {
        val lock = if (forUpdate) "FOR UPDATE" else ""
        return jdbc.query(
            """
            SELECT permit_id, decision_id, command_digest, operation_kind, hold_epoch, state, acquired_at, deadline_at, quiesced_at
              FROM write_hold_permits
             WHERE datasource_id = :ds
             ORDER BY acquired_at, permit_id $lock
            """.trimIndent(),
            mapOf("ds" to datasourceId),
        ) { rs, _ ->
            StoredHoldPermit(
                permit =
                    UnresolvedHoldPermit(
                        permitId = rs.getObject("permit_id", UUID::class.java),
                        decisionId = rs.getObject("decision_id", UUID::class.java),
                        operationKind = rs.getString("operation_kind"),
                        holdEpoch = rs.getLong("hold_epoch"),
                        state = rs.getString("state"),
                        acquiredAt = rs.getObject("acquired_at", OffsetDateTime::class.java).toInstant(),
                        deadlineAt = rs.getObject("deadline_at", OffsetDateTime::class.java).toInstant(),
                        quiescedAt = rs.getObject("quiesced_at", OffsetDateTime::class.java)?.toInstant(),
                    ),
                commandDigest = Digest32.of(rs.getBytes("command_digest")),
            )
        }
    }

    private fun deleteReconciledPermits(
        datasourceId: String,
        permitIds: List<UUID>,
    ): Int =
        jdbc.update(
            """
            DELETE FROM write_hold_permits
             WHERE datasource_id = :ds
               AND permit_id IN (:permitIds)
               AND state = 'quiesced'
            """.trimIndent(),
            mapOf("ds" to datasourceId, "permitIds" to permitIds),
        )

    private fun markReleased(
        datasourceId: String,
        expectedEpoch: Long,
        evidence: PairedCheckpointEvidence,
    ): Int =
        jdbc.update(
            """
            UPDATE write_restore_holds
               SET active = FALSE,
                   reactivated_at = pg_catalog.clock_timestamp(),
                   metadata_checkpoint_at = :metadataAt,
                   writer_checkpoint_at = :writerAt,
                   key_pin_sha256 = :keyPin
             WHERE datasource_id = :ds
               AND active = TRUE
               AND hold_epoch = :expectedEpoch
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("ds", datasourceId)
                .addValue("expectedEpoch", expectedEpoch)
                .addValue("metadataAt", evidence.metadataCheckpointAt.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("writerAt", evidence.writerCheckpointAt.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("keyPin", evidence.keyPinHex),
        )

    private fun databaseNow(): Instant =
        requireNotNull(
            jdbc.queryForObject(
                "SELECT pg_catalog.clock_timestamp()",
                emptyMap<String, Any>(),
                OffsetDateTime::class.java,
            ),
        ).toInstant()

    companion object {
        const val HOLD_ADVISORY_NAMESPACE = 128601
        const val STATE_IN_FLIGHT = "in_flight"
        const val STATE_UNCERTAIN = "uncertain"
        const val STATE_QUIESCED = "quiesced"
        private const val MAX_PERMIT_WINDOW_MS = 5_000L

        internal fun advisoryKey(datasourceId: String): Int {
            val digest = MessageDigest.getInstance("SHA-256").digest(datasourceId.toByteArray(Charsets.UTF_8))
            return ByteBuffer.wrap(digest).int
        }

        internal fun permitReconciled(
            permit: UnresolvedHoldPermit,
            evidence: PairedCheckpointEvidence,
            currentAdmitted: Set<UUID>,
        ): Boolean {
            val quiescedAt = permit.quiescedAt ?: return false
            val named = permit.permitId in evidence.reconciledPermits
            val checkpointCovers = !evidence.writerCheckpointAt.isBefore(quiescedAt)
            val decisionNeedsCoverage = permit.operationKind == WriterHoldGate.OP_WRITE || permit.decisionId in currentAdmitted
            val decisionCovered =
                !decisionNeedsCoverage ||
                    (
                        permit.decisionId in evidence.metadataDecisionIds &&
                            (permit.decisionId in evidence.reconciledAbsent || permit.decisionId in evidence.writerReceiptDecisionIds)
                    )
            return named && permit.state == STATE_QUIESCED && checkpointCovers && decisionCovered
        }
    }
}

/** Holds of one process, for unit tests that have no metadata database. */
internal class InMemoryRestoreHoldStore : RestoreHoldStore {
    private val held = ConcurrentHashMap<String, ActiveHold>()
    private val epochs = ConcurrentHashMap<String, AtomicLong>()
    private val permits = ConcurrentHashMap<UUID, Pair<String, StoredHoldPermit>>()

    override fun hold(
        datasourceId: String,
        reason: String,
    ): ActiveHold {
        val epoch = epochs.computeIfAbsent(datasourceId) { AtomicLong(0L) }.incrementAndGet()
        return ActiveHold(Instant.now(), epoch).also { held[datasourceId] = it }
    }

    override fun isHeld(datasourceId: String): Boolean = held.containsKey(datasourceId)

    override fun heldDatasources(): List<String> = held.keys.sorted()

    override fun <T> inspect(
        datasourceId: String,
        block: (ActiveHold, Set<UUID>) -> T,
    ): T? = held[datasourceId]?.let { block(it, emptySet()) }

    override fun release(
        datasourceId: String,
        expected: ActiveHold,
        evidence: PairedCheckpointEvidence,
        refusal: (Set<UUID>) -> ReactivationOutcome.Refused?,
    ): ReactivationOutcome {
        val refused = refusal(emptySet())
        if (refused != null) return refused
        val matching = permits.values.filter { it.first == datasourceId }.map { it.second }
        val blocking =
            matching.count {
                !RestoreHoldRepository.permitReconciled(it.permit, evidence, emptySet())
            }
        if (blocking > 0) return ReactivationOutcome.Refused(WriteRestoreHolds.REASON_DRAIN_PENDING, unreconciled = blocking)
        if (!held.remove(datasourceId, expected)) return ReactivationOutcome.Refused(WriteRestoreHolds.REASON_HOLD_CHANGED)
        matching.forEach { permits.remove(it.permit.permitId) }
        return ReactivationOutcome.Reactivated
    }

    override fun currentEpochIfOpen(datasourceId: String): Long? =
        if (held.containsKey(datasourceId)) null else epochs[datasourceId]?.get() ?: 0L

    override fun enterCommitWindow(
        datasourceId: String,
        expectedEpoch: Long,
        decisionId: UUID,
        commandDigest: Digest32,
        operationKind: String,
        window: Duration,
    ): WriteCommitPermit? {
        val open = currentEpochIfOpen(datasourceId) ?: return null
        if (open != expectedEpoch) return null
        val id = UUID.randomUUID()
        val now = Instant.now()
        val row =
            StoredHoldPermit(
                UnresolvedHoldPermit(
                    id,
                    decisionId,
                    operationKind,
                    open,
                    RestoreHoldRepository.STATE_IN_FLIGHT,
                    now,
                    now.plus(window),
                ),
                commandDigest,
            )
        permits[id] = datasourceId to row
        return WriteCommitPermit(id, datasourceId, decisionId, open, operationKind)
    }

    override fun deletePermit(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    ) {
        permits.remove(permitId)
    }

    override fun markPermitUncertain(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    ) {
        permits.computeIfPresent(permitId) { _, entry ->
            val (ds, stored) = entry
            val permit = stored.permit
            if (ds == datasourceId && permit.holdEpoch == holdEpoch && permit.state == RestoreHoldRepository.STATE_IN_FLIGHT) {
                ds to stored.copy(permit = permit.copy(state = RestoreHoldRepository.STATE_UNCERTAIN))
            } else {
                entry
            }
        }
    }

    override fun markPermitQuiesced(
        permitId: UUID,
        datasourceId: String,
        holdEpoch: Long,
    ) {
        permits.computeIfPresent(permitId) { _, entry ->
            val (ds, stored) = entry
            val permit = stored.permit
            if (ds == datasourceId && permit.holdEpoch == holdEpoch && permit.state != RestoreHoldRepository.STATE_QUIESCED) {
                val quiesced = permit.copy(state = RestoreHoldRepository.STATE_QUIESCED, quiescedAt = Instant.now())
                ds to stored.copy(permit = quiesced)
            } else {
                entry
            }
        }
    }

    override fun readDrainSnapshot(datasourceId: String): DrainSnapshot {
        val active = held[datasourceId]
        val list = if (active == null) emptyList() else permits.values.filter { it.first == datasourceId }.map { it.second }
        return DrainSnapshot(active, list, Instant.now())
    }
}
