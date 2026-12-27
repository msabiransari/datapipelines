package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Types
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Durable revocation receipts and the rows they close, for one [side] (#1239 §A.4, V81 and Business V7).
 *
 * A receipt is opened once per command key and only ever moves from PENDING to SETTLED or CONFLICT. It is never deleted:
 * it is the evidence of what was closed. The caller owns the transaction and holds the fences before any row here.
 */
class OauthRevocationRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    val side: OauthSide,
) {
    private val receipts = side.table("oauth_revocations")
    private val targets = side.table("oauth_revocation_targets")

    /** Opens [receipt] unless its command key exists; returns the stored row, locked for the rest of the transaction. */
    fun openOrLock(receipt: NewOauthReceipt): OauthReceiptRow {
        jdbc.update(insertSql(), receiptParams(receipt))
        return requireNotNull(
            jdbc
                .query(
                    "SELECT ${columns()} FROM $receipts WHERE command_key = :key FOR UPDATE",
                    MapSqlParameterSource("key", receipt.commandKey),
                    receiptMapper,
                ).singleOrNull(),
        ) { "an opened receipt is readable in its own transaction" }
    }

    fun find(id: UUID): OauthReceiptRow? =
        jdbc.query("SELECT ${columns()} FROM $receipts WHERE id = :id", mapOf("id" to id), receiptMapper).singleOrNull()

    fun findByCommandKey(key: ByteArray): OauthReceiptRow? =
        jdbc
            .query("SELECT ${columns()} FROM $receipts WHERE command_key = :key", MapSqlParameterSource("key", key), receiptMapper)
            .singleOrNull()

    fun targetsOf(id: UUID): List<OauthReceiptTargetRow> =
        jdbc.query(
            "SELECT target_kind, target_id, target_revision, transition_id, settled_at FROM $targets " +
                "WHERE revocation_id = :id ORDER BY target_kind, target_id",
            mapOf("id" to id),
        ) { rs, _ ->
            OauthReceiptTargetRow(
                kind = OauthTargetKind.fromWire(rs.getString("target_kind")),
                targetId = rs.getString("target_id"),
                revision = rs.getLong("target_revision"),
                transitionId = rs.getObject("transition_id", UUID::class.java),
                settled = rs.getObject("settled_at", OffsetDateTime::class.java) != null,
            )
        }

    /** Records the exact target this receipt closes together with the transition that closes it. */
    fun attachTarget(
        receiptId: UUID,
        kind: OauthTargetKind,
        targetId: String,
        revision: Long,
        transitionId: UUID,
    ) {
        jdbc.update(
            "INSERT INTO $targets (revocation_id, target_kind, target_id, target_revision, transition_id) " +
                "VALUES (:id, :kind, :target, :revision, :transition)",
            mapOf(
                "id" to receiptId,
                "kind" to kind.wire,
                "target" to targetId,
                "revision" to revision,
                "transition" to transitionId,
            ),
        )
    }

    /**
     * Settles the targets whose transition is terminal, then a sealed receipt once every target is settled; a receipt
     * still waiting for a batch stays open even when each batch so far has settled. A transition is terminal only after each
     * decision it recorded is, and no OAuth closure ever reopens a fence, so a superseded (failed) one settles too. Returns
     * whether the receipt is settled.
     */
    fun reconcile(receiptId: UUID): Boolean {
        jdbc.query("SELECT 1 FROM $receipts WHERE id = :id FOR UPDATE", mapOf("id" to receiptId)) { _, _ -> true }
        jdbc.update(
            """
            UPDATE $targets AS target
               SET settled_at = pg_catalog.clock_timestamp()
              FROM public.write_transitions AS transition
             WHERE target.revocation_id = :id
               AND target.settled_at IS NULL
               AND transition.transition_id = target.transition_id
               AND transition.state <> 'pending'
            """.trimIndent(),
            mapOf("id" to receiptId),
        )
        jdbc.update(
            """
            UPDATE $receipts AS receipt
               SET state = 'SETTLED', settled_at = pg_catalog.clock_timestamp(), lease_id = NULL, lease_until = NULL
             WHERE receipt.id = :id
               AND receipt.state = 'PENDING'
               AND receipt.sealed_at IS NOT NULL
               AND EXISTS (SELECT 1 FROM $targets t WHERE t.revocation_id = receipt.id)
               AND NOT EXISTS (SELECT 1 FROM $targets t WHERE t.revocation_id = receipt.id AND t.settled_at IS NULL)
            """.trimIndent(),
            mapOf("id" to receiptId),
        )
        return find(receiptId)?.state == STATE_SETTLED
    }

    /** Records that the receipt names its complete target set. Called with the fences and rows of its last batch. */
    fun seal(receiptId: UUID): Int =
        jdbc.update(
            "UPDATE $receipts SET sealed_at = pg_catalog.clock_timestamp() WHERE id = :id AND state = 'PENDING' AND sealed_at IS NULL",
            mapOf("id" to receiptId),
        )

    /** Seals and settles an intent that names nothing: what it retires had no live family to close. */
    fun settleEmpty(receiptId: UUID): Int =
        jdbc.update(
            """
            UPDATE $receipts AS receipt
               SET state = 'SETTLED', settled_at = pg_catalog.clock_timestamp(),
                   sealed_at = COALESCE(receipt.sealed_at, pg_catalog.clock_timestamp()), lease_id = NULL, lease_until = NULL
             WHERE receipt.id = :id
               AND receipt.state = 'PENDING'
               AND NOT EXISTS (SELECT 1 FROM $targets t WHERE t.revocation_id = receipt.id)
            """.trimIndent(),
            mapOf("id" to receiptId),
        )

    /**
     * Leases up to [limit] due receipts, or only the pending receipt [only]; a receipt whose holder died is due again when
     * its lease ends.
     */
    fun lease(
        limit: Int,
        lease: Duration,
        only: UUID? = null,
    ): List<OauthReceiptLease> {
        val leaseId = UUID.randomUUID()
        return jdbc.query(
            """
            UPDATE $receipts AS receipt
               SET lease_id = :lease,
                   lease_until = pg_catalog.clock_timestamp() + CAST(:leaseMs AS bigint) * INTERVAL '1 millisecond',
                   attempts = LEAST(receipt.attempts + 1, 1000000)
             WHERE receipt.id IN (
                   SELECT due.id
                     FROM $receipts AS due
                    WHERE due.state = 'PENDING'
                      AND ${if (only == null) "due.next_attempt_at <= pg_catalog.clock_timestamp()" else "due.id = :only"}
                      AND (due.lease_id IS NULL OR due.lease_until < pg_catalog.clock_timestamp())
                    ORDER BY due.next_attempt_at, due.id
                    LIMIT :limit
                      FOR UPDATE SKIP LOCKED)
            RETURNING receipt.id, receipt.lease_until
            """.trimIndent(),
            mapOf("lease" to leaseId, "leaseMs" to lease.toMillis(), "limit" to limit, "only" to only),
        ) { rs, _ ->
            OauthReceiptLease(
                rs.getObject("id", UUID::class.java),
                leaseId,
                rs.getObject("lease_until", OffsetDateTime::class.java).toInstant(),
            )
        }
    }

    /** Gives a leased receipt back, due again after an exponential delay bounded by [maximum]. */
    fun release(
        lease: OauthReceiptLease,
        first: Duration,
        maximum: Duration,
    ): Int =
        jdbc.update(
            """
            UPDATE $receipts
               SET lease_id = NULL,
                   lease_until = NULL,
                   next_attempt_at = pg_catalog.clock_timestamp()
                       + LEAST(CAST(:first AS numeric) * power(2::numeric, LEAST(GREATEST(attempts - 1, 0), 20)),
                               CAST(:maximum AS numeric)) * INTERVAL '1 millisecond'
             WHERE id = :id AND lease_id = :lease AND state = 'PENDING'
            """.trimIndent(),
            mapOf(
                "id" to lease.receiptId,
                "lease" to lease.leaseId,
                "first" to first.toMillis(),
                "maximum" to maximum.toMillis(),
            ),
        )

    /**
     * Up to [limit] targets a sign-in receipt still has to close, in a stable order: every open family and live authority
     * derived from its sign-ins, and every closed one an earlier receipt still waits for, so this receipt waits as well.
     * A key retirement still has to close its command's key. A receipt of another trigger names its targets when it is
     * opened and has none here.
     */
    fun unattachedTargets(
        receipt: OauthReceiptRow,
        limit: Int,
    ): List<OauthPendingTarget> {
        if (receipt.trigger == OauthTrigger.SIGNING_KEY_RETIREMENT) return unattachedKey(receipt.id)
        val scope = derivedScope(receipt) ?: return emptyList()
        return jdbc.query(
            """
            SELECT found.kind, found.id, found.revision
              FROM (SELECT f.kind, f.id::text AS id, f.revision, f.state = 'OPEN' AS open
                      FROM public.oauth_families f WHERE ${scope.families}
                    UNION ALL
                    SELECT 'origin_authority', a.id::text, a.revision, a.state = 'LIVE'
                      FROM public.oauth_system_origin_authorities a WHERE ${scope.authorities}) AS found
             WHERE NOT EXISTS (SELECT 1 FROM $targets own
                                WHERE own.revocation_id = :receipt AND own.target_kind = found.kind AND own.target_id = found.id)
               AND (found.open OR EXISTS (SELECT 1 FROM $targets other
                                           WHERE other.target_kind = found.kind AND other.target_id = found.id
                                             AND other.settled_at IS NULL))
             ORDER BY found.kind, found.id
             LIMIT :limit
            """.trimIndent(),
            scope.params + mapOf("receipt" to receipt.id, "limit" to limit),
        ) { rs, _ -> OauthPendingTarget(OauthTargetKind.fromWire(rs.getString("kind")), rs.getString("id"), rs.getLong("revision")) }
    }

    private fun unattachedKey(receiptId: UUID): List<OauthPendingTarget> =
        jdbc.query(
            "SELECT c.target_kid, c.expected_key_revision FROM ${side.table("oauth_issuer_key_commands")} c " +
                "WHERE c.revocation_id = :receipt AND NOT EXISTS (SELECT 1 FROM $targets own WHERE own.revocation_id = :receipt " +
                "AND own.target_kind = '${OauthTargetKind.SIGNING_KEY.wire}' AND own.target_id = c.target_kid)",
            mapOf("receipt" to receiptId),
        ) { rs, _ -> OauthPendingTarget(OauthTargetKind.SIGNING_KEY, rs.getString("target_kid"), rs.getLong("expected_key_revision")) }

    private class DerivedScope(
        val families: String,
        val authorities: String,
        val params: Map<String, Any?>,
    )

    private fun derivedScope(receipt: OauthReceiptRow): DerivedScope? {
        val origin = receipt.origin
        return when (receipt.trigger) {
            OauthTrigger.SIGN_IN_CLOSURE -> {
                DerivedScope("f.ceremony_id = :ceremony", "a.ceremony_id = :ceremony", mapOf("ceremony" to origin.ceremonyId))
            }

            OauthTrigger.FACTOR_RESET -> {
                // Both kinds of sign-in the retired epoch covers, each column compared on its own (#1239): one that verified a
                // factor of that epoch or earlier, and one that verified none while that epoch or an earlier one was stored.
                DerivedScope(
                    "f.subject_user_id = :member AND (f.factor_epoch <= :epoch OR f.revocation_epoch <= :epoch)",
                    "a.ceremony_id IN (SELECT c.id FROM public.oauth_system_ceremonies c " +
                        "WHERE c.member_id = :member AND (c.factor_epoch <= :epoch OR c.revocation_epoch <= :epoch))",
                    mapOf("member" to origin.subjectId, "epoch" to origin.retiredFactorEpoch),
                )
            }

            OauthTrigger.ACTION_WITHDRAWAL -> {
                DerivedScope("f.authority_id = :authority", "a.id = :authority", mapOf("authority" to origin.authorityId))
            }

            OauthTrigger.TOKEN_REVOKE,
            OauthTrigger.CODE_REPLAY,
            OauthTrigger.SIGNING_KEY_RETIREMENT,
            OauthTrigger.CONSENT_WITHDRAWAL,
            -> {
                null
            }
        }
    }

    /** Reads the row [kind] and [targetId] name, or null. */
    fun closable(
        kind: OauthTargetKind,
        targetId: String,
    ): OauthClosableRow? =
        when {
            kind.isFamily -> {
                closable(
                    "SELECT revision, state = 'OPEN' AS open, ${side.subjectColumn} AS subject, client_id AS client " +
                        "FROM ${side.table("oauth_families")} WHERE id = CAST(:id AS uuid) AND kind = :kind",
                    kind,
                    targetId,
                )
            }

            kind == OauthTargetKind.SIGNING_KEY -> {
                closable(
                    "SELECT revision, state IN ('SIGNING', 'VERIFYING') AS open, NULL::uuid AS subject, NULL::uuid AS client " +
                        "FROM ${side.table("oauth_signing_keys")} WHERE kid = :id",
                    kind,
                    targetId,
                )
            }

            side == OauthSide.SYSTEM -> {
                closable(
                    "SELECT revision, state = 'LIVE' AS open, member_id AS subject, client_id AS client " +
                        "FROM public.oauth_system_origin_authorities WHERE id = CAST(:id AS uuid)",
                    kind,
                    targetId,
                )
            }

            else -> {
                null
            }
        }

    /** Closes an open family and revokes the grants under it. A family closed by another receipt keeps its first cause. */
    fun closeFamily(
        familyId: UUID,
        cause: String,
    ): Int {
        val confirmedUnder = if (side == OauthSide.SYSTEM) originOf(familyId) else null
        val closed =
            jdbc.update(
                "UPDATE ${side.table("oauth_families")} SET state = 'CLOSED', close_cause = :cause, revision = revision + 1, " +
                    "closed_at = pg_catalog.clock_timestamp() WHERE id = :id AND state = 'OPEN'",
                mapOf("id" to familyId, "cause" to cause),
            )
        if (closed == 1 && confirmedUnder != null) confirmationEnded(confirmedUnder)
        jdbc.update(
            "UPDATE ${side.table("oauth_grants")} SET state = 'REVOKED', revision = revision + 1, " +
                "revoked_at = pg_catalog.clock_timestamp() WHERE family_id = :id AND state = 'ACTIVE'",
            mapOf("id" to familyId),
        )
        return closed
    }

    /** The authority a confirmation's family hangs from, held first: an authority is always locked before its families. */
    private fun originOf(familyId: UUID): UUID? =
        jdbc
            .query(
                "SELECT id FROM public.oauth_system_origin_authorities " +
                    "WHERE id = (SELECT authority_id FROM public.oauth_families WHERE id = :id AND kind = 'consent') FOR UPDATE",
                mapOf("id" to familyId),
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }
            .singleOrNull()

    /** A member who ends an application's access saw a list of confirmations; one that closed since changes that list. */
    private fun confirmationEnded(authorityId: UUID) {
        jdbc.update(
            "UPDATE public.oauth_system_origin_authorities SET withdrawal_view_revision = withdrawal_view_revision + 1 WHERE id = :id",
            mapOf("id" to authorityId),
        )
    }

    /** Ends a live originating authority (System only) and closes nothing else: its consent families are targets of their own. */
    fun endAuthority(
        authorityId: UUID,
        cause: String,
    ): Int {
        require(side == OauthSide.SYSTEM) { "only the System side has originating authorities" }
        return jdbc.update(
            "UPDATE public.oauth_system_origin_authorities SET state = 'ENDED', end_cause = :cause, revision = revision + 1, " +
                "ended_at = pg_catalog.clock_timestamp() WHERE id = :id AND state = 'LIVE'",
            mapOf("id" to authorityId, "cause" to cause),
        )
    }

    private fun closable(
        sql: String,
        kind: OauthTargetKind,
        targetId: String,
    ): OauthClosableRow? =
        jdbc
            .query(sql, mapOf("id" to targetId, "kind" to kind.wire)) { rs, _ ->
                OauthClosableRow(
                    revision = rs.getLong("revision"),
                    open = rs.getBoolean("open"),
                    subjectId = rs.getObject("subject", UUID::class.java),
                    clientId = rs.getObject("client", UUID::class.java),
                )
            }.singleOrNull()

    private fun insertSql(): String {
        val extra = if (side == OauthSide.SYSTEM) ", retired_factor_epoch, ceremony_id, authority_id" else ""
        val values = if (side == OauthSide.SYSTEM) ", :epoch, :ceremony, :authority" else ""
        return "WITH now_ AS (SELECT pg_catalog.clock_timestamp() AS at) " +
            "INSERT INTO $receipts (id, trigger_kind, command_key, command_digest, origin_kind, origin_client_id, " +
            "origin_operator_ref, ${side.subjectColumn}, correlation_id, next_attempt_at, created_at$extra) " +
            "SELECT :id, :trigger, :key, :digest, :originKind, :originClient, :operator, :subject, :correlation, " +
            "now_.at, now_.at$values FROM now_ ON CONFLICT (command_key) DO NOTHING"
    }

    private fun receiptParams(receipt: NewOauthReceipt): MapSqlParameterSource {
        val origin = receipt.origin
        return MapSqlParameterSource()
            .addValue("id", receipt.id)
            .addValue("trigger", receipt.trigger.wire)
            .addValue("key", receipt.commandKey, Types.BINARY)
            .addValue("digest", receipt.commandDigest, Types.BINARY)
            .addValue("originKind", origin.kind)
            .addValue("originClient", origin.clientId, Types.OTHER)
            .addValue("operator", origin.operatorRef, Types.VARCHAR)
            .addValue("subject", origin.subjectId, Types.OTHER)
            .addValue("correlation", receipt.correlationId)
            .addValue("epoch", origin.retiredFactorEpoch, Types.INTEGER)
            .addValue("ceremony", origin.ceremonyId, Types.OTHER)
            .addValue("authority", origin.authorityId, Types.OTHER)
    }

    private fun columns(): String {
        val system = if (side == OauthSide.SYSTEM) ", retired_factor_epoch, ceremony_id, authority_id" else ""
        return "id, trigger_kind, command_key, command_digest, origin_kind, origin_client_id, origin_operator_ref, " +
            "${side.subjectColumn} AS subject, correlation_id, state, sealed_at IS NOT NULL AS sealed$system"
    }

    private val receiptMapper =
        RowMapper { rs: ResultSet, _: Int ->
            val system = side == OauthSide.SYSTEM
            OauthReceiptRow(
                id = rs.getObject("id", UUID::class.java),
                trigger = OauthTrigger.fromWire(rs.getString("trigger_kind")),
                commandKey = rs.getBytes("command_key"),
                commandDigest = rs.getBytes("command_digest"),
                origin =
                    OauthOrigin(
                        kind = rs.getString("origin_kind"),
                        clientId = rs.getObject("origin_client_id", UUID::class.java),
                        operatorRef = rs.getString("origin_operator_ref"),
                        subjectId = rs.getObject("subject", UUID::class.java),
                        retiredFactorEpoch = if (system) rs.getObject("retired_factor_epoch", Int::class.javaObjectType) else null,
                        ceremonyId = if (system) rs.getObject("ceremony_id", UUID::class.java) else null,
                        authorityId = if (system) rs.getObject("authority_id", UUID::class.java) else null,
                    ),
                state = rs.getString("state"),
                sealed = rs.getBoolean("sealed"),
                correlationId = rs.getString("correlation_id"),
            )
        }

    companion object {
        const val STATE_PENDING = "PENDING"
        const val STATE_SETTLED = "SETTLED"
        const val STATE_CONFLICT = "CONFLICT"
    }
}
