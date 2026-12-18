package co.datapipelines.web.config

import co.datapipelines.application.registry.ProviderRegistryRuntime
import co.datapipelines.application.registry.SystemAuthProviderService
import co.datapipelines.application.transition.RegistryFenceCoordinator
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.UserRepository
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.PlatformTransactionManager

/**
 * Always-on System wiring for the shared identity provider registry (#1293 A01b).
 *
 * Registers the primary-PostgreSQL [ProviderRegistry] port and [SystemAuthProviderService].
 * Business-side ports and HTTP handlers stay strictly conditional in [BusinessAuthWebAutoConfiguration].
 */
@Configuration
class AuthRegistryConfiguration {
    @Bean
    fun providerRegistryRuntime(repository: AuthProviderRepository): ProviderRegistryRuntime = ProviderRegistryRuntime.create(repository)

    @Bean
    @Suppress("LongParameterList")
    fun systemAuthProviderService(
        repository: AuthProviderRepository,
        userRepository: UserRepository,
        mfaRepository: MfaRepository,
        authProperties: AuthProperties,
        metadataHttpClient: ProviderMetadataHttpClient,
        secretSealer: SecretSealer,
        objectMapper: ObjectMapper,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
        fenceCoordinatorProvider: ObjectProvider<RegistryFenceCoordinator>,
    ): SystemAuthProviderService =
        SystemAuthProviderService(
            repository = repository,
            userRepository = userRepository,
            mfaRepository = mfaRepository,
            authProperties = authProperties,
            metadataHttpClient = metadataHttpClient,
            secretSealer = secretSealer,
            objectMapper = objectMapper,
            transactionManager = transactionManager,
            fenceCoordinator = fenceCoordinatorProvider.ifAvailable,
        )
}
