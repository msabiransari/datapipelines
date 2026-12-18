package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Primary-PostgreSQL JDBC repository for Business V2 registry tables (#1293 A01b, V2):
 * `provider_bindings`, `clients` V2 profile, `client_redirects`, `client_audiences`,
 * `service_keys`, `client_admissions`, `admission_scopes`, and bounded-query `ClientRegistry` lookup.
 */
@Suppress("TooManyFunctions")
class BusinessProviderRegistryRepository(
    private val jdbc: JdbcTemplate,
) {
    // ------------------------------------------------------------------ provider_bindings

    fun findProviderBinding(id: UUID): BusinessProviderBindingRow? =
        jdbc.query("$SELECT_BINDING WHERE id = ?", BINDING_MAPPER, id).singleOrNull()

    fun findProviderBindingForUpdate(id: UUID): BusinessProviderBindingRow? =
        jdbc.query("$SELECT_BINDING WHERE id = ? FOR UPDATE", BINDING_MAPPER, id).singleOrNull()

    fun listProviderBindings(
        limit: Int = 100,
        offset: Int = 0,
    ): List<BusinessProviderBindingRow> =
        jdbc.query("$SELECT_BINDING ORDER BY created_at ASC, id ASC LIMIT ? OFFSET ?", BINDING_MAPPER, limit, offset)

    fun insertProviderBinding(
        id: UUID,
        providerId: UUID,
        clientId: UUID,
        audience: String,
        label: String,
        state: String = "ACTIVE",
    ): BusinessProviderBindingRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.provider_bindings
                        (id, provider_id, provider_protocol, client_id, audience, label, state, revision)
                    VALUES (?, ?, 'oidc', ?, ?, ?, ?, 1)
                    RETURNING $BINDING_COLUMNS
                    """,
                    BINDING_MAPPER,
                    id,
                    providerId,
                    clientId,
                    audience,
                    label,
                    state,
                ).singleOrNull(),
        )

    fun updateProviderBinding(
        id: UUID,
        label: String,
        state: String,
    ): BusinessProviderBindingRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.provider_bindings
                   SET label = ?,
                       state = ?,
                       revoked_at = CASE WHEN ? = 'REVOKED' THEN COALESCE(revoked_at, clock_timestamp()) ELSE NULL END,
                       revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ? AND state <> 'REVOKED'
                RETURNING $BINDING_COLUMNS
                """,
                BINDING_MAPPER,
                label,
                state,
                state,
                id,
            ).singleOrNull()

    fun findActiveProviderBindingIds(
        clientId: UUID,
        audience: String,
        now: Instant,
    ): Set<UUID> = findActiveProviderBindings(clientId, audience, now).keys

    /** The usable bindings of one client and audience: binding id to its provider id (#1293 r5 F6). */
    fun findActiveProviderBindings(
        clientId: UUID,
        audience: String,
        now: Instant,
    ): Map<UUID, UUID> =
        jdbc
            .query(
                """
                SELECT pb.id, pb.provider_id
                  FROM business_auth.provider_bindings pb
                  JOIN public.auth_providers ap ON ap.id = pb.provider_id
                 WHERE pb.client_id = ?
                   AND pb.audience = ?
                   AND pb.state = 'ACTIVE'
                   AND pb.revoked_at IS NULL
                   AND ap.state = 'ACTIVE'
                   AND ap.protocol = 'oidc'
                   AND ap.revoked_at IS NULL
                   AND (ap.metadata_expires_at IS NULL OR ap.metadata_expires_at > ?)
                """,
                RowMapper { rs, _ -> rs.getObject("id", UUID::class.java) to rs.getObject("provider_id", UUID::class.java) },
                clientId,
                audience,
                Timestamp.from(now),
            ).toMap()

    fun countActiveBindingsForProvider(providerId: UUID): Long =
        requireNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM business_auth.provider_bindings WHERE provider_id = ? AND state = 'ACTIVE' AND revoked_at IS NULL",
                Long::class.java,
                providerId,
            ),
        )

    // ------------------------------------------------------------------ clients V2 + redirects + audiences

    fun listClients(
        limit: Int = 100,
        offset: Int = 0,
    ): List<BusinessClientRow> = jdbc.query("$SELECT_CLIENT ORDER BY created_at ASC, id ASC LIMIT ? OFFSET ?", CLIENT_MAPPER, limit, offset)

    fun findClient(id: UUID): BusinessClientRow? = jdbc.query("$SELECT_CLIENT WHERE id = ?", CLIENT_MAPPER, id).singleOrNull()

    fun findClientForUpdate(id: UUID): BusinessClientRow? =
        jdbc.query("$SELECT_CLIENT WHERE id = ? FOR UPDATE", CLIENT_MAPPER, id).singleOrNull()

    fun findClientForShare(id: UUID): BusinessClientRow? =
        jdbc.query("$SELECT_CLIENT WHERE id = ? FOR SHARE", CLIENT_MAPPER, id).singleOrNull()

    @Suppress("LongParameterList")
    fun insertClientProfile(
        id: UUID,
        code: String,
        displayName: String,
        kind: String,
        state: String,
        pkceMethod: String?,
        tokenEndpointAuthMethod: String,
        browserOrigin: String?,
        defaultAudience: String?,
    ): BusinessClientRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.clients (
                        id, code, display_name, kind, state, enabled, pkce_method,
                        token_endpoint_auth_method, browser_origin, default_audience, revision
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                    RETURNING $CLIENT_COLUMNS
                    """,
                    CLIENT_MAPPER,
                    id,
                    code,
                    displayName,
                    kind,
                    state,
                    state == "ACTIVE",
                    pkceMethod,
                    tokenEndpointAuthMethod,
                    browserOrigin,
                    defaultAudience,
                ).singleOrNull(),
        )

    @Suppress("LongParameterList")
    fun updateClientProfile(
        id: UUID,
        displayName: String,
        state: String,
        browserOrigin: String?,
        defaultAudience: String?,
    ): BusinessClientRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.clients
                   SET display_name = ?,
                       state = ?,
                       enabled = (? = 'ACTIVE'),
                       browser_origin = ?,
                       default_audience = ?,
                       revoked_at = CASE WHEN ? = 'REVOKED' THEN COALESCE(revoked_at, clock_timestamp()) ELSE NULL END,
                       revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ? AND state <> 'REVOKED'
                RETURNING $CLIENT_COLUMNS
                """,
                CLIENT_MAPPER,
                displayName,
                state,
                state,
                browserOrigin,
                defaultAudience,
                state,
                id,
            ).singleOrNull()

    fun listActiveClientRedirects(clientId: UUID): List<BusinessClientRedirectRow> =
        jdbc.query(
            """
            SELECT id, client_id, client_kind, exact_uri, state, revision, created_at
              FROM business_auth.client_redirects
             WHERE client_id = ? AND state = 'ACTIVE'
             ORDER BY exact_uri
            """,
            REDIRECT_MAPPER,
            clientId,
        )

    /** Every redirect of the client in any state; a redirect a `PUT` drops stays as `DISABLED` (#1293 round 2, R2-D10). */
    fun listClientRedirects(clientId: UUID): List<BusinessClientRedirectRow> =
        jdbc.query("$SELECT_REDIRECT WHERE client_id = ? ORDER BY exact_uri", REDIRECT_MAPPER, clientId)

    fun listClientRedirectsForUpdate(clientId: UUID): List<BusinessClientRedirectRow> =
        jdbc.query("$SELECT_REDIRECT WHERE client_id = ? ORDER BY id FOR UPDATE", REDIRECT_MAPPER, clientId)

    fun insertClientRedirect(
        clientId: UUID,
        clientKind: String,
        exactUri: String,
    ): BusinessClientRedirectRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.client_redirects (id, client_id, client_kind, exact_uri, state, revision)
                    VALUES (?, ?, ?, ?, 'ACTIVE', 1)
                    RETURNING $REDIRECT_COLUMNS
                    """,
                    REDIRECT_MAPPER,
                    UUID.randomUUID(),
                    clientId,
                    clientKind,
                    exactUri,
                ).singleOrNull(),
        )

    /** Moves one redirect between `ACTIVE` and `DISABLED` under a new row revision; a revoked one never moves. */
    fun setClientRedirectState(
        id: UUID,
        state: String,
    ): BusinessClientRedirectRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.client_redirects
                   SET state = ?,
                       disabled_at = CASE WHEN ? = 'DISABLED' THEN clock_timestamp() ELSE NULL END,
                       revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ? AND state IN ('ACTIVE', 'DISABLED') AND state <> ?
                RETURNING $REDIRECT_COLUMNS
                """,
                REDIRECT_MAPPER,
                state,
                state,
                id,
                state,
            ).singleOrNull()

    /** The client's own revoke ends every redirect it has (#1293 round 2, R2-D10). */
    fun revokeClientRedirects(clientId: UUID): Int =
        jdbc.update(
            """
            UPDATE business_auth.client_redirects
               SET state = 'REVOKED', disabled_at = NULL, revoked_at = COALESCE(revoked_at, clock_timestamp()),
                   revision = revision + 1, updated_at = clock_timestamp()
             WHERE client_id = ? AND state <> 'REVOKED'
            """,
            clientId,
        )

    fun listActiveClientAudiences(clientId: UUID): List<BusinessClientAudienceRow> =
        jdbc.query(
            """
            SELECT id, client_id, audience, state, revision, created_at
              FROM business_auth.client_audiences
             WHERE client_id = ? AND state = 'ACTIVE'
             ORDER BY audience
            """,
            AUDIENCE_MAPPER,
            clientId,
        )

    /** Every audience of the client in any state; an audience a `PUT` drops stays as `DISABLED` (#1293 round 2, R2-D10). */
    fun listClientAudiences(clientId: UUID): List<BusinessClientAudienceRow> =
        jdbc.query("$SELECT_AUDIENCE WHERE client_id = ? ORDER BY audience", AUDIENCE_MAPPER, clientId)

    fun listClientAudiencesForUpdate(clientId: UUID): List<BusinessClientAudienceRow> =
        jdbc.query("$SELECT_AUDIENCE WHERE client_id = ? ORDER BY id FOR UPDATE", AUDIENCE_MAPPER, clientId)

    fun insertClientAudience(
        clientId: UUID,
        audience: String,
    ): BusinessClientAudienceRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.client_audiences (id, client_id, audience, state, revision)
                    VALUES (?, ?, ?, 'ACTIVE', 1)
                    RETURNING $AUDIENCE_COLUMNS
                    """,
                    AUDIENCE_MAPPER,
                    UUID.randomUUID(),
                    clientId,
                    audience,
                ).singleOrNull(),
        )

    /** Moves one audience between `ACTIVE` and `DISABLED` under a new row revision; a revoked one never moves. */
    fun setClientAudienceState(
        id: UUID,
        state: String,
    ): BusinessClientAudienceRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.client_audiences
                   SET state = ?,
                       disabled_at = CASE WHEN ? = 'DISABLED' THEN clock_timestamp() ELSE NULL END,
                       revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ? AND state IN ('ACTIVE', 'DISABLED') AND state <> ?
                RETURNING $AUDIENCE_COLUMNS
                """,
                AUDIENCE_MAPPER,
                state,
                state,
                id,
                state,
            ).singleOrNull()

    /** The client's own revoke ends every audience it has (#1293 round 2, R2-D10). */
    fun revokeClientAudiences(clientId: UUID): Int =
        jdbc.update(
            """
            UPDATE business_auth.client_audiences
               SET state = 'REVOKED', disabled_at = NULL, revoked_at = COALESCE(revoked_at, clock_timestamp()),
                   revision = revision + 1, updated_at = clock_timestamp()
             WHERE client_id = ? AND state <> 'REVOKED'
            """,
            clientId,
        )

    fun hasApprovedAudience(
        clientId: UUID,
        audience: String,
    ): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM business_auth.client_audiences WHERE client_id = ? AND audience = ? AND state = 'ACTIVE')",
            Boolean::class.java,
            clientId,
            audience,
        ) == true

    // ------------------------------------------------------------------ service_keys & service_mappings

    fun listServiceMappings(
        limit: Int = 100,
        offset: Int = 0,
    ): List<BusinessServiceMappingRow> =
        jdbc.query(
            """
            SELECT sm.client_id, sm.service_principal_id, c.code AS client_code,
                   c.enabled AS client_enabled, p.status AS principal_status, p.owner_principal_id, sm.revision
              FROM business_auth.service_mappings sm
              JOIN business_auth.clients c ON c.id = sm.client_id
              JOIN business_auth.principals p ON p.id = sm.service_principal_id
             ORDER BY sm.client_id ASC
             LIMIT ? OFFSET ?
            """,
            SERVICE_MAPPING_MAPPER,
            limit,
            offset,
        )

    fun listServiceKeys(clientId: UUID): List<BusinessServiceKeyRow> =
        jdbc.query("$SELECT_SERVICE_KEY WHERE client_id = ? ORDER BY created_at ASC, id ASC", SERVICE_KEY_MAPPER, clientId)

    fun listActiveServiceKeys(
        clientId: UUID,
        now: Instant,
    ): List<BusinessServiceKeyRow> =
        jdbc.query(
            """
            $SELECT_SERVICE_KEY
             WHERE client_id = ?
               AND state = 'ACTIVE'
               AND retired_at IS NULL
               AND valid_from <= ?
               AND valid_until > ?
             ORDER BY kid ASC
            """,
            SERVICE_KEY_MAPPER,
            clientId,
            Timestamp.from(now),
            Timestamp.from(now),
        )

    fun findServiceKeyForUpdate(id: UUID): BusinessServiceKeyRow? =
        jdbc.query("$SELECT_SERVICE_KEY WHERE id = ? FOR UPDATE", SERVICE_KEY_MAPPER, id).singleOrNull()

    fun findServiceKeyByClientAndKidForUpdate(
        clientId: UUID,
        kid: String,
    ): BusinessServiceKeyRow? =
        jdbc.query("$SELECT_SERVICE_KEY WHERE client_id = ? AND kid = ? FOR UPDATE", SERVICE_KEY_MAPPER, clientId, kid).singleOrNull()

    @Suppress("LongParameterList")
    fun insertServiceKey(
        id: UUID,
        clientId: UUID,
        kid: String,
        keySource: String,
        publicKeyJwkJson: String?,
        managedJwksUri: String?,
        ownerPrincipalId: UUID,
        validFrom: Instant,
        validUntil: Instant,
        managedJwksDigest: String? = null,
    ): BusinessServiceKeyRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.service_keys (
                        id, client_id, client_kind, kid, key_source, public_key_jwk_json,
                        managed_jwks_uri, managed_jwks_digest, owner_principal_id, owner_kind, state, valid_from, valid_until, revision
                    ) VALUES (?, ?, 'confidential', ?, ?, ?::jsonb, ?, ?, ?, 'human', 'ACTIVE', ?, ?, 1)
                    RETURNING $SERVICE_KEY_COLUMNS
                    """,
                    SERVICE_KEY_MAPPER,
                    id,
                    clientId,
                    kid,
                    keySource,
                    publicKeyJwkJson,
                    managedJwksUri,
                    managedJwksDigest,
                    ownerPrincipalId,
                    Timestamp.from(validFrom),
                    Timestamp.from(validUntil),
                ).singleOrNull(),
        )

    fun retireServiceKey(id: UUID): BusinessServiceKeyRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.service_keys
                   SET state = 'RETIRED',
                       retired_at = COALESCE(retired_at, clock_timestamp()),
                       revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ? AND state = 'ACTIVE'
                RETURNING $SERVICE_KEY_COLUMNS
                """,
                SERVICE_KEY_MAPPER,
                id,
            ).singleOrNull()

    // ------------------------------------------------------------------ client_admissions & admission_scopes

    /** Pins a restored admission's principal before the client and admission row are locked. */
    fun lockActivePrincipalForShare(id: UUID): Boolean =
        jdbc
            .queryForList("SELECT status = 'ACTIVE' FROM business_auth.principals WHERE id = ? FOR SHARE", Boolean::class.java, id)
            .singleOrNull() == true

    /** Pins the tenant of a restored admission scope. */
    fun lockTenantForShare(id: UUID) {
        jdbc.queryForList("SELECT id FROM business_auth.tenants WHERE id = ? FOR SHARE", UUID::class.java, id)
    }

    fun findClientAdmissionById(id: UUID): BusinessClientAdmissionRow? =
        jdbc.query("$SELECT_ADMISSION WHERE id = ?", ADMISSION_MAPPER, id).singleOrNull()

    fun findClientAdmissionForUpdate(id: UUID): BusinessClientAdmissionRow? =
        jdbc.query("$SELECT_ADMISSION WHERE id = ? FOR UPDATE", ADMISSION_MAPPER, id).singleOrNull()

    fun findClientAdmissionForShare(id: UUID): BusinessClientAdmissionRow? =
        jdbc.query("$SELECT_ADMISSION WHERE id = ? FOR SHARE", ADMISSION_MAPPER, id).singleOrNull()

    fun listClientAdmissions(
        limit: Int = 100,
        offset: Int = 0,
    ): List<BusinessClientAdmissionRow> =
        jdbc.query("$SELECT_ADMISSION ORDER BY created_at ASC, id ASC LIMIT ? OFFSET ?", ADMISSION_MAPPER, limit, offset)

    fun updateClientAdmissionStatus(
        id: UUID,
        status: String,
    ): BusinessClientAdmissionRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.client_admissions
                   SET status = ?,
                       revoked_at = CASE WHEN ? = 'REVOKED' THEN COALESCE(revoked_at, clock_timestamp()) ELSE NULL END,
                       revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ? AND status <> 'REVOKED'
                RETURNING $ADMISSION_COLUMNS
                """,
                ADMISSION_MAPPER,
                status,
                status,
                id,
            ).singleOrNull()

    fun findAdmissionScope(id: UUID): BusinessAdmissionScopeRow? =
        jdbc.query("$SELECT_ADMISSION_SCOPE WHERE id = ?", ADMISSION_SCOPE_MAPPER, id).singleOrNull()

    fun findAdmissionScopeForUpdate(id: UUID): BusinessAdmissionScopeRow? =
        jdbc.query("$SELECT_ADMISSION_SCOPE WHERE id = ? FOR UPDATE", ADMISSION_SCOPE_MAPPER, id).singleOrNull()

    /**
     * The tenant bindings a caller may see (#1293 round 2, R2-D7): every binding when [allScopes], otherwise only those
     * scoped to one of [tenantIds]. The filter is in the query, so a page never carries a row outside the caller's scope.
     */
    fun listAdmissionScopes(
        admissionId: UUID?,
        allScopes: Boolean,
        tenantIds: Collection<UUID>,
        limit: Int = 100,
        offset: Int = 0,
    ): List<BusinessAdmissionScopeRow> {
        val tenants = tenantIds.map(UUID::toString).toTypedArray()
        return jdbc.query(
            """
            $SELECT_ADMISSION_SCOPE
             WHERE (CAST(? AS uuid) IS NULL OR admission_id = CAST(? AS uuid))
               AND (? OR (scope = 'tenant' AND tenant_id = ANY (CAST(? AS uuid[]))))
             ORDER BY created_at ASC, id ASC LIMIT ? OFFSET ?
            """.trimIndent(),
            ADMISSION_SCOPE_MAPPER,
            admissionId,
            admissionId,
            allScopes,
            tenants,
            limit,
            offset,
        )
    }

    fun insertAdmissionScope(
        id: UUID,
        admissionId: UUID,
        scope: String,
        tenantId: UUID?,
        state: String = "ACTIVE",
    ): BusinessAdmissionScopeRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.admission_scopes (id, admission_id, scope, tenant_id, state, revision)
                    VALUES (?, ?, ?, ?, ?, 1)
                    RETURNING $ADMISSION_SCOPE_COLUMNS
                    """,
                    ADMISSION_SCOPE_MAPPER,
                    id,
                    admissionId,
                    scope,
                    tenantId,
                    state,
                ).singleOrNull(),
        )

    fun updateAdmissionScopeState(
        id: UUID,
        state: String,
    ): BusinessAdmissionScopeRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.admission_scopes
                   SET state = ?,
                       revoked_at = CASE WHEN ? = 'REVOKED' THEN COALESCE(revoked_at, clock_timestamp()) ELSE NULL END,
                       revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ? AND state <> 'REVOKED'
                RETURNING $ADMISSION_SCOPE_COLUMNS
                """,
                ADMISSION_SCOPE_MAPPER,
                state,
                state,
                id,
            ).singleOrNull()

    // ------------------------------------------------------------------ bounded-query ClientRegistry lookup

    @Suppress("LongMethod")
    fun resolveClientAdmissionSnapshot(
        clientId: UUID,
        audience: String,
        principalId: UUID,
        scopeKind: String,
        tenantId: UUID?,
    ): BusinessClientResolutionRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    SELECT clock_timestamp() AS evaluated_at,
                           inst.service_state,
                           inst.authorization_revision AS inst_revision,
                           ars.registry_revision,
                           c.id AS c_id, c.code AS c_code, c.display_name AS c_display_name, c.kind AS c_kind,
                           c.state AS c_state, c.enabled AS c_enabled, c.pkce_method AS c_pkce_method,
                           c.token_endpoint_auth_method AS c_auth_method, c.browser_origin AS c_browser_origin,
                           c.default_audience AS c_default_audience, c.revision AS c_revision, c.revoked_at AS c_revoked_at,
                           EXISTS (
                               SELECT 1 FROM business_auth.client_audiences ca
                                WHERE ca.client_id = c.id AND ca.audience = ? AND ca.state = 'ACTIVE'
                           ) AS audience_approved,
                           p.id AS p_id, p.kind AS p_kind, p.status AS p_status,
                           p.owner_principal_id AS p_owner_id, p.revision AS p_revision,
                           sm.revision AS sm_revision,
                           owner_p.id AS resolved_owner_id,
                           (
                               owner_p.id IS NOT NULL AND owner_p.kind = 'human' AND owner_p.status = 'ACTIVE'
                           ) AS owner_active,
                           ca_adm.id AS adm_id, ca_adm.client_id AS adm_client_id, ca_adm.principal_id AS adm_principal_id,
                           ca_adm.audience AS adm_audience, ca_adm.status AS adm_status, ca_adm.revision AS adm_revision,
                           sc.id AS sc_id, sc.admission_id AS sc_admission_id, sc.scope AS sc_scope,
                           sc.tenant_id AS sc_tenant_id, sc.state AS sc_state, sc.revision AS sc_revision,
                           sc.revoked_at AS sc_revoked_at,
                           CASE WHEN ? = 'business' THEN TRUE
                                ELSE EXISTS (
                                    SELECT 1 FROM business_auth.tenants t
                                     WHERE t.id = ? AND t.status = 'ACTIVE'
                                )
                           END AS tenant_active,
                           CASE WHEN ? = 'business' THEN TRUE
                                ELSE EXISTS (
                                    SELECT 1 FROM business_auth.memberships m
                                     WHERE m.tenant_id = ?
                                       AND m.principal_id = ?
                                       AND m.status = 'ACTIVE'
                                       AND m.valid_from <= clock_timestamp()
                                       AND (m.valid_until IS NULL OR m.valid_until > clock_timestamp())
                                )
                           END AS membership_current
                      FROM business_auth.installation inst
                      JOIN public.auth_registry_state ars ON ars.singleton_key = 1
                      LEFT JOIN business_auth.clients c ON c.id = ?
                      LEFT JOIN business_auth.principals p ON p.id = ?
                      LEFT JOIN business_auth.service_mappings sm ON sm.client_id = c.id AND sm.service_principal_id = p.id
                      LEFT JOIN business_auth.principals owner_p ON owner_p.id = p.owner_principal_id
                      LEFT JOIN business_auth.client_admissions ca_adm
                        ON ca_adm.client_id = c.id AND ca_adm.principal_id = p.id AND ca_adm.audience = ?
                      LEFT JOIN business_auth.admission_scopes sc
                        ON sc.admission_id = ca_adm.id
                       AND sc.scope = ?
                       AND ((? = 'business' AND sc.tenant_id IS NULL) OR (? = 'tenant' AND sc.tenant_id = ?))
                     WHERE inst.singleton_key = 1
                    """,
                    RESOLUTION_MAPPER,
                    audience,
                    scopeKind,
                    tenantId,
                    scopeKind,
                    tenantId,
                    principalId,
                    clientId,
                    principalId,
                    audience,
                    scopeKind,
                    scopeKind,
                    scopeKind,
                    tenantId,
                ).singleOrNull(),
        )

    private companion object {
        const val BINDING_COLUMNS = "id, provider_id, client_id, audience, label, state, revision, revoked_at"
        const val SELECT_BINDING = "SELECT $BINDING_COLUMNS FROM business_auth.provider_bindings"

        const val CLIENT_COLUMNS =
            "id, code, display_name, kind, state, enabled, pkce_method, token_endpoint_auth_method, " +
                "browser_origin, default_audience, revision, revoked_at"
        const val SELECT_CLIENT = "SELECT $CLIENT_COLUMNS FROM business_auth.clients"

        const val SERVICE_KEY_COLUMNS =
            "id, client_id, kid, key_source, public_key_jwk_json::text AS public_key_jwk_json, " +
                "managed_jwks_uri, managed_jwks_digest, owner_principal_id, state, valid_from, valid_until, retired_at, revision"
        const val SELECT_SERVICE_KEY = "SELECT $SERVICE_KEY_COLUMNS FROM business_auth.service_keys"

        const val ADMISSION_COLUMNS = "id, client_id, principal_id, audience, status, revision"
        const val SELECT_ADMISSION = "SELECT $ADMISSION_COLUMNS FROM business_auth.client_admissions"

        const val ADMISSION_SCOPE_COLUMNS = "id, admission_id, scope, tenant_id, state, revision, revoked_at"
        const val SELECT_ADMISSION_SCOPE = "SELECT $ADMISSION_SCOPE_COLUMNS FROM business_auth.admission_scopes"

        val BINDING_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessProviderBindingRow(
                    id = rs.getObject("id", UUID::class.java),
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    audience = rs.getString("audience"),
                    label = rs.getString("label"),
                    state = rs.getString("state"),
                    revision = rs.getLong("revision"),
                    revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                )
            }

        val CLIENT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessClientRow(
                    id = rs.getObject("id", UUID::class.java),
                    code = rs.getString("code"),
                    kind = rs.getString("kind"),
                    enabled = rs.getBoolean("enabled"),
                    revision = rs.getLong("revision"),
                    displayName = rs.getString("display_name"),
                    state = rs.getString("state"),
                    pkceMethod = rs.getString("pkce_method"),
                    tokenEndpointAuthMethod = rs.getString("token_endpoint_auth_method"),
                    browserOrigin = rs.getString("browser_origin"),
                    defaultAudience = rs.getString("default_audience"),
                    revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                )
            }

        const val REDIRECT_COLUMNS = "id, client_id, client_kind, exact_uri, state, revision, created_at"
        const val SELECT_REDIRECT = "SELECT $REDIRECT_COLUMNS FROM business_auth.client_redirects"
        const val AUDIENCE_COLUMNS = "id, client_id, audience, state, revision, created_at"
        const val SELECT_AUDIENCE = "SELECT $AUDIENCE_COLUMNS FROM business_auth.client_audiences"

        val REDIRECT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessClientRedirectRow(
                    id = rs.getObject("id", UUID::class.java),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    clientKind = rs.getString("client_kind"),
                    exactUri = rs.getString("exact_uri"),
                    state = rs.getString("state"),
                    revision = rs.getLong("revision"),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                )
            }

        val AUDIENCE_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessClientAudienceRow(
                    id = rs.getObject("id", UUID::class.java),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    audience = rs.getString("audience"),
                    state = rs.getString("state"),
                    revision = rs.getLong("revision"),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                )
            }

        val SERVICE_MAPPING_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessServiceMappingRow(
                    clientId = rs.getObject("client_id", UUID::class.java),
                    servicePrincipalId = rs.getObject("service_principal_id", UUID::class.java),
                    clientCode = rs.getString("client_code"),
                    clientEnabled = rs.getBoolean("client_enabled"),
                    principalStatus = rs.getString("principal_status"),
                    ownerPrincipalId = rs.getObject("owner_principal_id", UUID::class.java),
                    revision = rs.getLong("revision"),
                )
            }

        val SERVICE_KEY_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessServiceKeyRow(
                    id = rs.getObject("id", UUID::class.java),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    kid = rs.getString("kid"),
                    keySource = rs.getString("key_source"),
                    publicKeyJwkJson = rs.getString("public_key_jwk_json"),
                    managedJwksUri = rs.getString("managed_jwks_uri"),
                    ownerPrincipalId = rs.getObject("owner_principal_id", UUID::class.java),
                    state = rs.getString("state"),
                    validFrom = rs.getTimestamp("valid_from").toInstant(),
                    validUntil = rs.getTimestamp("valid_until").toInstant(),
                    retiredAt = rs.getTimestamp("retired_at")?.toInstant(),
                    revision = rs.getLong("revision"),
                    managedJwksDigest = rs.getString("managed_jwks_digest"),
                )
            }

        val ADMISSION_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessClientAdmissionRow(
                    id = rs.getObject("id", UUID::class.java),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    principalId = rs.getObject("principal_id", UUID::class.java),
                    audience = rs.getString("audience"),
                    status = rs.getString("status"),
                    revision = rs.getLong("revision"),
                )
            }

        val ADMISSION_SCOPE_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessAdmissionScopeRow(
                    id = rs.getObject("id", UUID::class.java),
                    admissionId = rs.getObject("admission_id", UUID::class.java),
                    scope = rs.getString("scope"),
                    tenantId = rs.getObject("tenant_id", UUID::class.java),
                    state = rs.getString("state"),
                    revision = rs.getLong("revision"),
                    revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                )
            }

        val RESOLUTION_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                val clientId = rs.getObject("c_id", UUID::class.java)
                val principalId = rs.getObject("p_id", UUID::class.java)
                val admId = rs.getObject("adm_id", UUID::class.java)
                val scId = rs.getObject("sc_id", UUID::class.java)
                BusinessClientResolutionRow(
                    serviceState = rs.getString("service_state"),
                    installationRevision = rs.getLong("inst_revision"),
                    registryRevision = rs.getLong("registry_revision"),
                    client =
                        clientId?.let {
                            BusinessClientRow(
                                id = it,
                                code = rs.getString("c_code"),
                                kind = rs.getString("c_kind"),
                                enabled = rs.getBoolean("c_enabled"),
                                revision = rs.getLong("c_revision"),
                                displayName = rs.getString("c_display_name"),
                                state = rs.getString("c_state"),
                                pkceMethod = rs.getString("c_pkce_method"),
                                tokenEndpointAuthMethod = rs.getString("c_auth_method"),
                                browserOrigin = rs.getString("c_browser_origin"),
                                defaultAudience = rs.getString("c_default_audience"),
                                revokedAt = rs.getTimestamp("c_revoked_at")?.toInstant(),
                            )
                        },
                    audienceApproved = rs.getBoolean("audience_approved"),
                    principal =
                        principalId?.let {
                            BusinessPrincipalRow(
                                id = it,
                                kind = rs.getString("p_kind"),
                                status = rs.getString("p_status"),
                                ownerPrincipalId = rs.getObject("p_owner_id", UUID::class.java),
                                revision = rs.getLong("p_revision"),
                            )
                        },
                    serviceOwnerPrincipalId = rs.getObject("resolved_owner_id", UUID::class.java),
                    serviceOwnerActive = rs.getBoolean("owner_active"),
                    serviceMappingRevision = rs.getObject("sm_revision")?.let { (it as Number).toLong() },
                    admission =
                        admId?.let {
                            BusinessClientAdmissionRow(
                                id = it,
                                clientId = rs.getObject("adm_client_id", UUID::class.java),
                                principalId = rs.getObject("adm_principal_id", UUID::class.java),
                                audience = rs.getString("adm_audience"),
                                status = rs.getString("adm_status"),
                                revision = rs.getLong("adm_revision"),
                            )
                        },
                    admissionScope =
                        scId?.let {
                            BusinessAdmissionScopeRow(
                                id = it,
                                admissionId = rs.getObject("sc_admission_id", UUID::class.java),
                                scope = rs.getString("sc_scope"),
                                tenantId = rs.getObject("sc_tenant_id", UUID::class.java),
                                state = rs.getString("sc_state"),
                                revision = rs.getLong("sc_revision"),
                                revokedAt = rs.getTimestamp("sc_revoked_at")?.toInstant(),
                            )
                        },
                    tenantActive = rs.getBoolean("tenant_active"),
                    membershipCurrent = rs.getBoolean("membership_current"),
                    evaluatedAt = rs.getTimestamp("evaluated_at").toInstant(),
                )
            }
    }
}
