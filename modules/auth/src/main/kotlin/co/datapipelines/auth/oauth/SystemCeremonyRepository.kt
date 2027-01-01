package co.datapipelines.auth.oauth

import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ProviderPin
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** Why a sign-in ended before its expiry; [wire] is `oauth_system_ceremonies.close_cause`. */
enum class CeremonyCloseCause(
    val wire: String,
) {
    LOGOUT("logout"),
    FACTOR_REPLACED("factor_replaced"),
    FACTOR_RESET("factor_reset"),
}

/**
 * One completed management sign-in. [expiresAt] is absolute: a reissued cookie never moves it. Its account is fixed for its
 * life: [factorEpoch] when it verified an authenticator, [revocationEpoch] when it verified none (#1417); exactly one is set.
 */
data class SystemCeremony(
    val id: UUID,
    val memberId: UUID,
    val factorEpoch: Int?,
    val revocationEpoch: Int?,
    val live: Boolean,
    val expiresAt: Instant,
    val closeCause: String?,
    val receiptId: UUID?,
    val revision: Long,
)

/**
 * A sign-in to record. A [factorEpoch] must still be the member's ACTIVE one when the row is written. A [revocationEpoch]
 * (#1417) is recorded as given: the caller decides under the member's factor row whether it still stands.
 */
data class NewSystemCeremony(
    val id: UUID,
    val memberId: UUID,
    val origin: String,
    val loginMethod: LoginMethod,
    val providerPin: ProviderPin?,
    val factorEpoch: Int?,
    val revocationEpoch: Int?,
    val createdAt: Instant,
    val expiresAt: Instant,
) {
    init {
        require(SignInAccount.isValid(factorEpoch, revocationEpoch)) { "A sign-in proved exactly one of a factor or a revocation epoch" }
    }
}

/**
 * The primary record of every System sign-in and of what a closed sign-in leaves behind (#1239 §A.1/§A.4, V81).
 *
 * Lock order: identity, user, authenticator, ceremonies in `id` order, then the receipt. No method here takes a write
 * fence; a sign-in with derived authority leaves a durable receipt and the closure worker takes the fences.
 */
class SystemCeremonyRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /**
     * Records [ceremony]. A verified sign-in is recorded only while the member's active factor is still at its epoch; false
     * means it is already stale. A sign-in without one is recorded with its revocation epoch, exactly as given.
     */
    fun open(ceremony: NewSystemCeremony): Boolean {
        val params =
            MapSqlParameterSource()
                .addValue("id", ceremony.id)
                .addValue("member", ceremony.memberId)
                .addValue("origin", ceremony.origin)
                .addValue("method", ceremony.loginMethod.amr)
                .addValue("provider", ceremony.providerPin?.id, Types.OTHER)
                .addValue("providerRevision", ceremony.providerPin?.revision, Types.BIGINT)
                .addValue("epoch", ceremony.factorEpoch, Types.INTEGER)
                .addValue("revocationEpoch", ceremony.revocationEpoch, Types.INTEGER)
                .addValue("createdAt", Timestamp.from(ceremony.createdAt))
                .addValue("expiresAt", Timestamp.from(ceremony.expiresAt))
        val sql =
            if (ceremony.factorEpoch != null) {
                """
                INSERT INTO public.oauth_system_ceremonies (
                    id, member_id, origin, login_method, provider_id, provider_revision, factor_epoch, created_at, expires_at)
                SELECT :id, a.member_id, :origin, :method, :provider, :providerRevision, a.epoch, :createdAt, :expiresAt
                  FROM public.member_authenticators a
                 WHERE a.member_id = :member AND a.status = 'ACTIVE' AND a.epoch = :epoch
                """.trimIndent()
            } else {
                """
                INSERT INTO public.oauth_system_ceremonies (
                    id, member_id, origin, login_method, provider_id, provider_revision, revocation_epoch, created_at, expires_at)
                VALUES (:id, :member, :origin, :method, :provider, :providerRevision, :revocationEpoch, :createdAt, :expiresAt)
                """.trimIndent()
            }
        return jdbc.update(sql, params) == 1
    }

    /** Whether this database records sign-ins at all: the host CLI may run against one that V81 has not reached yet. */
    fun isInstalled(): Boolean =
        jdbc.jdbcOperations.queryForObject(
            "SELECT pg_catalog.to_regclass('public.oauth_system_ceremonies') IS NOT NULL",
            Boolean::class.java,
        ) == true

    fun find(id: UUID): SystemCeremony? = query("$SELECT WHERE id = :id", id)

    fun findForUpdate(id: UUID): SystemCeremony? = query("$SELECT WHERE id = :id FOR UPDATE", id)

    /**
     * Locks every live sign-in of [memberId] opened before the member's factor moved to [newEpoch], in `id` order: one that
     * verified a factor of an earlier epoch, and one that verified none while an earlier epoch (or no row, 0) was stored.
     */
    fun lockSupersededOf(
        memberId: UUID,
        newEpoch: Int,
    ): List<SystemCeremony> =
        jdbc.query(
            "$SELECT WHERE member_id = :member AND ${beforeEpoch("oauth_system_ceremonies")} AND state = 'LIVE' ORDER BY id FOR UPDATE",
            mapOf("member" to memberId, "epoch" to newEpoch),
            MAPPER,
        )

    /** Closes a live sign-in under [receiptId], which a repeated logout of the same cookie joins. */
    fun close(
        id: UUID,
        cause: CeremonyCloseCause,
        receiptId: UUID,
    ): Boolean =
        jdbc.update(
            "UPDATE public.oauth_system_ceremonies SET state = 'CLOSED', close_cause = :cause, receipt_id = :receipt, " +
                "closed_at = pg_catalog.clock_timestamp(), revision = revision + 1 WHERE id = :id AND state = 'LIVE'",
            mapOf("id" to id, "cause" to cause.wire, "receipt" to receiptId),
        ) == 1

    /** Refuses the pending attempts and closes the unspent codes of [ceremonyIds]: neither can become a credential any more. */
    fun retirePending(ceremonyIds: Collection<UUID>) {
        if (ceremonyIds.isEmpty()) return
        val params = mapOf("ids" to ceremonyIds)
        jdbc.update(
            "UPDATE public.oauth_attempts SET state = 'REFUSED', consumed_at = pg_catalog.clock_timestamp(), " +
                "revision = revision + 1 WHERE ceremony_id IN (:ids) AND state = 'PENDING'",
            params,
        )
        jdbc.update(
            "UPDATE public.oauth_codes SET state = 'CLOSED', consumed_at = pg_catalog.clock_timestamp() " +
                "WHERE ceremony_id IN (:ids) AND state = 'ISSUED'",
            params,
        )
    }

    /** Whether an open family or a live originating authority still derives from sign-in [id]. */
    fun hasLineage(id: UUID): Boolean = exists("SELECT CAST(:id AS uuid)", mapOf("id" to id))

    /** The same question for every sign-in of [memberId] opened before its factor moved to [newEpoch], closed or not. */
    fun hasLineageBefore(
        memberId: UUID,
        newEpoch: Int,
    ): Boolean =
        exists(
            "SELECT c.id FROM public.oauth_system_ceremonies c WHERE c.member_id = :member AND ${beforeEpoch("c")}",
            mapOf("member" to memberId, "epoch" to newEpoch),
        )

    private fun exists(
        ceremonies: String,
        params: Map<String, Any>,
    ): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS (SELECT 1 FROM public.oauth_families f
                            WHERE f.ceremony_id IN ($ceremonies)
                              AND (f.state = 'OPEN' OR ${unsettled("f.kind", "f.id")}))
                OR EXISTS (SELECT 1 FROM public.oauth_system_origin_authorities a
                            WHERE a.ceremony_id IN ($ceremonies)
                              AND (a.state = 'LIVE' OR ${unsettled("'origin_authority'", "a.id")}))
            """.trimIndent(),
            params,
            Boolean::class.java,
        ) == true

    /** A closed row whose admitted writes an earlier receipt still waits for: a later receipt waits for them as well. */
    private fun unsettled(
        kind: String,
        id: String,
    ): String =
        "EXISTS (SELECT 1 FROM public.oauth_revocation_targets t " +
            "WHERE t.target_kind = $kind AND t.target_id = $id::text AND t.settled_at IS NULL)"

    private fun query(
        sql: String,
        id: UUID,
    ): SystemCeremony? = jdbc.query(sql, mapOf("id" to id), MAPPER).singleOrNull()

    private companion object {
        const val SELECT =
            "SELECT id, member_id, factor_epoch, revocation_epoch, state, expires_at, close_cause, receipt_id, revision " +
                "FROM public.oauth_system_ceremonies"

        /**
         * A sign-in of [table] opened before the member's factor moved to `:epoch`, of either kind. Each column is compared on
         * its own: neither epoch is read as the other.
         */
        fun beforeEpoch(table: String): String = "($table.factor_epoch < :epoch OR $table.revocation_epoch < :epoch)"

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                SystemCeremony(
                    id = rs.getObject("id", UUID::class.java),
                    memberId = rs.getObject("member_id", UUID::class.java),
                    factorEpoch = SignInAccount.factorEpoch(rs),
                    revocationEpoch = SignInAccount.revocationEpoch(rs),
                    live = rs.getString("state") == "LIVE",
                    expiresAt = rs.getObject("expires_at", OffsetDateTime::class.java).toInstant(),
                    closeCause = rs.getString("close_cause"),
                    receiptId = rs.getObject("receipt_id", UUID::class.java),
                    revision = rs.getLong("revision"),
                )
            }
    }
}
