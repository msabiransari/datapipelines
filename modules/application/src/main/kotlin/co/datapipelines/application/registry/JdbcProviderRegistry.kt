package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.ProviderProtocol
import co.datapipelines.authorization.ProviderRegistry
import co.datapipelines.authorization.ProviderResolution
import co.datapipelines.authorization.RegistryRevisionVector
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.ResolvedProvider
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteFenceTargets
import org.springframework.dao.DataAccessException
import java.time.Instant
import java.util.UUID

/**
 * Primary-PostgreSQL implementation of [ProviderRegistry] (#1293 §A.3 for #1239).
 *
 * Bypasses `AuthCache` on every call so disablement, revocation, metadata expiry, and revision
 * bumps take effect immediately across all replicas. Fails closed on unknown, disabled, revoked,
 * expired, wrong-side, or unavailable state.
 */
class JdbcProviderRegistry(
    private val repository: AuthProviderRepository,
    private val clock: () -> Instant = Instant::now,
) : ProviderRegistry {
    override fun resolve(
        side: RegistrySide,
        providerId: UUID,
    ): ProviderResolution =
        try {
            resolveLive(side, providerId)
        } catch (_: DataAccessException) {
            ProviderResolution.Unavailable("primary_unavailable")
        }

    private fun resolveLive(
        side: RegistrySide,
        providerId: UUID,
    ): ProviderResolution {
        // R5-D8: the provider row, the version row it names and the registry state come from one statement.
        val snapshot =
            repository.findProviderSnapshot(providerId)
                ?: return ProviderResolution.Denied(BusinessError.CONCEALED, "provider_not_found")
        val row = snapshot.provider
        val now = clock()
        val refusal = refusalReason(row, side, now)
        if (refusal != null) return ProviderResolution.Denied(BusinessError.DENIED, refusal)
        if (!snapshot.versionPresent) return ProviderResolution.Unavailable("provider_version_missing")
        val channels =
            if (side == RegistrySide.SYSTEM) {
                setOf(WriteChannel.SCREEN)
            } else {
                setOf(WriteChannel.SCREEN, WriteChannel.REST)
            }
        return ProviderResolution.Resolved(
            ResolvedProvider(
                providerId = row.id,
                registrationId = row.registrationId,
                side = side,
                protocol = ProviderProtocol.fromWire(row.protocol),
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
                callbackUri = row.callbackUri,
                approvedRedirects = row.approvedRedirects.toSet(),
                approvedOrigins = row.approvedOrigins.toSet(),
                clientId = row.clientId,
                credentialRef = row.credentialRef,
                credentialVersion = row.credentialVersion,
                ownerId = row.ownerId,
                metadataDigest = snapshot.metadataDigest,
                jwksDigest = snapshot.jwksDigest,
                metadataExpiresAt = row.metadataExpiresAt,
                allowedChannels = channels,
                revisions =
                    RegistryRevisionVector(
                        registryRevision = snapshot.registryRevision,
                        providerRevision = row.revision,
                        providerVersion = row.currentVersion,
                    ),
                fenceTargets = fenceTargetsOf(side, row.id),
                evaluatedAt = now,
            ),
        )
    }

    private fun refusalReason(
        row: AuthProviderRow,
        side: RegistrySide,
        now: Instant,
    ): String? =
        when {
            row.state == AuthProviderRow.STATE_REVOKED || row.revokedAt != null -> "provider_revoked"
            row.state != AuthProviderRow.STATE_ACTIVE -> "provider_disabled"
            row.isMetadataExpired(now) -> "provider_metadata_expired"
            side == RegistrySide.SYSTEM && !row.systemEnabled -> "provider_system_disabled"
            side == RegistrySide.BUSINESS && row.protocol != AuthProviderRow.PROTOCOL_OIDC -> "provider_business_requires_oidc"
            side == RegistrySide.BUSINESS && row.issuerUri.isNullOrBlank() -> "provider_issuer_missing"
            else -> null
        }

    companion object {
        const val SYSTEM_NAMESPACE = "system"
        const val BUSINESS_NAMESPACE = "business"
        const val SHARED_NAMESPACE = "shared"

        /**
         * The fences a use of [providerId] depends on (#1293 round 2, R2-D4): the `shared` upstream fence on both sides,
         * which provider trust closes, and on the System side also the `system` upstream fence, which System policy closes.
         */
        fun fenceTargetsOf(
            side: RegistrySide,
            providerId: UUID,
        ): Set<FenceTarget> {
            val shared = WriteFenceTargets.upstreamAuthority(SHARED_NAMESPACE, providerId.toString())
            return if (side == RegistrySide.SYSTEM) {
                setOf(shared, WriteFenceTargets.upstreamAuthority(SYSTEM_NAMESPACE, providerId.toString()))
            } else {
                setOf(shared)
            }
        }
    }
}
