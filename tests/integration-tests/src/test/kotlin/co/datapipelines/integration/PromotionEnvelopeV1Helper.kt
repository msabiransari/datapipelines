package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * Shared envelope v1 wire builder for integration tests (#1291 A1).
 *
 * Delegates canonical hashing to the runtime's `PromotionCanonicalJson` via reflection so integration-tests
 * keeps its `:modules:app`-only compile boundary while guaranteeing byte-exact digest agreement.
 */
object PromotionEnvelopeV1Helper {
    private val mapper = ObjectMapper()
    private val canonicalClass by lazy { Class.forName("co.datapipelines.application.promotion.PromotionCanonicalJson") }
    private val canonicalInstance by lazy { canonicalClass.getField("INSTANCE").get(null) }
    private val defaultLimits by lazy {
        val limitsClass = Class.forName("co.datapipelines.application.promotion.PromotionCanonicalJson\$Limits")
        val companion = limitsClass.getField("Companion").get(null)
        companion.javaClass.getMethod("getDEFAULT").invoke(companion)
    }
    private val payloadShaMethod by lazy {
        canonicalClass.getMethod("payloadSha256", ObjectNode::class.java, defaultLimits.javaClass)
    }
    private val planShaMethod by lazy {
        canonicalClass.getMethod("planSha256", List::class.java, defaultLimits.javaClass)
    }

    /** Strips non-portable export metadata fields so strict envelope v1 family codecs accept exported payloads. */
    fun stripExportMeta(
        family: String,
        payload: ObjectNode,
    ): ObjectNode {
        if (family == "template") {
            val allowed =
                setOf(
                    "schema_version",
                    "id",
                    "engine",
                    "type",
                    "dialect",
                    "display_name",
                    "description",
                    "body",
                    "is_library",
                    "contract",
                    "invariants",
                    "tests",
                    "version",
                    "body_hash",
                    "imports",
                )
            payload
                .fieldNames()
                .asSequence()
                .toList()
                .filter { it !in allowed }
                .forEach { payload.remove(it) }
            payload
                .get("type")
                ?.takeIf { it.isTextual }
                ?.asText()
                ?.lowercase()
                ?.let { payload.put("type", it) }
            val imports = payload.get("imports")
            if (imports != null && imports.isArray) {
                imports.forEach { imp -> (imp as? ObjectNode)?.remove("key") }
            }
            return payload
        }
        listOf(
            "created_at",
            "created_by",
            "updated_at",
            "updated_by",
            "status",
            "current_version",
            "released_by",
            "implements",
            "workspace",
            "workspace_id",
            "is_current",
        ).forEach { payload.remove(it) }
        return payload
    }

    /** Recomputes `plan_sha256` and `payload_sha256` in place on [push] (and returns [push]). */
    fun signStep(
        push: ObjectNode,
        planPushes: List<ObjectNode> = listOf(push),
    ): ObjectNode {
        val planSha = planShaMethod.invoke(canonicalInstance, planPushes, defaultLimits) as String
        push.put("plan_sha256", planSha)
        val payloadSha = payloadShaMethod.invoke(canonicalInstance, push, defaultLimits) as String
        push.put("payload_sha256", payloadSha)
        return push
    }

    /** Signs a multi-step plan so every step shares the same `plan_sha256` and carries its own `payload_sha256`. */
    fun signPlan(pushes: List<ObjectNode>): List<ObjectNode> {
        val planSha = planShaMethod.invoke(canonicalInstance, pushes, defaultLimits) as String
        pushes.forEach { push ->
            push.put("plan_sha256", planSha)
            val payloadSha = payloadShaMethod.invoke(canonicalInstance, push, defaultLimits) as String
            push.put("payload_sha256", payloadSha)
        }
        return pushes
    }

    /** Builds one signed envelope v1 `PushStep` object for [family] with the supplied [entries]. */
    @Suppress("LongParameterList")
    fun buildStep(
        workspace: String,
        family: String,
        entries: List<ObjectNode>,
        sourceEnv: String = "dev",
        operationId: String = UUID.randomUUID().toString(),
        stepId: Int = 1,
        formatVersion: Int = 1,
        stageRequired: Boolean = false,
        lakeReferences: ArrayNode? = mapper.createArrayNode(),
    ): ObjectNode {
        val root = mapper.createObjectNode()
        root.put("envelope_version", 1)
        root.put("workspace", workspace)
        root.put("source_env", sourceEnv)
        root.put("operation_id", operationId)
        root.put("step_id", stepId)
        root.put("plan_sha256", "0".repeat(64))
        root.put("family", family)
        root.put("format_version", formatVersion)
        val arr = root.putArray("entries")
        entries.forEach { arr.add(it) }
        if (lakeReferences != null) {
            root.set<JsonNode>("lake_references", lakeReferences)
        }
        root.put("stage_required", stageRequired)
        root.put("payload_sha256", "0".repeat(64))
        return signStep(root)
    }

    /** Builds one envelope v1 `StepEntry` object. */
    @Suppress("LongParameterList")
    fun buildEntry(
        identity: List<String>,
        version: Int,
        bodyHash: String,
        payload: ObjectNode,
        pins: List<ObjectNode> = emptyList(),
    ): ObjectNode {
        val entry = mapper.createObjectNode()
        val idArr = entry.putArray("identity")
        identity.forEach { idArr.add(it) }
        entry.put("version", version)
        entry.put("body_hash", bodyHash)
        entry.set<JsonNode>("payload", payload)
        val pinArr = entry.putArray("pins")
        pins.forEach { pinArr.add(it) }
        return entry
    }

    /** Builds one envelope v1 `WirePin` object `{family, identity, version, body_hash}`. */
    fun buildPin(
        family: String,
        identity: List<String>,
        version: Int,
        bodyHash: String,
    ): ObjectNode {
        val pin = mapper.createObjectNode()
        pin.put("family", family)
        val idArr = pin.putArray("identity")
        identity.forEach { idArr.add(it) }
        pin.put("version", version)
        pin.put("body_hash", bodyHash)
        return pin
    }

    /** Converts a legacy promotion-step JSON fixture file into a signed envelope v1 `PushStep`. */
    fun fromLegacyStepFixture(
        resourcePath: String,
        operationId: String = UUID.randomUUID().toString(),
        stepId: Int = 1,
        stageRequired: Boolean = false,
    ): ObjectNode {
        val legacy =
            checkNotNull(javaClass.getResourceAsStream(resourcePath)) { "missing test resource $resourcePath" }
                .use { mapper.readTree(it) as ObjectNode }
        val arms =
            listOf(
                "templates" to "template",
                "parameter_sets" to "parameter_set",
                "pipelines" to "pipeline",
                "visualizations" to "visualization",
                "dashboards" to "dashboard",
                "endpoints" to "api_endpoint",
            )
        val populated = arms.single { (arm, _) -> legacy.path(arm).isArray && legacy.path(arm).size() > 0 }
        val (arm, family) = populated
        val entries =
            legacy.path(arm).map { raw ->
                val obj = raw.deepCopy<ObjectNode>()
                val identity =
                    if (family == "api_endpoint") {
                        listOf(obj.path("path_pattern").asText(), obj.path("method").asText())
                    } else {
                        listOf(obj.path("id").asText())
                    }
                val version = obj.path("version").asInt()
                val bodyHash = obj.path("body_hash").asText()
                val rawPins = obj.remove("pins")
                val wirePins =
                    if (rawPins != null && rawPins.isArray) {
                        rawPins.map { p ->
                            val pinFam = p.path("family").asText()
                            val pinId =
                                if (p.has("identity") && p.path("identity").isArray) {
                                    p.path("identity").map { it.asText() }
                                } else {
                                    listOf(p.path("id").asText())
                                }
                            buildPin(pinFam, pinId, p.path("version").asInt(), p.path("body_hash").asText())
                        }
                    } else {
                        emptyList()
                    }
                buildEntry(identity, version, bodyHash, obj, wirePins)
            }
        val lakeRefs = (legacy.get("lake_references") as? ArrayNode)?.deepCopy() ?: mapper.createArrayNode()
        return buildStep(
            workspace = legacy.path("workspace").asText(),
            family = family,
            entries = entries,
            sourceEnv = legacy.path("source_env").asText("dev"),
            operationId = operationId,
            stepId = stepId,
            stageRequired = stageRequired,
            lakeReferences = lakeRefs,
        )
    }

    /** Builds one A3 `reconcile_only` settlement request JSON object. */
    fun reconcileRequest(
        workspace: String,
        sourceEnv: String,
        operationId: String,
        stepId: Int,
        planSha256: String,
    ): ObjectNode =
        mapper
            .createObjectNode()
            .put("envelope_version", 1)
            .put("workspace", workspace)
            .put("source_env", sourceEnv)
            .put("operation_id", operationId)
            .put("step_id", stepId)
            .put("plan_sha256", planSha256)
            .put("reconcile_only", true)
}
