package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID

/** Whom a verified sign-in is for. */
sealed interface BusinessCodeHolder {
    /** The person behind one active link, which stays this exact link for everything that follows. */
    data class Linked(
        val principalId: UUID,
        val identityLinkId: UUID,
        val identityLinkRevision: Long,
    ) : BusinessCodeHolder

    /** A verified identity nobody linked yet; only its sealed evidence exists and only onboarding may use it. */
    data class Unbound(
        val evidenceProofId: UUID,
    ) : BusinessCodeHolder
}

/** A Business authorization code to store; the code itself never reaches the database. */
class NewBusinessCode(
    val id: UUID,
    val codeDigest: ByteArray,
    val attempt: BusinessAttempt,
    val holder: BusinessCodeHolder,
    val pinsJson: String,
    val createdAt: Instant,
    val expiresAt: Instant,
) {
    override fun toString(): String = "NewBusinessCode(id=$id, client=${attempt.request.clientId})"
}

/** One stored code. [current] compares the expiry on the primary's clock. */
@Suppress("LongParameterList") // one row, column by column; not a data class because of its byte arrays
class BusinessCode(
    val id: UUID,
    val attemptId: UUID?,
    val browserDigest: ByteArray,
    val request: BusinessRequestPin,
    val holder: BusinessCodeHolder,
    val pinsJson: String,
    val epochs: BusinessEpochPin,
    val state: OauthCodeState,
    val mintedFamilyId: UUID?,
    val current: Boolean,
) {
    override fun toString(): String = "BusinessCode(id=$id, client=${request.clientId}, state=$state)"
}

/** The single-use Business authorization codes on primary (#1239 §A.2, Business V7), found by the digest of the code. */
class BusinessCodeRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun insert(code: NewBusinessCode) {
        val attempt = code.attempt
        val linked = code.holder as? BusinessCodeHolder.Linked
        val unbound = code.holder as? BusinessCodeHolder.Unbound
        jdbc.update(
            """
            INSERT INTO business_auth.oauth_codes (
                id, code_digest, attempt_id, browser_digest, client_id, client_revision, resource, redirect_uri, origin,
                code_challenge, provider_id, provider_revision, provider_binding_id, provider_binding_revision, entry_id,
                entry_revision, principal_id, identity_link_id, identity_link_revision, evidence_proof_id, pins_json,
                authorization_epoch, restore_epoch, created_at, expires_at)
            VALUES (
                :id, :digest, :attempt, :browser, :client, :clientRevision, :resource, :redirect, :origin,
                :challenge, :provider, :providerRevision, :binding, :bindingRevision, :entry,
                :entryRevision, :principal, :link, :linkRevision, :evidence, CAST(:pins AS jsonb),
                :authorizationEpoch, :restoreEpoch, :createdAt, :expiresAt)
            """.trimIndent(),
            attempt.request
                .parameters()
                .addValue("id", code.id)
                .addValue("digest", code.codeDigest)
                .addValue("attempt", attempt.id)
                .addValue("browser", attempt.browserDigest)
                .addValue("principal", linked?.principalId, Types.OTHER)
                .addValue("link", linked?.identityLinkId, Types.OTHER)
                .addValue("linkRevision", linked?.identityLinkRevision, Types.BIGINT)
                .addValue("evidence", unbound?.evidenceProofId, Types.OTHER)
                .addValue("pins", code.pinsJson)
                .addValue("authorizationEpoch", attempt.epochs.authorization)
                .addValue("restoreEpoch", attempt.epochs.restore)
                .addValue("createdAt", Timestamp.from(code.createdAt))
                .addValue("expiresAt", Timestamp.from(code.expiresAt)),
        )
    }

    fun findByDigest(codeDigest: ByteArray): BusinessCode? = query("code_digest = :key", "", codeDigest)

    fun find(id: UUID): BusinessCode? = query("id = :key", "", id)

    fun findForUpdate(id: UUID): BusinessCode? = query("id = :key", " FOR UPDATE", id)

    /** Spends the code on the family it minted; the loser of a race sees false and mints nothing. */
    fun consume(
        id: UUID,
        mintedFamilyId: UUID,
    ): Boolean =
        jdbc.update(
            "UPDATE business_auth.oauth_codes SET state = 'CONSUMED', minted_family_id = :family, revision = revision + 1, " +
                "consumed_at = pg_catalog.clock_timestamp() WHERE id = :id AND state = 'ISSUED' " +
                "AND expires_at > pg_catalog.clock_timestamp()",
            mapOf("id" to id, "family" to mintedFamilyId),
        ) == 1

    private fun query(
        predicate: String,
        lock: String,
        key: Any,
    ): BusinessCode? =
        jdbc.query("SELECT $COLUMNS FROM business_auth.oauth_codes WHERE $predicate$lock", mapOf("key" to key), MAPPER).singleOrNull()

    private companion object {
        const val COLUMNS =
            "id, attempt_id, browser_digest, $REQUEST_COLUMNS, principal_id, identity_link_id, identity_link_revision, " +
                "evidence_proof_id, pins_json::text AS pins, authorization_epoch, restore_epoch, state, minted_family_id, " +
                "(expires_at > pg_catalog.clock_timestamp()) AS current"

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessCode(
                    id = rs.getObject("id", UUID::class.java),
                    attemptId = rs.getObject("attempt_id", UUID::class.java),
                    browserDigest = rs.getBytes("browser_digest"),
                    request = rs.requestPin(),
                    holder =
                        rs.getObject("principal_id", UUID::class.java)?.let {
                            BusinessCodeHolder.Linked(
                                it,
                                rs.getObject("identity_link_id", UUID::class.java),
                                rs.getLong("identity_link_revision"),
                            )
                        } ?: BusinessCodeHolder.Unbound(rs.getObject("evidence_proof_id", UUID::class.java)),
                    pinsJson = rs.getString("pins"),
                    epochs = BusinessEpochPin(rs.getLong("authorization_epoch"), rs.getLong("restore_epoch")),
                    state = OauthCodeState.valueOf(rs.getString("state")),
                    mintedFamilyId = rs.getObject("minted_family_id", UUID::class.java),
                    current = rs.getBoolean("current"),
                )
            }
    }
}
