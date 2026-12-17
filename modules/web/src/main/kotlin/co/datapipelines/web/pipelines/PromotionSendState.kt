package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.PromotionCanonicalJson
import co.datapipelines.application.promotion.PromotionSendRecord
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.Base64

/**
 * Pure serialization and state-projection helpers for durable `public.promotion_send` rows (#1291 A2/A3).
 *
 * Intentionally references neither `PromotionRunner` nor `PromotionTargetClient` (preserving
 * `PromotionRunnerReachabilityTest`).
 */
object PromotionSendState {
    /** Compact view of an incomplete durable operation rendered on `/promotion` for its initiating human. */
    data class IncompleteOperation(
        val operationId: String,
        val status: String,
        val plannedSteps: Int,
        val plannedReleases: Int,
        val acknowledgedSteps: Int,
        val remainingSteps: Int,
        val pendingStep: Int?,
        val pendingIntent: String?,
        val planSha256: String,
        val updatedAt: Instant,
    )

    /** Stored plan summary reconstructed for display or resume after session loss or restart. */
    data class StoredPlanSummary(
        val steps: List<PlannedStep>,
    ) {
        fun toPromotionPlan(): PromotionPlan = PromotionPlan(steps)
    }

    /** Stored step push bytes + parsed push object. */
    data class StoredPush(
        val stepId: Int,
        val rawBytes: ByteArray,
        val step: PromotionWire.PushStep,
    )

    /** Canonical JSON encoding of a human selection map for submission-token comparison. */
    fun encodeSelectionJson(selection: Map<FamilyKey, List<String>>): String {
        val normalized = linkedMapOf<String, List<String>>()
        selection.entries
            .filter { it.value.isNotEmpty() }
            .sortedBy { it.key.wire }
            .forEach { (family, items) ->
                normalized[family.wire] =
                    items
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .sorted()
            }
        val tree = PromotionWireParser.EXACT_STRICT_MAPPER.valueToTree<JsonNode>(normalized)
        return String(PromotionCanonicalJson.encode(tree))
    }

    /** Encodes ordered immutable push bytes as a JSONB array of base64 strings. */
    fun encodeStepPushesJson(stepBytes: List<ByteArray>): String {
        val encoder = Base64.getEncoder()
        val arr = PromotionWireParser.EXACT_STRICT_MAPPER.createArrayNode()
        stepBytes.forEach { arr.add(encoder.encodeToString(it)) }
        return PromotionWireParser.EXACT_STRICT_MAPPER.writeValueAsString(arr)
    }

    /** Decodes ordered immutable push bytes from `promotion_send.step_pushes_json`. */
    fun decodeStepPushes(stepPushesJson: String): List<StoredPush> {
        val arr = PromotionWireParser.EXACT_STRICT_MAPPER.readTree(stepPushesJson) as? ArrayNode ?: return emptyList()
        val decoder = Base64.getDecoder()
        return arr.mapIndexed { idx, node ->
            val raw = decoder.decode(node.asText())
            val parsed = PromotionWireParser.parsePushBody(raw) as ParsedPushBody.DataStep
            StoredPush(idx + 1, raw, parsed.step)
        }
    }

    /** Encodes acknowledged receipts map (`stepId` -> `StepReceipt`) as JSONB object. */
    fun encodeReceiptsJson(receipts: Map<Int, PromotionWire.StepReceipt>): String {
        val obj = PromotionWireParser.EXACT_STRICT_MAPPER.createObjectNode()
        receipts.entries.sortedBy { it.key }.forEach { (stepId, receipt) ->
            obj.set<JsonNode>(stepId.toString(), PromotionWireParser.EXACT_STRICT_MAPPER.valueToTree(receipt))
        }
        return PromotionWireParser.EXACT_STRICT_MAPPER.writeValueAsString(obj)
    }

    /** Decodes acknowledged receipts from `promotion_send.receipts_json`. */
    fun decodeReceipts(receiptsJson: String): LinkedHashMap<Int, PromotionWire.StepReceipt> {
        val obj = PromotionWireParser.EXACT_STRICT_MAPPER.readTree(receiptsJson) as? ObjectNode ?: return LinkedHashMap()
        val out = LinkedHashMap<Int, PromotionWire.StepReceipt>()
        obj.properties().forEach { (key, value) ->
            val stepId = key.toIntOrNull() ?: return@forEach
            val receipt = PromotionWireParser.EXACT_STRICT_MAPPER.treeToValue(value, PromotionWire.StepReceipt::class.java)
            out[stepId] = receipt
        }
        return out
    }

    /** Encodes a bounded plan summary (`plan_summary_json`) so terminal/resumed runs render full names after compaction. */
    fun encodePlanSummaryJson(plan: PromotionPlan): String {
        val root = PromotionWireParser.EXACT_STRICT_MAPPER.createObjectNode()
        val stepsArr = root.putArray("steps")
        plan.steps.forEach { step ->
            val sNode = stepsArr.addObject()
            sNode.put("family", step.family.wire)
            val objsArr = sNode.putArray("objects")
            step.objects.forEach { obj ->
                val oNode = objsArr.addObject()
                oNode.put("id", obj.id)
                oNode.put("name", obj.name)
                val comps = oNode.putArray("key_components")
                obj.keyComponents.forEach { comps.add(it) }
                obj.targetServing?.let { oNode.put("target_serving", it) }
            }
            val relsArr = sNode.putArray("releases")
            step.releases.forEach { rel ->
                val rNode = relsArr.addObject()
                rNode.put("id", rel.id)
                rNode.put("version", rel.version)
                rNode.put("body_hash", rel.bodyHash)
                rNode.put("name", rel.name)
            }
        }
        return PromotionWireParser.EXACT_STRICT_MAPPER.writeValueAsString(root)
    }

    /** Decodes `plan_summary_json` back to a [PromotionPlan]. */
    fun decodePlanSummary(planSummaryJson: String): PromotionPlan {
        val root = PromotionWireParser.EXACT_STRICT_MAPPER.readTree(planSummaryJson)
        val steps =
            root.path("steps").map { sNode ->
                val family = FamilyKey(sNode.path("family").asText())
                val objects =
                    sNode.path("objects").map { oNode ->
                        val comps = oNode.path("key_components").map { it.asText() }
                        PlannedObject(
                            id = oNode.path("id").asText(),
                            name = oNode.path("name").asText(),
                            keyComponents = comps.ifEmpty { listOf(oNode.path("id").asText()) },
                            targetServing = oNode.get("target_serving")?.takeIf { it.isInt }?.asInt(),
                        )
                    }
                val releases =
                    sNode.path("releases").map { rNode ->
                        PlannedRelease(
                            id = rNode.path("id").asText(),
                            version = rNode.path("version").asInt(),
                            bodyHash = rNode.path("body_hash").asText(),
                            name = rNode.path("name").asText(),
                            pins = emptyList(),
                        )
                    }
                PlannedStep(family, objects, releases)
            }
        return PromotionPlan(steps)
    }

    /** Summarizes an incomplete `promotion_send` row for the `/promotion` UI. */
    fun toIncompleteSummary(record: PromotionSendRecord): IncompleteOperation {
        val plan = decodePlanSummary(record.planSummaryJson)
        val receipts = decodeReceipts(record.receiptsJson)
        // A restarted sender treats unfinished `running` as `unknown` for display.
        val displayStatus =
            if (record.status == PromotionSendRecord.STATUS_RUNNING) {
                PromotionSendRecord.STATUS_UNKNOWN
            } else {
                record.status
            }
        return IncompleteOperation(
            operationId = record.operationId.toString(),
            status = displayStatus,
            plannedSteps = plan.steps.size,
            plannedReleases = plan.plannedReleases,
            acknowledgedSteps = receipts.size,
            remainingSteps = (plan.steps.size - receipts.size).coerceAtLeast(0),
            pendingStep = record.pendingStep,
            pendingIntent = record.pendingIntent,
            planSha256 = record.planSha256,
            updatedAt = record.updatedAt,
        )
    }

    /** Reconstructs the `ReconcileRequest` for a saved push step. */
    fun reconcileRequestOf(step: PromotionWire.PushStep): PromotionWire.ReconcileRequest =
        PromotionWire.ReconcileRequest(
            envelopeVersion = PromotionWire.ENVELOPE_VERSION,
            reconcileOnly = true,
            workspace = step.workspace,
            sourceEnv = step.sourceEnv,
            operationId = step.operationId,
            stepId = step.stepId,
            planSha256 = step.planSha256,
            payloadSha256 = step.payloadSha256,
        )

    /** Builds the encoded UI selection token `family|encodedIdentity` for one candidate row. */
    fun encodeUiSelection(
        family: FamilyKey,
        keyComponents: List<String>,
    ): String = "${family.wire}|${LogicalObjectKey(keyComponents).encode()}"

    /** Decodes a list of `family|encodedIdentity` UI tokens into a deduplicated family-keyed selection map. */
    fun decodeUiSelections(tokens: List<String>): Map<FamilyKey, List<String>> {
        val byFamily = LinkedHashMap<FamilyKey, MutableList<String>>()
        tokens.forEach { raw ->
            val trimmed = raw.trim()
            val sep = trimmed.indexOf('|')
            if (sep <= 0 || sep == trimmed.lastIndex) return@forEach
            val familyWire = trimmed.substring(0, sep)
            val encodedId = trimmed.substring(sep + 1)
            val family = runCatching { FamilyKey(familyWire) }.getOrNull() ?: return@forEach
            val logicalKey = LogicalObjectKey.decodeOrNull(encodedId) ?: LogicalObjectKey.of(encodedId)
            val legacyId = PromotionIdentities.legacyIdOf(family, logicalKey)
            val bucket = byFamily.getOrPut(family) { ArrayList() }
            if (legacyId !in bucket) bucket += legacyId
        }
        return byFamily
    }
}
