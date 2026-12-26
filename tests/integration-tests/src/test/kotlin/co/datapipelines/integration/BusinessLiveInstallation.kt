package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.registry.AdmissionCreateCmd
import co.datapipelines.application.registry.ClientCreateCmd
import co.datapipelines.application.registry.ClientProfileView
import co.datapipelines.application.registry.ProviderBindingCreateCmd
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.TenantBindingCreateCmd
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/** One person a provider signs in, as the directory knows them. */
internal data class BusinessLivePerson(
    val principalId: UUID,
    val subject: String,
)

/**
 * The Business half of a running installation (#1239 §A.2): one administrator, applications entered through the imported
 * provider [registrationId], and people linked to it. Everything is written by the shipped commands through a replica of its
 * own, which shares the digest key of the running servers and none of their connections.
 */
internal class BusinessLiveInstallation(
    database: SharedE2e.SharedPostgresRef,
    digests: WriteAdmissionDigests,
    encryptionKey: String,
    private val registrationId: String,
) : AutoCloseable {
    private val harness = BusinessMetadataContractHarness(database, digests)
    private val controlled = ContractControlledAuthority()
    private val base = harness.openReplica(controlled = controlled)
    private val registry = RegistryContractReplica(base, digests, encryptionKey)
    private val scenario = BusinessContractScenario(harness, base)
    private val admin = scenario.administrator()
    private val operator = RegistryContractFixtures.businessAdminCaller(scenario, admin)
    private val entries = RegistryContractEntries(harness, registry)
    private val role = scenario.ordinaryRole(admin)
    private val provider = requireNotNull(registry.providerRepo.findProviderByRegistrationId(registrationId))

    /** One more browser application at an origin of its own, entered through the provider. */
    fun application(): BusinessLiveClient {
        val code = "live-${UUID.randomUUID().toString().take(CODE_CHARS)}"
        val origin = "https://$code.example.test"
        val redirect = "$origin/cb"
        val created =
            ClientCreateCmd(
                code = code,
                displayName = "Live $code",
                kind = "browser",
                browserOrigin = origin,
                redirects = listOf(redirect),
                audiences = listOf(BusinessLiveClient.RESOURCE),
            )
        val id =
            registry.businessService
                .createClient(operator, created)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client.id
        registry.businessService
            .createProviderBinding(operator, ProviderBindingCreateCmd(provider.id, id, BusinessLiveClient.RESOURCE, "Live sign-in"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        entries.enter(operator, id, provider.id, BusinessLiveClient.RESOURCE)
        return BusinessLiveClient(id, origin, redirect)
    }

    /** A linked person with one ordinary Business-wide assignment, admitted to [at]. */
    fun member(at: BusinessLiveClient): BusinessLivePerson =
        linked(at).also { scenario.applied(scenario.grant(it.principalId, role), admin) }

    /** A linked person whose one assignment is the seeded administration, admitted to [at]. */
    fun administrator(at: BusinessLiveClient): BusinessLivePerson =
        linked(at).also { scenario.approved(scenario.grant(it.principalId, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID), admin) }

    private fun linked(at: BusinessLiveClient): BusinessLivePerson {
        val person = scenario.human(admin)
        val subject = "sub-$person"
        val link =
            scenario.stageVerifiedPendingLink(
                person,
                email = "$subject@example.test",
                subject = subject,
                providerId = provider.id,
                issuer = requireNotNull(provider.issuerUri),
                providerRevision = provider.revision,
            )
        scenario.applied(BusinessAdminCommand.ActivateIdentityLink(link, 1L), admin)
        val admission =
            registry.businessService
                .createAdmission(operator, AdmissionCreateCmd(at.id, person, BusinessLiveClient.RESOURCE))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value.id
        registry.businessService
            .createTenantBinding(operator, TenantBindingCreateCmd(admission, "business", null))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return BusinessLivePerson(person, subject)
    }

    fun count(
        table: String,
        where: String,
    ): Long = scenario.number("SELECT count(*) FROM business_auth.$table WHERE $where")

    /** The states of the sessions [person] was given by signing in, oldest first. */
    fun sessions(person: BusinessLivePerson): List<String> =
        harness.migrator.query(
            "SELECT state FROM business_auth.sessions WHERE subject_principal_id = ? ORDER BY created_at",
            { row, _ -> row.getString(1) },
            person.principalId,
        )

    override fun close() = base.close()

    private companion object {
        const val CODE_CHARS = 8
    }
}
