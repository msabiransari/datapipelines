package co.datapipelines.auth

import org.slf4j.LoggerFactory
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.ClientAuthenticationMethod
import java.time.Instant
import java.util.UUID

/**
 * Dynamic primary-PostgreSQL [ClientRegistrationRepository] backed by `public.auth_providers` (#1293 §A.1).
 *
 * Deliberately does NOT implement `Iterable<ClientRegistration>` so Spring Security's
 * `OAuth2LoginConfigurer.init()` never queries the database during `SecurityFilterChain` bean
 * construction before Flyway and startup import finish. Call [listActiveRegistrations] for the
 * live enabled System provider list (`OidcRegistrations` in `web`).
 *
 * A registration whose identity namespace is not verified at its current revision is answered as a disabled one is (#1337
 * r14 N2): no sign-in starts and no code is exchanged through it, so neither the client secret nor a token leaves DP. The
 * admin provider list reads the rows themselves and still shows it.
 */
class RegistryClientRegistrationRepository(
    private val repository: AuthProviderRepository,
    private val secretSealer: SecretSealer,
    private val clock: () -> Instant = Instant::now,
) : ClientRegistrationRepository {
    private val log = LoggerFactory.getLogger(RegistryClientRegistrationRepository::class.java)

    override fun findByRegistrationId(registrationId: String): ClientRegistration? {
        val row = repository.findProviderByRegistrationId(registrationId) ?: return null
        if (!row.isUsableForSystem(clock())) return null
        if (!repository.hasVerifiedNamespace(row)) {
            log.warn(UNVERIFIED_SIGN_IN_REFUSED, registrationId)
            return null
        }
        return toClientRegistration(row)
    }

    fun listActiveRegistrations(): List<ClientRegistration> {
        val now = clock()
        return repository
            .listActiveSystemProviders()
            .filter { it.isUsableForSystem(now) && repository.hasVerifiedNamespace(it) }
            .mapNotNull(::toClientRegistration)
    }

    fun findActiveSystemProvider(registrationId: String): AuthProviderRow? {
        val row = repository.findProviderByRegistrationId(registrationId) ?: return null
        return row.takeIf { it.isUsableForSystem(clock()) && repository.hasVerifiedNamespace(it) }
    }

    fun findActiveSystemProviderById(providerId: UUID): AuthProviderRow? {
        val row = repository.findProviderById(providerId) ?: return null
        return row.takeIf { it.isUsableForSystem(clock()) && repository.hasVerifiedNamespace(it) }
    }

    fun activeSystemPictureHosts(): Set<String> {
        val now = clock()
        return repository
            .listActiveSystemProviders()
            .filter { it.isUsableForSystem(now) }
            .flatMapTo(mutableSetOf()) { it.pictureHosts }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun toClientRegistration(row: AuthProviderRow): ClientRegistration? {
        val sealed = row.clientSecretSealed
        val clientSecret =
            if (sealed == null) {
                ""
            } else {
                try {
                    secretSealer.open(sealed, row.id.toString())
                } catch (e: Exception) {
                    log.error(
                        "Failed to open sealed secret for provider id={} registration_id={}: {}",
                        row.id,
                        row.registrationId,
                        e.javaClass.simpleName,
                    )
                    return null
                }
            }
        val builder =
            ClientRegistration
                .withRegistrationId(row.registrationId)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .clientId(row.clientId)
                .clientSecret(clientSecret)
                .clientName(row.displayName)
                .redirectUri(row.callbackUri)
                .authorizationUri(requireNotNull(row.authorizationUri))
                .tokenUri(requireNotNull(row.tokenUri))
                .scope(row.scopes)
        if (row.protocol == AuthProviderRow.PROTOCOL_OIDC) {
            row.issuerUri?.let(builder::issuerUri)
            row.jwksUri?.let(builder::jwkSetUri)
            row.userInfoUri?.let(builder::userInfoUri)
            builder.userNameAttributeName(row.userNameAttribute ?: "sub")
        } else {
            row.userInfoUri?.let(builder::userInfoUri)
            builder.userNameAttributeName(requireNotNull(row.userNameAttribute))
        }
        return builder.build()
    }
}
