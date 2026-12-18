package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthProviderVersionRow
import java.time.Instant
import java.util.UUID

data class ProviderCreateCommand(
    val registrationId: String,
    val protocol: String = AuthProviderRow.PROTOCOL_OIDC,
    val displayName: String,
    val systemEnabled: Boolean = true,
    val issuerUri: String? = null,
    val discoveryUri: String? = null,
    val authorizationUri: String? = null,
    val tokenUri: String? = null,
    val userInfoUri: String? = null,
    val userNameAttribute: String? = null,
    val emailsUri: String? = null,
    val scopes: List<String> = emptyList(),
    val pictureHosts: List<String> = emptyList(),
    val approvedOrigins: List<String> = emptyList(),
    val callbackUri: String? = null,
    val clientId: String,
    val clientSecret: String? = null,
    val trustEmailWithoutVerifiedClaim: Boolean = false,
    val idempotencyKey: String? = null,
    val correlationId: UUID = UUID.randomUUID(),
) {
    override fun toString(): String = "ProviderCreateCommand(registrationId=$registrationId, protocol=$protocol, clientSecret=[REDACTED])"
}

data class ProviderUpdateCommand(
    val expectedRevision: Long,
    val displayName: String? = null,
    val state: String? = null,
    val systemEnabled: Boolean? = null,
    val scopes: List<String>? = null,
    val pictureHosts: List<String>? = null,
    val approvedOrigins: List<String>? = null,
    val clientId: String? = null,
    val clientSecret: String? = null,
    val trustEmailWithoutVerifiedClaim: Boolean? = null,
    val refreshMetadata: Boolean = false,
    val idempotencyKey: String? = null,
    val correlationId: UUID = UUID.randomUUID(),
) {
    override fun toString(): String = "ProviderUpdateCommand(expectedRevision=$expectedRevision, state=$state, clientSecret=[REDACTED])"
}

data class ProviderRevokeCommand(
    val expectedRevision: Long,
    val reason: String,
    val idempotencyKey: String? = null,
    val correlationId: UUID = UUID.randomUUID(),
)

data class ProviderView(
    val id: UUID,
    val registrationId: String,
    val protocol: String,
    val state: String,
    val systemEnabled: Boolean,
    val displayName: String,
    val issuerUri: String?,
    val discoveryUri: String?,
    val jwksUri: String?,
    val authorizationUri: String?,
    val tokenUri: String?,
    val userInfoUri: String?,
    val userNameAttribute: String?,
    val emailsUri: String?,
    val scopes: List<String>,
    val pictureHosts: List<String>,
    val trustEmailWithoutVerifiedClaim: Boolean,
    val approvedRedirects: List<String>,
    val approvedOrigins: List<String>,
    val callbackUri: String,
    val clientId: String,
    val credentialRef: String,
    val credentialVersion: Int,
    val encryptionKeyVersion: Int?,
    val ownerId: String,
    val currentVersion: Long,
    val revision: Long,
    val metadataExpiresAt: Instant?,
    val revokedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

data class ProviderListView(
    val registryRevision: Long,
    val initialized: Boolean,
    val configDriftDetected: Boolean,
    val configDriftSummary: String?,
    val providers: List<ProviderView>,
)

data class ProviderDetailView(
    val registryRevision: Long,
    val provider: ProviderView,
    val versions: List<AuthProviderVersionRow>,
)

/** Restricted provider summary shown on the Business side of `/admin/auth/providers` (no System secrets/URLs). */
data class BusinessVisibleProviderSummary(
    val id: UUID,
    val registrationId: String,
    val displayName: String,
    val issuerUri: String,
    val state: String,
    val revision: Long,
)
