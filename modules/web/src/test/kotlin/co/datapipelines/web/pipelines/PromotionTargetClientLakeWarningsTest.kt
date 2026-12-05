package co.datapipelines.web.pipelines

import co.datapipelines.auth.PromotionProperties
import co.datapipelines.pipeline.PipelineJson
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/**
 * #791 §B — the sender's read of the receiver's `lake_warnings` through the REAL [PromotionTargetClient.push] against a
 * JDK `HttpServer` stub (model: [PromotionTargetClientPushRefusalTest]); and the OLD sender's read of a NEW receiver's
 * reply: a test-local copy of today's eight-member `Applied` ([LegacyApplied]) reads the new `data` through the same
 * mapper's `treeToValue`, the call the client makes.
 */
class PromotionTargetClientLakeWarningsTest {
    private var server: HttpServer? = null
    private val mapper = PipelineJson.objectMapper()

    /** #1169 — every client this class builds owns a deadline timer: the teardown closes each, after a failed assertion too. */
    private val clients = mutableListOf<PromotionTargetClient>()

    @AfterEach
    fun stop() {
        clients.forEach(PromotionTargetClient::close)
        server?.stop(0)
    }

    /** The pushed outcome of ONE pipeline step (#523): the client reads the answer under §C's answer rule. */
    private fun pushed(data: String): PromotionTargetClient.Pushed {
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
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
        return client.push(
            PromotionWire.Batch(
                sourceEnv = "dev",
                keyFingerprint = "fp",
                workspace = "acme",
                pipelines =
                    listOf(
                        com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                            .objectNode()
                            .put("id", PIPELINE_ID)
                            .put("version", 1),
                    ),
                runId = "run-1",
            ),
        )
    }

    private fun push(data: String): PromotionWire.Applied = (pushed(data) as PromotionTargetClient.Pushed.Applied).applied

    /**
     * Each answer of the class (three) carries §A's `objects` array (#523): ONE row for the step's one pipeline, with the
     * four members inside it, and the six counts of a pipeline step.
     */
    private val counts =
        """"workspace":"acme","source_env":"dev","templates":0,"pipelines":1,"endpoints":0,"parameter_sets":0,""" +
            """"visualizations":0,"dashboards":0,"objects":[{"family":"pipeline","id":"$PIPELINE_ID",""" +
            """"object_created":false,"serving_version":2,"outcomes":[{"version":1,"outcome":"added"}]}]"""

    @Test
    fun `a reply without the member - lakeWarnings is null (an older receiver, not compared)`() {
        push("{$counts}").lakeWarnings shouldBe null
    }

    @Test
    fun `a reply with a null warning row cannot be read as this step's answer - unknown, unreadable_answer`() {
        pushed("""{$counts,"lake_warnings":{"compared":true,"total":1,"rows":[null]}}""") shouldBe
            PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.UNREADABLE_ANSWER)
    }

    @Test
    fun `a reply with the member is parsed, segments kept - and an unknown member inside a warning row is tolerated`() {
        val applied =
            push(
                """{$counts,"lake_warnings":{"compared":true,"total":51,"rows":[{"family":"pipeline","name":"acme/p",""" +
                    """"version":3,"node_id":"read","datasource":"lake_main","added_later":{"x":1},""" +
                    """"written":{"catalog":null,"schema":null,"table":"events"},""" +
                    """"sender":{"namespace":["a.b","c"],"table":"events"},"target":{"namespace":["south"],"table":"events"}}]}}""",
            )

        applied.lakeWarnings shouldBe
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

    @Test
    fun `the OLD reader reads a NEW receiver's reply - not compared, and with one row - its eight members equal`() {
        val row =
            PromotionWire.LakeWarning(
                family = "pipeline",
                name = "acme/p",
                version = 3,
                nodeId = "read",
                datasource = "lake_main",
                written = PromotionWire.LakeWrittenName(null, null, "events"),
                sender = PromotionWire.LakeIdentity(listOf("north"), "events"),
                target = PromotionWire.LakeIdentity(listOf("south"), "events"),
            )
        listOf(PromotionWire.LakeWarnings.NOT_COMPARED, PromotionWire.LakeWarnings(true, 1, listOf(row))).forEach { warnings ->
            val applied = PromotionWire.Applied("acme", "dev", 2, 3, 4, 5, 6, 7, lakeWarnings = warnings)
            val data = mapper.readTree(mapper.writeValueAsString(applied))
            data.has("lake_warnings") shouldBe true

            val legacy = mapper.treeToValue(data, LegacyApplied::class.java)

            legacy shouldBe LegacyApplied("acme", "dev", 2, 3, 4, 5, 6, 7)
        }
    }

    /** Today's `Applied`, copied with its annotation: the reader an older sender carries. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LegacyApplied(
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("source_env") @get:JsonProperty("source_env") @param:JsonProperty("source_env")
        val sourceEnv: String,
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: Int,
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: Int,
        @field:JsonProperty("endpoints") @get:JsonProperty("endpoints") @param:JsonProperty("endpoints")
        val endpoints: Int = 0,
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: Int = 0,
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: Int = 0,
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: Int = 0,
    )

    private companion object {
        const val PIPELINE_ID = "6f1c1c1e-0000-4000-8000-000000000002"
    }
}
