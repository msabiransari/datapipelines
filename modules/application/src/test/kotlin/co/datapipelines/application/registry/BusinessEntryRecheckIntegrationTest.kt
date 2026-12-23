package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessTenantStatus
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryResolution
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * #1338 A.1 on PostgreSQL: a Business recheck compares what the entry was bound to. An edit that only moves a management
 * revision leaves the live entry valid; every change that ends its authority is refused by its own reason.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessEntryRecheckIntegrationTest {
    private val rig = RegistryRig()

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `renaming the client moves its revision and the live entry still rechecks`() {
        val world = EntryWorld(rig)
        val one = world.pair("one")
        val pins = world.resolved(one).pins

        world.updateClient(one.client.id) { ClientUpdateCmd(it, displayName = "Renamed") } shouldBeGreaterThan one.client.revision

        world.recheckedPins(pins) shouldBe pins
    }

    @Test
    fun `a default audience, an added redirect and a binding label move their revisions and the entry still rechecks`() {
        val world = EntryWorld(rig)
        val one = world.pair("one")
        val pins = world.resolved(one).pins

        world.updateClient(one.client.id) { ClientUpdateCmd(it, audiences = listOf(EntryWorld.AUDIENCE, OTHER_AUDIENCE)) }
        world.recheckedPins(pins) shouldBe pins
        val audience = world.updateClient(one.client.id) { ClientUpdateCmd(it, defaultAudience = OTHER_AUDIENCE) }
        audience shouldBeGreaterThan one.client.revision
        world.recheckedPins(pins) shouldBe pins

        val redirects = listOf(one.redirect, "${one.origin}/second")
        world.updateClient(one.client.id) { ClientUpdateCmd(it, redirects = redirects) } shouldBeGreaterThan audience
        world.recheckedPins(pins) shouldBe pins

        world.updateBinding(one) { ProviderBindingUpdateCmd(it, label = "relabelled") } shouldBeGreaterThan one.binding.revision
        world.recheckedPins(pins) shouldBe pins
    }

    @Test
    fun `an unchanged entry rechecks and a pin that is not its own is refused field by field`() {
        val world = EntryWorld(rig)
        val pins = world.resolved(world.pair("one")).pins
        world.recheckedPins(pins) shouldBe pins

        val bindingRevision = requireNotNull(pins.providerBindingRevision)
        val forged =
            listOf(
                pins.copy(approvalId = UUID.randomUUID()) to "entry_approval_withdrawn",
                pins.copy(approvalRevision = pins.approvalRevision + 1) to "entry_approval_withdrawn",
                pins.copy(providerId = UUID.randomUUID()) to "entry_trust_superseded",
                pins.copy(providerRevision = pins.providerRevision + 1) to "entry_trust_superseded",
                pins.copy(entryRevision = pins.entryRevision + 1) to "entry_changed",
                pins.copy(clientId = UUID.randomUUID()) to "entry_changed",
                pins.copy(clientRevision = pins.clientRevision + 1) to "entry_changed",
                pins.copy(providerBindingId = UUID.randomUUID()) to "entry_changed",
                pins.copy(providerBindingRevision = bindingRevision + 1) to "entry_changed",
                pins.copy(entryId = UUID.randomUUID()) to "entry_not_approved",
            )
        forged.forEach { (pin, reason) -> withClue(pin) { world.recheck(pin) shouldBe reason } }
    }

    @Test
    fun `ending the entry or withdrawing its approval refuses the recheck by its reason`() {
        val world = EntryWorld(rig)
        val one = world.pair("one")
        val two = world.pair("two")
        val (first, second) = world.resolved(one).pins to world.resolved(two).pins

        rig.entries.end(world.operator, one.entry).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        world.recheck(first) shouldBe "entry_ended"
        world.recheck(second) shouldBe EntryWorld.RESOLVED

        rig.entries.withdraw(world.superAdmin, world.provider.id, two.approval).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        world.recheck(second) shouldBe "entry_approval_withdrawn"
    }

    @Test
    fun `a moved provider trust, a disabled provider and a revoked provider each refuse the recheck`() {
        val world = EntryWorld(rig)
        val pins = world.resolved(world.pair("one")).pins

        world.updateProvider { ProviderUpdateCommand(it, clientId = "dp-client-2", clientSecret = "dp-secret-2") }
        world.recheck(pins) shouldBe "entry_trust_superseded"

        world.updateProvider { ProviderUpdateCommand(it, state = AuthProviderRow.STATE_DISABLED) }
        world.recheck(pins) shouldBe "provider_inactive"

        val revision = rig.entries.providerRevision(world.superAdmin, world.provider.id)
        rig.system
            .revokeProvider(world.superAdmin, world.provider.id, ProviderRevokeCommand(revision, "gone"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        world.recheck(pins) shouldBe "provider_inactive"
    }

    @Test
    fun `each reduction of the client or its binding refuses the recheck by its own reason`() {
        val world = EntryWorld(rig)
        val reductions =
            listOf<Pair<String, (EntryPair) -> Long>>(
                "client_disabled" to { pair -> world.updateClient(pair.client.id) { ClientUpdateCmd(it, state = DISABLED) } },
                "entry_origin_changed" to { pair -> world.moveOrigin(pair, MOVED, "$MOVED/cb") },
                "entry_redirect_inactive" to { pair ->
                    world.updateClient(pair.client.id) { ClientUpdateCmd(it, redirects = listOf("${pair.origin}/other")) }
                },
                "audience_not_approved" to { pair ->
                    world.updateClient(pair.client.id) { ClientUpdateCmd(it, audiences = listOf(OTHER_AUDIENCE)) }
                },
                "provider_binding_inactive" to { pair -> world.updateBinding(pair) { ProviderBindingUpdateCmd(it, state = DISABLED) } },
            )
        reductions.forEachIndexed { index, (reason, reduce) ->
            val pair = world.pair("reduced-$index")
            val pins = world.resolved(pair).pins
            withClue(reason) {
                world.recheck(pins) shouldBe EntryWorld.RESOLVED
                reduce(pair)
                world.recheck(pins) shouldBe reason
            }
        }
    }

    @Test
    fun `disabling the fixed tenant refuses its entry and disabling Business makes every recheck unavailable`() {
        val world = EntryWorld(rig)
        rig.biz.multiTenant(world.admin)
        val tenant = rig.biz.tenant(world.admin)
        val fixed = world.resolved(world.pair("fixed", tenant)).pins
        val open = world.resolved(world.pair("open")).pins

        rig.biz.applied(BusinessAdminCommand.SetTenantStatus(tenant, BusinessTenantStatus.DISABLED), world.admin)
        world.recheck(fixed) shouldBe "tenant_inactive"
        world.recheck(open) shouldBe EntryWorld.RESOLVED

        // The prepare-disable command needs drained domains no lane supplies here; the row it would write is set directly.
        rig.bed.migrator.update("UPDATE business_auth.installation SET service_state = 'DISABLED'")
        world.recheck(open) shouldBe "unavailable:business_disabled"
    }

    @Test
    fun `an origin changed and changed back refuses in between and resolves the same entry after`() {
        val world = EntryWorld(rig)
        val one = world.pair("one")
        val pins = world.resolved(one).pins

        // A browser client's returns lie on its origin, so the command moves both, and the old return's row is disabled.
        world.moveOrigin(one, MOVED, "$MOVED/cb")
        world.recheck(pins) shouldBe "entry_origin_changed"
        world.moveOrigin(one, one.origin, "${one.origin}/second")
        world.recheck(pins) shouldBe "entry_redirect_inactive"

        // The recorded residue (#1239 can pin the client revision on a pending login): once the origin and the return are
        // both registered again, the same still-approved entry resolves again under the same pins.
        world.updateClient(one.client.id) { ClientUpdateCmd(it, redirects = listOf("${one.origin}/second", one.redirect)) }
        world.recheckedPins(pins) shouldBe pins
    }

    @Test
    fun `a bind and an end still compare the client revision they were given`() {
        val world = EntryWorld(rig)
        val one = world.pair("one")
        val stale = rig.entries.clientRevision(world.operator, one.client.id)
        val bind = rig.entries.bindCommand(world.operator, one.client.id, one.approval, one.binding.id, EntryWorld.AUDIENCE)
        bind.expectedClientRevision shouldBe stale
        world.updateClient(one.client.id) { ClientUpdateCmd(it, displayName = "Renamed") } shouldBeGreaterThan stale
        val transitions = rig.count("public.write_transitions")

        rig.business
            .bindClientEntry(world.operator, one.client.id, bind)
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe REVISION_MISMATCH
        val end = ClientEntryEndCommand(stale, one.entry.entryId, one.entry.entryRevision, "ended", UUID.randomUUID().toString())
        rig.business
            .endClientEntry(world.operator, one.client.id, end)
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe REVISION_MISMATCH

        rig.count("business_auth.client_entries") shouldBe 1
        rig.count("business_auth.client_entries", "status = 'ACTIVE'") shouldBe 1
        rig.count("public.write_transitions") shouldBe transitions
    }

    private fun EntryWorld.recheckedPins(pins: EntryPins): EntryPins =
        registry
            .recheck(pins)
            .shouldBeInstanceOf<EntryResolution.Resolved>()
            .entry.pins

    private fun EntryWorld.moveOrigin(
        pair: EntryPair,
        origin: String,
        redirect: String,
    ) = updateClient(pair.client.id) { ClientUpdateCmd(it, browserOrigin = origin, redirects = listOf(redirect)) }

    private companion object {
        const val MOVED = "https://moved.example.test"
        const val OTHER_AUDIENCE = "https://api.example.test/other"
        const val DISABLED = "DISABLED"
        const val REVISION_MISMATCH = "revision_mismatch"
    }
}
