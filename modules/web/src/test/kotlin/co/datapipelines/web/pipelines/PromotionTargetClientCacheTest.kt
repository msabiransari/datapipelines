package co.datapipelines.web.pipelines

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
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

    /** #1169 — every client this class builds owns a deadline timer: the teardown closes each, after a failed assertion too. */
    private val clients = mutableListOf<PromotionTargetClient>()

    @AfterEach
    fun stop() {
        clients.forEach(PromotionTargetClient::close)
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
            ).also { clients += it }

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

    // ---- #523 r9 §A: a step-capable inventory without its five stored-release lists is malformed AT THE CLIENT ----

    /**
     * #523 r9 (§A, R10) — five incomplete step-capable answers, each through the REAL client over real JSON: no
     * `stored_releases`, a null one, a family list missing (at level 2), a family list null, and the five lists with one
     * of them missing at level 1. The fresh read throws the existing `malformed_response` (code, reason, target,
     * status) and its message names members, never the body's bytes.
     */
    @Test
    fun `r9 A - a step-capable answer without stored_releases or one of its five lists - the fresh read is malformed_response`() {
        INCOMPLETE.forEach { (label, data) ->
            requests.set(0)
            val client = client(document(data), ttlSeconds = 60)

            val refused = runCatching { client.inventory("analytics") }.exceptionOrNull()

            withClue(label) {
                refused.shouldBeInstanceOf<co.datapipelines.web.api.ApiException>()
                refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
                refused.details["reason"] shouldBe "malformed_response"
                refused.details["target_status"] shouldBe 200
                refused.details["target"] shouldBe client.targetBaseUrl
                refused.message.orEmpty().contains(BODY_SENTINEL) shouldBe false
                requests.get() shouldBe 1
            }
            server?.stop(0)
        }
    }

    /**
     * #523 r9 §A on the CACHED path: the malformed answer is remembered with its reason and code (one probe, one WARN,
     * the in-window reread a hit returning the same failure), and the page's rule and the promoter lens both fail
     * closed on it — never a listing read from an incomplete answer.
     */
    @Test
    fun `r9 A - the cached read remembers malformed_response for the window, and the page and the lens fail closed`() {
        INCOMPLETE.forEach { (label, data) ->
            requests.set(0)
            warnings.list.clear()
            val client = client(document(data), ttlSeconds = 60)
            val views = PromotableViews(io.mockk.mockk(), client, io.mockk.mockk(), io.mockk.mockk())
            val workspace = java.util.UUID.randomUUID()

            val first = client.cachedInventory("analytics")
            val page = views.compute(workspace, "analytics")
            val lens =
                views.viewFor(
                    co.datapipelines.auth.AuthenticatedPrincipal(
                        java.util.UUID.randomUUID(),
                        "p@e.test",
                        "P",
                        co.datapipelines.auth.AuthMethod.OIDC,
                        workspace =
                            co.datapipelines.auth.WorkspaceContext(
                                workspace,
                                "analytics",
                                role = co.datapipelines.auth.WorkspaceRole.PROMOTER,
                            ),
                    ),
                )

            withClue(label) {
                first shouldBe
                    PromotionTargetClient.CachedInventory.Unreachable(
                        "malformed_response",
                        PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE,
                    )
                page shouldBe
                    PromotableViews.Computed.Unavailable("malformed_response", PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE)
                lens.unavailable?.reason shouldBe "malformed_response"
                lens.pipelines shouldBe co.datapipelines.pipeline.ReadLens.NOTHING
                lens.templates shouldBe co.datapipelines.pipeline.ReadLens.NOTHING
                lens.parameterSets shouldBe co.datapipelines.pipeline.ReadLens.NOTHING
                withClue("one probe in the window: the page and the lens read the remembered failure") { requests.get() shouldBe 1 }
                warnings.list.count { it.formattedMessage.contains("reason=malformed_response") } shouldBe 1
            }
            server?.stop(0)
        }
        count("unreachable") shouldBe INCOMPLETE.size.toDouble()
        count("hit") shouldBe (2 * INCOMPLETE.size).toDouble()
    }

    /**
     * #523 r9 §A's controls: five EMPTY lists are a complete step-capable answer (Present, the page's rule ready); an
     * older answer — no level, a null one, a level of 0 — passes unchanged, and the page reads it as R4.1's
     * `steps_unsupported`, not as malformed.
     */
    @Test
    fun `r9 A - complete envelope v1 families are valid, and an older answer without envelope_version passes to the upgrade path`() {
        val complete = client(document(ENV_1 + ""","families":$SIX_EMPTY"""), ttlSeconds = 0)
        val present = complete.inventory("analytics")
        present.envelopeVersion shouldBe 1
        PromotionStoredReleases.readable(present) shouldBe true
        server?.stop(0)

        listOf("", ""","envelope_version":0""").forEach { level ->
            val older = client(document(level), ttlSeconds = 0)
            val views = PromotableViews(io.mockk.mockk(), older, io.mockk.mockk(), io.mockk.mockk())
            withClue("older answer '$level'") {
                shouldThrow<ApiException> { older.inventory("analytics") }.code shouldBe
                    PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
                views.compute(java.util.UUID.randomUUID(), "analytics") shouldBe
                    PromotableViews.Computed.Unavailable("steps_unsupported", PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED)
            }
            server?.stop(0)
        }
    }

    /**
     * #523 r9 §A on the press: an incomplete step-capable answer to the press's own fresh read ends the press with the
     * malformed failure BEFORE posture and the projection — no grouped read, no run id, no push — and the cache is still
     * cleared on that exit.
     */
    @Test
    fun `r9 A - the fresh press refuses an incomplete answer before any source read - no run id, no push`() {
        INCOMPLETE.forEach { (label, data) ->
            val press = Press(inventoryData = data)

            val refused = runCatching { press.promote("acme/p") }.exceptionOrNull()

            withClue(label) {
                refused.shouldBeInstanceOf<co.datapipelines.web.api.ApiException>()
                refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
                refused.details["reason"] shouldBe "malformed_response"
                press.assertNoSourceReadNoRunNoPush()
            }
            server?.stop(0)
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

    /** #792 — the press the lake question REFUSES: the question's refusal, no run id, no push, and the cache cleared. */
    @Test
    fun `exit 7 - the lake question refuses the press - the cache is cleared`() {
        val press = Press(lake = LAKE_ABSENT)
        press.seed()

        val refusal = shouldThrow<ApiException> { press.promote("acme/p") }

        refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE
        press.assertNoRunNoPush()
        press.reloadSawTwoMoreGets()
    }

    /** #792 — the press the lake question FAILS (an answer that is not this answer): that refusal, and the cache cleared. */
    @Test
    fun `exit 8 - the lake question fails - the cache is cleared`() {
        val press = Press(lake = LAKE_FAILS)
        press.seed()

        val refusal = shouldThrow<ApiException> { press.promote("acme/p") }

        refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
        refusal.details["reason"] shouldBe "malformed_response"
        press.assertNoRunNoPush()
        press.reloadSawTwoMoreGets()
    }

    /** One press of the real service through a real client, against [stepServer]; the source reads are mocks. */
    private inner class Press(
        private val inventoryFailsOnce: Boolean = false,
        pushStatus: Int = 200,
        private val budgetSpent: Boolean = false,
        private val payloadThrows: Boolean = false,
        /** r9 §A — the `data` the stub's inventory answers with; null = the complete level-1 answer. */
        inventoryData: String? = null,
        /** #792 — null: a target without the member; else how the stub answers the lake question. */
        private val lake: String? = null,
    ) {
        private val workspace = java.util.UUID.randomUUID()
        private val pipelineId = java.util.UUID.randomUUID()
        private val url = stepServer(pushStatus, inventoryData, lake)
        private var minted = 0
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
        private val stored =
            PromotionStoredReleases(
                pipelines,
                templates,
                sets,
                visualizations,
                dashboards,
                io.mockk.mockk<PublishedEndpointVersionRepository> {
                    io.mockk.every {
                        findStoredReleases(
                            any(),
                            any(),
                        )
                    } returns emptyList()
                },
            )
        private val service =
            PromotionService(
                client = client,
                promotionProperties = PromotionProperties(target = PromotionProperties.Target(url, "sender-side-secret")),
                deploymentName = "dev",
                views = io.mockk.mockk(),
                sourceReads =
                    PromotionSourceReads(
                        stored,
                        walk,
                        StatementCeiling.NONE,
                    ),
                payloads = payloads,
                // #792 — the real question over one index row of the pipeline, asked through the real client.
                lakeTablesQuestion =
                    lake?.let {
                        PromotionLakeTablesQuestion({ listOf(LAKE_ROW) }, client::lakeTableStates)
                    },
                clock = clock,
                runIds = {
                    spent = budgetSpent
                    minted++
                    "00000000-0000-4000-8000-000000000001"
                },
            )

        init {
            io.mockk.every { templates.findStoredReleases(workspace, any()) } returns emptyList()
            io.mockk.every { sets.findStoredReleases(workspace, any()) } returns emptyList()
            io.mockk.every { visualizations.findStoredReleases(workspace, any()) } returns emptyList()
            io.mockk.every { dashboards.findStoredReleases(workspace, any()) } returns emptyList()
            io.mockk.every { pipelines.findStoredReleases(workspace, any()) } returns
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
            io.mockk.every { pipelines.findReleasedVersions(workspace, pipelineId, any()) } returns
                listOf(
                    co.datapipelines.pipeline.release
                        .StoredReleaseVersion(1, "h1", "acme/p"),
                )
            io.mockk.every { walk.snapshot(any(), any(), any()) } answers { releasedRoot() }
            io.mockk.every { payloads.stepEntryOf(workspace, co.datapipelines.dependencies.FamilyKey.PIPELINE, any(), any()) } answers {
                if (payloadThrows) error("a payload read failed")
                PromotionWire.StepEntry(
                    identity = listOf(pipelineId.toString()),
                    version = 1,
                    bodyHash = "h1",
                    payload =
                        com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                            .objectNode()
                            .put("id", pipelineId.toString())
                            .put("version", 1),
                    pins = emptyList(),
                )
            }
            PromotionFamilies.ALL.forEach { fam ->
                io.mockk.every { payloads.readDefinition(workspace, fam, any(), any()) } returns null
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
                emptyList(),
            )

        /** r9 §A — the press ended at its inventory: no grouped source read, no run id minted, no push. */
        fun assertNoSourceReadNoRunNoPush() {
            io.mockk.verify(exactly = 0) { templates.findStoredReleases(any(), any()) }
            io.mockk.verify(exactly = 0) { pipelines.findStoredReleases(any(), any()) }
            minted shouldBe 0
            pushes.get() shouldBe 0
        }

        /** #792 — the press ended at the question: no run id minted, no push. */
        fun assertNoRunNoPush() {
            minted shouldBe 0
            pushes.get() shouldBe 0
        }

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
    private fun stepServer(
        pushStatus: Int,
        inventoryData: String? = null,
        lake: String? = null,
    ): String {
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        // #792 — the lake question: every asked row echoed `absent`, or an answer that is not JSON.
        started.createContext("/api/v1/promotion/lake-table-states") { exchange ->
            val asked = MAPPER.readTree(exchange.requestBody.readAllBytes()).path("rows")
            if (lake == LAKE_FAILS) {
                reply(exchange, 200, "<html>proxy</html>")
            } else {
                val rows = asked.map { (it as com.fasterxml.jackson.databind.node.ObjectNode).deepCopy().put("state", "absent") }
                reply(exchange, 200, """{"schema_version":1,"correlation_id":"c","data":{"rows":$rows}}""")
            }
        }
        started.createContext("/api/v1/promotion/inventory") { exchange ->
            inventoryGets.incrementAndGet()
            if (failNextInventory.getAndSet(false)) {
                reply(exchange, 500, """{"schema_version":1,"correlation_id":"c","error":{"code":"internal","message":"x"}}""")
            } else if (inventoryData != null) {
                reply(exchange, 200, envelope(inventoryData))
            } else {
                reply(
                    exchange,
                    200,
                    """{"schema_version":1,"correlation_id":"c","data":{"envelope_version":1,"deployment":"uat",""" +
                        """"authoring_enabled":false,""" +
                        (if (lake != null) """"lake_table_states":true,""" else "") +
                        """"workspace":"acme","datasources":[],"families":$SIX_EMPTY}}""",
                )
            }
        }
        started.createContext("/api/v1/promotion/push") { exchange ->
            pushes.incrementAndGet()
            val sent = MAPPER.readTree(exchange.requestBody.readAllBytes())
            if (pushStatus == 200) {
                reply(exchange, 200, receiptForStep(sent))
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

    private fun receiptForStep(sent: com.fasterxml.jackson.databind.JsonNode): String {
        val entry = sent.path("entries").first()
        return """{"schema_version":1,"correlation_id":"c","data":{"envelope_version":1,""" +
            """"operation_id":"${sent.path("operation_id").asText()}","step_id":${sent.path("step_id").asInt()},""" +
            """"plan_sha256":"${sent.path("plan_sha256").asText()}",""" +
            """"payload_sha256":"${sent.path("payload_sha256").asText()}",""" +
            """"workspace":"acme","family":"pipeline","format_version":1,""" +
            """"objects":[{"identity":["${entry.path("identity")[0].asText()}"],"object_created":true,""" +
            """"outcomes":[{"version":1,"body_hash":"${entry.path("body_hash").asText()}",""" +
            """"result":"added","visibility":"eligible"}],"metadata":{}}],""" +
            """"counts":{"objects":1,"added":1,"unchanged":0,"staged":0},""" +
            """"lake_warnings":{"compared":true,"total":0,"rows":[]}}}"""
    }

    private val pushes = AtomicInteger()

    /**
     * r9 §A — a stub receiver answering the envelope around [data]'s members, counting requests. #1167 (R11): the document
     * names the workspace it was asked for, as the real target does, so the client's workspace check passes it.
     */
    private fun document(data: String): String {
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        started.createContext("/api/v1/promotion/inventory") { exchange ->
            requests.incrementAndGet()
            reply(exchange, 200, envelope(data, askedWorkspace(exchange)))
        }
        started.start()
        server = started
        return "http://127.0.0.1:${started.address.port}"
    }

    /**
     * The success envelope of an inventory whose older members are fixed and whose level-1 members are [data], for
     * [workspace] (#1167, R11: the press fixture's `acme` by default).
     */
    private fun envelope(
        data: String,
        workspace: String = "acme",
    ): String =
        """{"schema_version":1,"correlation_id":"c","data":{"deployment":"$BODY_SENTINEL","authoring_enabled":false,""" +
            """"workspace":"$workspace","datasources":[]$data}}"""

    /**
     * #1167 (R11) — the `workspace` query parameter a stub was asked for, URL-decoded as [answering] reads it and trimmed
     * as the real target trims it (`PromotionController.inventory`).
     */
    private fun askedWorkspace(exchange: com.sun.net.httpserver.HttpExchange): String =
        java.net.URLDecoder
            .decode(
                exchange.requestURI.rawQuery
                    .split('&')
                    .first { it.startsWith("workspace=") }
                    .removePrefix("workspace="),
                Charsets.UTF_8,
            ).trim()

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

    // ---- #888 §C: what the cached read says the target SENT, per response; the null envelope; one GET per miss ----

    @Test
    fun `888 case 1a - datasources written as an empty list is a sent member`() {
        val present = presentOf(document())
        present.sentMembers shouldContain "datasources"
    }

    @Test
    fun `888 case 1b - datasources removed is not a sent member, though the type decodes it as an empty list`() {
        val present = presentOf(document().apply { remove("datasources") })
        present.inventory.datasources shouldBe emptyList()
        present.sentMembers shouldNotContain "datasources"
    }

    @Test
    fun `888 case 1c - a valid envelope v1 answer sent its family lists and members`() {
        val present = presentOf(document(includeApi = false))
        present.sentReleaseLists shouldBe FIVE_FAMILIES
        present.sentMembers shouldContainAll setOf("envelope_version", "datasources", "families")
    }

    @Test
    fun `888 case 1d - a valid envelope v1 answer with api_endpoint sent all six family lists`() {
        val present = presentOf(document(includeApi = true))
        present.sentReleaseLists shouldBe FIVE_FAMILIES + "api_endpoint"
    }

    @Test
    fun `888 case 1e - an undeclared top-level member named families-dot-api_endpoint is refused by strict envelope v1 decode`() {
        val outcome =
            client(answering { _ -> envelope(document(includeApi = false).apply { putArray("families.api_endpoint") }) }, 0)
                .cachedInventory("analytics")
        val unreachable = outcome.shouldBeInstanceOf<PromotionTargetClient.CachedInventory.Unreachable>()
        unreachable.reason shouldBe "malformed_response"
    }

    @Test
    fun `888 case 2a - an answer served from the window carries the sets of the probe that filled it`() {
        var withDatasources = true
        val client = client(answering { _ -> envelope(document().apply { if (!withDatasources) remove("datasources") }) }, 60)

        val first = client.cachedInventory("analytics") as PromotionTargetClient.CachedInventory.Present
        withDatasources = false
        val second = client.cachedInventory("analytics") as PromotionTargetClient.CachedInventory.Present

        requests.get() shouldBe 1
        first.sentMembers shouldContain "datasources"
        second.sentMembers shouldBe first.sentMembers
    }

    @Test
    fun `888 case 2b - two workspaces answered differently each keep their own sets`() {
        val client =
            client(
                answering { workspace ->
                    envelope(document(workspace = workspace).apply { if (workspace == "finance") remove("datasources") })
                },
                60,
            )

        val analytics = client.cachedInventory("analytics") as PromotionTargetClient.CachedInventory.Present
        val finance = client.cachedInventory("finance") as PromotionTargetClient.CachedInventory.Present
        val analyticsAgain = client.cachedInventory("analytics") as PromotionTargetClient.CachedInventory.Present

        requests.get() shouldBe 2
        analytics.sentMembers shouldContain "datasources"
        finance.sentMembers shouldNotContain "datasources"
        analyticsAgain.sentMembers shouldBe analytics.sentMembers
    }

    @Test
    fun `888 case 3 - a 200 whose data is null is the malformed refusal, on the cached and the fresh read`() {
        val client = client(answering { _ -> """{"schema_version":1,"correlation_id":"c","data":null}""" }, 0)

        val cached = client.cachedInventory("analytics")
        cached.shouldBeInstanceOf<PromotionTargetClient.CachedInventory.Unreachable>()
        cached.reason shouldBe "malformed_response"
        cached.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
        val fresh = shouldThrow<ApiException> { client.inventory("analytics") }
        fresh.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
        fresh.details["reason"] shouldBe "malformed_response"
    }

    @Test
    fun `888 case 4 - datasources written null is refused by the decode - the cached read is Unreachable (measured on the base)`() {
        val client = client(answering { _ -> envelope(document().apply { putNull("datasources") }) }, 0)

        val cached = client.cachedInventory("analytics")
        cached.shouldBeInstanceOf<PromotionTargetClient.CachedInventory.Unreachable>()
        cached.reason shouldBe "malformed_response"
    }

    @Test
    fun `888 case 5 - a miss makes exactly one GET`() {
        val client = client(answering { _ -> envelope(document()) }, 60)

        client.cachedInventory("analytics").shouldBeInstanceOf<PromotionTargetClient.CachedInventory.Present>()

        requests.get() shouldBe 1
    }

    private fun presentOf(document: ObjectNode): PromotionTargetClient.CachedInventory.Present {
        val outcome = client(answering { _ -> envelope(document) }, 0).cachedInventory("analytics")
        return outcome.shouldBeInstanceOf<PromotionTargetClient.CachedInventory.Present>()
    }

    /** A VALID envelope v1 inventory of [workspace], the product's type serialized by the product's mapper; every list empty. */
    private fun document(
        includeApi: Boolean = true,
        workspace: String = "analytics",
    ): ObjectNode =
        MAPPER.valueToTree(
            PromotionWire.Inventory(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                deployment = "uat",
                authoringEnabled = false,
                workspace = workspace,
                families =
                    linkedMapOf<String, PromotionWire.FamilyInventory>(
                        "template" to PromotionWire.FamilyInventory(),
                        "parameter_set" to PromotionWire.FamilyInventory(),
                        "pipeline" to PromotionWire.FamilyInventory(),
                        "visualization" to PromotionWire.FamilyInventory(),
                        "dashboard" to PromotionWire.FamilyInventory(),
                    ).apply {
                        if (includeApi) put("api_endpoint", PromotionWire.FamilyInventory())
                    },
            ),
        )

    private fun envelope(data: ObjectNode): String =
        MAPPER.writeValueAsString(
            MAPPER
                .createObjectNode()
                .put("schema_version", 1)
                .put("correlation_id", "c")
                .set<ObjectNode>("data", data),
        )

    /** A stub receiver answering [respond] for the asked workspace, counting requests. */
    private fun answering(respond: (String) -> String): String {
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        started.createContext("/api/v1/promotion/inventory") { exchange ->
            requests.incrementAndGet()
            val workspace =
                exchange.requestURI.rawQuery
                    .split('&')
                    .first { it.startsWith("workspace=") }
                    .removePrefix("workspace=")
            val bytes = respond(java.net.URLDecoder.decode(workspace, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        started.start()
        server = started
        return "http://127.0.0.1:${started.address.port}"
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
        ).also { clients += it }

    /** A stub receiver answering §18.1's envelope for any workspace — the one asked (#1167, R11) — counting requests. */
    private fun serving(): String {
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        started.createContext("/api/v1/promotion/inventory") { exchange ->
            requests.incrementAndGet()
            val body =
                """{"schema_version":1,"correlation_id":"c","data":{"envelope_version":1,"deployment":"uat","authoring_enabled":false,""" +
                    """"workspace":"${askedWorkspace(exchange)}","datasources":[],"families":$SIX_EMPTY}}"""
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
        /** #792 — how the stub answers the lake question. */
        const val LAKE_ABSENT = "absent"
        const val LAKE_FAILS = "fails"

        /** #792 — the pipeline's one index row: node `read` on `lake_main` reads `lk.events`. */
        val LAKE_ROW =
            co.datapipelines.application.lake.LakeTableReference(
                ordinal = 0,
                nodeId = "read",
                selector = null,
                templateId = "t/read.sql",
                templateVersion = 1,
                datasourceName = "lake_main",
                writtenCatalog = null,
                writtenSchema = "lk",
                writtenTable = "events",
                resolved = null,
                timeTravel = false,
                statementIndex = 0,
            )

        val MAPPER =
            co.datapipelines.pipeline.PipelineJson
                .objectMapper()

        /** r9 §A — a value only the body carries: a message that echoed the body would contain it. */
        const val BODY_SENTINEL = "uat-body-sentinel-r9"
        const val ENV_1 = ""","envelope_version":1"""
        const val FAM = """{"transfer_classification":"portable","format_versions":[1],"capabilities":{},"stored_releases":[]}"""
        const val SIX_EMPTY =
            """{"template":$FAM,"parameter_set":$FAM,"pipeline":$FAM,"visualization":$FAM,"dashboard":$FAM,"api_endpoint":$FAM}"""

        /** r9 §A — incomplete envelope v1 answers: missing or null `families`, or null family object / stored_releases. */
        val INCOMPLETE: List<Pair<String, String>> =
            listOf(
                "envelope 1, no families" to ENV_1,
                "envelope 1, families null" to "$ENV_1,\"families\":null",
                "envelope 1, families not an object" to "$ENV_1,\"families\":[]",
                "envelope 1, pipeline entry null" to "$ENV_1,\"families\":{\"pipeline\":null}",
                "envelope 1, pipeline stored_releases null" to
                    (
                        "$ENV_1,\"families\":{\"pipeline\":{\"transfer_classification\":\"portable\"," +
                            "\"format_versions\":[1],\"stored_releases\":null}}"
                    ),
            )

        val FIVE_FAMILIES = setOf("template", "parameter_set", "pipeline", "visualization", "dashboard")

        /** Past the default 45 s budget on every read once armed: the budget is spent before the first step. */
        const val BUDGET_JUMP_SECONDS = 60L
    }
}
