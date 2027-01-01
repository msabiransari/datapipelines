package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.registry.AdmissionCreateCmd
import co.datapipelines.application.registry.BusinessTrustedOrigins
import co.datapipelines.application.registry.ClientCreateCmd
import co.datapipelines.application.registry.ClientEntryEndCommand
import co.datapipelines.application.registry.ClientProfileView
import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.ProviderBindingCreateCmd
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RevokeByRevisionCmd
import co.datapipelines.application.registry.ServiceCreateCmd
import co.datapipelines.application.registry.ServiceKeyPinCmd
import co.datapipelines.application.registry.TenantBindingCreateCmd
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

/** One person a provider signs in, as the directory knows them, and their admission to the application they were made for. */
internal data class BusinessLivePerson(
    val principalId: UUID,
    val subject: String,
    val admissionId: UUID,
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
    private val registry =
        RegistryContractReplica(
            base,
            digests,
            encryptionKey,
            trustedOrigins = BusinessTrustedOrigins(nativeRedirect = setOf(NATIVE_ORIGIN)),
        )
    private val scenario = BusinessContractScenario(harness, base)
    val admin = scenario.administrator()
    private val operator = RegistryContractFixtures.businessAdminCaller(scenario, admin)
    private val entries = RegistryContractEntries(harness, registry)
    private val role = scenario.ordinaryRole(admin)
    private val provider = requireNotNull(registry.providerRepo.findProviderByRegistrationId(registrationId))

    /** The migration login, for reading back what the servers stored. */
    val owner: JdbcTemplate get() = harness.migrator

    /** One more browser application at [origin], its own unless a case names one, entered through the provider. */
    fun application(origin: String? = null): BusinessLiveClient {
        val code = code("live")
        val at = origin ?: "https://$code.example.test"
        return registered(BusinessLiveClient(client(code, "browser", at, "$at/cb"), at, "$at/cb"))
    }

    /** One more installed application, with an app-claimed return and no web origin. */
    fun nativeApplication(): BusinessLiveClient {
        val code = code("native")
        val redirect = "$NATIVE_ORIGIN/$code"
        return registered(BusinessLiveClient(client(code, "native", null, redirect), null, redirect))
    }

    /** Ends the entry of [app], moves its registration to [origin] and enters it there: a move as an administrator makes it. */
    fun move(
        app: BusinessLiveClient,
        origin: String,
    ): BusinessLiveClient {
        val entry =
            owner.queryForMap("SELECT entry_id, entry_revision FROM business_auth.client_entries WHERE client_id = ?", app.id)
        val end = ClientEntryEndCommand(revision(app), entry["entry_id"] as UUID, entry["entry_revision"] as Long, "moved")
        registry.businessService.endClientEntry(operator, app.id, end).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        val move = ClientUpdateCmd(revision(app), browserOrigin = origin, redirects = listOf("$origin/cb"))
        registry.businessService.updateClient(operator, app.id, move).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        entries.enter(operator, app.id, provider.id, BusinessLiveClient.RESOURCE)
        return BusinessLiveClient(app.id, origin, "$origin/cb")
    }

    /** A linked person with one ordinary Business-wide assignment, admitted to [at]. */
    fun member(at: BusinessLiveClient): BusinessLivePerson = linked(at).also { assign(it.principalId) }

    /** One more ordinary Business-wide assignment of [principal]; returns its id. */
    fun assign(principal: UUID): UUID = assign(principal, role)

    /** One more assignment of [principal] beside the ordinary one, of a role of its own. */
    fun assignAnother(principal: UUID): UUID = assign(principal, scenario.ordinaryRole(admin))

    private fun assign(
        principal: UUID,
        role: UUID,
    ): UUID =
        scenario.grant(principal, role).let {
            scenario.applied(it, admin)
            it.assignmentId
        }

    /** A linked person whose one assignment is the seeded administration, admitted to [at]. */
    fun administrator(at: BusinessLiveClient): BusinessLivePerson =
        linked(at).also { scenario.approved(scenario.grant(it.principalId, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID), admin) }

    /** A linked person admitted to [at] who holds no assignment. */
    fun linked(at: BusinessLiveClient): BusinessLivePerson {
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
        return BusinessLivePerson(person, subject, admission(at.id, person))
    }

    /** Takes [person]'s admission to their application away. */
    fun revokeAdmission(person: BusinessLivePerson) {
        val revision = scenario.number("SELECT revision FROM business_auth.client_admissions WHERE id = '${person.admissionId}'")
        registry.businessService
            .revokeAdmission(operator, person.admissionId, RevokeByRevisionCmd(revision, "left"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
    }

    /** A service with one key, a principal of its own and one Business-wide assignment. */
    fun service(): BusinessLiveService {
        val principal = UUID.randomUUID()
        scenario.applied(BusinessAdminCommand.CreatePrincipal(principal, BusinessPrincipalKind.SERVICE, ownerPrincipalId = admin), admin)
        val service = OauthLiveService(client(code("svc"), "confidential", null, null), BusinessLiveClient.RESOURCE)
        val key =
            ServiceKeyPinCmd(
                kid = OauthLiveService.KID,
                keySource = "public_jwk",
                ownerPrincipalId = admin,
                validFrom = scenario.now().minusSeconds(KEY_SECONDS),
                validUntil = scenario.now().plusSeconds(KEY_SECONDS),
                publicKeyJwkJson = service.publicJwk(),
            )
        registry.businessService
            .createService(operator, ServiceCreateCmd(service.id, principal, initialKey = key))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        admission(service.id, principal)
        assign(principal)
        return BusinessLiveService(service, principal)
    }

    fun count(
        table: String,
        where: String = "TRUE",
    ): Long = scenario.number("SELECT count(*) FROM business_auth.$table WHERE $where")

    /** The states of the sessions [person] was given by signing in, oldest first. */
    fun sessions(person: BusinessLivePerson): List<String> =
        owner.query(
            "SELECT state FROM business_auth.sessions WHERE subject_principal_id = ? ORDER BY created_at",
            { row, _ -> row.getString(1) },
            person.principalId,
        )

    /** The live assignments of [person]. */
    fun assignments(person: BusinessLivePerson): List<UUID> =
        owner.query(
            "SELECT id FROM business_auth.assignments WHERE principal_id = ? AND status = 'ACTIVE' ORDER BY created_at",
            { row, _ -> row.getObject(1, UUID::class.java) },
            person.principalId,
        )

    /** The sessions of [person], each as its state and the assignment it runs on. */
    fun selections(person: BusinessLivePerson): List<Pair<String, UUID?>> =
        owner.query(
            "SELECT state, selected_assignment_id FROM business_auth.sessions WHERE subject_principal_id = ? ORDER BY created_at",
            { row, _ -> row.getString(1) to row.getObject(2, UUID::class.java) },
            person.principalId,
        )

    /** Whether any live assignment of [principal] gives [permission]. */
    fun permits(
        principal: UUID,
        permission: String,
    ): Boolean =
        scenario.number(
            "SELECT count(*) FROM business_auth.assignments a JOIN business_auth.role_permissions rp ON rp.role_id = a.role_id " +
                "JOIN business_auth.permissions p ON p.id = rp.permission_id " +
                "WHERE a.principal_id = '$principal' AND a.status = 'ACTIVE' AND p.code = '$permission'",
        ) > 0

    override fun close() = base.close()

    private fun client(
        code: String,
        kind: String,
        origin: String?,
        redirect: String?,
    ): UUID {
        val command =
            ClientCreateCmd(
                code = code,
                displayName = "Live $code",
                kind = kind,
                browserOrigin = origin,
                redirects = listOfNotNull(redirect),
                audiences = listOf(BusinessLiveClient.RESOURCE),
            )
        return registry.businessService
            .createClient(operator, command)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            .value.client.id
    }

    /** Binds [app] to the provider and enters it at its registered origin and return. */
    private fun registered(app: BusinessLiveClient): BusinessLiveClient {
        registry.businessService
            .createProviderBinding(operator, ProviderBindingCreateCmd(provider.id, app.id, BusinessLiveClient.RESOURCE, "Live sign-in"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        entries.enter(operator, app.id, provider.id, BusinessLiveClient.RESOURCE)
        return app
    }

    private fun admission(
        client: UUID,
        principal: UUID,
    ): UUID {
        val admission =
            registry.businessService
                .createAdmission(operator, AdmissionCreateCmd(client, principal, BusinessLiveClient.RESOURCE))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value.id
        registry.businessService
            .createTenantBinding(operator, TenantBindingCreateCmd(admission, "business", null))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return admission
    }

    private fun revision(app: BusinessLiveClient): Long =
        scenario.number("SELECT revision FROM business_auth.clients WHERE id = '${app.id}'")

    private fun code(prefix: String) = "$prefix-${UUID.randomUUID().toString().take(CODE_CHARS)}"

    private companion object {
        const val CODE_CHARS = 8
        const val KEY_SECONDS = 3600L
        const val NATIVE_ORIGIN = "https://native.example.test"
    }
}

/** A registered Business service and the principal it acts as. */
internal class BusinessLiveService(
    val at: OauthLiveService,
    val principalId: UUID,
)
