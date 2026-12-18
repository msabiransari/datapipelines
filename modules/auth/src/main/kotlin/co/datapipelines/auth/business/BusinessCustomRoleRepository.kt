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
    /** Locks the code reservations of the given roles, each named by namespace and id, in code order: the lock of a role. */
    fun lockRolesForUpdate(roles: Collection<Pair<String, UUID>>): List<String> {
        val distinct = roles.distinct()
        if (distinct.isEmpty()) return emptyList()
        val condition = distinct.joinToString(" OR ") { "(namespace = ? AND role_id = ?)" }
        return jdbc.query(
            "SELECT code FROM business_auth.role_codes WHERE $condition ORDER BY code FOR UPDATE",
            PreparedStatementSetter { ps ->
                distinct.forEachIndexed { idx, (namespace, roleId) ->
                    ps.setString(2 * idx + 1, namespace)
                    ps.setObject(2 * idx + 2, roleId)
                }
            },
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

    fun findCustomRole(roleId: UUID): BusinessCustomRoleRow? =
        jdbc
            .query(
                "SELECT id, code, status, active_version, revision FROM business_auth.custom_roles WHERE id = ?",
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

    /** Releases a staged draft of a custom role version; zero when that version is not a draft. */
    fun releaseCustomRoleVersion(
        customRoleId: UUID,
        version: Int,
    ): Int =
        jdbc.update(
            """
            UPDATE business_auth.custom_role_versions
               SET status = 'RELEASED', released_at = clock_timestamp()
             WHERE custom_role_id = ? AND version = ? AND status = 'DRAFT'
            """,
            customRoleId,
            version,
        )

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

    /** Advances the generation of a role that has one; a missing row is an error of the caller, never invented here. */
    fun bumpPerRoleGeneration(
        namespace: String,
        roleId: UUID,
    ): BusinessRoleGenerationRow =
        requireNotNull(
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
        ) { "role $roleId has no generation row" }

    /** Advances the generation of a role that has one; a missing row is an error of the caller, never invented here. */
    fun bumpEvictionGeneration(
        namespace: String,
        roleId: UUID,
    ): BusinessRoleGenerationRow =
        requireNotNull(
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
        ) { "role $roleId has no generation row" }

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
