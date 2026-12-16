package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.restassured.response.Response
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * #1288 (R02a) — published reads served from one immutable stored result, through the real serving and paging routes,
 * real PostgreSQL and real Redis, with [SyntheticReusePolicy] as the server's sharing decision. What the application
 * does as shipped, without it, is [DefaultResultReferencesContractTest].
 */
@SpringBootTest(classes = [DatapipelinesApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(SyntheticReusePolicy::class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("TooManyFunctions") // one test per named case of the brief, over one seeded application
class ResultReferencesContractTest {
    @LocalServerPort
    private var port: Int = 0

    private var seeded: ResultReferenceScenario? = null
    private val scenario get() = requireNotNull(seeded)
    private val alice get() = scenario.callers.getValue("r02-alice")
    private val bob get() = scenario.callers.getValue("r02-bob")

    @BeforeEach
    fun seed() {
        val ready = seeded ?: seedOnce().also { seeded = it }
        SyntheticReusePolicy.reset()
        SyntheticReusePolicy.subjects[ready.callers.getValue("r02-alice").id] = SyntheticReusePolicy.Subject()
        SyntheticReusePolicy.subjects[ready.callers.getValue("r02-bob").id] = SyntheticReusePolicy.Subject(principal = "principal-2")
        SyntheticReusePolicy.operators = setOf(ready.adminId)
        ready.redisKeys("dp:cache:*").forEach { ready.redis("DEL", it) }
        ready.onCustomer("UPDATE orders SET tag = 'first'")
    }

    @Test
    fun `two equal eligible invocations read the source once and are two executions of one result`() {
        val before = scenario.computations(ORDERS)
        val a = scenario.served(alice, "orders?n=240", pageRows = 50)
        scenario.onCustomer("UPDATE orders SET tag = 'second'")
        val b = scenario.served(alice, "orders?n=240", pageRows = 20)

        withClue("computations") { scenario.computations(ORDERS) - before shouldBe 1 }
        b.path("rows").size() shouldBe 20
        b.path("rows")[0][1].asText() shouldBe "first"
        val (first, second) = id(a) to id(b)
        second shouldNotBe first
        b.path("result_url").asText() shouldNotBe a.path("result_url").asText()
        b.path("expires_at").asText() shouldBe a.path("expires_at").asText()
        scenario.locator(second) shouldBe scenario.locator(first)
        withClue("one expiry for both bindings") {
            scenario.rows(
                "SELECT DISTINCT expires_at FROM execution_result_references WHERE execution_id IN ('$first', '$second')",
            ) shouldHaveSize
                1
        }
        scenario.locator(first) shouldStartWith "dp:cache:{"

        pageOf(alice, "orders", first, "?offset=50&limit=50").let { page ->
            page.path("rows").map { it[0].asInt() } shouldBe (51..100).toList()
            page.path("total_rows").asInt() shouldBe 240
            page.path("has_more").asBoolean() shouldBe true
        }
        pageOf(alice, "orders", second, "?offset=200&limit=50").let { page ->
            page.path("rows").map { it[0].asInt() } shouldBe (201..240).toList()
            page.path("has_more").asBoolean() shouldBe false
            page.path("expires_at").asText() shouldBe a.path("expires_at").asText()
        }
        scenario.redisKeys("dp:result:$first*") shouldHaveSize 0
        scenario.redisKeys("dp:result:$second*") shouldHaveSize 0
    }

    @Test
    fun `a served hit is an ordinary execution everywhere and says nothing about the run that computed it`() {
        val producer = id(scenario.served(alice, "orders?n=240"))
        val hit = scenario.served(alice, "orders?n=240")
        val id = id(hit)

        scenario.events(id) shouldContainExactly listOf("execution_started", "pipeline_completed", "data_ready")
        val run = scenario.get(alice, "orders/executions/$id")
        run.statusCode shouldBe 200
        run.jsonPath().getString("data.status") shouldBe "SUCCESS"
        run.jsonPath().getInt("data.result_row_count") shouldBe 240
        run.header("Cache-Control") shouldContain "no-store"
        val csv = scenario.download(alice, "orders/executions/$id/result?format=csv")
        csv.statusCode() shouldBe 200
        csv.body().trim().lines() shouldHaveSize 241

        val screens =
            listOf(
                "/api/v1/executions/$id",
                "/api/v1/executions/$id/events?format=json",
                "/executions/$id",
                "/partials/executions/$id/result",
                "/api/v1/executions/$id/result?limit=5",
            ).map { route -> scenario.screen(route).also { withClue(route) { it.statusCode shouldBe 200 } }.asString() }
        val exposed = screens + hit.toString() + run.asString() + scenario.redis("GET", "${scenario.locator(id)}:meta")
        exposed.forEach {
            it shouldNotContain producer
            it shouldNotContain "dp:cache"
        }
    }

    @Test
    fun `a soft rotation gives the next caller a new fill and the first one its own pages while it may read`() {
        val a = scenario.served(alice, "orders?n=240", pageRows = 50)
        scenario.onCustomer("UPDATE orders SET tag = 'second'")
        SyntheticReusePolicy.generation = 2
        val c = scenario.served(alice, "orders?n=240", pageRows = 50)

        c.path("rows")[0][1].asText() shouldBe "second"
        scenario.locator(id(c)) shouldNotBe scenario.locator(id(a))
        pageOf(alice, "orders", id(a), "?offset=100&limit=50").path("rows").let { rows ->
            rows.map { it[0].asInt() } shouldBe (101..150).toList()
            rows.map { it[1].asText() }.toSet() shouldBe setOf("first")
        }

        SyntheticReusePolicy.revoked = setOf(alice.id)
        refused(scenario.get(alice, "orders/executions/${id(a)}/result?offset=150"), 404, "result.execution_not_found")
        refused(scenario.get(alice, "orders/executions/${id(c)}/result?format=csv"), 404, "result.execution_not_found")
        // The run that asks while access is withdrawn is refused too: a hit is no way around the decision.
        scenario.get(alice, "orders?n=240").statusCode shouldNotBe 200
    }

    @Test
    fun `a denial comes before the expiry, and only an allowed reader learns that a result expired`() {
        val run = id(scenario.served(alice, "orders?n=240"))
        scenario.execute("UPDATE execution_result_references SET expires_at = NOW() - INTERVAL '1 second' WHERE execution_id = '$run'")

        refused(scenario.get(alice, "orders/executions/$run/result"), 410, "result.expired")
        SyntheticReusePolicy.revoked = setOf(alice.id)
        refused(scenario.get(alice, "orders/executions/$run/result"), 404, "result.execution_not_found")
        refused(scenario.get(bob, "orders/executions/$run/result"), 404, "result.execution_not_found")
    }

    @Test
    fun `each fact of the decision separates results, and transport does not`() {
        val changes =
            listOf<Pair<String, () -> Unit>>(
                "principal" to { subject { it.copy(principal = "other") } },
                "actual actor" to { subject { it.copy(actor = "other") } },
                "tenant" to { subject { it.copy(tenant = "other") } },
                "role" to { subject { it.copy(role = "other") } },
                "context revision" to { subject { it.copy(contextRevision = "2") } },
                "policy version" to { SyntheticReusePolicy.policyVersion = 2 },
                "data generation" to { SyntheticReusePolicy.generation = 2 },
            )
        val locators = mutableSetOf(scenario.locator(id(scenario.served(alice, "orders?n=240"))))
        changes.forEach { (fact, change) ->
            change()
            withClue(fact) { locators.add(scenario.locator(id(scenario.served(alice, "orders?n=240")))) shouldBe true }
        }
        withClue("parameter") { locators.add(scenario.locator(id(scenario.served(alice, "orders?n=239")))) shouldBe true }
        withClue("another caller") { locators.add(scenario.locator(id(scenario.served(bob, "orders?n=240")))) shouldBe true }

        val last = scenario.locator(id(scenario.served(alice, "orders?n=240")))
        scenario.locator(id(scenario.served(alice, "orders?n=240", pageRows = 7))) shouldBe last
    }

    @Test
    fun `a child's revision separates two results of one operation`() {
        val first = scenario.served(alice, "parent-one?n=3")
        val second = scenario.served(alice, "parent-two?n=3")

        first.path("rows") shouldBe second.path("rows")
        scenario.locator(id(second)) shouldNotBe scenario.locator(id(first))
        scenario.locator(id(scenario.served(alice, "parent-one?n=3"))) shouldBe scenario.locator(id(first))
    }

    @Test
    fun `an empty result is shared and one over the cap never is`() {
        val empty = scenario.served(alice, "orders?n=0")
        empty.path("rows").size() shouldBe 0
        scenario.locator(id(scenario.served(alice, "orders?n=0"))) shouldBe scenario.locator(id(empty))

        repeat(2) { refused(scenario.get(alice, "wide?n=3000"), 500, "result.too_large") }
        scenario.redisKeys("dp:cache:*").none { scenario.redis("TYPE", it) == "list" } shouldBe true
        withClue("each of the two ran its own source read") { scenario.computations(WIDE) shouldBe 2 }
    }

    @Test
    fun `a damaged live result is unavailable to its readers and is computed again for the next caller`() {
        val run = id(scenario.served(alice, "orders?n=240"))
        val damaged = scenario.locator(run)
        scenario.redis("LPOP", "$damaged:rows")

        refused(scenario.get(alice, "orders/executions/$run/result?offset=200&limit=50"), 503, "result.storage_unavailable")
        refused(scenario.get(alice, "orders/executions/$run/result?format=csv"), 503, "result.storage_unavailable")
        scenario.screen("/partials/executions/$run/result").asString() shouldNotContain "dp:cache"

        val next = scenario.served(alice, "orders?n=240", pageRows = 50)
        next.path("total_rows").asInt() shouldBe 240
        scenario.locator(id(next)) shouldNotBe damaged
        // The first run stays bound to the content it announced: the newer fill is never read in its place.
        refused(scenario.get(alice, "orders/executions/$run/result?offset=200&limit=50"), 503, "result.storage_unavailable")
    }

    @Test
    fun `a download that loses its access on the way breaks and never ends as a short file`() {
        val run = id(scenario.served(alice, "orders?n=240"))
        val csv = "orders/executions/$run/result?format=csv"
        scenario
            .download(alice, csv)
            .body()
            .trim()
            .lines() shouldHaveSize 241
        // The route's own check, the first chunk and the last row were allowed; the second chunk is not.
        SyntheticReusePolicy.revokeAfter = SyntheticReusePolicy.decisions.get() + 3

        shouldThrow<IOException> { scenario.download(alice, csv) }
    }

    @Test
    fun `a slow producer answers 202, runs to completion and is then shared`() {
        val accepted = scenario.get(alice, "slow?n=5")
        withClue(accepted.asString().take(300)) { accepted.statusCode shouldBe 202 }
        val run = accepted.jsonPath().getString("execution_id")
        scenario.scalar("SELECT result_reference_required FROM pipeline_executions WHERE execution_id = '$run'") shouldBe "t"

        scenario.awaitStatus(run, "SUCCESS")
        pageOf(alice, "slow", run, "").path("total_rows").asInt() shouldBe 5
        val next = scenario.served(alice, "slow?n=5")
        scenario.locator(id(next)) shouldBe scenario.locator(run)
    }

    @Test
    fun `cancelling one run leaves the result another one is reading`() {
        val done = id(scenario.served(alice, "slow-orders?n=0"))
        val running = scenario.get(alice, "slow-orders?n=4").jsonPath().getString("execution_id")
        val cancelled = scenario.cancel(running)
        withClue(cancelled.asString().take(300)) { (cancelled.statusCode in listOf(200, 202, 204)) shouldBe true }
        scenario.awaitStatus(running, "ABORTED")

        scenario.cancel(done)
        pageOf(alice, "slow-orders", done, "").path("total_rows").asInt() shouldBe 0
        refused(scenario.get(alice, "slow-orders/executions/$running/result"), 410, "result.execution_failed")
        scenario.redisKeys("dp:cache:*").count { it.endsWith(":current") } shouldBe 1
    }

    @Test
    fun `a run is read only under the path that started it`() {
        val run = id(scenario.served(alice, "orders?n=240"))

        listOf("executions/$run", "executions/$run/result").forEach { read ->
            scenario.get(alice, "orders/$read").statusCode shouldBe 200
            refused(scenario.get(alice, "parent-one/$read"), 404, "result.execution_not_found")
        }
    }

    @Test
    fun `a run from before references is read by its own id, and a missing new binding is not`() {
        // Without a grant the run keeps its own content, under the same two keys the previous binary wrote.
        SyntheticReusePolicy.subjects.remove(alice.id)
        val run = id(scenario.served(alice, "orders?n=240"))
        scenario.locator(run) shouldBe "dp:result:$run"
        scenario.execute("DELETE FROM execution_result_references WHERE execution_id = '$run'")

        refused(scenario.get(alice, "orders/executions/$run/result"), 410, "result.expired")
        refused(scenario.get(alice, "parent-one/executions/$run/result"), 404, "result.execution_not_found")
        refused(scenario.get(alice, "parent-one/executions/$run"), 404, "result.execution_not_found")
        scenario.execute(
            "UPDATE pipeline_executions SET result_reference_required = FALSE, result_access_json = NULL WHERE execution_id = '$run'",
        )
        pageOf(alice, "orders", run, "?offset=200&limit=50").path("rows").size() shouldBe 40
    }

    @Test
    fun `pending, failed, completed and reference-pruned runs enforce exact origin before probing storage`() {
        val accepted = scenario.get(alice, "slow-item/1")
        withClue(accepted.asString().take(300)) { accepted.statusCode shouldBe 202 }
        val pendingId = accepted.jsonPath().getString("execution_id")

        // While RUNNING: originating concrete path succeeds (200 RUNNING / 409 incomplete); other literal/param paths return 404.
        val pendingStatus = scenario.get(alice, "slow-item/1/executions/$pendingId")
        pendingStatus.statusCode shouldBe 200
        pendingStatus.jsonPath().getString("data.status") shouldBe "RUNNING"
        refused(scenario.get(alice, "slow-item/1/executions/$pendingId/result"), 409, "result.execution_incomplete")
        listOf("orders", "slow-item/2").forEach { other ->
            refused(scenario.get(alice, "$other/executions/$pendingId"), 404, "result.execution_not_found")
            refused(scenario.get(alice, "$other/executions/$pendingId/result"), 404, "result.execution_not_found")
        }

        // After SUCCESS: originating concrete path returns rows; other paths stay 404 even when Redis bytes are damaged.
        scenario.awaitStatus(pendingId, "SUCCESS")
        pageOf(alice, "slow-item/1", pendingId, "").path("rows").size() shouldBe 1
        val locator = scenario.locator(pendingId)
        scenario.redis("DEL", "$locator:rows")
        listOf("orders", "slow-item/2").forEach { other ->
            refused(scenario.get(alice, "$other/executions/$pendingId"), 404, "result.execution_not_found")
            refused(scenario.get(alice, "$other/executions/$pendingId/result"), 404, "result.execution_not_found")
        }

        // FAILED execution: originating path shows FAILED; other literal and parameter paths return opaque 404.
        scenario.get(alice, "slow-item/999").statusCode shouldNotBe 200
        val failedId =
            scenario.scalar(
                "SELECT execution_id::text FROM pipeline_executions " +
                    "WHERE executed_by = '${alice.id}' AND status = 'FAILED' ORDER BY started_at DESC LIMIT 1",
            )
        scenario.get(alice, "slow-item/999/executions/$failedId").let {
            it.statusCode shouldBe 200
            it.jsonPath().getString("data.status") shouldBe "FAILED"
        }
        listOf("orders", "slow-item/2").forEach { other ->
            refused(scenario.get(alice, "$other/executions/$failedId"), 404, "result.execution_not_found")
            refused(scenario.get(alice, "$other/executions/$failedId/result"), 404, "result.execution_not_found")
        }

        // Overlapping route (/r02/v1/overlap/{collection}/2) matching the same concrete path after retiring /r02/v1/overlap/item/{id}.
        val originEp = scenario.publishRoute(SLOW_ITEM, "overlap/item/{id}", timeoutSeconds = 30)
        val overlapRun = id(scenario.served(alice, "overlap/item/2"))
        val overlapLoc = scenario.locator(overlapRun)
        scenario.retireEndpoint(originEp)
        val wildEp = scenario.publishRoute(OVERLAP_WILD, "overlap/{collection}/2", timeoutSeconds = 30)
        try {
            scenario.redis("DEL", "$overlapLoc:rows")
            refused(scenario.get(alice, "overlap/item/2/executions/$overlapRun"), 404, "result.execution_not_found")
            refused(scenario.get(alice, "overlap/item/2/executions/$overlapRun/result"), 404, "result.execution_not_found")
            scenario.execute("DELETE FROM execution_result_references WHERE execution_id = '$overlapRun'")
            refused(scenario.get(alice, "overlap/item/2/executions/$overlapRun/result"), 404, "result.execution_not_found")
        } finally {
            scenario.retireEndpoint(wildEp)
        }
    }

    @Test
    fun `lookup fallback enforces live policy revocation across published, REST, UI and MCP surfaces`() {
        SyntheticReusePolicy.failLookup = true
        // 1. Revoked while in flight during lookup fallback -> refused before binding.
        var inflight: CompletableFuture<Response>? = null
        var inFlightId = ""
        scenario.withCustomerAdvisoryLock(881289L) {
            inflight = CompletableFuture.supplyAsync { scenario.get(alice, "locked-fallback?n=5") }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (inFlightId.isEmpty() && System.nanoTime() < deadline) {
                inFlightId =
                    scenario.scalar(
                        "SELECT execution_id::text FROM pipeline_executions " +
                            "WHERE executed_by = '${alice.id}' AND status = 'RUNNING' ORDER BY started_at DESC LIMIT 1",
                    )
                if (inFlightId.isEmpty()) Thread.sleep(50)
            }
            SyntheticReusePolicy.revoked = setOf(alice.id)
        }
        requireNotNull(inflight).get(20, TimeUnit.SECONDS).statusCode shouldNotBe 200
        scenario.awaitStatus(inFlightId, "FAILED")
        scenario.scalar("SELECT COUNT(*) FROM execution_result_references WHERE execution_id = '$inFlightId'") shouldBe "0"

        // 2. Allowed during lookup fallback -> binds ExecutionSpecific with policyGranted = true; revoking hides it everywhere.
        SyntheticReusePolicy.revoked = emptySet()
        val fallbackRun = id(scenario.served(alice, "orders?n=10"))
        scenario.locator(fallbackRun) shouldBe "dp:result:$fallbackRun"

        SyntheticReusePolicy.revoked = setOf(alice.id)
        refused(scenario.get(alice, "orders/executions/$fallbackRun"), 404, "result.execution_not_found")
        refused(scenario.get(alice, "orders/executions/$fallbackRun/result"), 404, "result.execution_not_found")
        refused(scenario.screen("/api/v1/executions/$fallbackRun"), 404, "result.execution_not_found")
        scenario.screen("/api/v1/executions").asString() shouldNotContain fallbackRun
        scenario.screen("/executions").asString() shouldNotContain fallbackRun
        scenario.screen("/executions/$fallbackRun").statusCode shouldBe 404

        val mcpList = scenario.mcpRaw("tools/call", mapOf("name" to "executions_list", "arguments" to mapOf("limit" to 50)))
        mcpList.toString() shouldNotContain fallbackRun
        val mcpGet =
            scenario.mcpRaw("tools/call", mapOf("name" to "executions_get", "arguments" to mapOf("execution_id" to fallbackRun)))
        mcpGet.path("result").path("isError").asBoolean() shouldBe true
        val mcpResList = scenario.mcpRaw("resources/list", emptyMap())
        mcpResList.toString() shouldNotContain fallbackRun
        val mcpResRead = scenario.mcpRaw("resources/read", mapOf("uri" to "datapipelines://executions/$fallbackRun"))
        mcpResRead.has("error") shouldBe true
        val mcpEvtRead = scenario.mcpRaw("resources/read", mapOf("uri" to "datapipelines://executions/$fallbackRun/events"))
        mcpEvtRead.has("error") shouldBe true
    }

    @Test
    fun `an authorized control and an API version switch retain and page their original bound snapshot`() {
        val epId = scenario.publishRoute(ORDERS, "versioned-orders")
        try {
            val v1Run = id(scenario.served(alice, "versioned-orders?n=240", pageRows = 50))
            scenario.onCustomer("UPDATE orders SET tag = 'after-switch'")
            scenario.releaseEndpointVersion2(epId, ORDERS_V2)

            val v2Run = id(scenario.served(alice, "versioned-orders?n=240", pageRows = 50))
            v2Run shouldNotBe v1Run
            // Original bound snapshot retains 'first' rows without retargeting across the v1 -> v2 API switch.
            pageOf(alice, "versioned-orders", v1Run, "?offset=100&limit=50").path("rows").let { rows ->
                rows.size() shouldBe 50
                rows.map { it[1].asText() }.toSet() shouldBe setOf("first")
            }
            pageOf(alice, "versioned-orders", v2Run, "?offset=0&limit=50").path("rows")[0][1].asText() shouldBe "after-switch"
        } finally {
            scenario.discardEndpointVersion(epId, 2)
            scenario.discardEndpointVersion(epId, 1)
        }
    }

    @Test
    fun `missing tail row fails first page, corrupt row 150 fails page 2 and csv, and mid-stream corruption aborts csv`() {
        val tailRun = id(scenario.served(alice, "orders?n=240"))
        val tailLoc = scenario.locator(tailRun)
        scenario.redis("RPOP", "$tailLoc:rows")
        refused(scenario.get(alice, "orders/executions/$tailRun/result?offset=0&limit=50"), 503, "result.storage_unavailable")
        scenario.redisKeys("dp:cache:*").forEach { scenario.redis("DEL", it) }

        val badPayloads =
            listOf(
                "{bad",
                "[1]",
                """["not-an-int","first"]""",
            )
        badPayloads.forEach { bad ->
            scenario.redisKeys("dp:cache:*").forEach { scenario.redis("DEL", it) }
            val run = id(scenario.served(alice, "orders?n=240"))
            val loc = scenario.locator(run)
            scenario.redis("LSET", "$loc:rows", "150", bad)
            refused(scenario.get(alice, "orders/executions/$run/result?offset=100&limit=100"), 503, "result.storage_unavailable")
            refused(scenario.get(alice, "orders/executions/$run/result?format=csv"), 503, "result.storage_unavailable")
        }

        // JSON null in a column whose source metadata reported nullable=false is legal (type-system §3.5 rule 6).
        scenario.redisKeys("dp:cache:*").forEach { scenario.redis("DEL", it) }
        val nullRun = id(scenario.served(alice, "orders?n=240"))
        val nullLoc = scenario.locator(nullRun)
        scenario.redis("LSET", "$nullLoc:rows", "150", """[null,"first"]""")
        val nullPage = scenario.get(alice, "orders/executions/$nullRun/result?offset=100&limit=100")
        nullPage.statusCode shouldBe 200
        val nullRow =
            scenario.mapper
                .readTree(nullPage.asString())
                .path("data")
                .path("rows")[50]
        nullRow[0].isNull shouldBe true
        nullRow[1].asText() shouldBe "first"
        val nullCsv = scenario.get(alice, "orders/executions/$nullRun/result?format=csv")
        nullCsv.statusCode shouldBe 200
        nullCsv.asString().lines()[151] shouldBe ",first"

        // Mid-stream corruption after chunk 1 flushes aborts the HTTP CSV transfer.
        scenario.redisKeys("dp:cache:*").forEach { scenario.redis("DEL", it) }
        val midRun = id(scenario.served(alice, "orders?n=240"))
        val midLoc = scenario.locator(midRun)
        SyntheticReusePolicy.afterPageRead = { offset ->
            if (offset == 0L) scenario.redis("LSET", "$midLoc:rows", "150", "{mid-stream-bad")
        }
        shouldThrow<IOException> { scenario.download(alice, "orders/executions/$midRun/result?format=csv") }
    }

    @Test
    fun `impaired reusable header and upstream store failures under error-detail=full leak nothing on any surface`() {
        // Control: confirm datapipelines.executions.error-detail=full is active on a non-storage SQL failure.
        scenario.get(alice, "slow-item/999").statusCode shouldNotBe 200
        val controlId =
            scenario.scalar(
                "SELECT execution_id::text FROM pipeline_executions " +
                    "WHERE executed_by = '${alice.id}' AND status = 'FAILED' ORDER BY started_at DESC LIMIT 1",
            )
        val controlBody = scenario.screen("/api/v1/executions/$controlId").asString()
        controlBody shouldContain "\"exception\""

        // Case 1: impaired reusable header on hit.
        val producer = id(scenario.served(alice, "orders?n=5"))
        val loc = scenario.locator(producer)
        val digest = loc.substringAfter("{").substringBefore("}")
        val fillId = loc.substringAfter("}:")
        scenario.redis("SET", "$loc:meta", "{corrupt-header-payload")

        val impaired = scenario.get(alice, "orders?n=5")
        refused(impaired, 503, "result.storage_unavailable")
        val c1 =
            scenario.scalar(
                "SELECT execution_id::text FROM pipeline_executions " +
                    "WHERE executed_by = '${alice.id}' AND status = 'FAILED' ORDER BY started_at DESC LIMIT 1",
            )
        assertNonDisclosureAcrossSurfaces(c1, impaired.asString(), producer, digest, fillId)

        // Case 2: failed store call with diagnostic upstream cause.
        scenario.redisKeys("dp:cache:*").forEach { scenario.redis("DEL", it) }
        SyntheticReusePolicy.failStoreMessage = "ERR upstream-redis-diag host=10.0.0.9:6379 key=$loc"
        val failedStore = scenario.get(alice, "orders?n=5")
        SyntheticReusePolicy.failStoreMessage = null
        refused(failedStore, 503, "result.storage_unavailable")
        val c2 =
            scenario.scalar(
                "SELECT execution_id::text FROM pipeline_executions " +
                    "WHERE executed_by = '${alice.id}' AND status = 'FAILED' ORDER BY started_at DESC LIMIT 1",
            )
        assertNonDisclosureAcrossSurfaces(c2, failedStore.asString(), producer, digest, fillId)
    }

    private fun assertNonDisclosureAcrossSurfaces(
        consumerId: String,
        http503Body: String,
        producerId: String,
        digest: String,
        fillId: String,
    ) {
        val restListRaw = scenario.screen("/api/v1/executions").asString()
        val restListConsumerItem =
            scenario.mapper
                .readTree(restListRaw)
                .path("data")
                .path("items")
                .first { it["execution_id"].asText() == consumerId }
                .toString()
        val surfaces =
            listOf(
                "503" to http503Body,
                "published-status" to scenario.get(alice, "orders/executions/$consumerId").asString(),
                "rest-get" to scenario.screen("/api/v1/executions/$consumerId").asString(),
                "rest-list-item" to restListConsumerItem,
                "rest-sse" to scenario.screen("/api/v1/executions/$consumerId/events").asString(),
                "rest-events-json" to scenario.screen("/api/v1/executions/$consumerId/events?format=json").asString(),
                "mcp-get" to
                    scenario
                        .mcpRaw("tools/call", mapOf("name" to "executions_get", "arguments" to mapOf("execution_id" to consumerId)))
                        .toString(),
                "mcp-events" to
                    scenario.mcpRaw("resources/read", mapOf("uri" to "datapipelines://executions/$consumerId/events")).toString(),
                "ui-detail" to scenario.screen("/executions/$consumerId").asString(),
                "ui-result" to scenario.screen("/partials/executions/$consumerId/result").asString(),
            )
        val storageSecrets =
            listOf(
                "dp:cache",
                "dp:result",
                digest,
                fillId,
                "upstream-redis-diag",
                "10.0.0.9",
                "corrupt-header-payload",
            )
        val forbidden = storageSecrets + producerId
        withClue("rest-list-all") { storageSecrets.forEach { secret -> restListRaw shouldNotContain secret } }
        surfaces.forEach { (name, body) ->
            withClue(name) {
                forbidden.forEach { secret -> body shouldNotContain secret }
            }
        }
        http503Body shouldContain "result.storage_unavailable"
        scenario.screen("/api/v1/executions/$consumerId").asString().let {
            it shouldContain "result.storage_unavailable"
            it shouldContain consumerId
        }
    }

    private fun seedOnce(): ResultReferenceScenario =
        ResultReferenceScenario(port, "r02_shared", JWT_SECRET).also { ready ->
            ready.caller("r02-alice")
            ready.caller("r02-bob")
            ready.template("r02/wide.sql", "SELECT g AS id, repeat('x', 1024) AS filler FROM generate_series(1, :n) g")
            ready.template("r02/slow.sql", "SELECT o.id, o.tag FROM orders o, (SELECT pg_sleep(1.5)) s WHERE o.id <= :n ORDER BY o.id")
            ready.template("r02/pause.sql", "SELECT id, tag, pg_sleep(1.0)::text AS waited FROM orders WHERE id <= :n ORDER BY id")
            ready.template(
                "r02/slow_item.sql",
                "SELECT o.id, o.tag FROM orders o, " +
                    "(SELECT CASE WHEN :id = 999 THEN 1 / 0 ELSE 1 END AS ok, " +
                    "CASE WHEN :id = 1 THEN pg_sleep(1.5)::text ELSE '' END AS wait_s) g " +
                    "WHERE o.id <= :id AND g.ok = 1 ORDER BY o.id",
            )
            ready.template("r02/wild.sql", "SELECT id, tag FROM orders WHERE id <= 2 AND :collection <> '' ORDER BY id")
            ready.template(
                "r02/locked_fallback.sql",
                "SELECT o.id, o.tag FROM orders o, " +
                    "(SELECT pg_advisory_lock_shared(881289), pg_advisory_unlock_shared(881289)) l WHERE o.id <= :n ORDER BY o.id",
            )
            ready.publish(ORDERS, "orders", ready.query("r02/orders.sql"))
            ready.publish(ORDERS_V2, null, ready.query("r02/orders.sql"))
            ready.publish(WIDE, "wide", ready.query("r02/wide.sql"))
            ready.publish("r02shared/slow", "slow", ready.query("r02/slow.sql"), timeoutSeconds = 1)
            ready.publish("r02shared/pause", "slow-orders", ready.query("r02/pause.sql"), timeoutSeconds = 1)
            ready.publish(
                SLOW_ITEM,
                "slow-item/{id}",
                ready.query("r02/slow_item.sql"),
                parameters = mapOf("id" to mapOf("type" to "INTEGER", "required" to true)),
                timeoutSeconds = 1,
            )
            ready.publish(
                OVERLAP_WILD,
                null,
                ready.query("r02/wild.sql"),
                parameters = mapOf("collection" to mapOf("type" to "STRING", "required" to true)),
            )
            ready.publish("r02shared/locked_fallback", "locked-fallback", ready.query("r02/locked_fallback.sql"))
            listOf("one", "two").forEach { name ->
                ready.publish("r02shared/child_$name", null, ready.query("r02/orders.sql"))
                ready.publish("r02shared/parent_$name", "parent-$name", ready.child("r02shared/child_$name"))
            }
        }

    private fun subject(change: (SyntheticReusePolicy.Subject) -> SyntheticReusePolicy.Subject) {
        SyntheticReusePolicy.subjects.computeIfPresent(alice.id) { _, current -> change(current) }
    }

    private fun id(served: JsonNode): String = UUID.fromString(served.path("execution_id").asText()).toString()

    private fun pageOf(
        caller: ResultReferenceScenario.Caller,
        path: String,
        run: String,
        query: String,
    ): JsonNode = scenario.served(caller, "$path/executions/$run/result$query").path("data")

    private fun refused(
        answer: Response,
        status: Int,
        code: String,
    ) = withClue(answer.asString().take(300)) {
        answer.statusCode shouldBe status
        answer.jsonPath().getString("error.code") shouldBe code
        answer.asString() shouldNotContain "dp:cache"
    }

    companion object {
        private const val ORDERS = "r02shared/orders"
        private const val ORDERS_V2 = "r02shared/orders_v2"
        private const val WIDE = "r02shared/wide"
        private const val SLOW_ITEM = "r02shared/slow_item"
        private const val OVERLAP_WILD = "r02shared/overlap_wild"
        private val JWT_SECRET = E2eSession.newSecret()
        private val ENCRYPTION_KEY = E2eSession.newSecret()
        private val oidc by lazy { OidcDiscoveryStub() }

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("datapipelines.executions.error-detail") { "full" }
            registry.add("spring.datasource.url") { SharedE2e.postgres.jdbcUrl }
            registry.add("spring.datasource.username") { SharedE2e.postgres.username }
            registry.add("spring.datasource.password") { SharedE2e.postgres.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { SharedE2e.redisHost }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            registry.add("datapipelines.db.encryption-key") { ENCRYPTION_KEY }
            // One key makes every request of the suite; its per-minute budget is not the subject.
            registry.add("datapipelines.endpoints.key-request-budget.max-requests") { "1000" }
            registry.add("datapipelines.result.max-size-bytes") { "2097152" }
            // Three chunks for the 240 rows of a download.
            registry.add("datapipelines.result.page-size-rows") { "100" }
            registry.add("datapipelines.result.page-max-rows") { "100" }
            registry.add("datapipelines.auth.oidc.providers[0].name") { "google" }
            registry.add("datapipelines.auth.oidc.providers[0].client-id") { "test-google-client-id" }
            registry.add("datapipelines.auth.oidc.providers[0].client-secret") { "test-google-client-secret" }
            registry.add("datapipelines.auth.oidc.providers[0].issuer-uri") { oidc.issuer }
            registry.add("datapipelines.auth.oidc.providers[0].display-name") { "Test google" }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
        }
    }
}
