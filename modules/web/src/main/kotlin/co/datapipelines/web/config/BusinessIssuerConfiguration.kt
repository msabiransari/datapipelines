package co.datapipelines.web.config

import co.datapipelines.application.business.BusinessMetadataRuntime
import co.datapipelines.application.oauth.BusinessOauthActivation
import co.datapipelines.application.oauth.BusinessOauthFacade
import co.datapipelines.application.oauth.BusinessOauthIssuer
import co.datapipelines.application.oauth.BusinessOauthSpec
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.business.BusinessProperties
import co.datapipelines.auth.oauth.BusinessSignInBackend
import co.datapipelines.auth.oauth.BusinessUpstream
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerKeyFactory
import co.datapipelines.auth.oauth.IssuerSigningKeyRepository
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OidcBusinessUpstream
import co.datapipelines.auth.oauth.web.BusinessOauthHttpConfiguration
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.jwt.JwtDecoderFactory
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration

/**
 * Assembles the Business half of the issuer (#1239 §A.2), only while the issuer and Business are both enabled. The System
 * backend keeps its own resource; the primary backend sends every other request to Business.
 *
 * No bean supplies [BusinessOauthActivation] in any installation until #1327. The issuer's browser caller is not published
 * here either: #1295 registers it together with the first Business operations.
 */
@Configuration
@ConditionalOnProperty(name = ["datapipelines.auth.oauth.enabled", BusinessProperties.ENABLED_KEY], havingValue = "true")
class BusinessIssuerConfiguration {
    @Bean(BusinessOauthHttpConfiguration.BUSINESS_KEYS)
    fun businessIssuerSigningKeys(
        jdbc: NamedParameterJdbcTemplate,
        sealer: SecretSealer,
    ): IssuerSigningKeys =
        IssuerSigningKeys(IssuerSigningKeyRepository(jdbc, OauthSide.BUSINESS), IssuerKeyFactory(sealer, OauthSide.BUSINESS))

    @Bean
    fun businessUpstream(
        providers: AuthProviderRepository,
        sealer: SecretSealer,
        tokens: RestClientAuthorizationCodeTokenResponseClient,
        decoders: JwtDecoderFactory<ClientRegistration>,
        endpoints: IssuerEndpoints,
    ): BusinessUpstream = OidcBusinessUpstream(providers, sealer, tokens, decoders, endpoints)

    @Bean
    @Suppress("LongParameterList") // the assembly: every parameter is one collaborator of the issuer
    fun businessOauthIssuer(
        @Qualifier("systemOauthBackend") system: OauthBackend,
        endpoints: IssuerEndpoints,
        jdbc: NamedParameterJdbcTemplate,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
        @Qualifier(BusinessOauthHttpConfiguration.BUSINESS_KEYS) signingKeys: IssuerSigningKeys,
        metadata: BusinessMetadataRuntime,
        sealer: SecretSealer,
        upstream: BusinessUpstream,
        properties: AuthProperties,
        activation: ObjectProvider<BusinessOauthActivation>,
    ): BusinessOauthIssuer =
        BusinessOauthFacade.create(
            system,
            BusinessOauthSpec(
                endpoints = endpoints,
                jdbc = jdbc,
                transactionManager = transactionManager,
                signingKeys = signingKeys,
                metadata = metadata,
                sealer = sealer,
                upstream = upstream,
                attemptTtl = Duration.ofSeconds(properties.oauth.transactionTtlSeconds),
                codeTtl = Duration.ofSeconds(properties.oauth.codeTtlSeconds),
                activation = activation.getIfAvailable(),
            ),
        )

    /** The protocol rows are one set of routes for both sides, so they are given the backend that knows both. */
    @Bean
    @Primary
    fun sidedOauthBackend(issuer: BusinessOauthIssuer): OauthBackend = issuer.oauth

    @Bean
    fun businessSignInBackend(issuer: BusinessOauthIssuer): BusinessSignInBackend = issuer.signIn
}
