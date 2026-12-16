package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.restassured.RestAssured.given
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * #1288 (R02a) — the application as it ships: the same published, reuse-declaring reads as
 * [ResultReferencesContractTest] with no sharing policy registered, so every run computes and keeps its own result.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DefaultResultReferencesContractTest : SharedOneProviderOidcE2eBase() {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    private val scenario by lazy {
        ResultReferenceScenario(port, "r02_default", SharedApp.jwtSecret).also { ready ->
            ready.caller("r02-carol")
            ready.caller("r02-revoke")
            ready.publish(ORDERS, "orders", ready.query("r02/orders.sql"))
            ready.template(
                "r02/locked_orders.sql",
                "SELECT o.id, o.tag FROM orders o, " +
                    "(SELECT pg_advisory_lock_shared(881288), pg_advisory_unlock_shared(881288)) l " +
                    "WHERE o.id <= :n ORDER BY o.id",
            )
            ready.publish("r02default/locked", "locked-orders", ready.query("r02/locked_orders.sql"))
            ready.onCustomer("CREATE TABLE order_notes (order_id INTEGER PRIMARY KEY, note TEXT NOT NULL)")
            ready.onCustomer("INSERT INTO order_notes VALUES (1, 'note-1')")
            ready.template(
                "r02/left_join_orders.sql",
                "SELECT o.id, n.note FROM orders o LEFT JOIN order_notes n ON n.order_id = o.id WHERE o.id <= :n ORDER BY o.id",
            )
            ready.publish("r02default/left-join", "left-join-orders", ready.query("r02/left_join_orders.sql"))
        }
    }

    @Test
    fun `equal reads compute twice, each under its own execution and the configured lifetime`() {
        val carol = scenario.callers.getValue("r02-carol")
        val before = scenario.computations(ORDERS)
        scenario.onCustomer("UPDATE orders SET tag = 'first'")
        val first = scenario.served(carol, "orders?n=240", pageRows = 50)
        scenario.onCustomer("UPDATE orders SET tag = 'second'")
        val second = scenario.served(carol, "orders?n=240", pageRows = 50)

        first.path("rows")[0][1].asText() shouldBe "first"
        second.path("rows")[0][1].asText() shouldBe "second"
        scenario.computations(ORDERS) - before shouldBe 2
        listOf(first, second).forEach { run ->
            val id = run.path("execution_id").asText()
            scenario.locator(id) shouldBe "dp:result:$id"
            scenario.redisKeys("dp:result:$id*") shouldBe listOf("dp:result:$id:meta", "dp:result:$id:rows")
            scenario.events(id) shouldContainAll listOf("node_started", "node_completed", "data_ready")
            (Duration.between(Instant.now(), Instant.parse(run.path("expires_at").asText())).seconds in 200L..300L) shouldBe true
        }
        scenario.redisKeys("dp:cache:*").shouldBeEmpty()
    }

    @Test
    fun `nothing a caller sends turns sharing on`() {
        val carol = scenario.callers.getValue("r02-carol")
        val before = scenario.computations(ORDERS)
        val locators =
            (1..2).map {
                val answer =
                    given()
                        .port(port)
                        .header("DP-API-Key", carol.key)
                        .header("DP-Result-Cache", "true")
                        .header("DP-Result-Reference", "dp:cache:{${"0".repeat(64)}}:current")
                        .header("Cache-Control", "max-age=3600")
                        .`when`()
                        .get("/api/r02/v1/orders?n=240")
                answer.statusCode shouldBe 200
                scenario.locator(answer.jsonPath().getString("execution_id"))
            }

        locators[0] shouldNotBe locators[1]
        scenario.computations(ORDERS) - before shouldBe 2
        scenario.redisKeys("dp:cache:*").shouldBeEmpty()
    }

    @Test
    fun `a whole result downloads as CSV for its key and for a signed-in person`() {
        val carol = scenario.callers.getValue("r02-carol")
        val run = scenario.served(carol, "orders?n=240", pageRows = 5).path("execution_id").asText()

        val downloads =
            mapOf(
                "key" to scenario.get(carol, "orders/executions/$run/result?format=csv"),
                "person" to scenario.screen("/api/v1/executions/$run/result?format=csv"),
            )
        downloads.forEach { (who, answer) ->
            withClue("$who: ${answer.asString().take(300)}") {
                answer.statusCode shouldBe 200
                answer.contentType shouldStartWith "text/csv"
                answer.asString().lines().filter { it.isNotEmpty() } shouldHaveSize 241
            }
        }
    }

    @Test
    fun `an in-flight published GET whose key binding is revoked delivers no rows and emits no data_ready`() {
        val caller = scenario.callers.getValue("r02-revoke")
        var inflight: CompletableFuture<io.restassured.response.Response>? = null
        var executionId = ""
        scenario.withCustomerAdvisoryLock(881288L) {
            inflight = CompletableFuture.supplyAsync { scenario.get(caller, "locked-orders?n=5") }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (executionId.isEmpty() && System.nanoTime() < deadline) {
                executionId =
                    scenario.scalar(
                        "SELECT execution_id::text FROM pipeline_executions " +
                            "WHERE executed_by = '${caller.id}' AND status = 'RUNNING' ORDER BY started_at DESC LIMIT 1",
                    )
                if (executionId.isEmpty()) Thread.sleep(50)
            }
            withClue("admitted RUNNING row for in-flight GET") { executionId.isNotEmpty() shouldBe true }
            scenario.execute("DELETE FROM endpoint_key_bindings WHERE api_key_id = '${caller.keyId}'") shouldBe 1
        }
        val response = requireNotNull(inflight).get(20, TimeUnit.SECONDS)
        withClue(response.asString().take(300)) {
            response.statusCode shouldBe 403
            response.asString() shouldNotContain "\"rows\""
        }
        scenario.awaitStatus(executionId, "FAILED")
        scenario.scalar("SELECT COUNT(*) FROM execution_result_references WHERE execution_id = '$executionId'") shouldBe "0"
        val recordedEvents =
            scenario
                .rows("SELECT event_type FROM execution_events WHERE execution_id = '$executionId' ORDER BY event_id")
                .map { it.single() }
        recordedEvents shouldNotContain "data_ready"
        val replay = scenario.screen("/api/v1/executions/$executionId/events")
        if (replay.statusCode == 200) replay.asString() shouldNotContain "event: data_ready"
    }

    @Test
    fun `published LEFT JOIN over a NOT NULL column returns null on GET, cursor page and CSV`() {
        val carol = scenario.callers.getValue("r02-carol")
        val initial = scenario.served(carol, "left-join-orders?n=2", pageRows = 10)
        val executionId = initial.path("execution_id").asText()

        initial.path("schema")[1].path("nullable").asBoolean() shouldBe false
        initial.path("rows").size() shouldBe 2
        initial.path("rows")[0][0].asInt() shouldBe 1
        initial.path("rows")[0][1].asText() shouldBe "note-1"
        initial.path("rows")[1][0].asInt() shouldBe 2
        initial.path("rows")[1][1].isNull shouldBe true

        val pageResponse = scenario.get(carol, "left-join-orders/executions/$executionId/result?offset=0&limit=10")
        pageResponse.statusCode shouldBe 200
        val pageRows =
            scenario.mapper
                .readTree(pageResponse.asString())
                .path("data")
                .path("rows")
        pageRows.size() shouldBe 2
        pageRows[0][1].asText() shouldBe "note-1"
        pageRows[1][1].isNull shouldBe true

        val csvResponse = scenario.get(carol, "left-join-orders/executions/$executionId/result?format=csv")
        csvResponse.statusCode shouldBe 200
        csvResponse.contentType shouldStartWith "text/csv"
        csvResponse.asString().lines().filter { it.isNotEmpty() } shouldBe listOf("id,note", "1,note-1", "2,")
    }

    @Test
    fun `the shipped policy is the one that grants nothing`() {
        val shipped = context.getBean("resultSharingProvider")
        val contract = Class.forName("co.datapipelines.executor.ResultSharingProvider")
        val none = contract.getField("Companion").get(null).let { it.javaClass.getMethod("getNONE").invoke(it) }

        Proxy.isProxyClass(shipped.javaClass) shouldBe false
        (shipped === none) shouldBe true
        context.getBeanNamesForType(contract).toList() shouldBe listOf("resultSharingProvider")
    }

    private companion object {
        const val ORDERS = "r02shared/orders"
    }
}
