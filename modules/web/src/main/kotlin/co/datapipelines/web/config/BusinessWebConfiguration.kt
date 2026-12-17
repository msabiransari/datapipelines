package co.datapipelines.web.config

import co.datapipelines.application.business.BusinessOperatorFacade
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProperties
import co.datapipelines.auth.business.BusinessSetupService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Explicit web-layer composition for Business metadata operator façade (#1292).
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
    ): BusinessOperatorFacade = BusinessOperatorFacade(setupService, installationRepository)
}
