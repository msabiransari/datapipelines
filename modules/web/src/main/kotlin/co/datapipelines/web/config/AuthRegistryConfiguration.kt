package co.datapipelines.web.config

import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.directory.SharedLoginDirectoryCoordinator
import co.datapipelines.application.registry.EntryRegistryRuntime
import co.datapipelines.application.registry.ProviderRegistryRuntime
import co.datapipelines.application.registry.RegistryRequestDigester
import co.datapipelines.application.registry.SystemAuthProviderService
import co.datapipelines.application.registry.SystemProviderMetadataDeps
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.OauthSystemClientRepository
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.ProviderNamespaceAdapter
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.SharedLoginDirectoryRepository
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.business.BusinessEntryRepository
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

    /** The ONE transactional writer for the shared human login directory, always wired in both deployment modes (#1337). */
    @Bean
    fun sharedLoginDirectoryPort(
        repository: SharedLoginDirectoryRepository,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
    ): SharedLoginDirectoryPort = SharedLoginDirectoryCoordinator(repository, transactionManager)

    /**
     * The entry registry (#1338): the public approval reader and the System client reader (#1239) in both modes, the
     * Business entry reader in Business mode.
     */
    @Bean
    fun entryRegistryRuntime(
        approvals: AuthEntryRepository,
        businessEntries: ObjectProvider<BusinessEntryRepository>,
        systemClients: OauthSystemClientRepository,
    ): EntryRegistryRuntime = EntryRegistryRuntime.create(approvals, businessEntries.getIfAvailable(), systemClients)

    /** The request digest key, derived from the signing secret for this purpose only (R2-D9). */
    @Bean
    fun registryRequestDigester(jwtService: JwtService): RegistryRequestDigester =
        RegistryRequestDigester(jwtService.deriveSubkey(RegistryRequestDigester.SUBKEY_LABEL))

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
        authorityTransitionRuntime: AuthorityTransitionRuntime,
        registryRequestDigester: RegistryRequestDigester,
        namespaceAdapter: ObjectProvider<ProviderNamespaceAdapter>,
        entryRepository: AuthEntryRepository,
        sharedLoginDirectoryPort: SharedLoginDirectoryPort,
    ): SystemAuthProviderService =
        SystemAuthProviderService(
            repository = repository,
            userRepository = userRepository,
            mfaRepository = mfaRepository,
            metadata = SystemProviderMetadataDeps(authProperties, metadataHttpClient, secretSealer, objectMapper),
            transactionManager = transactionManager,
            authority = authorityTransitionRuntime,
            digester = registryRequestDigester,
            sharedLoginDirectory = sharedLoginDirectoryPort,
            namespaceAdapter = namespaceAdapter.getIfAvailable() ?: ProviderNamespaceAdapter.DEFAULT,
            entryRepository = entryRepository,
        )
}
