package co.datapipelines.web.pipelines

import co.datapipelines.auth.PromotionProperties
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * What one push can be (#523 §C), told apart by a REAL client against a local server — no mock of the send: a closed
 * port is `unreachable` (`connect_failed`, nothing was sent); a server that accepts and never answers ends BY ITSELF at
 * the request wait as `unknown` (`no_answer`); a connection closed after the request was read is `unknown`
 * (`no_answer`); a 200 that is not JSON is `unknown` (`unreadable_answer`); a 409 envelope is the target's refusal,
 * verbatim; a 413 `request.body_too_large` carries `limit_bytes` and the bytes sent.
 */
class PromotionTargetClientPushRefusalTest {
    private var server: HttpServer? = null
    private val release = CountDownLatch(1)

    /** #1169 — every client this class builds owns a deadline timer: the teardown closes each, after a failed assertion too. */
    private val clients = mutableListOf<PromotionTargetClient>()

    @AfterEach
    fun stop() {
        clients.forEach(PromotionTargetClient::close)
        release.countDown()
        server?.stop(0)
    }

    @Test
    fun `a closed port is unreachable - connect_failed`() {
        val port = ServerSocket(0).use { it.localPort }

        client("http://127.0.0.1:$port").push(step()) shouldBe
            PromotionTargetClient.Pushed.Unreachable(PromotionTargetClient.Pushed.CONNECT_FAILED)
    }

    @Test
    fun `a server that never answers ends by itself at the request wait - unknown, no_answer`() {
        val url =
            serving { _ ->
                release.await(WAIT_SECONDS, TimeUnit.SECONDS)
            }
        val started = System.nanoTime()

        val pushed = client(url, requestTimeout = Duration.ofSeconds(1)).push(step())

        pushed shouldBe PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER)
        TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) shouldBeLessThan WAIT_SECONDS
    }

    @Test
    fun `a connection closed after the request was read - unknown, no_answer`() {
        val url =
            serving { exchange ->
                exchange.requestBody.readAllBytes()
                exchange.close()
            }

        client(url).push(step()) shouldBe PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER)
    }

    @Test
    fun `a 200 that is not JSON - unknown, unreadable_answer`() {
        val url = serving { exchange -> answer(exchange, 200, "<html>proxy</html>") }

        client(url).push(step()) shouldBe PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.UNREADABLE_ANSWER)
    }

    @Test
    fun `a 409 envelope is the target's own refusal - code, message and details verbatim`() {
        val url =
            serving { exchange ->
                answer(
                    exchange,
                    409,
                    """{"schema_version":1,"correlation_id":"c","error":{"code":"pipeline.version.conflict",
                       "message":"Version 4 is stored here with another hash.","details":{"version":4,"reason":"hash_differs"}}}""",
                )
            }

        val refused = client(url).push(step()).shouldBeInstanceOf<PromotionTargetClient.Pushed.Refused>()

        withClue(refused.toString()) {
            refused.code shouldBe "pipeline.version.conflict"
            refused.message shouldBe "Version 4 is stored here with another hash."
            refused.details shouldBe mapOf("version" to 4, "reason" to "hash_differs")
            refused.status shouldBe 409
        }
    }

    @Test
    fun `a 413 body_too_large carries limit_bytes and the bytes sent - and the message rule reads both`() {
        val url =
            serving { exchange ->
                exchange.requestBody.readAllBytes()
                answer(
                    exchange,
                    413,
                    """{"schema_version":1,"correlation_id":"c","error":{"code":"request.body_too_large",
                       "message":"The request body is larger than this server accepts.","details":{"limit_bytes":1024}}}""",
                )
            }
        val step = step()

        val refused = client(url).push(step).shouldBeInstanceOf<PromotionTargetClient.Pushed.Refused>()

        refused.code shouldBe "request.body_too_large"
        refused.details["limit_bytes"] shouldBe 1024
        refused.bytesSent shouldBe PromotionWireParser.writePushBytes(step).size
        PromotionMessages.bodyTooLarge(refused.bytesSent.toLong(), 1024) shouldContain "raise datapipelines.web.max-request-bytes"
        PromotionMessages.bodyTooLarge(PromotionMessages.BODY_CAP_CEILING_BYTES + 1, 1024) shouldContain "cannot be delivered"
    }

    // ---- harness ----------------------------------------------------------------------------------------

    private fun client(
        url: String,
        requestTimeout: Duration = Duration.ofSeconds(WAIT_SECONDS),
    ) = PromotionTargetClient(
        PromotionProperties(target = PromotionProperties.Target(baseUrl = url, serverKey = "sender-side-secret")),
        meterRegistry = SimpleMeterRegistry(),
        nowNanos = { 0L },
        requestTimeout = requestTimeout,
    ).also { clients += it }

    private fun step(): PromotionWire.PushStep {
        val entry =
            PromotionWire.StepEntry(
                identity = listOf("p"),
                version = 1,
                bodyHash = "a".repeat(64),
                payload =
                    JsonNodeFactory.instance
                        .objectNode()
                        .put("id", "p")
                        .put("version", 1),
                pins = emptyList(),
            )
        val draft =
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = "acme",
                sourceEnv = "dev",
                operationId = "00000000-0000-4000-8000-000000000001",
                stepId = 1,
                planSha256 = "a".repeat(64),
                family = "pipeline",
                formatVersion = 1,
                entries = listOf(entry),
                lakeReferences = emptyList(),
                stageRequired = false,
                payloadSha256 = "a".repeat(64),
            )
        val withPlan = draft.copy(planSha256 = PromotionWireParser.planSha256(listOf(draft)))
        return withPlan.copy(payloadSha256 = PromotionWireParser.payloadSha256(withPlan))
    }

    private fun serving(handler: (HttpExchange) -> Unit): String {
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        started.executor =
            java.util.concurrent.Executors
                .newCachedThreadPool()
        started.createContext("/api/v1/promotion/push") { exchange -> handler(exchange) }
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
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private companion object {
        const val WAIT_SECONDS = 30L
    }
}
