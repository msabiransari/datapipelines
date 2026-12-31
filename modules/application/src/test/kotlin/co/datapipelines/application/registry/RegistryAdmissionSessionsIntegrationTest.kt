package co.datapipelines.application.registry

import co.datapipelines.application.business.SampleWrite
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** Closing one admission preserves client sessions while the principal still has a live sibling audience. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryAdmissionSessionsIntegrationTest {
    private val rig = RegistryRig()
    private val biz = rig.biz
    private val registry = rig.business
    private val clientRegistry = rig.clientRegistry

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `C4 c - registry closes a session only with the last admission on its client`() {
        val scenario = scenario()
        disable(scenario.operator, scenario.first)
        assertSiblingSurvives(scenario)
        disable(scenario.operator, scenario.second)
        biz.sessionState(scenario.write.sid) shouldBe "REVOKED"

        val single = biz.human(scenario.admin)
        val only = admit(scenario.operator, scenario.write.clientId, single, FIRST)
        val session = biz.opened(scenario.admin, biz.session(only.clientId, single, null))
        registry
            .revokeAdmission(scenario.operator, only.id, RevokeByRevisionCmd(only.revision, "access ended"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        biz.sessionState(session) shouldBe "REVOKED"
    }

    @Test
    fun `C4 c - the Business administration port preserves the sibling admission too`() {
        val scenario = scenario()
        val admission = scenario.first
        biz.applied(
            BusinessAdminCommand.UpsertClientAdmission(
                admission.id,
                admission.clientId,
                admission.principalId,
                admission.audience,
                BusinessClientAdmissionStatus.DISABLED,
            ),
            scenario.admin,
        )
        assertSiblingSurvives(scenario)
    }

    private fun assertSiblingSurvives(scenario: Scenario) {
        val write = scenario.write
        biz.sessionState(write.sid) shouldBe "ACTIVE"
        clientRegistry
            .resolve(write.clientId, FIRST, write.subject, BusinessScope.BUSINESS, entry(write.clientId, FIRST))
            .shouldBeInstanceOf<ClientResolution.Denied>()
        clientRegistry
            .resolve(write.clientId, SECOND, write.subject, BusinessScope.BUSINESS, entry(write.clientId, SECOND))
            .shouldBeInstanceOf<ClientResolution.Resolved>()
        val admitted =
            rig.bed
                .admit(write.command(rig.bed, biz.now()))
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        rig.bed.admissionStore.recordTerminalOutcome(
            admitted.record.decisionId,
            admitted.record.commandDigest,
            WriterSettlementOutcome.Cancelled,
        )
    }

    private fun scenario(): Scenario {
        val admin = biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val subject = biz.human(admin)
        val client =
            registry
                .createClient(
                    operator,
                    ClientCreateCmd(
                        code = "sibling-session",
                        displayName = "Sibling session",
                        kind = "browser",
                        browserOrigin = ORIGIN,
                        redirects = listOf(RETURN),
                        audiences = listOf(FIRST, SECOND),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val approval = rig.entries.approve(rig.superAdmin(), RegistryRig.SEEDED_PROVIDER, ORIGIN, RETURN)
        listOf(FIRST, SECOND).forEach { audience ->
            val binding =
                registry
                    .createProviderBinding(operator, ProviderBindingCreateCmd(RegistryRig.SEEDED_PROVIDER, client.id, audience, audience))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
                    .value
            rig.entries.bind(operator, client.id, approval, binding.id, audience)
        }
        val first = admit(operator, client.id, subject, FIRST)
        val second = admit(operator, client.id, subject, SECOND)
        biz.definer(admin)
        val role = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val assignment = biz.granted(admin, biz.grant(subject, role), approved = false)
        val sid = biz.opened(admin, biz.session(client.id, subject, assignment))
        return Scenario(admin, operator, first, second, SampleWrite(subject, client.id, assignment, role, sid, audience = SECOND))
    }

    private fun admit(
        operator: BusinessBrowserPrincipal,
        client: UUID,
        subject: UUID,
        audience: String,
    ): BusinessClientAdmissionRow {
        val admission =
            registry
                .createAdmission(operator, AdmissionCreateCmd(client, subject, audience))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        registry
            .createTenantBinding(operator, TenantBindingCreateCmd(admission.id, "business"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return admission
    }

    private fun disable(
        operator: BusinessBrowserPrincipal,
        admission: BusinessClientAdmissionRow,
    ) {
        registry
            .updateAdmission(operator, admission.id, AdmissionUpdateCmd(admission.revision, "DISABLED"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
    }

    private data class Scenario(
        val admin: UUID,
        val operator: BusinessBrowserPrincipal,
        val first: BusinessClientAdmissionRow,
        val second: BusinessClientAdmissionRow,
        val write: SampleWrite,
    )

    private fun entry(
        clientId: UUID,
        audience: String,
    ) = EntryFixture.request(clientId, RegistryRig.SEEDED_PROVIDER, audience, ORIGIN, RETURN)

    private companion object {
        const val ORIGIN = "https://example.test"
        const val RETURN = "https://example.test/return"
        const val FIRST = "https://api.example.test/one"
        const val SECOND = "https://api.example.test/two"
    }
}
