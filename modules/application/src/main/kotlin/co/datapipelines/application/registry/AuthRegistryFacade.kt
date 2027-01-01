package co.datapipelines.application.registry

import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.OauthSystemClientRepository
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.BusinessBrowserCallerPort
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ClientRegistry
import co.datapipelines.authorization.EntryRegistry
import co.datapipelines.authorization.ProviderRegistry

/**
 * Façade over [ProviderRegistry] so `modules/web` wires the always-on provider registry without
 * taking a compile-time dependency on `modules/authorization` (`module-structure.md §4.2`, #1292/#1293).
 */
class ProviderRegistryRuntime private constructor(
    val providerRegistry: ProviderRegistry,
) {
    companion object {
        fun create(repository: AuthProviderRepository): ProviderRegistryRuntime = ProviderRegistryRuntime(JdbcProviderRegistry(repository))
    }
}

/**
 * Façade over the [EntryRegistry] (#1338) so `modules/web` wires it without a module edge to `modules/authorization`.
 * The public approval reader and the System client reader (#1239) are always installed; the Business entry reader only in
 * Business mode. Without it a Business request is denied, and with no registered System client a System request is too.
 */
class EntryRegistryRuntime private constructor(
    val entryRegistry: EntryRegistry,
) {
    companion object {
        fun create(
            approvals: AuthEntryRepository,
            businessEntries: BusinessEntryRepository?,
            systemClients: OauthSystemClientRepository,
        ): EntryRegistryRuntime =
            EntryRegistryRuntime(JdbcEntryRegistry(approvals, businessEntries, OauthSystemEntryClientReader(systemClients)))
    }
}

/**
 * Façade over [ClientRegistry] so `modules/web` wires the conditional Business client registry
 * without taking a compile-time dependency on `modules/authorization` (`module-structure.md §4.2`).
 */
class ClientRegistryRuntime private constructor(
    val clientRegistry: ClientRegistry,
) {
    companion object {
        /**
         * The Business client registry with the entry registry (#1338): an interactive client resolves only through one
         * exact approved entry.
         */
        fun create(
            repository: BusinessProviderRegistryRepository,
            entries: EntryRegistryRuntime,
        ): ClientRegistryRuntime = ClientRegistryRuntime(JdbcClientRegistry(repository, entries.entryRegistry))
    }
}

/**
 * Application-layer constants and factory façade so `modules/web` composes the #1293 registry
 * without taking a compile-time dependency on `modules/authorization` (`module-structure.md §4.2`).
 */
object AuthRegistryFacade {
    const val BUSINESS_CALLER_PORT_TYPE: String = "co.datapipelines.authorization.BusinessBrowserCallerPort"

    const val PROVIDERS_CONFIGURE_CODE: String = BusinessSeedPins.PROVIDERS_CONFIGURE_CODE
    const val CLIENTS_MANAGE_CODE: String = BusinessSeedPins.CLIENTS_MANAGE_CODE
    const val SERVICES_MANAGE_CODE: String = BusinessSeedPins.SERVICES_MANAGE_CODE
    const val PRINCIPALS_MANAGE_CODE: String = BusinessSeedPins.PRINCIPALS_MANAGE_CODE
    const val TENANTS_MANAGE_CODE: String = BusinessSeedPins.TENANTS_MANAGE_CODE
    const val ASSIGNMENTS_MANAGE_CODE: String = BusinessSeedPins.ASSIGNMENTS_MANAGE_CODE

    val ALL_ADMIN_PERMISSION_CODES: Set<String> = BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.values.toSet()

    fun createBusinessRequestAuthorizer(
        callerPortBean: Any,
        installationRepo: BusinessInstallationRepository,
        identityRepo: BusinessIdentityRepository,
        grantRepo: BusinessGrantRepository,
    ): BusinessRequestAuthorizer {
        require(callerPortBean is BusinessBrowserCallerPort) {
            "Expected $BUSINESS_CALLER_PORT_TYPE bean, got ${callerPortBean.javaClass.name}"
        }
        return BusinessRequestAuthorizerAdapter(
            callerPort = callerPortBean,
            installationRepo = installationRepo,
            identityRepo = identityRepo,
            grantRepo = grantRepo,
        )
    }
}
