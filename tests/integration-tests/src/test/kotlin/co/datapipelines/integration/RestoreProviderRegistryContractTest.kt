package co.datapipelines.integration

import co.datapipelines.application.admission.TerminalRecordOutcome
import co.datapipelines.application.registry.AdmissionUpdateCmd
import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.ProviderBindingUpdateCmd
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RevokeByRevisionCmd
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * #1325 post-settlement restore across all five targets (A1 j) and two-membership isolation on the active runtime (A1 k)
 * (#1293 round 4).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RestoreProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_restore_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `A1 j - all five targets restore only after settlement at epoch + 1 and never revive old sessions or writes`() {
        val exercised =
            listOf(
                verifyProviderBindingRestore(),
                verifyRegistryClientRestore(),
                verifyRegistryAdmissionRestore(),
                verifyPortPrincipalRestore(),
                verifyPortClientRestore(),
            )
        exercised shouldContainExactly EXPECTED_FIVE_TARGETS
    }

    @Test
    fun `A1 k - ending one of two tenant memberships denies that membership and keeps the other admitted`() {
        RegistryDeployment.withDeployment(harness) {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(true), admin)
            val (t1, t2) = biz.tenant(admin) to biz.tenant(admin)
            val c = createBrowserClient("a1k-web")
            val aud = "aud-a1k-web"
            val (adm, dep1) = humanDependant(c.client.id, aud, BusinessScope.tenant(t1))
            biz.applied(biz.membership(t2, dep1.principalId), admin)
            val role2 = biz.ordinaryRole(admin)
            val grant2 = biz.grant(dep1.principalId, role2, BusinessScope.tenant(t2)).also { biz.applied(it, admin) }
            createScope(adm.id, BusinessScope.tenant(t2))
            val sid2 = biz.session(admin, c.client.id, dep1.principalId, grant2.assignmentId)
            val dep2 = RegistryDependant(dep1.principalId, c.client.id, aud, role2, grant2.assignmentId, sid2, BusinessScope.tenant(t2))

            biz.applied(biz.membership(t1, dep1.principalId, BusinessMembershipStatus.DISABLED), admin)
            admit(dep1, r2) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            admit(dep2, r2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }

    private fun verifyProviderBindingRestore(): String {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("rst-pb")
            val c = createBrowserClient("rst-pbw")
            val aud = "aud-rst-pbw"
            val binding = createBinding(provider.id, c.client.id, aud)
            val targetFence = WriteFenceTargets.providerBinding(NS, provider.id, c.client.id, aud)
            val dep = humanDependant(c.client.id, aud, extraFences = setOf(targetFence)).second
            assertRegistryRestoreCycle(
                RegistryRestoreSpec(dep, targetFence, "business_auth.provider_bindings", binding.id, endsSession = false),
                disable = {
                    val cmd = ProviderBindingUpdateCmd(binding.revision, state = "DISABLED")
                    r1.businessService.updateProviderBinding(caller, binding.id, cmd)
                },
                restore = { rev ->
                    r1.businessService.updateProviderBinding(caller, binding.id, ProviderBindingUpdateCmd(rev, state = "ACTIVE"))
                },
                revoke = { rev -> r1.businessService.revokeProviderBinding(caller, binding.id, RevokeByRevisionCmd(rev, "done")) },
            )
        }
        return "registry_provider_binding"
    }

    private fun verifyRegistryClientRestore(): String {
        RegistryDeployment.withDeployment(harness) {
            val c = createBrowserClient("rst-cli")
            val targetFence = WriteFenceTargets.client(NS, c.client.id.toString())
            val dep = humanDependant(c.client.id, "aud-rst-cli").second
            assertRegistryRestoreCycle(
                RegistryRestoreSpec(dep, targetFence, "business_auth.clients", c.client.id, endsSession = true),
                disable = { r1.businessService.updateClient(caller, c.client.id, ClientUpdateCmd(c.client.revision, state = "DISABLED")) },
                restore = { rev -> r1.businessService.updateClient(caller, c.client.id, ClientUpdateCmd(rev, state = "ACTIVE")) },
                revoke = { rev -> r1.businessService.revokeClient(caller, c.client.id, RevokeByRevisionCmd(rev, "done")) },
            )
        }
        return "registry_client"
    }

    private fun verifyRegistryAdmissionRestore(): String {
        RegistryDeployment.withDeployment(harness) {
            val c = createBrowserClient("rst-adm")
            val (adm, dep) = humanDependant(c.client.id, "aud-rst-adm")
            val targetFence = WriteFenceTargets.clientAdmission(NS, c.client.id, dep.principalId, "aud-rst-adm")
            assertRegistryRestoreCycle(
                RegistryRestoreSpec(dep, targetFence, "business_auth.client_admissions", adm.id, endsSession = true),
                disable = { r1.businessService.updateAdmission(caller, adm.id, AdmissionUpdateCmd(adm.revision, "DISABLED")) },
                restore = { rev -> r1.businessService.updateAdmission(caller, adm.id, AdmissionUpdateCmd(rev, "ACTIVE")) },
                revoke = { rev -> r1.businessService.revokeAdmission(caller, adm.id, RevokeByRevisionCmd(rev, "done")) },
            )
        }
        return "registry_admission"
    }

    private fun verifyPortPrincipalRestore(): String {
        RegistryDeployment.withDeployment(harness) {
            val c = createBrowserClient("rst-pr")
            val dep = humanDependant(c.client.id, "aud-rst-pr").second
            assertPortRestoreCycle(
                dep = dep,
                targetFence = WriteFenceTargets.principal(NS, dep.principalId.toString()),
                table = "business_auth.principals",
                rowId = dep.principalId,
                disableCmd = BusinessAdminCommand.SetPrincipalStatus(dep.principalId, BusinessPrincipalStatus.DISABLED, "hold"),
                restoreCmd = BusinessAdminCommand.SetPrincipalStatus(dep.principalId, BusinessPrincipalStatus.ACTIVE, "back"),
            )
        }
        return "port_principal"
    }

    private fun verifyPortClientRestore(): String {
        RegistryDeployment.withDeployment(harness) {
            val c = createBrowserClient("rst-pc")
            val dep = humanDependant(c.client.id, "aud-rst-pc").second
            assertPortRestoreCycle(
                dep = dep,
                targetFence = WriteFenceTargets.client(NS, c.client.id.toString()),
                table = "business_auth.clients",
                rowId = c.client.id,
                disableCmd = BusinessAdminCommand.SetClientEnabled(c.client.id, false, "hold"),
                restoreCmd = BusinessAdminCommand.SetClientEnabled(c.client.id, true, "back"),
            )
        }
        return "port_client"
    }

    private data class RegistryRestoreSpec(
        val dep: RegistryDependant,
        val targetFence: FenceTarget,
        val table: String,
        val rowId: UUID,
        val endsSession: Boolean,
    )

    private fun RegistryDeployment.assertRegistryRestoreCycle(
        spec: RegistryRestoreSpec,
        disable: () -> RegistryCommandOutcome<*>,
        restore: (Long) -> RegistryCommandOutcome<*>,
        revoke: (Long) -> RegistryCommandOutcome<*>,
    ) {
        val oldWrite = admit(spec.dep, r1).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
        val oldEpoch = admissionFenceEpoch(oldWrite.decisionId, spec.targetFence)
        disable().shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
        val disabledRev = rowRevision(spec.table, spec.rowId)
        val closedFence = fence(spec.targetFence)
        val unsettled = restore(disabledRev).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        unsettled.status shouldBe HTTP_CONFLICT
        unsettled.reason shouldBe "settlement_pending"
        fence(spec.targetFence) shouldBe closedFence

        biz.sweep(r2.baseReplica)
        restore(disabledRev).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        assertRestoredCommon(spec.targetFence, closedFence.epoch!!, oldWrite.decisionId, oldWrite.commandDigest, oldEpoch)
        rowRevision(spec.table, spec.rowId) shouldBeGreaterThan disabledRev
        val freshDep = if (spec.endsSession) reopenSession(spec.dep) else spec.dep
        admit(freshDep, r2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

        val revNow = rowRevision(spec.table, spec.rowId)
        revoke(revNow).shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
        biz.sweep(r2.baseReplica)
        restore(revNow + 1).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().status shouldBe HTTP_CONFLICT
        fence(spec.targetFence).closed shouldBe true
    }

    private fun RegistryDeployment.assertPortRestoreCycle(
        dep: RegistryDependant,
        targetFence: FenceTarget,
        table: String,
        rowId: UUID,
        disableCmd: BusinessAdminCommand,
        restoreCmd: BusinessAdminCommand,
    ) {
        val oldWrite = admit(dep, r1).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
        val oldEpoch = admissionFenceEpoch(oldWrite.decisionId, targetFence)
        biz.send(disableCmd, ContractSender(admin)).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
        val disabledRev = rowRevision(table, rowId)
        val closedFence = fence(targetFence)
        biz.refused(restoreCmd, ContractSender(admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
        fence(targetFence) shouldBe closedFence

        biz.sweep(r2.baseReplica)
        biz.applied(restoreCmd, admin)
        assertRestoredCommon(targetFence, closedFence.epoch!!, oldWrite.decisionId, oldWrite.commandDigest, oldEpoch)
        rowRevision(table, rowId) shouldBeGreaterThan disabledRev
        admit(reopenSession(dep), r2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
    }

    private fun RegistryDeployment.reopenSession(dep: RegistryDependant): RegistryDependant {
        biz.sessionState(requireNotNull(dep.sid)) shouldBe "REVOKED"
        return dep.copy(sid = biz.session(admin, dep.clientId, dep.principalId, dep.assignmentId))
    }

    private fun RegistryDeployment.assertRestoredCommon(
        targetFence: FenceTarget,
        closingEpoch: Long,
        oldDecisionId: UUID,
        oldDigest: Digest32,
        oldEpoch: Long,
    ) {
        fence(targetFence) shouldBe ContractFenceRead(closingEpoch + 1L, closed = false)
        biz.text("SELECT state FROM public.write_admissions WHERE decision_id = ?", oldDecisionId) shouldBe "cancelled"
        admissionFenceEpoch(oldDecisionId, targetFence) shouldBe oldEpoch
        val replayedOld =
            r2.baseReplica.admissionStore.recordTerminalOutcome(
                oldDecisionId,
                oldDigest,
                WriterSettlementOutcome.Committed(UUID.randomUUID()),
            )
        replayedOld shouldBe TerminalRecordOutcome.Quarantined("terminal_outcome_conflict")
        biz.text("SELECT state FROM public.write_admissions WHERE decision_id = ?", oldDecisionId) shouldBe "cancelled"
    }

    private fun RegistryDeployment.admissionFenceEpoch(
        decisionId: UUID,
        target: FenceTarget,
    ): Long =
        requireNotNull(
            harness.migrator.queryForObject(
                "SELECT epoch FROM public.write_admission_fences WHERE decision_id = ? AND fence_key = ?",
                Long::class.java,
                decisionId,
                harness.digests.fenceKey(target).bytes(),
            ),
        )

    private fun RegistryDeployment.rowRevision(
        table: String,
        id: UUID,
    ): Long = requireNotNull(biz.text("SELECT revision::text FROM $table WHERE id = ?", id)).toLong()

    private companion object {
        const val NS = RegistryDeployment.NS
        const val HTTP_CONFLICT = 409
        val EXPECTED_FIVE_TARGETS =
            listOf("registry_provider_binding", "registry_client", "registry_admission", "port_principal", "port_client")
    }
}
