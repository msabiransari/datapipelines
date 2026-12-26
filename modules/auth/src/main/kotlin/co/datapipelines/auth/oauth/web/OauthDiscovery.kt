package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthPaths
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.proc.SecurityContext
import jakarta.servlet.Filter
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationServerMetadataClaimNames
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings
import org.springframework.security.oauth2.server.authorization.web.NimbusJwkSetEndpointFilter
import org.springframework.security.oauth2.server.authorization.web.OAuth2AuthorizationServerMetadataEndpointFilter
import org.springframework.security.oauth2.server.resource.web.OAuth2ProtectedResourceMetadataFilter

/**
 * The three public documents of the System issuer (#1239 §A.2). Every address comes from the configured origin, never from
 * the request. The library adds capabilities this issuer does not have, so the issuer document is written as a closed set.
 */
class OauthDiscovery(
    private val endpoints: IssuerEndpoints,
) {
    fun issuer(): Filter =
        OAuth2AuthorizationServerMetadataEndpointFilter().apply {
            setAuthorizationServerMetadataCustomizer { document ->
                document.claims { claims ->
                    claims.clear()
                    claims.putAll(issuerClaims())
                }
            }
        }

    private fun issuerClaims(): Map<String, Any> {
        val clientProofs = listOf("none", "private_key_jwt")
        return linkedMapOf(
            OAuth2AuthorizationServerMetadataClaimNames.ISSUER to endpoints.issuer,
            OAuth2AuthorizationServerMetadataClaimNames.AUTHORIZATION_ENDPOINT to endpoints.authorize,
            OAuth2AuthorizationServerMetadataClaimNames.TOKEN_ENDPOINT to endpoints.token,
            OAuth2AuthorizationServerMetadataClaimNames.REVOCATION_ENDPOINT to endpoints.revoke,
            OAuth2AuthorizationServerMetadataClaimNames.JWKS_URI to endpoints.issuer + OauthPaths.SYSTEM_KEYS,
            OAuth2AuthorizationServerMetadataClaimNames.RESPONSE_TYPES_SUPPORTED to listOf("code"),
            OAuth2AuthorizationServerMetadataClaimNames.GRANT_TYPES_SUPPORTED to listOf("authorization_code", "client_credentials"),
            OAuth2AuthorizationServerMetadataClaimNames.CODE_CHALLENGE_METHODS_SUPPORTED to listOf("S256"),
            OAuth2AuthorizationServerMetadataClaimNames.TOKEN_ENDPOINT_AUTH_METHODS_SUPPORTED to clientProofs,
            TOKEN_ALGORITHMS to SIGNING,
            OAuth2AuthorizationServerMetadataClaimNames.REVOCATION_ENDPOINT_AUTH_METHODS_SUPPORTED to clientProofs,
            REVOCATION_ALGORITHMS to SIGNING,
            OAuth2AuthorizationServerMetadataClaimNames.SCOPES_SUPPORTED to SCOPES,
            ISS_IN_ANSWER to true,
            RESOURCES to listOf(endpoints.systemResource),
        )
    }

    fun systemResource(): Filter =
        OAuth2ProtectedResourceMetadataFilter().apply {
            setProtectedResourceMetadataCustomizer { document ->
                document.claims { claims ->
                    claims.clear()
                    claims["resource"] = endpoints.systemResource
                    claims["authorization_servers"] = listOf(endpoints.issuer)
                    claims["scopes_supported"] = SCOPES
                    claims["bearer_methods_supported"] = listOf("header")
                }
            }
        }

    /** Reading the key set never creates a key: before the first token it is an empty set. */
    fun systemKeys(keys: IssuerSigningKeys): Filter =
        NimbusJwkSetEndpointFilter(JWKSource<SecurityContext> { selector, _ -> selector.select(keys.publicKeys()) }, OauthPaths.SYSTEM_KEYS)

    /** What the library's issuer document filter reads; it is never derived from a request. */
    fun context(): AuthorizationServerContext {
        val settings =
            AuthorizationServerSettings
                .builder()
                .issuer(endpoints.issuer)
                .authorizationEndpoint(OauthPaths.AUTHORIZE)
                .tokenEndpoint(OauthPaths.TOKEN)
                .tokenRevocationEndpoint(OauthPaths.REVOKE)
                .jwkSetEndpoint(OauthPaths.SYSTEM_KEYS)
                .build()
        return object : AuthorizationServerContext {
            override fun getIssuer(): String = endpoints.issuer

            override fun getAuthorizationServerSettings(): AuthorizationServerSettings = settings
        }
    }

    private companion object {
        const val TOKEN_ALGORITHMS = "token_endpoint_auth_signing_alg_values_supported"
        const val REVOCATION_ALGORITHMS = "revocation_endpoint_auth_signing_alg_values_supported"
        const val ISS_IN_ANSWER = "authorization_response_iss_parameter_supported"
        const val RESOURCES = "protected_resources"
        val SIGNING = listOf("RS256")
        val SCOPES = listOf("workspace", "system")
    }
}
