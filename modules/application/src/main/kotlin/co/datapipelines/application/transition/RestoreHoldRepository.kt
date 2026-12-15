package co.datapipelines.application.transition

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** An active hold; [heldAt] identifies it, so a hold placed again meanwhile is a different one. */
internal data class ActiveHold(
    val heldAt: Instant,
)

/** Where restore holds are kept. */
internal interface RestoreHoldStore {
    fun hold(
        datasourceId: String,
        reason: String,
    )

    fun isHeld(datasourceId: String): Boolean

    /** Every datasource with an active hold. */
    fun heldDatasources(): List<String>

    /** The active hold and the decisions of [datasourceId] metadata still holds as admitted, or null when not held. */
    fun <T> inspect(
        datasourceId: String,
        block: (ActiveHold, Set<UUID>) -> T,
    ): T?

    /**
     * Releases [expected] when it is still the active hold and [refusal] finds nothing against the decisions admitted
     * now; returns false, or the refusal, without changing anything otherwise.
     */
    fun release(
        datasourceId: String,
        expected: ActiveHold,
        evidence: PairedCheckpointEvidence,
        refusal: (Set<UUID>) -> ReactivationOutcome.Refused?,
    ): ReactivationOutcome
}

/**
 * JDBC persistence of `write_restore_holds` (#1286 §A.2.4, D9): one row per datasource ever held, so every replica and
 * every restart sees the same hold. A row is upserted to active or moved once from active to released; it is never
 * deleted (checked by `WriteTransitionSqlAppendOnlyTest`).
 */
internal class RestoreHoldRepository(
    private val transactions: MetadataTransactions,
    private val jdbc: NamedParameterJdbcTemplate,
) : RestoreHoldStore {
    override fun hold(
        datasourceId: String,
        reason: String,
    ) {
        transactions.run {
            jdbc.update(
                """
                INSERT INTO write_restore_holds (datasource_id, active, reason, held_at)
                VALUES (:ds, TRUE, :reason, pg_catalog.clock_timestamp())
                ON CONFLICT (datasource_id) DO UPDATE
                   SET active = TRUE,
                       reason = EXCLUDED.reason,
                       held_at = EXCLUDED.held_at,
                       reactivated_at = NULL,
                       metadata_checkpoint_at = NULL,
                       writer_checkpoint_at = NULL,
                       key_pin_sha256 = NULL
                """.trimIndent(),
                mapOf("ds" to datasourceId, "reason" to reason),
            )
        }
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
            val refused =
                if (lockActive(datasourceId) == expected) {
                    refusal(admitted(datasourceId))
                } else {
                    ReactivationOutcome.Refused(WriteRestoreHolds.REASON_HOLD_CHANGED)
                }
            refused ?: ReactivationOutcome.Reactivated.also {
                check(markReleased(datasourceId, evidence) == 1) { "active hold changed under its lock" }
            }
        }

    private fun lockActive(datasourceId: String): ActiveHold? =
        jdbc
            .query(
                "SELECT held_at FROM write_restore_holds WHERE datasource_id = :ds AND active FOR UPDATE",
                mapOf("ds" to datasourceId),
            ) { rs, _ -> ActiveHold(rs.getObject("held_at", OffsetDateTime::class.java).toInstant()) }
            .firstOrNull()

    private fun admitted(datasourceId: String): Set<UUID> =
        jdbc
            .query(
                "SELECT decision_id FROM write_admissions WHERE datasource_id = :ds AND state = 'admitted'",
                mapOf("ds" to datasourceId),
            ) { rs, _ -> rs.getObject("decision_id", UUID::class.java) }
            .toSet()

    private fun markReleased(
        datasourceId: String,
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
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("ds", datasourceId)
                .addValue("metadataAt", evidence.metadataCheckpointAt.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("writerAt", evidence.writerCheckpointAt.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("keyPin", evidence.keyPinHex),
        )
}

/** Holds of one process, for unit tests that have no metadata database. */
internal class InMemoryRestoreHoldStore : RestoreHoldStore {
    private val held = ConcurrentHashMap<String, ActiveHold>()

    override fun hold(
        datasourceId: String,
        reason: String,
    ) {
        held[datasourceId] = ActiveHold(Instant.now())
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
        return when {
            refused != null -> refused
            held.remove(datasourceId, expected) -> ReactivationOutcome.Reactivated
            else -> ReactivationOutcome.Refused(WriteRestoreHolds.REASON_HOLD_CHANGED)
        }
    }
}
