package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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
            ready.publish(ORDERS, "orders", ready.query("r02/orders.sql"))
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
