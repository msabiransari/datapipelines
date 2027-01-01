package co.datapipelines.web.config

import co.datapipelines.pages.IngressListener
import jakarta.servlet.http.HttpServletRequest
import java.net.InetAddress

/**
 * Resolves Downward API `DP_PAGES_POD_IP` (`status.podIP`) placeholders in mixed-routing listener
 * declarations and enforces literal CIDR/IP `trustedPeers` allowlists without performing DNS lookups
 * (#1353 A1, B 210-214, I 171).
 */
class PagesListenerMatcher private constructor(
    val resolvedListeners: List<IngressListener>,
    private val probeListeners: List<ResolvedListener>,
    private val externalListeners: List<ResolvedListener>,
) {
    enum class ProbeDecision {
        ADMIT_PROBE,
        REFUSE_PROBE,
        NOT_PROBE,
    }

    /** Evaluates whether [request] targets a dedicated probe listener authority and comes from an allowed peer. */
    @Suppress("ReturnCount")
    fun classifyProbe(
        request: HttpServletRequest,
        hostHeader: String?,
    ): ProbeDecision {
        val parsedHost = parseHostHeader(hostHeader) ?: return ProbeDecision.NOT_PROBE
        val hostIp = parseNumericIp(parsedHost.first) ?: return ProbeDecision.NOT_PROBE
        val localIp = parseNumericIp(request.localAddr)
        val matchingProbes =
            probeListeners.filter { listener ->
                listener.matchesAuthority(hostIp, parsedHost.second, localIp, request.localPort)
            }
        if (matchingProbes.isEmpty()) return ProbeDecision.NOT_PROBE

        val remoteIp = parseNumericIp(request.remoteAddr) ?: return ProbeDecision.REFUSE_PROBE
        val method = request.method.uppercase()
        if (method != "GET" && method != "HEAD") return ProbeDecision.REFUSE_PROBE
        val path = request.requestURI.orEmpty()
        val admitted =
            matchingProbes.any { listener ->
                listener.allowsPath(path) && listener.allowsPeer(remoteIp)
            }
        return if (admitted) ProbeDecision.ADMIT_PROBE else ProbeDecision.REFUSE_PROBE
    }

    /** Returns true iff [remoteAddr] matches at least one `EXTERNAL` listener's `trustedPeers` CIDR/IP allowlist. */
    fun isTrustedExternalPeer(remoteAddr: String?): Boolean {
        val remoteIp = parseNumericIp(remoteAddr) ?: return false
        return externalListeners.any { it.allowsPeer(remoteIp) }
    }

    private data class ResolvedListener(
        val spec: IngressListener,
        val bindIp: ByteArray,
        val isWildcardBind: Boolean,
        val isLoopbackBind: Boolean,
        val peers: List<CidrRule>,
    ) {
        fun matchesAuthority(
            hostIp: ByteArray,
            hostPort: Int?,
            localIp: ByteArray?,
            localPort: Int,
        ): Boolean {
            val ipMatches =
                if (isWildcardBind) {
                    localIp != null && hostIp.contentEquals(localIp)
                } else {
                    hostIp.contentEquals(bindIp)
                }
            if (!ipMatches) return false
            return hostPort == null || hostPort == spec.port || hostPort == localPort
        }

        fun allowsPath(path: String): Boolean = path == "/health" || path == "/ready" || (isLoopbackBind && path == "/info")

        fun allowsPeer(remoteIp: ByteArray): Boolean = peers.any { it.matches(remoteIp) }
    }

    private data class CidrRule(
        val network: ByteArray,
        val prefixBits: Int,
    ) {
        fun matches(candidate: ByteArray): Boolean {
            if (candidate.size != network.size) return false
            val fullBytes = prefixBits / BITS_PER_BYTE
            for (i in 0 until fullBytes) {
                if (candidate[i] != network[i]) return false
            }
            val remBits = prefixBits % BITS_PER_BYTE
            if (remBits == 0) return true
            val mask = (FULL_BYTE_MASK shl (BITS_PER_BYTE - remBits)) and FULL_BYTE_MASK
            return (candidate[fullBytes].toInt() and mask) == (network[fullBytes].toInt() and mask)
        }
    }

    companion object {
        const val POD_IP_ENV = "DP_PAGES_POD_IP"
        private const val POD_IP_K8S_TOKEN = "\$(DP_PAGES_POD_IP)"
        private const val POD_IP_SHELL_TOKEN = "\${DP_PAGES_POD_IP}"
        private const val BITS_PER_BYTE = 8
        private const val FULL_BYTE_MASK = 0xFF
        private const val IPV4_BYTES = 4
        private const val IPV6_BYTES = 16
        private const val MAX_PORT = 65_535
        private const val MAX_OCTET = 255
        private const val IPV4_MAPPED_PREFIX_LEN = 10
        private const val IPV4_MAPPED_FF_IDX_1 = 10
        private const val IPV4_MAPPED_FF_IDX_2 = 11
        private const val IPV4_MAPPED_START = 12
        private val IPV4_REGEX = Regex("""^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$""")
        private val IPV6_CHARS_REGEX = Regex("""^[0-9a-fA-F:.]+$""")
        private val PORT_REGEX = Regex("""^[1-9][0-9]{0,4}$""")

        /**
         * Builds a matcher from [listeners], substituting [podIp] for `$(DP_PAGES_POD_IP)` / `${DP_PAGES_POD_IP}`.
         * Fails closed if any listener references `DP_PAGES_POD_IP` when [podIp] is absent or not an IP literal,
         * or if any bind address or `trustedPeers` entry is invalid.
         */
        fun from(
            listeners: List<IngressListener>,
            podIp: String?,
        ): PagesListenerMatcher {
            val resolvedSpecs = listeners.map { resolveListenerBind(it, podIp) }
            val compiled = resolvedSpecs.map { compileListener(it) }
            return PagesListenerMatcher(
                resolvedListeners = resolvedSpecs,
                probeListeners = compiled.filter { it.spec.role == IngressListener.ListenerRole.PROBE },
                externalListeners = compiled.filter { it.spec.role == IngressListener.ListenerRole.EXTERNAL },
            )
        }

        private fun resolveListenerBind(
            listener: IngressListener,
            podIp: String?,
        ): IngressListener {
            val rawBind = listener.bind
            val referencesPodIp = rawBind.contains(POD_IP_K8S_TOKEN) || rawBind.contains(POD_IP_SHELL_TOKEN)
            if (!referencesPodIp) return listener
            val candidate = podIp?.trim().orEmpty()
            check(candidate.isNotEmpty() && parseNumericIp(candidate) != null) {
                "DP_PAGES_POD_IP must be set to a valid IP literal when referenced by listener '${listener.name}'"
            }
            val substituted =
                rawBind
                    .replace(POD_IP_K8S_TOKEN, candidate)
                    .replace(POD_IP_SHELL_TOKEN, candidate)
            return listener.copy(bind = substituted)
        }

        private fun compileListener(listener: IngressListener): ResolvedListener {
            val bindIp =
                checkNotNull(parseNumericIp(listener.bind)) {
                    "Listener '${listener.name}' has non-IP bind '${listener.bind}'"
                }
            val peers = listener.trustedPeers.map { parseCidr(listener.name, it) }
            return ResolvedListener(
                spec = listener,
                bindIp = bindIp,
                isWildcardBind = bindIp.all { it == 0.toByte() },
                isLoopbackBind = isLoopbackIp(bindIp),
                peers = peers,
            )
        }

        private fun parseCidr(
            listenerName: String,
            raw: String,
        ): CidrRule {
            val trimmed = raw.trim()
            val slash = trimmed.indexOf('/')
            val ipPart = if (slash >= 0) trimmed.substring(0, slash) else trimmed
            val ipBytes =
                checkNotNull(parseNumericIp(ipPart)) {
                    "Listener '$listenerName' has invalid trusted peer '$raw'"
                }
            val maxBits = ipBytes.size * BITS_PER_BYTE
            val prefix =
                if (slash < 0) {
                    maxBits
                } else {
                    val p = trimmed.substring(slash + 1).toIntOrNull()
                    check(p != null && p in 0..maxBits) {
                        "Listener '$listenerName' has invalid CIDR prefix in '$raw'"
                    }
                    p
                }
            return CidrRule(ipBytes, prefix)
        }

        @Suppress("ReturnCount")
        internal fun parseHostHeader(raw: String?): Pair<String, Int?>? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close <= 1) return null
                val host = trimmed.substring(1, close)
                val tail = trimmed.substring(close + 1)
                if (tail.isEmpty()) return host to null
                if (!tail.startsWith(":")) return null
                val port = parsePort(tail.substring(1)) ?: return null
                return host to port
            }
            val colon = trimmed.indexOf(':')
            if (colon < 0) return trimmed to null
            if (trimmed.indexOf(':', colon + 1) >= 0) return null
            val port = parsePort(trimmed.substring(colon + 1)) ?: return null
            return trimmed.substring(0, colon) to port
        }

        private fun parsePort(raw: String): Int? {
            if (!PORT_REGEX.matches(raw)) return null
            val parsed = raw.toIntOrNull() ?: return null
            return parsed.takeIf { it in 1..MAX_PORT }
        }

        /** Parses a strict numeric IPv4 or IPv6 literal into 4 or 16 bytes without performing any DNS lookup. */
        @Suppress("ReturnCount")
        internal fun parseNumericIp(raw: String?): ByteArray? {
            val stripped =
                raw
                    ?.trim()
                    ?.removePrefix("[")
                    ?.removeSuffix("]")
                    ?.substringBefore('%')
                    .orEmpty()
            if (stripped.isEmpty()) return null
            val ipv4 = parseIpv4(stripped)
            if (ipv4 != null) return ipv4
            if (':' !in stripped || !IPV6_CHARS_REGEX.matches(stripped)) return null
            val addr = runCatching { InetAddress.getByName(stripped).address }.getOrNull() ?: return null
            return normalizeIpv4Mapped(addr)
        }

        private fun parseIpv4(text: String): ByteArray? {
            val m = IPV4_REGEX.matchEntire(text) ?: return null
            val out = ByteArray(IPV4_BYTES)
            for (i in 0 until IPV4_BYTES) {
                val v = m.groupValues[i + 1].toIntOrNull() ?: return null
                if (v !in 0..MAX_OCTET) return null
                out[i] = v.toByte()
            }
            return out
        }

        private fun normalizeIpv4Mapped(bytes: ByteArray): ByteArray {
            if (bytes.size != IPV6_BYTES) return bytes
            val prefixZero = (0 until IPV4_MAPPED_PREFIX_LEN).all { bytes[it] == 0.toByte() }
            val ffPair = bytes[IPV4_MAPPED_FF_IDX_1] == (-1).toByte() && bytes[IPV4_MAPPED_FF_IDX_2] == (-1).toByte()
            return if (prefixZero && ffPair) {
                bytes.copyOfRange(IPV4_MAPPED_START, IPV6_BYTES)
            } else {
                bytes
            }
        }

        private fun isLoopbackIp(bytes: ByteArray): Boolean =
            if (bytes.size == IPV4_BYTES) {
                bytes[0] == 127.toByte()
            } else {
                bytes.size == IPV6_BYTES && (0 until IPV6_BYTES - 1).all { bytes[it] == 0.toByte() } && bytes[IPV6_BYTES - 1] == 1.toByte()
            }
    }
}
