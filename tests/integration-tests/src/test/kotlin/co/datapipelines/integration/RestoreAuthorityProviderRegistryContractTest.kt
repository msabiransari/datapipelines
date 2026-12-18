package co.datapipelines.integration

import co.datapipelines.application.registry.AdmissionUpdateCmd
import co.datapipelines.application.registry.ProviderBindingUpdateCmd
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RegistryIdentityKeys
import co.datapipelines.application.registry.TenantBindingUpdateCmd
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import java.sql.SQLException
import java.util.UUID

/** F4 c: authority ends after routing a restore but before the locked caller check. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RestoreAuthorityProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_restore_authority_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `F4 c - provider binding restore holds its fence but loses caller authority under the anchor`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("restore-pb")
            val client = createBrowserClient("restore-pb").client
            val audience = "aud-restore-pb"
            val row = createBinding(provider.id, client.id, audience)
            val target = WriteFenceTargets.providerBinding(RegistryDeployment.NS, provider.id, client.id, audience)
            val spec =
                RestoreTarget(
                    "provider_binding.update",
                    "provider_bindings",
                    row.id,
                    target,
                    BusinessSeedPins.PROVIDERS_CONFIGURE_ID,
                )
            assertRefusedRestore(spec, row.revision) { requester, revision, state, key ->
                val cmd = ProviderBindingUpdateCmd(revision, state = state, idempotencyKey = key)
                r2.businessService.updateProviderBinding(requester, row.id, cmd)
            }
        }
    }

    @Test
    fun `F4 c - admission restore holds its fence but loses caller authority under the anchor`() {
        RegistryDeployment.withDeployment(harness) {
            val client = createBrowserClient("restore-adm").client
            val row = createAdmission(client.id, biz.human(admin), "aud-restore-adm")
            val target = WriteFenceTargets.clientAdmission(RegistryDeployment.NS, client.id, row.principalId, row.audience)
            val spec =
                RestoreTarget(
                    "admission.update",
                    "client_admissions",
                    row.id,
                    target,
                    BusinessSeedPins.PRINCIPALS_MANAGE_ID,
                    "status",
                )
            assertRefusedRestore(spec, row.revision) { requester, revision, state, key ->
                r2.businessService.updateAdmission(requester, row.id, AdmissionUpdateCmd(revision, state, idempotencyKey = key))
            }
        }
    }

    @Test
    fun `F4 c - tenant binding restore holds its fence but loses caller authority under the anchor`() {
        RegistryDeployment.withDeployment(harness) {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val client = createBrowserClient("restore-tenant").client
            val admission = createAdmission(client.id, biz.human(admin), "aud-restore-tenant")
            val row = createScope(admission.id, scope)
            val target = WriteFenceTargets.admissionScope(RegistryDeployment.NS, admission.id, scope)
            val spec = RestoreTarget("tenant_binding.update", "admission_scopes", row.id, target, BusinessSeedPins.TENANTS_MANAGE_ID)
            assertRefusedRestore(spec, row.revision) { requester, revision, state, key ->
                r2.businessService.updateTenantBinding(requester, row.id, TenantBindingUpdateCmd(revision, state, idempotencyKey = key))
            }
        }
    }

    private data class RestoreTarget(
        val kind: String,
        val table: String,
        val id: UUID,
        val fence: FenceTarget,
        val permission: UUID,
        val stateColumn: String = "state",
    )

    private fun RegistryDeployment.assertRefusedRestore(
        target: RestoreTarget,
        originalRevision: Long,
        update: (BusinessBrowserPrincipal, Long, String, String?) -> RegistryCommandOutcome<*>,
    ) {
        r1.baseReplica.admissionStore.provisionFences(listOf(harness.digests.fenceKey(target.fence)))
        update(caller, originalRevision, "DISABLED", null).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        biz.sweep(r2.baseReplica)
        val revision = originalRevision + 1
        val rowSql = "SELECT ${target.stateColumn} || ':' || revision FROM business_auth.${target.table} WHERE id = ?"
        val fenceBefore = fence(target.fence)
        val transitionBefore = requireNotNull(closingTransition(target.fence))
        fenceBefore.closed shouldBe true
        biz.text(rowSql, target.id) shouldBe "DISABLED:$revision"
        val (grantId, holder) = businessCallerHolding(target.permission)
        val revoke = BusinessAdminCommand.RevokeAssignment(grantId, BusinessScope.BUSINESS, 2L, "revoked")
        val (revoked, restored) =
            race(
                RegistryDeployment.LOCK_INSTALLATION,
                first = { biz.send(revoke, ContractSender(admin)) },
                second = { update(holder, revision, "ACTIVE", RESTORE_KEY) },
                whileWaiting = { assertLocksWhileWaiting(target) },
            )

        revoked.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
        val status =
            when (restored) {
                is RegistryCommandOutcome.Applied -> restored.status
                is RegistryCommandOutcome.Rejected -> restored.status
                else -> error("Expected a completed restore decision: $restored")
            }
        status shouldBe HTTP_FORBIDDEN
        restored.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().code shouldBe BusinessRequestAuthorizer.CODE_NOT_ALLOWED
        biz.text(rowSql, target.id) shouldBe "DISABLED:$revision"
        fence(target.fence) shouldBe fenceBefore
        closingTransition(target.fence) shouldBe transitionBefore
        assertRefusalAuditAndReceipt(target, holder)
        harness.migrator.queryForList("${fenceLockSql(target.fence)} NOWAIT").size shouldBe 1

        update(caller, revision, "ACTIVE", RESTORE_KEY).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe 200
        fence(target.fence) shouldBe ContractFenceRead(requireNotNull(fenceBefore.epoch) + 1, false)
        closingTransition(target.fence) shouldBe null
        biz.text(rowSql, target.id) shouldBe "ACTIVE:${revision + 1}"
    }

    private fun closingTransition(fence: FenceTarget): UUID? =
        harness.migrator.queryForObject(
            "SELECT transition_id FROM public.write_fences WHERE fence_key = ?",
            UUID::class.java,
            harness.digests.fenceKey(fence).bytes(),
        )

    private fun RegistryDeployment.assertLocksWhileWaiting(target: RestoreTarget) {
        val blocked =
            shouldThrow<DataAccessException> {
                harness.migrator.queryForList("${fenceLockSql(target.fence)} NOWAIT")
            }
        blocked.mostSpecificCause.shouldBeInstanceOf<SQLException>().sqlState shouldBe "55P03"
        harness.migrator
            .queryForList(
                "SELECT id FROM business_auth.${target.table} WHERE id = ? FOR UPDATE NOWAIT",
                target.id,
            ).size shouldBe 1
    }

    private fun RegistryDeployment.assertRefusalAuditAndReceipt(
        target: RestoreTarget,
        holder: BusinessBrowserPrincipal,
    ) {
        val key =
            RegistryIdentityKeys.business(
                holder.subjectPrincipalId,
                holder.clientId,
                holder.scopeKind,
                holder.tenantId,
                target.kind,
                target.id.toString(),
                RESTORE_KEY,
            )
        count("business_auth.command_receipts", "command_identity_key = ?", key) shouldBe 0L
        harness.migrator.queryForList(
            "SELECT outcome FROM business_auth.audit_events WHERE correlation_id = ?",
            String::class.java,
            holder.correlationId,
        ) shouldBe listOf("DENIED")
    }

    private companion object {
        const val HTTP_FORBIDDEN = 403
        const val RESTORE_KEY = "f4c-restore"
    }
}
