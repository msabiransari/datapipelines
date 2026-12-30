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
 * feeds the freshly rendered Helm `ConfigMap` (`pages-ingress.json`) and `Deployment`
 * (`DATAPIPELINES_PAGES_INGRESS_LISTENERS` + Downward `DP_PAGES_POD_IP`) into a real booted
 * `DatapipelinesApplication` connector on an isolated Testcontainers Docker bridge network with
 * three distinct non-loopback peer containers (`nodeIp`, `cniProbeIp`, `edgeIp`), then exercises
 * edge refusal, peer refusal, and repaired reopen behind the deployment fence via packaged `prepare-mixed --verify`.
 */
@Suppress("TooManyFunctions")
internal object PagesHelmLiveConnectorSupport {
    private const val RENDERED_PROBE_CIDR = "10.244.0.0/16"
    private const val RENDERED_EXTERNAL_CIDR = "10.96.0.0/16"

    data class RenderedMixedInputs(
        val ingressJson: String,
        val ingressListenersEnv: String,
        val renderedConfig: PagesIngressConfig,
    )

    @Suppress("LongMethod")
    fun verifyLiveConnectorAndEdgeReopen(
        tempDir: Path,
        distDir: Path,
        caddyDir: Path,
        rendered: RenderedMixedInputs,
        runPrepareMixed: (Path, Path, Array<String>) -> Pair<Int, String>,
    ) {
        // 1. Fail-closed proof: rendered listener with $(DP_PAGES_POD_IP) refuses when DP_PAGES_POD_IP is unset.
        val missingPodIpError = runCatching { PagesListenerMatcher.from(rendered.renderedConfig.listeners, null) }.exceptionOrNull()
        missingPodIpError shouldNotBe null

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
        val nodePeer =
            GenericContainer(caddyImage).withNetwork(network).withCreateContainerCmdModifier {
                it.withEntrypoint("sh", "-c", "sleep 600")
            }
        val cniProbePeer =
            GenericContainer(caddyImage).withNetwork(network).withCreateContainerCmdModifier {
                it.withEntrypoint("sh", "-c", "sleep 600")
            }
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

            // Substitute ONLY the test bridge peer CIDRs into the rendered ConfigMap JSON & Deployment env,
            // keeping the exact $(DP_PAGES_POD_IP) placeholder intact for runtime substitution by the connector.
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

            appContext =
                bootLiveConnector(
                    postgres = postgres,
                    redis = redis,
                    replicaIp = replicaIp,
                    ingressFile = ingressFile,
                    listenersEnv = liveListenersEnv,
                )
            val appPort = requireNotNull(appContext.webServer).port
            seedCustomerSite(appContext, liveConfig)

            // 2. Live connector single-port peer checks with distinct non-loopback peers.
            assertSinglePortPeerEnforcement(
                replicaIp = replicaIp,
                appPort = appPort,
                cniProbePeer = cniProbePeer,
                nodePeer = nodePeer,
                edgeCaddy = edgeCaddy,
            )

            // 3. Edge refusal, peer refusal, and repaired reopen behind the fence via packaged prepare-mixed --verify.
            assertEdgeAndPeerVerifyThenReopen(
                tempDir = tempDir,
                distDir = distDir,
                ingressDir = ingressDir,
                ingressFile = ingressFile,
                caddyHostsFile = caddyHostsFile,
                liveConfig = liveConfig,
                liveIngressJson = liveIngressJson,
                liveListenersEnv = liveListenersEnv,
                replicaIp = replicaIp,
                appPort = appPort,
                edgeCaddy = edgeCaddy,
                redis = redis,
                runPrepareMixed = runPrepareMixed,
            )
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

    private fun bootLiveConnector(
        postgres: PostgreSQLContainer,
        redis: GenericContainer<*>,
        replicaIp: String,
        ingressFile: Path,
        listenersEnv: String,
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
                    PagesListenerMatcher.POD_IP_ENV to replicaIp,
                ),
            ).run(
                "--server.port=0",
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

        // Allowed non-loopback CNI probe peer (distinct from nodeIp): /health and /ready -> 200.
        val healthOk = httpFromContainer(cniProbePeer, replicaIp, appPort, "GET", "/health", probeAuthority)
        healthOk.first shouldBe 200
        val readyOk = httpFromContainer(cniProbePeer, replicaIp, appPort, "GET", "/ready", probeAuthority)
        readyOk.first shouldBe 200

        // Allowed probe peer sending external customer request -> 404 (not in external trustedPeers).
        httpFromContainer(cniProbePeer, replicaIp, appPort, "GET", "/about", "site.example.test").first shouldBe 404

        // Denied non-loopback node peer on the same port -> 404 for both /health and /ready.
        httpFromContainer(nodePeer, replicaIp, appPort, "GET", "/health", probeAuthority).first shouldBe 404
        httpFromContainer(nodePeer, replicaIp, appPort, "GET", "/ready", probeAuthority).first shouldBe 404

        // Denied probe peer (edgeIp) on the SAME port: /health and /ready -> 404; allowed external Host -> 200!
        httpFromContainer(edgeCaddy, replicaIp, appPort, "GET", "/health", probeAuthority).first shouldBe 404
        httpFromContainer(edgeCaddy, replicaIp, appPort, "GET", "/ready", probeAuthority).first shouldBe 404
        val appOk = httpFromContainer(edgeCaddy, replicaIp, appPort, "GET", "/about", "site.example.test")
        appOk.first shouldBe 200
        appOk.second shouldContain "Welcome Mixed Delivery"
    }

    @Suppress("LongMethod", "LongParameterList")
    private fun assertEdgeAndPeerVerifyThenReopen(
        tempDir: Path,
        distDir: Path,
        ingressDir: Path,
        ingressFile: Path,
        caddyHostsFile: Path,
        liveConfig: PagesIngressConfig,
        liveIngressJson: String,
        liveListenersEnv: String,
        replicaIp: String,
        appPort: Int,
        edgeCaddy: GenericContainer<*>,
        redis: GenericContainer<*>,
        runPrepareMixed: (Path, Path, Array<String>) -> Pair<Int, String>,
    ) {
        val witnessDir = Files.createDirectories(tempDir.resolve("live-witness"))
        val enrollmentFile = tempDir.resolve("live-enrollment.json")
        Files.writeString(
            enrollmentFile,
            """{"format":2,"generation":1,"installation_id":"${liveConfig.installationId}","mixed_routing":true,""" +
                """"reservations":[],"retirements":[],"state":"active","witness_target":{"kind":"directory",""" +
                """"path":"${witnessDir.toAbsolutePath()}"}}""",
        )
        val kubectlStub = writeKubectlStandIn(tempDir, liveIngressJson)
        val liveCaddyJsonFile = tempDir.resolve("caddy-live-config.json")
        val expectedBackend = "$replicaIp:$appPort"
        val customer = liveConfig.customerOrigins.single()

        // Capture live Caddy config while edge still has no allowlist (# pending).
        captureCaddyLiveConfig(edgeCaddy, liveCaddyJsonFile)
        val callsBeforeRefusals = siteAdmissionCount(redis)
        callsBeforeRefusals shouldBe 1L

        // Arm A: Stale/missing edge allowlist & marker behind the fence -> --verify refuses; 0 external calls.
        val edgeRefused =
            runPrepareMixed(
                distDir,
                tempDir,
                arrayOf(
                    "--verify",
                    "--ingress-file",
                    ingressFile.toString(),
                    "--enrollment-file",
                    enrollmentFile.toString(),
                    "--kubectl-bin",
                    kubectlStub.toString(),
                    "--configmap-name",
                    "dp-datapipelines-pages-ingress",
                    "--caddy-hosts-file",
                    caddyHostsFile.toString(),
                    "--caddy-live-config-file",
                    liveCaddyJsonFile.toString(),
                    "--allowed-backend",
                    expectedBackend,
                    "--peer-listeners",
                    liveListenersEnv,
                ),
            )
        edgeRefused.first shouldBe 1
        edgeRefused.second shouldContain "caddy_marker_mismatch"
        siteAdmissionCount(redis) shouldBe callsBeforeRefusals

        // Arm B1: Unlisted extra backend destination behind the fence -> --verify refuses; 0 external calls.
        val unlistedConf =
            """
            # Generated by prepare-mixed (generation=${liveConfig.generation} digest=${liveConfig.digest})
            platform.example.test {
                tls internal
                reverse_proxy $expectedBackend
            }
            preview.example.test {
                tls internal
                reverse_proxy $expectedBackend
            }
            site.example.test {
                tls internal
                reverse_proxy 192.0.2.99:9999
            }
            """.trimIndent() + "\n"
        Files.writeString(caddyHostsFile, unlistedConf)
        val backendRefused =
            runPrepareMixed(
                distDir,
                tempDir,
                arrayOf(
                    "--verify",
                    "--ingress-file",
                    ingressFile.toString(),
                    "--enrollment-file",
                    enrollmentFile.toString(),
                    "--kubectl-bin",
                    kubectlStub.toString(),
                    "--configmap-name",
                    "dp-datapipelines-pages-ingress",
                    "--caddy-hosts-file",
                    caddyHostsFile.toString(),
                    "--allowed-backend",
                    expectedBackend,
                    "--peer-listeners",
                    liveListenersEnv,
                ),
            )
        backendRefused.first shouldBe 1
        backendRefused.second shouldContain "unlisted_backend_destination:192.0.2.99:9999"
        siteAdmissionCount(redis) shouldBe callsBeforeRefusals

        // Arm B2: Mismatched peer listener behind the fence -> --verify refuses; 0 external calls.
        val peerRefused =
            runPrepareMixed(
                distDir,
                tempDir,
                arrayOf(
                    "--verify",
                    "--ingress-file",
                    ingressFile.toString(),
                    "--enrollment-file",
                    enrollmentFile.toString(),
                    "--kubectl-bin",
                    kubectlStub.toString(),
                    "--configmap-name",
                    "dp-datapipelines-pages-ingress",
                    "--peer-listeners",
                    "probe|probe|127.0.0.1|8080|127.0.0.1/32;external|external|0.0.0.0|8080|127.0.0.1/32",
                ),
            )
        peerRefused.first shouldBe 1
        peerRefused.second shouldContain "peer_listener_mismatch"
        siteAdmissionCount(redis) shouldBe callsBeforeRefusals

        // Arm C: Repair configuration behind the fence -> prepare + caddy reload + --verify exits 0 -> reopen & observe 200!
        val prepArgs =
            buildList {
                add("prepare")
                add("--enrollment-file")
                add(enrollmentFile.toString())
                add("--generation")
                add(liveConfig.generation.toString())
                add("--platform-origin")
                add(liveConfig.platformOrigin.url)
                add("--preview-origin")
                add(liveConfig.previewOrigin.url)
                add("--customer")
                add("${customer.workspaceId}|${customer.siteId}|${customer.origin.url}")
                for (l in liveConfig.listeners) {
                    add("--listener")
                    add("${l.name}|${l.role.wire}|${l.bind}|${l.port}|${l.trustedPeers.joinToString(",")}")
                }
                add("--upstream")
                add(expectedBackend)
                add("--output-dir")
                add(ingressDir.toString())
            }
        val repaired = runPrepareMixed(distDir, tempDir, prepArgs.toTypedArray())
        repaired.first shouldBe 0
        setMode(ingressFile, "rw-r--r--")
        setMode(caddyHostsFile, "rw-r--r--")

        val reloadRes = edgeCaddy.execInContainer("caddy", "reload", "--config", "/etc/caddy/Caddyfile", "--adapter", "caddyfile")
        reloadRes.exitCode shouldBe 0
        captureCaddyLiveConfig(edgeCaddy, liveCaddyJsonFile)

        val verified =
            runPrepareMixed(
                distDir,
                tempDir,
                arrayOf(
                    "--verify",
                    "--ingress-file",
                    ingressFile.toString(),
                    "--enrollment-file",
                    enrollmentFile.toString(),
                    "--kubectl-bin",
                    kubectlStub.toString(),
                    "--configmap-name",
                    "dp-datapipelines-pages-ingress",
                    "--caddy-hosts-file",
                    caddyHostsFile.toString(),
                    "--caddy-live-config-file",
                    liveCaddyJsonFile.toString(),
                    "--allowed-backend",
                    expectedBackend,
                    "--peer-listeners",
                    liveListenersEnv,
                ),
            )
        check(verified.first == 0) { "Repaired prepare-mixed --verify failed (${verified.first}): ${verified.second}" }
        verified.second shouldContain """"verified":true"""

        // Reopen routing: real TLS request through live Caddy edge to live connector returns 200!
        val reopened = httpsRequestWithSni("127.0.0.1", edgeCaddy.getMappedPort(8443), "site.example.test", "/about")
        reopened.first shouldBe 200
        reopened.second shouldContain "Welcome Mixed Delivery"
        siteAdmissionCount(redis) shouldBe callsBeforeRefusals + 1L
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
    ) {
        val res = edgeCaddy.execInContainer("wget", "-qO-", "http://127.0.0.1:2019/config/")
        res.exitCode shouldBe 0
        Files.writeString(target, res.stdout)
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
