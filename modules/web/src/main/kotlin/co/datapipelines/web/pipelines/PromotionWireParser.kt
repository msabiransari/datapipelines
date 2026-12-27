package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.PromotionCanonicalJson
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.MapperFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.CoercionAction
import com.fasterxml.jackson.databind.cfg.CoercionInputShape
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.type.LogicalType.Textual
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import com.fasterxml.jackson.databind.type.LogicalType.Boolean as JacksonBoolean

/** Parsed `POST /api/v1/promotion/push` body: either an atomic data step or an A3 `reconcile_only` settlement. */
sealed interface ParsedPushBody {
    data class DataStep(
        val step: PromotionWire.PushStep,
    ) : ParsedPushBody

    data class Reconcile(
        val request: PromotionWire.ReconcileRequest,
    ) : ParsedPushBody
}

/**
 * Strict streaming UTF-8 + JSON admission, envelope v1 binding, and canonical SHA-256 digest computation
 * for promotion transport messages (#1291 A1, A2, A3).
 *
 * Rejects invalid UTF-8 sequences, duplicate JSON object keys, trailing tokens, undeclared fields, scalar
 * coercions, and non-v1 envelopes, while preserving exact decimal text (such as `3.10`) in codec payloads.
 */
object PromotionWireParser {
    private val HEX_64 = Regex("[0-9a-f]{64}")

    private val PUSH_FIELDS =
        setOf(
            "envelope_version",
            "workspace",
            "source_env",
            "operation_id",
            "step_id",
            "plan_sha256",
            "family",
            "format_version",
            "entries",
            "lake_references",
            "stage_required",
            "exposure_stamp",
            "payload_sha256",
        )

    private val RECONCILE_FIELDS =
        setOf(
            "envelope_version",
            "reconcile_only",
            "workspace",
            "source_env",
            "operation_id",
            "step_id",
            "plan_sha256",
            "payload_sha256",
        )

    private val ENTRY_FIELDS = setOf("identity", "version", "body_hash", "payload", "pins")
    private val PIN_FIELDS = setOf("family", "identity", "version", "body_hash")

    /** Strict mapper preserving exact BigDecimal representation (never turns `3.10` into `3.1`). */
    val EXACT_STRICT_MAPPER: ObjectMapper =
        RequestLimits.requestMapper(
            JsonMapper
                .builder()
                .addModule(KotlinModule.Builder().build())
                .addModule(JavaTimeModule())
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .withCoercionConfig(Textual) { config ->
                    listOf(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean).forEach {
                        config.setCoercion(it, CoercionAction.Fail)
                    }
                }.withCoercionConfig(JacksonBoolean) { it.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail) }
                .build(),
        )

    /** Parses raw UTF-8 JSON bytes strictly (duplicate keys, trailing tokens, stream limits, exact decimals). */
    fun parseStrictObject(rawBytes: ByteArray): ObjectNode {
        if (rawBytes.isEmpty()) throw invalidBody("(request body)", "an object")
        validateStrictUtf8(rawBytes)
        val node = readSingleTree(rawBytes)
        return node as? ObjectNode ?: throw invalidBody("(request body)", "an object")
    }

    /** Parses and validates a `POST /api/v1/promotion/push` body into either [ParsedPushBody.DataStep] or [ParsedPushBody.Reconcile]. */
    fun parsePushBody(rawBytes: ByteArray): ParsedPushBody = parsePushObject(parseStrictObject(rawBytes))

    /** Parses an already-parsed strict [ObjectNode] for `POST /api/v1/promotion/push`. */
    fun parsePushObject(root: ObjectNode): ParsedPushBody {
        val envNode = root.get("envelope_version") ?: throw PromotionStepShape.senderOutdated()
        requireEnvelopeOne(envNode)
        return if (root.has("reconcile_only")) {
            ParsedPushBody.Reconcile(parseReconcile(root))
        } else {
            ParsedPushBody.DataStep(parseDataStep(root))
        }
    }

    /** Validates a strict hex SHA-256 string (64 lowercase hex characters). */
    fun isSha256Hex(value: String?): Boolean = value != null && HEX_64.matches(value)

    /** Serializes a [PromotionWire.PushStep] to exact UTF-8 wire bytes (preserving `3.10` decimals in payload). */
    fun writePushBytes(step: PromotionWire.PushStep): ByteArray = EXACT_STRICT_MAPPER.writeValueAsBytes(step)

    /** Serializes a [PromotionWire.ReconcileRequest] to UTF-8 wire bytes. */
    fun writeReconcileBytes(request: PromotionWire.ReconcileRequest): ByteArray = EXACT_STRICT_MAPPER.writeValueAsBytes(request)

    /** Serializes a [PromotionWire.StepReceipt] to canonical UTF-8 bytes for durable storage and exact replay. */
    fun writeCanonicalReceiptBytes(receipt: PromotionWire.StepReceipt): ByteArray {
        val node = EXACT_STRICT_MAPPER.valueToTree<JsonNode>(receipt)
        return PromotionCanonicalJson.encode(node, PromotionWireLimits.DERIVED)
    }

    /**
     * Computes `plan_sha256`: canonical SHA-256 over ordered step push objects excluding `plan_sha256` and `payload_sha256`.
     * [limits] bound one step; the plan has no byte bound (#1291 R3-D4).
     */
    fun planSha256(
        steps: List<PromotionWire.PushStep>,
        limits: PromotionCanonicalJson.Limits = PromotionCanonicalJson.Limits.DEFAULT,
    ): String = PromotionCanonicalJson.planSha256(steps.map { EXACT_STRICT_MAPPER.valueToTree<ObjectNode>(it) }, limits)

    /** Computes `payload_sha256`: canonical SHA-256 over the complete push object excluding `payload_sha256` itself. */
    fun payloadSha256(
        step: PromotionWire.PushStep,
        limits: PromotionCanonicalJson.Limits = PromotionCanonicalJson.Limits.DEFAULT,
    ): String = PromotionCanonicalJson.payloadSha256(EXACT_STRICT_MAPPER.valueToTree<ObjectNode>(step), limits)

    private fun validateStrictUtf8(bytes: ByteArray) {
        val decoder =
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        try {
            decoder.decode(ByteBuffer.wrap(bytes))
        } catch (
            @Suppress("SwallowedException") e: CharacterCodingException,
        ) {
            throw invalidBody("(request body)", "valid UTF-8 JSON")
        }
    }

    private fun readSingleTree(bytes: ByteArray): JsonNode {
        try {
            EXACT_STRICT_MAPPER.factory.createParser(bytes).use { parser ->
                val tree = EXACT_STRICT_MAPPER.readTree<JsonNode>(parser)
                if (tree == null || parser.nextToken() != null) {
                    throw invalidBody("(request body)", "a single JSON value")
                }
                return tree
            }
        } catch (
            @Suppress("SwallowedException") e: JsonProcessingException,
        ) {
            throw invalidBody("(request body)", "valid JSON without duplicate keys")
        }
    }

    @Suppress("ThrowsCount") // distinct type vs version refusals
    private fun requireEnvelopeOne(envNode: JsonNode) {
        if (!envNode.isIntegralNumber || !envNode.canConvertToInt()) {
            throw invalidBody("envelope_version", "an integer")
        }
        val version = envNode.intValue()
        if (version < PromotionWire.ENVELOPE_VERSION) throw PromotionStepShape.senderOutdated()
        if (version > PromotionWire.ENVELOPE_VERSION) {
            throw PromotionRefusals.stepsUnsupported(required = PromotionWire.ENVELOPE_VERSION, reported = version)
        }
    }

    private fun parseReconcile(root: ObjectNode): PromotionWire.ReconcileRequest {
        rejectUnknownFields(root, RECONCILE_FIELDS, "")
        val req = bindStrict(root, PromotionWire.ReconcileRequest::class.java)
        if (!req.reconcileOnly) {
            throw PromotionStepShape.malformed(PromotionStepShape.REASON_ENTRY_INVALID, "path" to "reconcile_only")
        }
        validateCommonHeader(req.workspace, req.sourceEnv, req.operationId, req.stepId, req.planSha256, req.payloadSha256)
        return req
    }

    private fun parseDataStep(root: ObjectNode): PromotionWire.PushStep {
        rejectUnknownFields(root, PUSH_FIELDS, "")
        requireExactFields(root, PUSH_FIELDS - "lake_references" - "exposure_stamp")
        val stamp = root.get("exposure_stamp")
        if (stamp != null && !isSha256Hex(stamp.textValue())) {
            throw PromotionStepShape.malformed(PromotionStepShape.REASON_DIGEST_INVALID, "path" to "exposure_stamp")
        }
        val entriesNode = root.get("entries")
        if (entriesNode != null && entriesNode.isArray) {
            entriesNode.forEachIndexed { idx, entryNode ->
                validateEntryObject(entryNode, idx)
            }
        }
        val step = bindStrict(root, PromotionWire.PushStep::class.java)
        validateCommonHeader(step.workspace, step.sourceEnv, step.operationId, step.stepId, step.planSha256, step.payloadSha256)
        return step
    }

    private fun validateEntryObject(
        entryNode: JsonNode,
        idx: Int,
    ) {
        val obj = entryNode as? ObjectNode ?: return
        rejectUnknownFields(obj, ENTRY_FIELDS, "entries[$idx]")
        val pinsNode = obj.get("pins")
        if (pinsNode != null && pinsNode.isArray) {
            pinsNode.forEachIndexed { pIdx, pinNode ->
                (pinNode as? ObjectNode)?.let { rejectUnknownFields(it, PIN_FIELDS, "entries[$idx].pins[$pIdx]") }
            }
        }
    }

    private fun validateCommonHeader(
        workspace: String,
        sourceEnv: String,
        operationId: String,
        stepId: Int,
        planSha256: String,
        payloadSha256: String,
    ) {
        val failure =
            when {
                workspace.isBlank() -> {
                    invalidBody("workspace", "a non-blank string")
                }

                sourceEnv.isBlank() -> {
                    invalidBody("source_env", "a non-blank string")
                }

                !PromotionStepShape.canonicalUuid(operationId) -> {
                    PromotionStepShape.malformed(PromotionStepShape.REASON_OPERATION_ID_INVALID, "path" to "operation_id")
                }

                stepId < 1 -> {
                    PromotionStepShape.malformed(PromotionStepShape.REASON_STEP_ID_INVALID, "path" to "step_id")
                }

                !isSha256Hex(planSha256) -> {
                    PromotionStepShape.malformed(PromotionStepShape.REASON_DIGEST_INVALID, "path" to "plan_sha256")
                }

                !isSha256Hex(payloadSha256) -> {
                    PromotionStepShape.malformed(PromotionStepShape.REASON_DIGEST_INVALID, "path" to "payload_sha256")
                }

                else -> {
                    null
                }
            }
        if (failure != null) throw failure
    }

    private fun rejectUnknownFields(
        obj: ObjectNode,
        allowed: Set<String>,
        prefix: String,
    ) {
        obj.fieldNames().forEachRemaining { name ->
            if (name !in allowed) {
                val path = if (prefix.isEmpty()) name else "$prefix.$name"
                throw ApiException(
                    PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                    "'$path' is not a field of this request.",
                    mapOf("reason" to StrictRequestBodies.REASON_UNKNOWN_KEY, "path" to path),
                )
            }
        }
    }

    private fun requireExactFields(
        obj: ObjectNode,
        required: Set<String>,
    ) {
        required.forEach { field ->
            if (!obj.has(field) || obj.get(field).isNull) {
                throw ApiException(
                    PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                    "'$field' is required and was absent or null.",
                    mapOf("reason" to StrictRequestBodies.REASON_MISSING, "path" to field),
                )
            }
        }
    }

    private fun <T : Any> bindStrict(
        node: ObjectNode,
        type: Class<T>,
    ): T =
        try {
            EXACT_STRICT_MAPPER.treeToValue(node, type)
        } catch (
            @Suppress("SwallowedException") e: com.fasterxml.jackson.databind.exc.MismatchedInputException,
        ) {
            StrictRequestBodies.bind(node, type)
        }

    private fun invalidBody(
        path: String,
        expected: String,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
            "'$path' must be $expected.",
            mapOf("reason" to StrictRequestBodies.REASON_WRONG_TYPE, "path" to path, "expected" to expected),
        )
}
