package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/** A Business registration as the protocol routes need it before any authority is looked at. */
data class BusinessClientProfile(
    val id: UUID,
    /** `browser`, `native` or `confidential`. */
    val kind: String,
    val origin: String?,
    /** Enabled, active and not revoked. */
    val live: Boolean,
    val revision: Long,
)

/** One assignment of a principal that holds now, before any client, role or eligibility rule is applied to it. */
data class BusinessCandidateRow(
    val assignmentId: UUID,
    /** Null for Business scope. */
    val tenantId: UUID?,
)

/** One provider a client may be entered through, and the tenant that entry is fixed to, if any. */
data class BusinessEntryChoice(
    val providerId: UUID,
    val fixedTenantId: UUID?,
)

/** Registrations, service keys and assignment candidates as Business OAuth reads them on primary (#1239 §A.2/§A.3). */
class BusinessCredentialRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun findClient(clientId: UUID): BusinessClientProfile? =
        jdbc
            .query(
                "SELECT id, kind, browser_origin, (enabled AND state = 'ACTIVE' AND revoked_at IS NULL) AS live, revision " +
                    "FROM business_auth.clients WHERE id = :id",
                mapOf("id" to clientId),
            ) { rs, _ ->
                BusinessClientProfile(
                    id = rs.getObject("id", UUID::class.java),
                    kind = rs.getString("kind"),
                    origin = rs.getString("browser_origin"),
                    live = rs.getBoolean("live"),
                    revision = rs.getLong("revision"),
                )
            }.singleOrNull()

    /** Whether a live browser client is registered at exactly [origin]. */
    fun hasBrowserAt(origin: String): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM business_auth.clients WHERE browser_origin = :origin AND enabled AND state = 'ACTIVE' " +
                "AND revoked_at IS NULL)",
            mapOf("origin" to origin),
            Boolean::class.java,
        ) ?: false

    /** Whether [audience] is an approved resource of [clientId] now. */
    fun approvesAudience(
        clientId: UUID,
        audience: String,
    ): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM business_auth.client_audiences WHERE client_id = :client AND audience = :audience " +
                "AND state = 'ACTIVE')",
            mapOf("client" to clientId, "audience" to audience),
            Boolean::class.java,
        ) == true

    /**
     * The active entries of [clientId] for exactly this resource, origin and return, as provider and fixed tenant. It only
     * names which entries to resolve: the entry registry judges each one again before it counts.
     */
    fun approvedEntries(
        clientId: UUID,
        audience: String,
        kind: String,
        origin: String?,
        redirect: String,
    ): List<BusinessEntryChoice> =
        jdbc.query(
            "SELECT DISTINCT e.provider_id, e.fixed_tenant_id FROM business_auth.client_entries e " +
                "JOIN public.auth_entry_approvals a ON a.approval_id = e.approval_id " +
                "WHERE e.status = 'ACTIVE' AND a.state = 'ACTIVE' AND e.client_id = :client AND e.audience = :audience " +
                "AND a.kind = :kind AND a.origin IS NOT DISTINCT FROM CAST(:origin AS text) AND a.redirect = :redirect " +
                "ORDER BY e.provider_id, e.fixed_tenant_id LIMIT $MAX_ENTRIES",
            mapOf("client" to clientId, "audience" to audience, "kind" to kind, "origin" to origin, "redirect" to redirect),
        ) { rs, _ ->
            BusinessEntryChoice(rs.getObject("provider_id", UUID::class.java), rs.getObject("fixed_tenant_id", UUID::class.java))
        }

    /** The exact stored key [kid] of [clientId]. A managed key names a remote document and so never proves anything here. */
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
                "SELECT kid, public_key_jwk_json::text AS jwk, revision, (state = 'ACTIVE' " +
                    "AND valid_from <= pg_catalog.clock_timestamp() AND valid_until > pg_catalog.clock_timestamp()) AS usable " +
                    "FROM business_auth.service_keys WHERE client_id = :client AND kid = :kid AND key_source = 'public_jwk'$lock",
                mapOf("client" to clientId, "kid" to kid),
            ) { rs, _ -> ClientKeyRow(rs.getString("kid"), rs.getString("jwk"), rs.getLong("revision"), rs.getBoolean("usable")) }
            .singleOrNull()

    /**
     * The current assignments of [principalId], at most [limit] of them and always in the same order. This is only where to
     * look: each one is judged by the grant store, the client registry and the eligibility binding before it counts.
     */
    fun currentAssignments(
        principalId: UUID,
        limit: Int,
    ): List<BusinessCandidateRow> =
        jdbc.query(
            "SELECT id, tenant_id FROM business_auth.assignments WHERE principal_id = :principal AND status = 'ACTIVE' " +
                "AND valid_from <= pg_catalog.clock_timestamp() AND (valid_until IS NULL OR valid_until > pg_catalog.clock_timestamp()) " +
                "ORDER BY scope, tenant_id, id LIMIT :limit",
            mapOf("principal" to principalId, "limit" to limit),
        ) { rs, _ -> BusinessCandidateRow(rs.getObject("id", UUID::class.java), rs.getObject("tenant_id", UUID::class.java)) }

    /**
     * Every tenant [principalId] is named in: by an active assignment of any time, or by a hold. A tenant without a current
     * assignment is still asked about, because a hold or an overlap there is a conflict and never an absence.
     */
    fun namedTenants(
        principalId: UUID,
        limit: Int,
    ): List<UUID> =
        jdbc.query(
            "SELECT tenant_id FROM business_auth.assignments WHERE principal_id = :principal AND scope = 'tenant' " +
                "AND (status = 'ACTIVE' OR hold_assignment_id IS NOT NULL) " +
                "UNION SELECT tenant_id FROM business_auth.assignment_hold_members WHERE principal_id = :principal " +
                "ORDER BY tenant_id LIMIT :limit",
            mapOf("principal" to principalId, "limit" to limit),
        ) { rs, _ -> rs.getObject("tenant_id", UUID::class.java) }

    /** The reserved code of a role; codes are never reused, so an id keeps the code it was created with. */
    fun roleCode(roleId: UUID): String? =
        jdbc
            .query("SELECT code FROM business_auth.role_codes WHERE role_id = :id", mapOf("id" to roleId)) { rs, _ -> rs.getString("code") }
            .singleOrNull()

    private companion object {
        /** More entries than this for one return are ambiguous whichever way they are read. */
        const val MAX_ENTRIES = 64
    }
}
