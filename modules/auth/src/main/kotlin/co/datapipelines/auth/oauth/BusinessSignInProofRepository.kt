package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID

/** Everything a sealed sign-in proof is bound to. [purpose] is its wire name and decides which references are present. */
data class SignInProofRow(
    val id: UUID,
    val purpose: String,
    val clientId: UUID,
    val origin: String,
    val providerId: UUID,
    val providerRevision: Long,
    val attemptId: UUID,
    val principalId: UUID?,
    val identityLinkId: UUID?,
    val intentId: UUID?,
    val sessionId: UUID?,
    val sessionRevision: Long?,
    val transitionId: UUID?,
    val epochs: BusinessEpochPin,
    val createdAt: Instant,
    val expiresAt: Instant,
)

/** The opaque and sealed parts of a proof; neither is ever printed. */
class SignInProofSecrets(
    val proofDigest: ByteArray,
    val browserDigest: ByteArray,
    val evidenceSealed: ByteArray,
    val encryptionKeyVersion: Int,
)

/** A stored proof; [usable] is on the primary's clock. */
class StoredSignInProof(
    val row: SignInProofRow,
    val browserDigest: ByteArray,
    /** Null as soon as the proof was used, closed or found expired; only an issued proof holds it. */
    val evidenceSealed: ByteArray?,
    val usable: Boolean,
) {
    override fun toString(): String = "StoredSignInProof(id=${row.id}, purpose=${row.purpose}, usable=$usable)"
}

/** The sealed Business sign-in proofs on primary (#1239 §A.2, Business V7), found by digest or by the session they opened. */
class BusinessSignInProofRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** False when the link sign-in or its intent already gave a proof; nothing is written then. */
    fun insert(
        row: SignInProofRow,
        secrets: SignInProofSecrets,
    ): Boolean =
        jdbc.update(
            """
            INSERT INTO business_auth.oauth_sign_in_proofs (
                id, purpose, proof_digest, client_id, origin, browser_digest, provider_id, provider_revision, attempt_id,
                principal_id, identity_link_id, intent_id, session_id, session_revision, transition_id, evidence_sealed,
                encryption_key_version, authorization_epoch, restore_epoch, created_at, expires_at)
            VALUES (
                :id, :purpose, :digest, :client, :origin, :browser, :provider, :providerRevision, :attempt,
                :principal, :link, :intent, :sid, :sessionRevision, :transition, :evidence,
                :keyVersion, :authorizationEpoch, :restoreEpoch, :createdAt, :expiresAt)
            ON CONFLICT DO NOTHING
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", row.id)
                .addValue("purpose", row.purpose)
                .addValue("digest", secrets.proofDigest)
                .addValue("client", row.clientId)
                .addValue("origin", row.origin)
                .addValue("browser", secrets.browserDigest)
                .addValue("provider", row.providerId)
                .addValue("providerRevision", row.providerRevision)
                .addValue("attempt", row.attemptId)
                .addValue("principal", row.principalId, Types.OTHER)
                .addValue("link", row.identityLinkId, Types.OTHER)
                .addValue("intent", row.intentId, Types.OTHER)
                .addValue("sid", row.sessionId, Types.OTHER)
                .addValue("sessionRevision", row.sessionRevision, Types.BIGINT)
                .addValue("transition", row.transitionId, Types.OTHER)
                .addValue("evidence", secrets.evidenceSealed)
                .addValue("keyVersion", secrets.encryptionKeyVersion)
                .addValue("authorizationEpoch", row.epochs.authorization)
                .addValue("restoreEpoch", row.epochs.restore)
                .addValue("createdAt", Timestamp.from(row.createdAt))
                .addValue("expiresAt", Timestamp.from(row.expiresAt)),
        ) == 1

    /** Whether this link sign-in, or the intent it was for, already gave its one proof. */
    fun hasLinkProof(
        attemptId: UUID,
        intentId: UUID,
    ): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM business_auth.oauth_sign_in_proofs " +
                "WHERE (attempt_id = :attempt AND purpose = 'identity_link') OR intent_id = :intent)",
            mapOf("attempt" to attemptId, "intent" to intentId),
            Boolean::class.java,
        ) == true

    fun findByDigest(digest: ByteArray): StoredSignInProof? = query("proof_digest = :key", digest)

    fun find(id: UUID): StoredSignInProof? = query("id = :key", id)

    /**
     * Spends an onboarding or link proof once and never after its expiry, and erases what it held. A status proof is only
     * ever read.
     */
    fun consume(id: UUID): Boolean =
        jdbc.update(
            "UPDATE business_auth.oauth_sign_in_proofs SET state = 'CONSUMED', consumed_at = pg_catalog.clock_timestamp(), " +
                "evidence_sealed = NULL WHERE id = :id AND purpose <> 'transition_status' AND $USABLE",
            mapOf("id" to id),
        ) == 1

    private fun query(
        predicate: String,
        key: Any,
    ): StoredSignInProof? =
        jdbc.query("SELECT $COLUMNS FROM business_auth.oauth_sign_in_proofs WHERE $predicate", mapOf("key" to key), MAPPER).singleOrNull()

    private companion object {
        const val USABLE = "state = 'ISSUED' AND expires_at > pg_catalog.clock_timestamp()"
        const val COLUMNS =
            "id, purpose, client_id, origin, browser_digest, provider_id, provider_revision, attempt_id, principal_id, " +
                "identity_link_id, intent_id, session_id, session_revision, transition_id, evidence_sealed, authorization_epoch, " +
                "restore_epoch, created_at, expires_at, ($USABLE) AS usable"

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                StoredSignInProof(
                    row =
                        SignInProofRow(
                            id = rs.getObject("id", UUID::class.java),
                            purpose = rs.getString("purpose"),
                            clientId = rs.getObject("client_id", UUID::class.java),
                            origin = rs.getString("origin"),
                            providerId = rs.getObject("provider_id", UUID::class.java),
                            providerRevision = rs.getLong("provider_revision"),
                            attemptId = rs.getObject("attempt_id", UUID::class.java),
                            principalId = rs.getObject("principal_id", UUID::class.java),
                            identityLinkId = rs.getObject("identity_link_id", UUID::class.java),
                            intentId = rs.getObject("intent_id", UUID::class.java),
                            sessionId = rs.getObject("session_id", UUID::class.java),
                            sessionRevision = rs.getObject("session_revision")?.let { (it as Number).toLong() },
                            transitionId = rs.getObject("transition_id", UUID::class.java),
                            epochs = BusinessEpochPin(rs.getLong("authorization_epoch"), rs.getLong("restore_epoch")),
                            createdAt = rs.getTimestamp("created_at").toInstant(),
                            expiresAt = rs.getTimestamp("expires_at").toInstant(),
                        ),
                    browserDigest = rs.getBytes("browser_digest"),
                    evidenceSealed = rs.getBytes("evidence_sealed"),
                    usable = rs.getBoolean("usable"),
                )
            }
    }
}
