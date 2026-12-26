package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** A confidential client's registered key as an assertion is checked against it. [usable] is on the primary's clock. */
data class ClientKeyRow(
    val kid: String,
    val publicJwkJson: String,
    val revision: Long,
    val usable: Boolean,
)

/** The service identity bound to one confidential client. [active] covers the mapping and the user behind it. */
data class ClientServiceRow(
    val userId: UUID,
    val revision: Long,
    val active: Boolean,
)

/** One stored System admission as a mint compares it with the owning registry's answer. */
data class SystemAdmissionRow(
    val id: UUID,
    val clientId: UUID,
    val subjectUserId: UUID,
    val scope: String,
    val workspaceId: UUID?,
    val roleCeiling: String?,
    val active: Boolean,
    val revision: Long,
)

/** Registered keys, service identities, admissions and spent assertion ids of the System clients (#1239 §A.1, V81). */
class SystemCredentialRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** The exact key [kid] of [clientId], or null; it never falls back to another key of the client. */
    fun findServiceKey(
        clientId: UUID,
        kid: String,
    ): ClientKeyRow? = findKey(clientId, kid, "")

    /** The same key held in share mode, so its retirement commits before or after the mint that relies on it. */
    fun findServiceKeyForShare(
        clientId: UUID,
        kid: String,
    ): ClientKeyRow? = findKey(clientId, kid, " FOR SHARE")

    private fun findKey(
        clientId: UUID,
        kid: String,
        lock: String,
    ): ClientKeyRow? =
        jdbc
            .query(
                "SELECT kid, public_jwk_json::text AS jwk, revision, (state = 'ACTIVE' AND $VALID_NOW) AS usable " +
                    "FROM public.oauth_system_service_keys WHERE client_id = :client AND kid = :kid$lock",
                mapOf("client" to clientId, "kid" to kid),
            ) { rs, _ -> ClientKeyRow(rs.getString("kid"), rs.getString("jwk"), rs.getLong("revision"), rs.getBoolean("usable")) }
            .singleOrNull()

    fun findServiceForShare(clientId: UUID): ClientServiceRow? =
        jdbc
            .query(
                "SELECT s.user_id, s.revision, (s.state = 'ACTIVE' AND u.is_active AND u.kind = 'service' AND NOT u.is_admin) AS active " +
                    "FROM public.oauth_system_services s JOIN public.users u ON u.id = s.user_id " +
                    "WHERE s.client_id = :client FOR SHARE OF u, s",
                mapOf("client" to clientId),
            ) { rs, _ -> ClientServiceRow(rs.getObject("user_id", UUID::class.java), rs.getLong("revision"), rs.getBoolean("active")) }
            .singleOrNull()

    /** Whether [userId] still signs in with a one-time password and must replace it before anything else (auth.md §5A.4). */
    fun owesPasswordChangeForShare(userId: UUID): Boolean =
        jdbc
            .query(
                "SELECT must_change_password FROM public.users WHERE id = :id FOR SHARE",
                mapOf("id" to userId),
            ) { rs, _ -> rs.getBoolean("must_change_password") }
            .singleOrNull() != false

    /** Whether the human owner of a registration is still an active member of this installation. */
    fun isActiveHumanForShare(userId: UUID): Boolean =
        jdbc
            .query(
                "SELECT (is_active AND kind = 'human') AS live FROM public.users WHERE id = :id FOR SHARE",
                mapOf("id" to userId),
            ) { rs, _ -> rs.getBoolean("live") }
            .singleOrNull() == true

    fun findAdmissionForShare(id: UUID): SystemAdmissionRow? =
        jdbc
            .query(
                "SELECT id, client_id, subject_user_id, scope, workspace_id, role_ceiling, state, revision " +
                    "FROM public.oauth_system_admissions WHERE id = :id FOR SHARE",
                mapOf("id" to id),
            ) { rs, _ ->
                SystemAdmissionRow(
                    id = rs.getObject("id", UUID::class.java),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    subjectUserId = rs.getObject("subject_user_id", UUID::class.java),
                    scope = rs.getString("scope"),
                    workspaceId = rs.getObject("workspace_id", UUID::class.java),
                    roleCeiling = rs.getString("role_ceiling"),
                    active = rs.getString("state") == "ACTIVE",
                    revision = rs.getLong("revision"),
                )
            }.singleOrNull()

    /** Whether [userId] belongs to [workspaceId] now. Being a super admin is no membership. */
    fun isMemberForShare(
        workspaceId: UUID,
        userId: UUID,
    ): Boolean =
        jdbc
            .query(
                "SELECT 1 FROM public.workspace_members WHERE workspace_id = :workspace AND user_id = :user FOR SHARE",
                mapOf("workspace" to workspaceId, "user" to userId),
            ) { _, _ -> true }
            .isNotEmpty()

    /** Whether [workspaceId] can be worked in now. A closed or missing workspace admits nothing. */
    fun isActiveWorkspaceForShare(workspaceId: UUID): Boolean =
        jdbc
            .query(
                "SELECT (NOT is_deleted AND deactivated_at IS NULL) AS live FROM public.workspaces WHERE id = :id FOR SHARE",
                mapOf("id" to workspaceId),
            ) { rs, _ -> rs.getBoolean("live") }
            .singleOrNull() == true

    /** Records an assertion id until the assertion expires; false means it was already used on some replica. */
    fun consumeAssertion(
        clientId: UUID,
        jtiDigest: ByteArray,
        expiresAt: Instant,
    ): Boolean =
        jdbc.update(
            "INSERT INTO public.oauth_assertion_ids (client_id, jti_digest, consumed_at, expires_at) " +
                "SELECT :client, :digest, pg_catalog.clock_timestamp(), :expiresAt " +
                "WHERE CAST(:expiresAt AS timestamptz) > pg_catalog.clock_timestamp() ON CONFLICT DO NOTHING",
            mapOf("client" to clientId, "digest" to jtiDigest, "expiresAt" to Timestamp.from(expiresAt)),
        ) == 1

    private companion object {
        const val VALID_NOW = "valid_from <= pg_catalog.clock_timestamp() AND valid_until > pg_catalog.clock_timestamp()"
    }
}
