package co.datapipelines.application.registry

import co.datapipelines.application.business.Refusal
import co.datapipelines.application.business.Sender
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.ProviderResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * A1 a, c, d and l of #1293 round 2 on real PostgreSQL: a closure is one transition of the landed service, the inactive
 * façade refuses every closure and every restore without changing a row, and `system_enabled` closes the System side only.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryClosureIntegrationTest {
    private val rig = RegistryRig()
    private val providers = JdbcProviderRegistry(rig.providerRepo)

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    private fun shared(id: UUID) = WriteFenceTargets.upstreamAuthority(JdbcProviderRegistry.SHARED_NAMESPACE, id.toString())

    private fun systemSide(id: UUID) = WriteFenceTargets.upstreamAuthority(JdbcProviderRegistry.SYSTEM_NAMESPACE, id.toString())

    @Test
    fun `A1 a - the inactive facade refuses every System closure and changes nothing`() {
        val admin = rig.superAdmin()
        val created =
            rig.inactiveSystem
                .createProvider(
                    admin,
                    ProviderCreateCommand(registrationId = "a1a", displayName = "A", issuerUri = "${rig.issuerBase}/corp", clientId = "c"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        created.status shouldBe RegistryCommandOutcome.HTTP_CREATED
        val id = created.value.id
        val renamed =
            rig.inactiveSystem
                .updateProvider(admin, id, ProviderUpdateCommand(expectedRevision = created.value.revision, displayName = "Renamed"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        renamed.status shouldBe RegistryCommandOutcome.HTTP_OK
        val revision = renamed.value.revision
        val closures =
            listOf(
                { rig.inactiveSystem.updateProvider(admin, id, ProviderUpdateCommand(revision, state = AuthProviderRow.STATE_DISABLED)) },
                { rig.inactiveSystem.revokeProvider(admin, id, ProviderRevokeCommand(revision, "gone")) },
                { rig.inactiveSystem.updateProvider(admin, id, ProviderUpdateCommand(revision, systemEnabled = false)) },
            )
        closures.forEachIndexed { index, close ->
            val row = rig.providerRow(id)
            val registryRevision = rig.registryRevision()
            val refused = close().shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.status shouldBe HTTP_UNAVAILABLE
            refused.reason shouldBe UNAVAILABLE
            rig.providerRow(id) shouldBe row
            rig.registryRevision() shouldBe registryRevision
            rig.count("public.write_transitions") shouldBe 0L
            rig.fence(shared(id)).epoch shouldBe null
            rig.count("public.auth_registry_audit", "outcome = 'IMPAIRED' AND reason_code = ?", UNAVAILABLE) shouldBe index + 1L
        }
        rig.count("public.write_fences") shouldBe 0L
    }

    @Test
    fun `A1 d - a disable with nothing admitted completes one transition that closes the shared authority`() {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin)
        val before = rig.fence(shared(provider.id))
        val disabled =
            rig.system
                .updateProvider(
                    admin,
                    provider.id,
                    ProviderUpdateCommand(provider.revision, state = AuthProviderRow.STATE_DISABLED, idempotencyKey = "d1"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        disabled.status shouldBe RegistryCommandOutcome.HTTP_OK
        disabled.value.state shouldBe AuthProviderRow.STATE_DISABLED
        disabled.value.revision shouldBe provider.revision + 1
        rig.count("public.write_transitions") shouldBe 1L
        rig.text(
            "SELECT action || '|' || state || '|' || authority_namespace || '|' || authority_kind || '|' || authority_id || '|' || " +
                "caller_id FROM public.write_transitions",
        ) shouldBe "authority.invalidate|completed|shared|upstream|${provider.id}|${admin.userId}"
        val after = rig.fence(shared(provider.id))
        after.closed shouldBe true
        // `begin` inserts a missing fence at epoch 1; the closure advances it by one.
        after.epoch shouldBe (before.epoch ?: 1L) + 1
        val receipt = "SELECT state || '|' || result_ref FROM public.auth_registry_commands WHERE actor_user_id = ?"
        rig.text(receipt, admin.userId) shouldBe
            "APPLIED|provider:${provider.id}:DISABLED:${provider.revision + 1}"
        rig.count(
            "public.auth_registry_audit",
            "provider_id = ? AND outcome = 'ALLOWED' AND action = ?",
            provider.id,
            "provider.update",
        ) shouldBe
            1L
    }

    @Test
    fun `A1 l - turning system_enabled off closes the system authority only`() {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin)
        rig.system
            .updateProvider(admin, provider.id, ProviderUpdateCommand(provider.revision, systemEnabled = false))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        rig.text("SELECT authority_namespace || '|' || authority_kind || '|' || authority_id FROM public.write_transitions") shouldBe
            "system|upstream|${provider.id}"
        rig.fence(shared(provider.id)).epoch shouldBe null
        rig.fence(systemSide(provider.id)).closed shouldBe true
        providers.resolve(RegistrySide.SYSTEM, provider.id).shouldBeInstanceOf<ProviderResolution.Denied>()
        providers.resolve(RegistrySide.BUSINESS, provider.id).shouldBeInstanceOf<ProviderResolution.Resolved>()
    }

    @Test
    fun `A1 c - a restore through the inactive facade is refused and the fence stays closed`() {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin)
        val disabled =
            rig.system
                .updateProvider(admin, provider.id, ProviderUpdateCommand(provider.revision, state = AuthProviderRow.STATE_DISABLED))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                .value
        val closed = rig.fence(shared(provider.id))
        val refused =
            rig.inactiveSystem
                .updateProvider(admin, provider.id, ProviderUpdateCommand(disabled.revision, state = AuthProviderRow.STATE_ACTIVE))
                .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        refused.status shouldBe HTTP_UNAVAILABLE
        refused.reason shouldBe UNAVAILABLE
        rig.providerRow(provider.id).substringBefore('|') shouldBe AuthProviderRow.STATE_DISABLED
        rig.fence(shared(provider.id)) shouldBe closed
        closed.closed shouldBe true
    }

    @Test
    fun `A1 c - the 1292 port restores nothing through the inactive facade`() {
        val biz = rig.biz
        val admin = biz.bootstrapAdmin()
        val person = biz.human(admin)
        val client = biz.client(admin)
        biz.applied(BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.DISABLED, "left"), admin)
        biz.applied(BusinessAdminCommand.SetClientEnabled(client, enabled = false, reason = "left"), admin)
        val principalFence = rig.fence(WriteFenceTargets.principal(BUSINESS_NS, person.toString()))
        val clientFence = rig.fence(WriteFenceTargets.client(BUSINESS_NS, client.toString()))
        val through = rig.bed.withoutTransitions.administration
        val restores =
            listOf(
                BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.ACTIVE, "back"),
                BusinessAdminCommand.SetClientEnabled(client, enabled = true, reason = "back"),
            )
        restores.forEach { command ->
            biz.refused(command, Sender(admin), through) shouldBe Refusal(BusinessError.IMPAIRED, UNAVAILABLE)
        }
        rig.text("SELECT status FROM business_auth.principals WHERE id = ?", person) shouldBe BusinessPrincipalStatus.DISABLED.name
        rig.text("SELECT enabled::text FROM business_auth.clients WHERE id = ?", client) shouldBe "false"
        rig.fence(WriteFenceTargets.principal(BUSINESS_NS, person.toString())) shouldBe principalFence
        rig.fence(WriteFenceTargets.client(BUSINESS_NS, client.toString())) shouldBe clientFence
        principalFence.closed shouldBe true
        clientFence.closed shouldBe true
    }

    private companion object {
        const val HTTP_UNAVAILABLE = 503
        const val UNAVAILABLE = "transition_runtime_unavailable"
        const val BUSINESS_NS = co.datapipelines.application.authority.AuthorityTransitionRuntime.BUSINESS_NAMESPACE
    }
}
