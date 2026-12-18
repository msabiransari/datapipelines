package co.datapipelines.application.registry

import co.datapipelines.application.business.BusinessReductions
import co.datapipelines.auth.ManagedJwks
import co.datapipelines.auth.ProviderMetadataException
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.ServiceKeySource
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI

/** Input validation and projections shared by the Business registry plans (#1293). */
internal class BusinessAuthRegistrySupport(
    val registryRepo: BusinessProviderRegistryRepository,
    val metadataHttpClient: ProviderMetadataHttpClient,
    val objectMapper: ObjectMapper,
    private val trustedOrigins: BusinessTrustedOrigins = BusinessTrustedOrigins(),
) {
    /** The outcome of checking a service key pin before its command runs (R5-D6). */
    sealed interface KeyPinCheck {
        data class Refused(
            val rejected: RegistryCommandOutcome.Rejected,
        ) : KeyPinCheck

        /** Accepted; a `managed_jwks` pin carries the SHA-256 hex of the key set it was checked against. */
        data class Accepted(
            val managedJwksDigest: String?,
        ) : KeyPinCheck
    }

    /**
     * [redirectsSubmitted] is false for an update that leaves the redirects as they are: an approved-origin list that later
     * shrinks does not refuse the client's other changes (R5-D7).
     */
    fun validateClientProfile(
        code: String,
        displayName: String,
        kind: BusinessClientKind,
        browserOrigin: String?,
        redirects: List<String>,
        audiences: List<String>,
        redirectsSubmitted: Boolean = true,
    ): RegistryCommandOutcome.Rejected? =
        when {
            code.isBlank() || displayName.isBlank() -> invalid("missing_required_field", "code and display_name are required")
            audiences.isEmpty() -> invalid("audience_required", "At least one approved audience is required")
            kind == BusinessClientKind.BROWSER -> validateBrowserProfile(browserOrigin, redirects)
            kind == BusinessClientKind.NATIVE -> validateNativeProfile(browserOrigin, redirects, redirectsSubmitted)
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
        redirectsSubmitted: Boolean,
    ): RegistryCommandOutcome.Rejected? =
        when {
            !browserOrigin.isNullOrBlank() -> {
                invalid("browser_origin_forbidden", "Native clients must not set browser_origin")
            }

            redirects.isEmpty() -> {
                invalid("redirect_required", "Native clients require at least one exact redirect URI")
            }

            redirects.any { !isValidNativeRedirect(it) } -> {
                invalid("invalid_native_redirect", "Native redirects must be exact https URIs with a host and no wildcard or fragment")
            }

            redirectsSubmitted && redirects.any { metadataHttpClient.extractOrigin(it) !in trustedOrigins.nativeRedirect } -> {
                invalid("native_redirect_not_approved", "Native redirect origins must be listed in native-redirect-origins")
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

    /** Prepare the key of a fresh command after authority and receipt checks, before taking any write locks. */
    fun prepareServiceKey(
        pin: ServiceKeyPinCmd?,
        storeDigest: (String?) -> Unit,
    ): (() -> RegistryCommandOutcome.Rejected?)? =
        pin?.let {
            {
                when (val check = checkServiceKeyPin(pin)) {
                    is KeyPinCheck.Refused -> {
                        check.rejected
                    }

                    is KeyPinCheck.Accepted -> {
                        storeDigest(check.managedJwksDigest)
                        null
                    }
                }
            }
        }

    private fun checkServiceKeyPin(pin: ServiceKeyPinCmd): KeyPinCheck {
        val source = runCatching { ServiceKeySource.fromWire(pin.keySource) }.getOrNull()
        val refusal =
            when {
                pin.kid.isBlank() -> invalid("invalid_kid", "kid is required")
                !pin.validUntil.isAfter(pin.validFrom) -> invalid("invalid_validity_window", "valid_until must be after valid_from")
                source == null -> invalid("invalid_key_source", "key_source must be public_jwk or managed_jwks")
                source == ServiceKeySource.PUBLIC_JWK -> validatePublicJwkPin(pin)
                else -> null
            }
        return when {
            refusal != null -> KeyPinCheck.Refused(refusal)
            source == ServiceKeySource.MANAGED_JWKS -> checkManagedJwksPin(pin)
            else -> KeyPinCheck.Accepted(managedJwksDigest = null)
        }
    }

    private fun validatePublicJwkPin(pin: ServiceKeyPinCmd): RegistryCommandOutcome.Rejected? {
        if (pin.publicKeyJwkJson.isNullOrBlank() || pin.managedJwksUri != null) {
            return invalid("invalid_jwk_pin", "public_jwk requires public_key_jwk_json and no managed_jwks_uri")
        }
        val node = runCatching { objectMapper.readTree(pin.publicKeyJwkJson) }.getOrNull()
        return PublicJwkRules.refusal(node, pin.kid.trim())?.let { invalid(it, PUBLIC_KEY_RULE) }
    }

    /** R5-D6: the URL's origin must be approved before anything is fetched; the set must hold a usable key under the kid. */
    private fun checkManagedJwksPin(pin: ServiceKeyPinCmd): KeyPinCheck {
        val uri = pin.managedJwksUri
        if (uri.isNullOrBlank() || pin.publicKeyJwkJson != null) {
            return KeyPinCheck.Refused(invalid("invalid_jwks_pin", "managed_jwks requires managed_jwks_uri and no public_key_jwk_json"))
        }
        return try {
            if (metadataHttpClient.extractOrigin(uri) !in trustedOrigins.managedJwks) {
                KeyPinCheck.Refused(invalid("managed_jwks_origin_not_approved", "The key set origin is not in managed-jwks-origins"))
            } else {
                keyOf(metadataHttpClient.fetchManagedJwks(uri, trustedOrigins.managedJwks), pin.kid.trim())
            }
        } catch (e: ProviderMetadataException) {
            KeyPinCheck.Refused(invalid(e.reasonCode, e.message ?: "Invalid managed_jwks_uri"))
        }
    }

    private fun keyOf(
        set: ManagedJwks,
        kid: String,
    ): KeyPinCheck {
        val key = set.keys.firstOrNull { it.path("kid").asText() == kid }
        return when {
            key == null -> KeyPinCheck.Refused(invalid("managed_jwks_kid_missing", "The key set holds no key with this kid"))
            PublicJwkRules.refusal(key, kid) != null -> KeyPinCheck.Refused(invalid(PublicJwkRules.INVALID_PUBLIC_KEY, PUBLIC_KEY_RULE))
            else -> KeyPinCheck.Accepted(set.digest)
        }
    }

    private fun matchesOrigin(
        rawUri: String,
        expectedOrigin: String,
    ): Boolean {
        if (rawUri.contains('*') || rawUri.contains('#')) return false
        return runCatching { metadataHttpClient.extractOrigin(rawUri) == expectedOrigin }.getOrDefault(false)
    }

    /** R5-D7: an exact `https` URI with a host, and no user info, fragment or wildcard. */
    private fun isValidNativeRedirect(rawUri: String): Boolean {
        if (rawUri.isBlank() || rawUri.contains('*') || rawUri.contains('#')) return false
        val uri = runCatching { URI(rawUri) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null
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
        private const val PUBLIC_KEY_RULE =
            "A pinned key must be an RSA (2048 bits or more) or EC (P-256, P-384, P-521) public verification key"
    }
}
