package co.datapipelines.integration

import co.datapipelines.application.registry.ClientCreateCmd
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.authorization.BusinessAdminCommand
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * #1338: what a restored checkpoint, with the existing quarantine step, brings back of withdrawn and ended entries, and that
 * replaying a withdrawal or an end closes the entry it names. This proves the replay mechanics only. The test knows every
 * change made after its checkpoint; an operator does not, so a complete replay here is no ground for reopening an
 * installation (Metadata DB §7.18, #1327).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryRestoreProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_entry_restore_1338") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `a restore keeps what was withdrawn before the checkpoint and brings back what ended after it`() {
        val taken = checkpointed()

        harness.restore(taken.file)

        RegistryDeployment.withDeployment(harness, encKey = taken.encKey, reopen = taken.admin) {
            biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "restored entry checkpoint"), admin)
            val fresh = RegistryContractFixtures.businessAdminCaller(biz, admin)

            stateOf(taken.one) shouldBe "WITHDRAWN:2/ACTIVE:1"
            fence(taken.one.approvalFence) shouldBe taken.closed
            listOf(r1, r2).forEach { taken.one.recheckOn(it) shouldBe "entry_approval_withdrawn" }
            assertOldSessionRefused(taken.session, fresh)

            // The checkpoint knows neither the later withdrawal nor the later end. Replaying each closes it again, which is
            // necessary and not enough to reopen (§7.18).
            listOf(taken.two, taken.three).forEach {
                stateOf(it) shouldBe "ACTIVE:1/ACTIVE:1"
                it.recheckOn(r2) shouldBe RESOLVED
            }
            r1.systemService
                .withdrawEntry(superAdmin, taken.two.providerId, taken.two.withdrawCommand(r1))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            r1.businessService
                .endClientEntry(fresh, taken.three.clientId, taken.three.endCommand())
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            listOf(taken.two, taken.three).map { it.recheckOn(r2) } shouldBe listOf("entry_approval_withdrawn", "entry_ended")
        }
    }

    /** Approval one withdrawn and settled, two and three live at the checkpoint; two withdrawn and three ended after it. */
    private fun checkpointed(): Checkpoint {
        val encKey = RegistryContractReplica.newKeyBase64()
        var taken: Checkpoint? = null
        RegistryDeployment.withDeployment(harness, encKey = encKey) {
            val provider = createProvider("er").id
            val (one, two, three) = List(ENTRIES) { lineage(provider, "er-${it + 1}") }
            val write = admitLineage(one, r1)
            r1.systemService
                .withdrawEntry(superAdmin, provider, one.withdrawCommand())
                .shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
            settleLineageWrite(write, r2)
            val closed = fence(one.approvalFence).also { it.closed shouldBe true }
            count("public.write_transitions", "state = 'completed'") shouldBe 1L
            val file = harness.checkpoint()

            r1.systemService
                .withdrawEntry(superAdmin, provider, two.withdrawCommand())
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            r1.businessService
                .endClientEntry(caller, three.clientId, three.endCommand())
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            listOf(stateOf(two), stateOf(three)) shouldBe listOf("WITHDRAWN:2/ACTIVE:1", "ACTIVE:1/ENDED:2")
            taken = Checkpoint(file, encKey, admin, caller, closed, one, two, three)
        }
        return requireNotNull(taken) { "the rehearsal took no checkpoint" }
    }

    private fun RegistryDeployment.stateOf(lineage: EntryLineage): String? =
        biz.text(
            "SELECT a.state || ':' || a.approval_revision || '/' || e.status || ':' || e.entry_revision " +
                "FROM business_auth.client_entries e JOIN public.auth_entry_approvals a USING (approval_id) WHERE e.entry_id = ?",
            lineage.pins.entryId,
        )

    private fun RegistryDeployment.assertOldSessionRefused(
        old: BusinessBrowserPrincipal,
        fresh: BusinessBrowserPrincipal,
    ) {
        biz.sessionState(old.sessionId) shouldBe "REVOKED"
        val create = ClientCreateCmd("er-after", "After restore", "confidential", audiences = listOf("aud-er-after"))
        r1.businessService.createClient(old, create).shouldBeRefused(HTTP_FORBIDDEN, "caller_not_authorized")
        count("business_auth.clients", "code = ?", "er-after") shouldBe 0L
        r1.businessService.createClient(fresh, create).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
    }

    private class Checkpoint(
        val file: String,
        val encKey: String,
        val admin: UUID,
        val session: BusinessBrowserPrincipal,
        val closed: ContractFenceRead,
        val one: EntryLineage,
        val two: EntryLineage,
        val three: EntryLineage,
    )

    private companion object {
        const val HTTP_FORBIDDEN = 403
        const val ENTRIES = 3
    }
}
