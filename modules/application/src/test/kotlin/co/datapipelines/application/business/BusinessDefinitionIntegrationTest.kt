package co.datapipelines.application.business

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessCustomRoleStatus
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessDefinitionOutcome
import co.datapipelines.authorization.BusinessDefinitionSnapshot
import co.datapipelines.authorization.BusinessDefinitionStatus
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.PermissionReverseReferences
import co.datapipelines.authorization.PermissionVersionPin
import co.datapipelines.authorization.StagedDefinitionVersion
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.UUID

/** Definitions say what happened to them, and a generation moves only when an active mapping changed (#1292 A8). */
internal class BusinessDefinitionIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }
    private val service = BusinessDefinitionService(bed.runtime.definitions)

    private data class Generations(
        val perRole: Long,
        val eviction: Long,
    )

    private fun generations(
        roleId: UUID,
        namespace: String = "standard",
    ): Generations {
        val row = requireNotNull(bed.repositories.customRoles.findRoleGeneration(namespace, roleId))
        return Generations(row.perRoleGeneration, row.evictionGeneration)
    }

    private fun policy(
        id: UUID,
        version: Int = 1,
        status: BusinessDefinitionStatus = BusinessDefinitionStatus.RELEASED,
    ) = biz.definition(BusinessDefinitionKind.POLICY, id, "policy.${id.toString().take(8)}", version, status)

    private fun retire(
        kind: BusinessDefinitionKind,
        id: UUID,
    ) = BusinessAdminCommand.RetireDefinition(kind, id, "unused")

    @Test
    fun `releasing a staged draft releases the stored version`() {
        BusinessDefinitionKind.entries.forEach { kind ->
            withClue(kind) {
                val id = UUID.randomUUID()
                val draft = biz.definition(kind, id, "drafted.${kind.wire}", 1, BusinessDefinitionStatus.DRAFT)
                biz.staged(draft).status shouldBe BusinessDefinitionStatus.DRAFT

                val released = service.release(draft.copy(status = BusinessDefinitionStatus.RELEASED))

                released
                    .shouldBeInstanceOf<BusinessDefinitionOutcome.Success<StagedDefinitionVersion>>()
                    .value.status shouldBe BusinessDefinitionStatus.RELEASED
                val (table, key) = VERSION_TABLES.getValue(kind)
                biz.count("business_auth.$table", "$key = '$id' AND status = 'RELEASED' AND released_at IS NOT NULL") shouldBe 1L
            }
        }
    }

    @Test
    fun `a released version stays what it is`() {
        val id = UUID.randomUUID()
        val request = policy(id)
        biz.staged(request)

        biz.staged(request.copy(status = BusinessDefinitionStatus.DRAFT)).status shouldBe BusinessDefinitionStatus.RELEASED
        val changed = """{"changed":true}"""
        biz.stageRefused(request.copy(contentJson = changed, contentDigest = biz.contentDigest(changed))) shouldBe
            conflict("version_digest_conflict")
        biz.stageRefused(request.copy(ownerWorkspaceId = UUID.randomUUID())) shouldBe conflict("owner_workspace_mismatch")
    }

    @Test
    fun `a definition keeps its first code`() {
        val id = UUID.randomUUID()
        biz.staged(policy(id))
        val renamed = policy(id, version = 2).copy(code = "policy.renamed")

        biz.stageRefused(renamed) shouldBe conflict("definition_code_immutable")

        biz.count("business_auth.policies", "id = '$id' AND code = '${policy(id).code}'") shouldBe 1L
        biz.count("business_auth.policy_versions", "policy_id = '$id'") shouldBe 1L
    }

    @Test
    fun `a retired definition takes no new version and is retired once`() {
        val id = UUID.randomUUID()
        biz.staged(policy(id))
        biz.staged(policy(id, version = 2, status = BusinessDefinitionStatus.DRAFT))
        biz.applied(retire(BusinessDefinitionKind.POLICY, id), admin)

        biz.stageRefused(policy(id, version = 3)) shouldBe conflict("definition_retired")
        biz.stageRefused(policy(id, version = 2)) shouldBe conflict("definition_retired")
        biz.refused(retire(BusinessDefinitionKind.POLICY, id), admin) shouldBe conflict("definition_retired")
        biz.refused(retire(BusinessDefinitionKind.POLICY, UUID.randomUUID()), admin) shouldBe concealed("definition_not_found")
        biz.refused(BusinessAdminCommand.ActivateManifest(mapOf((BusinessDefinitionKind.POLICY to id) to 1)), admin) shouldBe
            conflict("definition_not_releasable")
    }

    @Test
    fun `a digest that is not the contents own is refused`() {
        val request = policy(UUID.randomUUID())
        biz.stageRefused(request.copy(contentDigest = "0".repeat(64))) shouldBe invalid("content_digest_mismatch")
        biz.stageRefused(request.copy(contentJson = "[1]")) shouldBe invalid("content_json_invalid")
        // Spacing and key order are not content.
        biz.staged(request.copy(contentJson = """{ "version": 1, "code": "${request.code}" }""")).contentDigest shouldBe
            request.contentDigest

        val roleId = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreateCustomRole(roleId, "custom.digest"), admin)
        val version = biz.customVersion(roleId, setOf(biz.ordinaryPermission(admin))).copy(contentDigest = "0".repeat(64))
        biz.refused(version, admin) shouldBe invalid("content_digest_mismatch")
    }

    @Test
    fun `a code is taken once across every kind and custom roles`() {
        val taken = policy(UUID.randomUUID())
        biz.staged(taken)
        biz.applied(BusinessAdminCommand.CreateCustomRole(UUID.randomUUID(), "custom.taken"), admin)
        val permission = biz.permission(UUID.randomUUID())
        val role = biz.role(UUID.randomUUID(), emptySet())

        listOf(permission, role, policy(UUID.randomUUID())).forEach { request ->
            biz.stageRefused(request.copy(code = "custom.taken")) shouldBe conflict("definition_code_taken")
            biz.stageRefused(request.copy(code = taken.code)) shouldBe conflict("definition_code_taken")
        }
        biz.refused(BusinessAdminCommand.CreateCustomRole(UUID.randomUUID(), taken.code), admin) shouldBe
            conflict("role_code_already_reserved")
    }

    @Test
    fun `an unresolved pin is refused`() {
        val pinned = biz.role(UUID.randomUUID(), emptySet()).copy(permissionPins = setOf(PermissionVersionPin(UUID.randomUUID(), 1)))
        biz.stageRefused(pinned) shouldBe conflict("permission_pin_unresolved")
    }

    @Test
    fun `a custom role code is bounded and never claims the reserved names`() {
        val create = { code: String -> BusinessAdminCommand.CreateCustomRole(UUID.randomUUID(), code) }
        biz.refused(create("business.helper"), admin) shouldBe invalid("custom_role_code_reserved_prefix")
        biz.refused(create("any*"), admin) shouldBe invalid("custom_role_code_wildcard_or_space")
        biz.refused(create("two words"), admin) shouldBe invalid("custom_role_code_wildcard_or_space")
        biz.refused(create("x".repeat(97)), admin) shouldBe invalid("custom_role_code_invalid")
    }

    @Test
    fun `retiring a permission moves only the roles whose active version pins it`() {
        val permission = biz.ordinaryPermission(admin)
        val other = biz.ordinaryPermission(admin)
        val active = biz.standardRole(admin, permission)
        val inactive = biz.standardRole(admin, permission)
        biz.staged(biz.role(inactive, setOf(other), version = 2))
        biz.selected(admin, BusinessDefinitionKind.STANDARD_ROLE, inactive, version = 2)
        val custom = biz.customRole(admin, permission)
        val before = listOf(generations(active), generations(inactive), generations(custom, "custom"))

        biz.applied(retire(BusinessDefinitionKind.PERMISSION, permission), admin)

        val after = listOf(generations(active), generations(inactive), generations(custom, "custom"))
        after.map { it.perRole } shouldBe listOf(before[0].perRole + 1, before[1].perRole, before[2].perRole + 1)

        biz.applied(retire(BusinessDefinitionKind.STANDARD_ROLE, active), admin)
        generations(active).perRole shouldBe before[0].perRole + 2
        generations(inactive).perRole shouldBe before[1].perRole
        listOf(generations(active), generations(inactive), generations(custom, "custom")).map { it.eviction }.distinct() shouldBe listOf(1L)
    }

    @Test
    fun `staging and granting move no generation and eviction moves only its own`() {
        val permission = biz.ordinaryPermission(admin)
        val role = biz.standardRole(admin, permission)
        val custom = biz.customRole(admin, permission)
        val before = generations(role) to generations(custom, "custom")

        biz.staged(biz.role(role, emptySet(), version = 2))
        biz.applied(biz.customVersion(custom, setOf(permission), version = 2), admin)
        biz.applied(biz.grant(biz.human(admin), role), admin)
        biz.selected(admin, BusinessDefinitionKind.STANDARD_ROLE, role, version = 1)
        biz.applied(BusinessAdminCommand.ActivateCustomRoleVersion(custom, 1), admin)
        generations(role) to generations(custom, "custom") shouldBe before

        holds(BusinessControlledAuthorityKind.CACHE_EVICTION, admin)
        biz.applied(BusinessAdminCommand.EvictRoleCache(BusinessRoleNamespace.STANDARD, role, "stale"), admin)
        generations(role) shouldBe before.first.copy(eviction = before.first.eviction + 1)
        biz.refused(BusinessAdminCommand.EvictRoleCache(BusinessRoleNamespace.CUSTOM, UUID.randomUUID(), "stale"), admin) shouldBe
            concealed("role_not_found")

        biz.applied(BusinessAdminCommand.ActivateCustomRoleVersion(custom, 2), admin)
        generations(custom, "custom").perRole shouldBe before.second.perRole + 1
    }

    @Test
    fun `a role without its generation row is not changed`() {
        val role = biz.standardRole(admin, biz.ordinaryPermission(admin))
        bed.migrator.update("DELETE FROM business_auth.role_generations WHERE role_id = ?", role)

        biz.refused(retire(BusinessDefinitionKind.STANDARD_ROLE, role), admin) shouldBe impaired("role_generation_missing")
        biz.count("business_auth.standard_roles", "id = '$role' AND retired_at IS NULL") shouldBe 1L
    }

    @Test
    fun `a custom role goes from draft to released to active and ends retired`() {
        val permission = biz.ordinaryPermission(admin)
        val roleId = UUID.randomUUID()
        val activate = BusinessAdminCommand.ActivateCustomRoleVersion(roleId, 1)
        biz.refused(activate, admin) shouldBe concealed("custom_role_not_found")
        biz.applied(BusinessAdminCommand.CreateCustomRole(roleId, "custom.life"), admin)
        biz.refused(activate, admin) shouldBe concealed("custom_role_version_not_found")
        val released = biz.customVersion(roleId, setOf(permission))
        biz.applied(released.copy(status = BusinessDefinitionStatus.DRAFT), admin)
        biz.refused(activate, admin) shouldBe conflict("custom_role_version_not_released")
        biz.applied(released, admin)
        biz.refused(biz.customVersion(roleId, setOf(permission), 2).copy(version = 1), admin) shouldBe conflict("version_digest_conflict")
        biz.applied(activate, admin)

        biz.applied(BusinessAdminCommand.SetCustomRoleStatus(roleId, BusinessCustomRoleStatus.DISABLED, "pause"), admin)
        biz.refused(activate, admin) shouldBe conflict("custom_role_not_active")
        biz.applied(BusinessAdminCommand.SetCustomRoleStatus(roleId, BusinessCustomRoleStatus.RETIRED, "gone"), admin)
        biz.refused(BusinessAdminCommand.SetCustomRoleStatus(roleId, BusinessCustomRoleStatus.ACTIVE, "back"), admin) shouldBe
            conflict("custom_role_retired")
        biz.refused(biz.customVersion(roleId, setOf(permission), 3), admin) shouldBe conflict("custom_role_retired")
    }

    @Test
    fun `a snapshot holds versions selections and reverse references of one revision`() {
        val permission = biz.ordinaryPermission(admin)
        val role = biz.standardRole(admin, permission)
        val custom = biz.customRole(admin, permission)
        val policyId = UUID.randomUUID()
        biz.staged(policy(policyId).copy(permissionPins = setOf(PermissionVersionPin(permission, 1))))

        val snapshot =
            bed.runtime.definitions
                .snapshot(biz.revision())
                .shouldBeInstanceOf<BusinessDefinitionOutcome.Success<BusinessDefinitionSnapshot>>()
                .value

        snapshot.activeSelections[BusinessDefinitionKind.STANDARD_ROLE to role] shouldBe 1
        snapshot.versions.map { it.definitionId }.filter { it in setOf(permission, role, policyId) } shouldContainExactlyInAnyOrder
            listOf(permission, role, policyId)
        val references = PermissionReverseReferences(permission, null, setOf(role to 1), setOf(policyId to 1), setOf(custom to 1))
        snapshot.reverseReferencesByPermission[permission] shouldBe references
        bed.runtime.definitions.reverseReferences(permission) shouldBe BusinessDefinitionOutcome.Success(references)
        bed.runtime.definitions.snapshot(1L) shouldBe
            BusinessDefinitionOutcome.Rejected(conflict("").error, "authorization_revision_mismatch")
    }

    @Test
    fun `every seeded version carries the digest of its own content`() {
        val seeded =
            bed.migrator.query(
                "SELECT content_json::text, content_digest FROM business_auth.permission_versions " +
                    "UNION ALL SELECT content_json::text, content_digest FROM business_auth.standard_role_versions",
            ) { rs, _ -> rs.getString(1) to rs.getString(2) }

        seeded shouldHaveSize SEEDED_VERSIONS
        seeded.forEach { (content, digest) -> withClue(content) { BusinessContentDigest.of(content) shouldBe digest } }
        BusinessContentDigest.of("""{"a":1}""") shouldNotBe BusinessContentDigest.of("""{"a":2}""")
    }

    private companion object {
        const val SEEDED_VERSIONS = 7
        val VERSION_TABLES =
            mapOf(
                BusinessDefinitionKind.PERMISSION to ("permission_versions" to "permission_id"),
                BusinessDefinitionKind.STANDARD_ROLE to ("standard_role_versions" to "role_id"),
                BusinessDefinitionKind.POLICY to ("policy_versions" to "policy_id"),
            )
    }
}
