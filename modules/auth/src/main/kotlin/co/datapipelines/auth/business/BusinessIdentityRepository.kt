package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * JDBC repository for `business_auth` principals, identity links, memberships, clients,
 * client admissions, service mappings, datasource bindings, and sessions (#1292).
 */
@Suppress("TooManyFunctions", "LargeClass") // one focused SQL statement per Business identity operation
class BusinessIdentityRepository(
    private val jdbc: JdbcTemplate,
) {
    /** Locks principals in deterministic ascending UUID order to preserve §A.3 lock order. */
    fun lockPrincipalsForUpdate(principalIds: Collection<UUID>): List<BusinessPrincipalRow> {
        val sorted = principalIds.distinct().sortedBy { it.toString() }
        if (sorted.isEmpty()) return emptyList()
        val placeholders = sorted.joinToString(",") { "?" }
        return jdbc.query(
            """
            SELECT id, kind, status, owner_principal_id, revision
              FROM business_auth.principals
             WHERE id IN ($placeholders)
             ORDER BY id
               FOR UPDATE
            """,
            PreparedStatementSetter { ps -> sorted.forEachIndexed { idx, id -> ps.setObject(idx + 1, id) } },
            PRINCIPAL_MAPPER,
        )
    }

    fun findPrincipal(principalId: UUID): BusinessPrincipalRow? =
        jdbc
            .query(
                "SELECT id, kind, status, owner_principal_id, revision FROM business_auth.principals WHERE id = ?",
                PRINCIPAL_MAPPER,
                principalId,
            ).singleOrNull()

    /** The owners of the service principals among [principalIds]; a service never changes its owner. */
    fun findOwnerIds(principalIds: Collection<UUID>): Set<UUID> {
        val ids = principalIds.distinct()
        if (ids.isEmpty()) return emptySet()
        return jdbc
            .query(
                "SELECT owner_principal_id FROM business_auth.principals " +
                    "WHERE owner_principal_id IS NOT NULL AND id IN (${ids.joinToString(",") { "?" }})",
                PreparedStatementSetter { ps -> ids.forEachIndexed { idx, id -> ps.setObject(idx + 1, id) } },
                RowMapper { rs, _ -> rs.getObject("owner_principal_id", UUID::class.java) },
            ).toSet()
    }

    fun findOwnedServicePrincipals(ownerPrincipalId: UUID): List<BusinessPrincipalRow> =
        jdbc.query(
            """
            SELECT id, kind, status, owner_principal_id, revision
              FROM business_auth.principals
             WHERE owner_principal_id = ?
             ORDER BY id
            """,
            PRINCIPAL_MAPPER,
            ownerPrincipalId,
        )

    fun insertPrincipal(
        id: UUID,
        kind: String,
        ownerPrincipalId: UUID? = null,
    ): BusinessPrincipalRow {
        val ownerKind = "human".takeIf { kind == "service" }
        return requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.principals (id, kind, status, owner_principal_id, owner_kind, revision)
                    VALUES (?, ?, 'ACTIVE', ?, ?, 1)
                    RETURNING id, kind, status, owner_principal_id, revision
                    """,
                    PRINCIPAL_MAPPER,
                    id,
                    kind,
                    ownerPrincipalId,
                    ownerKind,
                ).singleOrNull(),
        )
    }

    fun updatePrincipalStatus(
        principalId: UUID,
        status: String,
    ): BusinessPrincipalRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.principals
                   SET status = ?, revision = revision + 1, updated_at = clock_timestamp()
                 WHERE id = ?
                RETURNING id, kind, status, owner_principal_id, revision
                """,
                PRINCIPAL_MAPPER,
                status,
                principalId,
            ).singleOrNull()

    fun findIdentityLinkByIssuerSubject(
        issuer: String,
        subject: String,
    ): BusinessIdentityLinkRow? =
        jdbc
            .query(
                """
                SELECT id, principal_id, provider_id, auth_binding_id, issuer, subject, status, revision, source_revision, revoked_at
                  FROM business_auth.identity_links
                 WHERE issuer = ? AND subject = ?
                """,
                IDENTITY_LINK_MAPPER,
                issuer,
                subject,
            ).singleOrNull()

    /** Reads a link without locking it, to learn which principal must be locked before the link row is. */
    fun findIdentityLink(linkId: UUID): BusinessIdentityLinkRow? =
        jdbc
            .query(
                """
                SELECT id, principal_id, provider_id, auth_binding_id, issuer, subject, status, revision, source_revision, revoked_at
                  FROM business_auth.identity_links
                 WHERE id = ?
                """,
                IDENTITY_LINK_MAPPER,
                linkId,
            ).singleOrNull()

    fun findIdentityLinkForUpdate(linkId: UUID): BusinessIdentityLinkRow? =
        jdbc
            .query(
                """
                SELECT id, principal_id, provider_id, auth_binding_id, issuer, subject, status, revision, source_revision, revoked_at
                  FROM business_auth.identity_links
                 WHERE id = ?
                   FOR UPDATE
                """,
                IDENTITY_LINK_MAPPER,
                linkId,
            ).singleOrNull()

    @Suppress("LongParameterList")
    fun insertIdentityLink(
        id: UUID,
        principalId: UUID,
        issuer: String,
        subject: String,
        status: String = "PENDING",
        sourceRevision: Long = 1L,
        providerId: UUID? = null,
        authBindingId: UUID? = null,
    ): BusinessIdentityLinkRow {
        val resolvedProviderId =
            providerId
                ?: jdbc
                    .queryForList(
                        "SELECT id FROM public.auth_providers WHERE issuer_uri = ? AND protocol = 'oidc'",
                        UUID::class.java,
                        issuer,
                    ).singleOrNull()
                ?: throw BusinessSetupException(
                    "provider_not_found",
                    "No OIDC identity provider registered for issuer '$issuer'",
                )
        val requiredBindingId =
            authBindingId
                ?: throw BusinessSetupException(
                    "shared_binding_required",
                    "Every bound Business identity link requires a shared directory binding ID.",
                )
        return requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.identity_links
                        (id, principal_id, principal_kind, provider_id, provider_protocol,
                         auth_binding_id, auth_binding_side, namespace_kind,
                         issuer, subject, status, revision, source_revision)
                    VALUES (?, ?, 'human', ?, 'oidc', ?, 'business', 'oidc_issuer', ?, ?, ?, 1, ?)
                    RETURNING id, principal_id, provider_id, auth_binding_id, issuer, subject, status, revision, source_revision, revoked_at
                    """,
                    IDENTITY_LINK_MAPPER,
                    id,
                    principalId,
                    resolvedProviderId,
                    requiredBindingId,
                    issuer,
                    subject,
                    status,
                    sourceRevision,
                ).singleOrNull(),
        )
    }

    /**
     * Deletes the never-active link of an enrollment attempt during terminal `abortPending` (#1337 §A.2). A restore turns
     * a waiting link QUARANTINED without ever activating it, so both states are released.
     */
    fun deleteNeverActivePendingIdentityLink(linkId: UUID): Boolean =
        jdbc.update("DELETE FROM business_auth.identity_links WHERE id = ? AND status IN ('PENDING', 'QUARANTINED')", linkId) == 1

    fun insertIdentityLinkIntent(
        id: UUID,
        principalId: UUID,
        issuer: String,
        subject: String,
        sourceRevision: Long = 1L,
    ): BusinessIdentityLinkIntentRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.identity_link_intents
                        (id, principal_id, principal_kind, issuer, subject, status, revision, source_revision)
                    VALUES (?, ?, 'human', ?, ?, 'PENDING', 1, ?)
                    RETURNING id, principal_id, issuer, subject, status, revision, source_revision, revoked_at
                    """,
                    IDENTITY_LINK_INTENT_MAPPER,
                    id,
                    principalId,
                    issuer,
                    subject,
                    sourceRevision,
                ).singleOrNull(),
        )

    fun findIdentityLinkIntent(id: UUID): BusinessIdentityLinkIntentRow? =
        jdbc
            .query(
                """
                SELECT id, principal_id, issuer, subject, status, revision, source_revision, revoked_at
                  FROM business_auth.identity_link_intents
                 WHERE id = ?
                """,
                IDENTITY_LINK_INTENT_MAPPER,
                id,
            ).singleOrNull()

    fun findIdentityLinkIntentForUpdate(id: UUID): BusinessIdentityLinkIntentRow? =
        jdbc
            .query(
                """
                SELECT id, principal_id, issuer, subject, status, revision, source_revision, revoked_at
                  FROM business_auth.identity_link_intents
                 WHERE id = ?
                   FOR UPDATE
                """,
                IDENTITY_LINK_INTENT_MAPPER,
                id,
            ).singleOrNull()

    /**
     * Withdraws a raw target intent (#1337 r3 D3): the row stays as a tombstone with its reason, its revision moves on,
     * and only a PENDING intent changes. Null when nothing changed.
     */
    fun revokeIdentityLinkIntent(
        id: UUID,
        sourceRevision: Long,
        reason: String,
    ): BusinessIdentityLinkIntentRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.identity_link_intents
                   SET status = 'REVOKED',
                       revision = revision + 1,
                       source_revision = GREATEST(source_revision, ?),
                       revoked_at = COALESCE(revoked_at, clock_timestamp()),
                       revoked_reason = ?,
                       updated_at = clock_timestamp()
                 WHERE id = ? AND status IN ('PENDING', 'CONVERTED')
                RETURNING id, principal_id, issuer, subject, status, revision, source_revision, revoked_at
                """,
                IDENTITY_LINK_INTENT_MAPPER,
                sourceRevision,
                reason,
                id,
            ).singleOrNull()

    /** Moves an intent between PENDING and CONVERTED (#1337 r3 D3): a verified attempt took it, or released it again. */
    fun moveIdentityLinkIntent(
        id: UUID,
        from: String,
        to: String,
    ): Boolean =
        jdbc.update(
            """
            UPDATE business_auth.identity_link_intents
               SET status = ?, revision = revision + 1, updated_at = clock_timestamp()
             WHERE id = ? AND status = ?
            """,
            to,
            id,
            from,
        ) == 1

    @Suppress("LongParameterList")
    fun insertIdentityLinkAttempt(
        attemptId: UUID,
        linkId: UUID,
        principalId: UUID,
        providerId: UUID,
        providerRevision: Long,
        authIdentityId: UUID,
        authBindingId: UUID,
        generation: Long,
        expectedPinsJson: String,
    ): BusinessIdentityLinkAttemptRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.identity_link_attempts (
                        attempt_id, link_id, principal_id, principal_kind,
                        provider_id, provider_revision, auth_identity_id, auth_binding_id,
                        generation, state, expected_pins_json
                    ) VALUES (?, ?, ?, 'human', ?, ?, ?, ?, ?, 'PENDING', ?::jsonb)
                    RETURNING attempt_id, link_id, principal_id, provider_id, provider_revision,
                              auth_identity_id, auth_binding_id, generation, state,
                              domain_receipt_id, expected_pins_json::text AS expected_pins_json
                    """,
                    IDENTITY_LINK_ATTEMPT_MAPPER,
                    attemptId,
                    linkId,
                    principalId,
                    providerId,
                    providerRevision,
                    authIdentityId,
                    authBindingId,
                    generation,
                    expectedPinsJson,
                ).singleOrNull(),
        )

    /** Reads an attempt without locking it, to learn which directory rows must be locked before the attempt is. */
    fun findIdentityLinkAttempt(attemptId: UUID): BusinessIdentityLinkAttemptRow? =
        jdbc
            .query(
                """
                SELECT attempt_id, link_id, principal_id, provider_id, provider_revision,
                       auth_identity_id, auth_binding_id, generation, state,
                       domain_receipt_id, expected_pins_json::text AS expected_pins_json
                  FROM business_auth.identity_link_attempts
                 WHERE attempt_id = ?
                """,
                IDENTITY_LINK_ATTEMPT_MAPPER,
                attemptId,
            ).singleOrNull()

    fun findIdentityLinkAttemptByIdForUpdate(attemptId: UUID): BusinessIdentityLinkAttemptRow? =
        jdbc
            .query(
                """
                SELECT attempt_id, link_id, principal_id, provider_id, provider_revision,
                       auth_identity_id, auth_binding_id, generation, state,
                       domain_receipt_id, expected_pins_json::text AS expected_pins_json
                  FROM business_auth.identity_link_attempts
                 WHERE attempt_id = ?
                   FOR UPDATE
                """,
                IDENTITY_LINK_ATTEMPT_MAPPER,
                attemptId,
            ).singleOrNull()

    /** The one live attempt of [linkId]; an aborted attempt no longer speaks for it. */
    fun findIdentityLinkAttemptByLinkIdForUpdate(linkId: UUID): BusinessIdentityLinkAttemptRow? =
        jdbc
            .query(
                """
                SELECT attempt_id, link_id, principal_id, provider_id, provider_revision,
                       auth_identity_id, auth_binding_id, generation, state,
                       domain_receipt_id, expected_pins_json::text AS expected_pins_json
                  FROM business_auth.identity_link_attempts
                 WHERE link_id = ? AND state <> 'ABORTED'
                   FOR UPDATE
                """,
                IDENTITY_LINK_ATTEMPT_MAPPER,
                linkId,
            ).singleOrNull()

    /**
     * Whether a bound link or a live attempt holds [linkId] (#1337 r4 E8). A plain read is enough under the installation
     * row: every writer of links and attempts holds that row, so the answer can not change before the caller commits.
     */
    fun isLinkIdHeld(linkId: UUID): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS (SELECT 1 FROM business_auth.identity_links WHERE id = ?)
                OR EXISTS (SELECT 1 FROM business_auth.identity_link_attempts WHERE link_id = ? AND state <> 'ABORTED')
            """,
            Boolean::class.java,
            linkId,
            linkId,
        ) == true

    fun confirmIdentityLinkAttempt(
        attemptId: UUID,
        domainReceiptId: String,
    ): BusinessIdentityLinkAttemptRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.identity_link_attempts
                   SET state = 'CONFIRMED',
                       domain_receipt_id = ?,
                       updated_at = clock_timestamp()
                 WHERE attempt_id = ? AND state = 'PENDING'
                RETURNING attempt_id, link_id, principal_id, provider_id, provider_revision,
                          auth_identity_id, auth_binding_id, generation, state,
                          domain_receipt_id, expected_pins_json::text AS expected_pins_json
                """,
                IDENTITY_LINK_ATTEMPT_MAPPER,
                domainReceiptId,
                attemptId,
            ).singleOrNull()

    fun activateIdentityLinkAttempt(attemptId: UUID): BusinessIdentityLinkAttemptRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.identity_link_attempts
                   SET state = 'ACTIVATED',
                       updated_at = clock_timestamp()
                 WHERE attempt_id = ? AND state = 'CONFIRMED'
                RETURNING attempt_id, link_id, principal_id, provider_id, provider_revision,
                          auth_identity_id, auth_binding_id, generation, state,
                          domain_receipt_id, expected_pins_json::text AS expected_pins_json
                """,
                IDENTITY_LINK_ATTEMPT_MAPPER,
                attemptId,
            ).singleOrNull()

    fun abortIdentityLinkAttempt(attemptId: UUID): BusinessIdentityLinkAttemptRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.identity_link_attempts
                   SET state = 'ABORTED',
                       domain_receipt_id = NULL,
                       updated_at = clock_timestamp()
                 WHERE attempt_id = ? AND state IN ('PENDING', 'CONFIRMED')
                RETURNING attempt_id, link_id, principal_id, provider_id, provider_revision,
                          auth_identity_id, auth_binding_id, generation, state,
                          domain_receipt_id, expected_pins_json::text AS expected_pins_json
                """,
                IDENTITY_LINK_ATTEMPT_MAPPER,
                attemptId,
            ).singleOrNull()

    fun activateIdentityLink(
        linkId: UUID,
        sourceRevision: Long,
    ): BusinessIdentityLinkRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.identity_links
                   SET status = 'ACTIVE',
                       revision = revision + 1,
                       source_revision = GREATEST(source_revision, ?),
                       updated_at = clock_timestamp()
                 WHERE id = ? AND status IN ('PENDING', 'QUARANTINED')
                RETURNING id, principal_id, provider_id, auth_binding_id, issuer, subject, status, revision, source_revision, revoked_at
                """,
                IDENTITY_LINK_MAPPER,
                sourceRevision,
                linkId,
            ).singleOrNull()

    fun revokeIdentityLink(
        linkId: UUID,
        sourceRevision: Long,
        reason: String,
    ): BusinessIdentityLinkRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.identity_links
                   SET status = 'REVOKED',
                       revision = revision + 1,
                       source_revision = GREATEST(source_revision, ?),
                       revoked_at = COALESCE(revoked_at, clock_timestamp()),
                       revoked_reason = ?,
                       updated_at = clock_timestamp()
                 WHERE id = ?
                RETURNING id, principal_id, provider_id, auth_binding_id, issuer, subject, status, revision, source_revision, revoked_at
                """,
                IDENTITY_LINK_MAPPER,
                sourceRevision,
                reason,
                linkId,
            ).singleOrNull()

    fun quarantinePendingLinks(): Int =
        jdbc.update(
            """
            UPDATE business_auth.identity_links
               SET status = 'QUARANTINED', revision = revision + 1, updated_at = clock_timestamp()
             WHERE status = 'PENDING'
            """,
        )

    fun findMembership(
        tenantId: UUID,
        principalId: UUID,
    ): BusinessMembershipRow? =
        jdbc
            .query(
                """
                SELECT id, tenant_id, principal_id, status, valid_from, valid_until, revision
                  FROM business_auth.memberships
                 WHERE tenant_id = ? AND principal_id = ?
                """,
                MEMBERSHIP_MAPPER,
                tenantId,
                principalId,
            ).singleOrNull()

    fun upsertMembership(
        id: UUID,
        tenantId: UUID,
        principalId: UUID,
        status: String,
        validFrom: Instant,
        validUntil: Instant?,
    ): BusinessMembershipRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.memberships
                        (id, tenant_id, principal_id, status, valid_from, valid_until, revision)
                    VALUES (?, ?, ?, ?, ?, ?, 1)
                    ON CONFLICT (tenant_id, principal_id) DO UPDATE
                       SET status = EXCLUDED.status,
                           valid_from = EXCLUDED.valid_from,
                           valid_until = EXCLUDED.valid_until,
                           revision = business_auth.memberships.revision + 1,
                           updated_at = clock_timestamp()
                    RETURNING id, tenant_id, principal_id, status, valid_from, valid_until, revision
                    """,
                    MEMBERSHIP_MAPPER,
                    id,
                    tenantId,
                    principalId,
                    status,
                    Timestamp.from(validFrom),
                    validUntil?.let(Timestamp::from),
                ).singleOrNull(),
        )

    fun countActiveMembershipsInNonDefaultTenants(): Long =
        requireNotNull(
            jdbc.queryForObject(
                """
                SELECT count(*)
                  FROM business_auth.memberships m
                  JOIN business_auth.tenants t ON t.id = m.tenant_id
                 WHERE NOT t.is_default AND m.status = 'ACTIVE'
                """,
                Long::class.java,
            ),
        )

    fun findClient(clientId: UUID): BusinessClientRow? =
        jdbc
            .query(
                "SELECT $CLIENT_COLUMNS FROM business_auth.clients WHERE id = ?",
                CLIENT_MAPPER,
                clientId,
            ).singleOrNull()

    fun findClientForUpdate(clientId: UUID): BusinessClientRow? =
        jdbc
            .query(
                "SELECT $CLIENT_COLUMNS FROM business_auth.clients WHERE id = ? FOR UPDATE",
                CLIENT_MAPPER,
                clientId,
            ).singleOrNull()

    fun findClientForShare(clientId: UUID): BusinessClientRow? =
        jdbc
            .query(
                "SELECT $CLIENT_COLUMNS FROM business_auth.clients WHERE id = ? FOR SHARE",
                CLIENT_MAPPER,
                clientId,
            ).singleOrNull()

    fun insertClient(
        id: UUID,
        code: String,
        kind: String,
        enabled: Boolean = true,
    ): BusinessClientRow {
        val state = if (enabled) "ACTIVE" else "DISABLED"
        val pkceMethod = if (kind == "confidential") null else "S256"
        val authMethod = if (kind == "confidential") "private_key_jwt" else "none"
        return requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.clients (
                        id, code, display_name, kind, state, enabled, pkce_method,
                        token_endpoint_auth_method, revision
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1)
                    RETURNING $CLIENT_COLUMNS
                    """,
                    CLIENT_MAPPER,
                    id,
                    code,
                    code,
                    kind,
                    state,
                    enabled,
                    pkceMethod,
                    authMethod,
                ).singleOrNull(),
        )
    }

    fun updateClientEnabled(
        clientId: UUID,
        enabled: Boolean,
    ): BusinessClientRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.clients
                   SET enabled = ?,
                       state = CASE WHEN ? THEN 'ACTIVE' ELSE 'DISABLED' END,
                       revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ? AND state <> 'REVOKED'
                RETURNING $CLIENT_COLUMNS
                """,
                CLIENT_MAPPER,
                enabled,
                enabled,
                clientId,
            ).singleOrNull()

    fun findClientAdmission(
        clientId: UUID,
        principalId: UUID,
        audience: String,
    ): BusinessClientAdmissionRow? =
        jdbc
            .query(
                """
                SELECT id, client_id, principal_id, audience, status, revision
                  FROM business_auth.client_admissions
                 WHERE client_id = ? AND principal_id = ? AND audience = ?
                """,
                CLIENT_ADMISSION_MAPPER,
                clientId,
                principalId,
                audience,
            ).singleOrNull()

    /** Whether the principal is admitted on the client, for any audience. */
    fun hasActiveClientAdmission(
        clientId: UUID,
        principalId: UUID,
    ): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS (
                SELECT 1 FROM business_auth.client_admissions
                 WHERE client_id = ? AND principal_id = ? AND status = 'ACTIVE'
            )
            """,
            Boolean::class.java,
            clientId,
            principalId,
        ) == true

    /** Reads the version just written by a reduction on the same transaction's connection. */
    fun findReductionPin(
        target: BusinessReductionTarget,
        id: UUID,
    ): BusinessReductionPin? =
        jdbc
            .query(
                "SELECT ${target.stateExpression}, ${target.revisionColumn} FROM ${target.table} WHERE ${target.idColumn} = ?",
                { rs, _ -> BusinessReductionPin(target, id, rs.getString(1), rs.getLong(2)) },
                id,
            ).singleOrNull()

    /** Whether the stored row still has the exact state and revision written by the reduction. */
    fun matchesReductionPin(pin: BusinessReductionPin): Boolean {
        val target = pin.target
        return jdbc
            .queryForList(
                "SELECT ${target.stateExpression} = ? AND ${target.revisionColumn} = ? FROM ${target.table} WHERE ${target.idColumn} = ?",
                Boolean::class.javaObjectType,
                pin.state,
                pin.revision,
                pin.id,
            ).singleOrNull() == true
    }

    fun upsertClientAdmission(
        id: UUID,
        clientId: UUID,
        principalId: UUID,
        audience: String,
        status: String,
    ): BusinessClientAdmissionRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.client_admissions
                        (id, client_id, principal_id, audience, status, revoked_at, revision)
                    VALUES (?, ?, ?, ?, ?, CASE WHEN ? = 'REVOKED' THEN clock_timestamp() ELSE NULL END, 1)
                    ON CONFLICT (client_id, principal_id, audience) DO UPDATE
                       SET status = EXCLUDED.status,
                           revoked_at = CASE WHEN EXCLUDED.status = 'REVOKED'
                                             THEN COALESCE(business_auth.client_admissions.revoked_at, clock_timestamp())
                                             ELSE NULL END,
                           revision = business_auth.client_admissions.revision + 1,
                           updated_at = clock_timestamp()
                    RETURNING id, client_id, principal_id, audience, status, revision
                    """,
                    CLIENT_ADMISSION_MAPPER,
                    id,
                    clientId,
                    principalId,
                    audience,
                    status,
                    status,
                ).singleOrNull(),
        )

    fun findServiceMappingByClient(clientId: UUID): BusinessServiceMappingRow? =
        jdbc
            .query(
                """
                SELECT sm.client_id, sm.service_principal_id, c.code AS client_code,
                       c.enabled AS client_enabled, p.status AS principal_status, p.owner_principal_id, sm.revision
                  FROM business_auth.service_mappings sm
                  JOIN business_auth.clients c ON c.id = sm.client_id
                  JOIN business_auth.principals p ON p.id = sm.service_principal_id
                 WHERE sm.client_id = ?
                """,
                SERVICE_MAPPING_MAPPER,
                clientId,
            ).singleOrNull()

    fun bindServiceClient(
        clientId: UUID,
        servicePrincipalId: UUID,
    ): Int =
        jdbc.update(
            """
            INSERT INTO business_auth.service_mappings
                (client_id, client_kind, service_principal_id, principal_kind, revision)
            VALUES (?, 'confidential', ?, 'service', 1)
            ON CONFLICT (client_id) DO UPDATE
               SET service_principal_id = EXCLUDED.service_principal_id,
                   revision = business_auth.service_mappings.revision + 1,
                   updated_at = clock_timestamp()
            """,
            clientId,
            servicePrincipalId,
        )

    fun upsertDatasourceBinding(
        id: UUID,
        workspaceId: UUID,
        logicalName: String,
        physicalDatasourceName: String,
        status: String = "ACTIVE",
    ): BusinessDatasourceBindingRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.datasource_bindings
                        (id, workspace_id, logical_name, physical_datasource_name, status, revision)
                    VALUES (?, ?, ?, ?, ?, 1)
                    ON CONFLICT (workspace_id, logical_name) DO UPDATE
                       SET physical_datasource_name = EXCLUDED.physical_datasource_name,
                           status = EXCLUDED.status,
                           revision = business_auth.datasource_bindings.revision + 1,
                           updated_at = clock_timestamp()
                    RETURNING id, workspace_id, logical_name, physical_datasource_name, status, revision
                    """,
                    DATASOURCE_BINDING_MAPPER,
                    id,
                    workspaceId,
                    logicalName,
                    physicalDatasourceName,
                    status,
                ).singleOrNull(),
        )

    @Suppress("LongParameterList")
    fun insertSession(
        sid: UUID,
        clientId: UUID,
        subjectPrincipalId: UUID,
        actorPrincipalId: UUID?,
        selectedAssignmentId: UUID?,
        restoreEpoch: Long,
        expiresAt: Instant,
    ): BusinessSessionRow {
        val actorKind = "human".takeIf { actorPrincipalId != null }
        return requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.sessions
                        (sid, client_id, subject_principal_id, subject_kind, actor_principal_id, actor_kind,
                         selected_assignment_id, session_revision, context_revision, restore_epoch, state, expires_at)
                    VALUES (?, ?, ?, 'human', ?, ?, ?, 1, 1, ?, 'ACTIVE', ?)
                    RETURNING sid, client_id, subject_principal_id, actor_principal_id, selected_assignment_id,
                              session_revision, context_revision, restore_epoch, state, expires_at
                    """,
                    SESSION_MAPPER,
                    sid,
                    clientId,
                    subjectPrincipalId,
                    actorPrincipalId,
                    actorKind,
                    selectedAssignmentId,
                    restoreEpoch,
                    Timestamp.from(expiresAt),
                ).singleOrNull(),
        )
    }

    fun findSession(sid: UUID): BusinessSessionRow? =
        jdbc
            .query(
                """
                SELECT sid, client_id, subject_principal_id, actor_principal_id, selected_assignment_id,
                       session_revision, context_revision, restore_epoch, state, expires_at
                  FROM business_auth.sessions
                 WHERE sid = ?
                """,
                SESSION_MAPPER,
                sid,
            ).singleOrNull()

    /** Ends every active session in which the principal is the subject or the actor. */
    fun endSessionsOfPrincipal(principalId: UUID): Int =
        endSessions("(s.subject_principal_id = ? OR s.actor_principal_id = ?)", principalId, principalId)

    /** Ends every active session that selects the assignment. */
    fun endSessionsOfAssignment(assignmentId: UUID): Int = endSessions("s.selected_assignment_id = ?", assignmentId)

    /** Ends every active session on the client. */
    fun endSessionsOfClient(clientId: UUID): Int = endSessions("s.client_id = ?", clientId)

    /** Ends the principal's active sessions on one client. */
    fun endSessionsOfPrincipalOnClient(
        principalId: UUID,
        clientId: UUID,
    ): Int =
        endSessions(
            "(s.subject_principal_id = ? OR s.actor_principal_id = ?) AND s.client_id = ?",
            principalId,
            principalId,
            clientId,
        )

    /** Ends the principal's sessions on this client after its last active admission ends. */
    fun endSessionsWithoutActiveAdmission(
        principalId: UUID,
        clientId: UUID,
    ): Int =
        endSessions(
            """
            (s.subject_principal_id = ? OR s.actor_principal_id = ?) AND s.client_id = ?
            AND NOT EXISTS (
                SELECT 1 FROM business_auth.client_admissions a
                 WHERE a.principal_id = ? AND a.client_id = s.client_id AND a.status = 'ACTIVE'
            )
            """.trimIndent(),
            principalId,
            principalId,
            clientId,
            principalId,
        )

    /** Ends the principal's active sessions whose selected assignment is scoped to the tenant. */
    fun endSessionsOfPrincipalInTenant(
        principalId: UUID,
        tenantId: UUID,
    ): Int =
        endSessions(
            "(s.subject_principal_id = ? OR s.actor_principal_id = ?) AND $SELECTED_IN_TENANT",
            principalId,
            principalId,
            tenantId,
        )

    /** Ends every active session whose selected assignment is scoped to the tenant. */
    fun endSessionsInTenant(tenantId: UUID): Int = endSessions(SELECTED_IN_TENANT, tenantId)

    /** Ends every active session whose selected assignment is of the role. */
    fun endSessionsOfRole(
        roleNamespace: String,
        roleId: UUID,
    ): Int =
        endSessions(
            "EXISTS (SELECT 1 FROM business_auth.assignments a WHERE a.id = s.selected_assignment_id " +
                "AND a.role_namespace = ? AND a.role_id = ?)",
            roleNamespace,
            roleId,
        )

    /** Locks the matching sessions in id order, then ends them; [condition] is one of this class's fixed fragments. */
    private fun endSessions(
        condition: String,
        vararg arguments: Any,
    ): Int =
        jdbc.update(
            """
            UPDATE business_auth.sessions
               SET state = 'REVOKED', session_revision = session_revision + 1, updated_at = clock_timestamp(),
                   $ENDED_AT
             WHERE sid IN (
                   SELECT s.sid FROM business_auth.sessions s
                    WHERE s.state IN ($LIVE_SESSION_STATES) AND $condition
                    ORDER BY s.sid
                      FOR UPDATE
             )
            """,
            *arguments,
        )

    fun revokeAllActiveSessions(): Int =
        jdbc.update(
            """
            UPDATE business_auth.sessions
               SET state = 'REVOKED', session_revision = session_revision + 1, updated_at = clock_timestamp(),
                   $ENDED_AT
             WHERE state IN ($LIVE_SESSION_STATES)
            """,
        )

    private companion object {
        /** Every state a session can still be used in. A closing statement that lists fewer leaves a session behind (#1239). */
        const val LIVE_SESSION_STATES = "'UNBOUND', 'NO_ACCESS', 'CHOOSING', 'ACTIVE', 'ACTING', 'PENDING_TRANSITION'"

        /** A closed protocol session records when it ended; a session older than Business V7 has no such column value. */
        const val ENDED_AT = "ended_at = CASE WHEN protocol THEN clock_timestamp() ELSE ended_at END"

        const val SELECTED_IN_TENANT =
            "EXISTS (SELECT 1 FROM business_auth.assignments a WHERE a.id = s.selected_assignment_id AND a.tenant_id = ?)"

        val PRINCIPAL_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessPrincipalRow(
                    id = rs.getObject("id", UUID::class.java),
                    kind = rs.getString("kind"),
                    status = rs.getString("status"),
                    ownerPrincipalId = rs.getObject("owner_principal_id", UUID::class.java),
                    revision = rs.getLong("revision"),
                )
            }

        val IDENTITY_LINK_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessIdentityLinkRow(
                    id = rs.getObject("id", UUID::class.java),
                    principalId = rs.getObject("principal_id", UUID::class.java),
                    issuer = rs.getString("issuer"),
                    subject = rs.getString("subject"),
                    status = rs.getString("status"),
                    revision = rs.getLong("revision"),
                    sourceRevision = rs.getLong("source_revision"),
                    revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    authBindingId = rs.getObject("auth_binding_id", UUID::class.java),
                )
            }

        val IDENTITY_LINK_INTENT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessIdentityLinkIntentRow(
                    id = rs.getObject("id", UUID::class.java),
                    principalId = rs.getObject("principal_id", UUID::class.java),
                    issuer = rs.getString("issuer"),
                    subject = rs.getString("subject"),
                    status = rs.getString("status"),
                    revision = rs.getLong("revision"),
                    sourceRevision = rs.getLong("source_revision"),
                    revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                )
            }

        val IDENTITY_LINK_ATTEMPT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessIdentityLinkAttemptRow(
                    attemptId = rs.getObject("attempt_id", UUID::class.java),
                    linkId = rs.getObject("link_id", UUID::class.java),
                    principalId = rs.getObject("principal_id", UUID::class.java),
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    providerRevision = rs.getLong("provider_revision"),
                    authIdentityId = rs.getObject("auth_identity_id", UUID::class.java),
                    authBindingId = rs.getObject("auth_binding_id", UUID::class.java),
                    generation = rs.getLong("generation"),
                    state = rs.getString("state"),
                    domainReceiptId = rs.getString("domain_receipt_id"),
                    expectedPinsJson = rs.getString("expected_pins_json"),
                )
            }

        val MEMBERSHIP_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessMembershipRow(
                    id = rs.getObject("id", UUID::class.java),
                    tenantId = rs.getObject("tenant_id", UUID::class.java),
                    principalId = rs.getObject("principal_id", UUID::class.java),
                    status = rs.getString("status"),
                    validFrom = rs.getTimestamp("valid_from").toInstant(),
                    validUntil = rs.getTimestamp("valid_until")?.toInstant(),
                    revision = rs.getLong("revision"),
                )
            }

        const val CLIENT_COLUMNS =
            "id, code, display_name, kind, state, enabled, pkce_method, token_endpoint_auth_method, " +
                "browser_origin, default_audience, revision, revoked_at"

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

        val CLIENT_ADMISSION_MAPPER =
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

        val DATASOURCE_BINDING_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessDatasourceBindingRow(
                    id = rs.getObject("id", UUID::class.java),
                    workspaceId = rs.getObject("workspace_id", UUID::class.java),
                    logicalName = rs.getString("logical_name"),
                    physicalDatasourceName = rs.getString("physical_datasource_name"),
                    status = rs.getString("status"),
                    revision = rs.getLong("revision"),
                )
            }

        val SESSION_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessSessionRow(
                    sid = rs.getObject("sid", UUID::class.java),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    subjectPrincipalId = rs.getObject("subject_principal_id", UUID::class.java),
                    actorPrincipalId = rs.getObject("actor_principal_id", UUID::class.java),
                    selectedAssignmentId = rs.getObject("selected_assignment_id", UUID::class.java),
                    sessionRevision = rs.getLong("session_revision"),
                    contextRevision = rs.getLong("context_revision"),
                    restoreEpoch = rs.getLong("restore_epoch"),
                    state = rs.getString("state"),
                    expiresAt = rs.getTimestamp("expires_at").toInstant(),
                )
            }
    }
}
