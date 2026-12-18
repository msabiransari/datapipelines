package co.datapipelines.application.registry

import co.datapipelines.application.business.BusinessReductions
import co.datapipelines.auth.ProviderMetadataException
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.ServiceKeySource
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI

/** Input validation and projections shared by the Business registry plans (#1293). */
internal class BusinessAuthRegistrySupport(
    val registryRepo: BusinessProviderRegistryRepository,
    val metadataHttpClient: ProviderMetadataHttpClient,
    val objectMapper: ObjectMapper,
) {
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

    fun invalid(
        reason: String,
        message: String,
    ) = BusinessRegistryErrors.invalid(reason, message)

    companion object {
        const val NS = BusinessReductions.BUSINESS_NAMESPACE
        const val ACTIVE = "ACTIVE"
        const val DISABLED = "DISABLED"
        const val REVOKED = "REVOKED"
        const val MAX_PAGE = 200
    }
}
