package co.datapipelines.pages

import java.net.IDN
import java.time.Instant
import java.util.Locale
import java.util.UUID

/**
 * Normalized external HTTP/HTTPS origin (`scheme://host[:port]`) without path, query, fragment, userinfo,
 * trailing dot, or default port (B §4, P7 A2).
 */
@ConsistentCopyVisibility
data class NormalizedOrigin private constructor(
    val scheme: String,
    val host: String,
    val port: Int?,
) {
    /** Canonical lowercase authority (`host` or `host:port` when non-default). */
    val authority: String get() = if (port == null) host else "$host:$port"

    /** Canonical origin URL (`scheme://authority`). */
    val url: String get() = "$scheme://$authority"

    /** Effective TCP port (`443` for https, `80` for http, or explicit [port]). */
    val effectivePort: Int get() = port ?: if (scheme == "https") HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT

    /** True when [host] is a loopback address (`localhost`, `127.0.0.1`, `[::1]`). */
    val isLoopback: Boolean get() = host == "localhost" || host == "127.0.0.1" || host == "[::1]"

    override fun toString(): String = url

    companion object {
        private const val HTTP_DEFAULT_PORT = 80
        private const val HTTPS_DEFAULT_PORT = 443
        private const val MAX_PORT = 65_535
        private const val MAX_HOST_LENGTH = 253
        private const val SCHEME_SEP_LENGTH = 3
        private const val MAX_IPV4_OCTET = 255
        private val LABEL_PATTERN = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
        private val IPV4_PATTERN = Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
        private val PORT_PATTERN = Regex("[1-9][0-9]{0,4}")

        /** Parses and normalizes [raw]. Rejects paths, queries, fragments, userinfo, control chars, or bad hosts/ports. */
        fun parse(
            raw: String,
            allowHttp: Boolean = true,
            allowIpLiteral: Boolean = true,
        ): NormalizedOrigin {
            val trimmed = raw.trim()
            require(trimmed.isNotEmpty() && trimmed == raw) { "Origin must not be blank or padded" }
            require(trimmed.none { it.isWhitespace() || it.isISOControl() }) { "Origin contains illegal whitespace/control" }
            val sep = trimmed.indexOf("://")
            require(sep > 0) { "Origin must declare scheme://authority" }
            val scheme = trimmed.substring(0, sep).lowercase(Locale.ROOT)
            require(scheme == "https" || (allowHttp && scheme == "http")) { "Unsupported origin scheme: $scheme" }
            val rest = trimmed.substring(sep + SCHEME_SEP_LENGTH)
            require(rest.isNotEmpty() && rest.none { it in "/?#@\\" }) { "Origin must contain authority only" }
            val (rawHost, rawPort) = splitHostPort(rest)
            val normalizedHost = normalizeHost(rawHost, allowIpLiteral)
            val port = parsePort(rawPort, scheme)
            return NormalizedOrigin(scheme, normalizedHost, port)
        }

        /** Normalizes an HTTP `Host` header authority against the exact same rules (lowercase, IDNA, default-port stripped). */
        fun normalizeAuthority(
            rawAuthority: String,
            scheme: String,
        ): String? =
            runCatching {
                val lowerScheme = scheme.lowercase(Locale.ROOT)
                require(lowerScheme == "http" || lowerScheme == "https")
                parse("$lowerScheme://$rawAuthority", allowHttp = true, allowIpLiteral = true).authority
            }.getOrNull()

        private fun splitHostPort(authority: String): Pair<String, String?> =
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                require(close > 1) { "Malformed bracketed IPv6 literal" }
                val host = authority.substring(0, close + 1)
                val tail = authority.substring(close + 1)
                when {
                    tail.isEmpty() -> host to null
                    tail.startsWith(":") -> host to tail.substring(1)
                    else -> throw IllegalArgumentException("Unexpected trailing text after IPv6 host")
                }
            } else {
                val colon = authority.indexOf(':')
                if (colon < 0) {
                    authority to null
                } else {
                    require(authority.indexOf(':', colon + 1) < 0) { "Unbracketed IPv6 or duplicate colon" }
                    authority.substring(0, colon) to authority.substring(colon + 1)
                }
            }

        @Suppress("ReturnCount")
        private fun normalizeHost(
            rawHost: String,
            allowIpLiteral: Boolean,
        ): String {
            require(rawHost.isNotEmpty() && !rawHost.endsWith(".")) { "Empty host or trailing dot" }
            if (rawHost.startsWith("[")) {
                require(allowIpLiteral && rawHost == "[::1]") { "Only [::1] IPv6 literal is supported" }
                return "[::1]"
            }
            if (IPV4_PATTERN.matches(rawHost)) {
                require(allowIpLiteral) { "IPv4 literal is not permitted for DNS origin" }
                val octets = rawHost.split('.').map { it.toIntOrNull() }
                require(octets.all { it != null && it in 0..MAX_IPV4_OCTET }) { "Invalid IPv4 literal" }
                return rawHost
            }
            val ascii = IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
            require(ascii.length in 1..MAX_HOST_LENGTH && !ascii.endsWith(".")) { "Invalid DNS host length" }
            val labels = ascii.split('.')
            require(labels.all { LABEL_PATTERN.matches(it) }) { "Invalid DNS host label" }
            return ascii
        }

        private fun parsePort(
            rawPort: String?,
            scheme: String,
        ): Int? {
            if (rawPort == null) return null
            require(PORT_PATTERN.matches(rawPort)) { "Invalid port syntax" }
            val value = rawPort.toInt()
            require(value in 1..MAX_PORT) { "Port out of range" }
            val defaultPort = if (scheme == "https") HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT
            return if (value == defaultPort) null else value
        }
    }
}

/** Recorded proof that a site's configured origin matches the enforced ingress allowlist. */
data class OriginVerificationProof(
    val workspaceId: UUID,
    val siteId: UUID,
    val origin: NormalizedOrigin,
    val ingressDigest: String,
    val verifiedAt: Instant,
)

/** Outcome of verifying a site's configured origins before site enablement (B 531). */
sealed interface OriginVerificationResult {
    data object Verified : OriginVerificationResult

    data class Unverified(
        val reason: String,
    ) : OriginVerificationResult

    data object Unavailable : OriginVerificationResult
}

/**
 * Verifies that every configured origin of a site carries a fresh proof matching the deployment's
 * enforced ingress allowlist before `sites.enabled` transitions to true (B 531, P7 A2).
 */
fun interface OriginVerificationPort {
    fun verifyForEnable(
        workspaceId: UUID,
        siteId: UUID,
        configuredAuthorities: Set<String>,
    ): OriginVerificationResult
}

/** Stock failing-closed verifier: refuses any site with configured origins when no ingress verifier is wired. */
object RefusingOriginVerificationPort : OriginVerificationPort {
    override fun verifyForEnable(
        workspaceId: UUID,
        siteId: UUID,
        configuredAuthorities: Set<String>,
    ): OriginVerificationResult = OriginVerificationResult.Unverified("origin verification is not configured")
}
