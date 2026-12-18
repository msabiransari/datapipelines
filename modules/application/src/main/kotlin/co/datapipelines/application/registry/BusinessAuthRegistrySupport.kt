package co.datapipelines.application.registry

import co.datapipelines.application.admission.FenceReactivationOutcome
import co.datapipelines.application.business.BusinessReductions
import co.datapipelines.application.transition.RegistryFenceCloseOutcome
import co.datapipelines.application.transition.RegistryFenceCloseRequest
import co.datapipelines.application.transition.RegistryFenceCoordinator
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.ProviderMetadataException
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.ServiceKeySource
import co.datapipelines.authorization.WriteScopeKind
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.dao.DataAccessException
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.net.URI
import java.security.MessageDigest
import java.util.UUID

/**
 * Shared transaction, idempotency, audit, fence coordination, and input validation helpers
 * for [BusinessAuthRegistryService] and [BusinessAuthRegistryAdmissionOps].
 */
@Suppress("LongParameterList", "TooManyFunctions")
internal class BusinessAuthRegistrySupport(
    val installationRepo: BusinessInstallationRepository,
    val registryRepo: BusinessProviderRegistryRepository,
    val metadataHttpClient: ProviderMetadataHttpClient,
    val objectMapper: ObjectMapper,
    transactionManager: PlatformTransactionManager,
    val fenceCoordinator: RegistryFenceCoordinator?,
) {
    private val tx = TransactionTemplate(transactionManager)

    fun validateClientProfile(
        code: String,
        displayName: String,
        kind: BusinessClientKind,
        browserOrigin: String?,
        redirects: List<String>,
        audiences: List<String>,
    ): RegistryCommandOutcome.Rejected? =
        when {
            code.isBlank() || displayName.isBlank() -> invalid("missing_required_field", "code and display_name are required")
            audiences.isEmpty() -> invalid("audience_required", "At least one approved audience is required")
            kind == BusinessClientKind.BROWSER -> validateBrowserProfile(browserOrigin, redirects)
            kind == BusinessClientKind.NATIVE -> validateNativeProfile(browserOrigin, redirects)
            else -> validateConfidentialProfile(browserOrigin, redirects)
        }

    private fun validateBrowserProfile(
        browserOrigin: String?,
        redirects: List<String>,
    ): RegistryCommandOutcome.Rejected? {
        if (browserOrigin.isNullOrBlank()) return invalid("browser_origin_required", "Browser clients require browser_origin")
        val canonicalOrigin =
            try {
                metadataHttpClient.canonicalizeOrigin(browserOrigin)
            } catch (e: ProviderMetadataException) {
                return invalid(e.reasonCode, e.message ?: "Invalid browser_origin")
            }
        return when {
            redirects.isEmpty() -> {
                invalid("redirect_required", "Browser clients require at least one exact redirect URI")
            }

            redirects.any { !matchesOrigin(it, canonicalOrigin) } -> {
                invalid("redirect_origin_mismatch", "Browser redirect URIs must match browser_origin")
            }

            else -> {
                null
            }
        }
    }

    private fun validateNativeProfile(
        browserOrigin: String?,
        redirects: List<String>,
    ): RegistryCommandOutcome.Rejected? =
        when {
            !browserOrigin.isNullOrBlank() -> {
                invalid("browser_origin_forbidden", "Native clients must not set browser_origin")
            }

            redirects.isEmpty() -> {
                invalid("redirect_required", "Native clients require at least one exact redirect URI")
            }

            redirects.any { !isValidNativeRedirect(it) } -> {
                invalid("invalid_native_redirect", "Native redirects must be exact URIs without wildcards/fragments")
            }

            else -> {
                null
            }
        }

    private fun validateConfidentialProfile(
        browserOrigin: String?,
        redirects: List<String>,
    ): RegistryCommandOutcome.Rejected? =
        when {
            !browserOrigin.isNullOrBlank() -> invalid("browser_origin_forbidden", "Confidential clients have no browser_origin")
            redirects.isNotEmpty() -> invalid("redirects_forbidden", "Confidential clients cannot register redirects")
            else -> null
        }

    fun validateServiceKeyPin(pin: ServiceKeyPinCmd): RegistryCommandOutcome.Rejected? {
        val source = runCatching { ServiceKeySource.fromWire(pin.keySource) }.getOrNull()
        return when {
            pin.kid.isBlank() -> invalid("invalid_kid", "kid is required")
            !pin.validUntil.isAfter(pin.validFrom) -> invalid("invalid_validity_window", "valid_until must be after valid_from")
            source == null -> invalid("invalid_key_source", "key_source must be public_jwk or managed_jwks")
            source == ServiceKeySource.PUBLIC_JWK -> validatePublicJwkPin(pin)
            else -> validateManagedJwksPin(pin)
        }
    }

    private fun validatePublicJwkPin(pin: ServiceKeyPinCmd): RegistryCommandOutcome.Rejected? {
        if (pin.publicKeyJwkJson.isNullOrBlank() || pin.managedJwksUri != null) {
            return invalid("invalid_jwk_pin", "public_jwk requires public_key_jwk_json and no managed_jwks_uri")
        }
        val node = runCatching { objectMapper.readTree(pin.publicKeyJwkJson) }.getOrNull()
        return if (!isPublicAsymmetricJwk(node)) {
            invalid("private_or_symmetric_key_forbidden", "Only asymmetric public JWK material is permitted")
        } else {
            null
        }
    }

    private fun isPublicAsymmetricJwk(node: JsonNode?): Boolean {
        val isJsonObject = node != null && node.isObject
        val hasSecretMaterial = node != null && (node.has("k") || node.has("d") || node.path("kty").asText() == "oct")
        return isJsonObject && !hasSecretMaterial
    }

    private fun validateManagedJwksPin(pin: ServiceKeyPinCmd): RegistryCommandOutcome.Rejected? {
        if (pin.managedJwksUri.isNullOrBlank() || pin.publicKeyJwkJson != null) {
            return invalid("invalid_jwks_pin", "managed_jwks requires managed_jwks_uri and no public_key_jwk_json")
        }
        return try {
            val origins = pin.approvedOrigins.ifEmpty { listOf(metadataHttpClient.extractOrigin(pin.managedJwksUri)) }.toSet()
            metadataHttpClient.fetchManagedJwksDigest(pin.managedJwksUri, origins)
            null
        } catch (e: ProviderMetadataException) {
            invalid(e.reasonCode, e.message ?: "Invalid managed_jwks_uri")
        }
    }

    private fun matchesOrigin(
        rawUri: String,
        expectedOrigin: String,
    ): Boolean {
        if (rawUri.contains('*') || rawUri.contains('#')) return false
        return runCatching { metadataHttpClient.extractOrigin(rawUri) == expectedOrigin }.getOrDefault(false)
    }

    private fun isValidNativeRedirect(rawUri: String): Boolean {
        if (rawUri.isBlank() || rawUri.contains('*') || rawUri.contains('#')) return false
        val uri = runCatching { URI(rawUri) }.getOrNull() ?: return false
        return !uri.scheme.isNullOrBlank() && uri.rawUserInfo == null
    }

    fun clientProfileOf(client: BusinessClientRow): ClientProfileView =
        ClientProfileView(
            client = client,
            redirects = registryRepo.listActiveClientRedirects(client.id).map { it.exactUri },
            audiences = registryRepo.listActiveClientAudiences(client.id).map { it.audience },
        )

    fun lockEnabledInstallation() = installationRepo.lockInstallationForUpdate().takeIf { it.serviceState == "ENABLED" }

    fun closeBusinessFences(
        caller: BusinessBrowserPrincipal,
        targetRef: String,
        expectedRevision: Long,
        authorityKind: AuthorityKind,
        authorityId: String,
        targets: Set<FenceTarget>,
    ): RegistryFenceCloseOutcome? {
        val coordinator = fenceCoordinator ?: return null
        return coordinator.closeFencesInCurrentTransaction(
            RegistryFenceCloseRequest(
                callerId = caller.subjectPrincipalId.toString(),
                clientId = caller.clientId.toString(),
                subjectId = caller.subjectPrincipalId.toString(),
                namespace = NS,
                scope = WriteScopeKind.BUSINESS,
                targetRef = targetRef,
                expectedRevision = expectedRevision,
                authorityNamespace = NS,
                authorityKind = authorityKind,
                authorityId = authorityId,
                fenceTargets = targets,
            ),
        )
    }

    fun reactivateFences(targets: Set<FenceTarget>): RegistryCommandOutcome.Rejected? {
        val coordinator = fenceCoordinator ?: return null
        return when (val outcome = coordinator.reactivateSettledFencesInCurrentTransaction(targets)) {
            is FenceReactivationOutcome.Reactivated -> null
            is FenceReactivationOutcome.PendingSettlement -> conflict("settlement_pending", outcome.reason)
            is FenceReactivationOutcome.Unavailable -> unavailable("primary_unavailable")
        }
    }

    fun <T> outcomeOf(
        value: T,
        pendingTransitionId: UUID?,
    ): RegistryCommandOutcome<T> =
        if (pendingTransitionId != null) {
            RegistryCommandOutcome.PendingSettlement(value, pendingTransitionId)
        } else {
            RegistryCommandOutcome.Applied(value)
        }

    fun <T> replayCheck(
        idempotencyKey: String?,
        requestDigest: String,
        loader: (UUID) -> T?,
    ): RegistryCommandOutcome<T>? {
        val key = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
        val receipt = key?.let { installationRepo.findCommandReceipt(receiptKey(it)) } ?: return null
        if (receipt.requestDigest != requestDigest) {
            return conflict("idempotency_digest_mismatch", "Idempotency key already used with different input")
        }
        val loaded = receipt.resultRef?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let(loader)
        return if (loaded != null) RegistryCommandOutcome.Applied(loaded, replayed = true) else notFound("replay_target_not_found")
    }

    @Suppress("LongParameterList")
    fun recordReceiptAndAudit(
        caller: BusinessBrowserPrincipal,
        idempotencyKey: String?,
        action: String,
        requestDigest: String,
        targetId: UUID,
        resultRevision: Long,
        beforeRevision: Long,
        afterRevision: Long,
        pendingTransitionId: UUID? = null,
    ) {
        val key = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
        if (key != null) {
            installationRepo.insertCommandReceipt(
                id = UUID.randomUUID(),
                commandIdentityKey = receiptKey(key),
                callerPrincipalId = caller.subjectPrincipalId,
                clientId = caller.clientId,
                actorPrincipalId = null,
                scope = caller.scopeKind,
                tenantId = caller.tenantId,
                commandKind = action,
                requestDigest = requestDigest,
                state = if (pendingTransitionId != null) "PENDING" else "APPLIED",
                transitionId = pendingTransitionId,
                resultRef = targetId.toString(),
                resultRevision = resultRevision,
                correlationId = caller.correlationId,
            )
        }
        installationRepo.appendAuditEvent(
            correlationId = caller.correlationId,
            action = action,
            scope = caller.scopeKind,
            outcome = "ALLOWED",
            reasonCode = if (pendingTransitionId != null) "pending_settlement" else action,
            callerId = caller.subjectPrincipalId.toString(),
            subjectPrincipalId = null,
            actorPrincipalId = null,
            tenantId = caller.tenantId,
            beforeRevision = beforeRevision,
            afterRevision = afterRevision,
            detailsJson = objectMapper.writeValueAsString(mapOf("target_id" to targetId.toString(), "revision" to resultRevision)),
        )
    }

    fun <T> readListGuarded(block: () -> List<T>): RegistryCommandOutcome<List<T>> =
        try {
            RegistryCommandOutcome.Applied(block())
        } catch (_: DataAccessException) {
            unavailable("primary_unavailable")
        }

    fun <T> readGuarded(block: () -> T?): RegistryCommandOutcome<T>? =
        try {
            block()?.let { RegistryCommandOutcome.Applied(it) }
        } catch (_: DataAccessException) {
            unavailable("primary_unavailable")
        }

    fun <T> writeGuarded(block: () -> RegistryCommandOutcome<T>): RegistryCommandOutcome<T> =
        try {
            tx.execute { block() }!!
        } catch (_: DuplicateKeyException) {
            conflict("duplicate_entry", "A conflicting registry entry already exists")
        } catch (_: DataAccessException) {
            unavailable("primary_unavailable")
        }

    fun receiptKey(idempotencyKey: String): String = digest("business.registry.cmd", idempotencyKey)

    fun digest(vararg parts: Any?): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(objectMapper.writeValueAsBytes(parts.toList()))
            .joinToString("") { "%02x".format(it) }

    fun coversTargetScope(
        caller: BusinessBrowserPrincipal,
        targetKind: BusinessScopeKind,
        targetTenantId: UUID?,
    ): Boolean =
        when (targetKind) {
            BusinessScopeKind.BUSINESS -> {
                caller.scopeKind == "business"
            }

            BusinessScopeKind.TENANT -> {
                caller.scopeKind == "business" || (caller.scopeKind == "tenant" && caller.tenantId == targetTenantId)
            }
        }

    fun invalid(
        reason: String,
        message: String,
    ) = RegistryCommandOutcome.Rejected(HTTP_BAD_REQUEST, BusinessRequestAuthorizer.CODE_INVALID_INPUT, reason, message)

    fun forbidden(
        reason: String,
        message: String,
    ) = RegistryCommandOutcome.Rejected(HTTP_FORBIDDEN, BusinessRequestAuthorizer.CODE_NOT_ALLOWED, reason, message)

    fun notFound(reason: String) =
        RegistryCommandOutcome.Rejected(HTTP_NOT_FOUND, BusinessRequestAuthorizer.CODE_NOT_FOUND, reason, "Not found")

    fun conflict(
        reason: String,
        message: String,
    ) = RegistryCommandOutcome.Rejected(HTTP_CONFLICT, BusinessRequestAuthorizer.CODE_CONFLICT, reason, message)

    fun unavailable(reason: String) =
        RegistryCommandOutcome.Rejected(HTTP_UNAVAILABLE, BusinessRequestAuthorizer.CODE_UNAVAILABLE, reason, "Service unavailable")

    companion object {
        const val NS = BusinessReductions.BUSINESS_NAMESPACE
        const val ACTIVE = "ACTIVE"
        const val DISABLED = "DISABLED"
        const val REVOKED = "REVOKED"
        const val MAX_PAGE = 200
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_CONFLICT = 409
        private const val HTTP_UNAVAILABLE = 503
    }
}
