package co.datapipelines.web.pipelines

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.pipeline.PipelineErrorCodes
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

/**
 * [PromotionTargetClient.cachedInventory] — the promoter lens's inventory read (178): one
 * target call per workspace per TTL window, an unreachable target remembered for the same
 * window (one probe, ONE WARN), the counter's three outcomes, [PromotionTargetClient.invalidate],
 * and `0` as "no cache".
 *
 * The target is a real JDK `HttpServer` on a loopback port counting its requests — the
 * request count is the fact every assertion here rests on — and the clock is injected so a
 * window "passes" without sleeping. The counter is a real [SimpleMeterRegistry]: a strict mock
 * would make a MISSING increment unobservable (MISTAKES.md), and the outcome tag set is the
 * closed set observability §4.1 documents.
 */
class PromotionTargetClientCacheTest {
    private val registry = SimpleMeterRegistry()
    private var now = 0L
    private val requests = AtomicInteger()
    private var server: HttpServer? = null

    // raw-list-appender: synchronous — the client's blocking send logs on the test thread
    private val warnings = ListAppender<ILoggingEvent>().also { it.start() }
    private val logger = LoggerFactory.getLogger(PromotionTargetClient::class.java) as Logger

    init {
        logger.addAppender(warnings)
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
        logger.detachAppender(warnings)
    }

    @Test
    fun `one probe serves a window - hit after miss, and the window's end probes again`() {
        val client = client(serving(), ttlSeconds = 60)

        val first = client.cachedInventory("analytics")
        val second = client.cachedInventory("analytics")
        now += 59_000_000_000L
        val third = client.cachedInventory("analytics")
        now += 2_000_000_000L
        val fourth = client.cachedInventory("analytics")

        listOf(first, second, third, fourth).forEach { it.shouldBeInstanceOf<PromotionTargetClient.CachedInventory.Present>() }
        (first as PromotionTargetClient.CachedInventory.Present).inventory.deployment shouldBe "uat"
        withClue("two probes: the first read and the one past the window") { requests.get() shouldBe 2 }
        count("miss") shouldBe 2.0
        count("hit") shouldBe 2.0
        count("unreachable") shouldBe 0.0
    }

    @Test
    fun `the cache is per workspace, and invalidate drops one workspace's entry only`() {
        val client = client(serving(), ttlSeconds = 60)

        client.cachedInventory("analytics")
        client.cachedInventory("finance")
        client.cachedInventory("analytics")
        requests.get() shouldBe 2

        client.invalidate("analytics")
        client.cachedInventory("analytics")
        client.cachedInventory("finance")

        withClue("analytics probed again after the invalidation; finance still served from its window") {
            requests.get() shouldBe 3
        }
    }

    @Test
    fun `an unreachable target is remembered for the window - one probe, one WARN, then hits`() {
        val client = client(deadPort(), ttlSeconds = 60)

        val first = client.cachedInventory("analytics")
        val second = client.cachedInventory("analytics")
        val third = client.cachedInventory("analytics")

        first.shouldBeInstanceOf<PromotionTargetClient.CachedInventory.Unreachable>()
        first.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
        first.reason shouldBe "ConnectException"
        second shouldBe first
        third shouldBe first
        count("unreachable") shouldBe 1.0
        count("hit") shouldBe 2.0
        val warns =
            warnings.list.filter {
                it.level == Level.WARN &&
                    it.formattedMessage.contains("event=pipeline.promotion.lens_unavailable")
            }
        withClue("the WARN is logged on the probe, so it is once per window by construction") { warns.size shouldBe 1 }
        warns.single().formattedMessage.contains("reason=ConnectException") shouldBe true
        warns.single().formattedMessage.contains("workspace=analytics") shouldBe true
        warns.single().formattedMessage.contains("sender-side-secret") shouldBe false

        now += 61_000_000_000L
        client.cachedInventory("analytics")
        withClue("the next window probes again and warns again") {
            count("unreachable") shouldBe 2.0
            warnings.list.count { it.formattedMessage.contains("lens_unavailable") } shouldBe 2
        }
    }

    @Test
    fun `no configured target is the unreachable outcome too, with its own reason`() {
        val client =
            PromotionTargetClient(
                PromotionProperties(target = PromotionProperties.Target(baseUrl = null), inventoryCacheTtlSeconds = 60),
                meterRegistry = registry,
                nowNanos = { now },
            )

        val outcome = client.cachedInventory("analytics")

        outcome.shouldBeInstanceOf<PromotionTargetClient.CachedInventory.Unreachable>()
        outcome.reason shouldBe "no_target_configured"
        count("unreachable") shouldBe 1.0
    }

    @Test
    fun `a TTL of zero disables the cache - every read probes and nothing is remembered`() {
        val client = client(serving(), ttlSeconds = 0)

        repeat(3) { client.cachedInventory("analytics") }

        requests.get() shouldBe 3
        count("miss") shouldBe 3.0
        count("hit") shouldBe 0.0
    }

    @Test
    fun `the fresh read the push path uses never touches the cache`() {
        val client = client(serving(), ttlSeconds = 60)

        client.inventory("analytics")
        client.inventory("analytics")
        client.cachedInventory("analytics")

        withClue("two fresh probes and one cached-path miss — the fresh reads did not seed the window") {
            requests.get() shouldBe 3
            count("miss") shouldBe 1.0
        }
    }

    // ---- #523 §C: the cache is cleared on each of the six exits of a press (a REAL client and the REAL service) ----

    @Test
    fun `exit 1 - the press's own inventory request fails - the cache is still cleared`() {
        val press = Press(inventoryFailsOnce = true)
        press.seed()

        runCatching { press.promote("acme/p") }.isFailure shouldBe true

        press.reloadSawTwoMoreGets()
    }

    @Test
    fun `exit 2 - a refusal of R4-2 - the cache is cleared`() {
        val press = Press()
        press.seed()

        runCatching { press.promote("acme/hidden", lensed = true) }.isFailure shouldBe true

        press.reloadSawTwoMoreGets()
    }

    @Test
    fun `exit 3 - completed - the cache is cleared`() {
        val press = Press()
        press.seed()

        press.promote("acme/p").state shouldBe PromotionRun.STATE_COMPLETED

        press.reloadSawTwoMoreGets()
    }

    @Test
    fun `exit 4 - stopped - the cache is cleared`() {
        val press = Press(pushStatus = 409)
        press.seed()

        press.promote("acme/p").state shouldBe PromotionRun.STATE_STOPPED

        press.reloadSawTwoMoreGets()
    }

    @Test
    fun `exit 5 - paused - the cache is cleared`() {
        val press = Press(budgetSpent = true)
        press.seed()

        press.promote("acme/p").state shouldBe PromotionRun.STATE_PAUSED

        press.reloadSawTwoMoreGets()
    }

    @Test
    fun `exit 6 - an exception thrown from inside the run - the cache is cleared`() {
        val press = Press(payloadThrows = true)
        press.seed()

        runCatching { press.promote("acme/p") }.isFailure shouldBe true

        press.reloadSawTwoMoreGets()
    }

    /** One press of the real service through a real client, against [stepServer]; the source reads are mocks. */
    private inner class Press(
        private val inventoryFailsOnce: Boolean = false,
        pushStatus: Int = 200,
        private val budgetSpent: Boolean = false,
        private val payloadThrows: Boolean = false,
    ) {
        private val workspace = java.util.UUID.randomUUID()
        private val pipelineId = java.util.UUID.randomUUID()
        private val url = stepServer(pushStatus)
        private val client = client(url, ttlSeconds = 60)
        private var spent = false
        private val clock =
            object : java.time.Clock() {
                private var at = java.time.Instant.parse("2026-12-01T10:00:00Z")

                override fun getZone() = java.time.ZoneOffset.UTC

                override fun withZone(zone: java.time.ZoneId?) = this

                override fun instant(): java.time.Instant {
                    if (spent) at = at.plusSeconds(BUDGET_JUMP_SECONDS)
                    return at
                }
            }
        private val pipelines = io.mockk.mockk<co.datapipelines.pipeline.PipelineRepository>()
        private val templates = io.mockk.mockk<co.datapipelines.templates.TemplateRepository>()
        private val sets = io.mockk.mockk<co.datapipelines.parameters.ParameterSetRepository>()
        private val visualizations = io.mockk.mockk<co.datapipelines.visualization.VisualizationRepository>()
        private val dashboards = io.mockk.mockk<co.datapipelines.visualization.DashboardRepository>()
        private val walk = io.mockk.mockk<co.datapipelines.application.dependencies.ReleasePlanningWalk>()
        private val payloads = io.mockk.mockk<PromotionStepPayloads>()
        private val stored = PromotionStoredReleases(pipelines, templates, sets, visualizations, dashboards)
        private val service =
            PromotionService(
                client = client,
                promotionProperties = PromotionProperties(target = PromotionProperties.Target(url, "sender-side-secret")),
                deploymentName = "dev",
                views = io.mockk.mockk(),
                storedReleases = stored,
                sourceReads =
                    PromotionSourceReads(
                        stored,
                        walk,
                        pipelines,
                        templates,
                        sets,
                        visualizations,
                        dashboards,
                        StatementCeiling.NONE,
                    ),
                payloads = payloads,
                clock = clock,
                runIds = {
                    spent = budgetSpent
                    "run-1"
                },
            )

        init {
            io.mockk.every { templates.findStoredReleases(workspace) } returns emptyList()
            io.mockk.every { sets.findStoredReleases(workspace) } returns emptyList()
            io.mockk.every { visualizations.findStoredReleases(workspace) } returns emptyList()
            io.mockk.every { dashboards.findStoredReleases(workspace) } returns emptyList()
            io.mockk.every { pipelines.findStoredReleases(workspace) } returns
                listOf(
                    co.datapipelines.pipeline.release.StoredReleaseRow(
                        pipelineId.toString(),
                        "acme/p",
                        "P",
                        1,
                        "h1",
                        co.datapipelines.pipeline.release.StoredReleaseRow.POINTER_RELEASE,
                        1,
                    ),
                )
            io.mockk.every { pipelines.findReleasedVersions(workspace, pipelineId) } returns
                listOf(
                    co.datapipelines.pipeline.release
                        .StoredReleaseVersion(1, "h1", "acme/p"),
                )
            io.mockk.every { walk.snapshot(any(), any(), any()) } answers { releasedRoot() }
            io.mockk.every { payloads.entryOf(workspace, co.datapipelines.dependencies.FamilyKey.PIPELINE, any()) } answers {
                if (payloadThrows) error("a payload read failed")
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                    .objectNode()
                    .put("id", pipelineId.toString())
                    .put("version", 1)
            }
        }

        /** The cache seeded: two cached reads, ONE inventory GET. */
        fun seed() {
            client.cachedInventory("acme")
            client.cachedInventory("acme")
            withClue("the cache is seeded: two cached reads, one GET") { inventoryGets.get() shouldBe 1 }
            inventoryGets.set(0)
            // "Fails once" is the PRESS's own request (a 500), never the seeding read; the reload finds it healthy.
            failNextInventory.set(inventoryFailsOnce)
        }

        fun promote(
            name: String,
            lensed: Boolean = false,
        ): PromotionRun =
            service.promote(
                workspace,
                "acme",
                java.util.UUID.randomUUID(),
                lensed,
                emptyList(),
                emptyList(),
                listOf(name),
                emptyList(),
                emptyList(),
            )

        /** The press's own GET (or its failed attempt) and the reload's: exactly two more. */
        fun reloadSawTwoMoreGets() {
            client.cachedInventory("acme")
            withClue("the press's inventory GET and the reload's — a cache left warm would serve the reload") {
                inventoryGets.get() shouldBe 2
            }
        }
    }

    private val inventoryGets = AtomicInteger()

    /** A stub target: the level-1 inventory (failing once when asked), and a push answered by the step it carried. */
    private fun stepServer(pushStatus: Int): String {
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        started.createContext("/api/v1/promotion/inventory") { exchange ->
            inventoryGets.incrementAndGet()
            if (failNextInventory.getAndSet(false)) {
                reply(exchange, 500, """{"schema_version":1,"correlation_id":"c","error":{"code":"internal","message":"x"}}""")
            } else {
                reply(
                    exchange,
                    200,
                    """{"schema_version":1,"correlation_id":"c","data":{"deployment":"uat","authoring_enabled":false,""" +
                        """"workspace":"acme","pipelines":[],"templates":[],"datasources":[],"promotion_steps":1,""" +
                        """"stored_releases":{"templates":[],"parameter_sets":[],"pipelines":[],"visualizations":[],"dashboards":[]}}}""",
                )
            }
        }
        started.createContext("/api/v1/promotion/push") { exchange ->
            val sent = MAPPER.readTree(exchange.requestBody.readAllBytes())
            val entry = sent.path("pipelines").first()
            if (pushStatus == 200) {
                reply(
                    exchange,
                    200,
                    """{"schema_version":1,"correlation_id":"c","data":{"workspace":"acme","source_env":"dev",""" +
                        """"templates":0,"pipelines":1,"endpoints":0,"parameter_sets":0,"visualizations":0,"dashboards":0,""" +
                        """"objects":[{"family":"pipeline","id":"${entry.path("id").asText()}","object_created":true,""" +
                        """"serving_version":null,"outcomes":[{"version":1,"outcome":"added"}]}]}}""",
                )
            } else {
                reply(
                    exchange,
                    pushStatus,
                    """{"schema_version":1,"correlation_id":"c","error":{"code":"pipeline.version.conflict","message":"no"}}""",
                )
            }
        }
        started.start()
        server = started
        return "http://127.0.0.1:${started.address.port}"
    }

    private val failNextInventory =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    private fun reply(
        exchange: com.sun.net.httpserver.HttpExchange,
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    /** One RESOLVED, RELEASED pipeline root with no edge. */
    private fun releasedRoot(): co.datapipelines.dependencies.GraphSnapshot {
        val root =
            io.mockk.mockk<co.datapipelines.dependencies.Node>(relaxed = true) {
                io.mockk.every { nodeId } returns "n1"
                io.mockk.every { family } returns co.datapipelines.dependencies.FamilyKey.PIPELINE
                io.mockk.every { resolution } returns co.datapipelines.dependencies.Resolution.RESOLVED
                io.mockk.every { lifecycle } returns co.datapipelines.dependencies.Lifecycle.RELEASED
            }
        return io.mockk.mockk(relaxed = true) {
            io.mockk.every { roots } returns listOf("n1")
            io.mockk.every { node("n1") } returns root
            io.mockk.every { nodes } returns listOf(root)
            io.mockk.every { edges } returns emptyList()
            io.mockk.every { diagnostics } returns emptyList()
        }
    }

    private fun count(outcome: String): Double =
        registry
            .find(PromotionTargetClient.LENS_INVENTORY_METRIC)
            .tag("outcome", outcome)
            .counter()
            ?.count() ?: 0.0

    private fun client(
        baseUrl: String,
        ttlSeconds: Long,
    ): PromotionTargetClient =
        PromotionTargetClient(
            PromotionProperties(
                target = PromotionProperties.Target(baseUrl = baseUrl, serverKey = "sender-side-secret"),
                inventoryCacheTtlSeconds = ttlSeconds,
            ),
            meterRegistry = registry,
            nowNanos = { now },
        )

    /** A stub receiver answering §18.1's envelope for any workspace, counting requests. */
    private fun serving(): String {
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        started.createContext("/api/v1/promotion/inventory") { exchange ->
            requests.incrementAndGet()
            val body =
                """{"schema_version":1,"correlation_id":"c","data":{"deployment":"uat","authoring_enabled":false,""" +
                    """"workspace":"analytics","pipelines":[],"templates":[],"datasources":[]}}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        started.start()
        server = started
        return "http://127.0.0.1:${started.address.port}"
    }

    /** A loopback port nothing listens on — the connection is refused, not timed out. */
    private fun deadPort(): String {
        val port = ServerSocket(0).use { it.localPort }
        return "http://127.0.0.1:$port"
    }

    private companion object {
        val MAPPER =
            co.datapipelines.pipeline.PipelineJson
                .objectMapper()

        /** Past the default 45 s budget on every read once armed: the budget is spent before the first step. */
        const val BUDGET_JUMP_SECONDS = 60L
    }
}
