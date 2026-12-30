package co.datapipelines.integration

import co.datapipelines.pages.PagesIngressCodec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.yaml.snakeyaml.Yaml
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Rendered Helm release verification for DP Pages mixed delivery and fleet admission (#1353).
 *
 * Executed by `scripts/helm-check.sh` in its packaged-renderer leg via
 * `:tests:integration-tests:pagesHelmTest --rerun -Pdp.pages.helmRender=<render>`.
 * Fails closed when the render file or packaged `prepare-mixed` distribution is absent.
 */
class PagesHelmDeliveryTest {
    @Test
    fun `rendered Helm release projects mixed ingress ConfigMap, Downward podIP, handoff secret, and app-port probes`() {
        val renderPath = requireRenderPath()
        val docs = parseYamlDocuments(renderPath)

        val configMap =
            docs.single {
                it["kind"] == "ConfigMap" &&
                    (it["metadata"] as? Map<*, *>)?.get("name") == "dp-datapipelines-pages-ingress"
            }
        val annotations = ((configMap["metadata"] as Map<*, *>)["annotations"] as Map<*, *>)
        annotations["datapipelines.co/pages-mixed-routing"] shouldBe "true"
        val ingressJson = ((configMap["data"] as Map<*, *>)["pages-ingress.json"] as String).trim()
        val parsedIngress = PagesIngressCodec.decode(ingressJson.toByteArray(Charsets.UTF_8))
        parsedIngress.activeAuthorities() shouldContain "site.example.test"
        parsedIngress.listeners.single { it.name == "probe" }.bind shouldBe "\$(DP_PAGES_POD_IP)"

        val deployment =
            docs.single {
                it["kind"] == "Deployment" &&
                    (it["metadata"] as? Map<*, *>)?.get("name") == "dp-datapipelines"
            }
        val podSpec = ((deployment["spec"] as Map<*, *>)["template"] as Map<*, *>)["spec"] as Map<*, *>

        @Suppress("UNCHECKED_CAST")
        val containers = podSpec["containers"] as List<Map<String, Any?>>
        val app = containers.single { it["name"] == "datapipelines" }

        @Suppress("UNCHECKED_CAST")
        val envs = (app["env"] as List<Map<String, Any?>>).associateBy { it["name"] as String }
        envs.getValue("DP_PAGES_INGRESS_FILE")["value"] shouldBe "/run/pages-ingress/pages-ingress.json"
        envs.getValue("DP_PAGES_HANDOFF_PASSWORD_FILE")["value"] shouldBe "/run/secrets/dp-pages/preview-handoff/password"
        envs.getValue("DP_PAGES_PREVIEW_RECOVERY_FILE")["value"] shouldBe "/run/pages-preview-recovery/preview-recovery.json"
        val podIpRef = ((envs.getValue("DP_PAGES_POD_IP")["valueFrom"] as Map<*, *>)["fieldRef"] as Map<*, *>)["fieldPath"]
        podIpRef shouldBe "status.podIP"
        (envs.getValue("DATAPIPELINES_PAGES_INGRESS_LISTENERS")["value"] as String) shouldContain "\$(DP_PAGES_POD_IP)"
        envs.getValue("DATAPIPELINES_PAGES_SITE_CONCURRENCY")["value"] shouldBe "6"
        envs.getValue("DATAPIPELINES_PAGES_PREVIEW_ORIGIN")["value"] shouldBe "https://preview.example.test"

        @Suppress("UNCHECKED_CAST")
        val mounts = (app["volumeMounts"] as List<Map<String, Any?>>).associateBy { it["name"] as String }
        val ingressMount = mounts.getValue("pages-ingress")
        ingressMount["mountPath"] shouldBe "/run/pages-ingress"
        ingressMount["readOnly"] shouldBe true
        ingressMount.containsKey("subPath") shouldBe false

        val readiness = ((app["readinessProbe"] as Map<*, *>)["httpGet"] as Map<*, *>)
        val liveness = ((app["livenessProbe"] as Map<*, *>)["httpGet"] as Map<*, *>)
        readiness["path"] shouldBe "/ready"
        liveness["path"] shouldBe "/health"
    }

    @Test
    fun `packaged prepare-mixed --verify-fleet enforces all four replacement cases including P2 valid-pair history on rendered Helm`(
        @TempDir tempDir: Path,
    ) {
        requireRenderPath()
        val distDir = requirePrepareMixedDist()
        val bootJar = requireBootJar()
        val fleetFile = tempDir.resolve("fleet.json")

        val enrolledHistory = tempDir.resolve("history-enrolled.json")
        Files.writeString(enrolledHistory, """{"enrolled_history":true}""")
        val virginHistory = tempDir.resolve("history-virgin.json")
        Files.writeString(virginHistory, """{"enrolled_history":false}""")

        // 1. Single-build virgin stock control with fleet pair omitted -> admitted (exit 0) and emits canonical fleet.json.
        val virginStock =
            runPrepareMixed(
                distDir,
                tempDir,
                "--verify-fleet",
                "--archive",
                bootJar.toString(),
                "--history-snapshot",
                virginHistory.toString(),
                "--output",
                fleetFile.toString(),
            )
        virginStock.exitCode shouldBe 0
        val fleetSha = sha256Hex(Files.readAllBytes(fleetFile))

        // 2. Missing fleet pair on an enrolled proposal / multi-build proposal -> refused before admission.
        val enrolledMissingPair =
            runPrepareMixed(
                distDir,
                tempDir,
                "--verify-fleet",
                "--archive",
                bootJar.toString(),
                "--admission-mode",
                "enrolled",
                "--has-enrollment-pins",
                "true",
                "--has-enrollment-mount",
                "true",
                "--history-snapshot",
                enrolledHistory.toString(),
            )
        enrolledMissingPair.exitCode shouldBe 1
        enrolledMissingPair.combinedOutput shouldContain "enrolled_requires_fleet_pair"

        val multiMissingPair =
            runPrepareMixed(
                distDir,
                tempDir,
                "--verify-fleet",
                "--archive",
                bootJar.toString(),
                "--archive",
                bootJar.toString(),
                "--history-snapshot",
                virginHistory.toString(),
            )
        multiMissingPair.exitCode shouldBe 1
        multiMissingPair.combinedOutput shouldContain "multi_build_requires_fleet_pair"

        // 3. P2 valid-pair deployment-history case (1348-r4-2 R6-2):
        //    Held fixed: proposed bootJar, VALID fleet file + matching independent SHA-256, zero operational rows,
        //    stock-profile proposal omitting enrollment pins/mount — once with admissionMode absent, once with stock.
        //    Refusal arm: authoritative history = enrolled -> exit 1 naming enrolled_history_refuses_stock.
        for (modeArgs in listOf(emptyList(), listOf("--admission-mode", "stock"))) {
            val enrolledRefusal =
                runPrepareMixed(
                    distDir,
                    tempDir,
                    *(
                        listOf(
                            "--verify-fleet",
                            "--archive",
                            bootJar.toString(),
                            "--fleet-file",
                            fleetFile.toString(),
                            "--fleet-sha256",
                            fleetSha,
                            "--history-snapshot",
                            enrolledHistory.toString(),
                        ) + modeArgs
                    ).toTypedArray(),
                )
            enrolledRefusal.exitCode shouldBe 1
            enrolledRefusal.combinedOutput shouldContain "enrolled_history_refuses_stock"
            enrolledRefusal.combinedOutput shouldNotContain "fleet_capabilities_mismatch"

            // Control arm: identical proposal with authoritative history = virgin stock -> exit 0.
            val virginControl =
                runPrepareMixed(
                    distDir,
                    tempDir,
                    *(
                        listOf(
                            "--verify-fleet",
                            "--archive",
                            bootJar.toString(),
                            "--fleet-file",
                            fleetFile.toString(),
                            "--fleet-sha256",
                            fleetSha,
                            "--history-snapshot",
                            virginHistory.toString(),
                        ) + modeArgs
                    ).toTypedArray(),
                )
            virginControl.exitCode shouldBe 0
        }

        // 4. Staged fleet tampering (valid digest for wrong intersection content) -> refused before admission.
        val wrongFleet = tempDir.resolve("wrong-fleet.json")
        val wrongBytes = """{"catalogIds":[],"schemas":{},"writers":{}}""".toByteArray(Charsets.UTF_8)
        Files.write(wrongFleet, wrongBytes)
        val wrongContent =
            runPrepareMixed(
                distDir,
                tempDir,
                "--verify-fleet",
                "--archive",
                bootJar.toString(),
                "--fleet-file",
                wrongFleet.toString(),
                "--fleet-sha256",
                sha256Hex(wrongBytes),
                "--admission-mode",
                "enrolled",
                "--has-enrollment-pins",
                "true",
                "--has-enrollment-mount",
                "true",
                "--history-snapshot",
                enrolledHistory.toString(),
            )
        wrongContent.exitCode shouldBe 1
        wrongContent.combinedOutput shouldContain "fleet_capabilities_mismatch"
    }

    @Test
    fun `packaged prepare-mixed --verify checks rendered Helm ConfigMap against staged ingress and refuses drift`(
        @TempDir tempDir: Path,
    ) {
        val renderPath = requireRenderPath()
        val distDir = requirePrepareMixedDist()
        val docs = parseYamlDocuments(renderPath)
        val configMap =
            docs.single {
                it["kind"] == "ConfigMap" &&
                    (it["metadata"] as? Map<*, *>)?.get("name") == "dp-datapipelines-pages-ingress"
            }
        val renderedJson = ((configMap["data"] as Map<*, *>)["pages-ingress.json"] as String)
        val instId = UUID.randomUUID()
        val witnessDir = Files.createDirectories(tempDir.resolve("witness"))
        val enrollmentFile = tempDir.resolve("enrollment.json")
        val enrollmentBytes =
            """{"format":2,"generation":1,"installation_id":"$instId","mixed_routing":true,"reservations":[],"retirements":[],"state":"active","witness_target":{"kind":"directory","path":"${witnessDir.toAbsolutePath()}"}}"""
                .toByteArray(Charsets.UTF_8)
        Files.write(enrollmentFile, enrollmentBytes)
        val outDir = tempDir.resolve("prepared")

        // Prepare valid artifacts and verify them cleanly.
        val prep =
            runPrepareMixed(
                distDir,
                tempDir,
                "prepare",
                "--enrollment-file",
                enrollmentFile.toString(),
                "--generation",
                "1",
                "--platform-origin",
                "https://platform.example.test",
                "--preview-origin",
                "https://preview.example.test",
                "--customer",
                "${UUID.randomUUID()}|${UUID.randomUUID()}|https://site.example.test",
                "--listener",
                "probe|probe|127.0.0.1|8080|127.0.0.1/32",
                "--listener",
                "external|external|0.0.0.0|8080|10.0.0.0/8",
                "--output-dir",
                outDir.toString(),
            )
        prep.exitCode shouldBe 0
        val ingressPath = outDir.resolve("pages-ingress.json")
        val caddyHostsPath = outDir.resolve("caddy-hosts.conf")
        val preparedBytes = Files.readAllBytes(ingressPath)
        val preparedConfig = PagesIngressCodec.decode(preparedBytes)
        val collectedAfterMs = System.currentTimeMillis()
        val backend = "datapipelines:8080"
        val liveCaddyJson = writeCase3LiveCaddyFixture(tempDir.resolve("case3-live-caddy.json"), preparedConfig, backend, collectedAfterMs)
        val peerDir = Files.createDirectories(tempDir.resolve("case3-peers"))
        writeCase3PeerFixture(peerDir, "dp-datapipelines-0", preparedConfig, backend, collectedAfterMs)
        val matchingKubectl = writeCase3KubectlStandIn(tempDir.resolve("kubectl-ok"), preparedBytes.toString(Charsets.UTF_8))

        // Negative control: original incomplete local-only --verify arguments MUST fail closed.
        val incompleteLocalOnly =
            runPrepareMixed(
                distDir,
                tempDir,
                "--verify",
                "--ingress-file",
                ingressPath.toString(),
                "--enrollment-file",
                enrollmentFile.toString(),
                "--caddy-hosts-file",
                caddyHostsPath.toString(),
            )
        incompleteLocalOnly.exitCode shouldBe 1

        val intended = tempDir.resolve("case3-limits.json")
        val evidence = Files.readString(peerDir.resolve("dp-datapipelines-0.json"))
        Files.writeString(intended, evidence.substringAfter("\"limits\": ").substringBefore("}") + "}")
        val fullVerifyArgs =
            arrayOf(
                "--verify",
                "--ingress-file",
                ingressPath.toString(),
                "--enrollment-file",
                enrollmentFile.toString(),
                "--kubectl-bin",
                matchingKubectl.toString(),
                "--configmap-name",
                "dp-datapipelines-pages-ingress",
                "--caddy-hosts-file",
                caddyHostsPath.toString(),
                "--caddy-live-config-file",
                liveCaddyJson.toString(),
                "--allowed-backend",
                backend,
                "--peer-evidence-dir",
                peerDir.toString(),
                "--expected-peer",
                "dp-datapipelines-0",
                "--expected-limits-file",
                intended.toString(),
                "--collected-after-ms",
                collectedAfterMs.toString(),
            )
        val ok = runPrepareMixed(distDir, tempDir, *fullVerifyArgs)
        ok.exitCode shouldBe 0

        // Negative control: ConfigMap drift against rendered Helm ConfigMap MUST fail closed.
        val driftedKubectl = writeCase3KubectlStandIn(tempDir.resolve("kubectl-drift"), renderedJson.trim())
        val driftedCm =
            runPrepareMixed(
                distDir,
                tempDir,
                *fullVerifyArgs.map { if (it == matchingKubectl.toString()) driftedKubectl.toString() else it }.toTypedArray(),
            )
        driftedCm.exitCode shouldBe 1
        driftedCm.combinedOutput shouldContain "configmap_ingress_mismatch"

        // Tamper Caddy allowlist (stale edge allowlist) with complete peer/live-edge/ConfigMap baseline -> refuses specifically on staged drift.
        Files.writeString(caddyHostsPath, "# missing site host\n")
        val staleEdge = runPrepareMixed(distDir, tempDir, *fullVerifyArgs)
        staleEdge.exitCode shouldBe 1
        staleEdge.combinedOutput shouldContain "caddy_marker_mismatch"
        renderedJson shouldContain "site.example.test"
    }

    private fun writeCase3LiveCaddyFixture(
        target: Path,
        config: co.datapipelines.pages.PagesIngressConfig,
        upstream: String,
        collectedAtMs: Long,
    ): Path {
        val marker = "generation=${config.generation};digest=${config.digest}"
        val routes =
            config
                .activeAuthorities()
                .map { it.substringBefore(':') }
                .distinct()
                .sorted()
                .joinToString(",") { host ->
                    """{"match":[{"host":["$host"]}],"handle":[{"handler":"vars","dp_pages_marker":"$marker"},""" +
                        """{"handler":"reverse_proxy","upstreams":[{"dial":"$upstream"}]}]}"""
                }
        Files.writeString(
            target,
            """{"collected_at_ms":$collectedAtMs,"config":{"apps":{"http":{"servers":{"srv0":{"routes":[$routes]}}}}}}""",
        )
        return target
    }

    private fun writeCase3PeerFixture(
        dir: Path,
        peerId: String,
        config: co.datapipelines.pages.PagesIngressConfig,
        destination: String,
        collectedAtMs: Long,
    ) {
        val instanceId = UUID.randomUUID().toString()
        val listenersJson =
            config.listeners.joinToString(",", "[", "]") { l ->
                val peers = l.trustedPeers.joinToString(",", "[", "]") { """"$it"""" }
                """{"name":"${l.name}","role":"${l.role.wire}","bind":"${l.bind}","port":${l.port},"trusted_peers":$peers}"""
            }
        val customers =
            config.customerOrigins
                .map { it.origin.url }
                .sorted()
                .joinToString(",", "[", "]") { """"$it"""" }
        Files.writeString(
            dir.resolve("$peerId.json"),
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
                "configured_listeners": $listenersJson,
                "resolved_listeners": $listenersJson,
                "pod_ip": null,
                "bound_port": 8080,
                "limits": {
                  "max_components": 32,
                  "max_bindings": 4,
                  "max_rows": 100,
                  "max_design_bytes": 262144,
                  "max_source_bytes": 2097152,
                  "max_projected_bytes": 1048576,
                  "max_response_bytes": 524288,
                  "deadline_ms": 3000,
                  "parallel_bindings": 2
                }
              },
              "rechecked": {
                "rechecked_at_ms": $collectedAtMs,
                "process_instance_id": "$instanceId",
                "ready": true,
                "destination": "$destination"
              },
              "observed": {
                "process_instance_id": "$instanceId",
                "ready": true,
                "destination": "$destination"
              }
            }
            """.trimIndent(),
        )
    }

    private fun writeCase3KubectlStandIn(
        baseDir: Path,
        ingressJson: String,
    ): Path {
        Files.createDirectories(baseDir)
        val cmFile = baseDir.resolve("cm.json")
        val escaped = ingressJson.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "")
        Files.writeString(
            cmFile,
            """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"dp-datapipelines-pages-ingress",""" +
                """"annotations":{"datapipelines.co/pages-mixed-routing":"true"}},"data":{"pages-ingress.json":"$escaped"}}""",
        )
        val script = baseDir.resolve("kubectl")
        val d = '$'
        Files.writeString(
            script,
            """#!/bin/sh
if [ "${d}1" = "get" ] && [ "${d}2" = "configmap" ] && [ "${d}3" = "dp-datapipelines-pages-ingress" ]; then
  cat "${cmFile.toAbsolutePath()}"
  exit 0
fi
exit 1
""",
        )
        script.toFile().setExecutable(true)
        return script
    }

    @Test
    fun `rendered Helm listener mapping with podIP enforces distinct non-loopback peers and edge-peer verify on live connector`(
        @TempDir tempDir: Path,
    ) {
        val renderPath = requireRenderPath()
        val distDir = requirePrepareMixedDist()
        val caddyDir = requireCaddyDir()
        val docs = parseYamlDocuments(renderPath)
        val configMap =
            docs.single {
                it["kind"] == "ConfigMap" &&
                    (it["metadata"] as? Map<*, *>)?.get("name") == "dp-datapipelines-pages-ingress"
            }
        val ingressJson = ((configMap["data"] as Map<*, *>)["pages-ingress.json"] as String).trim()
        val renderedConfig = PagesIngressCodec.decode(ingressJson.toByteArray(Charsets.UTF_8))

        val deployment =
            docs.single {
                it["kind"] == "Deployment" &&
                    (it["metadata"] as? Map<*, *>)?.get("name") == "dp-datapipelines"
            }
        val podSpec = ((deployment["spec"] as Map<*, *>)["template"] as Map<*, *>)["spec"] as Map<*, *>

        @Suppress("UNCHECKED_CAST")
        val containers = podSpec["containers"] as List<Map<String, Any?>>
        val app = containers.single { it["name"] == "datapipelines" }

        @Suppress("UNCHECKED_CAST")
        val envs = (app["env"] as List<Map<String, Any?>>).associateBy { it["name"] as String }
        val listenersEnv = envs.getValue("DATAPIPELINES_PAGES_INGRESS_LISTENERS")["value"] as String

        val limits =
            linkedMapOf(
                "max_components" to 32L,
                "max_bindings" to 4L,
                "max_rows" to 100L,
                "max_design_bytes" to 262144L,
                "max_source_bytes" to 2097152L,
                "max_projected_bytes" to 1048576L,
                "max_response_bytes" to 1048576L,
                "deadline_ms" to 3000L,
                "parallel_bindings" to 2L,
            )
        limits.keys.forEach { key ->
            envs["DATAPIPELINES_PAGES_${key.uppercase()}"]?.let {
                limits[key] =
                    it
                        .getValue("value")
                        .toString()
                        .toBigDecimal()
                        .longValueExact()
            }
        }
        limits.getValue("max_source_bytes") shouldBe 1048576L
        limits.getValue("parallel_bindings") shouldBe 2L
        PagesHelmLiveConnectorSupport.verifyLiveConnectorAndEdgeReopen(
            tempDir = tempDir,
            distDir = distDir,
            caddyDir = caddyDir,
            rendered = PagesHelmLiveConnectorSupport.RenderedMixedInputs(ingressJson, listenersEnv, renderedConfig, limits),
        ) { dist, parent, args ->
            val res = runPrepareMixed(dist, parent, *args)
            res.exitCode to res.combinedOutput
        }
    }

    private fun requireCaddyDir(): Path {
        val raw = System.getProperty("dp.pages.caddyDir")?.takeIf { it.isNotBlank() }
        require(raw != null) { "dp.pages.caddyDir system property must be supplied" }
        val path = Path.of(raw)
        require(Files.isDirectory(path)) { "Caddy fixture directory missing: $path" }
        return path
    }

    private fun requireRenderPath(): Path {
        val raw = System.getProperty("dp.pages.helmRender")?.takeIf { it.isNotBlank() }
        require(raw != null) { "dp.pages.helmRender system property must be supplied by helm-check.sh" }
        val path = Path.of(raw)
        require(Files.isRegularFile(path)) { "Helm render file does not exist: $path" }
        return path
    }

    private fun requirePrepareMixedDist(): Path {
        val raw = System.getProperty("dp.prepareMixed.dist")?.takeIf { it.isNotBlank() }
        require(raw != null) { "dp.prepareMixed.dist system property must be supplied" }
        val path = Path.of(raw)
        require(Files.isDirectory(path)) { "prepare-mixed distribution directory missing: $path" }
        return path
    }

    private fun requireBootJar(): Path {
        val raw = System.getProperty("dp.bootJar.path")?.takeIf { it.isNotBlank() }
        require(raw != null) { "dp.bootJar.path system property must be supplied" }
        val path = Path.of(raw)
        require(Files.isRegularFile(path)) { "bootJar missing: $path" }
        return path
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseYamlDocuments(path: Path): List<Map<String, Any?>> =
        Yaml()
            .loadAll(Files.readString(path, Charsets.UTF_8))
            .mapNotNull { it as? Map<String, Any?> }

    private data class CliResult(
        val exitCode: Int,
        val combinedOutput: String,
    )

    private fun runPrepareMixed(
        distDir: Path,
        parentTemp: Path,
        vararg args: String,
    ): CliResult {
        val childTmp = Files.createTempDirectory(parentTemp, "pm-jvm-")
        val launcher = distDir.resolve("bin/prepare-mixed")
        val pb = ProcessBuilder(listOf(launcher.toString()) + args)
        pb.redirectErrorStream(true)
        pb.environment()["DP_PAGES_PREPARE_MIXED_SKIP_LOCK"] = "1"
        pb.environment()["DP_PAGES_PREPARE_MIXED_JVM_TMPDIR"] = childTmp.toString()
        val proc = pb.start()
        val out = ByteArrayOutputStream()
        proc.inputStream.copyTo(out)
        val finished = proc.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            error("prepare-mixed timed out: ${args.joinToString(" ")}")
        }
        return CliResult(proc.exitValue(), out.toString(Charsets.UTF_8))
    }

    private fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
