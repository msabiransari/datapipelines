package co.datapipelines.integration

import co.datapipelines.application.registry.EntryWithdrawCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** Two primary replicas prove the effect of permanently withdrawing an approval on previously resolved writes. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntrySettlementProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_entry_settlement_1338") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `replacement waits for admitted System and Business writes to settle under their withdrawn approvals`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("et-settlement")
            val other = lineage(createProvider("et-unrelated").id, "et-unrelated-b")
            val business = lineage(provider.id, "et-settlement-b")
            val system = systemEntry(provider.id, provider.revision)
            val systemWriter = system.writer(this)
            listOf(r1, r2).forEach { entryTrustAnswers(business, system, it) shouldBe List(ANSWERS) { RESOLVED } }
            val systemWrite = admitSystem(system, systemWriter, r2)
            val businessWrite = admitBusiness(business, r1)
            val shared = fence(business.upstreamFence)
            val replace = ProviderUpdateCommand(provider.revision, clientId = "et-settlement-next", idempotencyKey = "et-settlement")
            val withdrawBusiness = business.withdrawCommand()
            val withdrawSystem = system.withdrawCommand(provider.revision)
            r1.systemService.updateProvider(superAdmin, provider.id, replace).shouldBeRefused(HTTP_CONFLICT, WITHDRAW_FIRST)

            val businessPending = withdrawPending(provider.id, withdrawBusiness, businessWrite)
            val systemPending = withdrawPending(provider.id, withdrawSystem, systemWrite)
            assertOldWritesDenied(business, systemWriter, r1, r2)
            listOf(
                r2,
                r1,
            ).forEach { it.systemService.updateProvider(superAdmin, provider.id, replace).shouldBeRefused(409, WITHDRAW_FIRST) }

            settleLineageWrite(businessWrite, r2)
            r2.systemService.withdrawEntry(superAdmin, provider.id, withdrawBusiness).shouldReplay(businessPending)
            r2.systemService.updateProvider(superAdmin, provider.id, replace).shouldBeRefused(HTTP_CONFLICT, WITHDRAW_FIRST)
            settleLineageWrite(systemWrite, r1)
            r2.systemService.withdrawEntry(superAdmin, provider.id, withdrawSystem).shouldReplay(systemPending)

            r1.systemService.updateProvider(superAdmin, provider.id, replace).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val replaced = requireNotNull(r2.providerRepo.findProviderById(provider.id))
            replaced.trustRevision shouldBe business.pins.providerRevision + 1
            fence(business.upstreamFence) shouldBe shared
            assertWithdrawalReceipts(provider.id, business.pins.approvalId, system.approvalId)
            r2.systemService.updateProvider(superAdmin, provider.id, replace).shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            requireNotNull(r2.providerRepo.findProviderById(provider.id)) shouldBe replaced
            admitBusiness(other, r2)
            verifyRenewedEntries(business, system, replaced.revision)
            onFreshReplicas(business, systemWriter)
        }
    }

    @Test
    fun `withdrawal that wins the approval fence blocks the waiting write on either side`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("et-close-first")
            val business = lineage(provider.id, "et-close-first-b")
            val system = systemEntry(provider.id, provider.revision)
            val writer = system.writer(this)
            settleLineageWrite(admitBusiness(business, r1), r1)
            settleLineageWrite(admitSystem(system, writer, r2), r2)
            listOf(r1, r2).forEach { entryTrustAnswers(business, system, it) shouldBe List(ANSWERS) { RESOLVED } }

            val businessCommand = writeCommand(business.dependant, r2)
            val businessStore = r2.baseReplica.admissionStore
            businessStore.provisionFences(businessCommand.fenceTargets.map(harness.digests::fenceKey))
            closureWins(provider.id, business.approvalFence, business.withdrawCommand()) { businessStore.admit(businessCommand) }
            val systemStore = writer.store(r2)
            closureWins(
                provider.id,
                system.approvalFence,
                system.withdrawCommand(provider.revision),
            ) { systemStore.admit(writer.command()) }
            assertOldWritesDenied(business, writer, r1, r2)
            assertWithdrawalReceipts(provider.id, business.pins.approvalId, system.approvalId)
            onFreshReplicas(business, writer)
        }
    }

    private fun RegistryDeployment.closureWins(
        provider: UUID,
        target: FenceTarget,
        withdraw: EntryWithdrawCommand,
        admitWaiting: () -> WriteAdmissionOutcome,
    ) {
        val admissions = count("public.write_admissions")
        val (closed, refused) =
            race(fenceLockSql(target), { r1.systemService.withdrawEntry(superAdmin, provider, withdraw) }, admitWaiting)
        closed.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        refused shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
        count("public.write_admissions") shouldBe admissions
    }

    private fun RegistryDeployment.withdrawPending(
        provider: UUID,
        command: EntryWithdrawCommand,
        write: WriteAdmissionRecord,
    ): UUID {
        val pending = r2.systemService.withdrawEntry(superAdmin, provider, command).shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
        harness.migrator.queryForList(
            "SELECT decision_id FROM public.write_transition_decisions WHERE transition_id = ?",
            UUID::class.java,
            pending.transitionId,
        ) shouldBe listOf(write.decisionId)
        return pending.transitionId
    }

    private fun RegistryDeployment.admitBusiness(
        business: EntryLineage,
        replica: RegistryContractReplica,
    ): WriteAdmissionRecord =
        admitLineage(business, replica).also {
            assertAdmission(
                it,
                business.dependant.principalId,
                "business",
                business.clientId,
                setOf(business.upstreamFence, business.approvalFence, business.entryFence),
            )
        }

    private fun RegistryDeployment.admitSystem(
        system: SystemEntry,
        writer: SystemEntryAdmissionFixture,
        replica: RegistryContractReplica,
    ): WriteAdmissionRecord {
        val command = writer.command()
        val store = writer.store(replica)
        store.provisionFences(command.fenceTargets.map(harness.digests::fenceKey))
        val record = store.admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
        assertAdmission(record, superAdmin.userId, "system", system.clientId, system.entryFences)
        return record
    }

    private fun RegistryDeployment.assertAdmission(
        write: WriteAdmissionRecord,
        subject: UUID,
        scope: String,
        client: UUID,
        targets: Set<FenceTarget>,
    ) {
        harness.migrator.queryForList(
            "SELECT concat_ws(':', subject_id, scope, client_id) FROM public.write_admissions WHERE decision_id = ?",
            String::class.java,
            write.decisionId,
        ) shouldBe listOf("$subject:$scope:$client")
        val links =
            harness.migrator
                .query(
                    "SELECT encode(fence_key, 'hex'), epoch FROM public.write_admission_fences WHERE decision_id = ?",
                    { rs, _ -> rs.getString(1) to rs.getLong(2) },
                    write.decisionId,
                ).toMap()
        val required = targets.associate { harness.digests.fenceKey(it).hex() to requireNotNull(fence(it).epoch) }
        links.filterKeys { it in required } shouldBe required
    }

    private fun RegistryDeployment.assertOldWritesDenied(
        business: EntryLineage,
        writer: SystemEntryAdmissionFixture,
        vararg replicas: RegistryContractReplica,
    ) {
        val admissions = count("public.write_admissions")
        replicas.forEach { replica ->
            admit(business.dependant, replica) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            writer.store(replica).admit(writer.command()) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
        }
        count("public.write_admissions") shouldBe admissions
    }

    private fun RegistryDeployment.assertWithdrawalReceipts(
        provider: UUID,
        vararg approvals: UUID,
    ) {
        successfulWithdrawals().sorted() shouldBe approvals.map { "$provider/$it" }.sorted()
        approvals.forEach { approval ->
            val belongs = "authority_kind = 'entry_approval' AND authority_id = ? AND state = 'completed'"
            count("public.write_transitions", belongs, approval.toString()) shouldBe 1L
            count(
                "public.auth_registry_commands",
                "command_kind = 'entry.withdraw' AND state = 'APPLIED' AND result_ref = ?",
                "entry_approval:$approval:WITHDRAWN:2",
            ) shouldBe 1L
            fence(WriteFenceTargets.entryApproval(approval.toString())) shouldBe ContractFenceRead(2L, closed = true)
        }
    }

    private fun RegistryDeployment.verifyRenewedEntries(
        business: EntryLineage,
        system: SystemEntry,
        revision: Long,
    ) {
        r1.businessService
            .endClientEntry(caller, business.clientId, business.endCommand())
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        val request = enter(business.clientId, business.providerId, business.request.audience)
        val freshBusiness = EntryLineage(this, business.providerId, business.clientId, request)
        val freshSystem = systemEntry(business.providerId, revision, system.clientId)
        freshBusiness.pins.approvalId shouldNotBe business.pins.approvalId
        freshBusiness.pins.entryId shouldNotBe business.pins.entryId
        freshSystem.approvalId shouldNotBe system.approvalId
        freshSystem.entryId shouldNotBe system.entryId
        val writer = freshSystem.writer(this)
        listOf(r1, r2).forEach {
            system.recheckOn(it) shouldBe "entry_approval_withdrawn"
            business.recheckOn(it) shouldNotBe RESOLVED
            entryTrustAnswers(freshBusiness, freshSystem, it) shouldBe List(ANSWERS) { RESOLVED }
            admitBusiness(freshBusiness, it)
            admitSystem(freshSystem, writer, it)
        }
    }

    private fun RegistryDeployment.onFreshReplicas(
        business: EntryLineage,
        writer: SystemEntryAdmissionFixture,
    ) {
        harness.onTwoReplicas { first, second ->
            val key = RegistryContractReplica.newKeyBase64()
            RegistryContractReplica(first, harness.digests, key).use { left ->
                RegistryContractReplica(second, harness.digests, key).use { right -> assertOldWritesDenied(business, writer, left, right) }
            }
        }
    }

    private companion object {
        const val HTTP_CONFLICT = 409
        const val WITHDRAW_FIRST = "entry_approvals_must_be_withdrawn"
        const val ANSWERS = 4
    }
}
