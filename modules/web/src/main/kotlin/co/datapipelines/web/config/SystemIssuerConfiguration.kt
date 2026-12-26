package co.datapipelines.web.config

import co.datapipelines.application.oauth.SystemOauthActivation
import co.datapipelines.application.oauth.SystemOauthFacade
import co.datapipelines.application.oauth.SystemOauthSpec
import co.datapipelines.application.registry.EntryRegistryRuntime
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerKeyFactory
import co.datapipelines.auth.oauth.IssuerSigningKeyRepository
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.SystemOauthBackend
import co.datapipelines.auth.oauth.web.OauthHttpConfiguration
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration

/**
 * Assembles the System issuer behind the protocol chains of `auth` (#1239 §A.1), only while the issuer is enabled.
 *
 * No bean supplies [SystemOauthActivation] in any installation until #1327. Without one, discovery and the key set answer, and
 * every route that would mint, consume or close answers `temporarily_unavailable` and writes nothing.
 */
@Configuration
@ConditionalOnProperty(name = ["datapipelines.auth.oauth.enabled"], havingValue = "true")
class SystemIssuerConfiguration {
    @Bean(OauthHttpConfiguration.SYSTEM_KEYS)
    fun systemIssuerSigningKeys(
        jdbc: NamedParameterJdbcTemplate,
        sealer: SecretSealer,
    ): IssuerSigningKeys = IssuerSigningKeys(IssuerSigningKeyRepository(jdbc, OauthSide.SYSTEM), IssuerKeyFactory(sealer, OauthSide.SYSTEM))

    @Bean
    @Suppress("LongParameterList") // the assembly: every parameter is one collaborator of the issuer
    fun systemOauthBackend(
        endpoints: IssuerEndpoints,
        jdbc: NamedParameterJdbcTemplate,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
        @Qualifier(OauthHttpConfiguration.SYSTEM_KEYS) signingKeys: IssuerSigningKeys,
        sealer: SecretSealer,
        audit: AuditLogger,
        mfa: MfaRepository,
        directory: SharedLoginDirectoryPort,
        entries: EntryRegistryRuntime,
        properties: AuthProperties,
        activation: ObjectProvider<SystemOauthActivation>,
    ): SystemOauthBackend =
        SystemOauthFacade.create(
            SystemOauthSpec(
                endpoints = endpoints,
                jdbc = jdbc,
                transactionManager = transactionManager,
                signingKeys = signingKeys,
                sealer = sealer,
                audit = audit,
                mfa = mfa,
                directory = directory,
                entries = entries,
                attemptTtl = Duration.ofSeconds(properties.oauth.transactionTtlSeconds),
                codeTtl = Duration.ofSeconds(properties.oauth.codeTtlSeconds),
                activation = activation.getIfAvailable(),
            ),
        )
}
