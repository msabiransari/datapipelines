package co.datapipelines.application.registry

import co.datapipelines.application.admission.FenceReactivationOutcome
import co.datapipelines.application.transition.RegistryFenceCloseOutcome
import co.datapipelines.application.transition.RegistryFenceCloseRequest
import co.datapipelines.application.transition.RegistryFenceCoordinator
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthProviderVersionRow
import co.datapipelines.auth.AuthRegistryStateRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LiveSessionAssurance
import co.datapipelines.auth.LiveSessionAuthorityOutcome
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.ProviderMetadataException
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.UserRepository
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.dao.DataAccessException
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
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

sealed interface RegistryCommandOutcome<out T> {
    data class Applied<T>(
        val value: T,
        val replayed: Boolean = false,
    ) : RegistryCommandOutcome<T>

    data class PendingSettlement<T>(
        val value: T,
        val transitionId: UUID,
    ) : RegistryCommandOutcome<T>

    data class Rejected(
        val status: Int,
        val code: String,
        val reason: String,
        val message: String,
    ) : RegistryCommandOutcome<Nothing>
}

/**
 * System-side administration service for the shared identity provider registry (#1293 A01b).
 *
 * Enforces live super-admin + current MFA session assurance on primary PostgreSQL, serializes
 * registry mutations under `public.auth_registry_state FOR UPDATE`, enforces last-viable-admin
 * protection, pins metadata via the non-redirecting allowlisted [ProviderMetadataHttpClient],
 * seals secrets via [SecretSealer] with provider-UUID AAD, and coordinates post-settlement
 * reactivation (#1325).
 */
@Suppress("LongParameterList", "TooManyFunctions")
class SystemAuthProviderService(
    private val repository: AuthProviderRepository,
    private val userRepository: UserRepository,
    private val mfaRepository: MfaRepository,
    private val authProperties: AuthProperties,
    private val metadataHttpClient: ProviderMetadataHttpClient,
    private val secretSealer: SecretSealer,
    private val objectMapper: ObjectMapper,
    transactionManager: PlatformTransactionManager,
    private val fenceCoordinator: RegistryFenceCoordinator? = null,
    private val clock: () -> Instant = Instant::now,
) {
    private val tx = TransactionTemplate(transactionManager)
    private val preparer = SystemAuthProviderPreparer(authProperties, metadataHttpClient, secretSealer, objectMapper, clock)

    fun listProviders(
        actor: AuthenticatedPrincipal,
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<ProviderListView> {
        val gate = verifyLiveSuperAdmin(actor)
        if (gate != null) return gate
        return try {
            val boundedLimit = limit.coerceIn(1, MAX_PAGE_SIZE)
            val boundedOffset = offset.coerceAtLeast(0)
            val state = repository.readRegistryState()
            val items = repository.listProviders(boundedLimit, boundedOffset).map(::toView)
            RegistryCommandOutcome.Applied(
                ProviderListView(
                    registryRevision = state.registryRevision,
                    initialized = state.initialized,
                    configDriftDetected = state.configDriftDetected,
                    configDriftSummary = state.configDriftSummary,
                    providers = items,
                ),
            )
        } catch (_: DataAccessException) {
            unavailable()
        }
    }

    fun getProvider(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
    ): RegistryCommandOutcome<ProviderDetailView> {
        val gate = verifyLiveSuperAdmin(actor)
        if (gate != null) return gate
        return try {
            val state = repository.readRegistryState()
            val row = repository.findProviderById(providerId) ?: return notFound("provider_not_found")
            val versions = repository.listProviderVersions(providerId)
            RegistryCommandOutcome.Applied(ProviderDetailView(state.registryRevision, toView(row), versions))
        } catch (_: DataAccessException) {
            unavailable()
        }
    }

    fun readStateSummary(): AuthRegistryStateRow = repository.readRegistryState()

    fun listEligibleProvidersForBusinessView(): List<BusinessVisibleProviderSummary> {
        val now = clock()
        return repository
            .listEligibleBusinessProviders()
            .filter { it.isEligibleForBusiness(now) }
            .map {
                BusinessVisibleProviderSummary(
                    id = it.id,
                    registrationId = it.registrationId,
                    displayName = it.displayName,
                    issuerUri = requireNotNull(it.issuerUri),
                    state = it.state,
                    revision = it.revision,
                )
            }
    }

    /** Active System-enabled providers' picture hosts for the avatar proxy allowlist (#1293). */
    fun activeSystemPictureHosts(): Set<String> =
        repository
            .listActiveSystemProviders()
            .flatMap { it.pictureHosts }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    fun createProvider(
        actor: AuthenticatedPrincipal,
        cmd: ProviderCreateCommand,
    ): RegistryCommandOutcome<ProviderView> {
        verifyLiveSuperAdmin(actor)?.let { return it }
        validateCreateInput(cmd)?.let { return it }
        val regId = cmd.registrationId.trim()
        val prepared =
            try {
                preparer.prepareNewProvider(actor, regId, cmd)
            } catch (e: ProviderMetadataException) {
                return invalid(e.reasonCode, e.message ?: e.reasonCode)
            }
        return executeCreateTransaction(actor, cmd, prepared)
    }

    private fun validateCreateInput(cmd: ProviderCreateCommand): RegistryCommandOutcome.Rejected? =
        when {
            !REGISTRATION_ID_REGEX.matches(cmd.registrationId.trim()) -> {
                invalid("invalid_registration_id", "registration_id must match ^[a-z0-9][a-z0-9._-]{0,63}$")
            }

            cmd.displayName.isBlank() || cmd.clientId.isBlank() -> {
                invalid("missing_required_field", "display_name and client_id are required")
            }

            cmd.protocol !in setOf(AuthProviderRow.PROTOCOL_OIDC, AuthProviderRow.PROTOCOL_OAUTH2) -> {
                invalid("invalid_protocol", "protocol must be oidc or oauth2")
            }

            else -> {
                null
            }
        }

    fun updateProvider(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        cmd: ProviderUpdateCommand,
    ): RegistryCommandOutcome<ProviderView> {
        val gate = verifyLiveSuperAdmin(actor)
        if (gate != null) return gate
        if (cmd.expectedRevision < 1L) return invalid("invalid_revision", "expected_revision must be positive")
        if (cmd.state != null && cmd.state !in setOf(AuthProviderRow.STATE_ACTIVE, AuthProviderRow.STATE_DISABLED)) {
            return invalid("invalid_state", "state must be ACTIVE or DISABLED; use DELETE to revoke")
        }
        return try {
            executeUpdateTransaction(actor, providerId, cmd)
        } catch (_: DataAccessException) {
            unavailable()
        }
    }

    fun revokeProvider(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        cmd: ProviderRevokeCommand,
    ): RegistryCommandOutcome<ProviderView> {
        val gate = verifyLiveSuperAdmin(actor)
        if (gate != null) return gate
        if (cmd.expectedRevision < 1L || cmd.reason.isBlank()) {
            return invalid("invalid_revoke_request", "expected_revision and reason are required")
        }
        return try {
            executeRevokeTransaction(actor, providerId, cmd)
        } catch (_: DataAccessException) {
            unavailable()
        }
    }

    private fun executeCreateTransaction(
        actor: AuthenticatedPrincipal,
        cmd: ProviderCreateCommand,
        prepared: PreparedCreate,
    ): RegistryCommandOutcome<ProviderView> =
        try {
            tx.execute {
                val state = repository.lockRegistryStateForUpdate()
                val cmdKey = cmd.idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
                if (cmdKey != null) {
                    val existingCmd = repository.findCommand(cmdKey)
                    if (existingCmd != null) {
                        return@execute replayExistingCommand(existingCmd, prepared.requestDigest)
                    }
                }
                if (repository.findProviderByRegistrationId(prepared.row.registrationId) != null) {
                    return@execute conflict("registration_id_taken", "A provider with that registration_id already exists")
                }
                val issuerUri = prepared.row.issuerUri
                if (issuerUri != null && repository.findProviderByIssuerUri(issuerUri) != null) {
                    return@execute conflict("issuer_uri_taken", "A provider with that issuer_uri already exists")
                }
                val inserted = repository.insertProvider(prepared.row)
                repository.insertProviderVersion(
                    providerId = inserted.id,
                    revision = inserted.revision,
                    metadataDigest = prepared.metadataDigest,
                    metadataMap = prepared.metadataMap,
                    jwksDigest = prepared.jwksDigest,
                    validatedAt = clock(),
                    expiresAt = inserted.metadataExpiresAt,
                )
                val newRev = repository.bumpRegistryRevision()
                if (cmdKey != null) {
                    repository.insertCommand(
                        commandIdentityKey = cmdKey,
                        actorUserId = actor.userId,
                        commandKind = "provider.create",
                        requestDigest = prepared.requestDigest,
                        state = "APPLIED",
                        transitionId = null,
                        resultRef = inserted.id.toString(),
                        resultRevision = inserted.revision,
                        correlationId = cmd.correlationId,
                    )
                }
                repository.appendAudit(
                    correlationId = cmd.correlationId,
                    actorUserId = actor.userId,
                    providerId = inserted.id,
                    action = "provider.create",
                    outcome = "ALLOWED",
                    reasonCode = "created",
                    beforeRevision = state.registryRevision,
                    afterRevision = newRev,
                    details = mapOf("registration_id" to inserted.registrationId, "protocol" to inserted.protocol),
                )
                RegistryCommandOutcome.Applied(toView(inserted))
            }!!
        } catch (_: DuplicateKeyException) {
            conflict("provider_duplicate", "Provider registration_id or issuer_uri already exists")
        } catch (_: DataAccessException) {
            unavailable()
        }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun executeUpdateTransaction(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        cmd: ProviderUpdateCommand,
    ): RegistryCommandOutcome<ProviderView> =
        tx.execute {
            if (cmd.state == AuthProviderRow.STATE_ACTIVE || cmd.state == AuthProviderRow.STATE_DISABLED) {
                fenceCoordinator?.lockFencesForUpdate(providerFenceTargets(providerId))
            }
            val state = repository.lockRegistryStateForUpdate()
            val reqDigest =
                requestDigest("update", providerId.toString(), cmd.expectedRevision, cmd.state, cmd.systemEnabled, cmd.refreshMetadata)
            val cmdKey = cmd.idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
            if (cmdKey != null) {
                val existingCmd = repository.findCommand(cmdKey)
                if (existingCmd != null) return@execute replayExistingCommand(existingCmd, reqDigest)
            }
            val current = repository.findProviderByIdForUpdate(providerId) ?: return@execute notFound("provider_not_found")
            if (current.state == AuthProviderRow.STATE_REVOKED || current.revokedAt != null) {
                return@execute conflict("provider_revoked_is_terminal", "A revoked provider cannot be modified or restored")
            }
            if (current.revision != cmd.expectedRevision) {
                return@execute conflict("revision_mismatch", "Expected revision ${cmd.expectedRevision} does not match ${current.revision}")
            }
            val targetState = cmd.state ?: current.state
            val targetSystemEnabled = cmd.systemEnabled ?: current.systemEnabled
            val removingSystemProvider =
                current.isActive && current.systemEnabled && (targetState != AuthProviderRow.STATE_ACTIVE || !targetSystemEnabled)
            if (removingSystemProvider && wouldStrandLastSystemAdmin()) {
                return@execute conflict(
                    "last_system_auth_method_required",
                    "Cannot disable the last active System authentication provider without an active local super admin",
                )
            }
            if (current.state == AuthProviderRow.STATE_DISABLED && targetState == AuthProviderRow.STATE_ACTIVE) {
                val reactivated = reactivateProviderFences(providerId)
                if (reactivated != null) return@execute reactivated
            }

            val origins =
                cmd.approvedOrigins?.map(metadataHttpClient::canonicalizeOrigin)?.sorted() ?: current.approvedOrigins
            var updated =
                current.copy(
                    displayName = cmd.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: current.displayName,
                    state = targetState,
                    systemEnabled = targetSystemEnabled,
                    scopes = cmd.scopes ?: current.scopes,
                    pictureHosts = cmd.pictureHosts ?: current.pictureHosts,
                    approvedOrigins = origins,
                    clientId = cmd.clientId?.trim()?.takeIf { it.isNotEmpty() } ?: current.clientId,
                    trustEmailWithoutVerifiedClaim = cmd.trustEmailWithoutVerifiedClaim ?: current.trustEmailWithoutVerifiedClaim,
                )
            if (!cmd.clientSecret.isNullOrEmpty()) {
                val nextCredVer = current.credentialVersion + 1
                updated =
                    updated.copy(
                        clientSecretSealed = secretSealer.seal(cmd.clientSecret, providerId.toString()),
                        encryptionKeyVersion = secretSealer.currentKeyVersion(),
                        credentialVersion = nextCredVer,
                        credentialRef = "sealed:provider:$providerId:v$nextCredVer",
                    )
            }
            var refreshedMeta: Pair<String, Map<String, Any?>>? = null
            var refreshedJwksDigest: String? = null
            if (cmd.refreshMetadata && current.protocol == AuthProviderRow.PROTOCOL_OIDC) {
                try {
                    val pinned =
                        metadataHttpClient.fetchOidcMetadata(
                            expectedIssuerUri = requireNotNull(updated.issuerUri),
                            discoveryUri = requireNotNull(updated.discoveryUri),
                            approvedOrigins = origins.toSet(),
                        )
                    updated =
                        updated.copy(
                            authorizationUri = pinned.authorizationUri,
                            tokenUri = pinned.tokenUri,
                            jwksUri = pinned.jwksUri,
                            userInfoUri = pinned.userInfoUri,
                            metadataExpiresAt = pinned.expiresAt,
                            currentVersion = current.currentVersion + 1L,
                        )
                    refreshedMeta =
                        pinned.metadataDigest to
                        mapOf(
                            "issuer" to pinned.issuerUri,
                            "discovery_uri" to pinned.discoveryUri,
                            "authorization_endpoint" to pinned.authorizationUri,
                            "token_endpoint" to pinned.tokenUri,
                            "jwks_uri" to pinned.jwksUri,
                            "userinfo_endpoint" to pinned.userInfoUri,
                        )
                    refreshedJwksDigest = pinned.jwksDigest
                } catch (e: ProviderMetadataException) {
                    repository.appendAudit(
                        correlationId = cmd.correlationId,
                        actorUserId = actor.userId,
                        providerId = providerId,
                        action = "provider.metadata_refresh",
                        outcome = "CONFLICT",
                        reasonCode = e.reasonCode,
                        beforeRevision = current.revision,
                        afterRevision = current.revision,
                        details = mapOf("preserved_prior_pin" to true),
                    )
                    return@execute conflict(e.reasonCode, "Metadata refresh failed; previous valid pin kept until expiry")
                }
            }
            val closingProvider = current.isActive && targetState == AuthProviderRow.STATE_DISABLED
            val closeOutcome =
                if (closingProvider) {
                    closeProviderFences(actor, providerId, current.revision)
                } else {
                    null
                }
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@execute conflict(closeOutcome.reason, "Could not close active provider authority fences")
            }
            val persisted = repository.updateProvider(updated)
            if (refreshedMeta != null) {
                repository.insertProviderVersion(
                    providerId = persisted.id,
                    revision = persisted.revision,
                    metadataDigest = refreshedMeta.first,
                    metadataMap = refreshedMeta.second,
                    jwksDigest = refreshedJwksDigest,
                    validatedAt = clock(),
                    expiresAt = persisted.metadataExpiresAt,
                )
            }
            val newRev = repository.bumpRegistryRevision()
            val pendingTransitionId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            if (cmdKey != null) {
                repository.insertCommand(
                    commandIdentityKey = cmdKey,
                    actorUserId = actor.userId,
                    commandKind = "provider.update",
                    requestDigest = reqDigest,
                    state = if (pendingTransitionId != null) "PENDING" else "APPLIED",
                    transitionId = pendingTransitionId,
                    resultRef = persisted.id.toString(),
                    resultRevision = persisted.revision,
                    correlationId = cmd.correlationId,
                )
            }
            repository.appendAudit(
                correlationId = cmd.correlationId,
                actorUserId = actor.userId,
                providerId = persisted.id,
                action = "provider.update",
                outcome = "ALLOWED",
                reasonCode = if (pendingTransitionId != null) "pending_settlement" else "updated",
                beforeRevision = state.registryRevision,
                afterRevision = newRev,
                details = mapOf("state" to persisted.state, "system_enabled" to persisted.systemEnabled, "revision" to persisted.revision),
            )
            if (pendingTransitionId != null) {
                RegistryCommandOutcome.PendingSettlement(toView(persisted), pendingTransitionId)
            } else {
                RegistryCommandOutcome.Applied(toView(persisted))
            }
        }!!

    private fun executeRevokeTransaction(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        cmd: ProviderRevokeCommand,
    ): RegistryCommandOutcome<ProviderView> =
        tx.execute {
            fenceCoordinator?.lockFencesForUpdate(providerFenceTargets(providerId))
            val state = repository.lockRegistryStateForUpdate()
            val reqDigest = requestDigest("revoke", providerId.toString(), cmd.expectedRevision, cmd.reason.trim())
            val cmdKey = cmd.idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
            cmdKey?.let(repository::findCommand)?.let { return@execute replayExistingCommand(it, reqDigest) }
            val current = repository.findProviderByIdForUpdate(providerId) ?: return@execute notFound("provider_not_found")
            validateRevokeTarget(current, cmd)?.let { return@execute it }
            val closeOutcome = closeProviderFences(actor, providerId, current.revision)
            if (closeOutcome is RegistryFenceCloseOutcome.Conflict) {
                return@execute conflict(closeOutcome.reason, "Could not close active provider authority fences")
            }
            val revoked =
                repository.updateProvider(
                    current.copy(state = AuthProviderRow.STATE_REVOKED, systemEnabled = false, revokedAt = clock()),
                )
            val newRev = repository.bumpRegistryRevision()
            val pendingTransitionId = (closeOutcome as? RegistryFenceCloseOutcome.PendingSettlement)?.transitionId
            recordRevokeCommandAndAudit(actor, cmd, cmdKey, reqDigest, revoked, state.registryRevision, newRev, pendingTransitionId)
            if (pendingTransitionId != null) {
                RegistryCommandOutcome.PendingSettlement(toView(revoked), pendingTransitionId)
            } else {
                RegistryCommandOutcome.Applied(toView(revoked))
            }
        }!!

    private fun validateRevokeTarget(
        current: AuthProviderRow,
        cmd: ProviderRevokeCommand,
    ): RegistryCommandOutcome.Rejected? =
        when {
            current.state == AuthProviderRow.STATE_REVOKED || current.revokedAt != null -> {
                conflict("provider_already_revoked", "Provider is already revoked")
            }

            current.revision != cmd.expectedRevision -> {
                conflict("revision_mismatch", "Expected revision ${cmd.expectedRevision} does not match ${current.revision}")
            }

            current.isActive && current.systemEnabled && wouldStrandLastSystemAdmin() -> {
                conflict(
                    "last_system_auth_method_required",
                    "Cannot revoke the last active System authentication provider without an active local super admin",
                )
            }

            else -> {
                null
            }
        }

    @Suppress("LongParameterList")
    private fun recordRevokeCommandAndAudit(
        actor: AuthenticatedPrincipal,
        cmd: ProviderRevokeCommand,
        cmdKey: String?,
        reqDigest: String,
        revoked: AuthProviderRow,
        beforeRevision: Long,
        afterRevision: Long,
        pendingTransitionId: UUID?,
    ) {
        if (cmdKey != null) {
            repository.insertCommand(
                commandIdentityKey = cmdKey,
                actorUserId = actor.userId,
                commandKind = "provider.revoke",
                requestDigest = reqDigest,
                state = if (pendingTransitionId != null) "PENDING" else "APPLIED",
                transitionId = pendingTransitionId,
                resultRef = revoked.id.toString(),
                resultRevision = revoked.revision,
                correlationId = cmd.correlationId,
            )
        }
        repository.appendAudit(
            correlationId = cmd.correlationId,
            actorUserId = actor.userId,
            providerId = revoked.id,
            action = "provider.revoke",
            outcome = "ALLOWED",
            reasonCode = if (pendingTransitionId != null) "pending_settlement" else "revoked",
            beforeRevision = beforeRevision,
            afterRevision = afterRevision,
            details = mapOf("reason" to cmd.reason.trim(), "revision" to revoked.revision),
        )
    }

    private fun replayExistingCommand(
        existing: co.datapipelines.auth.AuthRegistryCommandRow,
        requestDigest: String,
    ): RegistryCommandOutcome<ProviderView> {
        if (existing.requestDigest != requestDigest) {
            return conflict("idempotency_digest_mismatch", "Idempotency key already used for a different request")
        }
        val providerId = existing.resultRef?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val row = providerId?.let(repository::findProviderById) ?: return notFound("provider_not_found")
        return RegistryCommandOutcome.Applied(toView(row), replayed = true)
    }

    private fun providerFenceTargets(providerId: UUID) =
        setOf(
            WriteFenceTargets.upstreamAuthority(JdbcProviderRegistry.SYSTEM_NAMESPACE, providerId.toString()),
            WriteFenceTargets.upstreamAuthority(JdbcProviderRegistry.BUSINESS_NAMESPACE, providerId.toString()),
        )

    private fun closeProviderFences(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        expectedRevision: Long,
    ): RegistryFenceCloseOutcome? {
        val coordinator = fenceCoordinator ?: return null
        return coordinator.closeFencesInCurrentTransaction(
            RegistryFenceCloseRequest(
                callerId = actor.userId.toString(),
                clientId = "system-ui",
                subjectId = actor.userId.toString(),
                namespace = JdbcProviderRegistry.SYSTEM_NAMESPACE,
                scope = WriteScopeKind.SYSTEM,
                targetRef = "provider:$providerId",
                expectedRevision = expectedRevision,
                authorityNamespace = "shared",
                authorityKind = AuthorityKind.UPSTREAM,
                authorityId = providerId.toString(),
                fenceTargets = providerFenceTargets(providerId),
            ),
        )
    }

    private fun reactivateProviderFences(providerId: UUID): RegistryCommandOutcome.Rejected? {
        val coordinator = fenceCoordinator ?: return null
        return when (val outcome = coordinator.reactivateSettledFencesInCurrentTransaction(providerFenceTargets(providerId))) {
            is FenceReactivationOutcome.Reactivated -> null
            is FenceReactivationOutcome.PendingSettlement -> conflict("settlement_pending", outcome.reason)
            is FenceReactivationOutcome.Unavailable -> unavailable()
        }
    }

    private fun wouldStrandLastSystemAdmin(): Boolean {
        val remainingActive = repository.countActiveSystemProviders() - 1L
        if (remainingActive > 0L) return false
        return !(authProperties.local.enabled && userRepository.countActiveLocalAdmins() > 0L)
    }

    private fun verifyLiveSuperAdmin(actor: AuthenticatedPrincipal): RegistryCommandOutcome.Rejected? {
        if (actor.keyId != null || actor.keyKind != null || actor.keyRole != null) {
            return RegistryCommandOutcome.Rejected(HTTP_FORBIDDEN, "auth.role_required", "session_required", "Interactive session required")
        }
        val outcome =
            try {
                LiveSessionAssurance.check(mfaRepository, actor.userId, actor.mfaEpoch)
            } catch (_: DataAccessException) {
                return unavailable()
            }
        return when (outcome) {
            is LiveSessionAuthorityOutcome.Valid -> {
                if (!outcome.authority.isAdmin) {
                    RegistryCommandOutcome.Rejected(HTTP_FORBIDDEN, "auth.role_required", "super_admin_required", "Super admin required")
                } else {
                    null
                }
            }

            else -> {
                RegistryCommandOutcome.Rejected(HTTP_UNAUTHORIZED, "auth.mfa_required", "mfa_assurance_required", "Current MFA required")
            }
        }
    }

    private fun requestDigest(vararg parts: Any?): String = preparer.requestDigest(*parts)

    private fun toView(row: AuthProviderRow): ProviderView = preparer.toView(row)

    private fun invalid(
        reason: String,
        message: String,
    ) = RegistryCommandOutcome.Rejected(HTTP_BAD_REQUEST, "validation.invalid", reason, message)

    private fun notFound(reason: String) = RegistryCommandOutcome.Rejected(HTTP_NOT_FOUND, "resource.not_found", reason, "Not found")

    private fun conflict(
        reason: String,
        message: String,
    ) = RegistryCommandOutcome.Rejected(HTTP_CONFLICT, "resource.conflict", reason, message)

    private fun unavailable() =
        RegistryCommandOutcome.Rejected(HTTP_UNAVAILABLE, "auth.authorization_unavailable", "primary_unavailable", "Primary DB unavailable")

    companion object {
        private val REGISTRATION_ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
        private const val MAX_PAGE_SIZE = 200
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_CONFLICT = 409
        private const val HTTP_UNAVAILABLE = 503
    }
}

/** Restricted provider summary shown on the Business side of `/admin/auth/providers` (no System secrets/URLs). */
data class BusinessVisibleProviderSummary(
    val id: UUID,
    val registrationId: String,
    val displayName: String,
    val issuerUri: String,
    val state: String,
    val revision: Long,
)
