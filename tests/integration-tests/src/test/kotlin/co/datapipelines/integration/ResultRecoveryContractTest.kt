package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * #1289 (R02b) — one computation behind every equal request, and what is left of it when a server, a store, a backup
 * or somebody's access goes away. Two real applications on two ports over ONE PostgreSQL and ONE Redis that belong to
 * this suite, because it restores Redis from a real snapshot, stops a server and breaks single statements of the
 * metadata database; [SyntheticReusePolicy] is both servers' sharing decision. The interleavings a browser or an HTTP
 * client cannot force are in the executor module's `ResultFillCoordinationIntegrationTest` and
 * `ResultFillRecoveryIntegrationTest`.
 */
@ExtendWith(ResultRecoveryContractTest.OwnedStores::class)
@SpringBootTest(classes = [DatapipelinesApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(SyntheticReusePolicy::class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("TooManyFunctions", "LargeClass") // one test per named case of the brief, over one pair of servers
class ResultRecoveryContractTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var contextA: ApplicationContext

    private var seeded: ResultReferenceScenario? = null
    private val scenario get() = requireNotNull(seeded)
    private val alice get() = scenario.callers.getValue("r02b-alice")
    private val carol get() = scenario.callers.getValue("r02b-carol")

    @BeforeEach
    fun seed() {
        val ready = seeded ?: seedOnce().also { seeded = it }
        SyntheticReusePolicy.reset()
        // One principal behind two keys: their equal requests share, and each is authorized as itself.
        ready.callers.values.forEach { SyntheticReusePolicy.subjects[it.id] = SyntheticReusePolicy.Subject() }
        SyntheticReusePolicy.operators = setOf(ready.adminId)
        ready.dropCachedBytes()
        ready.onCustomer("UPDATE orders SET tag = 'first'")
    }

    @AfterEach
    fun mend() {
        if (seeded == null) return
        execute("DROP TRIGGER IF EXISTS r02b_break ON result_fill_attempts")
        execute("DROP TRIGGER IF EXISTS r02b_break ON execution_result_references")
    }

    @Test
    fun `two servers compute an equal request once and give each caller its own execution and pages`() {
        val computed = scenario.computations(HELD)
        val charged = scenario.redis("HLEN", budgetKey("fills")).toInt()
        val (a, b) =
            whileSourceHeld {
                val first = async { scenario.served(alice, "held?n=240", pageRows = 50, server = port) }
                awaitWaiting(1)
                val second = async { scenario.served(carol, "held?n=240", pageRows = 20, server = portB) }
                awaitWaiting(2)
                withClue("one slot for both") { scenario.redis("HLEN", budgetKey("fills")).toInt() shouldBe charged + 1 }
                first to second
            }.let { (first, second) -> first.answer() to second.answer() }

        a.path("rows").size() shouldBe 50
        b.path("rows").size() shouldBe 20
        val (first, second) = id(a) to id(b)
        first shouldNotBe second
        a.path("result_url").asText() shouldNotBe b.path("result_url").asText()
        a.path("expires_at").asText() shouldBe b.path("expires_at").asText()
        scenario.locator(first) shouldBe scenario.locator(second)
        attempts("held", 1) shouldContainExactly listOf("SUCCEEDED|0")
        withClue("only one of the two ran the statement") { scenario.computations(HELD) shouldBe computed + 1 }
        datasets() shouldHaveSize 1

        // Each through the OTHER server, to the last page of the same content.
        pageOf(alice, "held", first, "?offset=200&limit=50", portB).let { page ->
            page.path("rows").map { it[0].asInt() } shouldBe (201..240).toList()
            page.path("total_rows").asInt() shouldBe 240
            page.path("has_more").asBoolean() shouldBe false
            page.path("expires_at").asText() shouldBe a.path("expires_at").asText()
        }
        pageOf(carol, "held", second, "?offset=20&limit=20", port).path("rows").map { it[0].asInt() } shouldBe (21..40).toList()

        val later = scenario.served(alice, "held?n=240", server = portB)
        later.path("expires_at").asText() shouldBe a.path("expires_at").asText()
        (later.path("ttl_seconds").asInt() <= a.path("ttl_seconds").asInt()) shouldBe true
        attempts("held", 1) shouldHaveSize 1
    }

    @Test
    fun `an empty result is shared, and one that is about to end or lost a row is computed again`() {
        val empty = id(scenario.served(alice, "orders?n=0"))
        scenario.locator(id(scenario.served(carol, "orders?n=0", server = portB))) shouldBe scenario.locator(empty)

        val ending = id(scenario.served(alice, "orders?n=3"))
        execute("UPDATE result_fill_attempts SET expires_at = clock_timestamp() + INTERVAL '900 ms' WHERE fill_id = '${fill(ending)}'")
        scenario.locator(id(scenario.served(carol, "orders?n=3", server = portB))) shouldNotBe scenario.locator(ending)

        val short = id(scenario.served(alice, "orders?n=240"))
        scenario.redis("RPOP", "${scenario.locator(short)}:rows")
        listOf(port, portB).forEach { server ->
            refused(page(alice, "orders", short, "?limit=50", server), 503, "result.storage_unavailable", "content_unreadable")
        }
        val whole = scenario.served(carol, "orders?n=240", server = portB)
        whole.path("total_rows").asInt() shouldBe 240
        scenario.locator(id(whole)) shouldNotBe scenario.locator(short)
    }

    @Test
    fun `a caller that was told 202 follows its run to the end on either server`() {
        val (first, second) =
            whileSourceHeld {
                val accepted = scenario.get(alice, "held-short?n=5", server = port).also { it.statusCode shouldBe 202 }
                val joined = scenario.get(carol, "held-short?n=5", server = portB).also { it.statusCode shouldBe 202 }
                val runs = accepted.executionId() to joined.executionId()
                scenario
                    .get(alice, "held-short/executions/${runs.first}", server = portB)
                    .also { it.statusCode shouldBe 200 }
                    .jsonPath()
                    .getString("data.status") shouldBe "RUNNING"
                refused(page(alice, "held-short", runs.first, "", portB), 409, "result.execution_incomplete")
                runs
            }
        listOf(first, second).forEach { scenario.awaitStatus(it, "SUCCESS") }
        pageOf(alice, "held-short", first, "", portB).path("total_rows").asInt() shouldBe 5
        scenario.locator(first) shouldBe scenario.locator(second)
        attempts("held_short", 1) shouldContainExactly listOf("SUCCEEDED|0")
    }

    @Test
    fun `a failed computation fails everyone who waited once and the next request starts over`() {
        val failed = attemptsOf(BROKEN)
        val (a, b) = bothAsk("broken?n=7")
        a.statusCode shouldBe b.statusCode
        a.jsonPath().getString("error.code") shouldBe b.jsonPath().getString("error.code")
        attemptsOf(BROKEN) - failed shouldBe 1

        scenario.get(alice, "broken?n=7").statusCode shouldBe a.statusCode
        attemptsOf(BROKEN) - failed shouldBe 2
    }

    @Test
    fun `an oversize result is the same refusal for every waiter, before and after its 202`() {
        val (a, b) = bothAsk("wide?n=3000")
        listOf(a, b).forEach { refused(it, 500, "result.too_large") }
        datasets().shouldBeEmpty()

        val (first, second) =
            whileSourceHeld {
                scenario.get(alice, "wide-short?n=3000", server = port).also { it.statusCode shouldBe 202 }.executionId() to
                    scenario.get(carol, "wide-short?n=3000", server = portB).also { it.statusCode shouldBe 202 }.executionId()
            }
        listOf(first to alice, second to carol).forEach { (run, caller) ->
            scenario.awaitStatus(run, "FAILED")
            val status = scenario.get(caller, "wide-short/executions/$run", server = portB)
            status.statusCode shouldBe 200
            status.asString() shouldContain "result.too_large"
            refused(page(caller, "wide-short", run, "", port), 410, "result.execution_failed")
        }
    }

    @Test
    fun `a result that is visible but not recorded is served to nobody until the primary has it`() {
        breakOn("result_fill_attempts", "BEFORE UPDATE", "IF NEW.state = 'SUCCEEDED' THEN RAISE EXCEPTION 'r02b'; END IF;")
        val first = async { scenario.served(alice, "orders?n=11", server = port) }
        val second = async { scenario.served(carol, "orders?n=11", server = portB) }
        awaitWaiting(2)
        awaitTrue(
            "published",
        ) { datasets().any { scenario.redis("GET", it.removeSuffix(":rows") + ":meta").contains("\"published\":true") } }
        scenario.scalar("SELECT count(*) FROM result_fill_attempts WHERE state = 'PUBLISHING'") shouldBe "1"
        scenario.scalar("SELECT count(*) FROM pipeline_executions WHERE status = 'RUNNING'") shouldBe "2"
        (first.isDone || second.isDone) shouldBe false

        mend()
        val (a, b) = first.answer() to second.answer()
        scenario.locator(id(a)) shouldBe scenario.locator(id(b))
        datasets() shouldHaveSize 1
    }

    @Test
    fun `a binding that cannot be recorded fails that execution alone`() {
        breakOn("execution_result_references", "BEFORE INSERT", "IF NEW.caller_id = '${carol.id}' THEN RAISE EXCEPTION 'r02b'; END IF;")
        val (a, b) = bothAsk("held?n=12", held = true)

        a.statusCode shouldBe 200
        refused(b, 503, "result.storage_unavailable", "binding_unconfirmed")
        attempts("held", 1) shouldContainExactly listOf("SUCCEEDED|0")
        scenario.locator(id(scenario.mapper.readTree(a.asString()))).isNotEmpty() shouldBe true
    }

    @Test
    fun `an execution keeps the outcome it was assigned to when the data moves before it is bound`() {
        // Carol's binding waits in the database while a newer result takes over the slot.
        breakOn(
            "execution_result_references",
            "BEFORE INSERT",
            "IF NEW.caller_id = '${carol.id}' THEN PERFORM pg_advisory_xact_lock($BINDING_LOCK); END IF;",
        )
        val early = scenario.served(alice, "orders?n=13")
        lateinit var late: CompletableFuture<JsonNode>
        onMetadataLock(BINDING_LOCK) {
            late = async { scenario.served(carol, "orders?n=13", server = portB) }
            awaitTrue("the binding waits") {
                scenario.scalar("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted") != "0"
            }
            scenario.onCustomer("UPDATE orders SET tag = 'second'")
            SyntheticReusePolicy.generation = 2
            scenario.served(alice, "orders?n=13").path("rows")[0][1].asText() shouldBe "second"
        }
        val bound = late.answer()
        scenario.locator(id(bound)) shouldBe scenario.locator(id(early))
        bound.path("rows")[0][1].asText() shouldBe "first"
        pageOf(carol, "orders", id(bound), "", port).path("rows")[0][1].asText() shouldBe "first"
    }

    @Test
    fun `an execution whose server is gone is bound to its own result after the slot moved on`() {
        val run = id(scenario.served(carol, "orders?n=23", server = portB))
        val own = scenario.locator(run)
        invalidate()
        scenario.onCustomer("UPDATE orders SET tag = 'second'")
        val after = scenario.served(alice, "orders?n=23", server = port)
        after.path("rows")[0][1].asText() shouldBe "second"
        val replacement = scenario.locator(id(after))
        withClue("one slot, two fills") {
            replacement shouldNotBe own
            replacement.substringBefore('}') shouldBe own.substringBefore('}')
        }

        // What the primary holds of a server that vanished between the outcome and its binding.
        execute(
            "DELETE FROM execution_result_references WHERE execution_id = '$run'; " +
                "UPDATE pipeline_executions SET status = 'RUNNING', completed_at = NULL, duration_ms = NULL, " +
                "heartbeat_at = now() - INTERVAL '1 hour' WHERE execution_id = '$run'; " +
                "UPDATE result_waiters SET state = 'WAITING', heartbeat_at = now() - INTERVAL '1 hour' WHERE execution_id = '$run'",
        )
        bean(contextA, "staleExecutionSweeper").call("sweepOnce")

        scenario.awaitStatus(run, "SUCCESS")
        scenario.locator(run) shouldBe own
        listOf(port, portB).forEach { pageOf(carol, "orders", run, "", it).path("rows")[0][1].asText() shouldBe "first" }
    }

    @Test
    fun `cancelling the run that started the computation leaves the other server's caller its result`() {
        val (starter, waiting) =
            whileSourceHeld {
                val first = async { scenario.get(alice, "held?n=14", server = port) }
                awaitWaiting(1)
                val started = scenario.scalar("SELECT execution_id::text FROM result_waiters WHERE state = 'WAITING'")
                val second = async { scenario.served(carol, "held?n=14", server = portB) }
                awaitWaiting(2)
                (scenario.cancel(started, portB).statusCode in listOf(200, 202, 204)) shouldBe true
                scenario.awaitStatus(started, "ABORTED")
                first.answer().statusCode shouldNotBe 200
                started to second
            }
        waiting.answer().path("total_rows").asInt() shouldBe 14
        attempts("held", 1) shouldContainExactly listOf("SUCCEEDED|0")
        refused(page(alice, "held", starter, "", port), 410, "result.execution_failed")
    }

    @Test
    fun `a computation whose server is lost is done once more by the server that still waits`() {
        val retried = "SELECT count(*) FROM result_fill_attempts WHERE retry_count = 1"
        val before = scenario.scalar(retried).toInt()
        val (first, second) =
            whileSourceHeld {
                val first = async { scenario.get(alice, "held?n=15", server = port) }
                awaitWaiting(1)
                val second = async { scenario.served(carol, "held?n=15", server = portB) }
                awaitWaiting(2)
                // What the primary sees of a server that vanished: an owner that never confirms its lease again.
                execute(
                    "UPDATE result_fill_attempts SET owner_id = gen_random_uuid(), lease_until = clock_timestamp() - INTERVAL '1 s' " +
                        "WHERE state = 'PRODUCING'",
                )
                awaitTrue("continued") { scenario.scalar(retried).toInt() == before + 1 }
                first to second
            }
        second.answer().path("total_rows").asInt() shouldBe 15
        first.answer().statusCode shouldBe 200
        attempts("held", 1) shouldContainExactlyInAnyOrder listOf("SUPERSEDED|0", "SUCCEEDED|1")
        datasets() shouldHaveSize 1
    }

    @Test
    fun `data that moves once is computed again and data that never rests is refused`() {
        val moved =
            whileSourceHeld {
                val run = async { scenario.served(alice, "held?n=16") }
                awaitWaiting(1)
                SyntheticReusePolicy.generation = 2
                run
            }.answer()
        moved.path("total_rows").asInt() shouldBe 16

        SyntheticReusePolicy.restless = true
        refused(scenario.get(alice, "orders?n=16", server = portB), 503, "result.storage_unavailable", "generation_churn")
    }

    @Test
    fun `a store that does not answer refuses a page and a new request, and serves both when it does`() {
        val run = id(scenario.served(alice, "orders?n=17"))
        SyntheticReusePolicy.failLookup = true
        refused(page(alice, "orders", run, "", portB), 503, "result.storage_unavailable", "authority_unavailable")
        SyntheticReusePolicy.failLookup = false

        SyntheticReusePolicy.failStoreMessage = "ERR r02b host=10.0.0.9"
        refused(scenario.get(carol, "orders?n=17", server = portB), 503, "result.storage_unavailable", "storage_unavailable")
        SyntheticReusePolicy.failStoreMessage = null
        pageOf(alice, "orders", run, "", portB).path("total_rows").asInt() shouldBe 17
        scenario.locator(id(scenario.served(carol, "orders?n=17", server = portB))) shouldBe scenario.locator(run)
    }

    @Test
    fun `a soft change leaves the old pages to who may still read them`() {
        val run = id(scenario.served(alice, "orders?n=240", pageRows = 50))
        val other = id(scenario.served(carol, "orders?n=240", server = portB))
        scenario.onCustomer("UPDATE orders SET tag = 'second'")
        SyntheticReusePolicy.generation = 2
        scenario.served(alice, "orders?n=240", server = portB).path("rows")[0][1].asText() shouldBe "second"

        val old = pageOf(alice, "orders", run, "?offset=200&limit=50", portB)
        old.path("rows").map { it[1].asText() }.toSet() shouldBe setOf("first")
        SyntheticReusePolicy.revoked = setOf(alice.id)
        refused(page(alice, "orders", run, "?offset=200&limit=50", portB), 404, "result.execution_not_found")
        pageOf(carol, "orders", other, "?offset=200&limit=50", port).path("rows").size() shouldBe 40
    }

    @Test
    fun `a caller that loses its key binding while it waits gets nothing and the other one its result`() {
        val dave = scenario.caller("r02b-dave")
        SyntheticReusePolicy.subjects[dave.id] = SyntheticReusePolicy.Subject()
        val (lost, kept) =
            whileSourceHeld {
                val lost = async { scenario.get(dave, "held?n=18", server = port) }
                awaitWaiting(1)
                val kept = async { scenario.served(carol, "held?n=18", server = portB) }
                awaitWaiting(2)
                execute("DELETE FROM endpoint_key_bindings WHERE api_key_id = '${dave.keyId}'")
                lost to kept
            }
        kept.answer().path("total_rows").asInt() shouldBe 18
        refused(lost.answer(), 403, "endpoint.key_not_bound")
        val run = scenario.scalar("SELECT execution_id::text FROM pipeline_executions WHERE executed_by = '${dave.id}'")
        scenario.scalar("SELECT count(*) FROM execution_result_references WHERE execution_id = '$run'") shouldBe "0"
        listOf(port, portB).forEach { server ->
            (page(dave, "held", run, "", server).statusCode in listOf(403, 404)) shouldBe true
        }
    }

    @Test
    fun `a deactivated workspace and a removed member read nothing that was shared with them`() {
        val run = id(scenario.served(alice, "orders?n=19"))
        val member = scenario.member("r02b-member", JWT_SECRET)
        scenario.screen("/api/v1/executions/$run/result", portB).statusCode shouldBe 200
        val outsider = scenario.screen("/api/v1/executions/$run/result", portB, member.session)
        val shared = scenario.run(ORDERS, mapOf("n" to 19), member.session, port)
        scenario.screen("/api/v1/executions/$shared/result", portB, member.session).statusCode shouldBe 200
        withClue("another caller's run is not the member's") { outsider.statusCode shouldNotBe 200 }

        execute("DELETE FROM workspace_members WHERE user_id = '${member.id}'")
        awaitTrue("the removed member is refused") {
            listOf(port, portB).all { scenario.screen("/api/v1/executions/$shared/result", it, member.session).statusCode in DENIED }
        }

        execute("UPDATE workspaces SET deactivated_at = now() WHERE id = '${scenario.workspaceId}'")
        try {
            awaitTrue("the deactivated workspace's key is refused") {
                listOf(port, portB).all { page(alice, "orders", run, "", it).statusCode in DENIED }
            }
        } finally {
            execute("UPDATE workspaces SET deactivated_at = NULL WHERE id = '${scenario.workspaceId}'")
        }
    }

    @Test
    fun `removed content cannot be delivered again by a restored snapshot, a new call, a waiting run or a restarted server`() {
        val before = scenario.served(alice, "orders?n=20")
        val (old, other) = id(before) to id(scenario.served(carol, "orders?n=20", server = portB))
        val locator = scenario.locator(old)
        val epoch = restoreRow()
        snapshot()

        // A removal commits while another computation over the same pipeline is under way, and Redis refuses to delete.
        scenario.onCustomer("UPDATE orders SET tag = 'second'")
        SyntheticReusePolicy.failDiscard = true
        purge(ORDERS)
        scenario.redis("EXISTS", "$locator:rows") shouldBe "1"
        listOf(port, portB).forEach { refused(page(alice, "orders", old, "", it), 410, "result.expired") }
        SyntheticReusePolicy.failDiscard = false
        bean(contextA, "resultWaiterRecovery").call("cleanUpOnce")
        scenario.redis("EXISTS", "$locator:rows") shouldBe "0"

        reload()
        withClue("the removed bytes are back, and the stores still agree on the epoch") {
            scenario.redis("EXISTS", "$locator:rows") shouldBe "1"
            scenario.redis("GET", ResultReferenceScenario.RESTORE_MARKER) shouldContain restoreNamespace()
        }
        val after = scenario.served(alice, "orders?n=20", server = portB)
        after.path("rows")[0][1].asText() shouldBe "second"
        scenario.locator(id(after)) shouldNotBe locator
        restartB()
        listOf(port, portB).forEach { server ->
            listOf(alice to old, carol to other).forEach { (caller, run) ->
                refused(page(caller, "orders", run, "", server), 410, "result.expired")
            }
            scenario.served(carol, "orders?n=20", server = server).path("rows")[0][1].asText() shouldBe "second"
        }
        restoreRow() shouldBe epoch
    }

    @Test
    fun `a removal ends a computation that is under way and its waiters get nothing`() {
        val (a, b) =
            whileSourceHeld {
                val first = async { scenario.get(alice, "held?n=21", server = port) }
                awaitWaiting(1)
                val second = async { scenario.get(carol, "held?n=21", server = portB) }
                awaitWaiting(2)
                purge(HELD)
                first to second
            }.let { (first, second) -> first.answer() to second.answer() }
        listOf(a, b).forEach { answer ->
            withClue(answer.asString().take(CLUE)) { (answer.statusCode in listOf(410, 503)) shouldBe true }
        }
        datasets().shouldBeEmpty()
        scenario.served(alice, "held?n=21", server = portB).path("total_rows").asInt() shouldBe 21
    }

    @Test
    fun `an old reference does not survive a restore nobody can date`() {
        val run = id(scenario.served(alice, "orders?n=22"))
        val locator = scenario.locator(run)
        val epoch = restoreRow()
        snapshot()
        scenario.redis("DEL", ResultReferenceScenario.RESTORE_MARKER)
        refused(page(alice, "orders", run, "", portB), 410, "result.expired")
        val rotated = restoreRow()
        rotated shouldNotBe epoch
        SyntheticReusePolicy.reconciliations.get() shouldBe 1

        // The older Redis comes back: its marker names an epoch PostgreSQL has left behind.
        reload()
        scenario.redis("EXISTS", "$locator:rows") shouldBe "1"
        val after = scenario.served(alice, "orders?n=22", server = portB)
        scenario.locator(id(after)) shouldNotBe locator
        restoreRow() shouldNotBe rotated
        listOf(port, portB).forEach { refused(page(alice, "orders", run, "", it), 410, "result.expired") }
        pageOf(alice, "orders", id(after), "", port).path("total_rows").asInt() shouldBe 22

        // Rewound together the two agree, and only the operator knows: the quarantined row takes the same way out.
        execute("UPDATE result_restore_state SET mode = 'QUARANTINED'")
        refused(page(alice, "orders", id(after), "", port), 410, "result.expired")
        // A policy that does not answer for its own state keeps sharing closed; the caller still gets its own result.
        SyntheticReusePolicy.reconciles = false
        execute("UPDATE result_restore_state SET mode = 'QUARANTINED'")
        val alone = id(scenario.served(alice, "orders?n=22"))
        scenario.locator(alone) shouldBe "dp:result:$alone"
        refused(page(alice, "orders", id(after), "", portB), 503, "result.storage_unavailable", "authority_unavailable")
        SyntheticReusePolicy.reconciles = true
        scenario.locator(id(scenario.served(alice, "orders?n=22"))) shouldContain "dp:cache:{"
    }

    // ------------------------------------------------------------------ requests

    private fun bothAsk(
        path: String,
        held: Boolean = false,
    ): Pair<Response, Response> {
        val ask = {
            val first = async { scenario.get(alice, path, server = port) }
            if (held) awaitWaiting(1)
            first to async { scenario.get(carol, path, server = portB) }.also { if (held) awaitWaiting(2) }
        }
        val (first, second) = whileSourceHeld { ask().also { if (!held) awaitWaiting(2) } }
        return first.answer() to second.answer()
    }

    /** Every template of this suite that names the lock waits here, so both requests are in before one row is read. */
    private fun <T> whileSourceHeld(block: () -> T): T {
        var result: Result<T>? = null
        scenario.withCustomerAdvisoryLock(SOURCE_LOCK) { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }

    private fun <T> async(call: () -> T): CompletableFuture<T> = CompletableFuture.supplyAsync(call)

    private fun <T> CompletableFuture<T>.answer(): T = get(ANSWER_SECONDS, TimeUnit.SECONDS)

    private fun page(
        caller: ResultReferenceScenario.Caller,
        path: String,
        run: String,
        query: String,
        server: Int,
    ): Response = scenario.get(caller, "$path/executions/$run/result$query", server = server)

    private fun pageOf(
        caller: ResultReferenceScenario.Caller,
        path: String,
        run: String,
        query: String,
        server: Int,
    ): JsonNode {
        val answer = page(caller, path, run, query, server)
        withClue(answer.asString().take(CLUE)) { answer.statusCode shouldBe 200 }
        return scenario.mapper.readTree(answer.asString()).path("data")
    }

    private fun id(served: JsonNode): String = UUID.fromString(served.path("execution_id").asText()).toString()

    private fun Response.executionId(): String = jsonPath().getString("execution_id")

    private fun refused(
        answer: Response,
        status: Int,
        code: String,
        reason: String? = null,
    ) = withClue(answer.asString().take(CLUE)) {
        answer.statusCode shouldBe status
        answer.jsonPath().getString("error.code") shouldBe code
        if (reason != null) answer.jsonPath().getString("error.details.reason") shouldBe reason
        listOf("dp:cache", "epoch", "purge", "10.0.0.9").forEach { answer.asString() shouldNotContain it }
    }

    // ------------------------------------------------------------------ the two stores

    private fun awaitWaiting(count: Int) =
        awaitTrue("$count executions wait") {
            scenario.scalar("SELECT count(*) FROM result_waiters WHERE state = 'WAITING'") == count.toString()
        }

    private fun awaitTrue(
        what: String,
        holds: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + Duration.ofSeconds(ANSWER_SECONDS).toNanos()
        var held = holds()
        while (!held && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MS)
            held = holds()
        }
        withClue(what) { held shouldBe true }
    }

    /** `state|retry_count` of the newest attempts over this suite's pipeline [name], the last result's only. */
    private fun attempts(
        name: String,
        results: Int,
    ): List<String> =
        scenario
            .rows(
                "WITH mine AS (SELECT DISTINCT a.digest, max(a.deadline) AS newest FROM result_fill_attempts a " +
                    "JOIN result_waiters w ON w.attempt_id = a.attempt_id JOIN pipeline_executions e ON e.execution_id = w.execution_id " +
                    "JOIN pipelines p ON p.id = e.pipeline_id WHERE p.name = '$ROOT$name' GROUP BY a.digest " +
                    "ORDER BY newest DESC LIMIT $results) " +
                    "SELECT a.state || '|' || a.retry_count FROM result_fill_attempts a JOIN mine ON mine.digest = a.digest",
            ).map { it.single() }

    private fun attemptsOf(pipeline: String): Int =
        scenario
            .scalar(
                "SELECT count(DISTINCT w.attempt_id) FROM result_waiters w JOIN pipeline_executions e ON e.execution_id = w.execution_id " +
                    "JOIN pipelines p ON p.id = e.pipeline_id WHERE p.name = '$pipeline'",
            ).toInt()

    private fun datasets(): List<String> = scenario.redisKeys("dp:cache:*").filter { it.endsWith(":rows") }

    private fun budgetKey(part: String) = "dp:result:budget:{${scenario.workspaceId}}:$part"

    private fun fill(execution: String) = scenario.locator(execution).substringAfter("}:")

    private fun execute(sql: String) = scenario.execute(sql)

    private fun restoreRow(): String = scenario.scalar("SELECT restore_epoch || '|' || namespace_id FROM result_restore_state")

    private fun restoreNamespace(): String = scenario.scalar("SELECT namespace_id::text FROM result_restore_state")

    /** Runs [body] for each row written to [table], until [mend]: one statement of the primary that fails or waits. */
    private fun breakOn(
        table: String,
        timing: String,
        body: String,
    ) {
        execute(
            "CREATE OR REPLACE FUNCTION r02b_break() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER AS " +
                "$$ BEGIN $body RETURN NEW; END $$",
        )
        execute("CREATE TRIGGER r02b_break $timing ON $table FOR EACH ROW EXECUTE FUNCTION r02b_break()")
    }

    private fun onMetadataLock(
        lock: Long,
        block: () -> Unit,
    ) = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
        connection.createStatement().use { it.execute("SELECT pg_advisory_lock($lock)") }
        try {
            block()
        } finally {
            connection.createStatement().use { it.execute("SELECT pg_advisory_unlock($lock)") }
        }
    }

    /** A real RDB file of this suite's own Redis, checked by Redis's own tool. */
    private fun snapshot() {
        scenario.redis("SAVE") shouldBe "OK"
        shell("cp /data/dump.rdb /data/$SNAPSHOT && redis-check-rdb /data/$SNAPSHOT") shouldContain "Checksum OK"
    }

    /** Puts the snapshot back the way a restore does: the server throws its data away and loads the file. */
    private fun reload() {
        shell("cp /data/$SNAPSHOT /data/dump.rdb && chown redis:redis /data/dump.rdb")
        scenario.redis("DEBUG", "RELOAD", "NOSAVE") shouldBe "OK"
    }

    private fun shell(command: String): String {
        val result = redis.execInContainer("sh", "-c", command)
        check(result.exitCode == 0) { "$command failed: ${result.stdout} ${result.stderr}" }
        return result.stdout
    }

    /** The invalidation port has no route (#1289): the application's own bean is called, by reflection like the policy. */
    private fun purge(pipeline: String) {
        val id = scenario.scalar("SELECT id::text FROM pipelines WHERE name = '$pipeline'")
        val coordinator = bean(contextA, "resultFillCoordinator")
        val target = type("ResultTarget\$Pipeline").constructors.single { it.parameterCount == 1 }.newInstance(id)
        val named = type("ResultPurgeTarget").constructors.single { it.parameterCount == 2 }.newInstance(scenario.workspaceId, target)
        val reason = type("PurgeReason").enumConstants.single { (it as Enum<*>).name == "PRIVACY" }
        val removed = coordinator.call("purge", named, reason) as Int
        withClue("fills removed") { (removed > 0) shouldBe true }
    }

    /** Every result of the suite's scope is a miss from here on; the slots stay. */
    private fun invalidate() {
        val scope = mapOf("tenant" to SyntheticReusePolicy.Subject().tenant)
        val shared = type("ResultCacheScope").constructors.single { it.parameterCount == 2 }.newInstance(scenario.workspaceId, scope)
        bean(contextA, "resultFillCoordinator").call("invalidate", shared, 1L) shouldBe 2L
    }

    private fun bean(
        context: ApplicationContext,
        name: String,
    ): Any = context.getBean(name)

    private fun Any.call(
        method: String,
        vararg args: Any,
    ): Any? = javaClass.methods.single { it.name == method && it.parameterCount == args.size }.invoke(this, *args)

    private fun type(name: String): Class<*> = Class.forName("co.datapipelines.executor.$name")

    private fun seedOnce(): ResultReferenceScenario {
        val metadata = SharedE2e.SharedPostgresRef(postgres.jdbcUrl, postgres.username, postgres.password)
        DriverManager.getConnection(metadata.jdbcUrl, metadata.username, metadata.password).use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $CUSTOMER") }
        }
        val customer = metadata.copy(jdbcUrl = postgres.jdbcUrl.substringBeforeLast('/') + "/$CUSTOMER")
        return ResultReferenceScenario(port, "r02_recovery", JWT_SECRET, ScenarioStores(metadata, customer, redis)).also { ready ->
            ready.caller("r02b-alice")
            ready.caller("r02b-carol")
            val held = "(SELECT pg_advisory_lock_shared($SOURCE_LOCK), pg_advisory_unlock_shared($SOURCE_LOCK)) l"
            ready.template("r02/held.sql", "SELECT o.id, o.tag FROM orders o, $held WHERE o.id <= :n ORDER BY o.id")
            ready.template("r02/broken.sql", "SELECT o.id, 1 / (o.id - o.id) AS never FROM orders o, $held WHERE o.id <= :n")
            ready.template("r02/wide.sql", "SELECT g AS id, repeat('x', 1024) AS filler FROM generate_series(1, :n) g, $held")
            ready.publish(ORDERS, "orders", ready.query("r02/orders.sql"))
            ready.publish(HELD, "held", ready.query("r02/held.sql"))
            ready.publish("${ROOT}held_short", "held-short", ready.query("r02/held.sql"), timeoutSeconds = 1)
            ready.publish(BROKEN, "broken", ready.query("r02/broken.sql"))
            ready.publish("${ROOT}wide", "wide", ready.query("r02/wide.sql"))
            ready.publish("${ROOT}wide_short", "wide-short", ready.query("r02/wide.sql"), timeoutSeconds = 1)
        }
    }

    /** Registered ahead of Spring's extension, so it ends after it: both servers are closed before their stores are. */
    class OwnedStores : AfterAllCallback {
        override fun afterAll(context: ExtensionContext) {
            postgres.stop()
            redis.stop()
        }
    }

    companion object {
        private const val ROOT = "r02shared/"
        private const val ORDERS = "${ROOT}orders"
        private const val HELD = "${ROOT}held"
        private const val BROKEN = "${ROOT}broken"
        private const val CUSTOMER = "r02b_customer"
        private const val SNAPSHOT = "before.rdb"
        private const val SOURCE_LOCK = 881289L
        private const val BINDING_LOCK = 891289L
        private const val REDIS_PORT = 6379
        private const val ANSWER_SECONDS = 40L
        private const val POLL_MS = 50L
        private const val CLUE = 400
        private val DENIED = listOf(401, 403, 404)
        private val JWT_SECRET = E2eSession.newSecret()
        private val ENCRYPTION_KEY = E2eSession.newSecret()
        private val oidc by lazy { OidcDiscoveryStub() }

        /** This suite's own pair (the class KDoc says why), started with the first property that names one of them. */
        private val postgres by lazy {
            PostgreSQLContainer("postgres:16-alpine").withDatabaseName("recovery").also { it.start() }
        }
        private val redis by lazy {
            GenericContainer("redis:7-alpine")
                .withCommand("redis-server", "--maxmemory-policy", "noeviction", "--enable-debug-command", "yes")
                .withExposedPorts(REDIS_PORT)
                .also { it.start() }
        }

        private var instanceB: ConfigurableApplicationContext? = null
        private var portB: Int = 0

        /** The same settings for both servers; only the port differs. */
        private fun settings(): Map<String, Any> =
            mapOf(
                "management.server.port" to "0",
                "spring.datasource.url" to postgres.jdbcUrl,
                "spring.datasource.username" to postgres.username,
                "spring.datasource.password" to postgres.password,
                "datapipelines.redis.password" to "",
                "datapipelines.redis.host" to redis.host,
                "datapipelines.redis.port" to redis.getMappedPort(REDIS_PORT),
                "datapipelines.jwt.secret" to JWT_SECRET,
                "datapipelines.db.encryption-key" to ENCRYPTION_KEY,
                "datapipelines.endpoints.key-request-budget.max-requests" to "1000",
                "datapipelines.result.max-size-bytes" to "2097152",
                // A server believes a membership or a key this long after it changed elsewhere (auth.md §11.4).
                "datapipelines.auth.api-keys.cache-ttl-seconds" to "1",
                // A lost server is missed after three beats.
                "datapipelines.executor.heartbeat-seconds" to "1",
                "datapipelines.auth.oidc.providers[0].name" to "google",
                "datapipelines.auth.oidc.providers[0].client-id" to "test-google-client-id",
                "datapipelines.auth.oidc.providers[0].client-secret" to "test-google-client-secret",
                "datapipelines.auth.oidc.providers[0].issuer-uri" to oidc.issuer,
                "datapipelines.auth.oidc.providers[0].display-name" to "Test google",
                "datapipelines.auth.base-url" to "http://localhost:8080",
            )

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = settings().forEach { (name, value) -> registry.add(name) { value } }

        @BeforeAll
        @JvmStatic
        fun startB() {
            val args = (settings() + ("server.port" to "0")).map { (name, value) -> "--$name=$value" }.toTypedArray()
            instanceB = SpringApplicationBuilder(DatapipelinesApplication::class.java, SyntheticReusePolicy::class.java).run(*args)
            portB = Integer.parseInt(checkNotNull(instanceB?.environment?.getProperty("local.server.port")))
        }

        private fun restartB() {
            instanceB?.close()
            startB()
        }

        @AfterAll
        @JvmStatic
        fun stopAll() {
            instanceB?.close()
            oidc.close()
        }
    }
}
