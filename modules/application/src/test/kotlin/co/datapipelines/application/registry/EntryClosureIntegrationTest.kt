package co.datapipelines.application.registry

import co.datapipelines.application.business.SampleWrite
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * #1338 A.2 on PostgreSQL: a System withdrawal of one Business-side approval closes exactly the lineage that entered
 * through it, and a Business end closes exactly that entry; the sibling pair (same issuer, other origin) keeps admitting
 * the same operation. Each command commits its transition, receipt and audit once; an authorized retry repeats nothing.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryClosureIntegrationTest {
    private val rig = RegistryRig()
    private val biz = rig.biz
    private val registry = rig.business

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `withdrawing one approval closes only its lineage and the sibling pair keeps admitting`() {
        val world = world()
        world.provisionFences()
        val transitionsBefore = rig.count("public.write_transitions")
        val withdraw =
            EntryWithdrawCommand(
                rig.entries.providerRevision(world.superAdmin, PROVIDER),
                world.one.approval.approvalId,
                world.one.approval.approvalRevision,
                "pair withdrawn",
                UUID.randomUUID().toString(),
            )
        val withdrawn =
            rig.system
                .withdrawEntry(world.superAdmin, PROVIDER, withdraw)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
                .value
        withdrawn.state shouldBe EntryStates.WITHDRAWN
        withdrawn.approvalRevision shouldBe world.one.approval.approvalRevision + 1

        // Exactly the shared fence of this approval closed; the issuer, the sibling approval and both entries did not.
        rig.fence(approvalFence(world.one)).closed shouldBe true
        rig.fence(approvalFence(world.two)).closed shouldBe false
        rig.fence(UPSTREAM).closed shouldBe false
        rig.fence(entryFence(world.one)).closed shouldBe false
        world.resolve(world.one).reason() shouldBe "entry_approval_withdrawn"
        world.resolve(world.two).shouldBeInstanceOf<ClientResolution.Resolved>()
        world.admitPlain(world.two).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

        // The retry answers from its receipt and repeats nothing: one transition, one withdrawal, one applied audit row.
        rig.system.withdrawEntry(world.superAdmin, PROVIDER, withdraw).shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
        rig.count("public.write_transitions") shouldBe transitionsBefore + 1
        rig.count("public.auth_entry_approvals", "approval_id = ? AND state = 'WITHDRAWN'", world.one.approval.approvalId) shouldBe 1
        rig.count(
            "public.auth_registry_audit",
            "provider_id = ? AND approval_id = ? AND action = 'entry.withdraw' AND outcome = 'ALLOWED'",
            PROVIDER,
            world.one.approval.approvalId,
        ) shouldBe 1
        rig.count("public.auth_entry_approvals", "approval_id = ? AND state = 'ACTIVE'", world.two.approval.approvalId) shouldBe 1
    }

    @Test
    fun `ending one Business entry closes only that entry and records its closure`() {
        val world = world()
        world.provisionFences()
        val ended =
            rig.entries
                .end(world.operator, world.one.entry)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientEntryView>>()
                .value
        ended.state shouldBe EntryStates.ENDED
        ended.entryRevision shouldBe world.one.entry.entryRevision + 1

        rig.fence(entryFence(world.one)).closed shouldBe true
        rig.fence(entryFence(world.two)).closed shouldBe false
        rig.fence(approvalFence(world.one)).closed shouldBe false
        // An ended entry no longer matches at all: the request reads as unapproved, never as a disclosed history.
        world.resolve(world.one).reason() shouldBe "entry_not_approved"
        world.resolve(world.two).shouldBeInstanceOf<ClientResolution.Resolved>()

        val closure = registry.entryClosure.shouldNotBeNull()
        val recorded = closure.inspect(ended.entryId, ended.entryRevision).shouldBeInstanceOf<ClosureEvidence.Recorded>()
        recorded.settled shouldBe true
        recorded.closedFenceEpochs.size shouldBe 1
        closure.inspect(world.two.entry.entryId, world.two.entry.entryRevision).shouldBeInstanceOf<ClosureEvidence.NotEnded>()
        rig.count("business_auth.client_entries", "entry_id = ? AND status = 'ACTIVE'", world.two.entry.entryId) shouldBe 1
    }

    @Test
    fun `a bind refuses a stale approval, a superseded trust revision and a duplicate live binding`() {
        val world = world()
        val stale = world.one.approval.copy(approvalRevision = world.one.approval.approvalRevision + 1)
        registry
            .bindClientEntry(
                world.operator,
                world.one.clientId,
                rig.entries.bindCommand(world.operator, world.one.clientId, stale, world.one.bindingId, AUDIENCE),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe "revision_mismatch"
        registry
            .bindClientEntry(
                world.operator,
                world.one.clientId,
                rig.entries.bindCommand(world.operator, world.one.clientId, world.one.approval, world.one.bindingId, AUDIENCE),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe "entry_exists"
        rig.count("business_auth.client_entries") shouldBe 2
    }

    @Test
    fun `withdrawing an approval of another provider or an unknown approval answers not found and audits no approval`() {
        val world = world()
        listOf(UUID.randomUUID(), world.one.approval.approvalId).forEachIndexed { index, approvalId ->
            val provider = if (index == 0) PROVIDER else UUID.randomUUID()
            val refused =
                rig.system.withdrawEntry(
                    world.superAdmin,
                    provider,
                    EntryWithdrawCommand(1L, approvalId, 1L, "not mine", UUID.randomUUID().toString()),
                )
            refused.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().status shouldBe HTTP_NOT_FOUND
        }
        rig.count("public.auth_registry_audit", "action = 'entry.withdraw' AND approval_id IS NOT NULL") shouldBe 0
        rig.count("public.auth_entry_approvals", "state = 'ACTIVE'") shouldBe 2
    }

    @Test
    fun `joining an application needs tenant coverage over every registration already in it`() {
        val world = world()
        biz.multiTenant(world.admin)
        val tenant = biz.tenant(world.admin)
        val fixed =
            rig.entries.bind(world.operator, world.one.clientId, world.one.approval, world.one.bindingId, AUDIENCE, tenant = tenant)
        val clientsOnly = rig.callers.holding(world.admin, BusinessSeedPins.CLIENTS_MANAGE_ID)
        val second =
            rig.entries.bindCommand(clientsOnly, world.two.clientId, world.two.approval, world.two.bindingId, AUDIENCE, sibling = fixed)
        rig.entries.end(world.operator, world.two.entry).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        registry
            .bindClientEntry(clientsOnly, world.two.clientId, second)
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe BusinessEntryPlans.TENANT_NOT_COVERED
        rig.count("business_auth.client_entries", "client_id = ? AND status = 'ACTIVE'", world.two.clientId) shouldBe 0
    }

    @Test
    fun `a client rebinding into its own application with no sibling named still needs coverage over its registrations`() {
        val world = world()
        biz.multiTenant(world.admin)
        val tenant = biz.tenant(world.admin)
        val fixed =
            rig.entries.bind(world.operator, world.one.clientId, world.one.approval, world.one.bindingId, AUDIENCE, tenant = tenant)
        // Both registrations of the founded application end; the application and its recorded tenant stay.
        rig.entries.end(world.operator, world.one.entry).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        rig.entries.end(world.operator, fixed).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        val clientsOnly = rig.callers.holding(world.admin, BusinessSeedPins.CLIENTS_MANAGE_ID)
        val rebind = rig.entries.bindCommand(clientsOnly, world.one.clientId, world.one.approval, world.one.bindingId, AUDIENCE)

        registry
            .bindClientEntry(clientsOnly, world.one.clientId, rebind)
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe BusinessEntryPlans.TENANT_NOT_COVERED
        rig.count("business_auth.client_entries", "client_id = ? AND status = 'ACTIVE'", world.one.clientId) shouldBe 0

        // Control: a caller covering the recorded tenant rebinds the same client into the same application.
        val rebound = rig.entries.bind(world.operator, world.one.clientId, world.one.approval, world.one.bindingId, AUDIENCE)
        rebound.appKey shouldBe world.one.entry.appKey
        rig.count("business_auth.client_entries", "client_id = ? AND status = 'ACTIVE'", world.one.clientId) shouldBe 1
    }

    private fun Any.reason(): String = (this as ClientResolution.Denied).reason

    /** Two browser clients at two origins sharing one issuer, each with its own approved pair, entry and session. */
    private fun world(): World {
        val admin = biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val superAdmin = rig.superAdmin()
        val subject = biz.human(admin)
        biz.definer(admin)
        val role = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val assignment = biz.granted(admin, biz.grant(subject, role), approved = false)
        val one = lineage(admin, operator, superAdmin, subject, assignment, role, "one")
        val two = lineage(admin, operator, superAdmin, subject, assignment, role, "two")
        return World(admin, operator, superAdmin, subject, one, two)
    }

    @Suppress("LongParameterList")
    private fun lineage(
        admin: UUID,
        operator: BusinessBrowserPrincipal,
        superAdmin: AuthenticatedPrincipal,
        subject: UUID,
        assignment: UUID,
        role: UUID,
        code: String,
    ): Lineage {
        val origin = "https://$code.example.test"
        val client =
            registry
                .createClient(
                    operator,
                    ClientCreateCmd(
                        code = "entry-$code",
                        displayName = "Entry $code",
                        kind = "browser",
                        browserOrigin = origin,
                        redirects = listOf("$origin/cb"),
                        audiences = listOf(AUDIENCE),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val binding =
            registry
                .createProviderBinding(operator, ProviderBindingCreateCmd(PROVIDER, client.id, AUDIENCE, code))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
                .value
        val admission =
            registry
                .createAdmission(operator, AdmissionCreateCmd(client.id, subject, AUDIENCE))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessClientAdmissionRow>>()
                .value
        registry
            .createTenantBinding(operator, TenantBindingCreateCmd(admission.id, "business"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        val approval = rig.entries.approve(superAdmin, PROVIDER, origin, "$origin/cb")
        val entry = rig.entries.bind(operator, client.id, approval, binding.id, AUDIENCE)
        val sid = biz.opened(admin, biz.session(client.id, subject, assignment))
        val write = SampleWrite(subject, client.id, assignment, role, sid, audience = AUDIENCE)
        return Lineage(client.id, binding.id, origin, approval, entry, write)
    }

    private inner class World(
        val admin: UUID,
        val operator: BusinessBrowserPrincipal,
        val superAdmin: AuthenticatedPrincipal,
        val subject: UUID,
        val one: Lineage,
        val two: Lineage,
    ) {
        fun resolve(lineage: Lineage): ClientResolution =
            rig.clientRegistry.resolve(
                lineage.clientId,
                AUDIENCE,
                subject,
                BusinessScope.BUSINESS,
                EntryFixture.request(lineage.clientId, PROVIDER, AUDIENCE, lineage.origin, "${lineage.origin}/cb"),
            )

        /** One write of [lineage]'s session; its fences are the ones the Business live authority derives. */
        fun admitPlain(lineage: Lineage): WriteAdmissionOutcome = rig.bed.admit(lineage.write.command(rig.bed, biz.now()))

        /** Every fence an entry admission links, provisioned open so a closure is observable on its own row. */
        fun provisionFences() {
            val fences = listOf(one, two).flatMap { setOf(approvalFence(it), entryFence(it)) } + UPSTREAM
            rig.bed.admissionStore.provisionFences(fences.map(rig.bed.digests::fenceKey))
        }
    }

    private fun approvalFence(lineage: Lineage) = WriteFenceTargets.entryApproval(lineage.approval.approvalId.toString())

    private fun entryFence(lineage: Lineage) = WriteFenceTargets.entryBinding("business", lineage.entry.entryId.toString())

    private data class Lineage(
        val clientId: UUID,
        val bindingId: UUID,
        val origin: String,
        val approval: EntryApprovalView,
        val entry: ClientEntryView,
        val write: SampleWrite,
    )

    private companion object {
        val PROVIDER: UUID = RegistryRig.SEEDED_PROVIDER
        const val AUDIENCE = "https://api.example.test/entry"
        const val HTTP_NOT_FOUND = 404
        val UPSTREAM = WriteFenceTargets.upstreamAuthority(WriteFenceTargets.SHARED_NAMESPACE, PROVIDER.toString())
    }
}
