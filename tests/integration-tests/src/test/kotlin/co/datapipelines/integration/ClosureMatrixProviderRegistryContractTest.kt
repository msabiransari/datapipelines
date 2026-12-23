package co.datapipelines.integration

import co.datapipelines.application.registry.AdmissionUpdateCmd
import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.ProviderBindingUpdateCmd
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RegistryDigests
import co.datapipelines.application.registry.RevokeByRevisionCmd
import co.datapipelines.application.registry.ServiceUpdateCmd
import co.datapipelines.application.registry.TenantBindingUpdateCmd
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.ProviderResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Two-replica closure matrix (A1 i, all ten rows of R2-D4 with dependant denial and control survival) and
 * System-policy-only isolation (A1 l) (#1293 round 4).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClosureMatrixProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_matrix_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `A1 l - turning system_enabled off closes system upstream only and keeps Business resolve green on replica 2`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a1l-sys")
            val shared = WriteFenceTargets.upstreamAuthority("shared", provider.id.toString())
            val sharedBefore = fence(shared).epoch
            r1.systemService
                .updateProvider(superAdmin, provider.id, ProviderUpdateCommand(provider.revision, systemEnabled = false))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            latestTransitionAuthority() shouldBe tripleOf(ClosureScope.Authority("system", AuthorityKind.UPSTREAM, provider.id.toString()))
            fence(shared).epoch shouldBe sharedBefore
            r2.providerRegistry.resolve(RegistrySide.SYSTEM, provider.id).shouldBeInstanceOf<ProviderResolution.Denied>()
            r2.providerRegistry.resolve(RegistrySide.BUSINESS, provider.id).shouldBeInstanceOf<ProviderResolution.Resolved>()
        }
    }

    @Test
    fun `A1 i - every row of R2-D4 closes only its triple, denies its dependant on replica 2, and leaves its control open`() {
        val exercised =
            listOf(
                runProviderTrustRow(),
                runProviderSystemPolicyRow(),
                runProviderBindingRow(),
                runClientRow(),
                runClientAudienceRow(),
                runClientRedirectRow(),
                runServiceRow(),
                runServiceKeyRow(),
                runClientAdmissionRow(),
                runAdmissionScopeRow(),
            )
        exercised shouldContainExactly EXPECTED_TEN_ROWS
    }

    private fun runProviderTrustRow() =
        inMatrix("provider_trust") {
            val (p1, p2) = createProvider("m-p1") to createProvider("m-p2")
            val c = createBrowserClient("m-pt")
            val aud = "aud-m-pt"
            createBinding(p1.id, c.client.id, aud, "P1")
            createBinding(p2.id, c.client.id, aud, "P2")
            val dep = humanDependant(c.client.id, aud, extraFences = setOf(shared(p1.id))).second
            val ctrl = humanDependant(c.client.id, aud, extraFences = setOf(shared(p2.id))).second
            val ctrlBefore = epochsOf(ctrl)
            r1.systemService
                .updateProvider(superAdmin, p1.id, ProviderUpdateCommand(p1.revision, state = AuthProviderRow.STATE_DISABLED))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            assertClosedAndControl(ClosureScope.Authority("shared", AuthorityKind.UPSTREAM, p1.id.toString()), dep, ctrl, ctrlBefore)
        }

    private fun runProviderSystemPolicyRow() =
        inMatrix("provider_system_policy") {
            val p = createProvider("m-ps")
            val c = createBrowserClient("m-psc")
            val aud = "aud-m-psc"
            createBinding(p.id, c.client.id, aud)
            val ctrl = humanDependant(c.client.id, aud, extraFences = setOf(shared(p.id))).second
            val ctrlBefore = epochsOf(ctrl)
            r1.systemService
                .updateProvider(superAdmin, p.id, ProviderUpdateCommand(p.revision, systemEnabled = false))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            latestTransitionAuthority() shouldBe tripleOf(ClosureScope.Authority("system", AuthorityKind.UPSTREAM, p.id.toString()))
            fence(WriteFenceTargets.upstreamAuthority("system", p.id.toString())).closed shouldBe true
            r2.providerRegistry.resolve(RegistrySide.SYSTEM, p.id).shouldBeInstanceOf<ProviderResolution.Denied>()
            admit(ctrl, r2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            ctrlBefore.keys.associateWith { fence(it).epoch } shouldBe ctrlBefore
        }

    private fun runProviderBindingRow() =
        inMatrix("provider_binding") {
            val (p1, p2) = createProvider("m-pb1") to createProvider("m-pb2")
            val c = createBrowserClient("m-pb")
            val aud = "aud-m-pb"
            val b1 = createBinding(p1.id, c.client.id, aud, "B1")
            createBinding(p2.id, c.client.id, aud, "B2")
            val dep = humanDependant(c.client.id, aud, extraFences = setOf(bindingFence(p1.id, c.client.id, aud))).second
            val ctrl = humanDependant(c.client.id, aud, extraFences = setOf(bindingFence(p2.id, c.client.id, aud))).second
            val ctrlBefore = epochsOf(ctrl)
            r1.businessService
                .updateProviderBinding(caller, b1.id, ProviderBindingUpdateCmd(b1.revision, state = "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            assertClosedAndControl(ClosureScope.Authority.providerBinding(NS, p1.id, c.client.id, aud), dep, ctrl, ctrlBefore)
        }

    private fun runClientRow() =
        inMatrix("client") {
            val (c1, c2) = createBrowserClient("m-c1") to createBrowserClient("m-c2")
            val dep = humanDependant(c1.client.id, "aud-m-c1").second
            val ctrl = samePrincipalElsewhere(dep, c2.client.id, "aud-m-c2")
            ctrl.principalId shouldBe dep.principalId
            val ctrlBefore = epochsOf(ctrl)
            r1.businessService
                .updateClient(caller, c1.client.id, ClientUpdateCmd(c1.client.revision, state = "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            assertClosedAndControl(ClosureScope.Authority(NS, AuthorityKind.CLIENT, c1.client.id.toString()), dep, ctrl, ctrlBefore)
        }

    private fun runClientAudienceRow() =
        inMatrix("client_audience") {
            val c = createBrowserClient("m-aud", audiences = listOf("aud-drop", "aud-keep"))
            val dep = humanDependant(c.client.id, "aud-drop").second
            val ctrl = samePrincipalElsewhere(dep, c.client.id, "aud-keep")
            ctrl.principalId shouldBe dep.principalId
            val ctrlBefore = epochsOf(ctrl)
            r1.businessService
                .updateClient(caller, c.client.id, ClientUpdateCmd(c.client.revision, audiences = listOf("aud-keep")))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            assertClosedAndControl(ClosureScope.Authority.clientAudience(NS, c.client.id, "aud-drop"), dep, ctrl, ctrlBefore)
        }

    private fun runClientRedirectRow() =
        inMatrix("client_redirect") {
            val (drop, keep) = "https://m-red.example/drop" to "https://m-red.example/keep"
            val c = createBrowserClient("m-red", redirects = listOf(drop, keep))
            createBinding(RegistryDeployment.SEEDED_PROVIDER, c.client.id, "aud-m-red")
            val entry = enter(c.client.id, RegistryDeployment.SEEDED_PROVIDER, "aud-m-red", exactReturn = keep)
            val (_, ctrl) = humanDependant(c.client.id, "aud-m-red")
            val ctrlBefore = epochsOf(ctrl)
            val dropHex = RegistryDigests.sha256Hex(drop)
            r1.businessService
                .updateClient(caller, c.client.id, ClientUpdateCmd(c.client.revision, redirects = listOf(keep)))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            latestTransitionAuthority() shouldBe tripleOf(ClosureScope.Authority.clientRedirect(NS, c.client.id, dropHex))
            fence(WriteFenceTargets.clientRedirect(NS, c.client.id, dropHex)).closed shouldBe true
            val resolved =
                r2.clientRegistry
                    .resolve(c.client.id, "aud-m-red", ctrl.principalId, BusinessScope.BUSINESS, entry)
                    .shouldBeInstanceOf<ClientResolution.Resolved>()
                    .admission
            (drop in resolved.redirectFenceTargets) shouldBe false
            (keep in resolved.redirectFenceTargets) shouldBe true
            admit(ctrl, r2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            ctrlBefore.keys.associateWith { fence(it).epoch } shouldBe ctrlBefore
        }

    private fun runServiceRow() =
        inMatrix("service") {
            val (c1, c2) = createConfidentialClient("m-s1") to createConfidentialClient("m-s2")
            val (sp1, s1) = createService(c1.client.id, "k1")
            val (sp2, _) = createService(c2.client.id, "k2")
            val dep = serviceDependant(c1.client.id, sp1, "aud-m-s1", "k1").second
            val ctrl = serviceDependant(c2.client.id, sp2, "aud-m-s2", "k2").second
            val ctrlBefore = epochsOf(ctrl)
            r1.businessService
                .revokeService(caller, c1.client.id, RevokeByRevisionCmd(s1.mapping.revision, "gone"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            assertClosedAndControl(ClosureScope.Authority(NS, AuthorityKind.CLIENT, c1.client.id.toString()), dep, ctrl, ctrlBefore)
        }

    private fun runServiceKeyRow() =
        inMatrix("service_key") {
            val c = createConfidentialClient("m-sk")
            val (sp, s) = createService(c.client.id, "k-retire")
            r1.businessService
                .updateService(caller, c.client.id, ServiceUpdateCmd(s.mapping.revision, addKey = keyPin("k-keep")))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val dep = serviceDependant(c.client.id, sp, "aud-m-sk", "k-retire").second
            val audFence = WriteFenceTargets.clientAudience(NS, c.client.id, "aud-m-sk")
            val ctrl = dep.copy(extraFences = setOf(audFence, WriteFenceTargets.serviceKey(NS, c.client.id, "k-keep")))
            val ctrlBefore = epochsOf(ctrl)
            val rev =
                requireNotNull(
                    r1.baseReplica.repositories.identity
                        .findServiceMappingByClient(c.client.id),
                ).revision
            r1.businessService
                .updateService(caller, c.client.id, ServiceUpdateCmd(rev, retireKeyId = s.keys.single().id))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            assertClosedAndControl(ClosureScope.Authority.serviceKey(NS, c.client.id, "k-retire"), dep, ctrl, ctrlBefore)
        }

    private fun runClientAdmissionRow() =
        inMatrix("client_admission") {
            val c = createBrowserClient("m-adm", audiences = listOf("aud-a", "aud-b"))
            val (adm1, dep) = humanDependant(c.client.id, "aud-a")
            val ctrl = samePrincipalElsewhere(dep, c.client.id, "aud-b")
            ctrl.principalId shouldBe dep.principalId
            val ctrlBefore = epochsOf(ctrl)
            r1.businessService
                .updateAdmission(caller, adm1.id, AdmissionUpdateCmd(adm1.revision, "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            assertClosedAndControl(ClosureScope.Authority.clientAdmission(NS, c.client.id, dep.principalId, "aud-a"), dep, ctrl, ctrlBefore)
        }

    private fun runAdmissionScopeRow() =
        inMatrix("admission_scope") {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(true), admin)
            val (t1, t2) = biz.tenant(admin) to biz.tenant(admin)
            val c = createBrowserClient("m-tb")
            val (adm, dep) = humanDependant(c.client.id, "aud-m-tb", BusinessScope.tenant(t1))
            biz.applied(biz.membership(t2, dep.principalId), admin)
            val role2 = biz.ordinaryRole(admin)
            val grant2 = biz.grant(dep.principalId, role2, BusinessScope.tenant(t2)).also { biz.applied(it, admin) }
            createScope(adm.id, BusinessScope.tenant(t2))
            val sid2 = biz.session(admin, c.client.id, dep.principalId, grant2.assignmentId)
            val ctrl =
                dep.copy(
                    roleId = role2,
                    assignmentId = grant2.assignmentId,
                    sid = sid2,
                    scope = BusinessScope.tenant(t2),
                    extraFences = setOf(WriteFenceTargets.admissionScope(NS, adm.id, BusinessScope.tenant(t2))),
                )
            val ctrlBefore = epochsOf(ctrl)
            val scope1Id =
                UUID.fromString(requireNotNull(biz.text("SELECT id::text FROM business_auth.admission_scopes WHERE tenant_id = ?", t1)))
            r1.businessService
                .updateTenantBinding(caller, scope1Id, TenantBindingUpdateCmd(1L, "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            assertClosedAndControl(ClosureScope.Authority.admissionScope(NS, adm.id, BusinessScope.tenant(t1)), dep, ctrl, ctrlBefore)
        }

    private fun inMatrix(
        name: String,
        block: RegistryDeployment.() -> Unit,
    ): String {
        RegistryDeployment.withDeployment(harness, block = block)
        return name
    }

    private fun RegistryDeployment.assertClosedAndControl(
        expected: ClosureScope.Authority,
        dep: RegistryDependant,
        ctrl: RegistryDependant,
        ctrlBefore: Map<FenceTarget, Long?>,
    ) {
        // The control is asserted first, so a closure that ends more than its triple fails on the control (r5 F1).
        admit(ctrl, r2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        ctrlBefore.keys.associateWith { fence(it).epoch } shouldBe ctrlBefore
        admit(dep, r2) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
        latestTransitionAuthority() shouldBe tripleOf(expected)
    }

    private fun shared(id: UUID) = WriteFenceTargets.upstreamAuthority("shared", id.toString())

    private fun bindingFence(
        p: UUID,
        c: UUID,
        aud: String,
    ) = WriteFenceTargets.providerBinding(NS, p, c, aud)

    private fun tripleOf(authority: ClosureScope.Authority): String = authority.closed().let { "${it.namespace}|${it.kind.wire}|${it.id}" }

    private fun RegistryDeployment.epochsOf(dep: RegistryDependant): Map<FenceTarget, Long?> {
        val cmd = writeCommand(dep, r1)
        r1.baseReplica.admissionStore.provisionFences(cmd.fenceTargets.map(harness.digests::fenceKey))
        return cmd.fenceTargets.associateWith { fence(it).epoch }
    }

    private fun RegistryDeployment.latestTransitionAuthority(): String =
        requireNotNull(
            biz.text(
                "SELECT authority_namespace || '|' || authority_kind || '|' || authority_id " +
                    "FROM public.write_transitions ORDER BY created_at DESC LIMIT 1",
            ),
        )

    private companion object {
        const val NS = RegistryDeployment.NS
        val EXPECTED_TEN_ROWS =
            listOf(
                "provider_trust",
                "provider_system_policy",
                "provider_binding",
                "client",
                "client_audience",
                "client_redirect",
                "service",
                "service_key",
                "client_admission",
                "admission_scope",
            )
    }
}
