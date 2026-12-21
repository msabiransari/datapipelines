package co.datapipelines.integration

import ch.qos.logback.classic.Logger
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.logcapture.SnapshotListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertAll
import org.slf4j.LoggerFactory
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.relativeTo

/**
 * #1022 (design record §2 decision 3 and A4) — two-instance live E2E over real PostgreSQL,
 * private MinIO and private Redis at K=1 (`reads.max-retired-generations=1`):
 *
 * 1. Delayed projection repair after freshness already moved readers to G2: suppresses duplicate
 *    rotation on both local (A) and foreign peer (B), advances row-version bookkeeping to T3 so
 *    immediate `reconcilePools() == 0`, preserves retained engine count at 1, and lets a third
 *    read reuse G2 and serve current L2 data.
 * 2. Mandatory T4 reconciliation after out-of-band datasource change: retires G2 with
 *    `trigger=registry_reconcile`, refuses replacement with `lake.unavailable` while G1 and G2
 *    remain active, and recovers once a physical engine is released.
 * 3. Delayed/duplicate peer messages, replacement during an in-flight comparison, real Postgres
 *    lock timeout on comparison with unconditional peer publish, and mandatory peer invalidation
 *    on non-`projection_repair` / legacy envelopes.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Timeout(CLASS_TIMEOUT_SECONDS)
class ManagedLakeRetirementE2eTest {
    private val writerSecret = "w-" + UUID.randomUUID().toString().replace("-", "")
    private val encryptionKey = Base64.getEncoder().encodeToString(ByteArray(32))
    private val oidc = OidcDiscoveryStub()
    private val scratchDatabase = lazy { SharedE2e.scratchDatabase("managed_lake_retirement_e2e") }
    private val database by scratchDatabase
    private val metadata by lazy { RetirementMetadata(database) }

    private val minio =
        GenericContainer(DockerImageName.parse(SharedE2e.MINIO_IMAGE))
            .withEnv("MINIO_ROOT_USER", WRITER_ACCESS)
            .withEnv("MINIO_ROOT_PASSWORD", writerSecret)
            .withCommand("server", "/data")
            .withExposedPorts(MINIO_PORT)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(MINIO_PORT))

    private val redis =
        GenericContainer(DockerImageName.parse("redis:7-alpine"))
            .withCommand("redis-server", "--maxmemory-policy", "noeviction")
            .withExposedPorts(REDIS_PORT)

    private val booted = CopyOnWriteArrayList<ConfigurableApplicationContext>()
    private lateinit var instanceA: ConfigurableApplicationContext
    private lateinit var instanceB: ConfigurableApplicationContext
    private val registryType by lazy { Class.forName("co.datapipelines.datasources.DatasourceRegistry") }
    private lateinit var tableId: UUID
    private lateinit var systemActor: UUID

    @BeforeAll
    fun startFixture() {
        scratchDatabase.value
        minio.start()
        seedBucket()
        redis.start()
        instanceA = bootInstance("retire-a")
        instanceB = bootInstance("retire-b")
        tableId = metadata.seedManagedTableAt(PREVIOUS)
        systemActor = metadata.querySystemActor()
        // Bring projection to L1 (seq 1) so the delayed repair below advances from seq 1 -> seq 2.
        runProjectionRepair(instanceA) shouldBe 1
    }

    @AfterAll
    fun stopFixture() {
        val failures = mutableListOf<Throwable>()
        val attempt = { step: () -> Unit -> runCatching(step).onFailure { failures += it } }
        booted.reversed().filter { it.isActive }.forEach { ctx -> attempt { ctx.close() } }
        attempt { oidc.close() }
        attempt { redis.stop() }
        attempt { minio.stop() }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    @Test
    @Order(1)
    fun `delayed projection repair at K=1 suppresses duplicate rotation locally and on peer, then T4 reconcile forces retirement`() {
        val capture = attachLogCapture()
        try {
            val g1A = readerGeneration(instanceA)
            val g1B = readerGeneration(instanceB)
            val connA1 = leaseManaged(instanceA)
            val connB1 = leaseManaged(instanceB)
            try {
                queryCount(connA1) shouldBe L1_ROWS
                queryCount(connB1) shouldBe L1_ROWS
                metadata.moveCatalogLocation(CURRENT)
                runFreshnessRefresh(instanceA) shouldBe 1
                runFreshnessRefresh(instanceB) shouldBe 1
                retiredGenerationsHolding(instanceA) shouldBe 1
                retiredGenerationsHolding(instanceB) shouldBe 1

                val g2A = readerGeneration(instanceA)
                val g2B = readerGeneration(instanceB)
                g2A shouldNotBe g1A
                g2B shouldNotBe g1B
                verifyT3SuppressionAndT4Reconcile(capture, g1A, g2A, g1B, g2B)
            } finally {
                connB1.close()
                connA1.close()
            }
            drainBothInstances()
        } finally {
            detachLogCapture(capture)
        }
    }

    private fun verifyT3SuppressionAndT4Reconcile(
        capture: SnapshotListAppender,
        g1A: UUID,
        g2A: UUID,
        g1B: UUID,
        g2B: UUID,
    ) {
        val connA2 = leaseManaged(instanceA)
        val connB2 = leaseManaged(instanceB)
        try {
            queryCount(connA2) shouldBe L2_ROWS
            queryCount(connB2) shouldBe L2_ROWS
            val tBeforeRepair = metadata.datasourceUpdatedAt()
            val eventsBeforeRepair = capture.events().size

            runProjectionRepair(instanceA) shouldBe 1
            val t3 = metadata.datasourceUpdatedAt()
            (t3 > tBeforeRepair) shouldBe true

            // Non-destructive wait: polling reconcilePools here would itself retire G2 before B's comparison finishes.
            awaitCondition(PEER_WAIT_MILLIS, "peer B processes projection_repair at T3") {
                observedRowVersion(instanceB) == t3 || retiredGenerationsHolding(instanceB) > 1
            }
            assertSuppressedAtT3(capture, eventsBeforeRepair, g2A, g2B)
            verifyDelayedDuplicateSuppressed(g2A, g2B)
            verifyMandatoryReconcileAtT4(capture, g2A)
            println("TIMELINE_T3_T4 g1A=$g1A g2A=$g2A g1B=$g1B g2B=$g2B t3=$t3 refusal=lake.unavailable")
        } finally {
            connB2.close()
            connA2.close()
        }
        awaitCondition(REAP_WAIT_MILLIS, "A reaps drained G2") {
            reapRetiredPools(instanceA)
            retiredGenerationsHolding(instanceA) == 1
        }
        val g3A = readerGeneration(instanceA)
        g3A shouldNotBe g2A
        leaseManaged(instanceA).use { queryCount(it) shouldBe L2_ROWS }
        reconcilePools(instanceB)
    }

    private fun assertSuppressedAtT3(
        capture: SnapshotListAppender,
        eventsBeforeRepair: Int,
        g2A: UUID,
        g2B: UUID,
    ) {
        // The third read comes first: an unconditional repair retirement must fail HERE, as lake.unavailable at K=1.
        readerGeneration(instanceA) shouldBe g2A
        leaseManaged(instanceA).use { queryCount(it) shouldBe L2_ROWS }
        readerGeneration(instanceB) shouldBe g2B
        leaseManaged(instanceB).use { queryCount(it) shouldBe L2_ROWS }
        retiredGenerationsHolding(instanceA) shouldBe 1
        retiredGenerationsHolding(instanceB) shouldBe 1
        reconcilePools(instanceA) shouldBe 0
        reconcilePools(instanceB) shouldBe 0
        val afterRepairLines = capture.events().drop(eventsBeforeRepair).map { it.formattedMessage }
        afterRepairLines.filter { it.contains("event=lake.generation_retired") && it.contains(g2A.toString()) }.shouldBeEmpty()
        afterRepairLines.filter { it.contains("event=lake.generation_retired") && it.contains(g2B.toString()) }.shouldBeEmpty()
        afterRepairLines.filter { it.contains("event=datasource.pool_invalidated_remotely") }.shouldBeEmpty()
    }

    /** The timestamp-only bump makes the processed message observable: both instances advance to T3b and keep G2. */
    private fun verifyDelayedDuplicateSuppressed(
        g2A: UUID,
        g2B: UUID,
    ) {
        val t3b = metadata.bumpDatasourceTimestampOnly()
        publishRawInvalidation(instanceA, """{"origin":"foreign-delayed","name":"$LAKE","cause":"projection_repair"}""")
        awaitCondition(PEER_WAIT_MILLIS, "both instances suppress foreign-delayed and advance rowVersion to t3b") {
            observedRowVersion(instanceA) == t3b && observedRowVersion(instanceB) == t3b
        }
        readerGeneration(instanceA) shouldBe g2A
        readerGeneration(instanceB) shouldBe g2B
    }

    private fun verifyMandatoryReconcileAtT4(
        capture: SnapshotListAppender,
        g2A: UUID,
    ) {
        val eventsBeforeT4 = capture.events().size
        metadata.updateDatasourceDescriptionOutOfBand("changed-at-t4")
        val reconciled = reconcilePools(instanceA)
        assertAll(
            { reconciled shouldBe 1 },
            { retiredGenerationsHolding(instanceA) shouldBe 2 },
            {
                val retired =
                    capture
                        .events()
                        .drop(eventsBeforeT4)
                        .map { it.formattedMessage }
                        .filter { it.contains("event=lake.generation_retired") && it.contains(g2A.toString()) }
                withClue("G2 retirement events at T4: $retired") {
                    retired.size shouldBe 1
                    retired.single() shouldContain "datasource=$LAKE"
                    retired.single() shouldContain "trigger=registry_reconcile"
                }
            },
            { leaseExpectingDatapipelinesErrorCode(instanceA) shouldBe "lake.unavailable" },
        )
    }

    @Test
    @Order(2)
    fun `late comparison after replacement is discarded and blocked comparison times out while still publishing to peer`() {
        val capture = attachLogCapture()
        try {
            ensureCatalogAtCurrent()
            val gStartA = readerGeneration(instanceA)
            val gStartB = readerGeneration(instanceB)
            leaseManaged(instanceA).use { queryCount(it) shouldBe L2_ROWS }
            leaseManaged(instanceB).use { queryCount(it) shouldBe L2_ROWS }

            val gReplacedA = verifyLateComparisonAfterReplacement(capture, gStartA)
            awaitCondition(REAP_WAIT_MILLIS, "A reaps replaced generation") {
                reapRetiredPools(instanceA)
                retiredGenerationsHolding(instanceA) == 0
            }
            verifyBlockedComparisonTimeoutAndPublish(capture, gReplacedA, gStartB)
            drainBothInstances()
            verifyMandatoryLegacyPeerInvalidationAtK1(capture)
            drainBothInstances()
        } finally {
            detachLogCapture(capture)
        }
    }

    private fun verifyLateComparisonAfterReplacement(
        capture: SnapshotListAppender,
        gStartA: UUID,
    ): UUID {
        val comparisonEntered = CountDownLatch(1)
        val releaseComparison = CountDownLatch(1)
        val staleResult = AtomicReference<Boolean?>()
        val barrierProvider =
            failedSnapshotProvider("late-failure-after-replacement") {
                comparisonEntered.countDown()
                releaseComparison.await(BARRIER_SECONDS, TimeUnit.SECONDS)
            }
        val staleThread =
            thread(name = "e2e-stale-compare") {
                staleResult.set(retirePoolAfterProjectionRepair(instanceA, barrierProvider, "PROJECTION_REPAIR"))
            }
        comparisonEntered.await(BARRIER_SECONDS, TimeUnit.SECONDS) shouldBe true
        retirePool(instanceA, "POOL_PROPERTY_CHANGE") shouldBe true
        val gReplacedA = readerGeneration(instanceA)
        gReplacedA shouldNotBe gStartA
        val eventsBeforeRelease = capture.events().size

        releaseComparison.countDown()
        staleThread.join(TimeUnit.SECONDS.toMillis(BARRIER_SECONDS))
        staleThread.isAlive shouldBe false
        staleResult.get() shouldBe false
        readerGeneration(instanceA) shouldBe gReplacedA
        capture
            .events()
            .drop(eventsBeforeRelease)
            .map { it.formattedMessage }
            .filter { it.contains("event=lake.generation_retired") && it.contains(gReplacedA.toString()) }
            .shouldBeEmpty()
        return gReplacedA
    }

    private fun verifyBlockedComparisonTimeoutAndPublish(
        capture: SnapshotListAppender,
        gReplacedA: UUID,
        gStartB: UUID,
    ) {
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val locker =
            thread(name = "e2e-lock-lake-tables") {
                metadata.withConnection { connection ->
                    connection.autoCommit = false
                    connection.createStatement().use { it.execute("LOCK TABLE lake_tables IN ACCESS EXCLUSIVE MODE") }
                    lockHeld.countDown()
                    releaseLock.await(BARRIER_SECONDS, TimeUnit.SECONDS)
                    connection.rollback()
                }
            }
        val eventsBeforeTimeout = capture.events().size
        try {
            lockHeld.await(BARRIER_SECONDS, TimeUnit.SECONDS) shouldBe true
            val started = System.nanoTime()
            invokeProjectionInvalidationCallback(instanceA)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            elapsedMs shouldBeLessThan TIMEOUT_UPPER_MS

            val retiredA =
                capture
                    .events()
                    .drop(eventsBeforeTimeout)
                    .map { it.formattedMessage }
                    .single { it.contains("event=lake.generation_retired") && it.contains(gReplacedA.toString()) }
            retiredA shouldContain "trigger=projection_repair"
            awaitCondition(PEER_WAIT_MILLIS, "peer B retires on timeout with trigger=peer_invalidation") {
                capture.events().drop(eventsBeforeTimeout).any { ev ->
                    val msg = ev.formattedMessage
                    msg.contains("event=lake.generation_retired") &&
                        msg.contains(gStartB.toString()) &&
                        msg.contains("trigger=peer_invalidation")
                }
            }
            println("TIMELINE_TIMEOUT_PUBLISH gReplacedA=$gReplacedA gStartB=$gStartB elapsed_ms=$elapsedMs")
        } finally {
            releaseLock.countDown()
            locker.join(TimeUnit.SECONDS.toMillis(BARRIER_SECONDS))
        }
    }

    private fun verifyMandatoryLegacyPeerInvalidationAtK1(capture: SnapshotListAppender) {
        val gPeer1 = readerGeneration(instanceB)
        leaseManaged(instanceB).use { c1 ->
            queryCount(c1) shouldBe L2_ROWS
            retirePool(instanceB, "CATALOG_FRESHNESS") shouldBe true
            val gPeer2 = readerGeneration(instanceB)
            gPeer2 shouldNotBe gPeer1
            leaseManaged(instanceB).use { c2 ->
                queryCount(c2) shouldBe L2_ROWS
                val eventsBeforePeer = capture.events().size
                publishRawInvalidation(instanceA, """{"origin":"legacy-peer","name":"$LAKE"}""")
                awaitCondition(PEER_WAIT_MILLIS, "B retires G2 on legacy peer envelope") {
                    capture.events().drop(eventsBeforePeer).any { ev ->
                        val msg = ev.formattedMessage
                        msg.contains("event=lake.generation_retired") &&
                            msg.contains(gPeer2.toString()) &&
                            msg.contains("trigger=peer_invalidation")
                    }
                }
                retiredGenerationsHolding(instanceB) shouldBe 2
                leaseExpectingDatapipelinesErrorCode(instanceB) shouldBe "lake.unavailable"
            }
            awaitCondition(REAP_WAIT_MILLIS, "B reaps G2 for recovery") {
                reapRetiredPools(instanceB)
                retiredGenerationsHolding(instanceB) == 1
            }
            val gPeer3 = readerGeneration(instanceB)
            gPeer3 shouldNotBe gPeer2
            leaseManaged(instanceB).use { queryCount(it) shouldBe L2_ROWS }
        }
    }

    private fun drainBothInstances() {
        awaitCondition(REAP_WAIT_MILLIS, "both instances reap drained retired pools") {
            reapRetiredPools(instanceA)
            reapRetiredPools(instanceB)
            retiredGenerationsHolding(instanceA) == 0 && retiredGenerationsHolding(instanceB) == 0
        }
    }

    // -------------------------------------------------------- fixture & reflection helpers

    private fun bootInstance(appName: String): ConfigurableApplicationContext {
        val url = database.jdbcUrl + (if ('?' in database.jdbcUrl) "&" else "?") + "ApplicationName=$appName"
        return SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .run(
                "--server.port=0",
                "--management.server.port=0",
                "--spring.datasource.url=$url",
                "--spring.datasource.username=${database.username}",
                "--spring.datasource.password=${database.password}",
                "--datapipelines.redis.password=",
                "--datapipelines.redis.host=${redis.host}",
                "--datapipelines.redis.port=${redis.getMappedPort(REDIS_PORT)}",
                "--datapipelines.jwt.secret=$encryptionKey",
                "--datapipelines.db.encryption-key=$encryptionKey",
                "--datapipelines.auth.oidc.providers[0].name=google",
                "--datapipelines.auth.oidc.providers[0].client-id=test-google-client-id",
                "--datapipelines.auth.oidc.providers[0].client-secret=test-google-client-secret",
                "--datapipelines.auth.oidc.providers[0].issuer-uri=${oidc.issuer}",
                "--datapipelines.auth.oidc.providers[0].display-name=Test google",
                "--datapipelines.auth.base-url=http://localhost:8080",
                "--datapipelines.lake.enabled=true",
                "--datapipelines.lake.name=$LAKE",
                "--datapipelines.lake.storage.bucket=$BUCKET",
                "--datapipelines.lake.storage.region=us-east-1",
                "--datapipelines.lake.storage.endpoint=http://localhost:${minio.getMappedPort(MINIO_PORT)}",
                "--datapipelines.lake.storage.path-style=true",
                "--datapipelines.lake.storage.access-key=$WRITER_ACCESS",
                "--datapipelines.lake.storage.secret-key=$writerSecret",
                "--datapipelines.lake.reads.max-generation-age-seconds=$MAX_AGE_SECONDS",
                "--datapipelines.lake.reads.freshness-tick-seconds=$LONG_TICK_SECONDS",
                "--datapipelines.lake.reads.max-retired-generations=1",
                "--datapipelines.datasources.retire-ceiling-seconds=$RETIRE_CEILING_SECONDS",
                "--datapipelines.datasources.managed-retire-ceiling-seconds=$RETIRE_CEILING_SECONDS",
            ).also { booted += it }
    }

    private fun seedBucket() {
        S3Client
            .builder()
            .endpointOverride(URI.create("http://localhost:${minio.getMappedPort(MINIO_PORT)}"))
            .region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(WRITER_ACCESS, writerSecret)))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .httpClient(UrlConnectionHttpClient.builder().build())
            .build()
            .use { s3 ->
                s3.createBucket { it.bucket(BUCKET) }
                val fixture = Path.of(checkNotNull(ManagedLakeRetirementE2eTest::class.java.getResource("/lake-fixture/iceberg")).toURI())
                Files.walk(fixture).use { paths ->
                    paths.filter { it.isRegularFile() && it.name != ".DS_Store" }.forEach { file ->
                        s3.putObject({ it.bucket(BUCKET).key("iceberg/${file.relativeTo(fixture)}") }, RequestBody.fromFile(file))
                    }
                }
            }
    }

    /** Order 1 leaves the catalog at CURRENT; a standalone run of Order 2 starts from PREVIOUS and moves it here. */
    private fun ensureCatalogAtCurrent() {
        if (metadata.catalogLocation() != CURRENT) metadata.moveCatalogLocation(CURRENT)
        runFreshnessRefresh(instanceA)
        runFreshnessRefresh(instanceB)
        drainBothInstances()
    }

    private fun runProjectionRepair(context: ConfigurableApplicationContext): Int {
        val runtime = context.getBean("lakeAppendRuntime")
        val settler = runtime.javaClass.getMethod("getSettler").invoke(runtime)
        val projectionField = settler.javaClass.getDeclaredField("projection").apply { isAccessible = true }
        val projection = projectionField.get(settler)
        val targetClass = Class.forName("co.datapipelines.lake.settle.DeliverySettlementTarget")
        val target =
            targetClass
                .getConstructor(UUID::class.java, String::class.java, String::class.java, UUID::class.java)
                .newInstance(tableId, "sales", "trips", systemActor)
        return projection.javaClass.getMethod("repair", targetClass).invoke(projection, target) as Int
    }

    private fun invokeProjectionInvalidationCallback(context: ConfigurableApplicationContext) {
        val callback = context.getBean("lakeProjectionInvalidation")
        // The bean is a package-private SAM lambda: only the public interface's method is invocable from here.
        Class
            .forName("co.datapipelines.lake.delivery.LakeProjectionInvalidation")
            .getMethod("changed", String::class.java)
            .invoke(callback, LAKE)
    }

    private fun runFreshnessRefresh(context: ConfigurableApplicationContext): Int {
        val scheduler = context.getBean("managedLakeFreshnessScheduler")
        val catalogField = scheduler.javaClass.getDeclaredField("catalog").apply { isAccessible = true }
        val catalog = catalogField.get(scheduler)
        val registry = context.getBean("datasourceRegistry")
        val catalogInterface = Class.forName("co.datapipelines.datasources.ManagedLakeCatalog")
        return registryType
            .getMethod("refreshManagedGenerations", catalogInterface)
            .invoke(registry, catalog) as Int
    }

    private fun reconcilePools(context: ConfigurableApplicationContext): Int {
        val registry = context.getBean("datasourceRegistry")
        return registryType.getMethod("reconcilePools").invoke(registry) as Int
    }

    private fun reapRetiredPools(context: ConfigurableApplicationContext) {
        val registry = context.getBean("datasourceRegistry")
        registryType.getMethod("reapRetiredPools").invoke(registry)
    }

    private fun retirePool(
        context: ConfigurableApplicationContext,
        causeName: String,
    ): Boolean {
        val registry = context.getBean("datasourceRegistry")
        val causeClass = Class.forName("co.datapipelines.datasources.pooling.PoolRetirementCause")
        val cause = causeClass.getMethod("valueOf", String::class.java).invoke(null, causeName)
        return registryType
            .getMethod("retirePool", String::class.java, causeClass)
            .invoke(registry, LAKE, cause) as Boolean
    }

    private fun retirePoolAfterProjectionRepair(
        context: ConfigurableApplicationContext,
        provider: Any,
        causeName: String,
    ): Boolean {
        val registry = context.getBean("datasourceRegistry")
        val providerClass = Class.forName("co.datapipelines.datasources.pooling.ProjectionRepairSnapshotProvider")
        val causeClass = Class.forName("co.datapipelines.datasources.pooling.PoolRetirementCause")
        val cause = causeClass.getMethod("valueOf", String::class.java).invoke(null, causeName)
        return registryType
            .getMethod("retirePoolAfterProjectionRepair", String::class.java, providerClass, causeClass)
            .invoke(registry, LAKE, provider, cause) as Boolean
    }

    private fun failedSnapshotProvider(
        reason: String,
        onRead: () -> Unit,
    ): Any {
        val providerClass = Class.forName("co.datapipelines.datasources.pooling.ProjectionRepairSnapshotProvider")
        val failedClass = Class.forName("co.datapipelines.datasources.pooling.ProjectionRepairReadResult\$Failed")
        val failedResult = failedClass.getConstructor(String::class.java).newInstance(reason)
        return Proxy.newProxyInstance(providerClass.classLoader, arrayOf(providerClass)) { _, method, _ ->
            if (method.name == "read") {
                onRead()
                failedResult
            } else {
                null
            }
        }
    }

    private fun poolManager(context: ConfigurableApplicationContext): Any {
        val registry = context.getBean("datasourceRegistry")
        return privateField(registry, "poolManager").shouldNotBeNull()
    }

    private fun privateField(
        owner: Any,
        name: String,
    ): Any? =
        owner.javaClass
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(owner)

    /** The live pool's recorded row version, read without the side effects of `reconcilePools`; null when no pool is live. */
    private fun observedRowVersion(context: ConfigurableApplicationContext): Instant? {
        val pools = privateField(poolManager(context), "pools") as Map<*, *>
        return pools[LAKE]?.let { live -> privateField(live, "rowVersion") as Instant? }
    }

    private fun retiredGenerationsHolding(context: ConfigurableApplicationContext): Int {
        val poolManager = poolManager(context)
        return poolManager.javaClass.getMethod("retiredGenerationsHolding", String::class.java).invoke(poolManager, LAKE) as Int
    }

    private fun readerGeneration(context: ConfigurableApplicationContext): UUID = ManagedLakeReadsFixture.readerGeneration(context)

    private fun leaseManaged(context: ConfigurableApplicationContext): Connection = ManagedLakeReadsFixture.leaseManaged(context)

    private fun leaseExpectingDatapipelinesErrorCode(context: ConfigurableApplicationContext): String {
        val failure = shouldThrow<InvocationTargetException> { ManagedLakeReadsFixture.readerPool(context) }
        val cause = failure.targetException.shouldNotBeNull()
        return cause.javaClass.getMethod("getCode").invoke(cause) as String
    }

    private fun publishRawInvalidation(
        context: ConfigurableApplicationContext,
        payload: String,
    ) {
        // spring-data-redis is not on this module's test compile classpath.
        val templateClass = Class.forName("org.springframework.data.redis.core.StringRedisTemplate")
        templateClass
            .getMethod("convertAndSend", String::class.java, Any::class.java)
            .invoke(context.getBean(templateClass), "dp:datasource-invalidated", payload)
    }

    private fun queryCount(connection: Connection): Int =
        connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM $LAKE.sales.trips").use { rs ->
                rs.next() shouldBe true
                rs.getInt(1)
            }
        }

    private fun attachLogCapture(): SnapshotListAppender {
        val appender = SnapshotListAppender().apply { start() }
        (LoggerFactory.getLogger("co.datapipelines") as Logger).addAppender(appender)
        return appender
    }

    private fun detachLogCapture(appender: SnapshotListAppender) {
        (LoggerFactory.getLogger("co.datapipelines") as Logger).detachAppender(appender)
        appender.stop()
    }

    private fun awaitCondition(
        budgetMillis: Long,
        description: String,
        predicate: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(POLL_MILLIS)
        }
        withClue("$description within $budgetMillis ms") { predicate() shouldBe true }
    }

    /** The metadata-database side of the fixture: out-of-band catalog and datasource-row writes. */
    private class RetirementMetadata(
        private val database: SharedE2e.SharedPostgresRef,
    ) {
        fun <T> withConnection(block: (Connection) -> T): T =
            DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use(block)

        fun querySystemActor(): UUID =
            withConnection { connection ->
                connection.createStatement().use { st ->
                    st.executeQuery("SELECT created_by FROM datasources WHERE name = '${ManagedLakeReadsFixture.LAKE}'").use { rs ->
                        rs.next() shouldBe true
                        rs.getObject(1, UUID::class.java)
                    }
                }
            }

        fun seedManagedTableAt(location: String): UUID =
            withConnection { connection ->
                val actor = querySystemActor()
                val namespaceId = UUID.randomUUID()
                val id = UUID.randomUUID()
                connection.createStatement().use {
                    it.execute(
                        "INSERT INTO lake_namespaces (id, name, status, created_by) VALUES ('$namespaceId', 'sales', 'active', '$actor')",
                    )
                    it.execute(
                        "INSERT INTO lake_tables_managed (id, namespace_id, name, status, policy_json, profile_id, created_by) " +
                            "VALUES ('$id', '$namespaceId', 'trips', 'active', '{}', " +
                            "(SELECT id FROM lake_profiles WHERE is_default), '$actor')",
                    )
                }
                ManagedLakeReadsFixture.underLease(connection) {
                    connection
                        .prepareStatement(
                            "INSERT INTO iceberg_tables (catalog_name, table_namespace, table_name, metadata_location, " +
                                "previous_metadata_location, iceberg_type) VALUES (?, 'sales', 'trips', ?, NULL, 'TABLE')",
                        ).use { ps ->
                            ps.setString(1, ManagedLakeReadsFixture.LAKE)
                            ps.setString(2, location)
                            ps.executeUpdate() shouldBe 1
                        }
                }
                id
            }

        fun moveCatalogLocation(nextLocation: String) {
            withConnection { connection ->
                ManagedLakeReadsFixture.underLease(connection) {
                    connection
                        .prepareStatement(
                            "UPDATE iceberg_tables SET previous_metadata_location = metadata_location, " +
                                "metadata_location = ? WHERE catalog_name = ? AND table_namespace = 'sales' AND table_name = 'trips'",
                        ).use { ps ->
                            ps.setString(1, nextLocation)
                            ps.setString(2, ManagedLakeReadsFixture.LAKE)
                            ps.executeUpdate() shouldBe 1
                        }
                }
            }
        }

        fun catalogLocation(): String =
            withConnection { connection ->
                connection
                    .prepareStatement(
                        "SELECT metadata_location FROM iceberg_tables " +
                            "WHERE catalog_name = ? AND table_namespace = 'sales' AND table_name = 'trips'",
                    ).use { ps ->
                        ps.setString(1, ManagedLakeReadsFixture.LAKE)
                        ps.executeQuery().use { rs ->
                            rs.next() shouldBe true
                            rs.getString(1)
                        }
                    }
            }

        fun bumpDatasourceTimestampOnly(): Instant =
            withConnection { connection ->
                connection
                    .prepareStatement(
                        "UPDATE datasources SET updated_at = GREATEST(clock_timestamp(), updated_at + interval '1 second') " +
                            "WHERE name = ? RETURNING updated_at",
                    ).use { ps ->
                        ps.setString(1, ManagedLakeReadsFixture.LAKE)
                        ps.executeQuery().use { rs ->
                            rs.next() shouldBe true
                            rs.getTimestamp(1).toInstant()
                        }
                    }
            }

        fun datasourceUpdatedAt(): Instant =
            withConnection { connection ->
                connection.prepareStatement("SELECT updated_at FROM datasources WHERE name = ?").use { ps ->
                    ps.setString(1, ManagedLakeReadsFixture.LAKE)
                    ps.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getTimestamp(1).toInstant()
                    }
                }
            }

        fun updateDatasourceDescriptionOutOfBand(description: String) {
            withConnection { connection ->
                connection
                    .prepareStatement(
                        "UPDATE datasources SET description = ?, " +
                            "updated_at = GREATEST(clock_timestamp(), updated_at + interval '1 second') WHERE name = ?",
                    ).use { ps ->
                        ps.setString(1, description)
                        ps.setString(2, ManagedLakeReadsFixture.LAKE)
                        ps.executeUpdate() shouldBe 1
                    }
            }
        }
    }

    private companion object {
        const val CLASS_TIMEOUT_SECONDS = 300L
        const val LAKE = "lake"
        const val BUCKET = "dp-lake-it"
        const val WRITER_ACCESS = "dpwriter1022"
        const val MINIO_PORT = 9000
        const val REDIS_PORT = 6379
        const val MAX_AGE_SECONDS = 900L
        const val LONG_TICK_SECONDS = 600L
        const val RETIRE_CEILING_SECONDS = 60L
        const val L1_ROWS = 1000
        const val L2_ROWS = 2000
        const val POLL_MILLIS = 50L
        const val PEER_WAIT_MILLIS = 15_000L
        const val REAP_WAIT_MILLIS = 15_000L
        const val BARRIER_SECONDS = 20L
        const val TIMEOUT_UPPER_MS = 4_500L

        const val METADATA = "s3://$BUCKET/iceberg/trips_iceberg/metadata"
        const val PREVIOUS = "$METADATA/00001-7c81713e-1543-46ec-b6f4-6b3875c8b8c3.metadata.json"
        const val CURRENT = "$METADATA/00002-dba28368-bd68-452e-bd41-3bac13f6d77b.metadata.json"
    }
}
