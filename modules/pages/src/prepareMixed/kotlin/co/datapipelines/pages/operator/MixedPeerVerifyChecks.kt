package co.datapipelines.pages.operator

import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.PagesIngressConfig
import co.datapipelines.pages.RenderRequest
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

internal data class RunningPeer(
    val destination: String,
    val id: String,
)

/**
 * Bounded per-peer startup, readiness, destination, origin, limit, and listener-parity verifier for
 * `prepare-mixed --verify` (#1353-r3.2, B 217-219, I 171, 1353:155, 161-163).
 */
internal object MixedPeerVerifyChecks {
    private const val MAX_PEER_EVIDENCE_BYTES = 16_384L
    private const val EXPECTED_FORMAT = 1
    private const val POD_IP_K8S_TOKEN = "\$(DP_PAGES_POD_IP)"
    private const val POD_IP_SHELL_TOKEN = "\${DP_PAGES_POD_IP}"
    private const val OK_STATUS = 200L
    private const val RECHECK_TIMEOUT_SECONDS = 10L
    private const val MAX_PORT = 65_535L
    private const val MAX_DEADLINE_MS = 3_000L
    private const val MAX_SOURCE_BYTES = 2_097_152L
    private const val MAX_PARALLEL_BINDINGS = 2L
    private const val IPV4_OCTET_COUNT = 4
    private const val MAX_IPV4_OCTET = 255
    private val JSON_MAPPER =
        JsonMapper
            .builder()
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()
    private val IPV4_REGEX = Regex("""^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$""")
    private val IPV6_CHARS_REGEX = Regex("""^[0-9a-fA-F:]+$""")

    private val LIMIT_CEILINGS: Map<String, Long> =
        linkedMapOf(
            "max_components" to LimitSetting.MAX_COMPONENTS.ceiling,
            "max_bindings" to LimitSetting.MAX_BINDINGS.ceiling,
            "max_rows" to LimitSetting.MAX_ROWS.ceiling,
            "max_design_bytes" to LimitSetting.MAX_DESIGN_BYTES.ceiling,
            "max_source_bytes" to MAX_SOURCE_BYTES,
            "max_projected_bytes" to LimitSetting.MAX_PROJECTED_BYTES.ceiling,
            "max_response_bytes" to RenderRequest.MAX_RESPONSE_BYTES,
            "deadline_ms" to MAX_DEADLINE_MS,
            "parallel_bindings" to MAX_PARALLEL_BINDINGS,
        )

    @Suppress("LongParameterList", "ReturnCount")
    fun verifyPeerEvidence(
        config: PagesIngressConfig,
        peerEvidenceDir: Path?,
        expectedPeers: List<String>,
        allowedBackends: List<String>,
        collectedAfterMs: Long,
        expectedLimitsFile: Path?,
        admitted: MutableMap<String, RunningPeer>,
    ): Pair<Boolean, String> {
        if (peerEvidenceDir == null || !Files.isDirectory(peerEvidenceDir)) {
            return false to "missing_peer_evidence_dir"
        }
        if (expectedPeers.isEmpty() || expectedPeers.any { it.isBlank() } || expectedPeers.distinct().size != expectedPeers.size) {
            return false to "missing_expected_peer"
        }
        val expectedSet = expectedPeers.toSet()
        val unexpected = findUnexpectedPeerFile(peerEvidenceDir, expectedSet)
        if (unexpected != null) return false to "peer_evidence_unexpected:$unexpected"
        if (expectedLimitsFile == null) return false to "missing_expected_limits"
        val requiredLimits = loadExpectedLimits(expectedLimitsFile)
        if (requiredLimits == null) return false to "invalid_expected_limits"
        val allowedSet = allowedBackends.toSet()
        val destinations = mutableSetOf<String>()
        for (peerId in expectedPeers) {
            val outcome = verifySinglePeer(config, peerEvidenceDir, peerId, allowedSet, collectedAfterMs, requiredLimits)
            if (outcome.failure != null) return false to outcome.failure
            val peer = requireNotNull(outcome.peer)
            if (!destinations.add(peer.destination)) return false to "peer_destination_duplicate:${peer.destination}"
            admitted[peerId] = peer
        }
        (allowedSet - destinations).firstOrNull()?.let { return false to "allowed_backend_unverified:$it" }
        return true to "verified"
    }

    fun recheck(
        command: Path,
        peers: Map<String, RunningPeer>,
    ): Pair<Boolean, String> {
        for ((name, peer) in peers) {
            val response = runCatching { probe(command, name, peer.destination) }.getOrNull()
            val status = response?.get("status")?.longOrMissing() ?: OK_STATUS
            if (status != OK_STATUS || response?.path("ready")?.booleanValue() != true) return false to "peer_not_ready:$name"
            if (response.path("process_instance_id").asText() != peer.id) return false to "peer_instance_mismatch:$name"
        }
        return true to "verified"
    }

    private fun JsonNode.longOrMissing(): Long = if (isIntegralNumber && canConvertToLong()) longValue() else -1L

    private fun matchesDestination(
        startup: JsonNode,
        destination: String,
    ): Boolean {
        val port = startup.path("bound_port").longOrMissing()
        val pod = startup.path("pod_ip")
        val required =
            startup.path("configured_listeners").any {
                val bind = it.path("bind").asText()
                bind.contains(POD_IP_K8S_TOKEN) || bind.contains(POD_IP_SHELL_TOKEN)
            }
        val host = destination.substringBeforeLast(':').removeSurrounding("[", "]")
        val validHost = (!required && (pod.isNull || pod.isMissingNode)) || (pod.isTextual && host == pod.asText())
        return validHost && host.isNotEmpty() && port in 1L..MAX_PORT && destination.endsWith(":$port")
    }

    private fun probe(
        command: Path,
        name: String,
        destination: String,
    ): JsonNode? {
        val process = ProcessBuilder(command.toString(), name, destination).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val stream = process.inputStream
        val read = java.util.concurrent.FutureTask { stream.readNBytes(MAX_PEER_EVIDENCE_BYTES.toInt() + 1) }
        Thread.startVirtualThread(read)
        val deadline =
            System.nanoTime() +
                java.util.concurrent.TimeUnit.SECONDS
                    .toNanos(RECHECK_TIMEOUT_SECONDS)
        try {
            process.outputStream.close()
            val bytes = read.get(deadline - System.nanoTime(), java.util.concurrent.TimeUnit.NANOSECONDS)
            if (bytes.size > MAX_PEER_EVIDENCE_BYTES) return null
            if (!process.waitFor(deadline - System.nanoTime(), java.util.concurrent.TimeUnit.NANOSECONDS)) return null
            return if (process.exitValue() == 0) JSON_MAPPER.readTree(bytes) else null
        } finally {
            process.destroyForcibly()
            read.cancel(true)
        }
    }

    private fun findUnexpectedPeerFile(
        dir: Path,
        expectedPeers: Set<String>,
    ): String? {
        val expectedNames = expectedPeers.map { "$it.json" }.toSet()
        Files.list(dir).use { stream ->
            for (path in stream) {
                val name = path.fileName.toString()
                if (!Files.isRegularFile(path)) continue
                if (name !in expectedNames) {
                    return name.removeSuffix(".json")
                }
            }
        }
        return null
    }

    private data class PeerCheckOutcome(
        val failure: String?,
        val peer: RunningPeer? = null,
    )

    @Suppress("LongParameterList", "ReturnCount")
    private fun verifySinglePeer(
        config: PagesIngressConfig,
        dir: Path,
        peerId: String,
        allowedBackends: Set<String>,
        collectedAfterMs: Long,
        intended: Map<String, Long>?,
    ): PeerCheckOutcome {
        val file = dir.resolve("$peerId.json")
        if (!Files.isRegularFile(file)) return PeerCheckOutcome("peer_evidence_missing:$peerId")
        val size = runCatching { Files.size(file) }.getOrDefault(MAX_PEER_EVIDENCE_BYTES + 1L)
        if (size > MAX_PEER_EVIDENCE_BYTES) return PeerCheckOutcome("peer_evidence_oversized:$peerId")
        val root = runCatching { JSON_MAPPER.readTree(Files.readAllBytes(file)) }.getOrNull()
        if (root == null || !root.isObject) return PeerCheckOutcome("peer_evidence_invalid:$peerId")
        return validatePeerJson(config, root, peerId, allowedBackends, collectedAfterMs, intended)
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun validatePeerJson(
        config: PagesIngressConfig,
        root: JsonNode,
        peerId: String,
        allowedBackends: Set<String>,
        collectedAfterMs: Long,
        intended: Map<String, Long>?,
    ): PeerCheckOutcome {
        if (root.path("format").asInt(-1) != EXPECTED_FORMAT || root.path("peer_id").asText("") != peerId) {
            return PeerCheckOutcome("peer_evidence_invalid:$peerId")
        }
        val collectedAt = root.path("collected_at_ms").longOrMissing()
        if (collectedAt < collectedAfterMs) return PeerCheckOutcome("peer_evidence_stale:$peerId")
        val startup = root.get("startup")?.takeIf { it.isObject } ?: return PeerCheckOutcome("peer_evidence_invalid:$peerId")
        val observed = root.get("observed")?.takeIf { it.isObject } ?: return PeerCheckOutcome("peer_evidence_invalid:$peerId")
        validateObservedState(startup, observed, peerId, allowedBackends)?.let { return PeerCheckOutcome(it) }
        validateIdentityAndOrigins(config, startup, peerId)?.let { return PeerCheckOutcome(it) }
        parseAndCheckLimits(startup.get("limits"), intended)
            ?: return PeerCheckOutcome("peer_limits_mismatch:$peerId")
        if (!matchesListeners(config, startup)) return PeerCheckOutcome("peer_listener_mismatch:$peerId")
        val destination = observed.path("destination").asText()
        val again = root.path("rechecked")
        if (again.path("rechecked_at_ms").longOrMissing() < collectedAt) return PeerCheckOutcome("peer_evidence_stale:$peerId")
        if (again.path("destination").asText() != destination) return PeerCheckOutcome("peer_destination_mismatch:$peerId")
        validateObservedState(startup, again, peerId, allowedBackends)?.let { return PeerCheckOutcome(it) }
        return PeerCheckOutcome(null, RunningPeer(destination, startup.path("instance_id").asText()))
    }

    @Suppress("ReturnCount")
    private fun validateObservedState(
        startup: JsonNode,
        observed: JsonNode,
        peerId: String,
        allowedBackends: Set<String>,
    ): String? {
        if (startup.path("format").asInt(-1) != EXPECTED_FORMAT) return "peer_evidence_invalid:$peerId"
        val instanceId = startup.path("instance_id").asText("")
        val observedId = observed.path("process_instance_id").asText("")
        if (instanceId.isBlank() || runCatching { UUID.fromString(instanceId) }.isFailure) {
            return "peer_evidence_invalid:$peerId"
        }
        if (observedId != instanceId) return "peer_instance_mismatch:$peerId"
        val readyNode = observed.get("ready")
        if (readyNode == null || !readyNode.isBoolean || !readyNode.asBoolean()) return "peer_not_ready:$peerId"
        val dest = observed.path("destination").asText("")
        if (!matchesDestination(startup, dest)) return "peer_destination_mismatch:$peerId"
        if (dest.isBlank() || dest !in allowedBackends) return "peer_backend_unlisted:$peerId:$dest"
        return null
    }

    @Suppress("ReturnCount")
    private fun validateIdentityAndOrigins(
        config: PagesIngressConfig,
        startup: JsonNode,
        peerId: String,
    ): String? {
        if (startup.path("installation_id").asText("") != config.installationId.toString()) {
            return "peer_installation_mismatch:$peerId"
        }
        val gen = startup.get("ingress_generation")?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()
        val digest = startup.path("ingress_digest").asText("")
        if (gen != config.generation || digest != config.digest) {
            return "peer_ingress_mismatch:$peerId"
        }
        val platform = startup.path("platform_origin").asText("")
        val preview = startup.path("preview_origin").asText("")
        val customersNode = startup.get("customer_origins")?.takeIf { it.isArray } ?: return "peer_origin_mismatch:$peerId"
        val customers = customersNode.mapNotNull { it.takeIf { n -> n.isTextual }?.asText() }.sorted()
        val expectedCustomers = config.customerOrigins.map { it.origin.url }.sorted()
        val originsMatch =
            platform == config.platformOrigin.url &&
                preview == config.previewOrigin.url &&
                customers.size == customersNode.size() &&
                customers == expectedCustomers
        return if (originsMatch) null else "peer_origin_mismatch:$peerId"
    }

    @Suppress("ReturnCount")
    private fun parseAndCheckLimits(
        node: JsonNode?,
        baseline: Map<String, Long>?,
    ): Map<String, Long>? {
        if (node == null || !node.isObject || node.size() != LIMIT_CEILINGS.size) return null
        val parsed = linkedMapOf<String, Long>()
        for ((key, ceiling) in LIMIT_CEILINGS) {
            val v = node.get(key)?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong() ?: return null
            if (v !in 1L..ceiling) return null
            parsed[key] = v
        }
        if (baseline != null && parsed != baseline) return null
        return parsed
    }

    private fun loadExpectedLimits(path: Path?): Map<String, Long>? {
        if (path == null) return null
        val withinLimit = runCatching { Files.isRegularFile(path) && Files.size(path) <= MAX_PEER_EVIDENCE_BYTES }.getOrDefault(false)
        if (!withinLimit) return null
        val node = runCatching { JSON_MAPPER.readTree(Files.readAllBytes(path)) }.getOrNull() ?: return null
        return parseAndCheckLimits(node, null)
    }

    @Suppress("ReturnCount")
    private fun matchesListeners(
        config: PagesIngressConfig,
        startup: JsonNode,
    ): Boolean {
        val configured = parseListenerArray(startup.get("configured_listeners")) ?: return false
        val resolved = parseListenerArray(startup.get("resolved_listeners")) ?: return false
        val expectedConfigured = config.listeners.sortedBy { it.name }
        if (configured.sortedBy { it.name } != expectedConfigured) return false
        val podIp =
            startup
                .get("pod_ip")
                ?.takeIf { it.isTextual }
                ?.asText()
                ?.trim()
                .orEmpty()
        val expectedResolved = resolveExpectedListeners(expectedConfigured, podIp) ?: return false
        return resolved.sortedBy { it.name } == expectedResolved.sortedBy { it.name }
    }

    private fun resolveExpectedListeners(
        listeners: List<IngressListener>,
        podIp: String,
    ): List<IngressListener>? {
        val out = mutableListOf<IngressListener>()
        for (l in listeners) {
            val usesPodIp = l.bind.contains(POD_IP_K8S_TOKEN) || l.bind.contains(POD_IP_SHELL_TOKEN)
            if (!usesPodIp) {
                out += l
            } else {
                if (!isNumericIpLiteral(podIp)) return null
                out += l.copy(bind = l.bind.replace(POD_IP_K8S_TOKEN, podIp).replace(POD_IP_SHELL_TOKEN, podIp))
            }
        }
        return out
    }

    @Suppress("ReturnCount")
    private fun parseListenerArray(node: JsonNode?): List<IngressListener>? {
        if (node == null || !node.isArray) return null
        val out = mutableListOf<IngressListener>()
        for (item in node) {
            if (!item.isObject) return null
            val name = item.path("name").asText("")
            val roleWire = item.path("role").asText("")
            val bind = item.path("bind").asText("")
            val port = item.get("port")?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.asInt() ?: return null
            val peersNode = item.get("trusted_peers")?.takeIf { it.isArray } ?: return null
            val peers = peersNode.mapNotNull { it.takeIf { p -> p.isTextual }?.asText() }
            if (peers.size != peersNode.size()) return null
            val role = runCatching { IngressListener.ListenerRole.fromWire(roleWire) }.getOrNull() ?: return null
            val listener = runCatching { IngressListener(name, role, bind, port, peers) }.getOrNull() ?: return null
            out += listener
        }
        return out
    }

    private fun isNumericIpLiteral(raw: String): Boolean {
        if (raw.isBlank()) return false
        val m = IPV4_REGEX.matchEntire(raw)
        if (m != null) {
            return (1..IPV4_OCTET_COUNT).all { idx -> (m.groupValues[idx].toIntOrNull() ?: -1) in 0..MAX_IPV4_OCTET }
        }
        return ':' in raw && IPV6_CHARS_REGEX.matches(raw)
    }
}
