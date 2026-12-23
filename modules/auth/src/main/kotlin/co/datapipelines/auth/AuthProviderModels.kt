package co.datapipelines.auth

import java.time.Instant
import java.util.UUID

/** Singleton row of `public.auth_registry_state` (#1293 A01b, V77). */
data class AuthRegistryStateRow(
    val singletonKey: Short,
    val initialized: Boolean,
    val initializedAt: Instant?,
    val configImportDigest: String?,
    val configDriftDetected: Boolean,
    val configDriftSummary: String?,
    val registryRevision: Long,
    val updatedAt: Instant,
)

/** Row of `public.auth_providers` (#1293 A01b, V77). Secret bytes are never printed in [toString]. */
data class AuthProviderRow(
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
    val clientSecretSealed: ByteArray?,
    val encryptionKeyVersion: Int?,
    val ownerId: String,
    val currentVersion: Long,
    val revision: Long,
    val metadataExpiresAt: Instant?,
    val revokedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val trustRevision: Long = 1L,
) {
    val isActive: Boolean get() = state == STATE_ACTIVE && revokedAt == null

    fun isMetadataExpired(now: Instant): Boolean = metadataExpiresAt != null && !metadataExpiresAt.isAfter(now)

    fun isUsableForSystem(now: Instant): Boolean = isActive && systemEnabled && !isMetadataExpired(now)

    fun isEligibleForBusiness(now: Instant): Boolean =
        isActive && protocol == PROTOCOL_OIDC && !issuerUri.isNullOrBlank() && !isMetadataExpired(now)

    override fun toString(): String =
        "AuthProviderRow(id=$id, registrationId=$registrationId, protocol=$protocol, state=$state, " +
            "systemEnabled=$systemEnabled, revision=$revision, credentialVersion=$credentialVersion, " +
            "clientSecretSealed=[REDACTED])"

    /**
     * Every column takes part, the sealed secret by content: a registry update decides "nothing changed" by this
     * equality, so a field left out here is an edit silently answered 200 and never written.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AuthProviderRow) return false
        return plainColumns() == other.plainColumns() && (clientSecretSealed contentEquals other.clientSecretSealed)
    }

    override fun hashCode(): Int = (id.hashCode() * 31 + revision.hashCode()) * 31 + trustRevision.hashCode()

    private fun plainColumns(): List<Any?> =
        listOf(
            id,
            registrationId,
            protocol,
            state,
            systemEnabled,
            displayName,
            issuerUri,
            discoveryUri,
            jwksUri,
            authorizationUri,
            tokenUri,
            userInfoUri,
            userNameAttribute,
            emailsUri,
            scopes,
            pictureHosts,
            trustEmailWithoutVerifiedClaim,
            approvedRedirects,
            approvedOrigins,
            callbackUri,
            clientId,
            credentialRef,
            credentialVersion,
            encryptionKeyVersion,
            ownerId,
            currentVersion,
            revision,
            metadataExpiresAt,
            revokedAt,
            createdAt,
            updatedAt,
            trustRevision,
        )

    companion object {
        const val STATE_ACTIVE = "ACTIVE"
        const val STATE_DISABLED = "DISABLED"
        const val STATE_REVOKED = "REVOKED"
        const val PROTOCOL_OIDC = "oidc"
        const val PROTOCOL_OAUTH2 = "oauth2"
    }
}

/**
 * One provider as resolve reads it (#1293 round 5, R5-D8): the provider row, the registry revision, and the digests of
 * the version row the provider row names (`current_version`), all from one statement. [versionPresent] is false when
 * that version row is missing.
 */
data class AuthProviderSnapshot(
    val provider: AuthProviderRow,
    val registryRevision: Long,
    val versionPresent: Boolean,
    val metadataDigest: String?,
    val jwksDigest: String?,
)

/** Immutable metadata snapshot row in `public.auth_provider_versions` (V77). */
data class AuthProviderVersionRow(
    val providerId: UUID,
    val revision: Long,
    val metadataDigest: String,
    val metadataJson: String,
    val jwksDigest: String?,
    val validatedAt: Instant,
    val expiresAt: Instant?,
)

/** Idempotency command receipt row in `public.auth_registry_commands` (V77). */
data class AuthRegistryCommandRow(
    val id: UUID,
    val commandIdentityKey: String,
    val actorUserId: UUID,
    val commandKind: String,
    val requestDigest: String,
    val state: String,
    val transitionId: UUID?,
    val resultRef: String?,
    val resultRevision: Long?,
    val correlationId: UUID,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** Append-only audit row in `public.auth_registry_audit` (V77). */
data class AuthRegistryAuditRow(
    val id: UUID,
    val correlationId: UUID,
    val actorUserId: UUID?,
    val providerId: UUID?,
    val action: String,
    val outcome: String,
    val reasonCode: String,
    val beforeRevision: Long?,
    val afterRevision: Long?,
    val detailsJson: String,
    val createdAt: Instant,
    /** The entry approval an approval event changed (#1338); null for a provider event. */
    val approvalId: UUID? = null,
)
