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
@Suppress("TooManyFunctions")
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
                SELECT id, principal_id, issuer, subject, status, revision, source_revision, revoked_at
                  FROM business_auth.identity_links
                 WHERE issuer = ? AND subject = ?
                """,
                IDENTITY_LINK_MAPPER,
                issuer,
                subject,
            ).singleOrNull()

    fun findIdentityLinkForUpdate(linkId: UUID): BusinessIdentityLinkRow? =
        jdbc
            .query(
                """
                SELECT id, principal_id, issuer, subject, status, revision, source_revision, revoked_at
                  FROM business_auth.identity_links
                 WHERE id = ?
                   FOR UPDATE
                """,
                IDENTITY_LINK_MAPPER,
                linkId,
            ).singleOrNull()

    fun insertIdentityLink(
        id: UUID,
        principalId: UUID,
        issuer: String,
        subject: String,
        status: String = "PENDING",
        sourceRevision: Long = 1L,
    ): BusinessIdentityLinkRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.identity_links
                        (id, principal_id, principal_kind, issuer, subject, status, revision, source_revision)
                    VALUES (?, ?, 'human', ?, ?, ?, 1, ?)
                    RETURNING id, principal_id, issuer, subject, status, revision, source_revision, revoked_at
                    """,
                    IDENTITY_LINK_MAPPER,
                    id,
                    principalId,
                    issuer,
                    subject,
                    status,
                    sourceRevision,
                ).singleOrNull(),
        )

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
                RETURNING id, principal_id, issuer, subject, status, revision, source_revision, revoked_at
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
                RETURNING id, principal_id, issuer, subject, status, revision, source_revision, revoked_at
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
                "SELECT id, code, kind, enabled, revision FROM business_auth.clients WHERE id = ?",
                CLIENT_MAPPER,
                clientId,
            ).singleOrNull()

    fun insertClient(
        id: UUID,
        code: String,
        kind: String,
    ): BusinessClientRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.clients (id, code, kind, enabled, revision)
                    VALUES (?, ?, ?, TRUE, 1)
                    RETURNING id, code, kind, enabled, revision
                    """,
                    CLIENT_MAPPER,
                    id,
                    code,
                    kind,
                ).singleOrNull(),
        )

    fun updateClientEnabled(
        clientId: UUID,
        enabled: Boolean,
    ): BusinessClientRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.clients
                   SET enabled = ?, revision = revision + 1, updated_at = clock_timestamp()
                 WHERE id = ?
                RETURNING id, code, kind, enabled, revision
                """,
                CLIENT_MAPPER,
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
                        (id, client_id, principal_id, audience, status, revision)
                    VALUES (?, ?, ?, ?, ?, 1)
                    ON CONFLICT (client_id, principal_id, audience) DO UPDATE
                       SET status = EXCLUDED.status,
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
                ).singleOrNull(),
        )

    fun findServiceMappingByClient(clientId: UUID): BusinessServiceMappingRow? =
        jdbc
            .query(
                """
                SELECT sm.client_id, sm.service_principal_id, c.code AS client_code,
                       c.enabled AS client_enabled, p.status AS principal_status, p.owner_principal_id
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
    ): BusinessDatasourceBindingRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.datasource_bindings
                        (id, workspace_id, logical_name, physical_datasource_name, status, revision)
                    VALUES (?, ?, ?, ?, 'ACTIVE', 1)
                    ON CONFLICT (workspace_id, logical_name) DO UPDATE
                       SET physical_datasource_name = EXCLUDED.physical_datasource_name,
                           status = 'ACTIVE',
                           revision = business_auth.datasource_bindings.revision + 1,
                           updated_at = clock_timestamp()
                    RETURNING id, workspace_id, logical_name, physical_datasource_name, status, revision
                    """,
                    DATASOURCE_BINDING_MAPPER,
                    id,
                    workspaceId,
                    logicalName,
                    physicalDatasourceName,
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

    fun listActiveSessionsBySubjectOrActor(principalId: UUID): List<BusinessSessionRow> =
        jdbc.query(
            """
            SELECT sid, client_id, subject_principal_id, actor_principal_id, selected_assignment_id,
                   session_revision, context_revision, restore_epoch, state, expires_at
              FROM business_auth.sessions
             WHERE state IN ('ACTIVE', 'PENDING_TRANSITION')
               AND (subject_principal_id = ? OR actor_principal_id = ?)
             ORDER BY sid
            """,
            SESSION_MAPPER,
            principalId,
            principalId,
        )

    fun listActiveSessionsByAssignment(assignmentId: UUID): List<BusinessSessionRow> =
        jdbc.query(
            """
            SELECT sid, client_id, subject_principal_id, actor_principal_id, selected_assignment_id,
                   session_revision, context_revision, restore_epoch, state, expires_at
              FROM business_auth.sessions
             WHERE state IN ('ACTIVE', 'PENDING_TRANSITION') AND selected_assignment_id = ?
             ORDER BY sid
            """,
            SESSION_MAPPER,
            assignmentId,
        )

    fun listActiveSessionsByClient(clientId: UUID): List<BusinessSessionRow> =
        jdbc.query(
            """
            SELECT sid, client_id, subject_principal_id, actor_principal_id, selected_assignment_id,
                   session_revision, context_revision, restore_epoch, state, expires_at
              FROM business_auth.sessions
             WHERE state IN ('ACTIVE', 'PENDING_TRANSITION') AND client_id = ?
             ORDER BY sid
            """,
            SESSION_MAPPER,
            clientId,
        )

    fun revokeSessionsByIds(sids: Collection<UUID>): Int {
        val sorted = sids.distinct().sortedBy { it.toString() }
        if (sorted.isEmpty()) return 0
        val placeholders = sorted.joinToString(",") { "?" }
        return jdbc.update(
            """
            UPDATE business_auth.sessions
               SET state = 'REVOKED', session_revision = session_revision + 1, updated_at = clock_timestamp()
             WHERE sid IN ($placeholders) AND state IN ('ACTIVE', 'PENDING_TRANSITION')
            """,
        ) { ps -> sorted.forEachIndexed { idx, id -> ps.setObject(idx + 1, id) } }
    }

    fun revokeAllActiveSessions(): Int =
        jdbc.update(
            """
            UPDATE business_auth.sessions
               SET state = 'REVOKED', session_revision = session_revision + 1, updated_at = clock_timestamp()
             WHERE state IN ('ACTIVE', 'PENDING_TRANSITION')
            """,
        )

    private companion object {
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

        val CLIENT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessClientRow(
                    id = rs.getObject("id", UUID::class.java),
                    code = rs.getString("code"),
                    kind = rs.getString("kind"),
                    enabled = rs.getBoolean("enabled"),
                    revision = rs.getLong("revision"),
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
