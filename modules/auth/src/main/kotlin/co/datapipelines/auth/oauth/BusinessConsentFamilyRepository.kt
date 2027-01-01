package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** What the family of one confirmation is fixed to; none of it ever changes. */
data class BusinessConsentPins(
    val authorizationId: UUID,
    val authorizationRevision: Long,
    val principalId: UUID,
    val sid: UUID,
    /** The application the person confirmed it in. */
    val clientId: UUID,
    val delegationClientId: UUID,
    val delegationKeyId: UUID,
    val operationGrantId: UUID,
)

/** One confirmation's family. [live] is open and not expired on the primary's clock. */
data class BusinessConsentFamily(
    val id: UUID,
    val pins: BusinessConsentPins,
    /** Zero before the first pickup. */
    val generation: Long,
    val subjectTokenId: UUID?,
    val live: Boolean,
    val expiresAt: Instant,
)

/**
 * The dedicated families of people's confirmations on the Business side (#1239 §A.2, V7). #1296 opens one in the
 * transaction that records the confirmation; every pickup replaces its generation, and nothing moves the family's own end.
 */
class BusinessConsentFamilyRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** False when the confirmation has a family already or would end at once; nothing changes then. */
    fun open(
        id: UUID,
        pins: BusinessConsentPins,
        expiresAt: Instant,
    ): Boolean =
        jdbc.update(
            "INSERT INTO business_auth.oauth_families (id, kind, client_id, subject_principal_id, session_id, authorization_id, " +
                "authorization_revision, delegation_client_id, delegation_key_id, operation_grant_id, created_at, expires_at) " +
                "SELECT :id, 'consent', :client, :subject, :sid, :authorization, :revision, :backend, :key, :operation, " +
                "pg_catalog.clock_timestamp(), :expiresAt WHERE CAST(:expiresAt AS timestamptz) > pg_catalog.clock_timestamp() " +
                "ON CONFLICT (authorization_id) DO NOTHING",
            MapSqlParameterSource()
                .addValue("id", id)
                .addValue("client", pins.clientId)
                .addValue("subject", pins.principalId)
                .addValue("sid", pins.sid)
                .addValue("authorization", pins.authorizationId)
                .addValue("revision", pins.authorizationRevision)
                .addValue("backend", pins.delegationClientId)
                .addValue("key", pins.delegationKeyId)
                .addValue("operation", pins.operationGrantId)
                .addValue("expiresAt", Timestamp.from(expiresAt)),
        ) == 1

    fun find(authorizationId: UUID): BusinessConsentFamily? = query(authorizationId, "")

    /** The family held exclusively: pickup, exchange and withdrawal of one confirmation happen one after another. */
    fun findForUpdate(authorizationId: UUID): BusinessConsentFamily? = query(authorizationId, " FOR UPDATE")

    private fun query(
        authorizationId: UUID,
        lock: String,
    ): BusinessConsentFamily? =
        jdbc
            .query(
                "SELECT id, client_id, subject_principal_id, session_id, authorization_id, authorization_revision, " +
                    "delegation_client_id, delegation_key_id, operation_grant_id, generation, subject_token_id, expires_at, " +
                    "(state = 'OPEN' AND expires_at > pg_catalog.clock_timestamp()) AS live " +
                    "FROM business_auth.oauth_families WHERE authorization_id = :id AND kind = 'consent'$lock",
                mapOf("id" to authorizationId),
            ) { rs, _ ->
                BusinessConsentFamily(
                    id = rs.getObject("id", UUID::class.java),
                    pins =
                        BusinessConsentPins(
                            authorizationId = rs.getObject("authorization_id", UUID::class.java),
                            authorizationRevision = rs.getLong("authorization_revision"),
                            principalId = rs.getObject("subject_principal_id", UUID::class.java),
                            sid = rs.getObject("session_id", UUID::class.java),
                            clientId = rs.getObject("client_id", UUID::class.java),
                            delegationClientId = rs.getObject("delegation_client_id", UUID::class.java),
                            delegationKeyId = rs.getObject("delegation_key_id", UUID::class.java),
                            operationGrantId = rs.getObject("operation_grant_id", UUID::class.java),
                        ),
                    generation = rs.getLong("generation"),
                    subjectTokenId = rs.getObject("subject_token_id", UUID::class.java),
                    live = rs.getBoolean("live"),
                    expiresAt = rs.getObject("expires_at", OffsetDateTime::class.java).toInstant(),
                )
            }.singleOrNull()

    /** Replaces generation [from] by the next one, whose only subject token is [subjectTokenId]. */
    fun advance(
        id: UUID,
        from: Long,
        subjectTokenId: UUID,
    ): Boolean =
        jdbc.update(
            "UPDATE business_auth.oauth_families SET generation = generation + 1, subject_token_id = :token " +
                "WHERE id = :id AND kind = 'consent' AND state = 'OPEN' AND generation = :from",
            mapOf("id" to id, "from" to from, "token" to subjectTokenId),
        ) == 1
}
