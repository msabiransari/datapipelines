package co.datapipelines.auth

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * **The catalog drift gate** (#215, record §7 gate 1): auth.md §7.6's permission catalog, the
 * [Permission] enum and the one role table [RolePermissions] agree in BOTH directions, with
 * counts — so a row added to the doc without code fails the build, and a permission added to
 * the code (or a role cell flipped in it) without the doc does too.
 *
 * The comparisons, each naming what disagrees:
 * - the catalog's rows ARE `Permission.entries`, in declaration order, plus the listed reserved
 *   rows (a real row cannot hide as a reserved one);
 * - every MEMBER-role CELL — role × permission — reads the same in the doc and in
 *   [RolePermissions], and a `fenced` row is exactly a [RolePermissions.FENCED] permission;
 * - every KEY-role cell (slice (b): `api_caller`, `promotion_receiver`) reads the same in the doc
 *   and in [RolePermissions.of] — the key roles hold exactly what the record's §3.2 lists.
 *
 * The MCP tool placement moved with the tool permission onto `McpToolCatalog` (a module this one
 * cannot see); web's `MatrixRowReachabilityTest` holds it to the doc.
 */
class ScopeMatrixSpecDriftTest {
    private val doc = RepoFiles.read(RepoFiles.AUTH_SPEC_PATH)
    private val rows = RoleMatrixDoc.catalogRows(doc)

    @Test
    fun `the catalog has exactly one row per Permission, in declaration order, plus the reserved rows`() {
        rows.mapNotNull { it.permission } shouldContainExactly Permission.entries.toList()
        rows.filter { it.permission == null }.map { it.label } shouldContainExactly RESERVED_ROWS
        Permission.entries.size shouldBe PERMISSION_COUNT
    }

    @Test
    fun `every cell of the catalog matches the role table - role by role, both directions`() {
        val mismatches = mutableListOf<String>()
        rows.forEach { row ->
            val permission = row.permission ?: return@forEach
            WorkspaceRole.entries.forEach { role ->
                val inDoc = role in row.cells.allowedRoles
                val inCode = permission in RolePermissions.of(role)
                if (inDoc != inCode) mismatches += cellMismatch(permission, role.wire, row.cells.raw[role.wire], inCode)
            }
            val superInCode = permission in RolePermissions.SUPER_ADMIN
            if (row.cells.superAdminAllowed != superInCode) {
                mismatches += cellMismatch(permission, "super_admin", row.cells.raw["super_admin"], superInCode)
            }
            if (row.cells.fenced != (permission in RolePermissions.FENCED)) {
                mismatches += "`${permission.wire}`: doc fenced=${row.cells.fenced}, code fenced=${permission in RolePermissions.FENCED}"
            }
        }
        withClue(mismatches.joinToString("\n")) { mismatches.shouldBeEmpty() }
    }

    @Test
    fun `the reserved row names no permission and admits no surface`() {
        rows.filter { it.permission == null }.forEach { row ->
            withClue(row.label) {
                row.routes.shouldBeEmpty()
                row.tools.shouldBeEmpty()
            }
        }
    }

    @Test
    fun `every key-role cell of the catalog matches the key-role table - both directions`() {
        val mismatches = mutableListOf<String>()
        rows.forEach { row ->
            val permission = row.permission ?: return@forEach
            KeyRole.entries.forEach { role ->
                val inDoc = role in row.keyRoles
                val inCode = permission in RolePermissions.of(role)
                if (inDoc != inCode) mismatches += cellMismatch(permission, role.wire, row.keyRoleRaw[role], inCode)
            }
        }
        withClue(mismatches.joinToString("\n")) { mismatches.shouldBeEmpty() }
    }

    /** #957 D8: a system-only permission's row is ✗ in every member and key-role cell, and is not fenced. */
    @Test
    fun `a system-only row is refused in every cell and is not fenced`() {
        val systemOnly = rows.filter { it.permission in RolePermissions.SYSTEM_ONLY }
        systemOnly.mapNotNull { it.permission }.toSet() shouldBe RolePermissions.SYSTEM_ONLY
        systemOnly.isNotEmpty() shouldBe true
        systemOnly.forEach { row ->
            withClue(row.label) {
                row.cells.allowedRoles.shouldBeEmpty()
                row.cells.superAdminAllowed shouldBe false
                row.cells.fenced shouldBe false
                row.keyRoles.shouldBeEmpty()
            }
        }
    }

    /** #1293 A01b: a business-only marker row is ✗ in every System member and key-role cell, and is not fenced. */
    @Test
    fun `a business-only row is refused in every System and key cell and is not fenced`() {
        val businessOnly = rows.filter { it.permission in RolePermissions.BUSINESS_ONLY }
        businessOnly.mapNotNull { it.permission }.toSet() shouldBe RolePermissions.BUSINESS_ONLY
        businessOnly.isNotEmpty() shouldBe true
        businessOnly.forEach { row ->
            withClue(row.label) {
                row.cells.allowedRoles.shouldBeEmpty()
                row.cells.superAdminAllowed shouldBe false
                row.cells.fenced shouldBe false
                row.keyRoles.shouldBeEmpty()
            }
        }
    }

    /** Non-vacuity for the key-role columns: a parse that found no `✓` would pass the test above for a table of ✗. */
    @Test
    fun `the key-role columns name exactly the record's section 3-2 permissions`() {
        rows.filter { KeyRole.API_CALLER in it.keyRoles }.mapNotNull { it.permission }.toSet() shouldBe
            setOf(Permission.ENDPOINT_SERVE, Permission.EXECUTION_READ, Permission.EXECUTION_RESULT_READ)
        rows.filter { KeyRole.PROMOTION_RECEIVER in it.keyRoles }.mapNotNull { it.permission }.toSet() shouldBe
            setOf(Permission.PROMOTION_INVENTORY_READ, Permission.PROMOTION_PUSH)
        rows.filter { KeyRole.DASHBOARD_VIEWER in it.keyRoles }.mapNotNull { it.permission }.toSet() shouldBe
            setOf(Permission.DASHBOARD_READ, Permission.DASHBOARD_EXECUTE)
    }

    private fun cellMismatch(
        permission: Permission,
        column: String,
        docCell: String?,
        codeHolds: Boolean,
    ): String = "`${permission.wire}` × $column: doc '$docCell', code ${if (codeHolds) "holds" else "lacks"}"

    private companion object {
        /**
         * The record's 64 + `template.evaluate` (7b) + keys v2's two (#233 A14) + the scheduler's six
         * (#9: `schedule.read`, `.create`, `.update`, `.pause`, `.delete`, `.run`) + the parameter
         * engine's nine (#194 lane D, the record's §9.3 table verbatim) + the dashboards' fourteen lifecycle rows
         * (#10 L1b: `visualization.*` and `dashboard.*` — read, create, update, version.manage, delete, release,
         * switch_version; the two imports landed with L1c, `dashboard.execute` with L2 and `dashboard.key.bind`
         * with L5), re-derived. 103 since #786 added `endpoint.release` and `endpoint.version.manage` (an API's release
         * and its version lifecycle). 104 since #957 added `lake.maintain` (system only, no route). 106 since #1043 added
         * `execution.capture.manage` and `execution.capture.read` (session-only, workspace admin).
         * 107 -> 109 with #1237: `auth.factor.own` and `auth.factor.recover` (session-only member MFA).
         * 109 -> 116 with #1293: `auth.providers.manage` (System session-only instance) and six `business.*` markers.
         * 116 -> 117 with #1348: the one private session permission for saved page reads.
         * 117 -> 127 with #1354: ten private session permissions for Pages authoring,
         * preview, editorial content, release, and site management.
         * 127 -> 128 with #1365: `configuration.manage` (System session-only instance, the managed settings).
         */
        const val PERMISSION_COUNT = 128

        /** Documented rows with no code behind them yet — each one a decision the record made ahead of a surface. */
        val RESERVED_ROWS = listOf("Read the audit log — **reserved** (D12)")
    }
}
