package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * JDBC repository for `business_auth.assignments` and live primary-DB grant resolution (#1292).
 */
@Suppress("TooManyFunctions")
class BusinessGrantRepository(
    private val jdbc: JdbcTemplate,
    private val installationRepo: BusinessInstallationRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val customRoleRepo: BusinessCustomRoleRepository,
) {
    fun findAssignment(assignmentId: UUID): BusinessAssignmentRow? =
        jdbc
            .query(
                """
                SELECT id, principal_id, role_namespace, role_id, custom_role_version, scope, tenant_id,
                       status, provenance, grant_revision, source_revision, valid_from, valid_until, revoked_at
                  FROM business_auth.assignments
                 WHERE id = ?
                """,
                ASSIGNMENT_MAPPER,
                assignmentId,
            ).singleOrNull()

    fun findAssignmentForUpdate(assignmentId: UUID): BusinessAssignmentRow? =
        jdbc
            .query(
                """
                SELECT id, principal_id, role_namespace, role_id, custom_role_version, scope, tenant_id,
                       status, provenance, grant_revision, source_revision, valid_from, valid_until, revoked_at
                  FROM business_auth.assignments
                 WHERE id = ?
                   FOR UPDATE
                """,
                ASSIGNMENT_MAPPER,
                assignmentId,
            ).singleOrNull()

    fun listActiveAssignmentsForPrincipalRoleScope(
        principalId: UUID,
        roleNamespace: String,
        roleId: UUID,
        scope: String,
        tenantId: UUID?,
    ): List<BusinessAssignmentRow> =
        jdbc.query(
            """
            SELECT id, principal_id, role_namespace, role_id, custom_role_version, scope, tenant_id,
                   status, provenance, grant_revision, source_revision, valid_from, valid_until, revoked_at
              FROM business_auth.assignments
             WHERE principal_id = ?
               AND role_namespace = ?
               AND role_id = ?
               AND scope = ?
               AND tenant_id IS NOT DISTINCT FROM ?
               AND status = 'ACTIVE'
             ORDER BY valid_from, id
            """,
            ASSIGNMENT_MAPPER,
            principalId,
            roleNamespace,
            roleId,
            scope,
            tenantId,
        )

    fun listActiveAssignmentsForPrincipal(principalId: UUID): List<BusinessAssignmentRow> =
        jdbc.query(
            """
            SELECT id, principal_id, role_namespace, role_id, custom_role_version, scope, tenant_id,
                   status, provenance, grant_revision, source_revision, valid_from, valid_until, revoked_at
              FROM business_auth.assignments
             WHERE principal_id = ? AND status = 'ACTIVE'
             ORDER BY id
            """,
            ASSIGNMENT_MAPPER,
            principalId,
        )

    fun listActiveBusinessAdminAssignments(): List<BusinessAssignmentRow> =
        jdbc.query(
            """
            SELECT a.id, a.principal_id, a.role_namespace, a.role_id, a.custom_role_version, a.scope, a.tenant_id,
                   a.status, a.provenance, a.grant_revision, a.source_revision, a.valid_from, a.valid_until, a.revoked_at
              FROM business_auth.assignments a
              JOIN business_auth.principals p ON p.id = a.principal_id
             WHERE a.role_namespace = 'standard'
               AND a.role_id = ?
               AND a.scope = 'business'
               AND a.status = 'ACTIVE'
               AND p.status = 'ACTIVE'
               AND p.kind = 'human'
             ORDER BY a.id
            """,
            ASSIGNMENT_MAPPER,
            BusinessSeedConstants.ADMIN_ROLE_ID,
        )

    fun countActiveAssignmentsInNonDefaultTenants(): Long =
        requireNotNull(
            jdbc.queryForObject(
                """
                SELECT count(*)
                  FROM business_auth.assignments a
                  JOIN business_auth.tenants t ON t.id = a.tenant_id
                 WHERE NOT t.is_default AND a.status = 'ACTIVE'
                """,
                Long::class.java,
            ),
        )

    fun listActiveAssignmentsByRole(
        roleNamespace: String,
        roleId: UUID,
    ): List<BusinessAssignmentRow> =
        jdbc.query(
            """
            SELECT id, principal_id, role_namespace, role_id, custom_role_version, scope, tenant_id,
                   status, provenance, grant_revision, source_revision, valid_from, valid_until, revoked_at
              FROM business_auth.assignments
             WHERE role_namespace = ? AND role_id = ? AND status = 'ACTIVE'
             ORDER BY id
            """,
            ASSIGNMENT_MAPPER,
            roleNamespace,
            roleId,
        )

    @Suppress("LongParameterList")
    fun insertAssignment(
        id: UUID,
        principalId: UUID,
        roleNamespace: String,
        roleId: UUID,
        customRoleVersion: Int?,
        scope: String,
        tenantId: UUID?,
        provenance: String,
        validFrom: Instant,
        validUntil: Instant?,
        sourceRevision: Long = 1L,
    ): BusinessAssignmentRow {
        val stdId = roleId.takeIf { roleNamespace == "standard" }
        val customId = roleId.takeIf { roleNamespace == "custom" }
        return requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.assignments
                        (id, principal_id, role_namespace, role_id, standard_role_id, custom_role_id,
                         custom_role_version, scope, tenant_id, status, provenance, grant_revision,
                         source_revision, valid_from, valid_until)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, 1, ?, ?, ?)
                    RETURNING id, principal_id, role_namespace, role_id, custom_role_version, scope, tenant_id,
                              status, provenance, grant_revision, source_revision, valid_from, valid_until, revoked_at
                    """,
                    ASSIGNMENT_MAPPER,
                    id,
                    principalId,
                    roleNamespace,
                    roleId,
                    stdId,
                    customId,
                    customRoleVersion,
                    scope,
                    tenantId,
                    provenance,
                    sourceRevision,
                    Timestamp.from(validFrom),
                    validUntil?.let(Timestamp::from),
                ).singleOrNull(),
        )
    }

    fun updateAssignmentStatus(
        assignmentId: UUID,
        status: String,
        sourceRevision: Long,
        reason: String,
    ): BusinessAssignmentRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.assignments
                   SET status = ?,
                       grant_revision = grant_revision + 1,
                       source_revision = GREATEST(source_revision, ?),
                       revoked_at = CASE WHEN ? = 'REVOKED' THEN COALESCE(revoked_at, clock_timestamp()) ELSE NULL END,
                       revoked_reason = CASE WHEN ? = 'REVOKED' THEN ? ELSE revoked_reason END,
                       updated_at = clock_timestamp()
                 WHERE id = ?
                RETURNING id, principal_id, role_namespace, role_id, custom_role_version, scope, tenant_id,
                          status, provenance, grant_revision, source_revision, valid_from, valid_until, revoked_at
                """,
                ASSIGNMENT_MAPPER,
                status,
                sourceRevision,
                status,
                status,
                reason,
                assignmentId,
            ).singleOrNull()

    /** Reads live authority snapshot evaluated at primary DB time (`clock_timestamp()`). */
    @Suppress("LongParameterList")
    fun lookupGrantSnapshot(
        principalId: UUID,
        clientId: UUID,
        audience: String,
        assignmentId: UUID,
        actorPrincipalId: UUID? = null,
        actorAssignmentId: UUID? = null,
    ): BusinessGrantLookupRow? {
        val installation = installationRepo.findInstallation() ?: return null
        val evaluatedAt = installationRepo.currentDbTime()
        val principal = identityRepo.findPrincipal(principalId)
        val actor = actorPrincipalId?.let(identityRepo::findPrincipal)
        val actorAssignment = actorAssignmentId?.let(::findAssignment)
        val client = identityRepo.findClient(clientId)
        val admission = identityRepo.findClientAdmission(clientId, principalId, audience)
        val assignment = findAssignment(assignmentId)
        val membership = assignment?.tenantId?.let { identityRepo.findMembership(it, principalId) }
        val (roleActiveVersion, customRoleStatus) = resolveRoleVersionState(assignment)
        val generations = assignment?.let { customRoleRepo.findRoleGeneration(it.roleNamespace, it.roleId) }
        return BusinessGrantLookupRow(
            installation = installation,
            principal = principal,
            actor = actor,
            actorAssignment = actorAssignment,
            membership = membership,
            client = client,
            admission = admission,
            assignment = assignment,
            roleActiveVersion = roleActiveVersion,
            customRoleStatus = customRoleStatus,
            generations = generations,
            evaluatedAt = evaluatedAt,
        )
    }

    private fun resolveRoleVersionState(assignment: BusinessAssignmentRow?): Pair<Int?, String?> {
        if (assignment == null) return null to null
        return if (assignment.roleNamespace == "standard") {
            val active =
                jdbc
                    .query(
                        """
                        SELECT selected_version FROM business_auth.active_manifest
                         WHERE kind = 'standard_role' AND definition_id = ?
                        """,
                        { rs, _ -> rs.getInt(1) },
                        assignment.roleId,
                    ).singleOrNull()
            active to null
        } else {
            val row =
                jdbc
                    .query(
                        "SELECT active_version, status FROM business_auth.custom_roles WHERE id = ?",
                        { rs, _ ->
                            (rs.getObject("active_version")?.let { (it as Number).toInt() }) to rs.getString("status")
                        },
                        assignment.roleId,
                    ).singleOrNull()
            val status = row?.second
            val pinned = assignment.customRoleVersion
            pinned to status
        }
    }

    private companion object {
        val ASSIGNMENT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessAssignmentRow(
                    id = rs.getObject("id", UUID::class.java),
                    principalId = rs.getObject("principal_id", UUID::class.java),
                    roleNamespace = rs.getString("role_namespace"),
                    roleId = rs.getObject("role_id", UUID::class.java),
                    customRoleVersion = rs.getObject("custom_role_version")?.let { (it as Number).toInt() },
                    scope = rs.getString("scope"),
                    tenantId = rs.getObject("tenant_id", UUID::class.java),
                    status = rs.getString("status"),
                    provenance = rs.getString("provenance"),
                    grantRevision = rs.getLong("grant_revision"),
                    sourceRevision = rs.getLong("source_revision"),
                    validFrom = rs.getTimestamp("valid_from").toInstant(),
                    validUntil = rs.getTimestamp("valid_until")?.toInstant(),
                    revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                )
            }
    }
}
