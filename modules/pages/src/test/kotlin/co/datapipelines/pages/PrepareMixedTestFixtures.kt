package co.datapipelines.pages

import co.datapipelines.pages.operator.PrepareMixedMain
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.WitnessLocation
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Shared fixture builders for [PrepareMixedPackagingTest].
 */
internal object PrepareMixedTestFixtures {
    @Suppress("LongParameterList")
    fun runVerify(
        ingressFile: Path,
        enrollmentFile: Path,
        caddyFile: Path?,
        liveJson: Path?,
        allowedBackend: String?,
        peerEvidenceDir: Path?,
        expectedPeer: String?,
        collectedAfterMs: Long?,
    ): Int {
        val args =
            buildList {
                add("--verify")
                add("--expected-limits-file")
                add(expectedLimits(ingressFile.parent).toString())
                add("--ingress-file")
                add(ingressFile.toString())
                add("--enrollment-file")
                add(enrollmentFile.toString())
                if (caddyFile != null) {
                    add("--caddy-hosts-file")
                    add(caddyFile.toString())
                }
                if (liveJson != null) {
                    add("--caddy-live-config-file")
                    add(liveJson.toString())
                }
                if (allowedBackend != null) {
                    add("--allowed-backend")
                    add(allowedBackend)
                }
                if (peerEvidenceDir != null) {
                    add("--peer-evidence-dir")
                    add(peerEvidenceDir.toString())
                }
                if (expectedPeer != null) {
                    add("--expected-peer")
                    add(expectedPeer)
                }
                if (collectedAfterMs != null) {
                    add("--collected-after-ms")
                    add(collectedAfterMs.toString())
                }
            }
        return PrepareMixedMain.run(args.toTypedArray())
    }

    fun writeLiveCaddyFixture(
        target: Path,
        config: PagesIngressConfig,
        upstream: String,
        collectedAtMs: Long,
        includeMarker: Boolean,
    ): Path {
        val marker = "generation=${config.generation};digest=${config.digest}"
        val hosts =
            config
                .activeAuthorities()
                .map { it.substringBefore(':') }
                .distinct()
                .sorted()
        val routes =
            hosts.joinToString(",") { host ->
                val varsHandler = if (includeMarker) """{"handler":"vars","dp_pages_marker":"$marker"},""" else ""
                """{"match":[{"host":["$host"]}],"handle":[$varsHandler{"handler":"reverse_proxy","upstreams":[{"dial":"$upstream"}]}]}"""
            }
        val json = """{"collected_at_ms":$collectedAtMs,"config":{"apps":{"http":{"servers":{"srv0":{"routes":[$routes]}}}}}}"""
        Files.writeString(target, json)
        return target
    }

    @Suppress("LongParameterList")
    fun writePeerEvidenceFixture(
        dir: Path,
        peerId: String,
        config: PagesIngressConfig,
        destination: String,
        podIp: String?,
        collectedAtMs: Long,
        ready: Boolean = true,
        overrideConfiguredListeners: List<IngressListener>? = null,
        overrideResolvedListeners: List<IngressListener>? = null,
    ): Path {
        val instanceId = UUID.randomUUID().toString()
        val configured = overrideConfiguredListeners ?: config.listeners
        val resolved =
            overrideResolvedListeners ?: resolveListenersForPodIp(configured, podIp)
        val customers =
            config.customerOrigins
                .map { it.origin.url }
                .sorted()
                .joinToString(",", "[", "]") { """"$it"""" }
        val podIpJson = if (podIp != null) """"$podIp"""" else "null"
        val json =
            """
            {
              "format": 1,
              "peer_id": "$peerId",
              "collected_at_ms": $collectedAtMs,
              "startup": {
                "format": 1,
                "instance_id": "$instanceId",
                "started_at_ms": ${collectedAtMs - 100L},
                "installation_id": "${config.installationId}",
                "ingress_generation": ${config.generation},
                "ingress_digest": "${config.digest}",
                "platform_origin": "${config.platformOrigin.url}",
                "preview_origin": "${config.previewOrigin.url}",
                "customer_origins": $customers,
                "configured_listeners": ${encodeListeners(configured)},
                "resolved_listeners": ${encodeListeners(resolved)},
                "pod_ip": $podIpJson,
                "bound_port": ${destination.substringAfterLast(':')},
                "limits": ${defaultLimitsJson()}
              },
              "observed": {
                "process_instance_id": "$instanceId",
                "ready": $ready,
                "destination": "$destination"
              },
              "rechecked": {
                "rechecked_at_ms": $collectedAtMs,
                "process_instance_id": "$instanceId",
                "ready": $ready,
                "destination": "$destination"
              }
            }
            """.trimIndent()
        val file = dir.resolve("$peerId.json")
        Files.writeString(file, json)
        return file
    }

    private fun resolveListenersForPodIp(
        configured: List<IngressListener>,
        podIp: String?,
    ): List<IngressListener> =
        configured.map { l ->
            if (podIp != null && (l.bind.contains("\$(DP_PAGES_POD_IP)") || l.bind.contains("\${DP_PAGES_POD_IP}"))) {
                l.copy(bind = l.bind.replace("\$(DP_PAGES_POD_IP)", podIp).replace("\${DP_PAGES_POD_IP}", podIp))
            } else {
                l
            }
        }

    private fun encodeListeners(list: List<IngressListener>): String =
        list.joinToString(",", "[", "]") { l ->
            val peers = l.trustedPeers.joinToString(",", "[", "]") { """"$it"""" }
            """{"name":"${l.name}","role":"${l.role.wire}","bind":"${l.bind}","port":${l.port},"trusted_peers":$peers}"""
        }

    fun expectedLimits(directory: Path): Path = Files.writeString(directory.resolve("intended-limits.json"), defaultLimitsJson())

    private fun defaultLimitsJson(): String =
        """
        {
          "max_components": ${LimitSetting.MAX_COMPONENTS.ceiling},
          "max_bindings": ${LimitSetting.MAX_BINDINGS.ceiling},
          "max_rows": ${LimitSetting.MAX_ROWS.ceiling},
          "max_design_bytes": ${LimitSetting.MAX_DESIGN_BYTES.ceiling},
          "max_source_bytes": 2097152,
          "max_projected_bytes": ${LimitSetting.MAX_PROJECTED_BYTES.ceiling},
          "max_response_bytes": ${RenderRequest.MAX_RESPONSE_BYTES},
          "deadline_ms": 3000,
          "parallel_bindings": 2
        }
        """.trimIndent()

    fun writeActiveEnrollment(
        dir: Path,
        inst: UUID,
    ): Path {
        val witnessDir = dir.resolve("witness").also { Files.createDirectories(it) }
        val file = dir.resolve("enrollment.json")
        val record =
            EnrollmentRecord(
                generation = 1L,
                installation = inst,
                phase = EnrollmentPhase.ACTIVE,
                mixedRouting = true,
                witness = WitnessLocation.Directory(witnessDir),
                reservations = emptyMap(),
                retirements = emptyList(),
            )
        Files.write(file, RegistryCodec.encode(record))
        return file
    }

    fun prepareMixedVerifyArgs(
        enrollmentFile: Path,
        outDir: Path,
    ): Array<String> =
        arrayOf(
            "prepare",
            "--enrollment-file",
            enrollmentFile.toString(),
            "--generation",
            "1",
            "--platform-origin",
            "https://app.example.test",
            "--preview-origin",
            "https://preview.example.test",
            "--customer",
            "${UUID.randomUUID()}|${UUID.randomUUID()}|https://customer.example.test",
            "--listener",
            "probe|probe|\$(DP_PAGES_POD_IP)|8080|10.244.0.0/16",
            "--listener",
            "external|external|0.0.0.0|8080|10.96.0.0/16",
            "--upstream",
            "10.0.0.5:8080",
            "--output-dir",
            outDir.toString(),
        )
}
