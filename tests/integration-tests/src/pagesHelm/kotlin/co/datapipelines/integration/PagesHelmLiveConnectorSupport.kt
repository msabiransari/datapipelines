package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.PagesIngressCodec
import co.datapipelines.pages.PagesIngressConfig
import co.datapipelines.web.config.PagesHostDispatchConfiguration
import co.datapipelines.web.config.PagesListenerMatcher
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.jdbc.core.JdbcOperations
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.UUID
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.sql.DataSource

/**
 * Real-connector live verification for `PagesHelmDeliveryTest` (#1353-r3.2):
 * holds the rendered Helm `ConfigMap` (`pages-ingress.json`) + `kubectl` stand-in fixed, boots a real
 * running peer (`dp-datapipelines-0`) first with mismatched listeners behind the fence, proves fail-closed
 * `--verify` refusals for missing observations, live stale/missing Caddy marker, live unlisted Caddy backend
 * destination (independently of staged `caddy-hosts.conf`), and real running-peer listener mismatch with
 * ZERO external Redis admissions (`0L`), closes and reboots the peer with repaired `liveListenersEnv`, proves
 * stale pre-restart peer observation refusal (`0L`), reloads live Caddy and collects fresh peer + live-edge
 * evidence, passes `prepare-mixed --verify` (`0L`), proves the first HTTPS `200` (`0L -> 1L`), and verifies
 * distinct non-loopback single-port peer controls (`1L -> 2L`).
 */
@Suppress("TooManyFunctions")
internal object PagesHelmLiveConnectorSupport {
    private const val RENDERED_PROBE_CIDR = "10.244.0.0/16"
    private const val RENDERED_EXTERNAL_CIDR = "10.96.0.0/16"
    private const val PEER_ID = "dp-datapipelines-0"
    private val JSON_MAPPER = ObjectMapper()

    data class RenderedMixedInputs(
        val ingressJson: String,
        val ingressListenersEnv: String,
        val renderedConfig: PagesIngressConfig,
        val limits: Map<String, Long>,
    )

    private data class LiveHarness(
        val tempDir: Path,
        val distDir: Path,
        val ingressDir: Path,
        val ingressFile: Path,
        val caddyHostsFile: Path,
        val enrollmentFile: Path,
        val kubectlStub: Path,
        val liveConfig: PagesIngressConfig,
        val liveListenersEnv: String,
        val replicaIp: String,
        val cniProbePeer: GenericContainer<*>,
        val nodePeer: GenericContainer<*>,
        val edgeCaddy: GenericContainer<*>,
        val redis: GenericContainer<*>,
        val runPrepareMixed: (Path, Path, Array<String>) -> Pair<Int, String>,
    )

    @Suppress("LongMethod")
    fun verifyLiveConnectorAndEdgeReopen(
        tempDir: Path,
        distDir: Path,
        caddyDir: Path,
        rendered: RenderedMixedInputs,
        runPrepareMixed: (Path, Path, Array<String>) -> Pair<Int, String>,
    ) {
        val missingPodIpError = runCatching { PagesListenerMatcher.from(rendered.renderedConfig.listeners, null) }.exceptionOrNull()
        missingPodIpError shouldNotBe null

        Files.write(tempDir.resolve("intended.json"), JSON_MAPPER.writeValueAsBytes(rendered.limits))
        val network = Network.newNetwork()
        val ingressDir = Files.createDirectories(tempDir.resolve("ingress"))
        setMode(tempDir, "rwxr-xr-x")
        setMode(ingressDir, "rwxr-xr-x")
        val caddyHostsFile = ingressDir.resolve("caddy-hosts.conf")
        Files.writeString(caddyHostsFile, "# pending verify behind fence\n")
        setMode(caddyHostsFile, "rw-r--r--")

        val postgres =
            PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
                .withDatabaseName("datapipelines")
                .withUsername("datapipelines")
                .withPassword("datapipelines")
        val redis = GenericContainer(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379)
        val caddyImage = ImageFromDockerfile("dp1353-helm-caddy", true).withFileFromPath(".", caddyDir)
        val nodePeer = sleepContainer(caddyImage, network)
        val cniProbePeer = sleepContainer(caddyImage, network)
        val edgeCaddy =
            GenericContainer(caddyImage)
                .withNetwork(network)
                .withExposedPorts(8443)
                .withFileSystemBind(ingressDir.toAbsolutePath().toString(), "/run/pages-ingress", BindMode.READ_ONLY)
                .waitingFor(Wait.forLogMessage(".*serving initial configuration.*", 1).withStartupTimeout(Duration.ofSeconds(60)))

        var appContext: ServletWebServerApplicationContext? = null
        try {
            postgres.start()
            redis.start()
            nodePeer.start()
            cniProbePeer.start()
            edgeCaddy.start()

            val nodeIp = containerIp(nodePeer)
            val cniProbeIp = containerIp(cniProbePeer)
            val edgeIp = containerIp(edgeCaddy)
            val replicaIp = containerGateway(edgeCaddy)
            assertDistinctNonLoopbackPeers(replicaIp, nodeIp, cniProbeIp, edgeIp)

            val liveIngressJson =
                rendered.ingressJson
                    .replace(RENDERED_PROBE_CIDR, "$cniProbeIp/32")
                    .replace(RENDERED_EXTERNAL_CIDR, "$edgeIp/32")
            val liveListenersEnv =
                rendered.ingressListenersEnv
                    .replace(RENDERED_PROBE_CIDR, "$cniProbeIp/32")
                    .replace(RENDERED_EXTERNAL_CIDR, "$edgeIp/32")
            liveIngressJson shouldContain "\$(DP_PAGES_POD_IP)"
            liveListenersEnv shouldContain "\$(DP_PAGES_POD_IP)"

            val liveConfig = PagesIngressCodec.decode(liveIngressJson.toByteArray(Charsets.UTF_8))
            val ingressFile = ingressDir.resolve("pages-ingress.json")
            Files.write(ingressFile, liveIngressJson.toByteArray(Charsets.UTF_8))
            setMode(ingressFile, "rw-r--r--")

            val enrollmentFile = writeActiveEnrollment(tempDir, liveConfig)
            val kubectlStub = writeKubectlStandIn(tempDir, liveIngressJson)
            val harness =
                LiveHarness(
                    tempDir = tempDir,
                    distDir = distDir,
                    ingressDir = ingressDir,
                    ingressFile = ingressFile,
                    caddyHostsFile = caddyHostsFile,
                    enrollmentFile = enrollmentFile,
                    kubectlStub = kubectlStub,
                    liveConfig = liveConfig,
                    liveListenersEnv = liveListenersEnv,
                    replicaIp = replicaIp,
                    cniProbePeer = cniProbePeer,
                    nodePeer = nodePeer,
                    edgeCaddy = edgeCaddy,
                    redis = redis,
                    runPrepareMixed = runPrepareMixed,
                )

            // Phase 1: Boot running peer dp-datapipelines-0 with MISMATCHED external listener peer behind fence.
            val mismatchedListenersEnv = liveListenersEnv.replace("$edgeIp/32", "192.0.2.10/32")
            val startupLog1 = tempDir.resolve("startup-peer-mismatched.json")
            appContext =
                bootLiveConnector(postgres, redis, replicaIp, ingressFile, mismatchedListenersEnv, startupLog1, rendered.limits)
            val mismatchedPort = requireNotNull(appContext.webServer).port
            siteAdmissionCount(redis) shouldBe 0L

            // External traffic from edgeCaddy is refused on mismatched peer; 0 external admissions.
            httpFromContainer(edgeCaddy, replicaIp, mismatchedPort, "GET", "/about", "site.example.test").first shouldBe 404
            siteAdmissionCount(redis) shouldBe 0L

            // Prove all pre-reopen refusals behind the fence with siteAdmissionCount == 0L throughout.
            val preRestartEvidence = verifyPreRepairRefusals(harness, startupLog1, mismatchedPort)

            // Close mismatched peer context BEFORE booting repaired peer so heap stays <= 1 GiB.
            appContext.close()
            appContext = null

            // Phase 2: Boot repaired dp-datapipelines-0 with rendered liveListenersEnv, refuse stale observation,
            // reload live Caddy + collect fresh evidence, pass --verify, then prove first HTTPS 200 (0 -> 1) and
            // distinct non-loopback single-port peer controls (1 -> 2).
            val startupLog2 = tempDir.resolve("startup-peer-repaired.json")
            val window = System.currentTimeMillis()

            fun boot(
                log: Path,
                port: Int = 0,
                limits: Map<String, Long> = rendered.limits,
            ) = bootLiveConnector(postgres, redis, replicaIp, ingressFile, liveListenersEnv, log, limits, port)
            val wrongLog = tempDir.resolve("startup-wrong-limit.json")
            appContext = boot(wrongLog, limits = rendered.limits + ("max_source_bytes" to 2097152L))
            val port = requireNotNull(appContext.webServer).port
            val backend = "$replicaIp:$port"
            val loaded = tempDir.resolve("active-edge.json")
            runPrepareForBackend(harness, backend)
            reloadCaddy(edgeCaddy)
            captureCaddyLiveConfig(edgeCaddy, loaded, System.currentTimeMillis())
            val wrongDir = Files.createDirectory(tempDir.resolve("wrong-limits"))
            collectPeerEvidence(harness, wrongLog, port, wrongDir, System.currentTimeMillis())
            refuse(harness, loaded, backend, wrongDir, window, "peer_limits_mismatch:$PEER_ID")
            appContext.close()
            val logA = tempDir.resolve("startup-a.json")
            appContext = boot(logA, port)
            val a = Files.createDirectory(tempDir.resolve("peer-a"))
            val idA = collectPeerEvidence(harness, logA, port, a, System.currentTimeMillis())
            verifyRefusalVariants(harness, loaded, backend, a, window)
            runVerifyCommand(harness, loaded, backend, a, window).first shouldBe 0
            siteAdmissionCount(redis) shouldBe 0L
            appContext.close()
            appContext = boot(startupLog2, port)
            // The file still describes A. Only the last probe can see B.
            refuse(harness, loaded, backend, a, window, "peer_instance_mismatch:$PEER_ID")
            collectPeerEvidence(harness, logA, port, a, System.currentTimeMillis())
            refuse(harness, loaded, backend, a, window, "peer_instance_mismatch:$PEER_ID")
            JSON_MAPPER.readTree(Files.readAllBytes(startupLog2)).path("instance_id").asText() shouldNotBe idA
            val repairedPort = requireNotNull(appContext.webServer).port
            seedCustomerSite(appContext, liveConfig)
            verifyRepairAndReopen(harness, startupLog2, repairedPort, preRestartEvidence)
        } finally {
            runCatching { appContext?.close() }
            runCatching { edgeCaddy.stop() }
            runCatching { cniProbePeer.stop() }
            runCatching { nodePeer.stop() }
            runCatching { redis.stop() }
            runCatching { postgres.stop() }
            runCatching { network.close() }
        }
    }

    private data class PreRestartEvidence(
        val peerDir: Path,
        val instanceId: String,
    )

    @Suppress("LongMethod")
    private fun verifyPreRepairRefusals(
        h: LiveHarness,
        startupLog1: Path,
        mismatchedPort: Int,
    ): PreRestartEvidence {
        val mismatchedBackend = "${h.replicaIp}:$mismatchedPort"
        val liveCaddyFile = h.tempDir.resolve("caddy-live-config.json")
        val emptyPeerDir = Files.createDirectories(h.tempDir.resolve("peers-empty"))
        val t0 = System.currentTimeMillis()

        // Prepare valid staged caddy-hosts.conf first (WITHOUT reloading Caddy) so staged checks pass
        // while live-edge checks are exercised below.
        runPrepareForBackend(h, mismatchedBackend)

        // (a1) Missing live-edge observation -> missing_caddy_live_config, 0 external admissions.
        val missingLive =
            runVerifyCommand(h, null, mismatchedBackend, emptyPeerDir, t0)
        missingLive.first shouldBe 1
        missingLive.second shouldContain "missing_caddy_live_config"
        siteAdmissionCount(h.redis) shouldBe 0L

        // (b1) Live Caddy has not loaded any active host yet -> edge_live_host_missing, 0 external admissions.
        captureCaddyLiveConfig(h.edgeCaddy, liveCaddyFile, System.currentTimeMillis())
        val missingLiveHost = runVerifyCommand(h, liveCaddyFile, mismatchedBackend, emptyPeerDir, t0)
        missingLiveHost.first shouldBe 1
        missingLiveHost.second shouldContain "edge_live_host_missing"
        siteAdmissionCount(h.redis) shouldBe 0L

        // (b2) Live Caddy serves all hosts with a STALE generation marker (while staged file has the current marker)
        // -> edge_live_marker_mismatch, 0 external admissions.
        val staleMarker = "generation=0;digest=${"0".repeat(64)}"
        val staleMarkerConf =
            """
            # stale live marker
            platform.example.test {
                tls internal
                vars dp_pages_marker "$staleMarker"
                reverse_proxy $mismatchedBackend
            }
            preview.example.test {
                tls internal
                vars dp_pages_marker "$staleMarker"
                reverse_proxy $mismatchedBackend
            }
            site.example.test {
                tls internal
                vars dp_pages_marker "$staleMarker"
                reverse_proxy $mismatchedBackend
            }
            """.trimIndent() + "\n"
        Files.writeString(h.caddyHostsFile, staleMarkerConf)
        setMode(h.caddyHostsFile, "rw-r--r--")
        reloadCaddy(h.edgeCaddy)
        runPrepareForBackend(h, mismatchedBackend)
        captureCaddyLiveConfig(h.edgeCaddy, liveCaddyFile, System.currentTimeMillis())
        val staleLiveMarker = runVerifyCommand(h, liveCaddyFile, mismatchedBackend, emptyPeerDir, t0)
        staleLiveMarker.first shouldBe 1
        staleLiveMarker.second shouldContain "edge_live_marker_mismatch"
        siteAdmissionCount(h.redis) shouldBe 0L

        // (c) Live unlisted backend destination: load 192.0.2.99:9999 into LIVE Caddy via caddy reload,
        // then restore staged caddy-hosts.conf to mismatchedBackend WITHOUT reloading Caddy.
        val marker = "generation=${h.liveConfig.generation};digest=${h.liveConfig.digest}"
        val unlistedConf =
            """
            # Generated by prepare-mixed (generation=${h.liveConfig.generation} digest=${h.liveConfig.digest})
            platform.example.test {
                tls internal
                vars dp_pages_marker "$marker"
                reverse_proxy $mismatchedBackend
            }
            preview.example.test {
                tls internal
                vars dp_pages_marker "$marker"
                reverse_proxy $mismatchedBackend
            }
            site.example.test {
                tls internal
                vars dp_pages_marker "$marker"
                reverse_proxy 192.0.2.99:9999
            }
            """.trimIndent() + "\n"
        Files.writeString(h.caddyHostsFile, unlistedConf)
        setMode(h.caddyHostsFile, "rw-r--r--")
        reloadCaddy(h.edgeCaddy)
        captureCaddyLiveConfig(h.edgeCaddy, liveCaddyFile, System.currentTimeMillis())
        // Restore staged caddy-hosts.conf so staged check passes while live Caddy still serves 192.0.2.99:9999!
        runPrepareForBackend(h, mismatchedBackend)
        val unlistedLive = runVerifyCommand(h, liveCaddyFile, mismatchedBackend, emptyPeerDir, t0)
        unlistedLive.first shouldBe 1
        unlistedLive.second shouldContain "edge_live_backend_unlisted:192.0.2.99:9999"
        siteAdmissionCount(h.redis) shouldBe 0L

        // Reload Caddy cleanly to mismatchedBackend so live Caddy passes and peer checks are isolated.
        reloadCaddy(h.edgeCaddy)
        val tPeer = System.currentTimeMillis()
        captureCaddyLiveConfig(h.edgeCaddy, liveCaddyFile, tPeer)

        // (a2) Missing peer observation -> peer_evidence_missing:dp-datapipelines-0, 0 external admissions.
        val missingPeer = runVerifyCommand(h, liveCaddyFile, mismatchedBackend, emptyPeerDir, tPeer)
        missingPeer.first shouldBe 1
        missingPeer.second shouldContain "peer_evidence_missing:$PEER_ID"
        siteAdmissionCount(h.redis) shouldBe 0L

        // (d) Running-peer listener mismatch collected directly from running dp-datapipelines-0 -> peer_listener_mismatch:dp-datapipelines-0.
        val mismatchedPeerDir = Files.createDirectories(h.tempDir.resolve("peers-mismatched"))
        val mismatchedInstanceId =
            collectPeerEvidence(h, startupLog1, mismatchedPort, mismatchedPeerDir, System.currentTimeMillis())
        val peerMismatch = runVerifyCommand(h, liveCaddyFile, mismatchedBackend, mismatchedPeerDir, tPeer)
        peerMismatch.first shouldBe 1
        peerMismatch.second shouldContain "peer_listener_mismatch:$PEER_ID"
        siteAdmissionCount(h.redis) shouldBe 0L
        return PreRestartEvidence(mismatchedPeerDir, mismatchedInstanceId)
    }

    private fun verifyRepairAndReopen(
        h: LiveHarness,
        startupLog2: Path,
        repairedPort: Int,
        preRestart: PreRestartEvidence,
    ) {
        val repairedBackend = "${h.replicaIp}:$repairedPort"
        val liveCaddyFile = h.tempDir.resolve("caddy-live-repaired.json")
        runPrepareForBackend(h, repairedBackend)
        reloadCaddy(h.edgeCaddy)
        Thread.sleep(20)
        val tRepaired = System.currentTimeMillis()
        captureCaddyLiveConfig(h.edgeCaddy, liveCaddyFile, tRepaired)

        // Stale pre-restart peer observation MUST be refused with peer_evidence_stale:dp-datapipelines-0 and 0 external admissions.
        val stalePeer = runVerifyCommand(h, liveCaddyFile, repairedBackend, preRestart.peerDir, tRepaired)
        stalePeer.first shouldBe 1
        stalePeer.second shouldContain "peer_evidence_stale:$PEER_ID"
        siteAdmissionCount(h.redis) shouldBe 0L

        // Collect fresh peer evidence from repaired running dp-datapipelines-0 and confirm distinct instance_id + scratch cleanup.
        val freshPeerDir = Files.createDirectories(h.tempDir.resolve("peers-repaired"))
        val repairedInstanceId = collectPeerEvidence(h, startupLog2, repairedPort, freshPeerDir, System.currentTimeMillis())
        repairedInstanceId shouldNotBe preRestart.instanceId
        Files.list(freshPeerDir).use { stream ->
            stream.map { it.fileName.toString() }.toList() shouldBe listOf("$PEER_ID.json")
        }

        // Repaired prepare-mixed --verify exits 0 with 0 external admissions prior to reopen.
        val verified = runVerifyCommand(h, liveCaddyFile, repairedBackend, freshPeerDir, tRepaired)
        check(verified.first == 0) { "Repaired prepare-mixed --verify failed (${verified.first}): ${verified.second}" }
        verified.second shouldContain """"verified":true"""
        siteAdmissionCount(h.redis) shouldBe 0L

        // FIRST external HTTPS request through live Caddy edge -> 200 and siteAdmissionCount 0L -> 1L!
        val firstReopened = httpsRequestWithSni("127.0.0.1", h.edgeCaddy.getMappedPort(8443), "site.example.test", "/about")
        firstReopened.first shouldBe 200
        firstReopened.second.lowercase().contains("x-dp-pages-instance-id:") shouldBe false
        firstReopened.second shouldContain "Welcome Mixed Delivery"
        siteAdmissionCount(h.redis) shouldBe 1L

        // Distinct non-loopback single-port peer controls (cniProbeIp, nodeIp, edgeIp) -> siteAdmissionCount 1L -> 2L!
        assertSinglePortPeerEnforcement(h.replicaIp, repairedPort, h.cniProbePeer, h.nodePeer, h.edgeCaddy)
        siteAdmissionCount(h.redis) shouldBe 2L
    }

    private fun runPrepareForBackend(
        h: LiveHarness,
        backend: String,
    ) {
        val customer = h.liveConfig.customerOrigins.single()
        val prepArgs =
            buildList {
                add("prepare")
                add("--enrollment-file")
                add(h.enrollmentFile.toString())
                add("--generation")
                add(h.liveConfig.generation.toString())
                add("--platform-origin")
                add(h.liveConfig.platformOrigin.url)
                add("--preview-origin")
                add(h.liveConfig.previewOrigin.url)
                add("--customer")
                add("${customer.workspaceId}|${customer.siteId}|${customer.origin.url}")
                for (l in h.liveConfig.listeners) {
                    add("--listener")
                    add("${l.name}|${l.role.wire}|${l.bind}|${l.port}|${l.trustedPeers.joinToString(",")}")
                }
                add("--upstream")
                add(backend)
                add("--output-dir")
                add(h.ingressDir.toString())
            }
        val res = h.runPrepareMixed(h.distDir, h.tempDir, prepArgs.toTypedArray())
        res.first shouldBe 0
        setMode(h.ingressFile, "rw-r--r--")
        setMode(h.caddyHostsFile, "rw-r--r--")
    }

    private fun probeCommand(
        h: LiveHarness,
        backend: String,
    ): Path {
        val hook = h.tempDir.resolve("probe-ready")
        val script =
            """
            #!/bin/sh
            set -eu
            test "$1" = "$PEER_ID"
            test "$2" = "$backend"
            docker exec ${h.cniProbePeer.containerId} sh -c '
              printf "GET /ready HTTP/1.1\r\nHost: $backend\r\nConnection: close\r\n\r\n" | nc -w 5 ${h.replicaIp} ${backend.substringAfterLast(
                ':',
            )}
            ' | awk '
              NR==1 { status=$2 }
              tolower($1)=="x-dp-pages-instance-id:" { sub(/\r$/, "", $2); id=$2; count++ }
              END {
                if (status!=200 || count!=1 || id !~ /^[0-9a-f-]+$/) exit 1
                printf "{\"ready\":true,\"process_instance_id\":\"%s\"}\n", id
              }'
            """.trimIndent()
        Files.writeString(hook, script)
        setMode(hook, "rwx------")
        return hook
    }

    private fun refuse(
        h: LiveHarness,
        loaded: Path,
        backend: String,
        dir: Path,
        window: Long,
        reason: String,
    ) {
        val result = runVerifyCommand(h, loaded, backend, dir, window)
        result.first shouldBe 1
        result.second shouldContain reason
        siteAdmissionCount(h.redis) shouldBe 0L
        println("live refusal $reason admissions=0")
    }

    private fun verifyRefusalVariants(
        h: LiveHarness,
        loaded: Path,
        backend: String,
        peers: Path,
        window: Long,
    ) {
        val omitted = runVerifyCommand(h, loaded, backend, peers, window, intended = false)
        omitted.first shouldBe 1
        omitted.second shouldContain "missing_expected_limits"
        siteAdmissionCount(h.redis) shouldBe 0L
        val other = "192.0.2.99:9999"
        val extra = runVerifyCommand(h, loaded, backend, peers, window, extra = listOf("--allowed-backend", other))
        extra.first shouldBe 1
        extra.second shouldContain "allowed_backend_unverified:$other"
        siteAdmissionCount(h.redis) shouldBe 0L
        val file = peers.resolve("$PEER_ID.json")
        val original = Files.readAllBytes(file)
        val tree = JSON_MAPPER.readTree(original)
        (tree.path("startup") as com.fasterxml.jackson.databind.node.ObjectNode).put("bound_port", 0)
        Files.write(file, JSON_MAPPER.writeValueAsBytes(tree))
        refuse(h, loaded, backend, peers, window, "peer_destination_mismatch:$PEER_ID")
        Files.write(file, original)
        val live = JSON_MAPPER.readTree(Files.readAllBytes(loaded))
        val routes =
            live
                .path("config")
                .path("apps")
                .path("http")
                .path("servers")
                .flatMap { it.path("routes") }
        val route = routes.first { it.path("match").first().has("host") } as com.fasterxml.jackson.databind.node.ObjectNode
        val host =
            route
                .path("match")
                .first()
                .path("host")
                .first()
                .asText()
        val variant = h.tempDir.resolve("altered-edge.json")
        verifyPartialRoute(h, loaded, backend, peers, window, host)
        val matches = route.remove("match")
        Files.write(variant, JSON_MAPPER.writeValueAsBytes(live))
        refuse(h, variant, backend, peers, window, "edge_live_unmatched_route")
        route.set<com.fasterxml.jackson.databind.JsonNode>("match", matches)
        (route.findValue("upstreams") as com.fasterxml.jackson.databind.node.ArrayNode).removeAll()
        Files.write(variant, JSON_MAPPER.writeValueAsBytes(live))
        refuse(h, variant, backend, peers, window, "edge_live_backend_missing:$host")
    }

    private fun verifyPartialRoute(
        h: LiveHarness,
        loaded: Path,
        backend: String,
        peers: Path,
        window: Long,
        host: String,
    ) {
        val original = Files.readAllBytes(peers.resolve("$PEER_ID.json"))
        val missing = "192.0.2.98:9998"
        val mutated =
            original
                .toString(Charsets.UTF_8)
                .replace(PEER_ID, "another-peer")
                .replace(backend, missing)
                .replace(h.replicaIp, "192.0.2.98")
                .replace("\"bound_port\":${backend.substringAfterLast(':')}", "\"bound_port\":9998")
        val additional = peers.resolve("another-peer.json")
        val staged = Files.readString(h.caddyHostsFile)
        Files.writeString(additional, mutated)
        Files.writeString(h.caddyHostsFile, staged.replace("reverse_proxy $backend", "reverse_proxy $backend $missing"))
        val partial =
            runVerifyCommand(
                h,
                loaded,
                backend,
                peers,
                window,
                extra = listOf("--allowed-backend", missing, "--expected-peer", "another-peer"),
            )
        partial.first shouldBe 1
        partial.second shouldContain "edge_live_backend_unreconciled:$host"
        siteAdmissionCount(h.redis) shouldBe 0L
        Files.delete(additional)
        Files.writeString(h.caddyHostsFile, staged)
    }

    private fun runVerifyCommand(
        h: LiveHarness,
        liveCaddyFile: Path?,
        allowedBackend: String,
        peerDir: Path,
        collectedAfterMs: Long,
        intended: Boolean = true,
        extra: List<String> = emptyList(),
    ): Pair<Int, String> {
        val args =
            buildList {
                add("--verify")
                if (intended) addAll(listOf("--expected-limits-file", h.tempDir.resolve("intended.json").toString()))
                addAll(listOf("--peer-recheck-cmd", probeCommand(h, allowedBackend).toString()))
                addAll(extra)
                add("--ingress-file")
                add(h.ingressFile.toString())
                add("--enrollment-file")
                add(h.enrollmentFile.toString())
                add("--kubectl-bin")
                add(h.kubectlStub.toString())
                add("--configmap-name")
                add("dp-datapipelines-pages-ingress")
                add("--caddy-hosts-file")
                add(h.caddyHostsFile.toString())
                if (liveCaddyFile != null) {
                    add("--caddy-live-config-file")
                    add(liveCaddyFile.toString())
                }
                add("--allowed-backend")
                add(allowedBackend)
                add("--peer-evidence-dir")
                add(peerDir.toString())
                add("--expected-peer")
                add(PEER_ID)
                add("--collected-after-ms")
                add(collectedAfterMs.toString())
            }
        return h.runPrepareMixed(h.distDir, h.tempDir, args.toTypedArray())
    }

    private fun collectPeerEvidence(
        h: LiveHarness,
        startupLogFile: Path,
        appPort: Int,
        peerDir: Path,
        collectedAtMs: Long,
    ): String {
        Files.isRegularFile(startupLogFile) shouldBe true
        val startupTree = JSON_MAPPER.readTree(Files.readAllBytes(startupLogFile))
        val instanceId = startupTree.path("instance_id").asText()
        instanceId.isNotBlank() shouldBe true
        startupTree.path("bound_port").asInt() shouldBe appPort

        fun observe(): Map<String, Any> {
            val destination = "${h.replicaIp}:$appPort"
            val response = httpFromContainer(h.cniProbePeer, h.replicaIp, appPort, "GET", "/ready", destination)
            response.first shouldBe 200
            val id =
                response.second
                    .substringBefore("\r\n\r\n")
                    .lineSequence()
                    .single { it.startsWith("X-DP-Pages-Instance-Id:", true) }
                    .substringAfter(':')
                    .trim()
            return mapOf("process_instance_id" to UUID.fromString(id).toString(), "ready" to true, "destination" to destination)
        }
        val observed = observe()
        val rechecked = observe() + ("rechecked_at_ms" to System.currentTimeMillis())
        val record =
            linkedMapOf<String, Any?>(
                "format" to 1,
                "peer_id" to PEER_ID,
                "collected_at_ms" to collectedAtMs,
                "startup" to startupTree,
                "observed" to observed,
                "rechecked" to rechecked,
            )
        val scratch = Files.createTempFile(peerDir, ".collect-", ".tmp")
        try {
            Files.write(scratch, JSON_MAPPER.writeValueAsBytes(record))
            Files.move(scratch, peerDir.resolve("$PEER_ID.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(scratch)
        }
        return instanceId
    }

    private fun reloadCaddy(edgeCaddy: GenericContainer<*>) {
        val reloadRes = edgeCaddy.execInContainer("caddy", "reload", "--config", "/etc/caddy/Caddyfile", "--adapter", "caddyfile")
        reloadRes.exitCode shouldBe 0
    }

    private fun sleepContainer(
        image: ImageFromDockerfile,
        network: Network,
    ): GenericContainer<*> =
        GenericContainer(image).withNetwork(network).withCreateContainerCmdModifier {
            it.withEntrypoint("sh", "-c", "sleep 600")
        }

    private fun writeActiveEnrollment(
        tempDir: Path,
        liveConfig: PagesIngressConfig,
    ): Path {
        val witnessDir = Files.createDirectories(tempDir.resolve("live-witness"))
        val enrollmentFile = tempDir.resolve("live-enrollment.json")
        Files.writeString(
            enrollmentFile,
            """{"format":2,"generation":1,"installation_id":"${liveConfig.installationId}","mixed_routing":true,""" +
                """"reservations":[],"retirements":[],"state":"active","witness_target":{"kind":"directory",""" +
                """"path":"${witnessDir.toAbsolutePath()}"}}""",
        )
        return enrollmentFile
    }

    private fun assertDistinctNonLoopbackPeers(
        replicaIp: String,
        nodeIp: String,
        cniProbeIp: String,
        edgeIp: String,
    ) {
        val all = listOf(replicaIp, nodeIp, cniProbeIp, edgeIp)
        all.distinct().size shouldBe 4
        for (ip in all) {
            ip.startsWith("127.") shouldBe false
        }
    }

    @Suppress("LongParameterList")
    private fun bootLiveConnector(
        postgres: PostgreSQLContainer,
        redis: GenericContainer<*>,
        replicaIp: String,
        ingressFile: Path,
        listenersEnv: String,
        startupLogFile: Path,
        limits: Map<String, Long>,
        port: Int = 0,
    ): ServletWebServerApplicationContext =
        SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .properties(
                mapOf(
                    "SERVER_PORT" to "0",
                    "server.port" to "0",
                    "server.address" to "0.0.0.0",
                    "MANAGEMENT_SERVER_PORT" to "0",
                    "management.server.port" to "0",
                    "SPRING_DATASOURCE_URL" to postgres.jdbcUrl,
                    "SPRING_DATASOURCE_USERNAME" to postgres.username,
                    "SPRING_DATASOURCE_PASSWORD" to postgres.password,
                    "spring.datasource.url" to postgres.jdbcUrl,
                    "spring.datasource.username" to postgres.username,
                    "spring.datasource.password" to postgres.password,
                    "datapipelines.redis.host" to redis.host,
                    "datapipelines.redis.port" to redis.getMappedPort(6379).toString(),
                    "datapipelines.redis.password" to "",
                    "DATAPIPELINES_REDIS_HOST" to redis.host,
                    "DATAPIPELINES_REDIS_PORT" to redis.getMappedPort(6379).toString(),
                    "DATAPIPELINES_REDIS_PASSWORD" to "",
                    "datapipelines.jwt.secret" to "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE=",
                    "DATAPIPELINES_JWT_SECRET" to "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE=",
                    "datapipelines.db.encryption-key" to "dGVzdC1kYi1lbmNyeXB0aW9uLWtleS0zMi1ieXRlcyE=",
                    "DATAPIPELINES_DB_ENCRYPTION_KEY" to "dGVzdC1kYi1lbmNyeXB0aW9uLWtleS0zMi1ieXRlcyE=",
                    "datapipelines.auth.local.enabled" to "true",
                    "DATAPIPELINES_AUTH_LOCAL_ENABLED" to "true",
                    "datapipelines.auth.base-url" to "https://platform.example.test",
                    "DATAPIPELINES_AUTH_BASE_URL" to "https://platform.example.test",
                    "datapipelines.org.currency.code" to "USD",
                    "datapipelines.pages.preview-origin" to "https://preview.example.test",
                    "datapipelines.pages.ingress-listeners" to listenersEnv,
                    PagesHostDispatchConfiguration.INGRESS_FILE_ENV to ingressFile.toAbsolutePath().toString(),
                    PagesHostDispatchConfiguration.STARTUP_LOG_FILE_ENV to startupLogFile.toAbsolutePath().toString(),
                    PagesListenerMatcher.POD_IP_ENV to replicaIp,
                ),
            ).run(
                "--server.port=$port",
                *limits.map { (key, value) -> "--datapipelines.pages.${key.replace('_', '-')}=$value" }.toTypedArray(),
                "--server.address=0.0.0.0",
                "--management.server.port=0",
                "--datapipelines.auth.local.enabled=true",
                "--datapipelines.pages.ingress-listeners=$listenersEnv",
            ) as ServletWebServerApplicationContext

    private fun seedCustomerSite(
        appContext: ServletWebServerApplicationContext,
        config: PagesIngressConfig,
    ) {
        val customer = config.customerOrigins.single()
        val dataSource = appContext.getBean(DataSource::class.java)
        val jdbc = appContext.getBean(JdbcOperations::class.java)
        val designCompilation = appContext.getBean(DesignCompilation::class.java)
        val pageDesign =
            """
            {"name":"About","site":"community","route":"/about","title":"About us",
             "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[
               {"id":"intro","component":"heading@1","props":{"text":"Welcome Mixed Delivery"}},
               {"id":"body","component":"text@1","props":{"text":"Live delivery marker alpha-1353"}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent()
        val pageId = UUID.randomUUID()
        val actorId = UUID.randomUUID()
        val compiled =
            dataSource.connection.use { conn ->
                designCompilation.compile(
                    conn,
                    DesignAddress(customer.workspaceId, DesignKind.PAGE, pageId),
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    pageDesign.toByteArray(Charsets.UTF_8),
                ) as CompileResult.Compiled
            }
        jdbc.update(
            """
            INSERT INTO workspaces (id, name, display_name, is_personal, is_deleted, deactivated_at)
            VALUES (?, 'pages-helm-ws', 'Pages Helm WS', false, false, NULL) ON CONFLICT DO NOTHING
            """.trimIndent(),
            customer.workspaceId,
        )
        jdbc.update(
            """
            INSERT INTO pages (id, workspace_id, name, current_version, revision, next_version)
            VALUES (?, ?, 'About', NULL, 1, 2) ON CONFLICT DO NOTHING
            """.trimIndent(),
            pageId,
            customer.workspaceId,
        )
        jdbc.update(
            """
            INSERT INTO page_versions (
                workspace_id, object_id, version, status, schema_format,
                body_json, body_hash, pins_json, requirements_json,
                created_by, created_at, released_at, released_by
            )
            VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), now(), ?)
            ON CONFLICT DO NOTHING
            """.trimIndent(),
            customer.workspaceId,
            pageId,
            compiled.design.canonical.toString(Charsets.UTF_8),
            compiled.design.digest,
            actorId,
            actorId,
        )
        jdbc.update("UPDATE pages SET current_version = 1 WHERE id = ?", pageId)
        jdbc.update(
            """
            INSERT INTO sites (id, workspace_id, name, enabled, revision, policies_json, branding_json)
            VALUES (?, ?, 'community', true, 1, '{}'::jsonb, '{}'::jsonb) ON CONFLICT DO NOTHING
            """.trimIndent(),
            customer.siteId,
            customer.workspaceId,
        )
        jdbc.update(
            "INSERT INTO site_origins (workspace_id, site_id, authority) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            customer.workspaceId,
            customer.siteId,
            customer.origin.authority,
        )
        jdbc.update(
            """
            INSERT INTO site_routes (workspace_id, site_id, page_id, exposed_version, route, skeleton, active)
            VALUES (?, ?, ?, 1, '/about', '/about', true) ON CONFLICT DO NOTHING
            """.trimIndent(),
            customer.workspaceId,
            customer.siteId,
            pageId,
        )
    }

    private fun assertSinglePortPeerEnforcement(
        replicaIp: String,
        appPort: Int,
        cniProbePeer: GenericContainer<*>,
        nodePeer: GenericContainer<*>,
        edgeCaddy: GenericContainer<*>,
    ) {
        val probeAuthority = "$replicaIp:$appPort"
        httpFromContainer(cniProbePeer, replicaIp, appPort, "GET", "/health", probeAuthority).first shouldBe 200
        httpFromContainer(cniProbePeer, replicaIp, appPort, "GET", "/ready", probeAuthority).first shouldBe 200
        httpFromContainer(cniProbePeer, replicaIp, appPort, "GET", "/about", "site.example.test").first shouldBe 404
        httpFromContainer(nodePeer, replicaIp, appPort, "GET", "/health", probeAuthority).first shouldBe 404
        httpFromContainer(nodePeer, replicaIp, appPort, "GET", "/ready", probeAuthority).first shouldBe 404
        httpFromContainer(edgeCaddy, replicaIp, appPort, "GET", "/health", probeAuthority).first shouldBe 404
        httpFromContainer(edgeCaddy, replicaIp, appPort, "GET", "/ready", probeAuthority).first shouldBe 404
        val appOk = httpFromContainer(edgeCaddy, replicaIp, appPort, "GET", "/about", "site.example.test")
        appOk.first shouldBe 200
        appOk.second.lowercase().contains("x-dp-pages-instance-id:") shouldBe false
        appOk.second shouldContain "Welcome Mixed Delivery"
    }

    private fun siteAdmissionCount(redis: GenericContainer<*>): Long {
        val keysRes = redis.execInContainer("redis-cli", "--raw", "KEYS", "dp:pages:rl:*:s:*")
        keysRes.exitCode shouldBe 0
        val keys =
            keysRes.stdout
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
        var total = 0L
        for (key in keys) {
            val valRes = redis.execInContainer("redis-cli", "--raw", "GET", key)
            valRes.exitCode shouldBe 0
            total += valRes.stdout.trim().toLongOrNull() ?: 0L
        }
        return total
    }

    private fun writeKubectlStandIn(
        tempDir: Path,
        ingressJson: String,
    ): Path {
        val binDir = Files.createDirectories(tempDir.resolve("bin"))
        val cmFile = tempDir.resolve("cm-response.json")
        val escaped = ingressJson.replace("\\", "\\\\").replace("\"", "\\\"")
        Files.writeString(
            cmFile,
            """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"dp-datapipelines-pages-ingress",""" +
                """"annotations":{"datapipelines.co/pages-mixed-routing":"true"}},"data":{"pages-ingress.json":"$escaped"}}""",
        )
        val script = binDir.resolve("kubectl")
        val d = '$'
        Files.writeString(
            script,
            """#!/bin/sh
if [ "${d}1" = "get" ] && [ "${d}2" = "configmap" ] && [ "${d}3" = "dp-datapipelines-pages-ingress" ]; then
  cat "${cmFile.toAbsolutePath()}"
  exit 0
fi
echo "unexpected kubectl args: $d*" >&2
exit 1
""",
        )
        setMode(script, "rwxr-xr-x")
        return script
    }

    private fun captureCaddyLiveConfig(
        edgeCaddy: GenericContainer<*>,
        target: Path,
        collectedAtMs: Long,
    ) {
        val res = edgeCaddy.execInContainer("wget", "-qO-", "http://127.0.0.1:2019/config/")
        res.exitCode shouldBe 0
        val configNode = JSON_MAPPER.readTree(res.stdout)
        val wrapped =
            linkedMapOf<String, Any?>(
                "collected_at_ms" to collectedAtMs,
                "config" to configNode,
            )
        Files.write(target, JSON_MAPPER.writeValueAsBytes(wrapped))
    }

    private fun httpFromContainer(
        container: GenericContainer<*>,
        targetIp: String,
        targetPort: Int,
        method: String,
        path: String,
        hostHeader: String,
    ): Pair<Int, String> {
        val cmd =
            "printf '%s %s HTTP/1.1\\r\\nHost: %s\\r\\nConnection: close\\r\\n\\r\\n' " +
                "'$method' '$path' '$hostHeader' | nc -w 5 '$targetIp' '$targetPort'"
        val exec = container.execInContainer("sh", "-c", cmd)
        val raw = exec.stdout
        val statusLine = raw.lineSequence().firstOrNull().orEmpty()
        val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: error("Bad HTTP response from $targetIp:$targetPort: $raw")
        return status to raw
    }

    private fun httpsRequestWithSni(
        connectHost: String,
        port: Int,
        sniHost: String,
        path: String,
    ): Pair<Int, String> {
        val trustAll =
            arrayOf<TrustManager>(
                object : X509TrustManager {
                    override fun checkClientTrusted(
                        chain: Array<X509Certificate>,
                        authType: String,
                    ) = Unit

                    override fun checkServerTrusted(
                        chain: Array<X509Certificate>,
                        authType: String,
                    ) = Unit

                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                },
            )
        val ssl = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
        (ssl.socketFactory.createSocket(connectHost, port) as SSLSocket).use { sock ->
            sock.soTimeout = 10_000
            sock.sslParameters = sock.sslParameters.apply { serverNames = listOf(SNIHostName(sniHost)) }
            sock.startHandshake()
            val wire = "GET $path HTTP/1.1\r\nHost: $sniHost\r\nConnection: close\r\n\r\n"
            sock.outputStream.write(wire.toByteArray(StandardCharsets.ISO_8859_1))
            sock.outputStream.flush()
            val raw = sock.inputStream.readAllBytes().toString(Charsets.UTF_8)
            val status =
                raw
                    .lineSequence()
                    .firstOrNull()
                    .orEmpty()
                    .split(' ')
                    .getOrNull(1)
                    ?.toIntOrNull()
                    ?: error("Bad HTTPS response: $raw")
            return status to raw
        }
    }

    private fun containerIp(container: GenericContainer<*>): String =
        requireNotNull(
            container.containerInfo.networkSettings.networks.values
                .first()
                .ipAddress
                ?.takeIf { it.isNotBlank() },
        ) {
            "Missing container IP"
        }

    private fun containerGateway(container: GenericContainer<*>): String =
        requireNotNull(
            container.containerInfo.networkSettings.networks.values
                .first()
                .gateway
                ?.takeIf { it.isNotBlank() },
        ) {
            "Missing container gateway"
        }

    private fun setMode(
        path: Path,
        mode: String,
    ) {
        runCatching { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode)) }
    }
}
