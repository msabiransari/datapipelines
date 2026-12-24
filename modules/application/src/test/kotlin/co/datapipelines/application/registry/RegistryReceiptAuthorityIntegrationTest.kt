package co.datapipelines.application.registry

import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** Receipt disclosure uses the caller's current authority, including the command's target. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryReceiptAuthorityIntegrationTest {
    private val rig = RegistryRig()
    private val biz = rig.biz
    private val registry = rig.business

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `C2 a - a tenant receipt is concealed when scope coverage ends`() {
        val admin = biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        biz.multiTenant(admin)
        val first = biz.tenant(admin)
        val target = biz.tenant(admin)
        val holder = rig.callers.holding(admin, BusinessSeedPins.TENANTS_MANAGE_ID, scope = BusinessScope.tenant(first))
        val principal = holder.subjectPrincipalId
        val targetGrant = grant(admin, principal, BusinessSeedPins.TENANTS_MANAGE_ID, BusinessScope.tenant(target))
        val caller = holder.copy(tenantId = target)
        val binding = tenantBinding(admin, operator, target)
        val disable = TenantBindingUpdateCmd(binding.revision, "DISABLED", idempotencyKey = "disable")
        val disabled =
            registry
                .updateTenantBinding(caller, binding.id, disable)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessAdmissionScopeRow>>()
                .value
        val restore = TenantBindingUpdateCmd(disabled.revision, "ACTIVE", idempotencyKey = "restore")
        registry.updateTenantBinding(caller, binding.id, restore).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()

        revoke(targetGrant)
        val before = receipts(principal)
        before.size shouldBe 2
        listOf(disable, restore).forEach { command ->
            val absent =
                registry
                    .updateTenantBinding(caller, UUID.randomUUID(), command.copy(idempotencyKey = "unrelated"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            absent.status shouldBe HTTP_NOT_FOUND
            registry.updateTenantBinding(caller, binding.id, command) shouldBe absent
        }
        receipts(principal) shouldBe before
        repeatedAudits(caller) shouldBe 0L
    }

    @Test
    fun `C2 b - service admission receipts require both live permissions`() {
        val admin = biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val holder = rig.callers.holding(admin, BusinessSeedPins.PRINCIPALS_MANAGE_ID)
        val serviceGrant = grant(admin, holder.subjectPrincipalId, BusinessSeedPins.SERVICES_MANAGE_ID, BusinessScope.BUSINESS)
        val client = client(operator, "service-admission", "confidential")
        val service = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(service, BusinessPrincipalKind.SERVICE, ownerPrincipalId = admin), admin)
        val create = AdmissionCreateCmd(client.id, service, "service-admission", idempotencyKey = "create")
        val row =
            registry
                .createAdmission(
                    holder,
                    create,
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        val disable = AdmissionUpdateCmd(row.revision, "DISABLED", idempotencyKey = "disable")
        registry.updateAdmission(holder, row.id, disable).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()

        revoke(serviceGrant)
        val before = receipts(holder.subjectPrincipalId)
        before.size shouldBe 2
        val absent =
            registry
                .createAdmission(holder, create.copy(idempotencyKey = "unrelated"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        absent.status shouldBe HTTP_FORBIDDEN
        absent.reason shouldBe "services_manage_required"
        registry.createAdmission(holder, create) shouldBe absent
        registry.updateAdmission(holder, row.id, disable) shouldBe absent
        registry.updateAdmission(holder, row.id, disable.copy(idempotencyKey = "unrelated")) shouldBe absent
        receipts(holder.subjectPrincipalId) shouldBe before
        repeatedAudits(holder) shouldBe 0L
    }

    @Test
    fun `C2 c - begin rejections are answered after the locked authority and digest check`() {
        val admin = biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val holder = rig.callers.holding(admin, BusinessSeedPins.CLIENTS_MANAGE_ID)
        val client = client(operator, "closure-receipt", "confidential")
        val disable = ClientUpdateCmd(client.revision, state = "DISABLED", idempotencyKey = "disable")
        val disabled =
            registry
                .updateClient(holder, client.id, disable)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        // Restore first so the current-revision retry also takes the reduction path.
        val restored =
            registry
                .updateClient(operator, client.id, ClientUpdateCmd(disabled.revision, state = "ACTIVE"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val changed = disable.copy(expectedRevision = restored.revision)
        val mismatch = registry.updateClient(holder, client.id, changed).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        mismatch.status shouldBe HTTP_CONFLICT
        mismatch.reason shouldBe "idempotency_digest_mismatch"

        revoke(biz.assignmentOf(holder.subjectPrincipalId))
        val absent =
            registry
                .updateClient(holder, client.id, changed.copy(idempotencyKey = "unrelated"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        absent.status shouldBe HTTP_FORBIDDEN
        registry.updateClient(holder, client.id, disable) shouldBe absent
        registry.updateClient(holder, client.id, changed) shouldBe absent
        rig.count("public.write_transitions", "authority_id = ?", client.id.toString()) shouldBe 1L
    }

    private fun tenantBinding(
        admin: UUID,
        operator: BusinessBrowserPrincipal,
        tenant: UUID,
    ): BusinessAdmissionScopeRow {
        val client = client(operator, "tenant-receipt", "browser")
        val subject = biz.human(admin)
        biz.member(admin, tenant, subject)
        val admission =
            registry
                .createAdmission(operator, AdmissionCreateCmd(client.id, subject, "tenant-receipt"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        return registry
            .createTenantBinding(operator, TenantBindingCreateCmd(admission.id, "tenant", tenant))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessAdmissionScopeRow>>()
            .value
    }

    private fun client(
        operator: BusinessBrowserPrincipal,
        code: String,
        kind: String,
    ) = registry
        .createClient(
            operator,
            ClientCreateCmd(
                code,
                displayName = code,
                kind = kind,
                browserOrigin = "https://example.test".takeIf { kind == "browser" },
                redirects = listOf("https://example.test/return").filter { kind == "browser" },
                audiences = listOf(code),
            ),
        ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        .value.client

    private fun grant(
        admin: UUID,
        principal: UUID,
        permission: UUID,
        scope: BusinessScope,
    ): UUID {
        scope.tenantId?.let { biz.member(admin, it, principal) }
        val role = biz.standardRole(admin, permission)
        return biz.granted(admin, biz.grant(principal, role, scope), approved = true)
    }

    private fun revoke(id: UUID) {
        rig.bed.migrator.update(
            "UPDATE business_auth.assignments SET status = 'REVOKED', revoked_at = clock_timestamp() WHERE id = ?",
            id,
        ) shouldBe 1
    }

    private fun receipts(principal: UUID): List<String> =
        rig.bed.migrator
            .queryForList(
                "SELECT row_to_json(r)::text FROM business_auth.command_receipts r WHERE caller_principal_id = ? ORDER BY id",
                String::class.java,
                principal,
            ).map { checkNotNull(it) { "row_to_json of a row is never NULL" } }

    private fun repeatedAudits(caller: BusinessBrowserPrincipal): Long =
        rig.count("business_auth.audit_events", "correlation_id = ? AND outcome = 'REPEATED'", caller.correlationId)

    private companion object {
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val HTTP_CONFLICT = 409
    }
}
