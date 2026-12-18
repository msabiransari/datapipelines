package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.util.UUID

/**
 * JDBC repository for portable `business_auth` definitions (permissions, standard roles, policies),
 * active manifest selection, and reverse permission references (#1292).
 */
@Suppress("TooManyFunctions")
class BusinessDefinitionRepository(
    private val jdbc: JdbcTemplate,
    private val customRoleRepo: BusinessCustomRoleRepository,
) {
    /** The code, owner and retirement of a definition, whatever its version; null when the id is unknown in [kind]. */
    fun findDefinitionHead(
        kind: String,
        definitionId: UUID,
    ): BusinessDefinitionHeadRow? =
        jdbc
            .query(
                "SELECT code, owner_workspace_id, (retired_at IS NOT NULL) AS retired FROM ${headTable(kind)} WHERE id = ?",
                { rs, _ ->
                    BusinessDefinitionHeadRow(
                        code = rs.getString("code"),
                        ownerWorkspaceId = rs.getObject("owner_workspace_id", UUID::class.java),
                        retired = rs.getBoolean("retired"),
                    )
                },
                definitionId,
            ).singleOrNull()

    /** Who already holds [code], across permissions, standard and custom roles, and policies. */
    fun findCodeOwners(code: String): List<BusinessCodeOwnerRow> =
        jdbc.query(
            """
            SELECT 'permission' AS kind, id FROM business_auth.permissions WHERE code = ?
             UNION ALL
            SELECT 'policy', id FROM business_auth.policies WHERE code = ?
             UNION ALL
            SELECT CASE namespace WHEN 'standard' THEN 'standard_role' ELSE 'custom_role' END, role_id
              FROM business_auth.role_codes WHERE code = ?
            """,
            { rs, _ -> BusinessCodeOwnerRow(rs.getString("kind"), rs.getObject("id", UUID::class.java)) },
            code,
            code,
            code,
        )

    /** Releases a staged draft; zero when that version is not a draft. */
    fun releaseDraft(
        kind: String,
        definitionId: UUID,
        version: Int,
    ): Int {
        val (table, idColumn) =
            when (kind) {
                "permission" -> "business_auth.permission_versions" to "permission_id"
                "standard_role" -> "business_auth.standard_role_versions" to "role_id"
                "policy" -> "business_auth.policy_versions" to "policy_id"
                else -> throw IllegalArgumentException("Unsupported definition kind: $kind")
            }
        return jdbc.update(
            "UPDATE $table SET status = 'RELEASED', released_at = clock_timestamp() " +
                "WHERE $idColumn = ? AND version = ? AND status = 'DRAFT'",
            definitionId,
            version,
        )
    }

    /**
     * The roles whose active mapping pins the permission, as namespace and id: standard roles through the version the
     * manifest selects, custom roles through their active version. A role that pins it only in another version is absent.
     */
    fun findRolesActivelyPinning(permissionId: UUID): Set<Pair<String, UUID>> =
        jdbc
            .query(
                """
                SELECT 'standard' AS namespace, rp.role_id
                  FROM business_auth.role_permissions rp
                  JOIN business_auth.active_manifest am
                    ON am.kind = 'standard_role' AND am.definition_id = rp.role_id AND am.selected_version = rp.role_version
                 WHERE rp.permission_id = ?
                 UNION
                SELECT 'custom', crp.custom_role_id
                  FROM business_auth.custom_role_permissions crp
                  JOIN business_auth.custom_roles cr
                    ON cr.id = crp.custom_role_id AND cr.active_version = crp.custom_role_version
                 WHERE crp.permission_id = ?
                """,
                { rs, _ -> rs.getString("namespace") to rs.getObject("role_id", UUID::class.java) },
                permissionId,
                permissionId,
            ).toSet()

    /** The version of a definition the active manifest selects; null when it selects none. */
    fun findSelectedVersion(
        kind: String,
        definitionId: UUID,
    ): Int? =
        jdbc
            .queryForList(
                "SELECT selected_version FROM business_auth.active_manifest WHERE kind = ? AND definition_id = ?",
                Int::class.javaObjectType,
                kind,
                definitionId,
            ).singleOrNull()

    fun findDefinitionVersion(
        kind: String,
        definitionId: UUID,
        version: Int,
    ): BusinessDefinitionVersionRow? =
        when (kind) {
            "permission" -> findPermissionVersion(definitionId, version)
            "standard_role" -> findStandardRoleVersion(definitionId, version)
            "policy" -> findPolicyVersion(definitionId, version)
            else -> throw IllegalArgumentException("Unsupported definition kind: $kind")
        }

    fun findPermissionVersion(
        permissionId: UUID,
        version: Int,
    ): BusinessDefinitionVersionRow? =
        jdbc
            .query(
                """
                SELECT p.id, p.code, p.owner_workspace_id, pv.version, pv.status,
                       pv.content_json::text, pv.content_digest, pv.delegable, pv.privileged,
                       (p.retired_at IS NOT NULL) AS retired
                  FROM business_auth.permissions p
                  JOIN business_auth.permission_versions pv ON pv.permission_id = p.id
                 WHERE p.id = ? AND pv.version = ?
                """,
                PERMISSION_VERSION_MAPPER,
                permissionId,
                version,
            ).singleOrNull()

    fun findStandardRoleVersion(
        roleId: UUID,
        version: Int,
    ): BusinessDefinitionVersionRow? {
        val base =
            jdbc
                .query(
                    """
                    SELECT r.id, r.code, r.owner_workspace_id, rv.version, rv.status,
                           rv.content_json::text, rv.content_digest, (r.retired_at IS NOT NULL) AS retired
                      FROM business_auth.standard_roles r
                      JOIN business_auth.standard_role_versions rv ON rv.role_id = r.id
                     WHERE r.id = ? AND rv.version = ?
                    """,
                    roleOrPolicyMapper("standard_role"),
                    roleId,
                    version,
                ).singleOrNull() ?: return null
        val pins = loadPins("business_auth.role_permissions", "role_id", "role_version", roleId, version)
        return base.copy(permissionPins = pins)
    }

    fun findPolicyVersion(
        policyId: UUID,
        version: Int,
    ): BusinessDefinitionVersionRow? {
        val base =
            jdbc
                .query(
                    """
                    SELECT p.id, p.code, p.owner_workspace_id, pv.version, pv.status,
                           pv.content_json::text, pv.content_digest, (p.retired_at IS NOT NULL) AS retired
                      FROM business_auth.policies p
                      JOIN business_auth.policy_versions pv ON pv.policy_id = p.id
                     WHERE p.id = ? AND pv.version = ?
                    """,
                    roleOrPolicyMapper("policy"),
                    policyId,
                    version,
                ).singleOrNull() ?: return null
        val pins = loadPins("business_auth.policy_permissions", "policy_id", "policy_version", policyId, version)
        return base.copy(permissionPins = pins)
    }

    @Suppress("LongParameterList")
    fun insertPermissionVersion(
        permissionId: UUID,
        code: String,
        ownerWorkspaceId: UUID,
        version: Int,
        status: String,
        contentJson: String,
        contentDigest: String,
        delegable: Boolean,
        privileged: Boolean,
    ): BusinessDefinitionVersionRow {
        jdbc.update(
            """
            INSERT INTO business_auth.permissions (id, code, owner_workspace_id, delegable, privileged)
            VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING
            """,
            permissionId,
            code,
            ownerWorkspaceId,
            delegable,
            privileged,
        )
        jdbc.update(
            """
            INSERT INTO business_auth.permission_versions
                (permission_id, version, status, content_digest, content_json, delegable, privileged, released_at)
            VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, CASE WHEN ? = 'RELEASED' THEN clock_timestamp() ELSE NULL END)
            """,
            permissionId,
            version,
            status,
            contentDigest,
            contentJson,
            delegable,
            privileged,
            status,
        )
        return requireNotNull(findPermissionVersion(permissionId, version))
    }

    @Suppress("LongParameterList")
    fun insertStandardRoleVersion(
        roleId: UUID,
        code: String,
        ownerWorkspaceId: UUID,
        version: Int,
        status: String,
        contentJson: String,
        contentDigest: String,
        permissionPins: Set<Pair<UUID, Int>>,
    ): BusinessDefinitionVersionRow {
        if (customRoleRepo.roleCodeOwner(code) == null) {
            customRoleRepo.reserveRoleCode(code, "standard", roleId)
        }
        jdbc.update(
            """
            INSERT INTO business_auth.standard_roles (id, code, owner_workspace_id, reserved)
            VALUES (?, ?, ?, FALSE) ON CONFLICT (id) DO NOTHING
            """,
            roleId,
            code,
            ownerWorkspaceId,
        )
        jdbc.update(
            """
            INSERT INTO business_auth.standard_role_versions
                (role_id, version, status, content_digest, content_json, released_at)
            VALUES (?, ?, ?, ?, ?::jsonb, CASE WHEN ? = 'RELEASED' THEN clock_timestamp() ELSE NULL END)
            """,
            roleId,
            version,
            status,
            contentDigest,
            contentJson,
            status,
        )
        insertPins("business_auth.role_permissions", "role_id", "role_version", roleId, version, permissionPins)
        customRoleRepo.ensureRoleGeneration("standard", roleId)
        return requireNotNull(findStandardRoleVersion(roleId, version))
    }

    @Suppress("LongParameterList")
    fun insertPolicyVersion(
        policyId: UUID,
        code: String,
        ownerWorkspaceId: UUID,
        version: Int,
        status: String,
        contentJson: String,
        contentDigest: String,
        permissionPins: Set<Pair<UUID, Int>>,
    ): BusinessDefinitionVersionRow {
        jdbc.update(
            "INSERT INTO business_auth.policies (id, code, owner_workspace_id) VALUES (?, ?, ?) ON CONFLICT (id) DO NOTHING",
            policyId,
            code,
            ownerWorkspaceId,
        )
        jdbc.update(
            """
            INSERT INTO business_auth.policy_versions
                (policy_id, version, status, content_digest, content_json, released_at)
            VALUES (?, ?, ?, ?, ?::jsonb, CASE WHEN ? = 'RELEASED' THEN clock_timestamp() ELSE NULL END)
            """,
            policyId,
            version,
            status,
            contentDigest,
            contentJson,
            status,
        )
        insertPins("business_auth.policy_permissions", "policy_id", "policy_version", policyId, version, permissionPins)
        return requireNotNull(findPolicyVersion(policyId, version))
    }

    fun listAllDefinitionVersions(): List<BusinessDefinitionVersionRow> {
        val perms =
            jdbc.query(
                """
                SELECT p.id, p.code, p.owner_workspace_id, pv.version, pv.status,
                       pv.content_json::text, pv.content_digest, pv.delegable, pv.privileged,
                       (p.retired_at IS NOT NULL) AS retired
                  FROM business_auth.permissions p
                  JOIN business_auth.permission_versions pv ON pv.permission_id = p.id
                 ORDER BY p.id, pv.version
                """,
                PERMISSION_VERSION_MAPPER,
            )
        val rolePins = loadAllPins("business_auth.role_permissions", "role_id", "role_version")
        val roles =
            jdbc
                .query(
                    """
                    SELECT r.id, r.code, r.owner_workspace_id, rv.version, rv.status,
                           rv.content_json::text, rv.content_digest, (r.retired_at IS NOT NULL) AS retired
                      FROM business_auth.standard_roles r
                      JOIN business_auth.standard_role_versions rv ON rv.role_id = r.id
                     ORDER BY r.id, rv.version
                    """,
                    roleOrPolicyMapper("standard_role"),
                ).map { it.copy(permissionPins = rolePins[it.definitionId to it.version].orEmpty()) }
        val policyPins = loadAllPins("business_auth.policy_permissions", "policy_id", "policy_version")
        val policies =
            jdbc
                .query(
                    """
                    SELECT p.id, p.code, p.owner_workspace_id, pv.version, pv.status,
                           pv.content_json::text, pv.content_digest, (p.retired_at IS NOT NULL) AS retired
                      FROM business_auth.policies p
                      JOIN business_auth.policy_versions pv ON pv.policy_id = p.id
                     ORDER BY p.id, pv.version
                    """,
                    roleOrPolicyMapper("policy"),
                ).map { it.copy(permissionPins = policyPins[it.definitionId to it.version].orEmpty()) }
        return perms + roles + policies
    }

    fun listActiveManifest(): List<BusinessActiveManifestRow> =
        jdbc.query(
            """
            SELECT kind, definition_id, selected_version, authorization_revision
              FROM business_auth.active_manifest
             ORDER BY kind, definition_id
            """,
            ACTIVE_MANIFEST_MAPPER,
        )

    fun upsertActiveManifestEntry(
        kind: String,
        definitionId: UUID,
        selectedVersion: Int,
        authorizationRevision: Long,
    ) {
        jdbc.update(
            """
            INSERT INTO business_auth.active_manifest
                (kind, definition_id, selected_version, authorization_revision,
                 permission_id, permission_version, standard_role_id, standard_role_version,
                 policy_id, policy_version, activated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, clock_timestamp())
            ON CONFLICT (kind, definition_id) DO UPDATE
               SET selected_version = EXCLUDED.selected_version,
                   authorization_revision = EXCLUDED.authorization_revision,
                   permission_id = EXCLUDED.permission_id,
                   permission_version = EXCLUDED.permission_version,
                   standard_role_id = EXCLUDED.standard_role_id,
                   standard_role_version = EXCLUDED.standard_role_version,
                   policy_id = EXCLUDED.policy_id,
                   policy_version = EXCLUDED.policy_version,
                   activated_at = clock_timestamp()
            """,
            kind,
            definitionId,
            selectedVersion,
            authorizationRevision,
            definitionId.takeIf { kind == "permission" },
            selectedVersion.takeIf { kind == "permission" },
            definitionId.takeIf { kind == "standard_role" },
            selectedVersion.takeIf { kind == "standard_role" },
            definitionId.takeIf { kind == "policy" },
            selectedVersion.takeIf { kind == "policy" },
        )
    }

    fun retireDefinition(
        kind: String,
        definitionId: UUID,
        reason: String,
    ): Int =
        jdbc.update(
            "UPDATE ${headTable(kind)} SET retired_at = clock_timestamp(), " +
                "retired_reason = ?, updated_at = clock_timestamp() WHERE id = ? AND retired_at IS NULL",
            reason,
            definitionId,
        )

    private fun headTable(kind: String): String =
        when (kind) {
            "permission" -> "business_auth.permissions"
            "standard_role" -> "business_auth.standard_roles"
            "policy" -> "business_auth.policies"
            else -> throw IllegalArgumentException("Unsupported definition kind: $kind")
        }

    fun findReverseReferences(
        permissionId: UUID,
        permissionVersion: Int?,
    ): BusinessReverseRefsRow =
        BusinessReverseRefsRow(
            permissionId = permissionId,
            permissionVersion = permissionVersion,
            standardRoles = queryReverseRefs("business_auth.role_permissions", "role_id", "role_version", permissionId, permissionVersion),
            policies = queryReverseRefs("business_auth.policy_permissions", "policy_id", "policy_version", permissionId, permissionVersion),
            customRoles =
                queryReverseRefs(
                    "business_auth.custom_role_permissions",
                    "custom_role_id",
                    "custom_role_version",
                    permissionId,
                    permissionVersion,
                ),
        )

    fun loadPermissionPinDetails(pins: Set<Pair<UUID, Int>>): List<BusinessPermissionPinDetail> =
        pins.sortedBy { "${it.first}:${it.second}" }.mapNotNull { (permId, permVer) ->
            jdbc
                .query(
                    """
                    SELECT pv.permission_id, pv.version, p.code, pv.delegable, pv.privileged,
                           (p.retired_at IS NOT NULL) AS retired,
                           EXISTS (
                               SELECT 1 FROM business_auth.active_manifest am
                                WHERE am.kind = 'permission' AND am.definition_id = pv.permission_id
                                  AND am.selected_version = pv.version
                           ) AS selected
                      FROM business_auth.permission_versions pv
                      JOIN business_auth.permissions p ON p.id = pv.permission_id
                     WHERE pv.permission_id = ? AND pv.version = ? AND pv.status = 'RELEASED'
                    """,
                    { rs, _ ->
                        BusinessPermissionPinDetail(
                            permissionId = rs.getObject("permission_id", UUID::class.java),
                            permissionVersion = rs.getInt("version"),
                            code = rs.getString("code"),
                            delegable = rs.getBoolean("delegable"),
                            privileged = rs.getBoolean("privileged"),
                            retired = rs.getBoolean("retired"),
                            selected = rs.getBoolean("selected"),
                        )
                    },
                    permId,
                    permVer,
                ).singleOrNull()
        }

    @Suppress("LongParameterList")
    private fun insertPins(
        table: String,
        idColumn: String,
        versionColumn: String,
        ownerId: UUID,
        ownerVersion: Int,
        pins: Set<Pair<UUID, Int>>,
    ) {
        pins.sortedBy { "${it.first}:${it.second}" }.forEach { (permId, permVer) ->
            jdbc.update(
                "INSERT INTO $table ($idColumn, $versionColumn, permission_id, permission_version) VALUES (?, ?, ?, ?)",
                ownerId,
                ownerVersion,
                permId,
                permVer,
            )
        }
    }

    private fun loadPins(
        table: String,
        idColumn: String,
        versionColumn: String,
        ownerId: UUID,
        ownerVersion: Int,
    ): Set<Pair<UUID, Int>> =
        jdbc
            .query(
                "SELECT permission_id, permission_version FROM $table WHERE $idColumn = ? AND $versionColumn = ?",
                { rs, _ -> rs.getObject("permission_id", UUID::class.java) to rs.getInt("permission_version") },
                ownerId,
                ownerVersion,
            ).toSet()

    private fun loadAllPins(
        table: String,
        idColumn: String,
        versionColumn: String,
    ): Map<Pair<UUID, Int>, Set<Pair<UUID, Int>>> {
        val result = linkedMapOf<Pair<UUID, Int>, MutableSet<Pair<UUID, Int>>>()
        jdbc.query(
            "SELECT $idColumn AS owner_id, $versionColumn AS owner_ver, permission_id, permission_version FROM $table",
        ) { rs ->
            val key = rs.getObject("owner_id", UUID::class.java) to rs.getInt("owner_ver")
            val pin = rs.getObject("permission_id", UUID::class.java) to rs.getInt("permission_version")
            result.computeIfAbsent(key) { linkedSetOf() }.add(pin)
        }
        return result
    }

    private fun queryReverseRefs(
        table: String,
        idColumn: String,
        versionColumn: String,
        permissionId: UUID,
        permissionVersion: Int?,
    ): Set<Pair<UUID, Int>> =
        if (permissionVersion == null) {
            jdbc
                .query(
                    "SELECT $idColumn AS owner_id, $versionColumn AS owner_ver FROM $table WHERE permission_id = ?",
                    { rs, _ -> rs.getObject("owner_id", UUID::class.java) to rs.getInt("owner_ver") },
                    permissionId,
                ).toSet()
        } else {
            jdbc
                .query(
                    "SELECT $idColumn AS owner_id, $versionColumn AS owner_ver FROM $table " +
                        "WHERE permission_id = ? AND permission_version = ?",
                    { rs, _ -> rs.getObject("owner_id", UUID::class.java) to rs.getInt("owner_ver") },
                    permissionId,
                    permissionVersion,
                ).toSet()
        }

    private companion object {
        val PERMISSION_VERSION_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessDefinitionVersionRow(
                    kind = "permission",
                    definitionId = rs.getObject("id", UUID::class.java),
                    code = rs.getString("code"),
                    ownerWorkspaceId = rs.getObject("owner_workspace_id", UUID::class.java),
                    version = rs.getInt("version"),
                    status = rs.getString("status"),
                    contentJson = rs.getString("content_json"),
                    contentDigest = rs.getString("content_digest"),
                    delegable = rs.getBoolean("delegable"),
                    privileged = rs.getBoolean("privileged"),
                    retired = rs.getBoolean("retired"),
                    permissionPins = emptySet(),
                )
            }

        fun roleOrPolicyMapper(kind: String) =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessDefinitionVersionRow(
                    kind = kind,
                    definitionId = rs.getObject("id", UUID::class.java),
                    code = rs.getString("code"),
                    ownerWorkspaceId = rs.getObject("owner_workspace_id", UUID::class.java),
                    version = rs.getInt("version"),
                    status = rs.getString("status"),
                    contentJson = rs.getString("content_json"),
                    contentDigest = rs.getString("content_digest"),
                    delegable = false,
                    privileged = false,
                    retired = rs.getBoolean("retired"),
                    permissionPins = emptySet(),
                )
            }

        val ACTIVE_MANIFEST_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessActiveManifestRow(
                    kind = rs.getString("kind"),
                    definitionId = rs.getObject("definition_id", UUID::class.java),
                    selectedVersion = rs.getInt("selected_version"),
                    authorizationRevision = rs.getLong("authorization_revision"),
                )
            }
    }
}
