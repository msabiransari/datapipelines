package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

/** Validated OIDC discovery + JWKS metadata fetched over [ProviderMetadataHttpClient]. */
data class PinnedOidcMetadata(
    val issuerUri: String,
    val discoveryUri: String,
    val authorizationUri: String,
    val tokenUri: String,
    val jwksUri: String,
    val userInfoUri: String?,
    val metadataDigest: String,
    val jwksDigest: String,
    val refreshedAt: Instant,
    val expiresAt: Instant,
)

/** Typed failure thrown when a provider URL, origin allowlist, redirect, size cap, or metadata fetch fails. */
class ProviderMetadataException(
    val reasonCode: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Dedicated non-redirecting outbound HTTP client for OIDC provider metadata & JWKS pinning (#1293 §A.1).
 *
 * Security invariants:
 * - Never follows HTTP redirects ([HttpClient.Redirect.NEVER]); any 3xx response fails closed.
 * - Explicit connect and read timeout bounded by `datapipelines.auth.oidc.provider-read-timeout-seconds`.
 * - Explicit response byte cap enforced while streaming before JSON parsing.
 * - Strict origin allowlist checked BEFORE every outbound request.
 * - Requires `https` everywhere except `http` on loopback (`localhost`, `127.0.0.1`, `[::1]`) ONLY
 *   outside hardened mode (`allowLoopbackHttp = true`).
 */
class ProviderMetadataHttpClient(
    private val objectMapper: ObjectMapper,
    timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    private val allowLoopbackHttp: Boolean = false,
    private val maxMetadataBytes: Int = DEFAULT_MAX_METADATA_BYTES,
    private val maxJwksBytes: Int = DEFAULT_MAX_JWKS_BYTES,
    private val defaultMetadataTtl: Duration = DEFAULT_METADATA_TTL,
    private val clock: () -> Instant = Instant::now,
) {
    private val timeout: Duration = Duration.ofSeconds(timeoutSeconds.coerceIn(1L, MAX_TIMEOUT_SECONDS))
    private val httpClient: HttpClient =
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(timeout)
            .build()

    /** Validates and canonicalizes an origin string (`scheme://host[:port]`). */
    fun canonicalizeOrigin(raw: String): String {
        val trimmed = raw.trim()
        val uri = parseStrictUri(trimmed, "invalid_origin")
        if (!uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) {
            throw ProviderMetadataException("invalid_origin", "Origin must not carry path, query, or fragment")
        }
        return originOf(uri)
    }

    /** Validates a full endpoint URI against scheme policy and [approvedOrigins]. */
    fun validateEndpointUri(
        raw: String,
        approvedOrigins: Set<String>,
        fieldName: String = "endpoint",
    ): URI {
        val uri = parseStrictUri(raw.trim(), "invalid_$fieldName")
        val origin = originOf(uri)
        if (origin !in approvedOrigins) {
            throw ProviderMetadataException("origin_not_allowlisted", "Endpoint '$fieldName' origin '$origin' is not allowlisted")
        }
        return uri
    }

    /** Validates an exact callback URI against [baseUrl] when configured. */
    fun validateCallbackUri(
        callbackUri: String,
        baseUrl: String?,
        registrationId: String,
    ): String {
        val uri = parseStrictUri(callbackUri.trim(), "invalid_callback_uri")
        val normalized = uri.toASCIIString()
        val configuredBase = baseUrl?.trim()?.trimEnd('/')
        if (!configuredBase.isNullOrEmpty()) {
            val expected = "$configuredBase/login/oauth2/code/$registrationId"
            if (normalized != expected) {
                throw ProviderMetadataException(
                    "callback_uri_mismatch",
                    "Callback URI must match configured datapipelines.auth.base-url",
                )
            }
        }
        return normalized
    }

    /** Computes the standard OIDC discovery URL for [issuerUri]. */
    fun discoveryUriForIssuer(issuerUri: String): String {
        val clean = parseStrictUri(issuerUri.trim(), "invalid_issuer_uri").toASCIIString().trimEnd('/')
        return "$clean/.well-known/openid-configuration"
    }

    /** Extracts the canonical origin of a valid URI. */
    fun extractOrigin(raw: String): String = originOf(parseStrictUri(raw.trim(), "invalid_uri"))

    /** Fetches and verifies OIDC discovery and JWKS documents strictly inside [approvedOrigins]. */
    fun fetchOidcMetadata(
        expectedIssuerUri: String,
        discoveryUri: String,
        approvedOrigins: Set<String>,
        ttl: Duration = defaultMetadataTtl,
    ): PinnedOidcMetadata {
        val canonicalOrigins = approvedOrigins.map(::canonicalizeOrigin).toSet()
        val issuer = parseStrictUri(expectedIssuerUri.trim(), "invalid_issuer_uri").toASCIIString()
        val issuerOrigin = originOf(URI(issuer))
        requireMetadata(issuerOrigin in canonicalOrigins, "origin_not_allowlisted") {
            "Issuer origin '$issuerOrigin' is not allowlisted"
        }
        val discovery = validateEndpointUri(discoveryUri, canonicalOrigins, "discovery_uri")
        val discoveryBytes = fetchBoundedBytes(discovery, maxMetadataBytes, "metadata_fetch_failed")
        val root = parseJsonOrThrow(discoveryBytes, "invalid_metadata_json", "Invalid OIDC discovery JSON")
        requireMetadata(root.path("issuer").asText("").trim() == issuer, "issuer_mismatch") {
            "Discovery issuer does not match pinned issuer_uri"
        }
        val authEndpoint = requireDocEndpoint(root.path("authorization_endpoint").asText(""), canonicalOrigins, "authorization_endpoint")
        val tokenEndpoint = requireDocEndpoint(root.path("token_endpoint").asText(""), canonicalOrigins, "token_endpoint")
        val jwksEndpoint = requireDocEndpoint(root.path("jwks_uri").asText(""), canonicalOrigins, "jwks_uri")
        val userInfoRaw = root.path("userinfo_endpoint").asText("").trim()
        val userInfoEndpoint =
            userInfoRaw.takeIf { it.isNotEmpty() }?.let { validateEndpointUri(it, canonicalOrigins, "userinfo_endpoint").toASCIIString() }

        val jwksBytes = fetchBoundedBytes(URI(jwksEndpoint), maxJwksBytes, "jwks_fetch_failed")
        val jwksNode = parseJsonOrThrow(jwksBytes, "invalid_jwks_json", "Invalid JWKS JSON")
        requireMetadata(jwksNode.path("keys").isArray && jwksNode.path("keys").size() > 0, "empty_jwks") {
            "JWKS document must carry at least one key"
        }
        val now = clock()
        return PinnedOidcMetadata(
            issuerUri = issuer,
            discoveryUri = discovery.toASCIIString(),
            authorizationUri = authEndpoint,
            tokenUri = tokenEndpoint,
            jwksUri = jwksEndpoint,
            userInfoUri = userInfoEndpoint,
            metadataDigest = sha256Hex(discoveryBytes),
            jwksDigest = sha256Hex(jwksBytes),
            refreshedAt = now,
            expiresAt = now.plus(ttl),
        )
    }

    private fun parseJsonOrThrow(
        bytes: ByteArray,
        code: String,
        message: String,
    ) = runCatching { objectMapper.readTree(bytes) }
        .getOrElse { throw ProviderMetadataException(code, message, it) }

    private inline fun requireMetadata(
        condition: Boolean,
        code: String,
        message: () -> String,
    ) {
        if (!condition) throw ProviderMetadataException(code, message())
    }

    /** Validates and fetches a managed JWKS document for a confidential service key pin. */
    fun fetchManagedJwksDigest(
        jwksUri: String,
        approvedOrigins: Set<String>,
    ): String {
        val canonicalOrigins = approvedOrigins.map(::canonicalizeOrigin).toSet()
        val uri = validateEndpointUri(jwksUri, canonicalOrigins, "managed_jwks_uri")
        val bytes = fetchBoundedBytes(uri, maxJwksBytes, "jwks_fetch_failed")
        val node =
            runCatching { objectMapper.readTree(bytes) }
                .getOrElse { throw ProviderMetadataException("invalid_jwks_json", "Invalid JWKS JSON", it) }
        if (!node.path("keys").isArray || node.path("keys").size() == 0) {
            throw ProviderMetadataException("empty_jwks", "Managed JWKS document must carry at least one key")
        }
        return sha256Hex(bytes)
    }

    private fun requireDocEndpoint(
        raw: String,
        approvedOrigins: Set<String>,
        field: String,
    ): String {
        if (raw.isBlank()) {
            throw ProviderMetadataException("missing_$field", "Discovery document missing '$field'")
        }
        return validateEndpointUri(raw, approvedOrigins, field).toASCIIString()
    }

    @Suppress("ThrowsCount")
    private fun fetchBoundedBytes(
        uri: URI,
        maxBytes: Int,
        failureCode: String,
    ): ByteArray {
        val request =
            HttpRequest
                .newBuilder(uri)
                .timeout(timeout)
                .header("Accept", "application/json")
                .GET()
                .build()
        val response =
            try {
                httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ProviderMetadataException(failureCode, "Interrupted while fetching provider endpoint", e)
            } catch (e: IOException) {
                throw ProviderMetadataException(failureCode, "Failed to fetch provider endpoint", e)
            } catch (e: IllegalArgumentException) {
                throw ProviderMetadataException(failureCode, "Invalid provider endpoint request", e)
            }
        return response.body().use { stream ->
            val status = response.statusCode()
            if (status in REDIRECT_MIN..REDIRECT_MAX) {
                throw ProviderMetadataException("redirect_refused", "Provider metadata endpoint attempted HTTP redirect ($status)")
            }
            if (status != HTTP_OK) {
                throw ProviderMetadataException(failureCode, "Provider metadata endpoint answered HTTP $status")
            }
            readBounded(stream, maxBytes)
        }
    }

    private fun readBounded(
        stream: InputStream,
        maxBytes: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw ProviderMetadataException("response_too_large", "Provider metadata response exceeded $maxBytes bytes")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    @Suppress("ThrowsCount")
    private fun parseStrictUri(
        raw: String,
        code: String,
    ): URI {
        if (raw.isBlank()) throw ProviderMetadataException(code, "URI must not be blank")
        val uri =
            runCatching { URI(raw) }
                .getOrElse { throw ProviderMetadataException(code, "Malformed URI", it) }
        val scheme = uri.scheme?.lowercase() ?: throw ProviderMetadataException(code, "URI scheme is required")
        val host = uri.host?.lowercase() ?: throw ProviderMetadataException(code, "URI host is required")
        if (uri.rawUserInfo != null || uri.rawFragment != null) {
            throw ProviderMetadataException(code, "URI must not contain userinfo or fragment")
        }
        val schemeAllowed = scheme == "https" || (scheme == "http" && allowLoopbackHttp && host in LOOPBACK_HOSTS)
        if (!schemeAllowed) {
            throw ProviderMetadataException("scheme_not_allowed", "Only https is permitted for provider endpoints")
        }
        return uri
    }

    private fun originOf(uri: URI): String {
        val scheme = uri.scheme.lowercase()
        val host = uri.host.lowercase()
        val effectivePort =
            when {
                uri.port <= 0 -> if (scheme == "https") HTTPS_PORT else HTTP_PORT
                else -> uri.port
            }
        val isDefault = (scheme == "https" && effectivePort == HTTPS_PORT) || (scheme == "http" && effectivePort == HTTP_PORT)
        return if (isDefault) "$scheme://$host" else "$scheme://$host:$effectivePort"
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 10L
        const val MAX_TIMEOUT_SECONDS = 120L
        const val DEFAULT_MAX_METADATA_BYTES = 262_144
        const val DEFAULT_MAX_JWKS_BYTES = 524_288
        val DEFAULT_METADATA_TTL: Duration = Duration.ofHours(24)

        private const val HTTP_OK = 200
        private const val REDIRECT_MIN = 300
        private const val REDIRECT_MAX = 399
        private const val HTTP_PORT = 80
        private const val HTTPS_PORT = 443
        private const val BUFFER_SIZE = 8192
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]")
    }
}
