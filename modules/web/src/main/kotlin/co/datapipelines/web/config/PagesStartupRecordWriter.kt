package co.datapipelines.web.config

import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.PagesIngressConfig
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Writes the bounded post-validation mixed-delivery startup record (B 217, I 171, #1353-r3.2) once the
 * embedded servlet web server has initialized and bound its listener port.
 */
internal object PagesStartupRecordWriter {
    private const val RECORD_FORMAT = 1
    private const val MAX_RECORD_BYTES = 16_384
    private val MAPPER = ObjectMapper()

    @Suppress("LongParameterList")
    fun writeIfConfigured(
        targetPath: String?,
        instanceId: UUID,
        startedAtMs: Long,
        ingress: PagesIngressConfig,
        configuredListeners: List<IngressListener>,
        resolvedListeners: List<IngressListener>,
        podIp: String?,
        boundPort: Int,
        properties: PagesProperties,
    ) {
        val rawPath = targetPath?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val record =
            linkedMapOf<String, Any?>(
                "format" to RECORD_FORMAT,
                "instance_id" to instanceId.toString(),
                "started_at_ms" to startedAtMs,
                "installation_id" to ingress.installationId.toString(),
                "ingress_generation" to ingress.generation,
                "ingress_digest" to ingress.digest,
                "platform_origin" to ingress.platformOrigin.url,
                "preview_origin" to ingress.previewOrigin.url,
                "customer_origins" to ingress.customerOrigins.map { it.origin.url }.sorted(),
                "configured_listeners" to configuredListeners.map(::encodeListener),
                "resolved_listeners" to resolvedListeners.map(::encodeListener),
                "pod_ip" to podIp?.trim()?.takeIf { it.isNotEmpty() },
                "bound_port" to boundPort,
                "limits" to encodeLimits(properties),
            )
        val bytes = MAPPER.writeValueAsBytes(record)
        check(bytes.size <= MAX_RECORD_BYTES) { "Pages startup record exceeded $MAX_RECORD_BYTES bytes (${bytes.size})" }
        atomicWrite(Path.of(rawPath), bytes)
    }

    fun formatListenersForLog(listeners: List<IngressListener>): String =
        listeners.joinToString(";") { listener ->
            val peers = listener.trustedPeers.joinToString(",")
            "${listener.name}|${listener.role.wire}|${listener.bind}|${listener.port}|$peers"
        }

    private fun encodeListener(listener: IngressListener): Map<String, Any> =
        linkedMapOf(
            "name" to listener.name,
            "role" to listener.role.wire,
            "bind" to listener.bind,
            "port" to listener.port,
            "trusted_peers" to listener.trustedPeers,
        )

    private fun encodeLimits(properties: PagesProperties): Map<String, Long> =
        linkedMapOf(
            "max_components" to properties.maxComponents,
            "max_bindings" to properties.maxBindings,
            "max_rows" to properties.maxRows,
            "max_design_bytes" to properties.maxDesignBytes,
            "max_source_bytes" to properties.maxSourceBytes,
            "max_projected_bytes" to properties.maxProjectedBytes,
            "max_response_bytes" to properties.maxResponseBytes,
            "deadline_ms" to properties.deadlineMs,
            "parallel_bindings" to properties.parallelBindings.toLong(),
        )

    private fun atomicWrite(
        target: Path,
        bytes: ByteArray,
    ) {
        val parent = requireNotNull(target.toAbsolutePath().parent) { "Target has no parent directory: $target" }
        Files.createDirectories(parent)
        val temp = Files.createTempFile(parent, ".${target.fileName}.", ".tmp")
        try {
            FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                ch.write(ByteBuffer.wrap(bytes))
                ch.force(true)
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
