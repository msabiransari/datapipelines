package co.datapipelines.web.pipelines

import co.datapipelines.auth.PromotionProperties
import co.datapipelines.pipeline.PipelineJson
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/**
 * #791 §B / #1291 A1 — the sender's read of the receiver's `lake_warnings` on envelope v1 `StepReceipt`
 * through the REAL [PromotionTargetClient.push] against a loopback `HttpServer` stub.
 */
class PromotionTargetClientLakeWarningsTest {
    private var server: HttpServer? = null
    private val clients = mutableListOf<PromotionTargetClient>()

    private val sampleStep: PromotionWire.PushStep by lazy {
        val entry =
            PromotionWire.StepEntry(
                identity = listOf(PIPELINE_ID),
                version = 1,
                bodyHash = HASH,
                payload =
                    JsonNodeFactory.instance
                        .objectNode()
                        .put("id", PIPELINE_ID)
                        .put("version", 1),
                pins = emptyList(),
            )
        val draft =
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = "acme",
                sourceEnv = "dev",
                operationId = OP_ID,
                stepId = 1,
                planSha256 = HASH,
                family = "pipeline",
                formatVersion = 1,
                entries = listOf(entry),
                lakeReferences = emptyList(),
                stageRequired = false,
                payloadSha256 = HASH,
            )
        val withPlan = draft.copy(planSha256 = PromotionWireParser.planSha256(listOf(draft)))
        withPlan.copy(payloadSha256 = PromotionWireParser.payloadSha256(withPlan))
    }

    @AfterEach
    fun stop() {
        clients.forEach(PromotionTargetClient::close)
        server?.stop(0)
    }

    private fun pushed(lakeWarningsJson: String): PromotionTargetClient.Pushed {
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val data =
            """{"envelope_version":1,"operation_id":"${sampleStep.operationId}","step_id":1,""" +
                """"plan_sha256":"${sampleStep.planSha256}","payload_sha256":"${sampleStep.payloadSha256}",""" +
                """"workspace":"acme","family":"pipeline","format_version":1,""" +
                """"objects":[{"identity":["$PIPELINE_ID"],"object_created":false,""" +
                """"outcomes":[{"version":1,"body_hash":"$HASH","result":"added","visibility":"eligible"}],"metadata":{}}],""" +
                """"counts":{"objects":1,"added":1,"unchanged":0,"staged":0},"lake_warnings":$lakeWarningsJson}"""
        started.createContext("/api/v1/promotion/push") { exchange ->
            val bytes = """{"schema_version":1,"correlation_id":"c","data":$data}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        started.start()
        server = started
        val client =
            PromotionTargetClient(
                PromotionProperties(
                    target =
                        PromotionProperties.Target(
                            baseUrl = "http://127.0.0.1:${started.address.port}",
                            serverKey = "sender-side-secret",
                        ),
                    inventoryCacheTtlSeconds = 60,
                ),
                meterRegistry = SimpleMeterRegistry(),
                nowNanos = { 0L },
            ).also { clients += it }
        return client.push(sampleStep)
    }

    private fun push(lakeWarningsJson: String): PromotionWire.StepReceipt =
        (pushed(lakeWarningsJson) as PromotionTargetClient.Pushed.Applied).receipt

    @Test
    fun `a reply with not-compared lake_warnings decodes compared=false`() {
        push("""{"compared":false,"total":0,"rows":[]}""").lakeWarnings shouldBe PromotionWire.LakeWarnings.NOT_COMPARED
    }

    @Test
    fun `a reply with a null warning row cannot be read as this step's answer - unknown, unreadable_answer`() {
        pushed("""{"compared":true,"total":1,"rows":[null]}""") shouldBe
            PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.UNREADABLE_ANSWER)
    }

    @Test
    fun `a reply with lake_warnings is parsed, segments kept - and an unknown member inside a warning row is tolerated`() {
        val receipt =
            push(
                """{"compared":true,"total":51,"rows":[{"family":"pipeline","name":"acme/p",""" +
                    """"version":3,"node_id":"read","datasource":"lake_main","added_later":{"x":1},""" +
                    """"written":{"catalog":null,"schema":null,"table":"events"},""" +
                    """"sender":{"namespace":["a.b","c"],"table":"events"},"target":{"namespace":["south"],"table":"events"}}]}""",
            )

        receipt.lakeWarnings shouldBe
            PromotionWire.LakeWarnings(
                compared = true,
                total = 51,
                rows =
                    listOf(
                        PromotionWire.LakeWarning(
                            family = "pipeline",
                            name = "acme/p",
                            version = 3,
                            nodeId = "read",
                            datasource = "lake_main",
                            written = PromotionWire.LakeWrittenName(null, null, "events"),
                            sender = PromotionWire.LakeIdentity(listOf("a.b", "c"), "events"),
                            target = PromotionWire.LakeIdentity(listOf("south"), "events"),
                        ),
                    ),
            )
    }

    private companion object {
        const val PIPELINE_ID = "6f1c1c1e-0000-4000-8000-000000000002"
        const val OP_ID = "6f1c1c1e-0000-4000-8000-000000000791"
        val HASH = "a".repeat(64)
    }
}
