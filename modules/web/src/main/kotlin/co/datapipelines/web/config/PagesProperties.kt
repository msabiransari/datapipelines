package co.datapipelines.web.config

import co.datapipelines.application.pages.PagesReadLimits
import co.datapipelines.application.pages.SitemapLimits
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.RenderRequest
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessTarget
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.core.env.Environment
import java.nio.file.Path
import java.util.UUID

/** Private design, delivery, admission, sitemap, and mixed-routing configuration (B §4, configuration.md §3.38). */
@ConfigurationProperties(prefix = "datapipelines.pages")
data class PagesProperties(
    val maxComponents: Long = LimitSetting.MAX_COMPONENTS.ceiling,
    val maxBindings: Long = LimitSetting.MAX_BINDINGS.ceiling,
    val maxRows: Long = LimitSetting.MAX_ROWS.ceiling,
    val maxDesignBytes: Long = LimitSetting.MAX_DESIGN_BYTES.ceiling,
    val maxProjectedBytes: Long = LimitSetting.MAX_PROJECTED_BYTES.ceiling,
    val maxResponseBytes: Long = RenderRequest.MAX_RESPONSE_BYTES,
    val deadlineMs: Long = MAX_DEADLINE_MS,
    val connectionLimit: Long = MAX_CONNECTION_LIMIT,
    val maxSourceBytes: Long = MAX_SOURCE_BYTES,
    val parallelBindings: Int = MAX_PARALLEL_BINDINGS,
    val clientReadsPerMinute: Int = MAX_CLIENT_READS_PER_MINUTE,
    val siteReadsPerMinute: Int = MAX_SITE_READS_PER_MINUTE,
    val siteConcurrency: Int = MAX_SITE_CONCURRENCY,
    val installationConcurrency: Int = MAX_INSTALLATION_CONCURRENCY,
    val sitemapMaxUrls: Int = MAX_SITEMAP_URLS,
    val sitemapMaxBytes: Long = MAX_SITEMAP_BYTES,
    val sitemapDeadlineMs: Long = MAX_SITEMAP_DEADLINE_MS,
    val previewOrigin: String? = null,
    val ingressListeners: String? = null,
    val installationId: String? = null,
    val witnessTarget: String? = null,
    val enrollmentFile: String? = null,
) {
    fun enrollment(): EnrollmentPins? {
        val pins = listOf(installationId, witnessTarget, enrollmentFile)
        if (pins.all { it.isNullOrBlank() }) return null
        require(pins.none { it.isNullOrBlank() })
        val id = UUID.fromString(installationId)
        require(id.toString() == installationId)
        val target = WitnessCoordinates.protectedTarget(WitnessCoordinates.document(checkNotNull(witnessTarget).toByteArray()))
        val file = Path.of(checkNotNull(enrollmentFile))
        require(file.isAbsolute && file.parent != null && file.normalize() == file && file.toString() == enrollmentFile)
        return EnrollmentPins(id, target, file)
    }

    /** Normalized configured preview origin, or null when unset/blank. */
    fun normalizedPreviewOrigin(): NormalizedOrigin? = previewOrigin?.trim()?.takeIf { it.isNotEmpty() }?.let { NormalizedOrigin.parse(it) }

    /** Parsed ingress listener declarations, or empty when unset/blank. */
    fun parsedIngressListeners(): List<IngressListener> = parseListeners(ingressListeners)

    internal fun designLimits() =
        DesignLimits(
            maxComponents = maxComponents,
            maxBindings = maxBindings,
            maxRows = maxRows,
            maxDesignBytes = maxDesignBytes,
            maxProjectedBytes = maxProjectedBytes,
        )

    internal fun readLimits() =
        PagesReadLimits(
            maxSourceBytes = maxSourceBytes,
            maxProjectedBytes = maxProjectedBytes,
            maxRows = maxRows.toInt(),
            parallelBindings = parallelBindings,
            deadlineMs = deadlineMs,
        )

    internal fun sitemapLimits() =
        SitemapLimits(
            maxUrls = sitemapMaxUrls,
            maxBytes = sitemapMaxBytes,
            deadlineMs = sitemapDeadlineMs,
        )

    override fun toString(): String = "PagesProperties"

    companion object {
        private const val MAX_DEADLINE_MS = 3_000L
        const val MAX_CONNECTION_LIMIT = 24L
        const val MAX_SOURCE_BYTES = 2_097_152L
        const val MAX_PARALLEL_BINDINGS = 2
        const val MAX_CLIENT_READS_PER_MINUTE = 60
        const val MAX_SITE_READS_PER_MINUTE = 600
        const val MAX_SITE_CONCURRENCY = 8
        const val MAX_INSTALLATION_CONCURRENCY = 32
        const val MAX_SITEMAP_URLS = 10_000
        const val MAX_SITEMAP_BYTES = 1_048_576L
        const val MAX_SITEMAP_DEADLINE_MS = 3_000L
        private const val LISTENER_MIN_PARTS = 4
        private const val LISTENER_PEERS_PARTS = 5
        private const val IDX_ROLE = 1
        private const val IDX_BIND = 2
        private const val IDX_PORT = 3
        private const val IDX_PEERS = 4

        private val ceilings =
            LimitSetting.entries.associate { it.key to it.ceiling } +
                mapOf(
                    "max-response-bytes" to RenderRequest.MAX_RESPONSE_BYTES,
                    "deadline-ms" to MAX_DEADLINE_MS,
                    "connection-limit" to MAX_CONNECTION_LIMIT,
                    "max-source-bytes" to MAX_SOURCE_BYTES,
                    "parallel-bindings" to MAX_PARALLEL_BINDINGS.toLong(),
                    "client-reads-per-minute" to MAX_CLIENT_READS_PER_MINUTE.toLong(),
                    "site-reads-per-minute" to MAX_SITE_READS_PER_MINUTE.toLong(),
                    "site-concurrency" to MAX_SITE_CONCURRENCY.toLong(),
                    "installation-concurrency" to MAX_INSTALLATION_CONCURRENCY.toLong(),
                    "sitemap-max-urls" to MAX_SITEMAP_URLS.toLong(),
                    "sitemap-max-bytes" to MAX_SITEMAP_BYTES,
                    "sitemap-deadline-ms" to MAX_SITEMAP_DEADLINE_MS,
                )

        /** App validates the raw keys before migration, including values that cannot bind to Long or invalid origins/listeners. */
        fun violations(environment: Environment): List<String> {
            val issues = mutableListOf<String>()
            for ((suffix, ceiling) in ceilings) {
                val key = "datapipelines.pages.$suffix"
                val raw = environment.getProperty(key) ?: continue
                val value = raw.toLongOrNull()
                if (value == null || value !in 1..ceiling) {
                    issues += "$key must be an integer in 1..$ceiling."
                }
            }
            validatePreviewOrigin(environment, issues)
            validateIngressListeners(environment, issues)
            return issues
        }

        private fun validatePreviewOrigin(
            environment: Environment,
            issues: MutableList<String>,
        ) {
            val key = "datapipelines.pages.preview-origin"
            val raw = environment.getProperty(key)?.takeIf { it.isNotBlank() } ?: return
            val parsed = runCatching { NormalizedOrigin.parse(raw) }.getOrNull()
            if (parsed == null) {
                issues += "$key must be a normalized http:// or https:// origin with no path, query, fragment, or userinfo."
            } else if (parsed.scheme == "http" && !parsed.isLoopback) {
                issues += "$key must use https:// for non-loopback origins."
            }
        }

        private fun validateIngressListeners(
            environment: Environment,
            issues: MutableList<String>,
        ) {
            val key = "datapipelines.pages.ingress-listeners"
            val raw = environment.getProperty(key)?.takeIf { it.isNotBlank() } ?: return
            if (runCatching { parseListeners(raw) }.isFailure) {
                issues += "$key must contain valid listener specifications (name|external|bind|port[|peer1,peer2])."
            }
        }

        fun parseListeners(raw: String?): List<IngressListener> {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return emptyList()
            val listeners =
                trimmed.split(';').filter { it.isNotBlank() }.map { spec ->
                    val parts = spec.trim().split('|')
                    require(parts.size >= LISTENER_MIN_PARTS) { "Invalid ingress listener spec" }
                    val peers =
                        if (parts.size >= LISTENER_PEERS_PARTS && parts[IDX_PEERS].isNotBlank()) {
                            parts[IDX_PEERS].split(',').map(String::trim)
                        } else {
                            emptyList()
                        }
                    IngressListener(
                        name = parts[0].trim(),
                        role = IngressListener.ListenerRole.fromWire(parts[IDX_ROLE].trim()),
                        bind = parts[IDX_BIND].trim(),
                        port = parts[IDX_PORT].trim().toInt(),
                        trustedPeers = peers,
                    )
                }
            require(listeners.map { it.name }.distinct().size == listeners.size) { "Duplicate listener name" }
            return listeners
        }
    }
}

/** Typed deployment coordinates. Only the operator can publish the enrollment file. */
class EnrollmentPins(
    val installation: UUID,
    val target: WitnessTarget,
    val file: Path,
)
