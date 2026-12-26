package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID

/** An authorization code to store; the code itself never reaches the database. */
class NewSystemCode(
    val id: UUID,
    val codeDigest: ByteArray,
    val attempt: SystemAttempt,
    val signIn: SignInPin,
    val workspaceId: UUID,
    val admissionId: UUID,
    val pinsJson: String,
    val createdAt: Instant,
    val expiresAt: Instant,
    /** The confirmation's family, exactly for the code of a pickup attempt. */
    val consentFamilyId: UUID? = null,
) {
    init {
        require((attempt.purpose == OauthPurpose.SYSTEM_DELEGATION_PICKUP) == (consentFamilyId != null)) {
            "Only a pickup code belongs to a confirmation"
        }
    }

    override fun toString(): String = "NewSystemCode(id=$id, client=${attempt.clientId})"
}

/** `oauth_codes.state`. */
enum class OauthCodeState { ISSUED, CONSUMED, CLOSED }

/** One stored code. [current] compares the expiry on the primary's clock. */
@Suppress("LongParameterList") // one stored row, read whole
class SystemCode(
    val id: UUID,
    val purpose: OauthPurpose,
    val clientId: UUID,
    val clientIncarnation: Long,
    val resource: String,
    val redirectUri: String,
    val codeChallenge: String,
    val providerId: UUID,
    val entryId: UUID,
    val signIn: SignInPin,
    val workspaceId: UUID,
    val admissionId: UUID,
    val pinsJson: String,
    val authorizationEpoch: Long,
    val state: OauthCodeState,
    val mintedFamilyId: UUID?,
    val consentFamilyId: UUID?,
    val current: Boolean,
) {
    override fun toString(): String = "SystemCode(id=$id, client=$clientId, state=$state)"
}

/** The single-use System authorization codes on primary (#1239 §A.2, V81), found only by the digest of the presented code. */
class SystemCodeRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** The code keeps the purpose of its attempt. */
    fun insert(code: NewSystemCode) {
        val attempt = code.attempt
        jdbc.update(
            """
            INSERT INTO public.oauth_codes (
                id, code_digest, purpose, attempt_id, client_id, client_incarnation, resource, redirect_uri, code_challenge,
                provider_id, entry_id, member_id, ceremony_id, factor_epoch, workspace_id, admission_id, pins_json,
                family_id, authorization_epoch, created_at, expires_at)
            VALUES (
                :id, :digest, :purpose, :attempt, :client, :incarnation, :resource, :redirect, :challenge,
                :provider, :entry, :member, :ceremony, :epoch, :workspace, :admission, CAST(:pins AS jsonb),
                :family, :authorizationEpoch, :createdAt, :expiresAt)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", code.id)
                .addValue("digest", code.codeDigest)
                .addValue("purpose", attempt.purpose.wire)
                .addValue("family", code.consentFamilyId, Types.OTHER)
                .addValue("attempt", attempt.id)
                .addValue("client", attempt.clientId)
                .addValue("incarnation", attempt.clientIncarnation)
                .addValue("resource", attempt.resource)
                .addValue("redirect", attempt.redirectUri)
                .addValue("challenge", attempt.codeChallenge)
                .addValue("provider", attempt.providerId)
                .addValue("entry", attempt.entryId)
                .addValue("member", code.signIn.memberId)
                .addValue("ceremony", code.signIn.ceremonyId)
                .addValue("epoch", code.signIn.factorEpoch)
                .addValue("workspace", code.workspaceId)
                .addValue("admission", code.admissionId)
                .addValue("pins", code.pinsJson)
                .addValue("authorizationEpoch", attempt.authorizationEpoch)
                .addValue("createdAt", Timestamp.from(code.createdAt))
                .addValue("expiresAt", Timestamp.from(code.expiresAt)),
        )
    }

    fun findByDigest(codeDigest: ByteArray): SystemCode? = query("code_digest = :key", "", codeDigest)

    fun find(id: UUID): SystemCode? = query("id = :key", "", id)

    fun findForUpdate(id: UUID): SystemCode? = query("id = :key", " FOR UPDATE", id)

    /** Spends an ordinary code on the family it minted; the loser of a race sees false and mints nothing. */
    fun consume(
        id: UUID,
        mintedFamilyId: UUID,
    ): Boolean = consume(id, OauthPurpose.ORDINARY, mintedFamilyId)

    /** Spends a pickup code; it mints no family, since the confirmation already has its own. */
    fun consumePickup(id: UUID): Boolean = consume(id, OauthPurpose.SYSTEM_DELEGATION_PICKUP, null)

    private fun consume(
        id: UUID,
        purpose: OauthPurpose,
        mintedFamilyId: UUID?,
    ): Boolean =
        jdbc.update(
            "UPDATE public.oauth_codes SET state = 'CONSUMED', minted_family_id = :family, revision = revision + 1, " +
                "consumed_at = pg_catalog.clock_timestamp() WHERE id = :id AND purpose = :purpose AND state = 'ISSUED' " +
                "AND expires_at > pg_catalog.clock_timestamp()",
            MapSqlParameterSource()
                .addValue("id", id)
                .addValue("purpose", purpose.wire)
                .addValue("family", mintedFamilyId, Types.OTHER),
        ) == 1

    private fun query(
        predicate: String,
        lock: String,
        key: Any,
    ): SystemCode? = jdbc.query("SELECT $COLUMNS FROM public.oauth_codes WHERE $predicate$lock", mapOf("key" to key), MAPPER).singleOrNull()

    private companion object {
        const val COLUMNS =
            "id, purpose, client_id, client_incarnation, resource, redirect_uri, code_challenge, provider_id, entry_id, member_id, " +
                "ceremony_id, factor_epoch, workspace_id, admission_id, pins_json::text AS pins, authorization_epoch, state, " +
                "minted_family_id, family_id, (expires_at > pg_catalog.clock_timestamp()) AS current"

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                SystemCode(
                    id = rs.getObject("id", UUID::class.java),
                    purpose = OauthPurpose.fromWire(rs.getString("purpose")),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    clientIncarnation = rs.getLong("client_incarnation"),
                    resource = rs.getString("resource"),
                    redirectUri = rs.getString("redirect_uri"),
                    codeChallenge = rs.getString("code_challenge"),
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    entryId = rs.getObject("entry_id", UUID::class.java),
                    signIn =
                        SignInPin(
                            memberId = rs.getObject("member_id", UUID::class.java),
                            ceremonyId = rs.getObject("ceremony_id", UUID::class.java),
                            factorEpoch = rs.getInt("factor_epoch"),
                        ),
                    workspaceId = rs.getObject("workspace_id", UUID::class.java),
                    admissionId = rs.getObject("admission_id", UUID::class.java),
                    pinsJson = rs.getString("pins"),
                    authorizationEpoch = rs.getLong("authorization_epoch"),
                    state = OauthCodeState.valueOf(rs.getString("state")),
                    mintedFamilyId = rs.getObject("minted_family_id", UUID::class.java),
                    consentFamilyId = rs.getObject("family_id", UUID::class.java),
                    current = rs.getBoolean("current"),
                )
            }
    }
}
