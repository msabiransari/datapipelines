package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.util.UUID

/**
 * JDBC repository for local `business_auth` role code reservations, custom roles, custom role versions,
 * and R10 role cache generations (#1292).
 */
@Suppress("TooManyFunctions")
class BusinessCustomRoleRepository(
    private val jdbc: JdbcTemplate,
) {
    fun lockRoleCodesForUpdate(codes: Collection<String>): List<String> {
        val sorted = codes.distinct().sorted()
        if (sorted.isEmpty()) return emptyList()
        val placeholders = sorted.joinToString(",") { "?" }
        return jdbc.query(
            "SELECT code FROM business_auth.role_codes WHERE code IN ($placeholders) ORDER BY code FOR UPDATE",
            PreparedStatementSetter { ps -> sorted.forEachIndexed { idx, code -> ps.setString(idx + 1, code) } },
            RowMapper { rs, _ -> rs.getString("code") },
        )
    }

    fun roleCodeOwner(code: String): Pair<String, UUID>? =
        jdbc
            .query(
                "SELECT namespace, role_id FROM business_auth.role_codes WHERE code = ?",
                { rs, _ -> rs.getString("namespace") to rs.getObject("role_id", UUID::class.java) },
                code,
            ).singleOrNull()

    fun reserveRoleCode(
        code: String,
        namespace: String,
        roleId: UUID,
    ) {
        jdbc.update(
            "INSERT INTO business_auth.role_codes (code, namespace, role_id) VALUES (?, ?, ?)",
            code,
            namespace,
            roleId,
        )
    }

    fun findCustomRoleForUpdate(roleId: UUID): BusinessCustomRoleRow? =
        jdbc
            .query(
                "SELECT id, code, status, active_version, revision FROM business_auth.custom_roles WHERE id = ? FOR UPDATE",
                CUSTOM_ROLE_MAPPER,
                roleId,
            ).singleOrNull()

    fun createCustomRole(
        roleId: UUID,
        code: String,
    ): BusinessCustomRoleRow {
        reserveRoleCode(code, "custom", roleId)
        val row =
            requireNotNull(
                jdbc
                    .query(
                        """
                        INSERT INTO business_auth.custom_roles (id, code, status, active_version, revision)
                        VALUES (?, ?, 'ACTIVE', NULL, 1)
                        RETURNING id, code, status, active_version, revision
                        """,
                        CUSTOM_ROLE_MAPPER,
                        roleId,
                        code,
                    ).singleOrNull(),
            )
        ensureRoleGeneration("custom", roleId)
        return row
    }

    @Suppress("LongParameterList")
    fun insertCustomRoleVersion(
        customRoleId: UUID,
        version: Int,
        status: String,
        contentJson: String,
        contentDigest: String,
        permissionPins: Set<Pair<UUID, Int>>,
    ): BusinessCustomRoleVersionRow {
        jdbc.update(
            """
            INSERT INTO business_auth.custom_role_versions
                (custom_role_id, version, status, content_digest, content_json, released_at)
            VALUES (?, ?, ?, ?, ?::jsonb, CASE WHEN ? = 'RELEASED' THEN clock_timestamp() ELSE NULL END)
            """,
            customRoleId,
            version,
            status,
            contentDigest,
            contentJson,
            status,
        )
        permissionPins.sortedBy { "${it.first}:${it.second}" }.forEach { (permId, permVer) ->
            jdbc.update(
                """
                INSERT INTO business_auth.custom_role_permissions
                    (custom_role_id, custom_role_version, permission_id, permission_version)
                VALUES (?, ?, ?, ?)
                """,
                customRoleId,
                version,
                permId,
                permVer,
            )
        }
        return requireNotNull(findCustomRoleVersion(customRoleId, version))
    }

    fun findCustomRoleVersion(
        customRoleId: UUID,
        version: Int,
    ): BusinessCustomRoleVersionRow? {
        val base =
            jdbc
                .query(
                    """
                    SELECT custom_role_id, version, status, content_json::text, content_digest
                      FROM business_auth.custom_role_versions
                     WHERE custom_role_id = ? AND version = ?
                    """,
                    { rs, _ ->
                        BusinessCustomRoleVersionRow(
                            customRoleId = rs.getObject("custom_role_id", UUID::class.java),
                            version = rs.getInt("version"),
                            status = rs.getString("status"),
                            contentJson = rs.getString("content_json"),
                            contentDigest = rs.getString("content_digest"),
                            permissionPins = emptySet(),
                        )
                    },
                    customRoleId,
                    version,
                ).singleOrNull() ?: return null
        val pins =
            jdbc
                .query(
                    """
                    SELECT permission_id, permission_version FROM business_auth.custom_role_permissions
                     WHERE custom_role_id = ? AND custom_role_version = ?
                    """,
                    { rs, _ -> rs.getObject("permission_id", UUID::class.java) to rs.getInt("permission_version") },
                    customRoleId,
                    version,
                ).toSet()
        return base.copy(permissionPins = pins)
    }

    fun activateCustomRoleVersion(
        customRoleId: UUID,
        version: Int,
    ): BusinessCustomRoleRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.custom_roles
                   SET active_version = ?, revision = revision + 1, updated_at = clock_timestamp()
                 WHERE id = ?
                RETURNING id, code, status, active_version, revision
                """,
                CUSTOM_ROLE_MAPPER,
                version,
                customRoleId,
            ).singleOrNull()

    fun updateCustomRoleStatus(
        customRoleId: UUID,
        status: String,
    ): BusinessCustomRoleRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.custom_roles
                   SET status = ?, revision = revision + 1, updated_at = clock_timestamp()
                 WHERE id = ?
                RETURNING id, code, status, active_version, revision
                """,
                CUSTOM_ROLE_MAPPER,
                status,
                customRoleId,
            ).singleOrNull()

    fun ensureRoleGeneration(
        namespace: String,
        roleId: UUID,
    ): BusinessRoleGenerationRow {
        val stdId = roleId.takeIf { namespace == "standard" }
        val customId = roleId.takeIf { namespace == "custom" }
        jdbc.update(
            """
            INSERT INTO business_auth.role_generations
                (role_namespace, role_id, per_role_generation, eviction_generation, standard_role_id, custom_role_id)
            VALUES (?, ?, 1, 1, ?, ?)
            ON CONFLICT (role_namespace, role_id) DO NOTHING
            """,
            namespace,
            roleId,
            stdId,
            customId,
        )
        return requireNotNull(findRoleGeneration(namespace, roleId))
    }

    fun findRoleGeneration(
        namespace: String,
        roleId: UUID,
    ): BusinessRoleGenerationRow? =
        jdbc
            .query(
                """
                SELECT role_namespace, role_id, per_role_generation, eviction_generation
                  FROM business_auth.role_generations
                 WHERE role_namespace = ? AND role_id = ?
                """,
                ROLE_GENERATION_MAPPER,
                namespace,
                roleId,
            ).singleOrNull()

    fun bumpPerRoleGeneration(
        namespace: String,
        roleId: UUID,
    ): BusinessRoleGenerationRow {
        ensureRoleGeneration(namespace, roleId)
        return requireNotNull(
            jdbc
                .query(
                    """
                    UPDATE business_auth.role_generations
                       SET per_role_generation = per_role_generation + 1, updated_at = clock_timestamp()
                     WHERE role_namespace = ? AND role_id = ?
                    RETURNING role_namespace, role_id, per_role_generation, eviction_generation
                    """,
                    ROLE_GENERATION_MAPPER,
                    namespace,
                    roleId,
                ).singleOrNull(),
        )
    }

    fun bumpEvictionGeneration(
        namespace: String,
        roleId: UUID,
    ): BusinessRoleGenerationRow {
        ensureRoleGeneration(namespace, roleId)
        return requireNotNull(
            jdbc
                .query(
                    """
                    UPDATE business_auth.role_generations
                       SET eviction_generation = eviction_generation + 1, updated_at = clock_timestamp()
                     WHERE role_namespace = ? AND role_id = ?
                    RETURNING role_namespace, role_id, per_role_generation, eviction_generation
                    """,
                    ROLE_GENERATION_MAPPER,
                    namespace,
                    roleId,
                ).singleOrNull(),
        )
    }

    fun findRolePermissionCodes(
        namespace: String,
        roleId: UUID,
        version: Int,
    ): Set<String> {
        val sql =
            if (namespace == "standard") {
                """
                SELECT p.code
                  FROM business_auth.role_permissions rp
                  JOIN business_auth.permissions p ON p.id = rp.permission_id
                 WHERE rp.role_id = ? AND rp.role_version = ?
                """
            } else {
                """
                SELECT p.code
                  FROM business_auth.custom_role_permissions crp
                  JOIN business_auth.permissions p ON p.id = crp.permission_id
                 WHERE crp.custom_role_id = ? AND crp.custom_role_version = ?
                """
            }
        return jdbc.queryForList(sql, String::class.java, roleId, version).toSet()
    }

    private companion object {
        val CUSTOM_ROLE_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessCustomRoleRow(
                    id = rs.getObject("id", UUID::class.java),
                    code = rs.getString("code"),
                    status = rs.getString("status"),
                    activeVersion = rs.getObject("active_version")?.let { (it as Number).toInt() },
                    revision = rs.getLong("revision"),
                )
            }

        val ROLE_GENERATION_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessRoleGenerationRow(
                    roleNamespace = rs.getString("role_namespace"),
                    roleId = rs.getObject("role_id", UUID::class.java),
                    perRoleGeneration = rs.getLong("per_role_generation"),
                    evictionGeneration = rs.getLong("eviction_generation"),
                )
            }
    }
}
