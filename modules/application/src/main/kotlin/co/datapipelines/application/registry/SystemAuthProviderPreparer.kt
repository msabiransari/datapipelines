package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.ProviderMetadataException
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.SecretSealer
import com.fasterxml.jackson.databind.ObjectMapper
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

internal data class PreparedCreate(
    val row: AuthProviderRow,
    val metadataMap: Map<String, Any?>,
    val metadataDigest: String,
    val jwksDigest: String?,
    val requestDigest: String,
)

/**
 * Prepares validated [AuthProviderRow] payloads, pins metadata, and formats [ProviderView] projections
 * for [SystemAuthProviderService].
 */
internal class SystemAuthProviderPreparer(
    private val authProperties: AuthProperties,
    private val metadataHttpClient: ProviderMetadataHttpClient,
    private val secretSealer: SecretSealer,
    private val objectMapper: ObjectMapper,
    private val clock: () -> Instant,
) {
    fun prepareNewProvider(
        actor: AuthenticatedPrincipal,
        regId: String,
        cmd: ProviderCreateCommand,
    ): PreparedCreate {
        val providerId = UUID.randomUUID()
        val now = clock()
        val baseUrl = authProperties.baseUrl?.trim()?.trimEnd('/')
        val rawCallback =
            cmd.callbackUri?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (!baseUrl.isNullOrEmpty()) "$baseUrl/login/oauth2/code/$regId" else ""
        val callbackUri = metadataHttpClient.validateCallbackUri(rawCallback, baseUrl, regId)
        val sealedSecret = cmd.clientSecret?.takeIf { it.isNotEmpty() }?.let { secretSealer.seal(it, providerId.toString()) }
        val keyVersion = sealedSecret?.let { secretSealer.currentKeyVersion() }
        val credRef = "sealed:provider:$providerId:v1"
        val digest = requestDigest("create", regId, cmd.protocol, cmd.displayName, cmd.issuerUri, cmd.clientId)
        val seed = ProviderSeed(actor, providerId, regId, callbackUri, credRef, sealedSecret, keyVersion, now, digest)
        return if (cmd.protocol == AuthProviderRow.PROTOCOL_OIDC) {
            prepareNewOidc(seed, cmd)
        } else {
            prepareNewOAuth2(seed, cmd)
        }
    }

    private fun prepareNewOidc(
        seed: ProviderSeed,
        cmd: ProviderCreateCommand,
    ): PreparedCreate {
        val issuer = cmd.issuerUri?.trim().orEmpty()
        if (issuer.isEmpty()) throw ProviderMetadataException("missing_issuer_uri", "OIDC provider requires issuer_uri")
        val origins =
            (cmd.approvedOrigins.ifEmpty { listOf(metadataHttpClient.extractOrigin(issuer)) })
                .map(metadataHttpClient::canonicalizeOrigin)
                .toSet()
        val discovery = cmd.discoveryUri?.trim()?.takeIf { it.isNotEmpty() } ?: metadataHttpClient.discoveryUriForIssuer(issuer)
        val pinned = metadataHttpClient.fetchOidcMetadata(issuer, discovery, origins)
        val scopes = cmd.scopes.ifEmpty { listOf("openid", "profile", "email") }
        val row =
            AuthProviderRow(
                id = seed.providerId,
                registrationId = seed.regId,
                protocol = AuthProviderRow.PROTOCOL_OIDC,
                state = AuthProviderRow.STATE_ACTIVE,
                systemEnabled = cmd.systemEnabled,
                displayName = cmd.displayName.trim(),
                issuerUri = pinned.issuerUri,
                discoveryUri = pinned.discoveryUri,
                jwksUri = pinned.jwksUri,
                authorizationUri = pinned.authorizationUri,
                tokenUri = pinned.tokenUri,
                userInfoUri = pinned.userInfoUri,
                userNameAttribute = cmd.userNameAttribute?.trim()?.takeIf { it.isNotEmpty() } ?: "sub",
                emailsUri = null,
                scopes = scopes,
                pictureHosts = cmd.pictureHosts,
                trustEmailWithoutVerifiedClaim = cmd.trustEmailWithoutVerifiedClaim,
                approvedRedirects = listOf(seed.callbackUri),
                approvedOrigins = origins.sorted(),
                callbackUri = seed.callbackUri,
                clientId = cmd.clientId.trim(),
                credentialRef = seed.credRef,
                credentialVersion = 1,
                clientSecretSealed = seed.sealedSecret,
                encryptionKeyVersion = seed.keyVersion,
                ownerId = seed.actor.userId.toString(),
                currentVersion = 1L,
                revision = 1L,
                metadataExpiresAt = pinned.expiresAt,
                revokedAt = null,
                createdAt = seed.now,
                updatedAt = seed.now,
            )
        val meta =
            mapOf(
                "issuer" to pinned.issuerUri,
                "discovery_uri" to pinned.discoveryUri,
                "authorization_endpoint" to pinned.authorizationUri,
                "token_endpoint" to pinned.tokenUri,
                "jwks_uri" to pinned.jwksUri,
                "userinfo_endpoint" to pinned.userInfoUri,
            )
        return PreparedCreate(row, meta, pinned.metadataDigest, pinned.jwksDigest, seed.digest)
    }

    private fun prepareNewOAuth2(
        seed: ProviderSeed,
        cmd: ProviderCreateCommand,
    ): PreparedCreate {
        val oauth2 = validateOAuth2Inputs(cmd)
        val row =
            AuthProviderRow(
                id = seed.providerId,
                registrationId = seed.regId,
                protocol = AuthProviderRow.PROTOCOL_OAUTH2,
                state = AuthProviderRow.STATE_ACTIVE,
                systemEnabled = cmd.systemEnabled,
                displayName = cmd.displayName.trim(),
                issuerUri = null,
                discoveryUri = null,
                jwksUri = null,
                authorizationUri = oauth2.authUri,
                tokenUri = oauth2.tokenUri,
                userInfoUri = oauth2.userInfoUri,
                userNameAttribute = oauth2.userNameAttr,
                emailsUri = oauth2.emailsUri,
                scopes = cmd.scopes,
                pictureHosts = cmd.pictureHosts,
                trustEmailWithoutVerifiedClaim = cmd.trustEmailWithoutVerifiedClaim,
                approvedRedirects = listOf(seed.callbackUri),
                approvedOrigins = oauth2.origins,
                callbackUri = seed.callbackUri,
                clientId = cmd.clientId.trim(),
                credentialRef = seed.credRef,
                credentialVersion = 1,
                clientSecretSealed = seed.sealedSecret,
                encryptionKeyVersion = seed.keyVersion,
                ownerId = seed.actor.userId.toString(),
                currentVersion = 1L,
                revision = 1L,
                metadataExpiresAt = null,
                revokedAt = null,
                createdAt = seed.now,
                updatedAt = seed.now,
            )
        val meta =
            mapOf(
                "protocol" to "oauth2",
                "authorization_uri" to oauth2.authUri,
                "token_uri" to oauth2.tokenUri,
                "user_info_uri" to oauth2.userInfoUri,
                "emails_uri" to oauth2.emailsUri,
            )
        val metaDigest = sha256Hex(objectMapper.writeValueAsBytes(meta))
        return PreparedCreate(row, meta, metaDigest, null, seed.digest)
    }

    private fun validateOAuth2Inputs(cmd: ProviderCreateCommand): ValidatedOAuth2 {
        val authUri = cmd.authorizationUri?.trim().orEmpty()
        val tokenUri = cmd.tokenUri?.trim().orEmpty()
        val userInfoUri = cmd.userInfoUri?.trim().orEmpty()
        val userNameAttr = cmd.userNameAttribute?.trim().orEmpty()
        val missingRequired = listOf(authUri, tokenUri, userInfoUri, userNameAttr).any { it.isEmpty() }
        if (missingRequired || cmd.scopes.isEmpty()) {
            throw ProviderMetadataException("missing_oauth2_fields", "OAuth2 provider requires explicit endpoints, attribute, and scopes")
        }
        if (cmd.scopes.any { it.equals("openid", ignoreCase = true) }) {
            throw ProviderMetadataException("invalid_oauth2_scope", "OAuth2 provider must not request openid scope")
        }
        val emails = cmd.emailsUri?.trim()?.takeIf { it.isNotEmpty() }
        val origins =
            (
                cmd.approvedOrigins.ifEmpty {
                    listOfNotNull(
                        metadataHttpClient.extractOrigin(authUri),
                        metadataHttpClient.extractOrigin(tokenUri),
                        metadataHttpClient.extractOrigin(userInfoUri),
                        emails?.let(metadataHttpClient::extractOrigin),
                    )
                }
            ).map(metadataHttpClient::canonicalizeOrigin).toSet()
        metadataHttpClient.validateEndpointUri(authUri, origins, "authorization_uri")
        metadataHttpClient.validateEndpointUri(tokenUri, origins, "token_uri")
        metadataHttpClient.validateEndpointUri(userInfoUri, origins, "user_info_uri")
        emails?.let { metadataHttpClient.validateEndpointUri(it, origins, "emails_uri") }
        return ValidatedOAuth2(authUri, tokenUri, userInfoUri, userNameAttr, emails, origins.sorted())
    }

    fun requestDigest(vararg parts: Any?): String = sha256Hex(objectMapper.writeValueAsBytes(parts.toList()))

    fun toView(row: AuthProviderRow): ProviderView =
        ProviderView(
            id = row.id,
            registrationId = row.registrationId,
            protocol = row.protocol,
            state = row.state,
            systemEnabled = row.systemEnabled,
            displayName = row.displayName,
            issuerUri = row.issuerUri,
            discoveryUri = row.discoveryUri,
            jwksUri = row.jwksUri,
            authorizationUri = row.authorizationUri,
            tokenUri = row.tokenUri,
            userInfoUri = row.userInfoUri,
            userNameAttribute = row.userNameAttribute,
            emailsUri = row.emailsUri,
            scopes = row.scopes,
            pictureHosts = row.pictureHosts,
            trustEmailWithoutVerifiedClaim = row.trustEmailWithoutVerifiedClaim,
            approvedRedirects = row.approvedRedirects,
            approvedOrigins = row.approvedOrigins,
            callbackUri = row.callbackUri,
            clientId = row.clientId,
            credentialRef = row.credentialRef,
            credentialVersion = row.credentialVersion,
            encryptionKeyVersion = row.encryptionKeyVersion,
            ownerId = row.ownerId,
            currentVersion = row.currentVersion,
            revision = row.revision,
            metadataExpiresAt = row.metadataExpiresAt,
            revokedAt = row.revokedAt,
            createdAt = row.createdAt,
            updatedAt = row.updatedAt,
        )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private data class ProviderSeed(
        val actor: AuthenticatedPrincipal,
        val providerId: UUID,
        val regId: String,
        val callbackUri: String,
        val credRef: String,
        val sealedSecret: ByteArray?,
        val keyVersion: Int?,
        val now: Instant,
        val digest: String,
    )

    private data class ValidatedOAuth2(
        val authUri: String,
        val tokenUri: String,
        val userInfoUri: String,
        val userNameAttr: String,
        val emailsUri: String?,
        val origins: List<String>,
    )
}
