package co.datapipelines.auth.business

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate

/**
 * Explicit Spring configuration for Business metadata JDBC repositories and setup service (#1292).
 *
 * Loaded ONLY when `datapipelines.business.enabled=true` so disabled deployments register zero
 * Business beans. System [co.datapipelines.auth.AuthConfiguration] remains untouched.
 */
@Configuration
@ConditionalOnProperty(name = [BusinessProperties.ENABLED_KEY], havingValue = "true")
@EnableConfigurationProperties(BusinessProperties::class)
class BusinessMetadataConfiguration {
    @Bean
    fun businessInstallationRepository(jdbcTemplate: JdbcTemplate): BusinessInstallationRepository =
        BusinessInstallationRepository(jdbcTemplate)

    @Bean
    fun businessIdentityRepository(jdbcTemplate: JdbcTemplate): BusinessIdentityRepository = BusinessIdentityRepository(jdbcTemplate)

    @Bean
    fun businessCustomRoleRepository(jdbcTemplate: JdbcTemplate): BusinessCustomRoleRepository = BusinessCustomRoleRepository(jdbcTemplate)

    @Bean
    fun businessDefinitionRepository(
        jdbcTemplate: JdbcTemplate,
        customRoleRepository: BusinessCustomRoleRepository,
    ): BusinessDefinitionRepository = BusinessDefinitionRepository(jdbcTemplate, customRoleRepository)

    @Bean
    fun businessGrantRepository(
        jdbcTemplate: JdbcTemplate,
        installationRepository: BusinessInstallationRepository,
        identityRepository: BusinessIdentityRepository,
        customRoleRepository: BusinessCustomRoleRepository,
    ): BusinessGrantRepository = BusinessGrantRepository(jdbcTemplate, installationRepository, identityRepository, customRoleRepository)

    @Bean
    fun businessSetupService(
        installationRepository: BusinessInstallationRepository,
        identityRepository: BusinessIdentityRepository,
        grantRepository: BusinessGrantRepository,
    ): BusinessSetupService = BusinessSetupService(installationRepository, identityRepository, grantRepository)
}
