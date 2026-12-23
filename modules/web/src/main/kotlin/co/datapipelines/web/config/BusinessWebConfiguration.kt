package co.datapipelines.web.config

import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.business.BusinessMetadataRuntime
import co.datapipelines.application.business.BusinessMetadataSpec
import co.datapipelines.application.business.BusinessOperatorFacade
import co.datapipelines.application.business.BusinessRepositories
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProperties
import co.datapipelines.auth.business.BusinessSetupService
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.PlatformTransactionManager

/**
 * Explicit web-layer composition of the Business metadata façade and the operator façade (#1292).
 *
 * Loaded ONLY when `datapipelines.business.enabled=true`. Declares zero REST controllers,
 * zero HTTP routes, zero MCP tools, and zero authorization-module imports.
 */
@Configuration
@ConditionalOnProperty(name = [BusinessProperties.ENABLED_KEY], havingValue = "true")
class BusinessWebConfiguration {
    @Bean
    fun businessOperatorFacade(
        setupService: BusinessSetupService,
        installationRepository: BusinessInstallationRepository,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
    ): BusinessOperatorFacade = BusinessOperatorFacade(setupService, installationRepository, transactionManager)

    /** The four Business ports in their production form; what a later lane owns is refused until that lane lands. */
    @Bean
    @Suppress("LongParameterList")
    fun businessMetadataRuntime(
        installationRepository: BusinessInstallationRepository,
        identityRepository: BusinessIdentityRepository,
        customRoleRepository: BusinessCustomRoleRepository,
        definitionRepository: BusinessDefinitionRepository,
        grantRepository: BusinessGrantRepository,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
        authorityTransitionRuntime: AuthorityTransitionRuntime,
        sharedLoginDirectoryPort: SharedLoginDirectoryPort,
        authProviderRepository: AuthProviderRepository,
    ): BusinessMetadataRuntime =
        BusinessMetadataRuntime.create(
            BusinessMetadataSpec.over(
                repositories =
                    BusinessRepositories(
                        installationRepository,
                        identityRepository,
                        customRoleRepository,
                        definitionRepository,
                        grantRepository,
                    ),
                metadataTransactionManager = transactionManager,
                authority = authorityTransitionRuntime,
                sharedLoginDirectory = sharedLoginDirectoryPort,
                providerRepository = authProviderRepository,
            ),
        )
}
