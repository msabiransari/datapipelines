package co.datapipelines.web.pipelines

import co.datapipelines.auth.PromotionProperties
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * #792 §C — [PromotionTargetClient.lakeTableStates], the REAL client against a REAL JDK `HttpServer` on a loopback port:
 * the bytes it sends, the answer it decodes, every row of §C's failure table as its own NAMED fixture (F1 to F12), and
 * the structure rule one case each. The stub records the last request's path, headers and body.
 */
class PromotionTargetClientLakeTableStatesTest {
    private var server: HttpServer? = null
    private val release = CountDownLatch(1)
    private var lastPath: String? = null
    private var lastHeaders: Map<String, String> = emptyMap()
    private var lastBody: String? = null
    private var requests = 0

    /** #1169 — every client this class builds owns a deadline timer: the teardown closes each, after a failed assertion too. */
    private val clients = mutableListOf<PromotionTargetClient>()

    @AfterEach
    fun stop() {
        clients.forEach(PromotionTargetClient::close)
        release.countDown()
        server?.stop(0)
    }

    @Test
    fun `the literal question - its bytes are the request file's tree and nothing more, and the answer file decodes row for row`() {
        val answerFile = LakeA2Deployment.resource("lake-table-states-answer.json")
        val url = serving { answer(it, 200, answerFile.toString()) }
        val request = LakeA2Deployment.resource("lake-table-states-request.json")

        val decoded = client(url).lakeTableStates("acme", rowsOf(request))

        val sent = StrictRequestBodies.MAPPER.readTree(lastBody)
        sent shouldBe request
        keysAtAnyDepth(sent) shouldBe setOf("workspace", "rows", "datasource", "written", "catalog", "schema", "table")
        sent.at("/rows/0/written").has("catalog") shouldBe true
        sent.at("/rows/0/written/catalog").isNull shouldBe true
        lastPath shouldBe "/api/v1/promotion/lake-table-states"
        lastHeaders["dp-promotion-key"] shouldBe "sender-side-secret"
        lastHeaders["content-type"] shouldBe "application/json"
        StrictRequestBodies.MAPPER.valueToTree<JsonNode>(decoded) shouldBe answerFile.get("data")
    }

    /** #792 (record A27) — R10's example on the sender: the record's three rows sent and its answer decoded. */
    @Test
    fun `R10's example - the record's literal request is what the client sends, and its answer decodes`() {
        val request = StrictRequestBodies.MAPPER.readTree(LakeA2Deployment.R10_REQUEST)
        val literalAnswer = StrictRequestBodies.MAPPER.readTree(LakeA2Deployment.R10_ANSWER)
        LakeA2Deployment.r10Of("lake-table-states-request.json") shouldBe request
        LakeA2Deployment.r10Of("lake-table-states-answer.json") shouldBe literalAnswer
        val url = serving { answer(it, 200, literalAnswer.toString()) }

        val decoded = client(url).lakeTableStates("acme", rowsOf(request))

        StrictRequestBodies.MAPPER.readTree(lastBody) shouldBe request
        decoded.rows.map { it.state } shouldBe listOf("absent", "unresolved", "not_checked")
        decoded.rows.map { it.resolved } shouldBe listOf(PromotionWire.LakeIdentity(listOf("north"), "trips"), null, null)
    }

    @Test
    fun `F1 - the stub closes the connection without answering - unreachable, the exception's class`() {
        val url =
            serving {
                it.requestBody.readAllBytes()
                it.close()
            }

        val refusal = refuse(url)

        println("event=792.F1 reason=${refusal.details["reason"]}")
        refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
        refusal.details.keys shouldBe setOf("target", "reason")
        refusal.details["target"] shouldBe url
        refusal.details["reason"] shouldBe (refusal.cause as Throwable).javaClass.simpleName
    }

    @Test
    fun `F2 - the stub never answers - the client's own wait ends it, the timeout's class`() {
        val url = serving { release.await(WAIT_SECONDS, TimeUnit.SECONDS) }

        val refusal = refuse(url, requestTimeout = Duration.ofSeconds(1))

        println("event=792.F2 reason=${refusal.details["reason"]}")
        refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
        refusal.details shouldBe mapOf("target" to url, "reason" to "HttpTimeoutException")
    }

    @Test
    fun `F3 - an interrupted caller - unreachable, InterruptedException, and the flag set again`() {
        val url = serving { answer(it, 200, """{"data":{"rows":[]}}""") }

        Thread.currentThread().interrupt()
        val refusal = shouldThrow<ApiException> { client(url).lakeTableStates("acme", emptyList()) }
        val flagged = Thread.interrupted()

        refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
        refusal.details shouldBe mapOf("target" to url, "reason" to "InterruptedException")
        flagged shouldBe true
    }

    @Test
    fun `F4 to F7 - a body that is not this answer is malformed_response with the status`() {
        listOf(
            "F4 500 <html>" to (500 to "<html>"),
            "F5 500 empty" to (500 to ""),
            "F6 200 no data" to (200 to """{"schema_version":1}"""),
            "F7 500 no error code" to (500 to """{"error":{"message":"m"}}"""),
        ).forEach { (name, served) ->
            withClue(name) {
                val url = serving { answer(it, served.first, served.second) }

                val refusal = refuse(url)

                refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE
                refusal.details shouldBe mapOf("target" to url, "target_status" to served.first, "reason" to "malformed_response")
                server?.stop(0)
            }
        }
    }

    @Test
    fun `F8 to F12 - a coded refusal is relayed under its code, the status and the target's details`() {
        listOf(
            Triple("F8", 401, "auth.promotion.key_invalid"),
            Triple("F9", 404, "workspace.not_found"),
            Triple("F10", 413, "request.body_too_large"),
            Triple("F11", 400, PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE),
            Triple("F12", 500, PipelineErrorCodes.Execution.ABORTED),
        ).forEach { (name, status, code) ->
            withClue(name) {
                val url = serving { answer(it, status, """{"error":{"code":"$code","message":"said $name","details":{"k":"$name"}}}""") }

                val refusal = refuse(url)

                refusal.code shouldBe code
                refusal.message shouldBe "The promotion target refused: said $name"
                refusal.details shouldBe mapOf("target" to url, "target_status" to status, "k" to name)
                server?.stop(0)
            }
        }
    }

    @Test
    fun `the structure rule - each breach is malformed_response`() {
        val two = listOf(row("lake_main", "a"), row("lake_main", "b"))
        val a = """{"datasource":"lake_main","written":{"catalog":null,"schema":"lk","table":"a"},"state":"not_checked"}"""
        val b = """{"datasource":"lake_main","written":{"schema":"lk","table":"b"},"state":"not_checked"}"""
        val breaches =
            mapOf(
                "a missing row" to "[$a]",
                "an extra row" to "[$a,$b,${b.replace("\"b\"", "\"c\"")}]",
                "a duplicate identity" to "[$a,$a]",
                "a null element" to "[$a,null]",
                "available with no resolved" to "[$a,${b.replace("not_checked", "available")}]",
                "unresolved with a resolved" to "[$a,${withResolved(b.replace("not_checked", "unresolved"), """["lk"]""")}]",
                "a namespace of no segment" to "[$a,${withResolved(b.replace("not_checked", "absent"), "[]")}]",
                "a namespace that is a string" to "[$a,${withResolved(b.replace("not_checked", "absent"), "\"lk\"")}]",
            )
        breaches.forEach { (name, rows) ->
            withClue(name) {
                val url = serving { answer(it, 200, """{"data":{"rows":$rows}}""") }

                val refusal = shouldThrow<ApiException> { client(url).lakeTableStates("acme", two) }

                refusal.details["reason"] shouldBe "malformed_response"
                refusal.details["target_status"] shouldBe 200
                server?.stop(0)
            }
        }
    }

    @Test
    fun `a null resolved on an absent row reads as omitted, and a later state word reads`() {
        val two = listOf(row("lake_main", "a"), row("lake_main", "b"))
        val url =
            serving {
                answer(
                    it,
                    200,
                    """{"data":{"rows":[""" +
                        """{"datasource":"lake_main","written":{"catalog":null,"schema":"lk","table":"a"},""" +
                        """"state":"absent","resolved":null},""" +
                        """{"datasource":"lake_main","written":{"catalog":null,"schema":"lk","table":"b"},"state":"later_word"}]}}""",
                )
            }

        val decoded = client(url).lakeTableStates("acme", two)

        decoded.rows.map { it.state to it.resolved } shouldBe listOf("absent" to null, "later_word" to null)
    }

    /** The rows in REVERSED order with different states: looked up by identity, each keeps its own state. */
    @Test
    fun `an answer in reversed order is read by identity`() {
        val two = listOf(row("lake_main", "a"), row("lake_main", "b"))
        val url =
            serving {
                answer(
                    it,
                    200,
                    """{"data":{"rows":[""" +
                        """{"datasource":"lake_main","written":{"catalog":null,"schema":"lk","table":"b"},"state":"unresolved"},""" +
                        """{"datasource":"lake_main","written":{"catalog":null,"schema":"lk","table":"a"},"state":"absent"}]}}""",
                )
            }

        val byTable = client(url).lakeTableStates("acme", two).rows.associate { it.written.table to it.state }

        byTable shouldBe mapOf("a" to "absent", "b" to "unresolved")
    }

    /**
     * #792 measurement B2 (sender side) — the bytes of a 500-row request as the real client writes it, every name 64
     * characters long (datasource, schema and table), and of the 500-row answer the stub serves for it (each row
     * `available` with its `resolved`). Printed; no number is a gate.
     */
    @Test
    fun `B2 - a 500-row request of 64-character names as the client writes it, and its answer`() {
        val long = "n".repeat(NAME_LENGTH - 4)
        val rows =
            List(MAX_ROWS) {
                val written = PromotionWire.LakeWrittenName(null, "s%03d$long".format(it), "t%03d$long".format(it))
                PromotionWire.LakeTableStatesRow("d%03d$long".format(it), written)
            }
        var answerBytes = 0
        val url =
            serving { exchange ->
                val asked = rowsOf(StrictRequestBodies.MAPPER.readTree(lastBody))
                val answerRows =
                    asked.map {
                        val identity = PromotionWire.LakeIdentity(listOf(checkNotNull(it.written.schema)), it.written.table)
                        PromotionWire.LakeTableStatesAnswerRow(it.datasource, it.written, "available", identity)
                    }
                val envelope =
                    mapOf("schema_version" to 1, "correlation_id" to "b2", "data" to PromotionWire.LakeTableStatesAnswer(answerRows))
                val body = StrictRequestBodies.MAPPER.writeValueAsString(envelope)
                answerBytes = body.toByteArray(Charsets.UTF_8).size
                answer(exchange, 200, body)
            }

        val decoded = client(url).lakeTableStates("acme", rows)

        decoded.rows.size shouldBe MAX_ROWS
        rows.first().datasource.length shouldBe NAME_LENGTH
        val requestBytes = checkNotNull(lastBody) { "the stub took no request" }.toByteArray(Charsets.UTF_8).size
        println("event=792.b2 side=sender rows=$MAX_ROWS name_chars=$NAME_LENGTH request_bytes=$requestBytes answer_bytes=$answerBytes")
    }

    private fun refuse(
        url: String,
        requestTimeout: Duration = Duration.ofSeconds(WAIT_SECONDS),
    ): ApiException = shouldThrow { client(url, requestTimeout).lakeTableStates("acme", listOf(row("lake_main", "a"))) }

    private fun client(
        url: String,
        requestTimeout: Duration = Duration.ofSeconds(WAIT_SECONDS),
    ) = PromotionTargetClient(
        PromotionProperties(target = PromotionProperties.Target(baseUrl = url, serverKey = "sender-side-secret")),
        meterRegistry = SimpleMeterRegistry(),
        nowNanos = { 0L },
        requestTimeout = requestTimeout,
    ).also { clients += it }

    private fun serving(handler: (HttpExchange) -> Unit): String {
        server?.stop(0)
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        started.executor = Executors.newCachedThreadPool()
        started.createContext("/api/v1/promotion/lake-table-states") { exchange ->
            requests++
            lastPath = exchange.requestURI.path
            lastHeaders = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
            lastBody = String(exchange.requestBody.readAllBytes(), Charsets.UTF_8)
            handler(exchange)
        }
        started.start()
        server = started
        return "http://127.0.0.1:${started.address.port}"
    }

    private fun answer(
        exchange: HttpExchange,
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun rowsOf(request: JsonNode): List<PromotionWire.LakeTableStatesRow> =
        request.get("rows").map { StrictRequestBodies.MAPPER.treeToValue(it, PromotionWire.LakeTableStatesRow::class.java) }

    private fun keysAtAnyDepth(node: JsonNode): Set<String> =
        when {
            node is ObjectNode -> node.properties().flatMap { (key, value) -> setOf(key) + keysAtAnyDepth(value) }.toSet()
            node.isArray -> node.flatMap { keysAtAnyDepth(it) }.toSet()
            else -> emptySet()
        }

    private fun withResolved(
        row: String,
        namespace: String,
    ) = row.dropLast(1) + ""","resolved":{"namespace":$namespace,"table":"b"}}"""

    private fun row(
        datasource: String,
        table: String,
    ) = PromotionWire.LakeTableStatesRow(datasource, PromotionWire.LakeWrittenName(null, "lk", table))

    private companion object {
        const val WAIT_SECONDS = 30L
        const val MAX_ROWS = 500
        const val NAME_LENGTH = 64
    }
}
