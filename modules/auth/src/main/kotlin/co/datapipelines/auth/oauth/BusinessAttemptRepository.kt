package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** The approved entry of one Business sign-in with the provider and binding it goes through, each at its pinned revision. */
data class BusinessEntryPin(
    val entryId: UUID,
    val entryRevision: Long,
    val providerId: UUID,
    val providerRevision: Long,
    val bindingId: UUID,
    val bindingRevision: Long,
)

/** What a client asked for, as verified against its registration; an attempt and its code carry it unchanged. */
data class BusinessRequestPin(
    val clientId: UUID,
    val clientRevision: Long,
    val resource: String,
    val redirectUri: String,
    /** The registered origin of a browser client; null for a native one. */
    val origin: String?,
    val codeChallenge: String,
    val entry: BusinessEntryPin,
)

/** A verified Business request that leaves for its upstream provider. [toString] keeps the sealed parts out of logs. */
@Suppress("LongParameterList") // one row, column by column; not a data class because of its byte arrays
class NewBusinessAttempt(
    val id: UUID,
    /** Digest of the locator only this browser holds. */
    val browserDigest: ByteArray,
    /** Digest of the state sent upstream. */
    val upstreamStateDigest: ByteArray,
    val request: BusinessRequestPin,
    /** The client's own state, sealed; it returns to the client only. */
    val stateSealed: ByteArray,
    /** The nonce and verifier of the upstream transaction, sealed. */
    val upstreamSealed: ByteArray,
    val encryptionKeyVersion: Int,
    val pinsJson: String,
    val epochs: BusinessEpochPin,
    val createdAt: Instant,
    val expiresAt: Instant,
) {
    override fun toString(): String = "NewBusinessAttempt(id=$id, client=${request.clientId})"
}

/** The epochs a Business flow began under. */
data class BusinessEpochPin(
    val authorization: Long,
    val restore: Long,
)

/** One stored attempt. [pending] already compares the expiry on the primary's clock. */
@Suppress("LongParameterList") // one row, column by column; not a data class because of its byte arrays
class BusinessAttempt(
    val id: UUID,
    val browserDigest: ByteArray,
    val request: BusinessRequestPin,
    val stateSealed: ByteArray,
    val upstreamSealed: ByteArray,
    val pinsJson: String,
    val epochs: BusinessEpochPin,
    val state: String,
    val pending: Boolean,
    val consumedAt: Instant?,
    val expiresAt: Instant,
) {
    override fun toString(): String = "BusinessAttempt(id=$id, client=${request.clientId}, state=$state)"
}

/**
 * The Business authorization attempts on primary (#1239 §A.2, Business V7). The provider's answer finds its attempt by the
 * upstream state, and counts only in the browser that holds the attempt's locator.
 */
class BusinessAttemptRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun insert(attempt: NewBusinessAttempt) {
        jdbc.update(
            """
            INSERT INTO business_auth.oauth_attempts (
                id, browser_digest, upstream_state_digest, client_id, client_revision, resource, redirect_uri, origin,
                state_sealed, upstream_sealed, encryption_key_version, code_challenge, provider_id, provider_revision,
                provider_binding_id, provider_binding_revision, entry_id, entry_revision, pins_json, authorization_epoch,
                restore_epoch, created_at, expires_at)
            VALUES (
                :id, :browser, :upstream, :client, :clientRevision, :resource, :redirect, :origin,
                :stateSealed, :upstreamSealed, :keyVersion, :challenge, :provider, :providerRevision,
                :binding, :bindingRevision, :entry, :entryRevision, CAST(:pins AS jsonb), :authorizationEpoch,
                :restoreEpoch, :createdAt, :expiresAt)
            """.trimIndent(),
            attempt.request
                .parameters()
                .addValue("id", attempt.id)
                .addValue("browser", attempt.browserDigest)
                .addValue("upstream", attempt.upstreamStateDigest)
                .addValue("stateSealed", attempt.stateSealed)
                .addValue("upstreamSealed", attempt.upstreamSealed)
                .addValue("keyVersion", attempt.encryptionKeyVersion)
                .addValue("pins", attempt.pinsJson)
                .addValue("authorizationEpoch", attempt.epochs.authorization)
                .addValue("restoreEpoch", attempt.epochs.restore)
                .addValue("createdAt", Timestamp.from(attempt.createdAt))
                .addValue("expiresAt", Timestamp.from(attempt.expiresAt)),
        )
    }

    fun findByUpstreamState(digest: ByteArray): BusinessAttempt? = query("upstream_state_digest = :key", digest)

    fun find(id: UUID): BusinessAttempt? = query("id = :key", id)

    /** Spends the attempt once and never after its expiry; the loser of a race sees false. */
    fun settle(
        id: UUID,
        consumed: Boolean,
    ): Boolean =
        jdbc.update(
            "UPDATE business_auth.oauth_attempts SET state = :state, consumed_at = pg_catalog.clock_timestamp(), " +
                "revision = revision + 1 WHERE id = :id AND $PENDING",
            mapOf("id" to id, "state" to if (consumed) "CONSUMED" else "REFUSED"),
        ) == 1

    private fun query(
        predicate: String,
        key: Any,
    ): BusinessAttempt? =
        jdbc.query("SELECT $COLUMNS FROM business_auth.oauth_attempts WHERE $predicate", mapOf("key" to key), MAPPER).singleOrNull()

    private companion object {
        const val PENDING = "state = 'PENDING' AND expires_at > pg_catalog.clock_timestamp()"
        const val COLUMNS =
            "id, browser_digest, $REQUEST_COLUMNS, state_sealed, upstream_sealed, pins_json::text AS pins, authorization_epoch, " +
                "restore_epoch, state, consumed_at, expires_at, ($PENDING) AS pending"

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessAttempt(
                    id = rs.getObject("id", UUID::class.java),
                    browserDigest = rs.getBytes("browser_digest"),
                    request = rs.requestPin(),
                    stateSealed = rs.getBytes("state_sealed"),
                    upstreamSealed = rs.getBytes("upstream_sealed"),
                    pinsJson = rs.getString("pins"),
                    epochs = BusinessEpochPin(rs.getLong("authorization_epoch"), rs.getLong("restore_epoch")),
                    state = rs.getString("state"),
                    pending = rs.getBoolean("pending"),
                    consumedAt = rs.getTimestamp("consumed_at")?.toInstant(),
                    expiresAt = rs.getTimestamp("expires_at").toInstant(),
                )
            }
    }
}

internal const val REQUEST_COLUMNS =
    "client_id, client_revision, resource, redirect_uri, origin, code_challenge, provider_id, provider_revision, " +
        "provider_binding_id, provider_binding_revision, entry_id, entry_revision"

internal fun BusinessRequestPin.parameters(): MapSqlParameterSource =
    MapSqlParameterSource()
        .addValue("client", clientId)
        .addValue("clientRevision", clientRevision)
        .addValue("resource", resource)
        .addValue("redirect", redirectUri)
        .addValue("origin", origin)
        .addValue("challenge", codeChallenge)
        .addValue("provider", entry.providerId)
        .addValue("providerRevision", entry.providerRevision)
        .addValue("binding", entry.bindingId)
        .addValue("bindingRevision", entry.bindingRevision)
        .addValue("entry", entry.entryId)
        .addValue("entryRevision", entry.entryRevision)

internal fun ResultSet.requestPin() =
    BusinessRequestPin(
        clientId = getObject("client_id", UUID::class.java),
        clientRevision = getLong("client_revision"),
        resource = getString("resource"),
        redirectUri = getString("redirect_uri"),
        origin = getString("origin"),
        codeChallenge = getString("code_challenge"),
        entry =
            BusinessEntryPin(
                entryId = getObject("entry_id", UUID::class.java),
                entryRevision = getLong("entry_revision"),
                providerId = getObject("provider_id", UUID::class.java),
                providerRevision = getLong("provider_revision"),
                bindingId = getObject("provider_binding_id", UUID::class.java),
                bindingRevision = getLong("provider_binding_revision"),
            ),
    )
