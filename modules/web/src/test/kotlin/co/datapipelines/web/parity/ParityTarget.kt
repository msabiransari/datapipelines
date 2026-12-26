package co.datapipelines.web.parity

import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.pipelines.ParsedPushBody
import co.datapipelines.web.pipelines.PromotionInventoryService
import co.datapipelines.web.pipelines.PromotionLakeTableStatesService
import co.datapipelines.web.pipelines.PromotionReceiveService
import co.datapipelines.web.pipelines.PromotionWire
import co.datapipelines.web.pipelines.PromotionWireParser
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectReader
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The receiving server over HTTP: the three `/api/v1/promotion` routes, each calling the service its controller calls, so the
 * sender's real client reads real bytes. Every inventory answer and every pushed step is kept as it crossed the wire.
 * [refusePushes] answers a push `409` without reading it, so a press can be measured without writing; [unavailable] answers
 * every route `503`.
 */
internal class ParityTarget(
    private val legacy: Boolean = false,
    private val parityDeployment: () -> ParityDeployment,
) : AutoCloseable {
    val inventories = CopyOnWriteArrayList<JsonNode>()
    val steps = CopyOnWriteArrayList<JsonNode>()

    @Volatile var refusePushes = false

    @Volatile var unavailable = false

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v1/promotion") { exchange -> exchange.use { answer(it) } }
            start()
        }

    val url = "http://127.0.0.1:${server.address.port}"

    private val peer =
        AuthenticatedPrincipal(
            userId = ParityContent.ACTOR,
            email = "peer@keys.invalid",
            displayName = "peer",
            authMethod = AuthMethod.PROMOTION,
            keyId = "PEER00000001",
            keyKind = ApiKeyKind.SERVER,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    /** Applies one pushed step as the push route does: from exact UTF-8 bytes through [PromotionWireParser]. */
    fun apply(step: JsonNode): JsonNode = applyBytes(PromotionWireParser.EXACT_STRICT_MAPPER.writeValueAsBytes(step))

    private fun applyBytes(bytes: ByteArray): JsonNode {
        val receive = parityDeployment().bean<PromotionReceiveService>()
        return when (val parsed = PromotionWireParser.parsePushBody(bytes)) {
            is ParsedPushBody.DataStep -> receive.applyPush(parsed.step, peer)
            is ParsedPushBody.Reconcile -> receive.reconcileOnly(parsed.request, peer)
        }
    }

    private fun answer(exchange: HttpExchange) {
        val (status, body) =
            try {
                if (unavailable) return exchange.sendResponseHeaders(DOWN, -1)
                OK to MAPPER.createObjectNode().set<JsonNode>("data", MAPPER.valueToTree(route(exchange)))
            } catch (e: DatapipelinesException) {
                REFUSED to MAPPER.createObjectNode().set<JsonNode>("error", refusal(e))
            }
        val bytes = PromotionWireParser.EXACT_STRICT_MAPPER.writeValueAsBytes(body)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    private fun route(exchange: HttpExchange): Any {
        val path = exchange.requestURI.path.substringAfterLast('/')
        if (path == "inventory") {
            val params = parseQuery(exchange.requestURI.rawQuery.orEmpty())
            val workspace = params.getValue("workspace")
            val opId = params["operation_id"]
            val stepId = params["step_id"]?.toIntOrNull()
            val invService = parityDeployment().bean<PromotionInventoryService>()
            val answer =
                if (opId != null && stepId != null) {
                    invService.inventoryWithReceipt(workspace, java.util.UUID.fromString(opId), stepId, peer)
                } else {
                    invService.inventoryOf(workspace)
                }
            val inventory = MAPPER.valueToTree<ObjectNode>(answer)
            if (legacy) {
                val offers = inventory.get("families") as ObjectNode
                offers.remove(listOf("shape", "page"))
            }
            inventories.add(inventory)
            return inventory
        }
        val bytes = exchange.requestBody.readAllBytes()
        if (path == "lake-table-states") {
            val request = MAPPER.readTree(bytes)
            val asked = StrictRequestBodies.bind(request, PromotionWire.LakeTableStatesRequest::class.java)
            return parityDeployment().bean<PromotionLakeTableStatesService>().answer(asked.workspace, asked.rows.map { checkNotNull(it) })
        }
        steps.add(EXACT.readTree(bytes))
        if (refusePushes) throw DatapipelinesException("parity.refused", "this target takes no step")
        return applyBytes(bytes)
    }

    private fun parseQuery(rawQuery: String): Map<String, String> =
        rawQuery
            .split('&')
            .filter { it.isNotEmpty() }
            .associate { pair ->
                val idx = pair.indexOf('=')
                if (idx < 0) {
                    URLDecoder.decode(pair, StandardCharsets.UTF_8) to ""
                } else {
                    URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8) to
                        URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8)
                }
            }

    override fun close() = server.stop(0)

    companion object {
        val MAPPER = PipelineJson.objectMapper()

        /** Keeps a number as it was written, so a pushed step is compared as its bytes say it. */
        val EXACT: ObjectReader =
            MAPPER
                .reader()
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        private const val OK = 200
        private const val REFUSED = 409
        private const val DOWN = 503

        fun refusal(e: DatapipelinesException): JsonNode =
            MAPPER.valueToTree(mapOf("code" to e.code, "message" to e.message, "details" to e.details))
    }
}
