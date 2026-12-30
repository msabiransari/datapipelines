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
        val ok =
            runPrepareMixed(
                distDir,
                tempDir,
                "--verify",
                "--ingress-file",
                outDir.resolve("pages-ingress.json").toString(),
                "--enrollment-file",
                enrollmentFile.toString(),
                "--caddy-hosts-file",
                outDir.resolve("caddy-hosts.conf").toString(),
            )
        ok.exitCode shouldBe 0

        // Tamper Caddy allowlist (stale edge allowlist) -> --verify refuses before reopening.
        Files.writeString(outDir.resolve("caddy-hosts.conf"), "# missing site host\n")
        val staleEdge =
            runPrepareMixed(
                distDir,
                tempDir,
                "--verify",
                "--ingress-file",
                outDir.resolve("pages-ingress.json").toString(),
                "--enrollment-file",
                enrollmentFile.toString(),
                "--caddy-hosts-file",
                outDir.resolve("caddy-hosts.conf").toString(),
            )
        staleEdge.exitCode shouldBe 1
        renderedJson shouldContain "site.example.test"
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

        PagesHelmLiveConnectorSupport.verifyLiveConnectorAndEdgeReopen(
            tempDir = tempDir,
            distDir = distDir,
            caddyDir = caddyDir,
            rendered = PagesHelmLiveConnectorSupport.RenderedMixedInputs(ingressJson, listenersEnv, renderedConfig),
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
