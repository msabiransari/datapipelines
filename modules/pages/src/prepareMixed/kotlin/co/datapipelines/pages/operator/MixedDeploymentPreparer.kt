package co.datapipelines.pages.operator

import co.datapipelines.pages.CustomerOriginEntry
import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.PagesIngressCodec
import co.datapipelines.pages.PagesIngressConfig
import co.datapipelines.pages.PreviewRecoveryCodec
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.RegistryCodec
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/**
 * Operator `prepare` and `--verify` routines for mixed-routing ingress, Caddy Host-allowlist config,
 * and Redis 7 hash-only ACL files (`pages-handoff`, `pages-recovery`) (#1353).
 */
object MixedDeploymentPreparer {
    const val HANDOFF_USER = "pages-handoff"
    const val RECOVERY_USER = "pages-recovery"

    data class PrepareRequest(
        val enrollmentFile: Path,
        val generation: Long,
        val platformOrigin: String,
        val previewOrigin: String,
        val customerOrigins: List<CustomerOriginEntry>,
        val listeners: List<IngressListener>,
        val outputDir: Path,
        val handoffPasswordFile: Path? = null,
        val recoveryPasswordFile: Path? = null,
        val upstreamAddress: String = "datapipelines:8080",
    )

    data class VerifyRequest(
        val ingressFile: Path,
        val enrollmentFile: Path? = null,
        val previewRecoveryFile: Path? = null,
        val caddyHostsFile: Path? = null,
        val redisAclFile: Path? = null,
        val handoffPasswordFile: Path? = null,
        val recoveryPasswordFile: Path? = null,
        val kubectlBin: Path? = null,
        val configMapName: String? = null,
        val configMapNamespace: String? = null,
        val caddyLiveConfigFile: Path? = null,
        val allowedBackends: List<String> = emptyList(),
        val peerEvidenceDir: Path? = null,
        val expectedPeers: List<String> = emptyList(),
        val collectedAfterMs: Long? = null,
        val expectedLimitsFile: Path? = null,
        val peerRecheckCmd: Path? = null,
    )

    data class PrepareResult(
        val config: PagesIngressConfig,
        val ingressFile: Path,
        val caddyHostsFile: Path,
        val redisAclFile: Path?,
    )

    fun prepare(request: PrepareRequest): PrepareResult {
        val record = RegistryCodec.decode(Files.readAllBytes(request.enrollmentFile))
        val platform = NormalizedOrigin.parse(request.platformOrigin)
        val preview = NormalizedOrigin.parse(request.previewOrigin)
        val config =
            PagesIngressCodec.create(
                installationId = record.installation,
                generation = request.generation,
                platformOrigin = platform,
                previewOrigin = preview,
                customerOrigins = request.customerOrigins,
                listeners = request.listeners,
            )
        Files.createDirectories(request.outputDir)
        val ingressBytes = PagesIngressCodec.encode(config)
        val ingressFile = request.outputDir.resolve("pages-ingress.json")
        atomicWrite(ingressFile, ingressBytes)
        atomicWrite(request.outputDir.resolve("pages-ingress.json.sha256"), "${config.digest}\n".toByteArray(Charsets.UTF_8))

        val caddyContent = renderCaddyHostAllowlist(config, request.upstreamAddress)
        val caddyFile = request.outputDir.resolve("caddy-hosts.conf")
        atomicWrite(caddyFile, caddyContent.toByteArray(Charsets.UTF_8))

        val aclFile =
            if (request.handoffPasswordFile != null && request.recoveryPasswordFile != null) {
                val acl = renderRedisAclFile(request.handoffPasswordFile, request.recoveryPasswordFile)
                val target = request.outputDir.resolve("pages-users.acl")
                atomicWrite(target, acl.toByteArray(Charsets.UTF_8))
                target
            } else {
                null
            }
        return PrepareResult(config, ingressFile, caddyFile, aclFile)
    }

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    fun verify(request: VerifyRequest): Pair<Boolean, String> {
        val config =
            runCatching { PagesIngressCodec.decode(Files.readAllBytes(request.ingressFile)) }.getOrElse {
                return false to "invalid_ingress_config"
            }
        verifyEnrollmentAndRecovery(config, request)?.let { return it }
        val peers = linkedMapOf<String, RunningPeer>()
        verifyEdgeAndPeers(config, request, peers)?.let { return it }
        if (request.redisAclFile != null) {
            if (request.handoffPasswordFile == null || request.recoveryPasswordFile == null) {
                return false to "missing_redis_password_files"
            }
            val expected = renderRedisAclFile(request.handoffPasswordFile, request.recoveryPasswordFile)
            val actual = Files.readString(request.redisAclFile, Charsets.UTF_8)
            if (actual != expected) return false to "redis_acl_mismatch"
        }
        request.peerRecheckCmd?.let { return MixedPeerVerifyChecks.recheck(it, peers) }
        return true to "verified"
    }

    @Suppress("ReturnCount")
    private fun verifyEnrollmentAndRecovery(
        config: PagesIngressConfig,
        request: VerifyRequest,
    ): Pair<Boolean, String>? {
        val enrollPath = request.enrollmentFile ?: return false to "missing_enrollment_file"
        val record =
            runCatching { RegistryCodec.decode(Files.readAllBytes(enrollPath)) }.getOrElse {
                return false to "invalid_enrollment"
            }
        if (record.phase != EnrollmentPhase.ACTIVE) return false to "enrollment_not_active"
        if (record.installation != config.installationId) return false to "installation_id_mismatch"
        if (!record.mixedRouting) return false to "enrollment_mixed_routing_disabled"
        request.previewRecoveryFile?.let { path ->
            val rec =
                runCatching { PreviewRecoveryCodec.decode(Files.readAllBytes(path)) }.getOrElse {
                    return false to "invalid_preview_recovery"
                }
            if (rec.installationId != config.installationId) return false to "recovery_installation_mismatch"
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun verifyEdgeAndPeers(
        config: PagesIngressConfig,
        request: VerifyRequest,
        admitted: MutableMap<String, RunningPeer>,
    ): Pair<Boolean, String>? {
        if ((request.kubectlBin == null) != (request.configMapName == null)) {
            return false to "incomplete_configmap_options"
        }
        if (request.kubectlBin != null && request.configMapName != null) {
            val cm = MixedVerifyChecks.verifyConfigMap(config, request.kubectlBin, request.configMapName, request.configMapNamespace)
            if (!cm.first) return cm
        }
        if (request.allowedBackends.isEmpty() || request.allowedBackends.any { it.isBlank() }) {
            return false to "missing_allowed_backend"
        }
        val collectedAfterMs = request.collectedAfterMs?.takeIf { it > 0L } ?: return false to "missing_collected_after_ms"
        val pending = mutableListOf<String>()
        request.caddyHostsFile?.let { path ->
            val hosts = MixedVerifyChecks.verifyCaddyHosts(config, path, request.allowedBackends, pending)
            if (!hosts.first) return hosts
        }
        val livePath = request.caddyLiveConfigFile ?: return false to "missing_caddy_live_config"
        val live = MixedVerifyChecks.verifyLiveCaddyConfig(config, livePath, request.allowedBackends, collectedAfterMs, pending)
        if (!live.first) return live
        val peers =
            MixedPeerVerifyChecks.verifyPeerEvidence(
                config = config,
                peerEvidenceDir = request.peerEvidenceDir,
                expectedPeers = request.expectedPeers,
                allowedBackends = request.allowedBackends,
                collectedAfterMs = collectedAfterMs,
                expectedLimitsFile = request.expectedLimitsFile,
                admitted = admitted,
            )
        if (!peers.first) return peers
        return pending.firstOrNull()?.let { false to it }
    }

    /**
     * Generates a Redis 7 ACL file using `#<sha256>` password hashes only (never plaintext).
     *
     * - `pages-handoff`: `EVALSHA` only (NO `EVAL`, NO `SCRIPT LOAD`), read-only admission marker (`%R~dp:pages:pv:gen:*`),
     *   read-write token and cookie keys (`%RW~dp:pages:pv:tok:*`, `%RW~dp:pages:pv:ck:*`), plus `+ping`, `+role`, `+info`.
     * - `pages-recovery`: `+script|load`, `+scan`, `+del`, `+get`, `+set`, `+ping`, `+role`, `+info` scoped to `~dp:pages:pv:*`.
     */
    fun renderRedisAclFile(
        handoffPasswordFile: Path,
        recoveryPasswordFile: Path,
    ): String {
        val handoffHash = sha256Password(handoffPasswordFile)
        val recoveryHash = sha256Password(recoveryPasswordFile)
        return buildString {
            append("user $HANDOFF_USER on #$handoffHash ")
            append("%R~dp:pages:pv:gen:* %RW~dp:pages:pv:tok:* %RW~dp:pages:pv:ck:* ")
            appendLine("-@all +evalsha +get +set +del +pexpire +pttl +exists +ping +role +info")
            append("user $RECOVERY_USER on #$recoveryHash ")
            append("~dp:pages:pv:* ")
            appendLine("-@all +script|load +scan +del +get +set +ping +role +info")
        }
    }

    /** Renders Host-allowlisting Caddy site blocks strictly matching [config.activeAuthorities]. */
    fun renderCaddyHostAllowlist(
        config: PagesIngressConfig,
        upstreamAddress: String,
    ): String =
        buildString {
            appendLine("# Generated by prepare-mixed (generation=${config.generation} digest=${config.digest})")
            val marker = "generation=${config.generation};digest=${config.digest}"
            val hosts =
                config
                    .activeAuthorities()
                    .map { it.substringBefore(':') }
                    .distinct()
                    .sorted()
            for (host in hosts) {
                appendLine("$host {")
                appendLine("    tls internal")
                appendLine("""    vars dp_pages_marker "$marker"""")
                appendLine("    reverse_proxy $upstreamAddress {")
                appendLine("        header_up Host {http.request.hostport}")
                appendLine("        header_up -X-Forwarded-Host")
                appendLine("        header_up -Forwarded")
                appendLine("    }")
                appendLine("}")
            }
        }

    private fun sha256Password(file: Path): String {
        val raw = Files.readString(file, Charsets.UTF_8).trimEnd('\r', '\n')
        require(raw.isNotEmpty()) { "Password file is empty: $file" }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)))
    }
}

internal fun atomicWrite(
    target: Path,
    bytes: ByteArray,
) {
    val parent = requireNotNull(target.toAbsolutePath().parent) { "Target has no parent directory: $target" }
    Files.createDirectories(parent)
    val temp = Files.createTempFile(parent, ".${target.fileName}.", ".tmp")
    try {
        FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
            channel.write(java.nio.ByteBuffer.wrap(bytes))
            channel.force(true)
        }
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temp)
    }
}
