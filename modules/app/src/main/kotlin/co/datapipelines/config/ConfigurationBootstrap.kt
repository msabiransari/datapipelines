package co.datapipelines.config

import co.datapipelines.web.configuration.ConfigurationInitializer
import co.datapipelines.web.configuration.InitializedConfiguration
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Makes the initialized configuration provider depend on the entire guarded Flyway strategy. */
@Configuration(proxyBeanMethods = false)
class ConfigurationBootstrap {
    @Bean
    @DependsOnDatabaseInitialization
    fun initializedConfiguration(initializer: ConfigurationInitializer): InitializedConfiguration = initializer.initialize()
}
