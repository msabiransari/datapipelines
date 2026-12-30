package co.datapipelines.pages

import co.datapipelines.pages.witness.WitnessCoordinates
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** Classified host-authority surface for mixed-routing HTTP dispatch (P7 A1, auth.md §8.6.2). */
enum class PagesHostClass {
    PROBE,
    CUSTOMER,
    PREVIEW,
    PLATFORM,
    UNKNOWN,
}

/** One declared ingress listener in `pages-ingress.json` / `datapipelines.pages.ingress-listeners`. */
data class IngressListener(
    val name: String,
    val role: ListenerRole,
    val bind: String,
    val port: Int,
    val trustedPeers: List<String> = emptyList(),
) {
    init {
        require(NAME_PATTERN.matches(name)) { "Invalid listener name: $name" }
        require(bind.isNotBlank() && bind.none(Char::isWhitespace)) { "Invalid listener bind address" }
        require(port in 1..MAX_PORT) { "Listener port out of range" }
        require(trustedPeers.all { it.isNotBlank() && it.none(Char::isWhitespace) }) { "Invalid trusted peer" }
    }

    enum class ListenerRole(
        val wire: String,
    ) {
        EXTERNAL("external"),
        PROBE("probe"),
        ;

        companion object {
            fun fromWire(value: String): ListenerRole =
                entries.singleOrNull { it.wire == value } ?: throw IllegalArgumentException("Unknown listener role: $value")
        }
    }

    private companion object {
        const val MAX_PORT = 65_535
        val NAME_PATTERN = Regex("[a-z0-9][a-z0-9_-]{0,62}")
    }
}

/** One customer site authority mapped in `pages-ingress.json`. */
data class CustomerOriginEntry(
    val workspaceId: UUID,
    val siteId: UUID,
    val origin: NormalizedOrigin,
)

/**
 * Operator-prepared mixed-routing ingress declaration mounted read-only at `/run/pages-ingress/pages-ingress.json`
 * (P7 A1/A2, B §4).
 */
data class PagesIngressConfig(
    val installationId: UUID,
    val generation: Long,
    val platformOrigin: NormalizedOrigin,
    val previewOrigin: NormalizedOrigin,
    val customerOrigins: List<CustomerOriginEntry>,
    val listeners: List<IngressListener>,
    val digest: String,
) {
    val customerByAuthority: Map<String, CustomerOriginEntry> = customerOrigins.associateBy { it.origin.authority }

    init {
        require(generation > 0L) { "Ingress generation must be positive" }
        require(platformOrigin.authority != previewOrigin.authority) { "Preview origin must be distinct from platform origin" }
        val seen = mutableSetOf(platformOrigin.authority, previewOrigin.authority)
        for (entry in customerOrigins) {
            require(seen.add(entry.origin.authority)) { "Duplicate or conflicting authority: ${entry.origin.authority}" }
        }
        require(listeners.isNotEmpty()) { "At least one ingress listener is required" }
        require(listeners.map { it.name }.distinct().size == listeners.size) { "Duplicate listener name" }
        require(HEX64.matches(digest)) { "Invalid ingress digest" }
    }

    /** Classifies a normalized incoming Host authority (without trusting any unverified header). */
    fun classifyAuthority(normalizedAuthority: String?): PagesHostClass =
        when {
            normalizedAuthority == null -> PagesHostClass.UNKNOWN
            normalizedAuthority == platformOrigin.authority -> PagesHostClass.PLATFORM
            normalizedAuthority == previewOrigin.authority -> PagesHostClass.PREVIEW
            normalizedAuthority in customerByAuthority -> PagesHostClass.CUSTOMER
            else -> PagesHostClass.UNKNOWN
        }

    /**
     * Classifies a raw incoming HTTP `Host` header against each configured origin using that origin's
     * own declared scheme (B S1: never trusts arbitrary `X-Forwarded-Proto` headers).
     */
    @Suppress("ReturnCount")
    fun classifyHostHeader(rawHostHeader: String?): Pair<PagesHostClass, String?> {
        if (rawHostHeader.isNullOrBlank()) return PagesHostClass.UNKNOWN to null
        val platformCandidate = NormalizedOrigin.normalizeAuthority(rawHostHeader, platformOrigin.scheme)
        if (platformCandidate == platformOrigin.authority) {
            return PagesHostClass.PLATFORM to platformCandidate
        }
        val previewCandidate = NormalizedOrigin.normalizeAuthority(rawHostHeader, previewOrigin.scheme)
        if (previewCandidate == previewOrigin.authority) {
            return PagesHostClass.PREVIEW to previewCandidate
        }
        for (entry in customerOrigins) {
            val customerCandidate = NormalizedOrigin.normalizeAuthority(rawHostHeader, entry.origin.scheme)
            if (customerCandidate == entry.origin.authority) {
                return PagesHostClass.CUSTOMER to customerCandidate
            }
        }
        return PagesHostClass.UNKNOWN to null
    }

    /** All active external Host authorities (platform + preview + customer) in canonical sorted order. */
    fun activeAuthorities(): List<String> =
        (listOf(platformOrigin.authority, previewOrigin.authority) + customerOrigins.map { it.origin.authority }).sorted()

    private companion object {
        val HEX64 = Regex("[0-9a-f]{64}")
    }
}

/** Closed JSON codec for [PagesIngressConfig]. */
object PagesIngressCodec {
    private const val FORMAT = 1L
    private const val SHA256_HEX_LENGTH = 64
    private val ROOT_KEYS =
        setOf("format", "installation_id", "generation", "platform_origin", "preview_origin", "customer_origins", "listeners")
    private val CUSTOMER_KEYS = setOf("workspace_id", "site_id", "origin")
    private val LISTENER_KEYS = setOf("name", "role", "bind", "port", "trusted_peers")

    fun encode(config: PagesIngressConfig): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "format" to FORMAT,
                "installation_id" to config.installationId.toString(),
                "generation" to config.generation,
                "platform_origin" to config.platformOrigin.url,
                "preview_origin" to config.previewOrigin.url,
                "customer_origins" to
                    config.customerOrigins
                        .sortedBy { it.origin.authority }
                        .map {
                            mapOf(
                                "workspace_id" to it.workspaceId.toString(),
                                "site_id" to it.siteId.toString(),
                                "origin" to it.origin.url,
                            )
                        },
                "listeners" to
                    config.listeners
                        .sortedBy { it.name }
                        .map {
                            mapOf(
                                "name" to it.name,
                                "role" to it.role.wire,
                                "bind" to it.bind,
                                "port" to it.port,
                                "trusted_peers" to it.trustedPeers,
                            )
                        },
            ),
        )

    fun create(
        installationId: UUID,
        generation: Long,
        platformOrigin: NormalizedOrigin,
        previewOrigin: NormalizedOrigin,
        customerOrigins: List<CustomerOriginEntry>,
        listeners: List<IngressListener>,
    ): PagesIngressConfig {
        val placeholder =
            PagesIngressConfig(
                installationId = installationId,
                generation = generation,
                platformOrigin = platformOrigin,
                previewOrigin = previewOrigin,
                customerOrigins = customerOrigins,
                listeners = listeners,
                digest = "0".repeat(SHA256_HEX_LENGTH),
            )
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encode(placeholder)))
        return placeholder.copy(digest = digest)
    }

    fun decode(bytes: ByteArray): PagesIngressConfig {
        val root = WitnessCoordinates.document(bytes)
        require(root.keys == ROOT_KEYS && root["format"] == FORMAT) { "Invalid pages-ingress.json schema" }
        val installationId = uuid(root, "installation_id")
        val generation = requireNotNull(root["generation"] as? Long)
        val platformOrigin = NormalizedOrigin.parse(requireNotNull(root["platform_origin"] as? String))
        val previewOrigin = NormalizedOrigin.parse(requireNotNull(root["preview_origin"] as? String))
        val customers =
            requireNotNull(root["customer_origins"] as? List<*>).map { item ->
                val map = requireNotNull(item as? Map<*, *>)
                require(map.keys == CUSTOMER_KEYS) { "Invalid customer_origins entry" }
                CustomerOriginEntry(
                    workspaceId = uuid(map, "workspace_id"),
                    siteId = uuid(map, "site_id"),
                    origin = NormalizedOrigin.parse(requireNotNull(map["origin"] as? String)),
                )
            }
        val listeners =
            requireNotNull(root["listeners"] as? List<*>).map { item ->
                val map = requireNotNull(item as? Map<*, *>)
                require(map.keys == LISTENER_KEYS) { "Invalid listener entry" }
                val peers = requireNotNull(map["trusted_peers"] as? List<*>).map { requireNotNull(it as? String) }
                IngressListener(
                    name = requireNotNull(map["name"] as? String),
                    role = IngressListener.ListenerRole.fromWire(requireNotNull(map["role"] as? String)),
                    bind = requireNotNull(map["bind"] as? String),
                    port = requireNotNull(map["port"] as? Long).toInt(),
                    trustedPeers = peers,
                )
            }
        val canonicalDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return PagesIngressConfig(installationId, generation, platformOrigin, previewOrigin, customers, listeners, canonicalDigest)
    }

    private fun uuid(
        map: Map<*, *>,
        key: String,
    ): UUID {
        val raw = requireNotNull(map[key] as? String)
        val parsed = UUID.fromString(raw)
        require(parsed.toString() == raw) { "Non-canonical UUID in $key" }
        return parsed
    }
}
