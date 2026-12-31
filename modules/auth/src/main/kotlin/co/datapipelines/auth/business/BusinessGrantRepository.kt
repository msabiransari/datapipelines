package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * JDBC repository for `business_auth.assignments`: live grant resolution, the caller's conferring assignments and the
 * one definition of a usable administrator (#1292). Every "is it valid now" question is answered by the primary's
 * `clock_timestamp()` inside the statement that asks it.
 */
@Suppress("TooManyFunctions")
class BusinessGrantRepository(
    private val jdbc: JdbcTemplate,
) {
    fun findAssignment(assignmentId: UUID): BusinessAssignmentRow? =
        jdbc
            .query("SELECT $COLUMNS FROM business_auth.assignments a WHERE a.id = ?", ASSIGNMENT_MAPPER, assignmentId)
            .singleOrNull()

    fun findAssignmentForUpdate(assignmentId: UUID): BusinessAssignmentRow? =
        jdbc
            .query("SELECT $COLUMNS FROM business_auth.assignments a WHERE a.id = ? FOR UPDATE", ASSIGNMENT_MAPPER, assignmentId)
            .singleOrNull()

    fun listActiveAssignmentsForPrincipalRoleScope(
        principalId: UUID,
        roleNamespace: String,
        roleId: UUID,
        scope: String,
        tenantId: UUID?,
    ): List<BusinessAssignmentRow> =
        jdbc.query(
            """
            SELECT $COLUMNS
              FROM business_auth.assignments a
             WHERE $SAME_GRANT AND a.status = 'ACTIVE'
             ORDER BY a.valid_from, a.id
            """,
            ASSIGNMENT_MAPPER,
            principalId,
            roleNamespace,
            roleId,
            scope,
            tenantId,
        )

    /** The highest source revision at which this principal, role and scope was ever revoked or disabled; null when never. */
    fun findHighestEndedSourceRevision(
        principalId: UUID,
        roleNamespace: String,
        roleId: UUID,
        scope: String,
        tenantId: UUID?,
    ): Long? =
        jdbc.queryForObject(
            "SELECT max(a.source_revision) FROM business_auth.assignments a WHERE $SAME_GRANT AND a.status <> 'ACTIVE'",
            Long::class.javaObjectType,
            principalId,
            roleNamespace,
            roleId,
            scope,
            tenantId,
        )

    /**
     * Every built-in assignment that could still make somebody an administrator, now or later: active, at Business
     * scope and held by an active human, whatever its interval. The last-administrator rule checks the intervals.
     */
    fun listBuiltInAssignments(): List<BusinessAssignmentRow> =
        jdbc.query("$BUILT_IN_SELECT ORDER BY a.id", ASSIGNMENT_MAPPER, BusinessSeedConstants.ADMIN_ROLE_ID)

    /**
     * The usable administrators at database time: an active human with an active built-in assignment at Business scope
     * whose interval contains `clock_timestamp()`. Setup, recovery, confirmation and the commands only an administrator
     * may run all ask this one query.
     */
    fun listUsableAdministrators(): List<BusinessAssignmentRow> =
        jdbc.query(
            "$BUILT_IN_SELECT AND ${isCurrent("a")} ORDER BY a.id",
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
            SELECT $COLUMNS
              FROM business_auth.assignments a
             WHERE a.role_namespace = ? AND a.role_id = ? AND a.status = 'ACTIVE'
             ORDER BY a.id
            """,
            ASSIGNMENT_MAPPER,
            roleNamespace,
            roleId,
        )

    /**
     * The assignments of [principalId] that confer [permissionCode] at database time, each one alone satisfying every
     * condition: active and in date, held by an active principal (a service also by its active human owner), of a role
     * whose active version pins the permission, and, when it is scoped to a tenant, with that tenant active and the
     * principal's membership in it current.
     */
    fun findConferringAssignments(
        principalId: UUID,
        permissionCode: String,
    ): List<BusinessAssignmentRow> =
        jdbc.query(
            """
            SELECT $COLUMNS
              FROM business_auth.assignments a
              JOIN business_auth.principals p ON p.id = a.principal_id
              LEFT JOIN business_auth.principals o ON o.id = p.owner_principal_id
             WHERE a.principal_id = ?
               AND NOT ${tenantConflictOf("a")}
               AND a.status = 'ACTIVE'
               AND ${isCurrent("a")}
               AND p.status = 'ACTIVE'
               AND (p.kind = 'human' OR (o.kind = 'human' AND o.status = 'ACTIVE'))
               AND ${tenantUsable("a")}
               AND EXISTS (
                   SELECT 1
                     FROM business_auth.permissions pm
                    WHERE pm.code = ?
                      AND pm.retired_at IS NULL
                      AND (
                          EXISTS (
                              SELECT 1 FROM business_auth.role_permissions rp
                               WHERE a.role_namespace = 'standard'
                                 AND rp.role_id = a.role_id
                                 AND rp.role_version = ${usableRoleVersion("a")}
                                 AND rp.permission_id = pm.id
                          )
                          OR EXISTS (
                              SELECT 1 FROM business_auth.custom_role_permissions crp
                               WHERE a.role_namespace = 'custom'
                                 AND crp.custom_role_id = a.role_id
                                 AND crp.custom_role_version = ${usableRoleVersion("a")}
                                 AND crp.permission_id = pm.id
                          )
                      )
               )
             ORDER BY a.scope, a.valid_until DESC NULLS FIRST, a.id
            """,
            ASSIGNMENT_MAPPER,
            principalId,
            permissionCode,
        )

    /** Whether an active, unexpired grant pins a privileged or non-delegable permission, including future grants. */
    fun isPrivilegedPrincipal(principalId: UUID): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS (
                SELECT 1 FROM business_auth.assignments a
                JOIN LATERAL (
                    SELECT rp.permission_id, rp.permission_version
                      FROM business_auth.role_permissions rp
                     WHERE a.role_namespace = 'standard'
                       AND rp.role_id = a.role_id AND rp.role_version = ${usableRoleVersion("a")}
                    UNION ALL
                    SELECT rp.permission_id, rp.permission_version
                      FROM business_auth.custom_role_permissions rp
                     WHERE a.role_namespace = 'custom'
                       AND rp.custom_role_id = a.role_id AND rp.custom_role_version = ${usableRoleVersion("a")}
                ) pins ON TRUE
                JOIN business_auth.permissions p ON p.id = pins.permission_id
                JOIN business_auth.permission_versions pv ON pv.permission_id = p.id AND pv.version = pins.permission_version
                WHERE a.principal_id = ? AND a.status = 'ACTIVE'
                  AND (a.valid_until IS NULL OR a.valid_until > clock_timestamp())
                  AND p.retired_at IS NULL AND (pv.privileged OR NOT pv.delegable)
            )
            """,
            Boolean::class.javaObjectType,
            principalId,
        ) == true

    /** One assignment and whether its interval, tenant, membership and role hold at database time; null for an unknown id. */
    fun findAssignmentUsability(assignmentId: UUID): BusinessAssignmentUsabilityRow? =
        jdbc
            .query(
                """
                SELECT $COLUMNS,
                       ${tenantConflictOf("a")} AS tenant_assignment_conflict,
                       a.valid_from <= clock_timestamp() AS started,
                       COALESCE(a.valid_until <= clock_timestamp(), FALSE) AS ended,
                       (a.scope = 'business' OR COALESCE(t.status = 'ACTIVE', FALSE)) AS tenant_active,
                       (a.scope = 'business' OR COALESCE(m.status = 'ACTIVE' AND ${isCurrent("m")}, FALSE)) AS membership_current,
                       ${usableRoleVersion("a")} IS NOT NULL AS role_usable
                  FROM business_auth.assignments a
                  LEFT JOIN business_auth.tenants t ON t.id = a.tenant_id
                  LEFT JOIN business_auth.memberships m ON m.tenant_id = a.tenant_id AND m.principal_id = a.principal_id
                 WHERE a.id = ?
                """,
                { rs, row ->
                    val conflict = rs.getBoolean("tenant_assignment_conflict")
                    BusinessAssignmentUsabilityRow(
                        assignment = requireNotNull(ASSIGNMENT_MAPPER.mapRow(rs, row)),
                        started = rs.getBoolean("started"),
                        ended = rs.getBoolean("ended"),
                        tenantActive = rs.getBoolean("tenant_active"),
                        membershipCurrent = rs.getBoolean("membership_current"),
                        roleUsable = !conflict && rs.getBoolean("role_usable"),
                        tenantAssignmentConflict = conflict,
                    )
                },
                assignmentId,
            ).singleOrNull()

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
    ): BusinessAssignmentRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.assignments AS a
                        (id, principal_id, principal_kind, role_namespace, role_id, standard_role_id, custom_role_id,
                         custom_role_version, scope, tenant_id, status, provenance, grant_revision,
                         source_revision, valid_from, valid_until)
                    SELECT ?, p.id, p.kind, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, 1, ?, ?, ?
                      FROM business_auth.principals p WHERE p.id = ?
                    RETURNING $COLUMNS
                    """,
                    ASSIGNMENT_MAPPER,
                    id,
                    roleNamespace,
                    roleId,
                    roleId.takeIf { roleNamespace == "standard" },
                    roleId.takeIf { roleNamespace == "custom" },
                    customRoleVersion,
                    scope,
                    tenantId,
                    provenance,
                    sourceRevision,
                    Timestamp.from(validFrom),
                    validUntil?.let(Timestamp::from),
                    principalId,
                ).singleOrNull(),
        )

    fun updateAssignmentStatus(
        assignmentId: UUID,
        status: String,
        sourceRevision: Long,
        reason: String,
    ): BusinessAssignmentRow? =
        jdbc
            .query(
                """
                WITH changed AS (
                    UPDATE business_auth.assignments AS a
                       SET status = ?,
                           grant_revision = grant_revision + 1,
                           source_revision = GREATEST(source_revision, ?),
                           revoked_at = CASE WHEN ? = 'REVOKED' THEN COALESCE(revoked_at, clock_timestamp()) ELSE NULL END,
                           revoked_reason = CASE WHEN ? = 'REVOKED' THEN ? ELSE revoked_reason END,
                           updated_at = clock_timestamp()
                     WHERE id = ?
                    RETURNING $COLUMNS
                ), removed_member AS (
                    DELETE FROM business_auth.assignment_hold_members h USING changed c
                     WHERE h.assignment_id = c.hold_assignment_id AND h.principal_id = c.principal_id
                       AND h.tenant_id = c.tenant_id AND h.phase = 'active' AND c.status <> 'ACTIVE'
                )
                SELECT * FROM changed
                """,
                ASSIGNMENT_MAPPER,
                status,
                sourceRevision,
                status,
                status,
                reason,
                assignmentId,
            ).singleOrNull()

    /** Interval guards and settlement evidence share the same primary connection as the assignment writer. */
    val tenantAssignments = BusinessTenantAssignmentRepository(jdbc)

    /** Restore history local to the Business writer. */
    val assignmentRestore = BusinessAssignmentRestoreRepository(jdbc)

    /** The Business receipt and F02 close bindings read only under the canonical fence. */
    val assignmentCloses = BusinessAssignmentCloseRepository(jdbc)

    /** Restore-dependent held inventory completion work. */
    val holdRecovery = BusinessAssignmentHoldRecoveryRepository(jdbc)

    /** All ended human tenant predecessors whose stored intervals intersect the requested interval. */
    fun overlappingEndedTenantAssignments(
        principalId: UUID,
        tenantId: UUID,
        from: Instant,
        until: Instant?,
    ): List<BusinessAssignmentRow> =
        jdbc.query(
            """
            SELECT $COLUMNS FROM business_auth.assignments a
             WHERE a.principal_id = ? AND a.tenant_id = ? AND a.principal_kind = 'human' AND a.scope = 'tenant'
               AND a.status <> 'ACTIVE' AND tstzrange(a.valid_from, a.valid_until, '[)') && tstzrange(?, ?, '[)')
             ORDER BY a.id
            """,
            ASSIGNMENT_MAPPER,
            principalId,
            tenantId,
            Timestamp.from(from),
            until?.let(Timestamp::from),
        )

    /** Complete held inventory, including ended assignments whose active inventory key was removed. */
    fun heldTenantAssignments(pair: BusinessAssignmentHeldPair): List<BusinessAssignmentRow> =
        jdbc.query(
            """
            SELECT $COLUMNS FROM business_auth.assignments a
             WHERE a.principal_id = ? AND a.tenant_id = ? AND a.hold_assignment_id IS NOT NULL
             ORDER BY a.id
            """,
            ASSIGNMENT_MAPPER,
            pair.principalId,
            pair.tenantId,
        )

    /**
     * Everything one grant resolution needs, read by one statement on the calling connection, with time from the
     * primary. The assignment is bound to [principalId] and the actor's assignment to [actorPrincipalId], so somebody
     * else's assignment is indistinguishable from an unknown one. Null when the installation row is missing.
     */
    @Suppress("LongParameterList")
    fun lookupGrantSnapshot(
        principalId: UUID,
        clientId: UUID,
        audience: String,
        assignmentId: UUID,
        actorPrincipalId: UUID? = null,
        actorAssignmentId: UUID? = null,
    ): BusinessGrantLookupRow? =
        jdbc
            .query(
                GRANT_SNAPSHOT,
                BusinessGrantSnapshotMapper,
                principalId,
                clientId,
                audience,
                assignmentId,
                actorPrincipalId,
                actorAssignmentId,
            ).singleOrNull()

    /** Current human tenant authority, evaluated without a client or a selected assignment in one primary snapshot. */
    fun lookupTenantAssignment(
        principalId: UUID,
        tenantId: UUID,
    ): BusinessTenantAssignmentSnapshot? =
        jdbc
            .query(
                TENANT_SNAPSHOT,
                { rs, row ->
                    BusinessTenantAssignmentSnapshot(
                        serviceState = rs.getString("service_state"),
                        authorizationRevision = rs.getLong("authorization_revision"),
                        evaluatedAt = rs.getTimestamp("evaluated_at").toInstant(),
                        conflict = rs.getBoolean("tenant_assignment_conflict"),
                        assignment = rs.getObject("id", UUID::class.java)?.let { ASSIGNMENT_MAPPER.mapRow(rs, row) },
                        roleVersion = (rs.getObject("usable_role_version") as Number?)?.toInt(),
                    )
                },
                principalId,
                tenantId,
            ).singleOrNull()

    companion object {
        private const val COLUMNS =
            "a.id, a.principal_id, a.role_namespace, a.role_id, a.custom_role_version, a.scope, a.tenant_id, a.status, " +
                "a.provenance, a.grant_revision, a.source_revision, a.valid_from, a.valid_until, a.revoked_at, a.hold_assignment_id"

        private const val SAME_GRANT =
            "a.principal_id = ? AND a.role_namespace = ? AND a.role_id = ? AND a.scope = ? AND a.tenant_id IS NOT DISTINCT FROM ?"

        private const val BUILT_IN_SELECT =
            "SELECT $COLUMNS FROM business_auth.assignments a JOIN business_auth.principals p ON p.id = a.principal_id " +
                "WHERE a.role_namespace = 'standard' AND a.role_id = ? AND a.scope = 'business' AND a.status = 'ACTIVE' " +
                "AND p.status = 'ACTIVE' AND p.kind = 'human'"

        private fun isCurrent(
            alias: String,
            now: String = "(SELECT clock_timestamp())",
        ): String = "($alias.valid_from <= $now AND ($alias.valid_until IS NULL OR $now < $alias.valid_until))"

        private fun tenantUsable(
            alias: String,
            now: String = "(SELECT clock_timestamp())",
        ): String =
            """
            ($alias.scope = 'business' OR EXISTS (
                SELECT 1
                  FROM business_auth.tenants ut
                  JOIN business_auth.memberships um ON um.tenant_id = ut.id AND um.principal_id = $alias.principal_id
                 WHERE ut.id = $alias.tenant_id AND ut.status = 'ACTIVE' AND um.status = 'ACTIVE' AND ${isCurrent("um", now)}
            ))
            """

        private fun tenantConflictOf(alias: String): String =
            "COALESCE($alias.principal_kind = 'human' AND $alias.scope = 'tenant' " +
                "AND ${BusinessTenantAssignmentSql.conflict("$alias.principal_id", "$alias.tenant_id")}, FALSE)"

        /** The version a role resolves to now, or null when the role confers nothing (unselected, unreleased, retired, disabled). */
        private fun usableRoleVersion(alias: String): String =
            """
            (CASE WHEN $alias.role_namespace = 'standard' THEN (
                SELECT srv.version
                  FROM business_auth.active_manifest am
                  JOIN business_auth.standard_role_versions srv
                    ON srv.role_id = am.definition_id AND srv.version = am.selected_version
                  JOIN business_auth.standard_roles sr ON sr.id = srv.role_id
                 WHERE am.kind = 'standard_role' AND am.definition_id = $alias.role_id
                   AND srv.status = 'RELEASED' AND sr.retired_at IS NULL
            ) ELSE (
                SELECT crv.version
                  FROM business_auth.custom_roles cr
                  JOIN business_auth.custom_role_versions crv ON crv.custom_role_id = cr.id
                 WHERE cr.id = $alias.role_id AND crv.version = $alias.custom_role_version
                   AND cr.status = 'ACTIVE' AND crv.status = 'RELEASED'
            ) END)
            """

        private val GRANT_SNAPSHOT =
            """
            WITH req AS (
                SELECT ?::uuid AS principal_id, ?::uuid AS client_id, ?::text AS audience, ?::uuid AS assignment_id,
                       ?::uuid AS actor_principal_id, ?::uuid AS actor_assignment_id, clock_timestamp() AS evaluated_at
            )
            SELECT req.evaluated_at, i.service_state, i.restore_epoch, i.authorization_revision,
                   p.id AS p_id, p.kind AS p_kind, p.status AS p_status, p.owner_principal_id AS p_owner, p.revision AS p_revision,
                   COALESCE(o.kind = 'human' AND o.status = 'ACTIVE', FALSE) AS owner_active,
                   ap.id AS ap_id, ap.kind AS ap_kind, ap.status AS ap_status, ap.owner_principal_id AS ap_owner,
                   ap.revision AS ap_revision,
                   ${tenantConflictOf("aa")} AS actor_tenant_assignment_conflict,
                   COALESCE(aa.status = 'ACTIVE' AND ${isCurrent("aa", "req.evaluated_at")} AND ${tenantUsable("aa", "req.evaluated_at")}
                            AND ${usableRoleVersion("aa")} IS NOT NULL, FALSE) AS actor_assignment_usable,
                   COALESCE(c.enabled, FALSE) AS client_enabled,
                   ca.id AS ca_id, ca.client_id AS ca_client, ca.principal_id AS ca_principal, ca.audience AS ca_audience,
                   ca.status AS ca_status, ca.revision AS ca_revision,
                   $COLUMNS,
                   ${tenantConflictOf("a")} AS tenant_assignment_conflict,
                   COALESCE(a.status = 'ACTIVE' AND ${isCurrent("a", "req.evaluated_at")}, FALSE) AS assignment_current,
                   COALESCE(t.status = 'ACTIVE', FALSE) AS tenant_active,
                   m.id AS m_id, m.tenant_id AS m_tenant, m.principal_id AS m_principal, m.status AS m_status,
                   m.valid_from AS m_from, m.valid_until AS m_until, m.revision AS m_revision,
                   COALESCE(m.status = 'ACTIVE' AND ${isCurrent("m", "req.evaluated_at")}, FALSE) AS membership_current,
                   ${usableRoleVersion("a")} AS usable_role_version,
                   g.per_role_generation, g.eviction_generation
              FROM business_auth.installation i
             CROSS JOIN req
              LEFT JOIN business_auth.principals p ON p.id = req.principal_id
              LEFT JOIN business_auth.principals o ON o.id = p.owner_principal_id
              LEFT JOIN business_auth.principals ap ON ap.id = req.actor_principal_id
              LEFT JOIN business_auth.assignments aa
                ON aa.id = req.actor_assignment_id AND aa.principal_id = req.actor_principal_id
              LEFT JOIN business_auth.clients c ON c.id = req.client_id
              LEFT JOIN business_auth.client_admissions ca
                ON ca.client_id = req.client_id AND ca.principal_id = req.principal_id AND ca.audience = req.audience
              LEFT JOIN business_auth.assignments a ON a.id = req.assignment_id AND a.principal_id = req.principal_id
              LEFT JOIN business_auth.tenants t ON t.id = a.tenant_id
              LEFT JOIN business_auth.memberships m ON m.tenant_id = a.tenant_id AND m.principal_id = a.principal_id
              LEFT JOIN business_auth.role_generations g ON g.role_namespace = a.role_namespace AND g.role_id = a.role_id
             WHERE i.singleton_key = 1
            """

        private val TENANT_SNAPSHOT =
            """
            WITH req AS MATERIALIZED (
                SELECT ?::uuid AS principal_id, ?::uuid AS tenant_id, clock_timestamp() AS evaluated_at
            ), pair AS MATERIALIZED (
                SELECT req.*, p.status,
                       ${BusinessTenantAssignmentSql.conflict("req.principal_id", "req.tenant_id")} AS conflicted
                  FROM req
                  JOIN business_auth.principals p ON p.id = req.principal_id AND p.kind = 'human'
                  JOIN business_auth.tenants t ON t.id = req.tenant_id
            )
            SELECT req.evaluated_at, i.service_state, i.authorization_revision,
                   COALESCE(pair.conflicted, FALSE) AS tenant_assignment_conflict, $COLUMNS,
                   ${usableRoleVersion("a")} AS usable_role_version
              FROM business_auth.installation i CROSS JOIN req
              LEFT JOIN pair ON TRUE
              LEFT JOIN business_auth.assignments a ON a.principal_id = pair.principal_id AND a.tenant_id = pair.tenant_id
               AND NOT pair.conflicted AND pair.status = 'ACTIVE'
               AND a.principal_kind = 'human' AND a.scope = 'tenant' AND a.status = 'ACTIVE'
               AND ${isCurrent("a", "req.evaluated_at")} AND ${tenantUsable("a", "req.evaluated_at")}
             WHERE i.singleton_key = 1
            """

        internal val ASSIGNMENT_MAPPER =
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
                    holdAssignmentId = rs.getObject("hold_assignment_id", UUID::class.java),
                )
            }
    }
}

/** Maps the one row of the grant snapshot; a left join that found nothing becomes a null member, never a guess. */
internal object BusinessGrantSnapshotMapper : RowMapper<BusinessGrantLookupRow> {
    override fun mapRow(
        rs: ResultSet,
        rowNum: Int,
    ): BusinessGrantLookupRow =
        BusinessGrantLookupRow(
            serviceState = rs.getString("service_state"),
            restoreEpoch = rs.getLong("restore_epoch"),
            authorizationRevision = rs.getLong("authorization_revision"),
            principal = principal(rs, "p"),
            ownerActive = rs.getBoolean("owner_active"),
            actor = principal(rs, "ap"),
            actorAssignmentUsable = rs.getBoolean("actor_assignment_usable"),
            clientEnabled = rs.getBoolean("client_enabled"),
            admission = admission(rs),
            assignment = rs.getObject("id", UUID::class.java)?.let { BusinessGrantRepository.ASSIGNMENT_MAPPER.mapRow(rs, rowNum) },
            assignmentCurrent = rs.getBoolean("assignment_current"),
            tenantActive = rs.getBoolean("tenant_active"),
            membership = membership(rs),
            membershipCurrent = rs.getBoolean("membership_current"),
            usableRoleVersion = rs.getObject("usable_role_version")?.let { (it as Number).toInt() },
            perRoleGeneration = rs.getObject("per_role_generation")?.let { (it as Number).toLong() },
            evictionGeneration = rs.getObject("eviction_generation")?.let { (it as Number).toLong() },
            evaluatedAt = rs.getTimestamp("evaluated_at").toInstant(),
            tenantAssignmentConflict = rs.getBoolean("tenant_assignment_conflict"),
            actorTenantAssignmentConflict = rs.getBoolean("actor_tenant_assignment_conflict"),
        )

    private fun principal(
        rs: ResultSet,
        prefix: String,
    ): BusinessPrincipalRow? =
        rs.getObject("${prefix}_id", UUID::class.java)?.let { id ->
            BusinessPrincipalRow(
                id = id,
                kind = rs.getString("${prefix}_kind"),
                status = rs.getString("${prefix}_status"),
                ownerPrincipalId = rs.getObject("${prefix}_owner", UUID::class.java),
                revision = rs.getLong("${prefix}_revision"),
            )
        }

    private fun admission(rs: ResultSet): BusinessClientAdmissionRow? =
        rs.getObject("ca_id", UUID::class.java)?.let { id ->
            BusinessClientAdmissionRow(
                id = id,
                clientId = rs.getObject("ca_client", UUID::class.java),
                principalId = rs.getObject("ca_principal", UUID::class.java),
                audience = rs.getString("ca_audience"),
                status = rs.getString("ca_status"),
                revision = rs.getLong("ca_revision"),
            )
        }

    private fun membership(rs: ResultSet): BusinessMembershipRow? =
        rs.getObject("m_id", UUID::class.java)?.let { id ->
            BusinessMembershipRow(
                id = id,
                tenantId = rs.getObject("m_tenant", UUID::class.java),
                principalId = rs.getObject("m_principal", UUID::class.java),
                status = rs.getString("m_status"),
                validFrom = rs.getTimestamp("m_from").toInstant(),
                validUntil = rs.getTimestamp("m_until")?.toInstant(),
                revision = rs.getLong("m_revision"),
            )
        }
}
