package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** One registered delegation backend. It has no service identity, no return and no sign-in of its own. */
data class BusinessDelegationClientRow(
    val id: UUID,
    /** The one resource it may ask tokens for. */
    val audience: String,
    val ownerPrincipalId: UUID,
    val ownerEpoch: Long,
    /** Active, with an owner who is an active person. */
    val live: Boolean,
    val revision: Long,
)

/** One operation a backend is approved for, at the exact scope of the approval. */
data class BusinessDelegationOperationRow(
    val id: UUID,
    val delegationClientId: UUID,
    val audience: String,
    val operationId: String,
    val version: Int,
    val channel: String,
    val action: String,
    val resourceId: String,
    /** Null for Business scope. */
    val tenantId: UUID?,
    val revision: Long,
    /** Active and inside its validity on the primary's clock. */
    val live: Boolean,
    val validUntil: Instant?,
)

/** A backend's key by its row, as a confirmation pins it. */
data class BusinessDelegationKeyRow(
    val kid: String,
    val revision: Long,
    val usable: Boolean,
    val validUntil: Instant,
)

/** The delegation backends of the Business side on primary (#1239 §A.2, V7); #1296 owns every write to them. */
class BusinessDelegationRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun findClient(id: UUID): BusinessDelegationClientRow? = client(id, "")

    /** The same backend held in share mode, so its end commits before or after the caller. */
    fun findClientForShare(id: UUID): BusinessDelegationClientRow? = client(id, " FOR SHARE OF p, d")

    private fun client(
        id: UUID,
        lock: String,
    ): BusinessDelegationClientRow? =
        jdbc
            .query(
                "SELECT d.id, d.audience, d.owner_principal_id, d.owner_epoch, d.revision, " +
                    "(d.state = 'ACTIVE' AND p.status = 'ACTIVE' AND p.kind = 'human') AS live " +
                    "FROM business_auth.oauth_delegation_clients d JOIN business_auth.principals p ON p.id = d.owner_principal_id " +
                    "WHERE d.id = :id$lock",
                mapOf("id" to id),
            ) { rs, _ ->
                BusinessDelegationClientRow(
                    id = rs.getObject("id", UUID::class.java),
                    audience = rs.getString("audience"),
                    ownerPrincipalId = rs.getObject("owner_principal_id", UUID::class.java),
                    ownerEpoch = rs.getLong("owner_epoch"),
                    live = rs.getBoolean("live"),
                    revision = rs.getLong("revision"),
                )
            }.singleOrNull()

    /** The exact key [kid] of the backend [clientId]; the key of a service is never one. */
    fun findKey(
        clientId: UUID,
        kid: String,
    ): ClientKeyRow? =
        jdbc
            .query(
                "SELECT kid, public_jwk_json::text AS jwk, revision, $USABLE AS usable FROM business_auth.oauth_delegation_keys " +
                    "WHERE client_id = :client AND kid = :kid",
                mapOf("client" to clientId, "kid" to kid),
            ) { rs, _ -> ClientKeyRow(rs.getString("kid"), rs.getString("jwk"), rs.getLong("revision"), rs.getBoolean("usable")) }
            .singleOrNull()

    fun findKeyForShare(
        clientId: UUID,
        keyId: UUID,
    ): BusinessDelegationKeyRow? =
        jdbc
            .query(
                "SELECT kid, revision, valid_until, $USABLE AS usable FROM business_auth.oauth_delegation_keys " +
                    "WHERE client_id = :client AND id = :id FOR SHARE",
                mapOf("client" to clientId, "id" to keyId),
            ) { rs, _ ->
                BusinessDelegationKeyRow(
                    kid = rs.getString("kid"),
                    revision = rs.getLong("revision"),
                    usable = rs.getBoolean("usable"),
                    validUntil = rs.getObject("valid_until", OffsetDateTime::class.java).toInstant(),
                )
            }.singleOrNull()

    fun findOperationForShare(id: UUID): BusinessDelegationOperationRow? =
        jdbc
            .query(
                "SELECT id, client_id, audience, operation_id, operation_version, channel, action, resource_id, tenant_id, revision, " +
                    "valid_until, (state = 'ACTIVE' AND valid_from <= pg_catalog.clock_timestamp() " +
                    "AND (valid_until IS NULL OR valid_until > pg_catalog.clock_timestamp())) AS live " +
                    "FROM business_auth.oauth_delegation_operations WHERE id = :id FOR SHARE",
                mapOf("id" to id),
            ) { rs, _ ->
                BusinessDelegationOperationRow(
                    id = rs.getObject("id", UUID::class.java),
                    delegationClientId = rs.getObject("client_id", UUID::class.java),
                    audience = rs.getString("audience"),
                    operationId = rs.getString("operation_id"),
                    version = rs.getInt("operation_version"),
                    channel = rs.getString("channel"),
                    action = rs.getString("action"),
                    resourceId = rs.getString("resource_id"),
                    tenantId = rs.getObject("tenant_id", UUID::class.java),
                    revision = rs.getLong("revision"),
                    live = rs.getBoolean("live"),
                    validUntil = rs.getObject("valid_until", OffsetDateTime::class.java)?.toInstant(),
                )
            }.singleOrNull()

    private companion object {
        const val USABLE =
            "(state = 'ACTIVE' AND valid_from <= pg_catalog.clock_timestamp() AND valid_until > pg_catalog.clock_timestamp())"
    }
}
