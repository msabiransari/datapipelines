package co.datapipelines.web.config

import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.business.BusinessMetadataRuntime
import co.datapipelines.application.registry.AuthRegistryFacade
import co.datapipelines.application.registry.BusinessAuthRegistryService
import co.datapipelines.application.registry.BusinessTrustedOrigins
import co.datapipelines.application.registry.ClientRegistryRuntime
import co.datapipelines.application.registry.EntryRegistryRuntime
import co.datapipelines.application.registry.RegistryRequestDigester
import co.datapipelines.application.registry.SystemAuthProviderService
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.SameOriginGuard
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProperties
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.web.authapi.AbstractBusinessAuthRegistryController
import co.datapipelines.web.ui.AbstractBusinessAuthUiController
import co.datapipelines.web.ui.ThemeResolver
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.transaction.PlatformTransactionManager

/**
 * Conditional auto-configuration for Business client registry ports (#1293 §A.2–§A.3).
 *
 * Loaded ONLY when `datapipelines.business.enabled=true`. Declares [ClientRegistry] and
 * [BusinessAuthRegistryService] without registering any Business HTTP route unless a verified
 * [BusinessBrowserCallerPort] bean is ALSO present (see [BusinessAuthHttpAutoConfiguration]).
 */
@AutoConfiguration
@ConditionalOnProperty(name = [BusinessProperties.ENABLED_KEY], havingValue = "true")
@EnableConfigurationProperties(BusinessProperties::class)
class BusinessAuthRegistryAutoConfiguration {
    @Bean
    fun clientRegistryRuntime(
        repository: BusinessProviderRegistryRepository,
        entries: EntryRegistryRuntime,
    ): ClientRegistryRuntime = ClientRegistryRuntime.create(repository, entries)

    @Bean
    @Suppress("LongParameterList")
    fun businessAuthRegistryService(
        authProviderRepo: AuthProviderRepository,
        installationRepo: BusinessInstallationRepository,
        identityRepo: BusinessIdentityRepository,
        registryRepo: BusinessProviderRegistryRepository,
        metadataHttpClient: ProviderMetadataHttpClient,
        objectMapper: ObjectMapper,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
        authorityTransitionRuntime: AuthorityTransitionRuntime,
        businessMetadataRuntime: BusinessMetadataRuntime,
        registryRequestDigester: RegistryRequestDigester,
        businessProperties: BusinessProperties,
        entryApprovals: AuthEntryRepository,
        entryRepository: BusinessEntryRepository,
    ): BusinessAuthRegistryService =
        BusinessAuthRegistryService(
            authProviderRepo = authProviderRepo,
            installationRepo = installationRepo,
            identityRepo = identityRepo,
            registryRepo = registryRepo,
            metadataHttpClient = metadataHttpClient,
            objectMapper = objectMapper,
            transactionManager = transactionManager,
            authority = authorityTransitionRuntime,
            access = businessMetadataRuntime.registryAccess,
            digester = registryRequestDigester,
            // #1293 round 5 (R5-D5): the operator's approved origins, canonical as the registry compares them.
            trustedOrigins =
                BusinessTrustedOrigins(
                    managedJwks =
                        businessProperties.auth.managedJwksOrigins
                            .map(metadataHttpClient::canonicalizeOrigin)
                            .toSet(),
                    nativeRedirect =
                        businessProperties.auth.nativeRedirectOrigins
                            .map(metadataHttpClient::canonicalizeOrigin)
                            .toSet(),
                ),
            entryRepository = entryRepository,
            entryApprovals = entryApprovals,
        )
}

/**
 * Conditional auto-configuration for Business authentication administration HTTP handlers (#1293 §A.2).
 *
 * Loaded ONLY when BOTH `datapipelines.business.enabled=true` AND a verified
 * [BusinessBrowserCallerPort] bean exist. Because production registers no `BusinessBrowserCallerPort`
 * until #1239/#1295, Business HTTP routes and the Business request authorizer remain completely absent
 * in production and in Business-enabled-without-verifier boots.
 */
@AutoConfiguration(after = [BusinessAuthRegistryAutoConfiguration::class])
@ConditionalOnProperty(name = [BusinessProperties.ENABLED_KEY], havingValue = "true")
@ConditionalOnBean(type = [AuthRegistryFacade.BUSINESS_CALLER_PORT_TYPE])
class BusinessAuthWebAutoConfiguration {
    @Bean
    @Primary
    fun businessRequestAuthorizer(
        applicationContext: ApplicationContext,
        installationRepo: BusinessInstallationRepository,
        identityRepo: BusinessIdentityRepository,
        grantRepo: BusinessGrantRepository,
    ): BusinessRequestAuthorizer {
        val callerPortType = Class.forName(AuthRegistryFacade.BUSINESS_CALLER_PORT_TYPE)
        val callerPort = applicationContext.getBean(callerPortType)
        return AuthRegistryFacade.createBusinessRequestAuthorizer(
            callerPortBean = callerPort,
            installationRepo = installationRepo,
            identityRepo = identityRepo,
            grantRepo = grantRepo,
        )
    }

    @Bean
    fun businessAuthUiController(
        themeResolver: ThemeResolver,
        systemService: SystemAuthProviderService,
    ): AbstractBusinessAuthUiController = BusinessAuthUiController(themeResolver, systemService)

    @Bean
    fun businessAuthRegistryController(
        service: BusinessAuthRegistryService,
        sameOriginGuard: SameOriginGuard,
        objectMapper: ObjectMapper,
    ): AbstractBusinessAuthRegistryController = BusinessAuthRegistryController(service, sameOriginGuard, objectMapper)

    private inner class BusinessAuthUiController(
        themeResolver: ThemeResolver,
        systemService: SystemAuthProviderService,
    ) : AbstractBusinessAuthUiController(themeResolver, systemService)

    private inner class BusinessAuthRegistryController(
        service: BusinessAuthRegistryService,
        sameOriginGuard: SameOriginGuard,
        objectMapper: ObjectMapper,
    ) : AbstractBusinessAuthRegistryController(service, sameOriginGuard, objectMapper)
}
