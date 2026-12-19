package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.datasources.pooling.LakeInstanceInitializer
import co.datapipelines.datasources.pooling.LakeInstanceOwner
import co.datapipelines.datasources.pooling.LakeViewInit
import co.datapipelines.datasources.pooling.ManagedLakeGeneration
import co.datapipelines.typesystem.Dialect
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.github.dockerjava.api.exception.NotFoundException
import com.github.dockerjava.api.model.ExposedPort
import com.github.dockerjava.api.model.PortBinding
import com.github.dockerjava.api.model.Ports
import com.zaxxer.hikari.util.DriverDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.assertAll
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.output.OutputFrame
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import java.time.Duration
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.sql.DataSource
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * #1228 (design record §§2 D2, 4 R2, 6, 7, 8 A1) — pre-lock HTTPS CA-bundle warm-up and TLS cold-pool guard
 * for managed-lake generations (`[upstream: duckdb/duckdb-httpfs#558]`).
 *
 * Covers both:
 * 1. In-JVM unit/spy verification of exact statement ordering, unmanaged skip, `http_proxy` strict clear/restore
 *    around [ManagedLakeGeneration.CA_BUNDLE_WARMUP_SQL], warm-up exception tolerance (`SQLException` and
 *    `RuntimeException`), and strict fail-closed behavior at every proxy-toggle and lockdown boundary.
 * 2. Containerized isolated cold-runtime verification (`eclipse-temurin:21-jre` from `Dockerfile`, `MinIO` from
 *    [LakeConnectivityIntegrationTest.MINIO_IMAGE], and shipped Envoy from `deploy/compose.yml` with a test-only
 *    countable access logger) across direct, shipped-proxy, store-outage, closed-proxy, and stalled-proxy topologies.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ManagedLakeTlsWarmupTest {
    private var cluster: TlsFixtureCluster? = null

    private fun requireCluster(): TlsFixtureCluster =
        cluster ?: TlsFixtureCluster().also {
            it.start()
            cluster = it
        }

    @BeforeAll
    fun prepareEnvironment() {
        // Cluster starts lazily on the first containerized test so pure spy/unit runs stay fast when targeted alone.
    }

    @AfterAll
    fun tearDownCluster() {
        cluster?.close()
        cluster = null
    }

    @Test
    @Order(1)
    fun `controlled startup failure after loopback relay starts releases containers network and cert directory and preserves error`() {
        cluster?.close()
        cluster = null
        TlsFixtureRollbackChecks.verifyControlledStartupFailureReleasesResources()
    }

    @Test
    @Order(2)
    fun `startup rollback reports a surviving container and a failed network removal and still runs the later steps`() {
        cluster?.close()
        cluster = null
        TlsFixtureRollbackChecks.verifyRollbackReportsWhatSurvives()
    }

    @Test
    @Order(3)
    fun `early startup failure with nothing acquired removes nothing and adds no cleanup diagnostics`() {
        cluster?.close()
        cluster = null
        TlsFixtureRollbackChecks.verifyEarlyFailureAddsNoDiagnostics()
    }

    @Test
    @Order(4)
    fun `unlistable Docker during rollback is reported and still deletes the work directory`() {
        cluster?.close()
        cluster = null
        TlsFixtureRollbackChecks.verifyUnlistableDockerIsReported()
    }

    @Test
    fun `unmanaged pool performs zero warm-ups and zero http_proxy toggles`() {
        val executed = mutableListOf<String>()
        val initializer =
            LakeInstanceInitializer(
                adapterInit = listOf("LOAD httpfs", "LOAD aws"),
                plan = singleViewPlan(),
                datasourceName = "external_lake",
                recorder = LakeViewOutcomeRecorder.NONE,
                lockdown = emptyList(),
            )
        initializer.initialize(spyConnection(executed))
        executed shouldBe listOf("LOAD httpfs", "LOAD aws", PRELUDE_SQL, VIEW_SQL)
        executed shouldNotContain ManagedLakeGeneration.CA_BUNDLE_WARMUP_SQL
        executed shouldNotContain CLEAR_PROXY_SQL
    }

    @Test
    fun `direct managed pool runs warm-up after views and before lockdown with no proxy toggles`() {
        val executed = mutableListOf<String>()
        val initializer =
            LakeInstanceInitializer(
                adapterInit = listOf("LOAD httpfs", "LOAD aws"),
                plan = singleViewPlan(),
                datasourceName = "managed_direct",
                recorder = LakeViewOutcomeRecorder.NONE,
                lockdown = ManagedLakeGeneration.LOCKDOWN_STATEMENTS,
            )
        initializer.initialize(spyConnection(executed))
        executed shouldBe
            listOf(
                "LOAD httpfs",
                "LOAD aws",
                PRELUDE_SQL,
                VIEW_SQL,
                ManagedLakeGeneration.CA_BUNDLE_WARMUP_SQL,
            ) + ManagedLakeGeneration.LOCKDOWN_STATEMENTS
        executed shouldNotContain CLEAR_PROXY_SQL
    }

    @Test
    fun `proxied managed pool clears http_proxy after views and restores it strictly before lockdown`() {
        val executed = mutableListOf<String>()
        val proxySet = LakeHttpBounds.proxyStatement("127.0.0.1:3128")
        var proxyActiveDuringView = false
        var currentProxy = ""
        val conn =
            spyConnection(executed) { sql ->
                when {
                    sql == CLEAR_PROXY_SQL -> currentProxy = ""
                    sql == proxySet -> currentProxy = "127.0.0.1:3128"
                    sql == VIEW_SQL -> proxyActiveDuringView = currentProxy == "127.0.0.1:3128"
                }
            }
        val initializer =
            LakeInstanceInitializer(
                adapterInit = listOf("LOAD httpfs", "LOAD aws", proxySet),
                plan = singleViewPlan(),
                datasourceName = "managed_proxied",
                recorder = LakeViewOutcomeRecorder.NONE,
                lockdown = ManagedLakeGeneration.LOCKDOWN_STATEMENTS,
            )
        initializer.initialize(conn)
        proxyActiveDuringView shouldBe true
        executed shouldBe
            listOf(
                "LOAD httpfs",
                "LOAD aws",
                PRELUDE_SQL,
                proxySet,
                VIEW_SQL,
                CLEAR_PROXY_SQL,
                ManagedLakeGeneration.CA_BUNDLE_WARMUP_SQL,
                proxySet,
            ) + ManagedLakeGeneration.LOCKDOWN_STATEMENTS
    }

    @Test
    fun `1321 - an unbundled Iceberg prelude installs its extensions before http_proxy and its view reads through it`() {
        val pool = ProxiedIcebergPool(duckdbExtensionDirectory = null)
        pool.initialize(spyConnection(pool.executed, onExecute = pool::onExecute))
        pool.proxyActiveDuringView shouldBe true
        pool.executed shouldBe
            listOf(
                ProxiedIcebergPool.FORBID_REPOSITORIES_SQL,
                "INSTALL avro",
                "LOAD avro",
                "INSTALL iceberg",
                "LOAD iceberg",
                ProxiedIcebergPool.SCHEMA_SQL,
            ) + pool.fromTheProxyOn
    }

    @Test
    fun `1321 - a bundled Iceberg prelude loads without any INSTALL before http_proxy and its view reads through it`() {
        val pool = ProxiedIcebergPool(duckdbExtensionDirectory = "/opt/duckdb/extensions")
        pool.initialize(spyConnection(pool.executed, onExecute = pool::onExecute))
        pool.proxyActiveDuringView shouldBe true
        pool.executed.filter { it.startsWith("INSTALL") }.shouldBeEmpty()
        pool.executed shouldBe
            listOf(
                ProxiedIcebergPool.FORBID_REPOSITORIES_SQL,
                "SET extension_directory = '/opt/duckdb/extensions'",
                "LOAD avro",
                "LOAD iceberg",
                ProxiedIcebergPool.SCHEMA_SQL,
            ) + pool.fromTheProxyOn
    }

    @Test
    fun `warm-up tolerates SQLException and RuntimeException independently and completes restore and lockdown`() {
        val proxySet = LakeHttpBounds.proxyStatement("127.0.0.1:3128")
        val failures: List<Pair<String, () -> Throwable>> =
            listOf(
                "SQLException" to { SQLException("simulated loopback refusal") },
                "RuntimeException" to { IllegalStateException("simulated native runtime error") },
            )
        for (proxied in listOf(false, true)) {
            for ((label, failure) in failures) {
                val executed = mutableListOf<String>()
                val adapterInit = if (proxied) listOf("LOAD httpfs", proxySet) else listOf("LOAD httpfs")
                val conn =
                    spyConnection(executed) { sql ->
                        if (sql == ManagedLakeGeneration.CA_BUNDLE_WARMUP_SQL) throw failure()
                    }
                LakeInstanceInitializer(
                    adapterInit = adapterInit,
                    plan = singleViewPlan(),
                    datasourceName = "managed_tolerate_${proxied}_$label",
                    recorder = LakeViewOutcomeRecorder.NONE,
                    lockdown = ManagedLakeGeneration.LOCKDOWN_STATEMENTS,
                ).initialize(conn)
                val expected =
                    buildList {
                        add("LOAD httpfs")
                        add(PRELUDE_SQL)
                        if (proxied) add(proxySet)
                        add(VIEW_SQL)
                        if (proxied) add(CLEAR_PROXY_SQL)
                        add(ManagedLakeGeneration.CA_BUNDLE_WARMUP_SQL)
                        if (proxied) add(proxySet)
                        addAll(ManagedLakeGeneration.LOCKDOWN_STATEMENTS)
                    }
                withClue("proxied=$proxied failure=$label") { executed shouldBe expected }
            }
        }
    }

    @Test
    fun `proxy clear, proxy restore, and every lockdown statement fail closed before issuing a lease`() {
        val proxySet = LakeHttpBounds.proxyStatement("127.0.0.1:3128")
        assertFailClosedAt("clear_http_proxy", proxySet) { sql, _ ->
            failSqlIf(sql == CLEAR_PROXY_SQL, "injected clear failure")
        }
        assertFailClosedAt("restore_http_proxy_after_ok_warmup", proxySet) { sql, seen ->
            failSqlIf(sql == proxySet && seen.count { it == proxySet } >= 2, "injected restore failure")
        }
        assertFailClosedAt("restore_http_proxy_after_throwing_warmup", proxySet) { sql, seen ->
            failSqlIf(sql == ManagedLakeGeneration.CA_BUNDLE_WARMUP_SQL, "simulated loopback refusal")
            failSqlIf(sql == proxySet && seen.count { it == proxySet } >= 2, "injected restore failure")
        }
        ManagedLakeGeneration.LOCKDOWN_STATEMENTS.forEachIndexed { index, lockdownSql ->
            assertFailClosedAt("lockdown_$index", proxySet) { sql, _ ->
                failSqlIf(sql == lockdownSql, "injected lockdown failure at $index")
            }
        }
    }

    @Test
    fun `1321 - a failing initial http_proxy set aborts the build after the prelude and before any view`() {
        val proxySet = LakeHttpBounds.proxyStatement("127.0.0.1:3128")
        assertFailClosedAt(
            label = "initial_http_proxy",
            proxySet = proxySet,
            expectedFailure = "injected initial proxy failure",
            expectedTrace = listOf("LOAD httpfs", PRELUDE_SQL, proxySet),
        ) { sql, seen ->
            failSqlIf(sql == proxySet && seen.count { it == proxySet } == 1, "injected initial proxy failure")
        }
    }

    private fun failSqlIf(
        condition: Boolean,
        message: String,
    ) {
        if (condition) throw SQLException(message)
    }

    @Test
    fun `cold isolated runtime succeeds direct HTTPS read with loopback-only warmup and enforces TLS and lockdown`() {
        val fx = requireCluster()
        fx.setStoreMode("up")
        val beforeStore = fx.relayStats().storeConnections
        val beforeCaB = fx.relayStats().caBHandshakes
        val run = fx.runColdClient(mode = "direct-healthy", proxyAddress = null)
        val afterStats = fx.relayStats()
        println(
            "TLS_WARMUP_DIRECT driver=${run.driverVersion} core=${run.coreVersion} warmup_ms=${run.warmupMs} " +
                "read_ms=${run.readMs} lo_delta=${run.warmupLoTxDelta} active_opens_delta=${run.warmupActiveOpensDelta} " +
                "attempt_fails_delta=${run.warmupAttemptFailsDelta} non_loopback_sockets=${run.warmupNonLoopbackSockets} " +
                "store_conn_warmup=${run.warmupStoreDelta} store_conn_total=${afterStats.storeConnections - beforeStore} " +
                "cab_handshakes=${afterStats.caBHandshakes - beforeCaB}",
        )
        assertAll(
            { run.warmupMs shouldBeLessThan STARTUP_BUDGET_MS },
            { run.warmupLoTxDelta shouldBeGreaterThan 0L },
            { run.warmupActiveOpensDelta shouldBeGreaterThan 0L },
            { run.warmupAttemptFailsDelta shouldBeGreaterThan 0L },
            { run.warmupNonLoopbackSockets.shouldBeEmpty() },
            { run.warmupStoreDelta shouldBe 0 },
            { run.trustedValue shouldBe TlsFixtureCluster.KNOWN_MARKER },
            { run.untrustedError.shouldNotBeNull() shouldContain TLS_VERIFY_ERROR },
            { (afterStats.caBHandshakes - beforeCaB) shouldBeGreaterThan 0 },
            { run.localFileError.shouldNotBeNull() shouldContain LOCAL_FS_DISABLED_ERROR },
            { run.lockConfigError.shouldNotBeNull() shouldContain CONFIG_LOCKED_ERROR },
        )
    }

    @Test
    fun `cold isolated runtime succeeds proxied HTTPS read with zero warmup proxy hits and enforces TLS and lockdown`() {
        val fx = requireCluster()
        fx.setStoreMode("up")
        val run = fx.runColdClient(mode = "proxied-healthy", proxyAddress = TlsFixtureCluster.ENVOY_ADDRESS)
        println(
            "TLS_WARMUP_PROXIED driver=${run.driverVersion} core=${run.coreVersion} warmup_ms=${run.warmupMs} " +
                "read_ms=${run.readMs} lo_delta=${run.warmupLoTxDelta} active_opens_delta=${run.warmupActiveOpensDelta} " +
                "non_loopback_sockets=${run.warmupNonLoopbackSockets} envoy_warmup_delta=${run.warmupEnvoyDelta} " +
                "envoy_read_delta=${run.readEnvoyDelta} http_proxy=${run.observedHttpProxy}",
        )
        assertAll(
            { run.warmupMs shouldBeLessThan STARTUP_BUDGET_MS },
            { run.warmupLoTxDelta shouldBeGreaterThan 0L },
            { run.warmupActiveOpensDelta shouldBeGreaterThan 0L },
            { run.warmupAttemptFailsDelta shouldBeGreaterThan 0L },
            { run.warmupNonLoopbackSockets.shouldBeEmpty() },
            { run.warmupEnvoyDelta shouldBe 0 },
            { run.warmupStoreDelta shouldBe 0 },
            { run.readEnvoyDelta shouldBeGreaterThan 0 },
            { run.trustedValue shouldBe TlsFixtureCluster.KNOWN_MARKER },
            { run.observedHttpProxy shouldBe TlsFixtureCluster.ENVOY_ADDRESS },
            { run.localFileError.shouldNotBeNull() shouldContain LOCAL_FS_DISABLED_ERROR },
            { run.lockConfigError.shouldNotBeNull() shouldContain CONFIG_LOCKED_ERROR },
            { run.setProxyError.shouldNotBeNull() shouldContain CONFIG_LOCKED_ERROR },
            { run.resetProxyError.shouldNotBeNull() shouldContain CONFIG_LOCKED_ERROR },
        )
        // Verify CA B untrusted certificate rejection through the unmodified single-store Envoy allowlist.
        val beforeCaB = fx.relayStats().caBHandshakes
        try {
            fx.setStoreMode("cab")
            val untrustedRun = fx.runColdClient(mode = "proxied-untrusted", proxyAddress = TlsFixtureCluster.ENVOY_ADDRESS)
            val caBDelta = fx.relayStats().caBHandshakes - beforeCaB
            println(
                "TLS_WARMUP_PROXIED_UNTRUSTED warmup_ms=${untrustedRun.warmupMs} " +
                    "envoy_warmup_delta=${untrustedRun.warmupEnvoyDelta} cab_handshakes=$caBDelta " +
                    "error=\"${untrustedRun.untrustedError?.take(160)}\"",
            )
            assertAll(
                { untrustedRun.warmupMs shouldBeLessThan STARTUP_BUDGET_MS },
                { untrustedRun.warmupEnvoyDelta shouldBe 0 },
                { caBDelta shouldBeGreaterThan 0 },
                { untrustedRun.untrustedError.shouldNotBeNull() shouldContain TLS_VERIFY_ERROR },
            )
        } finally {
            fx.setStoreMode("up")
        }
    }

    @Test
    fun `target driver direct and proxied trusted reads require the cold engine warmup`() {
        val fixture = requireCluster()
        fixture.setStoreMode("up")
        val routes = listOf("direct" to null, "proxied" to TlsFixtureCluster.ENVOY_ADDRESS)
        routes.forEach { (route, proxy) ->
            val healthy = fixture.runColdClient("$route-healthy", proxy)
            val omitted = fixture.runColdClient("$route-omitted", proxy)
            println(
                "TLS_WARMUP_PAIR route=$route driver=${omitted.driverVersion} core=${omitted.coreVersion} " +
                    "warmup_ms=${healthy.warmupMs} omitted_ms=${omitted.warmupMs} " +
                    "warmup_proxy=${healthy.warmupEnvoyDelta} omitted_proxy=${omitted.warmupEnvoyDelta} " +
                    "warmup_read_proxy=${healthy.readEnvoyDelta} omitted_read_proxy=${omitted.readEnvoyDelta} " +
                    "warmup_sockets=${healthy.warmupNonLoopbackSockets} omitted_sockets=${omitted.warmupNonLoopbackSockets} " +
                    "trusted_error=${omitted.trustedError}",
            )
            assertAll(
                { healthy.trustedValue shouldBe TlsFixtureCluster.KNOWN_MARKER },
                { omitted.trustedValue shouldBe null },
                { omitted.trustedError.shouldNotBeNull() shouldContain "Cannot read a CA certificate bundle" },
                { omitted.warmupMs shouldBeLessThan STARTUP_BUDGET_MS },
                { omitted.warmupEnvoyDelta shouldBe 0 },
                { omitted.warmupStoreDelta shouldBe 0 },
                { omitted.warmupNonLoopbackSockets.shouldBeEmpty() },
                { omitted.localFileError.shouldNotBeNull() shouldContain LOCAL_FS_DISABLED_ERROR },
                { omitted.lockConfigError.shouldNotBeNull() shouldContain CONFIG_LOCKED_ERROR },
            )
        }
    }

    @Test
    fun `cold isolated runtime finishes under 5s during store outage and reads trusted value on same generation after restore`() {
        val fx = requireCluster()
        for ((label, proxyAddress) in listOf("direct" to null, "proxied" to TlsFixtureCluster.ENVOY_ADDRESS)) {
            try {
                fx.setStoreMode("down")
                val run =
                    fx.runColdClientWithOutageRecovery(
                        mode = "outage-recovery",
                        proxyAddress = proxyAddress,
                        restoreEndpoint = { fx.setStoreMode("up") },
                    )
                println(
                    "TLS_WARMUP_STORE_OUTAGE topology=$label warmup_ms=${run.warmupMs} read_ms=${run.readMs} " +
                        "lo_delta=${run.warmupLoTxDelta} non_loopback_sockets=${run.warmupNonLoopbackSockets} " +
                        "envoy_warmup_delta=${run.warmupEnvoyDelta} envoy_read_delta=${run.readEnvoyDelta} " +
                        "same_generation=${run.sameGeneration} http_proxy=${run.observedHttpProxy} value=${run.trustedValue}",
                )
                assertAll(
                    { run.warmupMs shouldBeLessThan STARTUP_BUDGET_MS },
                    { run.warmupLoTxDelta shouldBeGreaterThan 0L },
                    { run.warmupNonLoopbackSockets.shouldBeEmpty() },
                    { run.warmupStoreDelta shouldBe 0 },
                    { run.warmupEnvoyDelta shouldBe 0 },
                    { run.sameGeneration shouldBe true },
                    { run.trustedValue shouldBe TlsFixtureCluster.KNOWN_MARKER },
                    {
                        if (proxyAddress != null) {
                            run.readEnvoyDelta shouldBeGreaterThan 0
                        }
                    },
                )
            } finally {
                fx.setStoreMode("up")
            }
        }
    }

    @Test
    fun `cold isolated runtime finishes under 5s with closed or stalled proxy and reads through Envoy on same generation after restore`() {
        val fx = requireCluster()
        fx.setStoreMode("up")
        for (outageMode in listOf("closed", "stalled")) {
            try {
                fx.setProxyMode(outageMode)
                val run =
                    fx.runColdClientWithOutageRecovery(
                        mode = "outage-recovery",
                        proxyAddress = TlsFixtureCluster.PROXY_RELAY_ADDRESS,
                        restoreEndpoint = { fx.setProxyMode("envoy") },
                    )
                println(
                    "TLS_WARMUP_PROXY_OUTAGE mode=$outageMode warmup_ms=${run.warmupMs} read_ms=${run.readMs} " +
                        "lo_delta=${run.warmupLoTxDelta} active_opens_delta=${run.warmupActiveOpensDelta} " +
                        "non_loopback_sockets=${run.warmupNonLoopbackSockets} proxy_relay_warmup_delta=${run.warmupProxyRelayDelta} " +
                        "envoy_warmup_delta=${run.warmupEnvoyDelta} envoy_read_delta=${run.readEnvoyDelta} " +
                        "same_generation=${run.sameGeneration} http_proxy=${run.observedHttpProxy}",
                )
                assertAll(
                    { run.warmupMs shouldBeLessThan STARTUP_BUDGET_MS },
                    { run.warmupLoTxDelta shouldBeGreaterThan 0L },
                    { run.warmupActiveOpensDelta shouldBeGreaterThan 0L },
                    { run.warmupNonLoopbackSockets.shouldBeEmpty() },
                    { run.warmupProxyRelayDelta shouldBe 0 },
                    { run.warmupEnvoyDelta shouldBe 0 },
                    { run.readEnvoyDelta shouldBeGreaterThan 0 },
                    { run.sameGeneration shouldBe true },
                    { run.observedHttpProxy shouldBe TlsFixtureCluster.PROXY_RELAY_ADDRESS },
                    { run.trustedValue shouldBe TlsFixtureCluster.KNOWN_MARKER },
                )
            } finally {
                fx.setProxyMode("envoy")
            }
        }
    }

    @Test
    fun `fixture Docker port bindings publish MinIO and relay on 127_0_0_1 only and reject wildcard or unexpected bindings`() {
        verifyLiveClusterBindings()
        verifyGuardRejectsWildcardAndUnexpectedBindings()
    }

    private fun verifyLiveClusterBindings() {
        val fx = requireCluster()
        val live = fx.verifyClusterPortBindings()
        live.getValue("minio") shouldStartWith "${TlsFixtureCluster.MINIO_PORT}/tcp->127.0.0.1:"
        live.getValue("relay") shouldStartWith "${TlsFixtureCluster.CONTROL_PORT}/tcp->127.0.0.1:"
        live.getValue("envoy") shouldBe "none"
        if (fx.lastClientPortBindings == null) {
            fx.runColdClient(mode = "direct-healthy", proxyAddress = null)
        }
        fx.lastClientPortBindings shouldBe "none"
    }

    private fun verifyGuardRejectsWildcardAndUnexpectedBindings() {
        val minioPort = TlsFixtureCluster.MINIO_PORT
        val relayPort = TlsFixtureCluster.CONTROL_PORT
        val storeRelayPort = TlsFixtureCluster.STORE_RELAY_PORT
        val envoyPort = TlsFixtureCluster.ENVOY_PORT
        for (wildcard in listOf(Ports.Binding.empty(), Ports.Binding("0.0.0.0", "32768"), Ports.Binding("::", "32768"))) {
            shouldThrow<IllegalStateException> {
                TlsHostPortBindingGuard.verifyBindingsMap("relay", mapOf(ExposedPort.tcp(relayPort) to arrayOf(wildcard)), setOf(relayPort))
            }.message.orEmpty() shouldContain "Non-loopback hostIp on relay $relayPort/tcp"
        }
        shouldThrow<IllegalStateException> {
            TlsHostPortBindingGuard.verifyBindingsMap(
                "minio",
                mapOf(ExposedPort.tcp(minioPort) to arrayOf(Ports.Binding("127.0.0.1", "32768"), Ports.Binding("::", "32768"))),
                setOf(minioPort),
            )
        }.message.orEmpty() shouldContain "Non-loopback hostIp on minio $minioPort/tcp"
        shouldThrow<IllegalStateException> {
            TlsHostPortBindingGuard.verifyBindingsMap("minio", emptyMap(), setOf(minioPort))
        }.message.orEmpty() shouldContain "missing"
        shouldThrow<IllegalStateException> {
            TlsHostPortBindingGuard.verifyBindingsMap(
                "relay",
                mapOf(
                    ExposedPort.tcp(relayPort) to arrayOf(Ports.Binding("127.0.0.1", "32768")),
                    ExposedPort.tcp(storeRelayPort) to arrayOf(Ports.Binding("127.0.0.1", "32769")),
                ),
                setOf(relayPort),
            )
        }.message.orEmpty() shouldContain "unexpected"
        shouldThrow<IllegalStateException> {
            TlsHostPortBindingGuard.verifyBindingsMap(
                "envoy",
                mapOf(ExposedPort.tcp(envoyPort) to arrayOf(Ports.Binding("127.0.0.1", "32768"))),
                emptySet(),
            )
        }.message.orEmpty() shouldContain "unexpected"
        shouldThrow<IllegalStateException> {
            TlsHostPortBindingGuard.verifyBindingsMap(
                "relay",
                mapOf(ExposedPort.tcp(relayPort) to arrayOf(Ports.Binding("127.0.0.1", ""))),
                setOf(relayPort),
            )
        }.message.orEmpty() shouldContain "Unresolved host port on relay $relayPort/tcp"
        TlsHostPortBindingGuard.verifyBindingsMap("envoy", mapOf(ExposedPort.tcp(10000) to null), emptySet()) shouldBe "none"
        TlsHostPortBindingGuard.verifyBindingsMap("envoy", emptyMap(), emptySet()) shouldBe "none"
    }

    /**
     * Opens an owner whose initializer fails where [onExecute] throws, and proves the fail-closed outcome. With
     * [expectedFailure] the throwable (or a cause) must carry that text; with [expectedTrace] the statements executed
     * must be exactly those, which is what tells an initial `SET http_proxy` from the identical restore.
     */
    private fun assertFailClosedAt(
        label: String,
        proxySet: String,
        expectedFailure: String? = null,
        expectedTrace: List<String>? = null,
        onExecute: (String, List<String>) -> Unit,
    ) {
        val executed = mutableListOf<String>()
        val closed = AtomicBoolean(false)
        val duplicateInvoked = AtomicBoolean(false)
        val raw =
            spyConnection(
                executed = executed,
                onClose = { closed.set(true) },
                onDuplicate = { duplicateInvoked.set(true) },
                onExecute = { sql -> onExecute(sql, executed) },
            )
        val delegate = singleConnectionDataSource(raw)
        val initializer =
            LakeInstanceInitializer(
                adapterInit = listOf("LOAD httpfs", proxySet),
                plan = singleViewPlan(),
                datasourceName = "managed_fail_$label",
                recorder = LakeViewOutcomeRecorder.NONE,
                lockdown = ManagedLakeGeneration.LOCKDOWN_STATEMENTS,
            )
        val failure = runCatching { LakeInstanceOwner.open(delegate, "managed_fail_$label", initializer::initialize) }.exceptionOrNull()
        withClue("fail-closed boundary $label must throw before returning owner") {
            failure.shouldNotBeNull()
            closed.get() shouldBe true
            duplicateInvoked.get() shouldBe false
            expectedFailure?.let { text ->
                generateSequence(failure) { it.cause }.joinToString(" <- ") { it.message.orEmpty() } shouldContain text
            }
            expectedTrace?.let { executed shouldBe it }
        }
        // The LakeInstanceOwner.open spy checks above inject failures at `SET http_proxy = ''`, `SET http_proxy = '...'`
        // restore, and each of the 3 LOCKDOWN_STATEMENTS. Here, exercise ConnectionPoolManager.buildHikariPool on real
        // in-memory DuckDB to prove an openLakeInstance initializer failure aborts pool construction before returning a
        // HikariDataSource.
        if (label == "lockdown_0") {
            val ds =
                Datasource(
                    name = "managed_pool_fail",
                    displayName = "Managed fail",
                    description = "Fail-closed pool build check",
                    dialect = Dialect.LAKE,
                    jdbcUrl = "jdbc:duckdb::memory:",
                    isReadonly = true,
                )
            val badPlan = LakeViewPlan(listOf("INVALID SQL SYNTAX FOR PRELUDE"), emptyList(), emptyList())
            val badInit = LakeViewInit(ds.name, badPlan, LakeViewOutcomeRecorder.NONE, ManagedLakeGeneration(ds.name, emptyList()))
            val poolError = runCatching { ConnectionPoolManager.buildHikariPool(ds, lakeViews = badInit) }.exceptionOrNull()
            poolError.shouldNotBeNull()
        }
    }

    private fun singleViewPlan(): LakeViewPlan =
        LakeViewPlan(
            prelude = listOf(PRELUDE_SQL),
            views =
                listOf(
                    LakeViewPlan.View(
                        table =
                            LakeRegisteredTable(
                                namespace = listOf("sales"),
                                name = "trips",
                                format = "parquet",
                                location = "s3://bucket/trips.parquet",
                            ),
                        sql = VIEW_SQL,
                        emissionError = null,
                    ),
                ),
            postlude = emptyList(),
        )

    private fun spyConnection(
        executed: MutableList<String>,
        onClose: () -> Unit = {},
        onDuplicate: () -> Unit = {},
        onExecute: (String) -> Unit = {},
    ): Connection {
        val stmt =
            Proxy.newProxyInstance(Statement::class.java.classLoader, arrayOf(Statement::class.java)) { _, method, args ->
                when (method.name) {
                    "execute" -> {
                        val sql = args[0] as String
                        executed += sql
                        onExecute(sql)
                        true
                    }

                    "close" -> {
                        null
                    }

                    "isClosed" -> {
                        false
                    }

                    else -> {
                        defaultValue(method.returnType)
                    }
                }
            } as Statement
        return Proxy.newProxyInstance(
            SpyDuckConnection::class.java.classLoader,
            arrayOf(SpyDuckConnection::class.java),
        ) { proxy, method, _ ->
            when (method.name) {
                "createStatement" -> {
                    stmt
                }

                "duplicate" -> {
                    onDuplicate()
                    proxy
                }

                "close" -> {
                    onClose()
                    null
                }

                "isClosed" -> {
                    false
                }

                else -> {
                    defaultValue(method.returnType)
                }
            }
        } as Connection
    }

    private fun singleConnectionDataSource(connection: Connection): DataSource =
        Proxy.newProxyInstance(DataSource::class.java.classLoader, arrayOf(DataSource::class.java)) { _, method, _ ->
            when (method.name) {
                "getConnection" -> connection
                else -> defaultValue(method.returnType)
            }
        } as DataSource

    private fun defaultValue(type: Class<*>): Any? =
        when (type) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            else -> null
        }

    /** Exposes DuckDB's reflective `duplicate()` contract for in-JVM [LakeInstanceOwner.open] spy checks. */
    private interface SpyDuckConnection : Connection {
        fun duplicate(): Connection
    }

    companion object {
        private const val PRELUDE_SQL = "CREATE SCHEMA IF NOT EXISTS sales"
        private const val VIEW_SQL = "CREATE OR REPLACE VIEW sales.trips AS SELECT 1 AS id"
        private const val CLEAR_PROXY_SQL = "SET http_proxy = ''"
        private const val STARTUP_BUDGET_MS = 5_000L
        private const val TLS_VERIFY_ERROR = "SSL peer certificate or SSH remote key was not OK"
        private const val LOCAL_FS_DISABLED_ERROR = "File system LocalFileSystem has been disabled by configuration"
        private const val CONFIG_LOCKED_ERROR = "the configuration has been locked"
    }
}

/**
 * #1321: one proxied managed pool over one registered Iceberg table, with the plan the real planner emits for
 * [duckdbExtensionDirectory]. [onExecute] models the engine's `http_proxy` value, so the view can be asked whether
 * the proxy was set when it ran.
 */
private class ProxiedIcebergPool(
    duckdbExtensionDirectory: String?,
) {
    val executed = mutableListOf<String>()
    var proxyActiveDuringView = false
        private set

    private var currentProxy = ""
    private val proxySet = LakeHttpBounds.proxyStatement(PROXY_ADDRESS)
    private val plan =
        LakeViewStatements.planForTables(
            listOf(LakeRegisteredTable(listOf("lake"), "events", format = "iceberg", location = "s3://bucket/iceberg/events")),
            LakeDialectAdapter(),
            duckdbExtensionDirectory,
        )

    /** The proxy set and everything after it: the view, the warm-up between its clear and restore, the lockdown. */
    val fromTheProxyOn: List<String> =
        listOf(proxySet, VIEW_SQL, CLEAR_PROXY_SQL, ManagedLakeGeneration.CA_BUNDLE_WARMUP_SQL, proxySet) +
            ManagedLakeGeneration.LOCKDOWN_STATEMENTS

    fun onExecute(sql: String) {
        when (sql) {
            CLEAR_PROXY_SQL -> currentProxy = ""
            proxySet -> currentProxy = PROXY_ADDRESS
            VIEW_SQL -> proxyActiveDuringView = currentProxy == PROXY_ADDRESS
        }
    }

    fun initialize(connection: Connection) {
        LakeInstanceInitializer(
            adapterInit = listOf(FORBID_REPOSITORIES_SQL, proxySet),
            plan = plan,
            datasourceName = "managed_iceberg_proxied",
            recorder = LakeViewOutcomeRecorder.NONE,
            lockdown = ManagedLakeGeneration.LOCKDOWN_STATEMENTS,
        ).initialize(connection)
    }

    companion object {
        const val FORBID_REPOSITORIES_SQL = "SET GLOBAL allow_extension_repositories = 'forbidden'"
        const val SCHEMA_SQL = "CREATE SCHEMA IF NOT EXISTS \"lake\""
        private const val PROXY_ADDRESS = "127.0.0.1:3128"
        private const val CLEAR_PROXY_SQL = "SET http_proxy = ''"
        private const val VIEW_SQL =
            "CREATE OR REPLACE VIEW \"lake\".\"events\" AS SELECT * FROM iceberg_scan('s3://bucket/iceberg/events')"
    }
}

private data class RelayStats(
    val storeConnections: Int,
    val caBHandshakes: Int,
    val proxyRelayConnections: Int,
)

private data class ColdClientResult(
    val driverVersion: String,
    val coreVersion: String,
    val warmupMs: Long,
    val readMs: Long,
    val warmupLoTxDelta: Long,
    val warmupActiveOpensDelta: Long,
    val warmupAttemptFailsDelta: Long,
    val warmupNonLoopbackSockets: List<String>,
    val warmupStoreDelta: Int,
    val warmupProxyRelayDelta: Int,
    val warmupEnvoyDelta: Int,
    val readEnvoyDelta: Int,
    val sameGeneration: Boolean,
    val trustedValue: String?,
    val trustedError: String?,
    val untrustedError: String?,
    val localFileError: String?,
    val lockConfigError: String?,
    val observedHttpProxy: String?,
    val setProxyError: String?,
    val resetProxyError: String?,
)

/** Live resource IDs and host port bindings of a [TlsFixtureCluster], captured while the cluster is still running. */
private data class LiveFixtureHandles(
    val workDir: Path,
    val networkId: String,
    val minioContainerId: String,
    val envoyContainerId: String,
    val relayContainerId: String,
    val bindings: Map<String, String>,
)

/**
 * The Docker operations a [TlsFixtureCluster] cleans up with. Docker's own label list is the inventory of what
 * the cluster owns, so nothing here depends on a Testcontainers handle: those drop a resource's ID, and swallow
 * a refused removal, before anyone can tell that it survived.
 */
private interface TlsFixtureDocker {
    /** IDs of every container, in any state, labelled with [fixtureId]. */
    fun containerIds(fixtureId: String): List<String>

    /** IDs of every network labelled with [fixtureId]. */
    fun networkIds(fixtureId: String): List<String>

    /** Force-removes one container; one that is already absent is success. */
    fun removeContainer(containerId: String)

    /** Removes one network; one that is already absent is success. */
    fun removeNetwork(networkId: String)
}

private object LiveTlsFixtureDocker : TlsFixtureDocker {
    override fun containerIds(fixtureId: String): List<String> =
        DockerClientFactory
            .instance()
            .client()
            .listContainersCmd()
            .withShowAll(true)
            .withLabelFilter(mapOf(TlsFixtureCluster.FIXTURE_LABEL to fixtureId))
            .exec()
            .map { it.id }

    override fun networkIds(fixtureId: String): List<String> =
        DockerClientFactory
            .instance()
            .client()
            .listNetworksCmd()
            .withFilter("label", listOf("${TlsFixtureCluster.FIXTURE_LABEL}=$fixtureId"))
            .exec()
            .map { it.id }

    override fun removeContainer(containerId: String) {
        try {
            DockerClientFactory
                .instance()
                .client()
                .removeContainerCmd(containerId)
                .withForce(true)
                .withRemoveVolumes(true)
                .exec()
        } catch (_: NotFoundException) {
            // Already absent: the outcome the caller asked for.
        }
    }

    override fun removeNetwork(networkId: String) {
        try {
            DockerClientFactory
                .instance()
                .client()
                .removeNetworkCmd(networkId)
                .exec()
        } catch (_: NotFoundException) {
            // Already absent: the outcome the caller asked for.
        }
    }
}

/** #1228 — the one release routine behind [TlsFixtureCluster.start]'s rollback and [TlsFixtureCluster.close]. */
private object TlsFixtureCleanup {
    /**
     * Removes everything Docker lists under [fixtureId], asks Docker again to confirm, then runs [deleteWorkDir].
     * Every step is attempted whatever the earlier ones did. Never throws: each failure, and each resource that is
     * still listed after the removals, is one entry of the returned list.
     */
    fun release(
        docker: TlsFixtureDocker,
        fixtureId: String,
        deleteWorkDir: () -> Unit,
    ): List<Throwable> {
        val problems = mutableListOf<Throwable>()
        for (id in listOrRecord(problems) { docker.containerIds(fixtureId) }) {
            attempt(problems) { docker.removeContainer(id) }
        }
        for (id in listOrRecord(problems) { docker.networkIds(fixtureId) }) {
            attempt(problems) { docker.removeNetwork(id) }
        }
        recordSurvivors(problems, docker, fixtureId)
        attempt(problems, deleteWorkDir)
        return problems
    }

    private fun recordSurvivors(
        problems: MutableList<Throwable>,
        docker: TlsFixtureDocker,
        fixtureId: String,
    ) {
        for (id in listOrRecord(problems) { docker.containerIds(fixtureId) }) {
            problems += IllegalStateException("TLS fixture container $id is still present after cleanup")
        }
        for (id in listOrRecord(problems) { docker.networkIds(fixtureId) }) {
            problems += IllegalStateException("TLS fixture network $id is still present after cleanup")
        }
    }

    private fun listOrRecord(
        problems: MutableList<Throwable>,
        list: () -> List<String>,
    ): List<String> {
        var ids = emptyList<String>()
        attempt(problems) { ids = list() }
        return ids
    }

    private fun attempt(
        problems: MutableList<Throwable>,
        step: () -> Unit,
    ) {
        try {
            step()
        } catch (
            @Suppress("TooGenericExceptionCaught") problem: Throwable,
        ) {
            problems += problem
        }
    }
}

/**
 * #1228 (Cadence rounds 6 and 7 `F1`) — what a failed [TlsFixtureCluster.start] leaves behind and reports: every
 * owned container, the bridge network and the throwaway-certificate `workDir` are released, the startup exception
 * stays the one thrown, and a cleanup error or a surviving resource rides along via [Throwable.addSuppressed].
 */
private object TlsFixtureRollbackChecks {
    private const val CONTROLLED_STARTUP_FAILURE = "Simulated post-relay startup failure"

    fun verifyControlledStartupFailureReleasesResources() {
        var captured: LiveFixtureHandles? = null
        lateinit var failingCluster: TlsFixtureCluster
        failingCluster =
            TlsFixtureCluster(
                afterRelayStartedHook = { live ->
                    captured = live
                    assertLiveResourcesPresentBeforeFailure(live)
                    assertInventoryEquals(failingCluster.fixtureId, live)
                    throw IllegalStateException(CONTROLLED_STARTUP_FAILURE)
                },
            )
        try {
            val thrown = shouldThrow<IllegalStateException> { failingCluster.start() }
            thrown.message shouldBe CONTROLLED_STARTUP_FAILURE
            assertLiveResourcesReleasedAfterFailure(captured.shouldNotBeNull())
            assertInventoryEmpty(failingCluster.fixtureId)
            thrown.suppressed.toList().shouldBeEmpty()
        } finally {
            emergencyCleanup(failingCluster.fixtureId, captured?.workDir)
        }
    }

    fun verifyRollbackReportsWhatSurvives() {
        val primary = IllegalStateException(CONTROLLED_STARTUP_FAILURE)
        val networkError = IllegalStateException("Simulated network removal failure")
        var captured: LiveFixtureHandles? = null
        val docker =
            object : TlsFixtureDocker by LiveTlsFixtureDocker {
                override fun removeContainer(containerId: String) {
                    // The relay's removal "succeeds" without removing it, as Testcontainers' best-effort reaper can.
                    if (containerId != captured?.relayContainerId) LiveTlsFixtureDocker.removeContainer(containerId)
                }

                override fun removeNetwork(networkId: String): Unit = throw networkError
            }
        val failingCluster =
            TlsFixtureCluster(
                afterRelayStartedHook = { live ->
                    captured = live
                    assertLiveResourcesPresentBeforeFailure(live)
                    throw primary
                },
                docker = docker,
            )
        try {
            val thrown = shouldThrow<IllegalStateException> { failingCluster.start() }
            (thrown === primary) shouldBe true
            val live = captured.shouldNotBeNull()
            assertSurvivorsReported(thrown.suppressed.toList(), networkError, live)
            isContainerPresent(live.envoyContainerId) shouldBe false
            isContainerPresent(live.minioContainerId) shouldBe false
            isContainerPresent(live.relayContainerId) shouldBe true
            isNetworkPresent(live.networkId) shouldBe true
            live.workDir.exists() shouldBe false
            LiveTlsFixtureDocker.removeContainer(live.relayContainerId)
            LiveTlsFixtureDocker.removeNetwork(live.networkId)
            isContainerPresent(live.relayContainerId) shouldBe false
            isNetworkPresent(live.networkId) shouldBe false
            println("TLS_FIXTURE_ROLLBACK_REPORTS survivor=reported removal_error=reported later_steps=ran")
        } finally {
            emergencyCleanup(failingCluster.fixtureId, captured?.workDir)
        }
    }

    fun verifyEarlyFailureAddsNoDiagnostics() {
        val primary = IllegalStateException("Simulated early startup failure")
        var workDir: Path? = null
        var removals = 0
        val docker =
            object : TlsFixtureDocker by LiveTlsFixtureDocker {
                override fun removeContainer(containerId: String) {
                    removals++
                    LiveTlsFixtureDocker.removeContainer(containerId)
                }

                override fun removeNetwork(networkId: String) {
                    removals++
                    LiveTlsFixtureDocker.removeNetwork(networkId)
                }
            }
        val failingCluster = earlyFailingCluster(primary, docker) { workDir = it }
        try {
            val thrown = shouldThrow<IllegalStateException> { failingCluster.start() }
            (thrown === primary) shouldBe true
            thrown.suppressed.toList().shouldBeEmpty()
            removals shouldBe 0
            assertInventoryEmpty(failingCluster.fixtureId)
            workDir.shouldNotBeNull().exists() shouldBe false
            println("TLS_FIXTURE_EARLY_ROLLBACK diagnostics=0 removals=$removals workdir_gone=true")
        } finally {
            emergencyCleanup(failingCluster.fixtureId, workDir)
        }
    }

    fun verifyUnlistableDockerIsReported() {
        val primary = IllegalStateException("Simulated early startup failure")
        val listError = IllegalStateException("Simulated Docker list failure")
        var workDir: Path? = null
        val docker =
            object : TlsFixtureDocker by LiveTlsFixtureDocker {
                override fun containerIds(fixtureId: String): List<String> = throw listError

                override fun networkIds(fixtureId: String): List<String> = throw listError
            }
        val failingCluster = earlyFailingCluster(primary, docker) { workDir = it }
        try {
            val thrown = shouldThrow<IllegalStateException> { failingCluster.start() }
            (thrown === primary) shouldBe true
            assertOnlyListErrors(thrown.suppressed.toList(), listError)
            workDir.shouldNotBeNull().exists() shouldBe false
            val closeError = shouldThrow<IllegalStateException> { failingCluster.close() }
            assertOnlyListErrors(closeError.suppressed.toList(), listError)
        } finally {
            emergencyCleanup(failingCluster.fixtureId, workDir)
        }
    }

    /** A cluster whose startup fails before it has asked Docker for anything, once [onWorkDir] has seen a real `workDir`. */
    private fun earlyFailingCluster(
        primary: Throwable,
        docker: TlsFixtureDocker,
        onWorkDir: (Path) -> Unit,
    ): TlsFixtureCluster =
        TlsFixtureCluster(
            afterWorkDirCreatedHook = { workDir ->
                onWorkDir(workDir)
                workDir.exists() shouldBe true
                throw primary
            },
            docker = docker,
        )

    private fun assertOnlyListErrors(
        suppressed: List<Throwable>,
        listError: Throwable,
    ) {
        suppressed.isNotEmpty() shouldBe true
        suppressed.all { it === listError } shouldBe true
    }

    private fun assertSurvivorsReported(
        suppressed: List<Throwable>,
        networkError: Throwable,
        live: LiveFixtureHandles,
    ) {
        suppressed.size shouldBe 3
        suppressed.count { it === networkError } shouldBe 1
        val residuals = suppressed.filter { it !== networkError }.map { it.message.orEmpty() }
        residuals.count { it.contains("container ${live.relayContainerId}") } shouldBe 1
        residuals.count { it.contains("network ${live.networkId}") } shouldBe 1
    }

    private fun assertInventoryEquals(
        fixtureId: String,
        live: LiveFixtureHandles,
    ) {
        val expected = setOf(live.minioContainerId, live.envoyContainerId, live.relayContainerId)
        LiveTlsFixtureDocker.containerIds(fixtureId).toSet() shouldBe expected
        LiveTlsFixtureDocker.networkIds(fixtureId) shouldBe listOf(live.networkId)
    }

    private fun assertInventoryEmpty(fixtureId: String) {
        LiveTlsFixtureDocker.containerIds(fixtureId).shouldBeEmpty()
        LiveTlsFixtureDocker.networkIds(fixtureId).shouldBeEmpty()
    }

    private fun assertLiveResourcesPresentBeforeFailure(live: LiveFixtureHandles) {
        live.bindings.getValue("minio") shouldStartWith "${TlsFixtureCluster.MINIO_PORT}/tcp->127.0.0.1:"
        live.bindings.getValue("relay") shouldStartWith "${TlsFixtureCluster.CONTROL_PORT}/tcp->127.0.0.1:"
        live.bindings.getValue("envoy") shouldBe "none"
        isContainerPresent(live.minioContainerId) shouldBe true
        isContainerPresent(live.envoyContainerId) shouldBe true
        isContainerPresent(live.relayContainerId) shouldBe true
        isNetworkPresent(live.networkId) shouldBe true
        live.workDir.resolve("certs/ca-a.key").exists() shouldBe true
    }

    private fun assertLiveResourcesReleasedAfterFailure(live: LiveFixtureHandles) {
        isContainerPresent(live.relayContainerId) shouldBe false
        isContainerPresent(live.envoyContainerId) shouldBe false
        isContainerPresent(live.minioContainerId) shouldBe false
        isNetworkPresent(live.networkId) shouldBe false
        live.workDir.exists() shouldBe false
        println("TLS_FIXTURE_STARTUP_CLEANUP relay_gone=true envoy_gone=true minio_gone=true network_gone=true workdir_gone=true")
    }

    private fun isContainerPresent(containerId: String): Boolean {
        val docker = DockerClientFactory.instance().client()
        return try {
            docker.inspectContainerCmd(containerId).exec()
            true
        } catch (_: NotFoundException) {
            false
        }
    }

    private fun isNetworkPresent(networkId: String): Boolean {
        val docker = DockerClientFactory.instance().client()
        return try {
            docker.inspectNetworkCmd().withNetworkId(networkId).exec()
            true
        } catch (_: NotFoundException) {
            false
        }
    }

    /** Safety net for a check that went red first: best effort, and deliberately not the routine under test. */
    private fun emergencyCleanup(
        fixtureId: String,
        workDir: Path?,
    ) {
        val docker = LiveTlsFixtureDocker
        runCatching { docker.containerIds(fixtureId).forEach { id -> runCatching { docker.removeContainer(id) } } }
        runCatching { docker.networkIds(fixtureId).forEach { id -> runCatching { docker.removeNetwork(id) } } }
        runCatching { workDir?.toFile()?.deleteRecursively() }
    }
}

/**
 * Containerized TLS test cluster on an isolated Docker bridge network:
 * - MinIO ([LakeConnectivityIntegrationTest.MINIO_IMAGE]) over HTTPS with throwaway CA A cert
 * - Relay container (`eclipse-temurin:21-jre` from `Dockerfile`) hosting toggleable store relay, CA B TLS listener,
 *   and toggleable proxy relay (closed / stalled / Envoy)
 * - Shipped Envoy (`deploy/compose.yml` `services.egress-proxy.image`) running the rendered store-allowlist JSON config
 *   plus a test-only countable HTTP access logger (`DP_EGRESS_EVENT`) with zero request fields, headers, or credentials
 * - Pre-verified local DuckDB extension bundle (`httpfs` + `aws` checked against `deploy/duckdb-extensions.sha256`)
 *
 * Every container and the bridge network carry [FIXTURE_LABEL] = [fixtureId]; whatever Docker lists under that
 * label is what the cluster owns and cleans up.
 */
private class TlsFixtureCluster(
    private val afterRelayStartedHook: ((LiveFixtureHandles) -> Unit)? = null,
    private val afterWorkDirCreatedHook: ((Path) -> Unit)? = null,
    private val docker: TlsFixtureDocker = LiveTlsFixtureDocker,
) : AutoCloseable {
    /** The [FIXTURE_LABEL] value of this instance alone. Declared above `network`, which carries it. */
    val fixtureId: String =
        "dp1228-" +
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(12)
    private val json = ObjectMapper()
    private val yaml = ObjectMapper(YAMLFactory())
    private val repoRoot = findRepoRoot()
    private lateinit var workDir: Path
    private lateinit var coordDir: Path
    private val accessKey =
        "dpkey" +
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(12)
    private val secretKey = "dpval" + UUID.randomUUID().toString().replace("-", "")
    private val caBStorePass =
        "p" +
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(16)
    private val network: Network =
        Network
            .builder()
            .createNetworkCmdModifier { cmd -> cmd.withLabels(mapOf(FIXTURE_LABEL to fixtureId)) }
            .build()
    private val temurinImage: String = readDockerfileBaseImage(repoRoot)
    private val envoyImage: String = readComposeEnvoyImage(repoRoot)
    private lateinit var cpMount: TlsExtensionStage.ClasspathMount
    private lateinit var extensionDir: Path
    private lateinit var caACertPath: Path
    private lateinit var minio: GenericContainer<*>
    private lateinit var relay: GenericContainer<*>
    private lateinit var envoy: GenericContainer<*>
    var lastClientPortBindings: String? = null
        private set

    fun start() {
        try {
            workDir = Files.createTempDirectory("dp1228-tls-fixture")
            coordDir = Files.createDirectories(workDir.resolve("coord")).also { it.toFile().setWritable(true, false) }
            afterWorkDirCreatedHook?.invoke(workDir)
            val certsDir = Files.createDirectories(workDir.resolve("certs"))
            TlsCertGenerator.generateAll(certsDir, MINIO_ALIAS, RELAY_ALIAS, caBStorePass)
            caACertPath = certsDir.resolve("ca-a.crt")
            extensionDir =
                VerifiedDuckDbExtensions.prepareVerifiedExtensions(repoRoot, workDir.resolve("extensions"), listOf("httpfs", "aws"))
            cpMount = TlsExtensionStage.stageClasspath(workDir.resolve("cp"))
            startMinio(certsDir)
            seedKnownObject()
            startEnvoy()
            startRelay(certsDir)
            val bindings = verifyClusterPortBindings()
            println(
                "TLS_FIXTURE_PORT_BINDINGS minio=${bindings.getValue("minio")} " +
                    "relay=${bindings.getValue("relay")} envoy=${bindings.getValue("envoy")}",
            )
            println(
                "TLS_FIXTURE_IMAGES minio=${LakeConnectivityIntegrationTest.MINIO_IMAGE} " +
                    "envoy=$envoyImage client=$temurinImage",
            )
        } catch (
            @Suppress("TooGenericExceptionCaught") primary: Throwable,
        ) {
            releaseResources().filter { it !== primary }.forEach { primary.addSuppressed(it) }
            throw primary
        }
    }

    fun setStoreMode(mode: String) {
        controlPost("/store/$mode")
    }

    fun setProxyMode(mode: String) {
        controlPost("/proxy/$mode")
    }

    fun closeActiveTunnels() {
        controlPost("/close-tunnels")
    }

    fun relayStats(): RelayStats {
        val node = json.readTree(controlGet("/stats"))
        return RelayStats(
            storeConnections = node.path("storeConnections").asInt(),
            caBHandshakes = node.path("caBHandshakes").asInt(),
            proxyRelayConnections = node.path("proxyRelayConnections").asInt(),
        )
    }

    fun envoyEventCount(): Int =
        envoy
            .getLogs(OutputFrame.OutputType.STDOUT)
            .lineSequence()
            .count { it.trim() == ENVOY_EVENT_MARKER }

    fun verifyClusterPortBindings(): Map<String, String> =
        mapOf(
            "minio" to TlsHostPortBindingGuard.verifyLiveContainer("minio", minio, setOf(MINIO_PORT)),
            "relay" to TlsHostPortBindingGuard.verifyLiveContainer("relay", relay, setOf(CONTROL_PORT)),
            "envoy" to TlsHostPortBindingGuard.verifyLiveContainer("envoy", envoy, emptySet()),
        )

    fun runColdClient(
        mode: String,
        proxyAddress: String?,
    ): ColdClientResult = runColdClientWithOutageRecovery(mode = mode, proxyAddress = proxyAddress, restoreEndpoint = null)

    fun runColdClientWithOutageRecovery(
        mode: String,
        proxyAddress: String?,
        restoreEndpoint: (() -> Unit)?,
    ): ColdClientResult {
        val runId =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(12)
        val runCoord = Files.createDirectories(coordDir.resolve(runId))
        runCoord.toFile().setWritable(true, false)
        val beforeRelay = relayStats()
        val beforeEnvoy = envoyEventCount()
        val client = buildClientContainer(runId, mode, proxyAddress)
        try {
            client.start()
            lastClientPortBindings = TlsHostPortBindingGuard.verifyLiveContainer("client", client, emptySet())
            val warmupDone = runCoord.resolve("warmup.done")
            awaitFile(warmupDone, Duration.ofSeconds(30), "warmup.done ($mode)")
            // Wait past Envoy's configured 100 ms --file-flush-interval-msec interval before closing the warm-up window.
            Thread.sleep(ENVOY_FLUSH_WAIT_MS)
            val afterWarmupRelay = relayStats()
            val afterWarmupEnvoy = envoyEventCount()
            restoreEndpoint?.invoke()
            runCoord.resolve("continue.go").writeText("go\n")
            val resultFile = runCoord.resolve("result.json")
            awaitFile(resultFile, Duration.ofSeconds(60), "result.json ($mode)")
            awaitStopped(client, Duration.ofSeconds(15))
            runCatching { client.stop() }
            val readEnvoyDelta = flushAndAwaitEnvoyDelta(proxyAddress, afterWarmupEnvoy)
            if (proxyAddress != null && readEnvoyDelta == 0) {
                logEnvoyDebug(mode, proxyAddress, beforeEnvoy, afterWarmupEnvoy, beforeRelay, afterWarmupRelay)
            }
            return parseClientResult(
                resultJson = json.readTree(resultFile.readText()),
                warmupStoreDelta = afterWarmupRelay.storeConnections - beforeRelay.storeConnections,
                warmupProxyRelayDelta = afterWarmupRelay.proxyRelayConnections - beforeRelay.proxyRelayConnections,
                warmupEnvoyDelta = afterWarmupEnvoy - beforeEnvoy,
                readEnvoyDelta = readEnvoyDelta,
            )
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            val logs = runCatching { client.logs }.getOrDefault("<no logs>")
            throw AssertionError("Cold client ($mode, proxy=$proxyAddress) failed; logs:\n$logs", e)
        } finally {
            runCatching { client.stop() }
        }
    }

    private fun flushAndAwaitEnvoyDelta(
        proxyAddress: String?,
        afterWarmupEnvoy: Int,
    ): Int {
        if (proxyAddress != null) {
            // Close any half-open relay tunnel sockets after the client has exited so Envoy completes the
            // CONNECT stream and flushes its FileAccessLog within the configured 100 ms --file-flush-interval-msec.
            closeActiveTunnels()
            Thread.sleep(ENVOY_FLUSH_WAIT_MS)
        }
        return if (proxyAddress != null) {
            awaitEnvoyDelta(afterWarmupEnvoy, Duration.ofSeconds(8))
        } else {
            envoyEventCount() - afterWarmupEnvoy
        }
    }

    private fun logEnvoyDebug(
        mode: String,
        proxyAddress: String,
        beforeEnvoy: Int,
        afterWarmupEnvoy: Int,
        beforeRelay: RelayStats,
        afterWarmupRelay: RelayStats,
    ) {
        val afterReadRelay = relayStats()
        println(
            "TLS_ENVOY_DEBUG mode=$mode proxy=$proxyAddress beforeEnvoy=$beforeEnvoy " +
                "afterWarmupEnvoy=$afterWarmupEnvoy nowEnvoy=${envoyEventCount()} " +
                "storeBefore=${beforeRelay.storeConnections} storeWarmup=${afterWarmupRelay.storeConnections} " +
                "storeAfter=${afterReadRelay.storeConnections}\n" +
                "ENVOY_STDOUT:\n${envoy.getLogs(OutputFrame.OutputType.STDOUT)}\n" +
                "ENVOY_STDERR_TAIL:\n${envoy.getLogs(OutputFrame.OutputType.STDERR).takeLast(1500)}",
        )
    }

    private fun buildClientContainer(
        runId: String,
        mode: String,
        proxyAddress: String?,
    ): GenericContainer<*> {
        val javaCmd =
            buildString {
                append("cp /certs/ca-a.crt /usr/local/share/ca-certificates/dp-test-ca-a.crt && ")
                append("update-ca-certificates >/dev/null 2>&1 && ")
                append("exec java -cp '${cpMount.containerClasspath}' ")
                append("${ManagedLakeTlsClientMain::class.java.name} ")
                append("'$mode' '/coord/$runId' '$STORE_ENDPOINT' '${proxyAddress ?: ""}' ")
                append("'$BUCKET' '$KNOWN_KEY' '$accessKey' '$secretKey' '$CA_B_DIRECT_URL'")
            }
        return GenericContainer(DockerImageName.parse(temurinImage))
            .withNetwork(network)
            .withLabel(FIXTURE_LABEL, fixtureId)
            .withFileSystemBind(caACertPath.toAbsolutePath().toString(), "/certs/ca-a.crt", BindMode.READ_ONLY)
            .withFileSystemBind(extensionDir.toAbsolutePath().toString(), "/opt/duckdb/extensions", BindMode.READ_ONLY)
            .withFileSystemBind(cpMount.hostDir.toAbsolutePath().toString(), "/app/cp", BindMode.READ_ONLY)
            .withFileSystemBind(coordDir.toAbsolutePath().toString(), "/coord", BindMode.READ_WRITE)
            .withCreateContainerCmdModifier { cmd -> cmd.withEntrypoint("sh", "-c", javaCmd) }
            .waitingFor(Wait.forLogMessage(".*TLS_CLIENT_STARTED.*", 1).withStartupTimeout(Duration.ofSeconds(30)))
    }

    private fun parseClientResult(
        resultJson: com.fasterxml.jackson.databind.JsonNode,
        warmupStoreDelta: Int,
        warmupProxyRelayDelta: Int,
        warmupEnvoyDelta: Int,
        readEnvoyDelta: Int,
    ): ColdClientResult {
        val nonLoopback =
            resultJson
                .path("warmupNonLoopbackSockets")
                .map { it.asText() }
        return ColdClientResult(
            driverVersion = resultJson.path("driverVersion").asText(),
            coreVersion = resultJson.path("coreVersion").asText(),
            warmupMs = resultJson.path("warmupMs").asLong(),
            readMs = resultJson.path("readMs").asLong(),
            warmupLoTxDelta = resultJson.path("warmupLoTxDelta").asLong(),
            warmupActiveOpensDelta = resultJson.path("warmupActiveOpensDelta").asLong(),
            warmupAttemptFailsDelta = resultJson.path("warmupAttemptFailsDelta").asLong(),
            warmupNonLoopbackSockets = nonLoopback,
            warmupStoreDelta = warmupStoreDelta,
            warmupProxyRelayDelta = warmupProxyRelayDelta,
            warmupEnvoyDelta = warmupEnvoyDelta,
            readEnvoyDelta = readEnvoyDelta,
            sameGeneration = resultJson.path("sameGeneration").asBoolean(),
            trustedValue = resultJson.get("trustedValue")?.takeIf { !it.isNull }?.asText(),
            trustedError = resultJson.get("trustedError")?.takeIf { !it.isNull }?.asText(),
            untrustedError = resultJson.get("untrustedError")?.takeIf { !it.isNull }?.asText(),
            localFileError = resultJson.get("localFileError")?.takeIf { !it.isNull }?.asText(),
            lockConfigError = resultJson.get("lockConfigError")?.takeIf { !it.isNull }?.asText(),
            observedHttpProxy = resultJson.get("observedHttpProxy")?.takeIf { !it.isNull }?.asText(),
            setProxyError = resultJson.get("setProxyError")?.takeIf { !it.isNull }?.asText(),
            resetProxyError = resultJson.get("resetProxyError")?.takeIf { !it.isNull }?.asText(),
        )
    }

    private fun awaitEnvoyDelta(
        baseline: Int,
        timeout: Duration,
    ): Int {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            val delta = envoyEventCount() - baseline
            if (delta > 0) return delta
            Thread.sleep(POLL_MS)
        }
        return envoyEventCount() - baseline
    }

    private fun awaitFile(
        path: Path,
        timeout: Duration,
        label: String,
    ) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (path.exists()) return
            Thread.sleep(POLL_MS)
        }
        error("Timed out waiting for $label at $path")
    }

    private fun awaitStopped(
        container: GenericContainer<*>,
        timeout: Duration,
    ) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline && container.isRunning) {
            Thread.sleep(POLL_MS)
        }
    }

    private fun startMinio(certsDir: Path) {
        val publicCrt = Files.readAllBytes(certsDir.resolve("server-a.crt"))
        val privateKey = Files.readAllBytes(certsDir.resolve("server-a.key"))
        val container =
            GenericContainer(DockerImageName.parse(LakeConnectivityIntegrationTest.MINIO_IMAGE))
                .withNetwork(network)
                .withLabel(FIXTURE_LABEL, fixtureId)
                .withNetworkAliases(MINIO_ALIAS)
                .withEnv("MINIO_ROOT_USER", accessKey)
                .withEnv("MINIO_ROOT_PASSWORD", secretKey)
                .withCopyToContainer(Transferable.of(publicCrt, OCTAL_0644), "/certs/public.crt")
                .withCopyToContainer(Transferable.of(privateKey, OCTAL_0644), "/certs/private.key")
                .withCommand("server", "/data", "--certs-dir", "/certs")
                .let { TlsHostPortBindingGuard.bindLoopbackOnly(it, MINIO_PORT) }
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(60)))
        minio = container
        container.start()
        TlsHostPortBindingGuard.verifyLiveContainer("minio", minio, setOf(MINIO_PORT))
        awaitMinioHttpsReady()
    }

    private fun awaitMinioHttpsReady() {
        val ssl = trustCaAContext()
        val url = URI("https://127.0.0.1:${minio.getMappedPort(MINIO_PORT)}/minio/health/ready").toURL()
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline) {
            val status =
                runCatching {
                    val conn = url.openConnection() as javax.net.ssl.HttpsURLConnection
                    conn.sslSocketFactory = ssl.socketFactory
                    conn.connectTimeout = 2000
                    conn.readTimeout = 2000
                    conn.responseCode
                }.getOrDefault(-1)
            if (status == HTTP_OK) return
            Thread.sleep(POLL_MS)
        }
        error("MinIO HTTPS health endpoint did not become ready with CA A")
    }

    private fun seedKnownObject() {
        val parquetFile = workDir.resolve("known.parquet")
        DriverManager.getConnection("jdbc:duckdb:").use { duck ->
            duck.createStatement().use { st ->
                st.execute("COPY (SELECT '$KNOWN_MARKER' AS marker) TO '$parquetFile' (FORMAT PARQUET)")
            }
        }
        val tmf = trustCaAManagerFactory()
        S3Client
            .builder()
            .endpointOverride(URI.create("https://127.0.0.1:${minio.getMappedPort(MINIO_PORT)}"))
            .region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .httpClient(UrlConnectionHttpClient.builder().tlsTrustManagersProvider { tmf.trustManagers }.build())
            .build()
            .use { s3 ->
                s3.createBucket { it.bucket(BUCKET) }
                s3.putObject({ it.bucket(BUCKET).key(KNOWN_KEY) }, RequestBody.fromFile(parquetFile))
            }
    }

    private fun startEnvoy() {
        val envoyConfig = TlsEnvoyConfig.renderWithCounter(json, "$RELAY_ALIAS:$STORE_RELAY_PORT", ENVOY_PORT, ENVOY_EVENT_MARKER)
        val container =
            GenericContainer(DockerImageName.parse(envoyImage))
                .withNetwork(network)
                .withLabel(FIXTURE_LABEL, fixtureId)
                .withNetworkAliases(ENVOY_ALIAS)
                .withCommand(
                    "-c",
                    "/etc/envoy/envoy.yaml",
                    "--disable-hot-restart",
                    "--file-flush-interval-msec",
                    "100",
                    "--file-flush-min-size-kb",
                    "0",
                ).withCopyToContainer(Transferable.of(envoyConfig, OCTAL_0644), "/etc/envoy/envoy.yaml")
                .waitingFor(Wait.forLogMessage(".*all clusters initialized.*", 1).withStartupTimeout(Duration.ofSeconds(60)))
        envoy = container
        container.start()
        TlsHostPortBindingGuard.verifyLiveContainer("envoy", envoy, emptySet())
    }

    private fun startRelay(certsDir: Path) {
        val p12Bytes = Files.readAllBytes(certsDir.resolve("server-b.p12"))
        val cmd =
            "exec java -cp '${cpMount.containerClasspath}' ${ManagedLakeTlsRelayMain::class.java.name} " +
                "$MINIO_ALIAS $MINIO_PORT $ENVOY_ALIAS $ENVOY_PORT /certs/server-b.p12 '$caBStorePass'"
        val container =
            GenericContainer(DockerImageName.parse(temurinImage))
                .withNetwork(network)
                .withLabel(FIXTURE_LABEL, fixtureId)
                .withNetworkAliases(RELAY_ALIAS)
                .withFileSystemBind(cpMount.hostDir.toAbsolutePath().toString(), "/app/cp", BindMode.READ_ONLY)
                .withCopyToContainer(Transferable.of(p12Bytes, OCTAL_0644), "/certs/server-b.p12")
                .let { TlsHostPortBindingGuard.bindLoopbackOnly(it, CONTROL_PORT) }
                .withCreateContainerCmdModifier { it.withEntrypoint("sh", "-c", cmd) }
                .waitingFor(Wait.forLogMessage(".*TLS_RELAY_READY.*", 1).withStartupTimeout(Duration.ofSeconds(30)))
        relay = container
        container.start()
        TlsHostPortBindingGuard.verifyLiveContainer("relay", container, setOf(CONTROL_PORT))
        afterRelayStartedHook?.invoke(captureLiveHandles())
    }

    private fun trustCaAManagerFactory(): TrustManagerFactory {
        val cf = CertificateFactory.getInstance("X.509")
        val cert = Files.newInputStream(caACertPath).use { cf.generateCertificate(it) }
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        ks.setCertificateEntry("ca-a", cert)
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
    }

    private fun trustCaAContext(): SSLContext =
        SSLContext.getInstance("TLS").apply { init(null, trustCaAManagerFactory().trustManagers, null) }

    private fun controlPost(path: String) {
        val url = URI("http://127.0.0.1:${relay.getMappedPort(CONTROL_PORT)}$path").toURL()
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = CONTROL_TIMEOUT_MS
        conn.readTimeout = CONTROL_TIMEOUT_MS
        val code = conn.responseCode
        check(code == HTTP_OK) { "Control POST $path returned $code" }
        conn.inputStream.close()
    }

    private fun controlGet(path: String): String {
        val url = URI("http://127.0.0.1:${relay.getMappedPort(CONTROL_PORT)}$path").toURL()
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = CONTROL_TIMEOUT_MS
        conn.readTimeout = CONTROL_TIMEOUT_MS
        val code = conn.responseCode
        check(code == HTTP_OK) { "Control GET $path returned $code" }
        return conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private fun readComposeEnvoyImage(root: Path): String {
        val tree = yaml.readTree(root.resolve("deploy/compose.yml").toFile())
        return tree.at("/services/egress-proxy/image").asText().also {
            check(it.isNotBlank()) { "services.egress-proxy.image missing in deploy/compose.yml" }
        }
    }

    private fun readDockerfileBaseImage(root: Path): String =
        Files
            .readAllLines(root.resolve("Dockerfile"))
            .firstNotNullOfOrNull { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("FROM ")) trimmed.removePrefix("FROM ").trim().substringBefore(" ") else null
            } ?: error("FROM image not found in Dockerfile")

    private fun findRepoRoot(): Path {
        var dir: Path? = Path.of("").toAbsolutePath()
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("Dockerfile")) && Files.isRegularFile(dir.resolve("deploy/compose.yml"))) {
                return dir
            }
            dir = dir.parent
        }
        error("Repository root not found from ${Path.of("").toAbsolutePath()}")
    }

    private fun captureLiveHandles(): LiveFixtureHandles =
        LiveFixtureHandles(
            workDir = workDir,
            networkId = network.id,
            minioContainerId = checkNotNull(minio.containerId),
            envoyContainerId = checkNotNull(envoy.containerId),
            relayContainerId = checkNotNull(relay.containerId),
            bindings = verifyClusterPortBindings(),
        )

    private fun releaseResources(): List<Throwable> = TlsFixtureCleanup.release(docker, fixtureId) { deleteWorkDir() }

    private fun deleteWorkDir() {
        if (::workDir.isInitialized && Files.exists(workDir) && !workDir.toFile().deleteRecursively()) {
            throw IOException("Failed to delete TLS fixture workDir: $workDir")
        }
    }

    override fun close() {
        val problems = releaseResources()
        if (problems.isNotEmpty()) {
            val failure = IllegalStateException("TLS fixture $fixtureId cleanup left ${problems.size} problem(s)")
            problems.forEach { failure.addSuppressed(it) }
            throw failure
        }
    }

    companion object {
        const val FIXTURE_LABEL = "co.datapipelines.tls-fixture"
        const val MINIO_ALIAS = "minio-tls"
        const val MINIO_PORT = 9000
        const val ENVOY_ALIAS = "envoy-proxy"
        const val ENVOY_PORT = 3128
        const val ENVOY_ADDRESS = "$ENVOY_ALIAS:$ENVOY_PORT"
        const val RELAY_ALIAS = "store-relay"
        const val STORE_RELAY_PORT = 9443
        const val CA_B_PORT = 9444
        const val PROXY_RELAY_PORT = 3129
        const val CONTROL_PORT = 8080
        const val STORE_ENDPOINT = "https://$RELAY_ALIAS:$STORE_RELAY_PORT"
        const val PROXY_RELAY_ADDRESS = "$RELAY_ALIAS:$PROXY_RELAY_PORT"
        const val CA_B_DIRECT_URL = "https://$RELAY_ALIAS:$CA_B_PORT/untrusted.parquet"
        const val BUCKET = "dp-tls-warmup"
        const val KNOWN_KEY = "known.parquet"
        const val KNOWN_MARKER = "dp1228-tls-verified-value"
        const val ENVOY_EVENT_MARKER = "DP_EGRESS_EVENT"
        private const val OCTAL_0644 = 420
        private const val HTTP_OK = 200
        private const val POLL_MS = 100L
        private const val ENVOY_FLUSH_WAIT_MS = 400L
        private const val CONTROL_TIMEOUT_MS = 5_000
    }
}

/**
 * D-R6.1 guard (Cadence round 5 F1): binds the TLS fixture's host-published Docker ports to 127.0.0.1 only
 * and verifies Docker's live `NetworkSettings.Ports` view after every fixture container start, so a wildcard
 * (`0.0.0.0` / `::`), unresolved, missing, or unexpected published host port fails the fixture closed
 * immediately instead of leaving the unauthenticated relay control listener reachable off-host.
 */
private object TlsHostPortBindingGuard {
    const val LOOPBACK_IP = "127.0.0.1"

    fun bindLoopbackOnly(
        container: GenericContainer<*>,
        containerPort: Int,
    ): GenericContainer<*> =
        container
            .withExposedPorts(containerPort)
            .withCreateContainerCmdModifier { cmd ->
                // Modifiers run after ContainerDef.applyTo, so hostConfig is non-null; withPortBindings REPLACES
                // the wildcard Binding.empty() publish that withExposedPorts alone would request.
                val hostConfig = checkNotNull(cmd.hostConfig) { "CreateContainerCmd.hostConfig missing" }
                hostConfig.withPortBindings(PortBinding(Ports.Binding.bindIp(LOOPBACK_IP), ExposedPort.tcp(containerPort)))
            }

    fun verifyLiveContainer(
        label: String,
        container: GenericContainer<*>,
        expectedTcpPorts: Set<Int>,
    ): String {
        val liveBindings: Map<ExposedPort, Array<Ports.Binding>?>? =
            container
                .currentContainerInfo
                .networkSettings
                ?.ports
                ?.bindings
        val summary = verifyBindingsMap(label, liveBindings, expectedTcpPorts)
        for (port in expectedTcpPorts) {
            val mappedPort = container.getMappedPort(port).toString()
            val liveHostPorts =
                liveBindings
                    ?.get(ExposedPort.tcp(port))
                    .orEmpty()
                    .mapNotNull { it.hostPortSpec }
                    .toSet()
            check(liveHostPorts == setOf(mappedPort)) {
                "Live host port for $label $port/tcp ($liveHostPorts) does not match the startup-mapped port $mappedPort"
            }
        }
        return summary
    }

    fun verifyBindingsMap(
        label: String,
        rawBindings: Map<ExposedPort, Array<Ports.Binding>?>?,
        expectedTcpPorts: Set<Int>,
    ): String {
        val published: Map<ExposedPort, List<Ports.Binding>> =
            rawBindings
                .orEmpty()
                .filterValues { !it.isNullOrEmpty() }
                .mapValues { it.value.orEmpty().toList() }
        val expectedKeys = expectedTcpPorts.map { ExposedPort.tcp(it) }.toSet()
        check(published.keys == expectedKeys) {
            "Published ports on $label (${published.keys.joinToString()}) do not equal the expected TCP set " +
                "(${expectedTcpPorts.sorted().joinToString()}): missing ${(expectedKeys - published.keys).joinToString()}, " +
                "unexpected ${(published.keys - expectedKeys).joinToString()}"
        }
        if (published.isEmpty()) return "none"
        return expectedTcpPorts.sorted().joinToString(" ") { port -> portSummary(label, port, published) }
    }

    private fun portSummary(
        label: String,
        port: Int,
        published: Map<ExposedPort, List<Ports.Binding>>,
    ): String {
        val bindings = published.getValue(ExposedPort.tcp(port))
        for (binding in bindings) {
            check(binding.hostIp == LOOPBACK_IP) { "Non-loopback hostIp on $label $port/tcp: ${binding.hostIp}" }
            val hostPort = binding.hostPortSpec?.toIntOrNull()
            check(hostPort != null && hostPort > 0) { "Unresolved host port on $label $port/tcp: ${binding.hostPortSpec}" }
        }
        return "$port/tcp->$LOOPBACK_IP:${bindings.first().hostPortSpec}"
    }
}

/**
 * Renders the exact shipped Envoy egress-proxy configuration structure (`EgressProxyConfigMain.render`)
 * with one test-only HTTP access logger emitting a countable marker per completed request (including CONNECT)
 * and zero request fields, headers, or credentials.
 */
private object TlsEnvoyConfig {
    private const val HTTP_OK = 200
    private const val HTTP_FORBIDDEN = 403
    private const val CLUSTER_TYPE = "type.googleapis.com/envoy.extensions.clusters.dynamic_forward_proxy.v3.ClusterConfig"
    private const val FILTER_TYPE = "type.googleapis.com/envoy.extensions.filters.http.dynamic_forward_proxy.v3.FilterConfig"
    private const val HCM_TYPE = "type.googleapis.com/envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager"
    private const val ACCESS_LOG_TYPE = "type.googleapis.com/envoy.extensions.access_loggers.file.v3.FileAccessLog"
    private val DNS_CACHE = mapOf("name" to "egress_dns", "dns_lookup_family" to "V4_PREFERRED")

    fun renderWithCounter(
        json: ObjectMapper,
        storeDomain: String,
        port: Int,
        eventMarker: String,
    ): String {
        val hcm = connectionManager(storeDomain, eventMarker)
        val listener =
            mapOf(
                "name" to "egress",
                "address" to mapOf("socket_address" to mapOf("address" to "0.0.0.0", "port_value" to port)),
                "filter_chains" to
                    listOf(
                        mapOf(
                            "filters" to
                                listOf(
                                    mapOf("name" to "envoy.filters.network.http_connection_manager", "typed_config" to hcm),
                                ),
                        ),
                    ),
            )
        val config =
            mapOf(
                "static_resources" to mapOf("listeners" to listOf(listener), "clusters" to listOf(forwardCluster())),
            )
        return json.writerWithDefaultPrettyPrinter().writeValueAsString(config)
    }

    private fun connectionManager(
        storeDomain: String,
        eventMarker: String,
    ): Map<String, Any> =
        mapOf(
            "@type" to HCM_TYPE,
            "stat_prefix" to "egress",
            "access_log" to listOf(counterAccessLog(eventMarker)),
            "common_http_protocol_options" to mapOf("max_connection_duration" to "960s", "max_stream_duration" to "960s"),
            "upgrade_configs" to listOf(mapOf("upgrade_type" to "CONNECT")),
            "route_config" to mapOf("name" to "egress", "virtual_hosts" to listOf(storeVhost(storeDomain), denyVhost())),
            "http_filters" to
                listOf(
                    mapOf(
                        "name" to "envoy.filters.http.dynamic_forward_proxy",
                        "typed_config" to mapOf("@type" to FILTER_TYPE, "dns_cache_config" to DNS_CACHE),
                    ),
                    mapOf(
                        "name" to "envoy.filters.http.router",
                        "typed_config" to mapOf("@type" to "type.googleapis.com/envoy.extensions.filters.http.router.v3.Router"),
                    ),
                ),
        )

    private fun counterAccessLog(eventMarker: String): Map<String, Any> =
        mapOf(
            "name" to "envoy.access_loggers.file",
            "typed_config" to
                mapOf(
                    "@type" to ACCESS_LOG_TYPE,
                    "path" to "/dev/stdout",
                    "log_format" to mapOf("text_format_source" to mapOf("inline_string" to "$eventMarker\n")),
                ),
        )

    private fun forwardCluster(): Map<String, Any> =
        mapOf(
            "name" to "dynamic_forward_proxy",
            "lb_policy" to "CLUSTER_PROVIDED",
            "cluster_type" to
                mapOf(
                    "name" to "envoy.clusters.dynamic_forward_proxy",
                    "typed_config" to mapOf("@type" to CLUSTER_TYPE, "dns_cache_config" to DNS_CACHE),
                ),
        )

    private fun declarationRoute(): Map<String, Any> =
        mapOf(
            "match" to
                mapOf(
                    "path" to "/dp-egress",
                    "headers" to listOf(mapOf("name" to "x-dp-egress-check", "present_match" to true)),
                ),
            "direct_response" to mapOf("status" to HTTP_OK, "body" to mapOf("inline_string" to "max-age=960")),
        )

    private fun storeVhost(storeDomain: String): Map<String, Any> =
        mapOf(
            "name" to "store",
            "domains" to listOf(storeDomain),
            "response_headers_to_remove" to listOf("x-dp-egress-refused"),
            "routes" to
                listOf(
                    declarationRoute(),
                    mapOf(
                        "match" to mapOf("connect_matcher" to emptyMap<String, Any>()),
                        "route" to
                            mapOf(
                                "cluster" to "dynamic_forward_proxy",
                                "timeout" to "0s",
                                "upgrade_configs" to
                                    listOf(mapOf("upgrade_type" to "CONNECT", "connect_config" to emptyMap<String, Any>())),
                            ),
                    ),
                    mapOf("match" to mapOf("prefix" to "/"), "route" to mapOf("cluster" to "dynamic_forward_proxy", "timeout" to "0s")),
                ),
        )

    private fun denyVhost(): Map<String, Any> =
        mapOf(
            "name" to "deny",
            "domains" to listOf("*"),
            "routes" to
                listOf(
                    declarationRoute(),
                    refusalRoute(mapOf("connect_matcher" to emptyMap<String, Any>()), "a CONNECT to"),
                    refusalRoute(mapOf("prefix" to "/"), "a request to"),
                ),
        )

    private fun refusalRoute(
        match: Map<String, Any>,
        form: String,
    ): Map<String, Any> =
        mapOf(
            "match" to match,
            "direct_response" to
                mapOf(
                    "status" to HTTP_FORBIDDEN,
                    "body" to mapOf("inline_string" to "egress proxy: $form a host that is not the configured object store is refused"),
                ),
            "response_headers_to_add" to
                listOf(mapOf("header" to mapOf("key" to "x-dp-egress-refused", "value" to "store-allowlist"))),
        )
}

/** Generates ephemeral throwaway CA A (trusted) and CA B (untrusted) TLS material via `openssl`. */
private object TlsCertGenerator {
    fun generateAll(
        dir: Path,
        minioAlias: String,
        relayAlias: String,
        caBStorePass: String,
    ) {
        dir.resolve("san.cnf").writeText(
            "subjectAltName=DNS:$minioAlias,DNS:$relayAlias,DNS:localhost,IP:127.0.0.1\nextendedKeyUsage=serverAuth\n",
        )
        generateCa(dir, "ca-a", "dp1228-test-ca-a")
        generateSignedServer(dir, "ca-a", "server-a", relayAlias)
        generateCa(dir, "ca-b", "dp1228-test-ca-b")
        generateSignedServer(dir, "ca-b", "server-b", relayAlias)
        runCmd(
            dir,
            "openssl",
            "pkcs12",
            "-export",
            "-in",
            "server-b.crt",
            "-inkey",
            "server-b.key",
            "-certfile",
            "ca-b.crt",
            "-out",
            "server-b.p12",
            "-passout",
            "pass:$caBStorePass",
        )
    }

    private fun generateCa(
        dir: Path,
        prefix: String,
        commonName: String,
    ) {
        runCmd(
            dir,
            "openssl",
            "req",
            "-x509",
            "-newkey",
            "rsa:2048",
            "-nodes",
            "-keyout",
            "$prefix.key",
            "-out",
            "$prefix.crt",
            "-days",
            "1",
            "-subj",
            "/CN=$commonName",
            "-addext",
            "basicConstraints=critical,CA:TRUE",
            "-addext",
            "keyUsage=critical,keyCertSign,cRLSign",
        )
    }

    private fun generateSignedServer(
        dir: Path,
        caPrefix: String,
        serverPrefix: String,
        commonName: String,
    ) {
        runCmd(
            dir,
            "openssl",
            "req",
            "-newkey",
            "rsa:2048",
            "-nodes",
            "-keyout",
            "$serverPrefix.key",
            "-out",
            "$serverPrefix.csr",
            "-subj",
            "/CN=$commonName",
        )
        runCmd(
            dir,
            "openssl",
            "x509",
            "-req",
            "-in",
            "$serverPrefix.csr",
            "-CA",
            "$caPrefix.crt",
            "-CAkey",
            "$caPrefix.key",
            "-CAcreateserial",
            "-out",
            "$serverPrefix.crt",
            "-days",
            "1",
            "-extfile",
            "san.cnf",
        )
    }

    private fun runCmd(
        dir: Path,
        vararg args: String,
    ) {
        val cmd = listOf("sh", "-c", "exec \"\$@\"", "--") + args.toList()
        val proc = ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        val rc = proc.waitFor()
        check(rc == 0) { "Command ${args.joinToString(" ")} failed (exit $rc): $out" }
    }
}

/** Stages SHA-256-verified DuckDB extensions and the test classpath for isolated container execution. */
private object TlsExtensionStage {
    data class ClasspathMount(
        val hostDir: Path,
        val containerClasspath: String,
    )

    fun stageClasspath(stageDir: Path): ClasspathMount {
        val jarsDir = Files.createDirectories(stageDir.resolve("jars"))
        val containerEntries = mutableListOf<String>()
        System.getProperty("java.class.path").split(File.pathSeparator).forEachIndexed { idx, entry ->
            val path = Path.of(entry)
            if (!path.exists()) return@forEachIndexed
            if (path.isDirectory()) {
                copyDirectory(path, stageDir.resolve("classes-$idx"))
                containerEntries += "/app/cp/classes-$idx"
            } else if (entry.endsWith(".jar")) {
                linkOrCopy(path, jarsDir.resolve("$idx-${path.fileName}"))
            }
        }
        containerEntries += "/app/cp/jars/*"
        return ClasspathMount(stageDir, containerEntries.joinToString(":"))
    }

    private fun copyDirectory(
        src: Path,
        dst: Path,
    ) {
        Files.walk(src).use { stream ->
            stream.forEach { p -> copyPathEntry(src, dst, p) }
        }
    }

    private fun copyPathEntry(
        src: Path,
        dst: Path,
        p: Path,
    ) {
        val target = dst.resolve(src.relativize(p))
        if (Files.isDirectory(p)) {
            Files.createDirectories(target)
        } else {
            Files.createDirectories(target.parent)
            linkOrCopy(p, target)
        }
    }

    private fun linkOrCopy(
        src: Path,
        dst: Path,
    ) {
        try {
            Files.createLink(dst, src)
        } catch (_: IOException) {
            Files.copy(src, dst)
        }
    }
}

/**
 * Container-side relay helper for [TlsFixtureCluster].
 * Hosts three ports on the isolated Docker bridge network:
 * - `9443`: toggleable store relay (`up` → MinIO CA A, `down` → closed/refused, `cab` → CA B TLS listener)
 * - `9444`: always-on CA B untrusted TLS listener (for direct-mode untrusted-cert verification)
 * - `3129`: toggleable proxy relay (`envoy` → Envoy proxy, `closed` → closed/refused, `stalled` → TCP accept & hang)
 * - `8080`: control/stats HTTP endpoint bound for host test coordination
 */
internal object ManagedLakeTlsRelayMain {
    private val storeConnections = AtomicInteger()
    private val caBHandshakes = AtomicInteger()
    private val proxyRelayConnections = AtomicInteger()
    private val storeMode = AtomicReference("up")
    private val proxyMode = AtomicReference("envoy")
    private val storeServer = AtomicReference<ServerSocket?>(null)
    private val proxyServer = AtomicReference<ServerSocket?>(null)
    private val storeSockets = CopyOnWriteArrayList<Socket>()
    private val proxySockets = CopyOnWriteArrayList<Socket>()
    private lateinit var minioHost: String
    private var minioPort: Int = 9000
    private lateinit var envoyHost: String
    private var envoyPort: Int = 3128
    private lateinit var caBContext: SSLContext

    @JvmStatic
    fun main(args: Array<String>) {
        minioHost = args[0]
        minioPort = args[1].toInt()
        envoyHost = args[2]
        envoyPort = args[3].toInt()
        caBContext = loadPkcs12Context(Path.of(args[4]), args[5].toCharArray())
        startCaBDirectListener()
        applyStoreMode("up")
        applyProxyMode("envoy")
        startControlServer()
        println("TLS_RELAY_READY")
        Thread.sleep(Long.MAX_VALUE)
    }

    private fun loadPkcs12Context(
        p12Path: Path,
        pass: CharArray,
    ): SSLContext {
        val ks = KeyStore.getInstance("PKCS12")
        Files.newInputStream(p12Path).use { ks.load(it, pass) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pass) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }

    private fun startCaBDirectListener() {
        val ss = caBContext.serverSocketFactory.createServerSocket(TlsFixtureCluster.CA_B_PORT) as SSLServerSocket
        daemon("ca-b-direct") {
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() as SSLSocket }.getOrNull() ?: return@daemon
                daemon("ca-b-direct-conn") { handleCaBSocket(client) }
            }
        }
    }

    private fun handleCaBSocket(socket: SSLSocket) {
        socket.use { tls ->
            caBHandshakes.incrementAndGet()
            runCatching {
                tls.soTimeout = 5_000
                tls.startHandshake()
                tls.outputStream.write(
                    "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray(StandardCharsets.US_ASCII),
                )
                tls.outputStream.flush()
            }
        }
    }

    @Synchronized
    private fun applyStoreMode(mode: String) {
        storeMode.set(mode)
        storeServer.getAndSet(null)?.let { runCatching { it.close() } }
        storeSockets.forEach { runCatching { it.close() } }
        storeSockets.clear()
        when (mode) {
            "up" -> {
                val ss =
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(TlsFixtureCluster.STORE_RELAY_PORT))
                    }
                storeServer.set(ss)
                daemon("store-relay-up") { acceptTcpRelay(ss, storeConnections, storeSockets, minioHost, minioPort) }
            }

            "cab" -> {
                val ss = caBContext.serverSocketFactory.createServerSocket() as SSLServerSocket
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(TlsFixtureCluster.STORE_RELAY_PORT))
                storeServer.set(ss)
                daemon("store-relay-cab") {
                    while (!ss.isClosed) {
                        val client = runCatching { ss.accept() as SSLSocket }.getOrNull() ?: return@daemon
                        storeSockets += client
                        daemon("store-relay-cab-conn") { handleCaBSocket(client) }
                    }
                }
            }

            "down" -> {
                // Listener intentionally left closed.
            }

            else -> {
                error("Unknown store mode: $mode")
            }
        }
    }

    @Synchronized
    private fun applyProxyMode(mode: String) {
        proxyMode.set(mode)
        proxyServer.getAndSet(null)?.let { runCatching { it.close() } }
        proxySockets.forEach { runCatching { it.close() } }
        proxySockets.clear()
        when (mode) {
            "envoy" -> {
                val ss =
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(TlsFixtureCluster.PROXY_RELAY_PORT))
                    }
                proxyServer.set(ss)
                daemon("proxy-relay-envoy") { acceptTcpRelay(ss, proxyRelayConnections, proxySockets, envoyHost, envoyPort) }
            }

            "stalled" -> {
                val ss =
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(TlsFixtureCluster.PROXY_RELAY_PORT))
                    }
                proxyServer.set(ss)
                daemon("proxy-relay-stalled") {
                    while (!ss.isClosed) {
                        val client = runCatching { ss.accept() }.getOrNull() ?: return@daemon
                        proxyRelayConnections.incrementAndGet()
                        proxySockets += client
                    }
                }
            }

            "closed" -> {
                // Listener intentionally left closed.
            }

            else -> {
                error("Unknown proxy mode: $mode")
            }
        }
    }

    @Synchronized
    private fun closeActiveTunnels() {
        storeSockets.forEach { runCatching { it.close() } }
        storeSockets.clear()
        proxySockets.forEach { runCatching { it.close() } }
        proxySockets.clear()
    }

    private fun acceptTcpRelay(
        server: ServerSocket,
        counter: AtomicInteger,
        tracked: CopyOnWriteArrayList<Socket>,
        targetHost: String,
        targetPort: Int,
    ) {
        while (!server.isClosed) {
            val client = runCatching { server.accept() }.getOrNull() ?: return
            counter.incrementAndGet()
            tracked += client
            daemon("tcp-relay") {
                try {
                    val upstream = Socket(targetHost, targetPort)
                    tracked += upstream
                    daemon("tcp-relay-c2u") { pipe(client, upstream) }
                    pipe(upstream, client)
                } catch (_: IOException) {
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun pipe(
        src: Socket,
        dst: Socket,
    ) {
        try {
            src.getInputStream().copyTo(dst.getOutputStream())
        } catch (_: IOException) {
            // Closed on switch or teardown.
        } finally {
            runCatching { dst.shutdownOutput() }
        }
    }

    private fun startControlServer() {
        val ss = ServerSocket(TlsFixtureCluster.CONTROL_PORT)
        daemon("control-http") {
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: return@daemon
                daemon("control-http-conn") { handleControl(client) }
            }
        }
    }

    private fun handleControl(client: Socket) {
        client.use { sock ->
            val line = sock.getInputStream().bufferedReader(StandardCharsets.US_ASCII).readLine() ?: return
            val path = line.split(" ").getOrNull(1) ?: "/"
            val body =
                when {
                    path.startsWith("/store/") -> {
                        applyStoreMode(path.removePrefix("/store/"))
                        "ok"
                    }

                    path.startsWith("/proxy/") -> {
                        applyProxyMode(path.removePrefix("/proxy/"))
                        "ok"
                    }

                    path == "/close-tunnels" -> {
                        closeActiveTunnels()
                        "ok"
                    }

                    path == "/stats" -> {
                        "{\"storeConnections\":${storeConnections.get()}," +
                            "\"caBHandshakes\":${caBHandshakes.get()}," +
                            "\"proxyRelayConnections\":${proxyRelayConnections.get()}}"
                    }

                    else -> {
                        "ok"
                    }
                }
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            val resp =
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            sock.getOutputStream().write(resp.toByteArray(StandardCharsets.US_ASCII))
            sock.getOutputStream().write(bytes)
            sock.getOutputStream().flush()
        }
    }

    private fun daemon(
        name: String,
        body: () -> Unit,
    ) {
        Thread(body, name).apply { isDaemon = true }.start()
    }
}

/**
 * Isolated cold-JVM client executed inside `eclipse-temurin:21-jre` with CA A installed in `/etc/ssl/certs`,
 * local verified DuckDB extensions mounted read-only at `/opt/duckdb/extensions`, and zero views.
 */
internal object ManagedLakeTlsClientMain {
    private val json = ObjectMapper()

    @JvmStatic
    @Suppress("LongMethod") // linear cold-engine lifecycle: warm-up observation -> barrier -> authorized read -> lockdown checks
    fun main(args: Array<String>) {
        val mode = args[0]
        val coordDir = Path.of(args[1])
        val endpoint = args[2]
        val proxyAddress = args[3].takeIf { it.isNotBlank() }
        val bucket = args[4]
        val knownKey = args[5]
        val accessKey = args[6]
        val secretKey = args[7]
        val caBDirectUrl = args[8]
        println("TLS_CLIENT_STARTED mode=$mode proxy=${proxyAddress ?: "none"}")

        val dialectProps =
            buildMap<String, Any> {
                put("catalog.kind", "s3")
                put("managed", "true")
                put("region", "us-east-1")
                put("endpoint", endpoint)
                put("url_style", "path")
                put("memory_limit", "256MB")
                if (proxyAddress != null) put(LakeHttpBounds.EGRESS_PROXY_KEY, proxyAddress)
            }
        val ds =
            Datasource(
                name = "lake_tls_cold",
                displayName = "Cold TLS managed lake",
                description = "Isolated cold-runtime TLS test",
                dialect = Dialect.LAKE,
                jdbcUrl = "jdbc:duckdb::memory:",
                username = accessKey,
                credentialKind = CredentialKind.PASSWORD,
                secret = secretKey,
                properties = DatasourceProperties(dialect = dialectProps),
                isReadonly = true,
            )
        val adapter = LakeDialectAdapter(extensionDirectory = "/opt/duckdb/extensions")
        val initializer =
            LakeInstanceInitializer(
                adapterInit = adapter.connectionInit(ds),
                plan = LakeViewPlan(emptyList(), emptyList(), emptyList()),
                datasourceName = ds.name,
                recorder = LakeViewOutcomeRecorder.NONE,
                lockdown = ManagedLakeGeneration.LOCKDOWN_STATEMENTS,
            )
        val delegate = DriverDataSource(ds.jdbcUrl, "org.duckdb.DuckDBDriver", Properties(), null, null)

        val nonLoopback = CopyOnWriteArrayList<String>()
        val sampling = AtomicBoolean(true)
        var warmupMs = -1L
        var loBefore = 0L
        var loAfter = 0L
        var snmpBefore = Pair(0L, 0L)
        var snmpAfter = Pair(0L, 0L)

        val owner =
            LakeInstanceOwner.open(delegate, ds.name) { conn ->
                loBefore = readLoopbackTxPackets()
                snmpBefore = readTcpActiveAndFails()
                val sampler = startSocketSampler(sampling, nonLoopback)
                val startNs = System.nanoTime()
                try {
                    val initializationConnection = if (mode.endsWith("-omitted")) omitWarmup(conn) else conn
                    initializer.initialize(initializationConnection)
                } finally {
                    warmupMs = (System.nanoTime() - startNs) / 1_000_000L
                    sampling.set(false)
                    sampler.join(2_000L)
                    loAfter = readLoopbackTxPackets()
                    snmpAfter = readTcpActiveAndFails()
                }
            }
        val initGeneration = owner.generation
        coordDir.resolve("warmup.done").writeText("done\n")
        awaitFile(coordDir.resolve("continue.go"))

        val out: ObjectNode = json.createObjectNode()
        try {
            owner.duplicate().use { conn ->
                recordWarmupMetrics(out, conn, warmupMs, loAfter - loBefore, snmpAfter, snmpBefore, nonLoopback)
                out.put("sameGeneration", owner.generation == initGeneration)
                recordPostWarmupChecks(out, conn, mode, bucket, knownKey, caBDirectUrl)
            }
        } finally {
            owner.retire()
            owner.close()
        }
        coordDir.resolve("result.json").writeText(json.writeValueAsString(out))
    }

    /** Suppress only the test's warm-up read while exercising the same setup and lockdown. */
    private fun omitWarmup(connection: Connection): Connection =
        object : Connection by connection {
            override fun createStatement(): Statement {
                val statement = connection.createStatement()
                return object : Statement by statement {
                    override fun execute(sql: String): Boolean =
                        if (sql == ManagedLakeGeneration.CA_BUNDLE_WARMUP_SQL) false else statement.execute(sql)
                }
            }
        }

    private fun recordWarmupMetrics(
        out: ObjectNode,
        conn: Connection,
        warmupMs: Long,
        loDelta: Long,
        snmpAfter: Pair<Long, Long>,
        snmpBefore: Pair<Long, Long>,
        nonLoopback: List<String>,
    ) {
        out.put("driverVersion", conn.metaData.driverVersion)
        out.put("coreVersion", singleString(conn, "PRAGMA version"))
        out.put("warmupMs", warmupMs)
        out.put("warmupLoTxDelta", loDelta)
        out.put("warmupActiveOpensDelta", snmpAfter.first - snmpBefore.first)
        out.put("warmupAttemptFailsDelta", snmpAfter.second - snmpBefore.second)
        val sockArr = out.putArray("warmupNonLoopbackSockets")
        nonLoopback.distinct().forEach { sockArr.add(it) }
    }

    private fun recordPostWarmupChecks(
        out: ObjectNode,
        conn: Connection,
        mode: String,
        bucket: String,
        knownKey: String,
        caBDirectUrl: String,
    ) {
        val readStartNs = System.nanoTime()
        if (mode.endsWith("-omitted")) {
            val trusted = "SELECT marker FROM read_parquet('s3://$bucket/$knownKey')"
            val read = runCatching { singleString(conn, trusted) }
            out.put("trustedValue", read.getOrNull())
            out.put("trustedError", read.exceptionOrNull()?.message)
        } else if (mode == "proxied-untrusted") {
            out.putNull("trustedValue")
            out.put("untrustedError", queryError(conn, "SELECT marker FROM read_parquet('s3://$bucket/$knownKey')"))
        } else {
            out.put("trustedValue", singleString(conn, "SELECT marker FROM read_parquet('s3://$bucket/$knownKey')"))
            if (mode == "direct-healthy") {
                out.put("untrustedError", queryError(conn, "SELECT count(*) FROM read_parquet('$caBDirectUrl')"))
            } else {
                out.putNull("untrustedError")
            }
        }
        out.put("readMs", (System.nanoTime() - readStartNs) / 1_000_000L)
        out.put("localFileError", queryError(conn, "SELECT * FROM read_text('/etc/hosts')"))
        out.put("lockConfigError", executeError(conn, "SET disabled_filesystems = ''"))
        out.put("observedHttpProxy", singleString(conn, "SELECT current_setting('http_proxy')"))
        out.put("setProxyError", executeError(conn, "SET http_proxy = ''"))
        out.put("resetProxyError", executeError(conn, "RESET http_proxy"))
    }

    private fun startSocketSampler(
        running: AtomicBoolean,
        nonLoopback: CopyOnWriteArrayList<String>,
    ): Thread =
        Thread({
            while (running.get()) {
                sampleNonLoopbackSockets("/proc/net/tcp", isV6 = false, nonLoopback)
                sampleNonLoopbackSockets("/proc/net/tcp6", isV6 = true, nonLoopback)
                Thread.sleep(1L)
            }
        }, "tls-socket-sampler").apply {
            isDaemon = true
            start()
        }

    private fun sampleNonLoopbackSockets(
        procPath: String,
        isV6: Boolean,
        out: CopyOnWriteArrayList<String>,
    ) {
        val file = File(procPath)
        if (!file.isFile) return
        file.readLines().drop(1).forEach { line ->
            val fields = line.trim().split(Regex("\\s+"))
            if (fields.size < 4) return@forEach
            val state = fields[3]
            if (state == "0A") return@forEach // LISTEN
            val remote = fields[2]
            val ipHex = remote.substringBefore(':')
            val port = remote.substringAfter(':').toIntOrNull(16) ?: 0
            if (port == 0) return@forEach
            val isLoopback = if (isV6) ipHex == "00000000000000000000000001000000" else ipHex.endsWith("7F", ignoreCase = true)
            if (!isLoopback) out += "$remote(state=$state)"
        }
    }

    private fun readLoopbackTxPackets(): Long {
        val line = File("/proc/net/dev").readLines().firstOrNull { it.trimStart().startsWith("lo:") } ?: return 0L
        val fields = line.substringAfter(':').trim().split(Regex("\\s+"))
        return fields.getOrNull(9)?.toLongOrNull() ?: 0L
    }

    private fun readTcpActiveAndFails(): Pair<Long, Long> {
        val lines = File("/proc/net/snmp").readLines().filter { it.startsWith("Tcp:") }
        if (lines.size < 2) return 0L to 0L
        val values = lines[1].trim().split(Regex("\\s+"))
        val activeOpens = values.getOrNull(5)?.toLongOrNull() ?: 0L
        val attemptFails = values.getOrNull(7)?.toLongOrNull() ?: 0L
        return activeOpens to attemptFails
    }

    private fun singleString(
        conn: Connection,
        sql: String,
    ): String =
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                check(rs.next()) { "No row returned for $sql" }
                rs.getString(1)
            }
        }

    private fun queryError(
        conn: Connection,
        sql: String,
    ): String? =
        runCatching {
            conn.createStatement().use { st -> st.executeQuery(sql).use { it.next() } }
        }.exceptionOrNull()?.message

    private fun executeError(
        conn: Connection,
        sql: String,
    ): String? =
        runCatching {
            conn.createStatement().use { it.execute(sql) }
        }.exceptionOrNull()?.message

    private fun awaitFile(path: Path) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline) {
            if (path.exists()) return
            Thread.sleep(50L)
        }
        error("Timed out waiting for $path")
    }
}
