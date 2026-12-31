package co.datapipelines.auth

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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

/** A managed key set as fetched (#1293 round 5, R5-D6): its keys and the SHA-256 hex of the exact bytes served. */
data class ManagedJwks(
    val keys: List<JsonNode>,
    val digest: String,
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
 * - One deadline of `datapipelines.auth.oidc.provider-read-timeout-seconds` covers connect, headers and the whole body
 *   (#1293 round 5, R5-D8).
 * - Explicit response byte cap enforced while streaming before JSON parsing.
 * - The scheme policy and the origin allowlist are checked inside the one method that sends a request, so no caller can
 *   fetch without them (R5-D8).
 * - Requires `https` everywhere except `http` to `localhost` or `127.0.0.1`, and only with `allowLoopbackHttp = true`.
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
        val discovered = fetchAndValidateDiscovery(expectedIssuerUri, discoveryUri, canonicalOrigins)
        val jwksUri = requireNotNull(discovered.endpoints.jwksUri)
        val jwksDigest = fetchAndValidateJwks(URI(jwksUri), canonicalOrigins)
        val now = clock()
        return PinnedOidcMetadata(
            issuerUri = discovered.issuer,
            discoveryUri = discovered.discoveryUri,
            authorizationUri = requireNotNull(discovered.endpoints.authorizationUri),
            tokenUri = requireNotNull(discovered.endpoints.tokenUri),
            jwksUri = jwksUri,
            userInfoUri = discovered.endpoints.userInfoUri,
            metadataDigest = discovered.digest,
            jwksDigest = jwksDigest,
            refreshedAt = now,
            expiresAt = now.plus(ttl),
        )
    }

    /**
     * Renews OIDC discovery and JWKS metadata for a pinned provider strictly inside [approvedOrigins] (#1411 D4, D6).
     *
     * Sends at most two requests — the stored [discoveryUri] and the stored [storedEndpoints.jwksUri] — and refuses any
     * discovery document whose validated endpoints differ from [storedEndpoints] (`metadata_endpoints_changed`) before
     * requesting the key set.
     */
    @Suppress("LongParameterList")
    fun renewOidcMetadata(
        expectedIssuerUri: String,
        discoveryUri: String,
        storedEndpoints: PinnedOidcEndpoints,
        approvedOrigins: Set<String>,
        ttl: Duration = defaultMetadataTtl,
    ): PinnedOidcMetadata {
        val canonicalOrigins = approvedOrigins.map(::canonicalizeOrigin).toSet()
        val discovered = fetchAndValidateDiscovery(expectedIssuerUri, discoveryUri, canonicalOrigins)
        requireMetadata(oidcEndpointsMatch(storedEndpoints, discovered.endpoints), "metadata_endpoints_changed") {
            "Discovery document endpoints differ from stored pins"
        }
        val storedJwks = validateEndpointUri(storedEndpoints.jwksUri.orEmpty(), canonicalOrigins, "jwks_uri")
        val jwksDigest = fetchAndValidateJwks(storedJwks, canonicalOrigins)
        val now = clock()
        return PinnedOidcMetadata(
            issuerUri = discovered.issuer,
            discoveryUri = discovered.discoveryUri,
            authorizationUri = requireNotNull(storedEndpoints.authorizationUri),
            tokenUri = requireNotNull(storedEndpoints.tokenUri),
            jwksUri = storedJwks.toASCIIString(),
            userInfoUri = storedEndpoints.userInfoUri,
            metadataDigest = discovered.digest,
            jwksDigest = jwksDigest,
            refreshedAt = now,
            expiresAt = now.plus(ttl),
        )
    }

    private data class ValidatedDiscovery(
        val issuer: String,
        val discoveryUri: String,
        val endpoints: PinnedOidcEndpoints,
        val digest: String,
    )

    private fun fetchAndValidateDiscovery(
        expectedIssuerUri: String,
        discoveryUri: String,
        canonicalOrigins: Set<String>,
    ): ValidatedDiscovery {
        val issuer = parseStrictUri(expectedIssuerUri.trim(), "invalid_issuer_uri").toASCIIString()
        val issuerOrigin = originOf(URI(issuer))
        requireMetadata(issuerOrigin in canonicalOrigins, "origin_not_allowlisted") {
            "Issuer origin '$issuerOrigin' is not allowlisted"
        }
        val discovery = validateEndpointUri(discoveryUri, canonicalOrigins, "discovery_uri")
        val discoveryBytes = fetchBoundedBytes(discovery, canonicalOrigins, maxMetadataBytes, "metadata_fetch_failed")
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
        return ValidatedDiscovery(
            issuer = issuer,
            discoveryUri = discovery.toASCIIString(),
            endpoints = PinnedOidcEndpoints(authEndpoint, tokenEndpoint, jwksEndpoint, userInfoEndpoint),
            digest = sha256Hex(discoveryBytes),
        )
    }

    private fun fetchAndValidateJwks(
        jwksUri: URI,
        canonicalOrigins: Set<String>,
    ): String {
        val jwksBytes = fetchBoundedBytes(jwksUri, canonicalOrigins, maxJwksBytes, "jwks_fetch_failed")
        val jwksNode = parseJsonOrThrow(jwksBytes, "invalid_jwks_json", "Invalid JWKS JSON")
        requireMetadata(jwksNode.path("keys").isArray && jwksNode.path("keys").size() > 0, "empty_jwks") {
            "JWKS document must carry at least one key"
        }
        return sha256Hex(jwksBytes)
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

    /**
     * Fetches the managed key set of a confidential service key pin (R5-D6) from inside [approvedOrigins]: its keys and
     * the SHA-256 hex of the bytes served, which the pin stores.
     */
    fun fetchManagedJwks(
        jwksUri: String,
        approvedOrigins: Set<String>,
    ): ManagedJwks {
        val canonicalOrigins = approvedOrigins.map(::canonicalizeOrigin).toSet()
        val uri = parseStrictUri(jwksUri.trim(), "invalid_managed_jwks_uri")
        val bytes = fetchBoundedBytes(uri, canonicalOrigins, maxJwksBytes, "jwks_fetch_failed")
        val keys = parseJsonOrThrow(bytes, "invalid_jwks_json", "Invalid JWKS JSON").path("keys")
        requireMetadata(keys.isArray && keys.size() > 0, "empty_jwks") { "Managed JWKS document must carry at least one key" }
        return ManagedJwks(keys.toList(), sha256Hex(bytes))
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

    /**
     * The one method that sends a request. It applies the scheme policy and the origin allowlist first, then gives the
     * whole exchange (connect, headers and body) one deadline of the configured timeout.
     */
    private fun fetchBoundedBytes(
        uri: URI,
        approvedOrigins: Set<String>,
        maxBytes: Int,
        failureCode: String,
    ): ByteArray {
        val origin = originOf(parseStrictUri(uri.toASCIIString(), failureCode))
        requireMetadata(origin in approvedOrigins, "origin_not_allowlisted") { "Endpoint origin '$origin' is not allowlisted" }
        val request =
            HttpRequest
                .newBuilder(uri)
                .timeout(timeout)
                .header("Accept", "application/json")
                .GET()
                .build()
        val response = awaitWithinDeadline(httpClient.sendAsync(request) { info -> bodyFor(info, maxBytes) }, failureCode)
        val status = response.statusCode()
        requireMetadata(status !in REDIRECT_MIN..REDIRECT_MAX, "redirect_refused") {
            "Provider metadata endpoint attempted HTTP redirect ($status)"
        }
        requireMetadata(status == HTTP_OK, failureCode) { "Provider metadata endpoint answered HTTP $status" }
        return response.body()
    }

    /** A capped body for a `200`; any other status keeps no body, its status is the answer. */
    private fun bodyFor(
        info: HttpResponse.ResponseInfo,
        maxBytes: Int,
    ): HttpResponse.BodySubscriber<ByteArray> =
        if (info.statusCode() == HTTP_OK) CappedBody(maxBytes) else HttpResponse.BodySubscribers.replacing(ByteArray(0))

    private fun <T> awaitWithinDeadline(
        exchange: CompletableFuture<HttpResponse<T>>,
        failureCode: String,
    ): HttpResponse<T> {
        val outcome = runCatching { exchange.get(timeout.toMillis(), TimeUnit.MILLISECONDS) }
        outcome.exceptionOrNull()?.let { failure ->
            exchange.cancel(true)
            throw fetchFailure(failure, failureCode)
        }
        return outcome.getOrThrow()
    }

    private fun fetchFailure(
        failure: Throwable,
        failureCode: String,
    ): ProviderMetadataException {
        generateSequence(failure) { it.cause }.filterIsInstance<ProviderMetadataException>().firstOrNull()?.let { return it }
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        val message =
            when (failure) {
                is TimeoutException -> "Provider endpoint did not answer within ${timeout.seconds} s"
                is InterruptedException -> "Interrupted while fetching provider endpoint"
                else -> "Failed to fetch provider endpoint"
            }
        return ProviderMetadataException(failureCode, message, (failure as? ExecutionException)?.cause ?: failure)
    }

    /** Collects a body up to [maxBytes] and fails `response_too_large` (cancelling the stream) one byte past it. */
    private class CappedBody(
        private val maxBytes: Int,
    ) : HttpResponse.BodySubscriber<ByteArray> {
        private val result = CompletableFuture<ByteArray>()
        private val out = ByteArrayOutputStream()
        private var subscription: Flow.Subscription? = null

        override fun getBody(): CompletionStage<ByteArray> = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(Long.MAX_VALUE)
        }

        override fun onNext(item: MutableList<ByteBuffer>) {
            if (result.isDone) return
            item.forEach { buffer -> ByteArray(buffer.remaining()).also(buffer::get).let(out::write) }
            if (out.size() > maxBytes) {
                subscription?.cancel()
                result.completeExceptionally(
                    ProviderMetadataException("response_too_large", "Provider metadata response exceeded $maxBytes bytes"),
                )
            }
        }

        override fun onError(throwable: Throwable) {
            result.completeExceptionally(throwable)
        }

        override fun onComplete() {
            result.complete(out.toByteArray())
        }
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
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1")
    }
}
