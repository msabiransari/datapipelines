package co.datapipelines.integration

import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.ClosureEvidence
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * #1338: the end of one entry on a client that has another, on two replicas, and what the closure reader #1298 will
 * consult says before, while and after the admitted writes settle.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryEndProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_entry_end_1338") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `an administrative entry that ends first denies its waiting write and leaves the tenant entry of the client admitted`() {
        RegistryDeployment.withDeployment(harness) {
            val (chooser, tenant) = twoEntries("ee-first")
            admitLineage(tenant, r2)
            val write = writeCommand(chooser.dependant, r2)
            r2.baseReplica.admissionStore.provisionFences(write.fenceTargets.map(harness.digests::fenceKey))
            inspect(chooser, revision = 1L) shouldBe ClosureEvidence.NotEnded("entry_not_ended")

            val (ended, admission) =
                race(
                    fenceLockSql(chooser.entryFence),
                    first = { r1.businessService.endClientEntry(caller, chooser.clientId, chooser.endCommand()) },
                    second = { r2.baseReplica.admissionStore.admit(write) },
                )

            ended.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            admission shouldBe WriteAdmissionOutcome.Denied(reason = FENCE_CLOSED)
            inspect(chooser).shouldBeInstanceOf<ClosureEvidence.Recorded>() shouldBe
                evidence(chooser, transitionOf(chooser.pins.entryId.toString()), settled = true)
            assertOnlyTheChooserEnded(chooser, tenant)
        }
    }

    @Test
    fun `a write admitted first keeps the end pending and its evidence names that write until it settles`() {
        RegistryDeployment.withDeployment(harness) {
            val (chooser, tenant) = twoEntries("ee-second")
            admitLineage(tenant, r2)
            val write = writeCommand(chooser.dependant, r1)
            r1.baseReplica.admissionStore.provisionFences(write.fenceTargets.map(harness.digests::fenceKey))

            val (admission, ending) =
                race(
                    fenceLockSql(chooser.entryFence),
                    first = { r1.baseReplica.admissionStore.admit(write) },
                    second = { r2.businessService.endClientEntry(caller, chooser.clientId, chooser.endCommand()) },
                )

            val open = admission.shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val pending = ending.shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
            admit(chooser.dependant, r1) shouldBe WriteAdmissionOutcome.Denied(reason = FENCE_CLOSED)
            inspect(chooser) shouldBe evidence(chooser, pending.transitionId, settled = false, open.decisionId)
            assertOnlyTheChooserEnded(chooser, tenant)

            settleLineageWrite(open, r2)

            inspect(chooser) shouldBe evidence(chooser, pending.transitionId, settled = true, open.decisionId)
            r1.businessService.endClientEntry(caller, chooser.clientId, chooser.endCommand()).shouldReplay(pending.transitionId)
            assertOnlyTheChooserEnded(chooser, tenant)
        }
    }

    @Test
    fun `an end no receipt pins, and an unreachable primary, are unprovable and never read as settled`() {
        RegistryDeployment.withDeployment(harness) {
            val one = lineage(createProvider("ee-unproven").id, "ee-unproven-1")
            // No command ends an entry without a receipt: the fixture ends the row by hand.
            harness.migrator.update(
                "UPDATE business_auth.client_entries SET status = 'ENDED', entry_revision = 2, ended_at = now() WHERE entry_id = ?",
                one.pins.entryId,
            ) shouldBe 1
            inspect(one) shouldBe ClosureEvidence.Unavailable("closure_unproven")

            val gone = harness.openReplica()
            val unreachable = RegistryContractReplica(gone, harness.digests, RegistryContractReplica.newKeyBase64())
            gone.close()
            unreachable.businessService.entryClosure
                .shouldNotBeNull()
                .inspect(one.pins.entryId, ENDED_REVISION) shouldBe ClosureEvidence.Unavailable("primary_unavailable")
        }
    }

    @Test
    fun `an end pending at a restart settles on the new replicas with one receipt`() {
        var before: Restarted? = null
        RegistryDeployment.withDeployment(harness) {
            val (chooser, tenant) = twoEntries("ee-restart")
            admitLineage(tenant, r1)
            val open = admitLineage(chooser, r1)
            val pending =
                r1.businessService
                    .endClientEntry(caller, chooser.clientId, chooser.endCommand())
                    .shouldBeInstanceOf<RegistryCommandOutcome.Pending>()
            before = Restarted(admin, caller, chooser, tenant, pending.transitionId, open.decisionId)
        }
        val stopped = requireNotNull(before)
        RegistryDeployment.withDeployment(harness, reopen = stopped.admin) {
            val chooser = stopped.chooser
            inspect(chooser) shouldBe evidence(chooser, stopped.transition, settled = false, stopped.decision)

            biz.sweep(r2.baseReplica)

            inspect(chooser) shouldBe evidence(chooser, stopped.transition, settled = true, stopped.decision)
            r1.businessService
                .endClientEntry(stopped.caller, chooser.clientId, chooser.endCommand())
                .shouldReplay(stopped.transition)
            assertOnlyTheChooserEnded(chooser, stopped.tenant)
        }
    }

    /**
     * The bind holds the installation when the edit arrives, so the edit planned against a client with no entry. Only its
     * second look, under the client row it then locks, can see the entry that returns to this origin.
     */
    @Test
    fun `an origin edit that waited for a bind is refused by the entry the bind left`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("ee-race").id
            val client = createBrowserClient("ee-race").client.id
            createBinding(provider, client, "aud-ee-race", "ee-race")
            val before = clientOrigin(client)

            val (request, edit) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { enter(client, provider, "aud-ee-race") },
                    second = { moveOrigin(client) },
                )

            edit.shouldBeRefused(HTTP_CONFLICT, "client_entries_must_be_ended")
            clientOrigin(client) shouldBe before
            val bound = EntryLineage(this, provider, client, request)
            bound.recheckOn(r2) shouldBe RESOLVED

            r1.businessService
                .endClientEntry(caller, client, bound.endCommand())
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            moveOrigin(client).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            clientOrigin(client).shouldNotBeNull() shouldStartWith "$MOVED_ORIGIN:"
        }
    }

    private fun RegistryDeployment.clientOrigin(client: UUID): String? =
        biz.text("SELECT browser_origin || ':' || revision FROM business_auth.clients WHERE id = ?", client)

    /** The origin edit an administrator sends from the revision they last read. */
    private fun RegistryDeployment.moveOrigin(client: UUID): RegistryCommandOutcome<*> {
        val revision = biz.text("SELECT revision::text FROM business_auth.clients WHERE id = ?", client).shouldNotBeNull().toLong()
        val edit = ClientUpdateCmd(revision, browserOrigin = MOVED_ORIGIN, redirects = listOf("$MOVED_ORIGIN/cb"))
        return r2.businessService.updateClient(caller, client, edit)
    }

    /** One client with an entry that chooses its tenant and one fixed to a tenant, and a person admitted through each. */
    private fun RegistryDeployment.twoEntries(code: String): Pair<EntryLineage, EntryLineage> {
        biz.applied(BusinessAdminCommand.SetMultiTenantMode(true), admin)
        val chooser = lineage(createProvider(code).id, "$code-1")
        return chooser to tenantLineage(chooser, biz.tenant(admin))
    }

    private fun RegistryDeployment.inspect(
        lineage: EntryLineage,
        revision: Long = ENDED_REVISION,
    ): ClosureEvidence =
        r2.businessService.entryClosure
            .shouldNotBeNull()
            .inspect(lineage.pins.entryId, revision)

    /** The evidence an end of [lineage] must give: the closed epoch is the one its fence carries now. */
    private fun RegistryDeployment.evidence(
        lineage: EntryLineage,
        transition: UUID,
        settled: Boolean,
        vararg decisions: UUID,
    ): ClosureEvidence {
        val closed = fence(lineage.entryFence)
        closed.closed shouldBe true
        return ClosureEvidence.Recorded(
            entryId = lineage.pins.entryId,
            endedRevision = ENDED_REVISION,
            transitionId = transition,
            settled = settled,
            closedFenceEpochs = mapOf(keyOf(lineage.entryFence) to closed.epoch.shouldNotBeNull()),
            affectedDecisionIds = decisions.toList(),
        )
    }

    private fun keyOf(target: FenceTarget): String =
        harness.digests
            .fenceKey(target)
            .bytes()
            .joinToString("") { "%02x".format(it) }

    /** One end, one receipt; the other entry, the client, its registration and the approval they share stay as they were. */
    private fun RegistryDeployment.assertOnlyTheChooserEnded(
        chooser: EntryLineage,
        tenant: EntryLineage,
    ) {
        count("business_auth.client_entries", "entry_id = ? AND status = 'ENDED' AND entry_revision = 2", chooser.pins.entryId) shouldBe 1L
        count("business_auth.client_entries", "entry_id = ? AND status = 'ACTIVE'", tenant.pins.entryId) shouldBe 1L
        count("public.write_transitions") shouldBe 1L
        count("business_auth.command_receipts", "command_kind = 'client_entry.end'") shouldBe 1L
        listOf(tenant.entryFence, tenant.approvalFence, tenant.upstreamFence).forEach { shouldBeOpen(it) }
        shouldBeOpen(WriteFenceTargets.client(RegistryDeployment.NS, chooser.clientId.toString()))
        biz.text("SELECT state FROM business_auth.clients WHERE id = ?", chooser.clientId) shouldBe "ACTIVE"
        listOf(chooser.recheckOn(r2), tenant.recheckOn(r2)) shouldBe listOf("entry_ended", RESOLVED)
        listOf(r1, r2).forEach { admitLineage(tenant, it) }
    }

    private class Restarted(
        val admin: UUID,
        val caller: BusinessBrowserPrincipal,
        val chooser: EntryLineage,
        val tenant: EntryLineage,
        val transition: UUID,
        val decision: UUID,
    )

    private companion object {
        const val FENCE_CLOSED = "fence_closed"
        const val ENDED_REVISION = 2L
        const val HTTP_CONFLICT = 409
        const val MOVED_ORIGIN = "https://ee-race-moved.example"
    }
}
