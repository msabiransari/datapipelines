package co.datapipelines.application.registry

import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.util.UUID

/**
 * Single-replica A2 e (nine tenant-scope refusals), A2 f (service admission dual permission), A2 g (tenant-binding
 * self-change approval quartet and control), and A4 e (one authority per command on client PUT) (#1293 round 4).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryAuthorityRulesIntegrationTest {
    private val rig = RegistryRig()
    private val biz = rig.biz

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `A2 e - the same holders need Business-scope grants to list, read and create`() {
        val admin = biz.bootstrapAdmin()
        val fx = a2eFixture(admin)
        val scope = BusinessScope.tenant(biz.tenant(admin))
        val holders =
            listOf(
                BusinessSeedPins.PROVIDERS_CONFIGURE_ID,
                BusinessSeedPins.SERVICES_MANAGE_ID,
                BusinessSeedPins.PRINCIPALS_MANAGE_ID,
            ).map { rig.callers.holder(admin, it, scope = scope) }
        val commands =
            A2eCommands(
                ProviderBindingCreateCmd(RegistryRig.SEEDED_PROVIDER, fx.browser, "aud-a2e-new", "New"),
                ServiceCreateCmd(fx.otherConf, fx.otherSp),
                AdmissionCreateCmd(fx.browser, biz.human(admin), "aud-a2e-web"),
            )
        val tenantCallers = holders.map { it.caller }
        val deniedChecks = a2eChecks(fx, commands, tenantCallers)
        val before = A2E_TABLES.associateWith { rig.count(it) }
        deniedChecks.map { it.first } shouldContainExactly EXPECTED_NINE_A2E
        deniedChecks.forEach { (name, call) ->
            withClue(name) {
                val refusal = call().shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                refusal.status shouldBe HTTP_FORBIDDEN
                refusal.code shouldBe BusinessRequestAuthorizer.CODE_NOT_ALLOWED
            }
        }
        A2E_TABLES.associateWith { rig.count(it) } shouldBe before

        val businessCallers = holders.map { rig.callers.grantAtBusinessScope(admin, it) }
        tenantCallers.zip(businessCallers).forEach { (tenant, business) ->
            business.subjectPrincipalId shouldBe tenant.subjectPrincipalId
            business.clientId shouldBe tenant.clientId
            business.audience shouldBe tenant.audience
        }
        val allowedChecks = a2eChecks(fx, commands, businessCallers)
        allowedChecks.map { it.first } shouldContainExactly EXPECTED_NINE_A2E
        allowedChecks.forEach { (name, call) ->
            val expected = if (name.endsWith(":create")) RegistryCommandOutcome.HTTP_CREATED else RegistryCommandOutcome.HTTP_OK
            withClue(name) { call().shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe expected }
        }
        A2E_TABLES.associateWith { rig.count(it) } shouldBe before.mapValues { it.value + 1 }
        assertCreatedRows(commands)
    }

    private data class A2eCommands(
        val binding: ProviderBindingCreateCmd,
        val service: ServiceCreateCmd,
        val admission: AdmissionCreateCmd,
    )

    private fun assertCreatedRows(commands: A2eCommands) {
        val (binding, service, admission) = commands
        rig.count(A2E_TABLES[0], "client_id = ? AND audience = ?", binding.clientId, binding.audience) shouldBe 1L
        rig.count(A2E_TABLES[1], "client_id = ? AND service_principal_id = ?", service.clientId, service.servicePrincipalId) shouldBe 1L
        rig.count(
            A2E_TABLES[2],
            "client_id = ? AND principal_id = ? AND audience = ?",
            admission.clientId,
            admission.principalId,
            admission.audience,
        ) shouldBe 1L
    }

    private data class A2eFixture(
        val browser: UUID,
        val conf: UUID,
        val otherConf: UUID,
        val otherSp: UUID,
        val bindingId: UUID,
        val admissionId: UUID,
    )

    private fun a2eFixture(admin: UUID): A2eFixture {
        val op = rig.callers.live(admin)
        biz.multiTenant(admin)
        val browser = browserClient(op, "a2e-web", listOf("aud-a2e-web", "aud-a2e-new"))
        val conf = confidentialClient(op, "a2e-svc")
        val binding =
            rig.business
                .createProviderBinding(op, ProviderBindingCreateCmd(RegistryRig.SEEDED_PROVIDER, browser.id, "aud-a2e-web", "SSO"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
                .value
        val (sp, sp2) = UUID.randomUUID() to UUID.randomUUID()
        listOf(sp, sp2).forEach { biz.applied(BusinessAdminCommand.CreatePrincipal(it, BusinessPrincipalKind.SERVICE, admin), admin) }
        rig.business.createService(op, ServiceCreateCmd(conf.id, sp)).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        val adm =
            rig.business
                .createAdmission(op, AdmissionCreateCmd(browser.id, biz.human(admin), "aud-a2e-web"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        val otherConf = confidentialClient(op, "a2e-svc2")
        return A2eFixture(browser.id, conf.id, otherConf.id, sp2, binding.id, adm.id)
    }

    private fun a2eChecks(
        fx: A2eFixture,
        commands: A2eCommands,
        callers: List<BusinessBrowserPrincipal>,
    ): List<Pair<String, () -> RegistryCommandOutcome<*>>> {
        val (pbHolder, svcHolder, admHolder) = callers
        return listOf(
            "provider-bindings:list" to { rig.business.listProviderBindings(pbHolder) },
            "provider-bindings:item" to { rig.business.getProviderBinding(pbHolder, fx.bindingId) },
            "provider-bindings:create" to { rig.business.createProviderBinding(pbHolder, commands.binding) },
            "services:list" to { rig.business.listServices(svcHolder) },
            "services:item" to { rig.business.getService(svcHolder, fx.conf) },
            "services:create" to { rig.business.createService(svcHolder, commands.service) },
            "admissions:list" to { rig.business.listAdmissions(admHolder) },
            "admissions:item" to { rig.business.getAdmission(admHolder, fx.admissionId) },
            "admissions:create" to { rig.business.createAdmission(admHolder, commands.admission) },
        )
    }

    @Test
    fun `A2 f - service admission needs both principals_manage and services_manage`() {
        val admin = biz.bootstrapAdmin()
        val op = rig.callers.live(admin)
        val conf = confidentialClient(op, "a2f-svc")
        val sp = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(sp, BusinessPrincipalKind.SERVICE, admin), admin)
        val cmd = AdmissionCreateCmd(conf.id, sp, "aud-a2f-svc")

        val onlyPrincipals = rig.callers.holding(admin, BusinessSeedPins.PRINCIPALS_MANAGE_ID)
        val refused = rig.business.createAdmission(onlyPrincipals, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        refused.status shouldBe HTTP_FORBIDDEN
        refused.reason shouldBe "services_manage_required"
        rig.count("business_auth.client_admissions", "client_id = ? AND principal_id = ?", conf.id, sp) shouldBe 0L

        val both = rig.callers.holding(admin, BusinessSeedPins.PRINCIPALS_MANAGE_ID, BusinessSeedPins.SERVICES_MANAGE_ID)
        val created = rig.business.createAdmission(both, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        created.status shouldBe RegistryCommandOutcome.HTTP_CREATED
        rig.count("business_auth.client_admissions", "client_id = ? AND principal_id = ?", conf.id, sp) shouldBe 1L
    }

    @Test
    fun `A2 g - tenant binding on caller's own admission requires distinct one-time approval while another principal needs none`() {
        val admin = biz.bootstrapAdmin()
        val op = rig.callers.live(admin)
        biz.multiTenant(admin)
        val (t1, t2, t3) = Triple(biz.tenant(admin), biz.tenant(admin), biz.tenant(admin))
        listOf(t1, t2, t3).forEach { biz.member(admin, it, admin) }
        val browser = browserClient(op, "a2g-tb")
        val approver = biz.approver(admin)

        val selfAdmCmd = AdmissionCreateCmd(browser.id, admin, "aud-a2g-tb")
        val selfAdmApproval = recordApproval(selfAdmCmd, admin, approver, "admission.create" to null, BusinessScope.BUSINESS)
        val selfAdm =
            rig.business
                .createAdmission(op, selfAdmCmd.copy(approvalId = selfAdmApproval))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value

        // 1. No approval -> 403 approval_required.
        val bare = TenantBindingCreateCmd(selfAdm.id, "tenant", t1)
        val noApproval = rig.business.createTenantBinding(op, bare).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        noApproval.status shouldBe HTTP_FORBIDDEN
        noApproval.reason shouldBe "approval_required"

        // 2. Distinct APPROVAL holder approval -> 201 and approval reads CONSUMED.
        val approval = recordApproval(bare, admin, approver, "tenant_binding.create" to null, BusinessScope.tenant(t1))
        val created =
            rig.business
                .createTenantBinding(op, bare.copy(approvalId = approval))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        created.status shouldBe RegistryCommandOutcome.HTTP_CREATED
        rig.text("SELECT status FROM business_auth.approvals WHERE id = ?", approval) shouldBe "CONSUMED"

        // 3. Reusing the consumed approval -> 409 approval_already_used.
        val secondUse =
            rig.business
                .createTenantBinding(op, TenantBindingCreateCmd(selfAdm.id, "tenant", t2, approvalId = approval))
                .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        secondUse.status shouldBe HTTP_CONFLICT
        secondUse.reason shouldBe "approval_already_used"

        // 4. Controlled authority unconfigured -> 503 approval_authority_unconfigured.
        val thirdCmd = TenantBindingCreateCmd(selfAdm.id, "tenant", t3)
        val pending = recordApproval(thirdCmd, admin, biz.human(admin), "tenant_binding.create" to null, BusinessScope.tenant(t3))
        rig.bed.controlled.clear()
        val unconfigured =
            rig.business
                .createTenantBinding(op, thirdCmd.copy(approvalId = pending))
                .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        unconfigured.status shouldBe HTTP_UNAVAILABLE
        unconfigured.reason shouldBe "approval_authority_unconfigured"

        // 5. Control: tenant binding on another principal's admission needs no approval.
        val other = biz.human(admin).also { biz.member(admin, t1, it) }
        val otherAdm =
            rig.business
                .createAdmission(op, AdmissionCreateCmd(browser.id, other, "aud-a2g-tb"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        rig.business
            .createTenantBinding(op, TenantBindingCreateCmd(otherAdm.id, "tenant", t1))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            .status shouldBe RegistryCommandOutcome.HTTP_CREATED
    }

    @Test
    fun `A4 e - a client PUT dropping both a redirect and an audience answers 409 one_authority_per_command`() {
        val op = rig.callers.live(biz.bootstrapAdmin())
        val client =
            rig.business
                .createClient(
                    op,
                    ClientCreateCmd(
                        code = "a4e-web",
                        displayName = "A4e",
                        kind = "browser",
                        browserOrigin = "https://a4e-web.test",
                        redirects = listOf("https://a4e-web.test/a", "https://a4e-web.test/b"),
                        audiences = listOf("aud-1", "aud-2"),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val fencesBefore = rig.count("public.write_fences")
        val receiptsBefore = rig.count("business_auth.command_receipts")
        val refused =
            rig.business
                .updateClient(
                    op,
                    client.id,
                    ClientUpdateCmd(
                        expectedRevision = client.revision,
                        redirects = listOf("https://a4e-web.test/a"),
                        audiences = listOf("aud-1"),
                        idempotencyKey = "a4e-both",
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        refused.status shouldBe HTTP_CONFLICT
        refused.reason shouldBe "one_authority_per_command"
        val redSql = "SELECT state || ':' || revision FROM business_auth.client_redirects WHERE exact_uri = ?"
        rig.text(redSql, "https://a4e-web.test/b") shouldBe "ACTIVE:1"
        rig.text("SELECT state || ':' || revision FROM business_auth.client_audiences WHERE audience = ?", "aud-2") shouldBe "ACTIVE:1"
        rig.count("public.write_fences") shouldBe fencesBefore
        rig.count("business_auth.command_receipts") shouldBe receiptsBefore
    }

    private fun recordApproval(
        command: Any,
        initiator: UUID,
        approver: UUID,
        change: Pair<String, UUID?>,
        scope: BusinessScope,
    ): UUID {
        rig.bed.controlled.give(BusinessControlledAuthorityKind.APPROVAL, approver)
        val approvalId = UUID.randomUUID()
        val digest = rig.digester.digest(change.first, change.second?.toString(), command, setOf("approvalId"))
        biz.applied(
            BusinessAdminCommand.RecordApproval(
                approvalId = approvalId,
                initiatorPrincipalId = initiator,
                targetScope = scope,
                changeDigest = digest,
                expectedRevisionsJson = """{"authorization_revision":${biz.revision() + 1}}""",
                expiresAt = biz.now().plus(Duration.ofMinutes(10)),
            ),
            approver,
        )
        return approvalId
    }

    private fun browserClient(
        op: co.datapipelines.auth.BusinessBrowserPrincipal,
        code: String,
        audiences: List<String> = listOf("aud-$code"),
    ) = rig.business
        .createClient(
            op,
            ClientCreateCmd(
                code = code,
                displayName = code,
                kind = "browser",
                browserOrigin = "https://$code.test",
                redirects = listOf("https://$code.test/cb"),
                audiences = audiences,
            ),
        ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        .value.client

    private fun confidentialClient(
        op: co.datapipelines.auth.BusinessBrowserPrincipal,
        code: String,
    ) = rig.business
        .createClient(op, ClientCreateCmd(code, code, "confidential", audiences = listOf("aud-$code")))
        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        .value.client

    private companion object {
        const val HTTP_FORBIDDEN = 403
        const val HTTP_CONFLICT = 409
        const val HTTP_UNAVAILABLE = 503
        val A2E_TABLES =
            listOf("business_auth.provider_bindings", "business_auth.service_mappings", "business_auth.client_admissions")
        val EXPECTED_NINE_A2E =
            listOf(
                "provider-bindings:list",
                "provider-bindings:item",
                "provider-bindings:create",
                "services:list",
                "services:item",
                "services:create",
                "admissions:list",
                "admissions:item",
                "admissions:create",
            )
    }
}
