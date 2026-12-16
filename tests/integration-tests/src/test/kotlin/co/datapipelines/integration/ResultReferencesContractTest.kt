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
        scenario.execute("UPDATE pipeline_executions SET result_reference_required = FALSE WHERE execution_id = '$run'")
        pageOf(alice, "orders", run, "?offset=200&limit=50").path("rows").size() shouldBe 40
    }

    private fun seedOnce(): ResultReferenceScenario =
        ResultReferenceScenario(port, "r02_shared", JWT_SECRET).also { ready ->
            ready.caller("r02-alice")
            ready.caller("r02-bob")
            ready.template("r02/wide.sql", "SELECT g AS id, repeat('x', 1024) AS filler FROM generate_series(1, :n) g")
            ready.template("r02/slow.sql", "SELECT o.id, o.tag FROM orders o, (SELECT pg_sleep(1.5)) s WHERE o.id <= :n ORDER BY o.id")
            ready.template("r02/pause.sql", "SELECT id, tag, pg_sleep(1.0)::text AS waited FROM orders WHERE id <= :n ORDER BY id")
            ready.publish(ORDERS, "orders", ready.query("r02/orders.sql"))
            ready.publish(WIDE, "wide", ready.query("r02/wide.sql"))
            ready.publish("r02shared/slow", "slow", ready.query("r02/slow.sql"), timeoutSeconds = 1)
            ready.publish("r02shared/pause", "slow-orders", ready.query("r02/pause.sql"), timeoutSeconds = 1)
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
        private const val WIDE = "r02shared/wide"
        private val JWT_SECRET = E2eSession.newSecret()
        private val ENCRYPTION_KEY = E2eSession.newSecret()
        private val oidc by lazy { OidcDiscoveryStub() }

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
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
