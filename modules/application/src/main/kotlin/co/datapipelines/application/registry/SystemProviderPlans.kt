package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderNamespaceResolver
import co.datapipelines.auth.AuthProviderNamespaceRow
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.PinnedOidcMetadata
import co.datapipelines.auth.PinnedProviderMetadata
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.ProviderNamespaceAdapter
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.WriteFenceTargets
import java.time.Instant
import java.util.UUID

/** OIDC metadata fetched before the command's transaction, for the revision it read. */
internal sealed interface MetadataRefresh {
    data object None : MetadataRefresh

    data class Fetched(
        val pinned: PinnedOidcMetadata,
        val fetchedAtRevision: Long,
    ) : MetadataRefresh

    data class Failed(
        val reason: String,
    ) : MetadataRefresh
}

/** Compare the effective validated provider values that pin application entry trust. */
internal fun replacesEntryTrust(
    current: AuthProviderRow,
    candidate: AuthProviderRow,
): Boolean =
    current.clientId != candidate.clientId ||
        current.issuerUri != candidate.issuerUri ||
        current.authorizationUri != candidate.authorizationUri ||
        current.tokenUri != candidate.tokenUri ||
        current.jwksUri != candidate.jwksUri ||
        current.userInfoUri != candidate.userInfoUri

/**
 * What each System provider command decides from the provider row (#1293 round 2, R2-D4, R2-D6). Ending trust closes
 * `(shared, UPSTREAM, provider)`; turning off System use closes `(system, UPSTREAM, provider)`; restoring either reopens
 * the same fence, only once its closing transition settled. REVOKED never returns.
 */
@Suppress("LongParameterList")
internal class SystemProviderPlans(
    private val repository: AuthProviderRepository,
    private val userRepository: UserRepository,
    private val authProperties: AuthProperties,
    private val metadataHttpClient: ProviderMetadataHttpClient,
    private val secretSealer: SecretSealer,
    private val preparer: SystemAuthProviderPreparer,
    private val clock: () -> Instant,
    private val namespaceAdapter: ProviderNamespaceAdapter,
    private val entries: SystemEntryPlans?,
) {
    fun createInputRefusal(cmd: ProviderCreateCommand): RegistryCommandOutcome.Rejected? =
        when {
            !REGISTRATION_ID_REGEX.matches(cmd.registrationId.trim()) -> {
                SystemRegistryErrors.invalid("invalid_registration_id", "registration_id must match ^[a-z0-9][a-z0-9._-]{0,63}$")
            }

            cmd.registrationId.trim() in UserService.RESERVED_PROVIDER_NAMES -> {
                reservedRegistrationId()
            }

            cmd.displayName.isBlank() || cmd.clientId.isBlank() -> {
                SystemRegistryErrors.invalid("missing_required_field", "display_name and client_id are required")
            }

            cmd.protocol !in setOf(AuthProviderRow.PROTOCOL_OIDC, AuthProviderRow.PROTOCOL_OAUTH2) -> {
                SystemRegistryErrors.invalid("invalid_protocol", "protocol must be oidc or oauth2")
            }

            else -> {
                null
            }
        }

    fun updateInputRefusal(cmd: ProviderUpdateCommand): RegistryCommandOutcome.Rejected? =
        when {
            cmd.expectedRevision < 1L -> {
                SystemRegistryErrors.invalid("invalid_revision", "expected_revision must be positive")
            }

            cmd.state != null && cmd.state !in setOf(AuthProviderRow.STATE_ACTIVE, AuthProviderRow.STATE_DISABLED) -> {
                SystemRegistryErrors.invalid("invalid_state", "state must be ACTIVE or DISABLED; use DELETE to revoke")
            }

            else -> {
                null
            }
        }

    fun create(
        prepared: PreparedCreate,
        locked: Boolean,
    ): RegistryPlan<ProviderView> {
        val row = prepared.row
        val issuer = row.issuerUri
        return when {
            !locked -> RegistryPlan.Write(closure = null) { error("A create is applied only under the locks") }
            repository.findProviderByRegistrationId(row.registrationId) != null -> refuseConflict("registration_id_taken")
            issuer != null && repository.findProviderByIssuerUri(issuer) != null -> refuseConflict("issuer_uri_taken")
            else -> RegistryPlan.Write(closure = null) { insert(prepared) }
        }
    }

    private fun insert(prepared: PreparedCreate): RegistryWrite<ProviderView> {
        val now = clock()
        val inserted = repository.insertProvider(prepared.row)
        repository.insertProviderVersion(
            providerId = inserted.id,
            revision = inserted.revision,
            metadataDigest = prepared.metadataDigest,
            metadataMap = prepared.metadataMap,
            jwksDigest = prepared.jwksDigest,
            validatedAt = now,
            expiresAt = inserted.metadataExpiresAt,
        )
        val resolution =
            AuthProviderNamespaceResolver.resolveNamespace(
                current = null,
                proposedTrust = inserted,
                adapterEvidence =
                    namespaceAdapter.evidenceFor(
                        inserted,
                        PinnedProviderMetadata(inserted.currentVersion, prepared.metadataDigest, prepared.metadataMap["issuer"] as String?),
                    ),
            )
        repository.upsertProviderNamespace(AuthProviderNamespaceResolver.toNamespaceRow(inserted, resolution, now))
        return written(inserted, BusinessReductionTarget.PROVIDER)
    }

    @Suppress("ReturnCount") // one guarded refusal per rule; a merged expression would hide which rule fired
    fun update(
        providerId: UUID,
        cmd: ProviderUpdateCommand,
        refresh: MetadataRefresh,
        locked: Boolean,
    ): RegistryPlan<ProviderView> {
        val current = find(providerId, locked) ?: return RegistryPlan.Refuse(SystemRegistryErrors.notFound(PROVIDER_NOT_FOUND))
        updateRefusal(current, cmd, refresh)?.let { return RegistryPlan.Refuse(it) }
        val candidate = changed(current, cmd, refresh)
        val replacingTrust = replacesEntryTrust(current, candidate)
        if (locked && replacingTrust) replacementRefusal(providerId)?.let { return RegistryPlan.Refuse(it) }
        val updated = advanceEntryTrust(current, candidate, replacingTrust)
        if (updated == current) return RegistryPlan.Unchanged(preparer.toView(current))
        val namespace =
            when (val plan = namespacePlan(current, updated, refresh)) {
                is NamespacePlan.Refused -> return refuseConflict(plan.reasonCode)
                is NamespacePlan.Mapped -> plan.row
            }
        val closure = closureOf(current, updated)
        val reopen = reopenOf(current, updated)
        return when {
            closure != null && reopen.isNotEmpty() -> refuseConflict(ONE_AUTHORITY_PER_COMMAND)
            removesSystemLogin(current, updated) && wouldStrandLastSystemAdmin(current.id) -> refuseConflict(LAST_SYSTEM_METHOD)
            else -> RegistryPlan.Write(closure, reopen) { persist(updated, refresh, namespace, closure) }
        }
    }

    private fun replacementRefusal(providerId: UUID): RegistryCommandOutcome.Rejected? =
        when {
            entries == null -> {
                SystemRegistryErrors.unavailable(SystemAuthProviderService.ENTRY_STORE_UNAVAILABLE)
            }

            !entries.allWithdrawalsSettled(providerId) -> {
                SystemRegistryErrors.conflict(
                    "entry_approvals_must_be_withdrawn",
                    "Withdraw the provider's entry approvals and wait for settlement before replacing its trust",
                )
            }

            else -> {
                null
            }
        }

    private sealed interface NamespacePlan {
        data class Mapped(
            val row: AuthProviderNamespaceRow,
        ) : NamespacePlan

        data class Refused(
            val reasonCode: String,
        ) : NamespacePlan
    }

    /**
     * The identity namespace the next revision carries (#1337 A.1). A change of trust that would dispute or split
     * credentials already reserved is refused. An edit that leaves the trust pins alone never splits them, so it keeps
     * the stored mapping: an administrator can always rename, rotate a secret for or switch off a provider.
     */
    private fun namespacePlan(
        current: AuthProviderRow,
        updated: AuthProviderRow,
        refresh: MetadataRefresh,
    ): NamespacePlan {
        val stored = repository.findProviderNamespace(current.id, current.revision)
        val reserved = repository.findReservedNamespaces(current.id, stored)
        val proposed = updated.copy(revision = current.revision + 1L)
        val resolution =
            AuthProviderNamespaceResolver.resolveNamespace(
                // With nothing reserved there is no subject space to preserve, so nothing to compare against.
                current = current.takeIf { reserved.isNotEmpty() },
                proposedTrust = proposed,
                adapterEvidence = namespaceAdapter.evidenceFor(proposed, pinnedOf(current, proposed, refresh)),
            )
        val conflict = AuthProviderNamespaceResolver.checkRevisionCompatibility(stored, resolution, reserved)
        val trustUnchanged = refresh !is MetadataRefresh.Fetched && updated.clientId == current.clientId
        return when {
            conflict == null -> NamespacePlan.Mapped(AuthProviderNamespaceResolver.toNamespaceRow(proposed, resolution, clock()))
            trustUnchanged && stored != null -> NamespacePlan.Mapped(stored)
            else -> NamespacePlan.Refused(conflict)
        }
    }

    /** The metadata pin the next revision carries: the refreshed metadata, or the version row the provider names now. */
    private fun pinnedOf(
        current: AuthProviderRow,
        proposed: AuthProviderRow,
        refresh: MetadataRefresh,
    ): PinnedProviderMetadata? =
        if (refresh is MetadataRefresh.Fetched) {
            PinnedProviderMetadata(proposed.currentVersion, refresh.pinned.metadataDigest, refresh.pinned.issuerUri)
        } else {
            repository.findPinnedMetadata(current.id, current.currentVersion)
        }

    private fun updateRefusal(
        current: AuthProviderRow,
        cmd: ProviderUpdateCommand,
        refresh: MetadataRefresh,
    ): RegistryCommandOutcome.Rejected? =
        when {
            // #1337 r17 X3 rule 1: a provider already registered under a reserved name is frozen, before any other answer.
            current.registrationId in UserService.RESERVED_PROVIDER_NAMES -> {
                reservedRegistrationId()
            }

            current.isRevoked -> {
                SystemRegistryErrors.conflict("provider_revoked_is_terminal", "A revoked provider cannot be changed")
            }

            current.revision != cmd.expectedRevision -> {
                SystemRegistryErrors.conflict(REVISION_MISMATCH, REVISION_MISMATCH)
            }

            refresh is MetadataRefresh.Failed -> {
                SystemRegistryErrors.conflict(refresh.reason, "Metadata refresh failed; the pin is kept")
            }

            refresh is MetadataRefresh.Fetched && refresh.fetchedAtRevision != current.revision -> {
                SystemRegistryErrors.conflict("metadata_refresh_stale", "The provider changed while its metadata was fetched")
            }

            else -> {
                null
            }
        }

    private fun changed(
        current: AuthProviderRow,
        cmd: ProviderUpdateCommand,
        refresh: MetadataRefresh,
    ): AuthProviderRow {
        val origins = cmd.approvedOrigins?.map(metadataHttpClient::canonicalizeOrigin)?.sorted() ?: current.approvedOrigins
        var updated =
            current.copy(
                displayName = cmd.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: current.displayName,
                state = cmd.state ?: current.state,
                systemEnabled = cmd.systemEnabled ?: current.systemEnabled,
                scopes = cmd.scopes ?: current.scopes,
                pictureHosts = cmd.pictureHosts ?: current.pictureHosts,
                approvedOrigins = origins,
                clientId = cmd.clientId?.trim()?.takeIf { it.isNotEmpty() } ?: current.clientId,
                trustEmailWithoutVerifiedClaim = cmd.trustEmailWithoutVerifiedClaim ?: current.trustEmailWithoutVerifiedClaim,
            )
        val secret = cmd.clientSecret
        if (!secret.isNullOrEmpty()) {
            val next = current.credentialVersion + 1
            updated =
                updated.copy(
                    clientSecretSealed = secretSealer.seal(secret, current.id.toString()),
                    encryptionKeyVersion = secretSealer.currentKeyVersion(),
                    credentialVersion = next,
                    credentialRef = "sealed:provider:${current.id}:v$next",
                )
        }
        if (refresh is MetadataRefresh.Fetched) {
            val pinned = refresh.pinned
            updated =
                updated.copy(
                    issuerUri = pinned.issuerUri,
                    authorizationUri = pinned.authorizationUri,
                    tokenUri = pinned.tokenUri,
                    jwksUri = pinned.jwksUri,
                    userInfoUri = pinned.userInfoUri,
                    metadataExpiresAt = pinned.expiresAt,
                    currentVersion = current.currentVersion + 1L,
                )
        }
        return updated
    }

    private fun advanceEntryTrust(
        current: AuthProviderRow,
        candidate: AuthProviderRow,
        replacingTrust: Boolean,
    ): AuthProviderRow {
        val disabled = current.isActive && !candidate.isActive
        val systemUseRemoved = current.systemEnabled && !candidate.systemEnabled
        return if (replacingTrust || disabled || systemUseRemoved) {
            candidate.copy(trustRevision = current.trustRevision + 1)
        } else {
            candidate
        }
    }

    private fun persist(
        updated: AuthProviderRow,
        refresh: MetadataRefresh,
        namespace: AuthProviderNamespaceRow,
        closure: RegistryClosure?,
    ): RegistryWrite<ProviderView> {
        val now = clock()
        val persisted = repository.updateProvider(updated)
        if (refresh is MetadataRefresh.Fetched) {
            val pinned = refresh.pinned
            // R5-D8: a version row is keyed by the version number the provider row names, so resolve reads exactly it.
            repository.insertProviderVersion(
                providerId = persisted.id,
                revision = persisted.currentVersion,
                metadataDigest = pinned.metadataDigest,
                metadataMap = metadataMap(pinned),
                jwksDigest = pinned.jwksDigest,
                validatedAt = now,
                expiresAt = persisted.metadataExpiresAt,
            )
        }
        repository.upsertProviderNamespace(namespace.copy(providerRevision = persisted.revision))
        val systemOnly = closure?.authority?.namespace == SYSTEM_NAMESPACE
        return written(persisted, if (systemOnly) BusinessReductionTarget.PROVIDER_SYSTEM else BusinessReductionTarget.PROVIDER)
    }

    fun revoke(
        providerId: UUID,
        cmd: ProviderRevokeCommand,
        locked: Boolean,
    ): RegistryPlan<ProviderView> {
        val current = find(providerId, locked) ?: return RegistryPlan.Refuse(SystemRegistryErrors.notFound(PROVIDER_NOT_FOUND))
        if (current.registrationId in UserService.RESERVED_PROVIDER_NAMES) return RegistryPlan.Refuse(reservedRegistrationId())
        val revoked =
            current.copy(
                state = AuthProviderRow.STATE_REVOKED,
                systemEnabled = false,
                revokedAt = clock(),
                trustRevision = current.trustRevision + 1,
            )
        return when {
            current.isRevoked -> {
                refuseConflict("provider_already_revoked")
            }

            current.revision != cmd.expectedRevision -> {
                refuseConflict(REVISION_MISMATCH)
            }

            removesSystemLogin(current, revoked) && wouldStrandLastSystemAdmin(current.id) -> {
                refuseConflict(LAST_SYSTEM_METHOD)
            }

            else -> {
                val closure = closureOf(current, revoked)
                RegistryPlan.Write(closure) {
                    val persisted = repository.updateProvider(revoked)
                    val currentNs = repository.findProviderNamespace(current.id, current.revision)
                    if (currentNs != null) {
                        repository.upsertProviderNamespace(
                            currentNs.copy(providerRevision = persisted.revision),
                        )
                    }
                    written(persisted, BusinessReductionTarget.PROVIDER)
                }
            }
        }
    }

    /** Ending trust covers both sides, so it is the one closure even when System use ends with it. */
    private fun closureOf(
        current: AuthProviderRow,
        next: AuthProviderRow,
    ): RegistryClosure? {
        val id = current.id.toString()
        return when {
            current.isActive && !next.isActive -> {
                RegistryClosure(
                    ClosureScope.Authority(SHARED_NAMESPACE, AuthorityKind.UPSTREAM, id),
                    ResolvedTargetScope.SharedUpstream(id),
                )
            }

            current.isActive && current.systemEnabled && !next.systemEnabled -> {
                RegistryClosure(ClosureScope.Authority(SYSTEM_NAMESPACE, AuthorityKind.UPSTREAM, id), ResolvedTargetScope.SystemInstance)
            }

            else -> {
                null
            }
        }
    }

    private fun reopenOf(
        current: AuthProviderRow,
        next: AuthProviderRow,
    ): Set<FenceTarget> {
        val id = current.id.toString()
        return buildSet {
            if (!current.isActive && next.isActive) add(WriteFenceTargets.upstreamAuthority(SHARED_NAMESPACE, id))
            if (next.isActive && !current.systemEnabled &&
                next.systemEnabled
            ) {
                add(WriteFenceTargets.upstreamAuthority(SYSTEM_NAMESPACE, id))
            }
        }
    }

    private fun removesSystemLogin(
        current: AuthProviderRow,
        next: AuthProviderRow,
    ): Boolean = current.isActive && current.systemEnabled && (!next.isActive || !next.systemEnabled)

    /** R5-D12: only the other providers usable now count as a remaining sign-in method. */
    private fun wouldStrandLastSystemAdmin(changing: UUID): Boolean {
        if (repository.countOtherUsableSystemProviders(changing, clock()) > 0L) return false
        return !(authProperties.local.enabled && userRepository.countActiveLocalAdmins() > 0L)
    }

    private fun find(
        providerId: UUID,
        locked: Boolean,
    ): AuthProviderRow? = if (locked) repository.findProviderByIdForUpdate(providerId) else repository.findProviderById(providerId)

    private fun written(
        row: AuthProviderRow,
        target: BusinessReductionTarget,
    ): RegistryWrite<ProviderView> {
        val state =
            if (target == BusinessReductionTarget.PROVIDER_SYSTEM) {
                if (row.systemEnabled) SYSTEM_ENABLED else SYSTEM_DISABLED
            } else {
                row.state
            }
        return RegistryWrite(preparer.toView(row), BusinessReductionPin(target, row.id, state, row.revision))
    }

    private fun refuseConflict(reason: String) = RegistryPlan.Refuse(SystemRegistryErrors.conflict(reason, reason))

    /**
     * #1337 r17 X3 rule 1: no provider is registered under a name the system writes itself, and one that already is (a
     * database written by a build before V78) is frozen: every command on it is refused before any write, never with a
     * database error. V78's trigger refuses the insert and the rename to every login as well.
     */
    private fun reservedRegistrationId() =
        SystemRegistryErrors.invalid("invalid_registration_id", "registration_id is reserved for logins the system writes itself")

    private fun metadataMap(pinned: PinnedOidcMetadata): Map<String, Any?> =
        mapOf(
            "issuer" to pinned.issuerUri,
            "discovery_uri" to pinned.discoveryUri,
            "authorization_endpoint" to pinned.authorizationUri,
            "token_endpoint" to pinned.tokenUri,
            "jwks_uri" to pinned.jwksUri,
            "userinfo_endpoint" to pinned.userInfoUri,
        )

    private val AuthProviderRow.isRevoked: Boolean get() = state == AuthProviderRow.STATE_REVOKED || revokedAt != null

    companion object {
        private val REGISTRATION_ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
        const val SHARED_NAMESPACE = "shared"
        const val SYSTEM_NAMESPACE = "system"
        const val PROVIDER_NOT_FOUND = "provider_not_found"
        const val REVISION_MISMATCH = "revision_mismatch"
        const val ONE_AUTHORITY_PER_COMMAND = "one_authority_per_command"
        const val LAST_SYSTEM_METHOD = "last_system_auth_method_required"
        private const val SYSTEM_ENABLED = "SYSTEM_ENABLED"
        private const val SYSTEM_DISABLED = "SYSTEM_DISABLED"
    }
}
