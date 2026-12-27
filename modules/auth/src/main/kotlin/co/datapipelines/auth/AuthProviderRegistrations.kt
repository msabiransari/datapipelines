package co.datapipelines.auth

import org.slf4j.LoggerFactory
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.ClientAuthenticationMethod

private val log = LoggerFactory.getLogger("co.datapipelines.auth.AuthProviderRegistrations")

/** This provider's client secret, empty for one that has none, or null when the sealed value cannot be opened. */
@Suppress("TooGenericExceptionCaught") // a value that cannot be opened is one outcome, whatever the cipher raised
internal fun AuthProviderRow.openClientSecret(sealer: SecretSealer): String? {
    val sealed = clientSecretSealed ?: return ""
    return try {
        sealer.open(sealed, id.toString())
    } catch (e: Exception) {
        log.error("Failed to open sealed secret for provider id={} registration_id={}: {}", id, registrationId, e.javaClass.simpleName)
        null
    }
}

/**
 * The provider row as Spring Security's client model. The System login and the Business sign-in share the row; each names its
 * own [name] and [redirectUri], so neither can receive the other's answer.
 */
internal fun AuthProviderRow.clientRegistration(
    clientSecret: String,
    name: String,
    redirectUri: String,
): ClientRegistration {
    val builder =
        ClientRegistration
            .withRegistrationId(name)
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
            .clientId(clientId)
            .clientSecret(clientSecret)
            .clientName(displayName)
            .redirectUri(redirectUri)
            .authorizationUri(requireNotNull(authorizationUri))
            .tokenUri(requireNotNull(tokenUri))
            .scope(scopes)
    userInfoUri?.let(builder::userInfoUri)
    if (protocol == AuthProviderRow.PROTOCOL_OIDC) {
        issuerUri?.let(builder::issuerUri)
        jwksUri?.let(builder::jwkSetUri)
        builder.userNameAttributeName(userNameAttribute ?: "sub")
    } else {
        builder.userNameAttributeName(requireNotNull(userNameAttribute))
    }
    return builder.build()
}
