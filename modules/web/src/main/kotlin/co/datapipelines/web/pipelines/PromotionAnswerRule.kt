package co.datapipelines.web.pipelines

import com.fasterxml.jackson.databind.JsonNode

/**
 * Envelope v1 answer verification (#1291 A1, A3): verifies that a 2xx `data` node from `POST /api/v1/promotion/push`
 * or `GET /api/v1/promotion/inventory?operation_id=...&step_id=...` matches the exact sent step or reconciliation
 * request before the sender accepts it as a durable result. Any mismatch leaves the step `unknown`.
 */
object PromotionAnswerRule {
    private val RESULTS = setOf(PromotionWire.RESULT_ADDED, PromotionWire.RESULT_UNCHANGED)
    private val VISIBILITIES = setOf(PromotionWire.VISIBILITY_ELIGIBLE, PromotionWire.VISIBILITY_STAGED)

    private val RECEIPT_FIELDS =
        setOf(
            "envelope_version",
            "operation_id",
            "step_id",
            "plan_sha256",
            "payload_sha256",
            "workspace",
            "family",
            "format_version",
            "objects",
            "counts",
            "lake_warnings",
        )

    private val OBJECT_FIELDS = setOf("identity", "object_created", "outcomes", "metadata")
    private val OUTCOME_FIELDS = setOf("version", "body_hash", "result", "visibility")
    private val COUNT_FIELDS = setOf("objects", "added", "unchanged", "staged")

    private val RECONCILE_STOPPED_FIELDS =
        setOf(
            "envelope_version",
            "reconcile_only",
            "workspace",
            "source_env",
            "operation_id",
            "step_id",
            "plan_sha256",
            "payload_sha256",
            "result",
        )

    /** Verifies [data] is an exact, well-formed [PromotionWire.StepReceipt] matching [sent]. */
    fun acceptsReceipt(
        sent: PromotionWire.PushStep,
        data: JsonNode?,
    ): Boolean {
        val validHeader = data != null && data.isObject && exactKeys(data, RECEIPT_FIELDS) && headerMatches(sent, data)
        if (!validHeader) return false
        val byObject = sent.entries.groupBy { it.identity }
        val objectsNode = data!!.get("objects")
        return objectsMatch(objectsNode, byObject) &&
            countsMatch(data.get("counts"), objectsNode, sent.entries.size) &&
            lakeWarningsValid(data.get("lake_warnings"))
    }

    /** Verifies [data] is an exact, well-formed [PromotionWire.ReconcileStopped] matching [sent]. */
    fun acceptsReconcileStopped(
        sent: PromotionWire.ReconcileRequest,
        data: JsonNode?,
    ): Boolean {
        if (data == null || !data.isObject) return false
        if (!exactKeys(data, RECONCILE_STOPPED_FIELDS)) return false
        return intEquals(data.get("envelope_version"), PromotionWire.ENVELOPE_VERSION) &&
            data.get("reconcile_only")?.isBoolean == true &&
            data.get("reconcile_only").booleanValue() &&
            textEquals(data.get("workspace"), sent.workspace) &&
            textEquals(data.get("source_env"), sent.sourceEnv) &&
            textEquals(data.get("operation_id"), sent.operationId) &&
            intEquals(data.get("step_id"), sent.stepId) &&
            textEquals(data.get("plan_sha256"), sent.planSha256) &&
            textEquals(data.get("payload_sha256"), sent.payloadSha256) &&
            textEquals(data.get("result"), PromotionWire.RECONCILE_RESULT_STOPPED)
    }

    private fun headerMatches(
        sent: PromotionWire.PushStep,
        data: JsonNode,
    ): Boolean =
        intEquals(data.get("envelope_version"), PromotionWire.ENVELOPE_VERSION) &&
            textEquals(data.get("operation_id"), sent.operationId) &&
            intEquals(data.get("step_id"), sent.stepId) &&
            textEquals(data.get("plan_sha256"), sent.planSha256) &&
            textEquals(data.get("payload_sha256"), sent.payloadSha256) &&
            textEquals(data.get("workspace"), sent.workspace) &&
            textEquals(data.get("family"), sent.family) &&
            intEquals(data.get("format_version"), sent.formatVersion)

    private fun objectsMatch(
        objectsNode: JsonNode?,
        byObject: Map<List<String>, List<PromotionWire.StepEntry>>,
    ): Boolean {
        if (objectsNode == null || !objectsNode.isArray || objectsNode.size() != byObject.size) return false
        return byObject.entries.withIndex().all { (idx, entry) ->
            rowMatches(objectsNode.get(idx), entry.key, entry.value)
        }
    }

    private fun rowMatches(
        row: JsonNode,
        expectedIdentity: List<String>,
        expectedEntries: List<PromotionWire.StepEntry>,
    ): Boolean {
        if (!row.isObject || !exactKeys(row, OBJECT_FIELDS)) return false
        val metadata = row.get("metadata")
        if (metadata == null || !metadata.isObject || metadata.size() != 0) return false
        return identityMatches(row.get("identity"), expectedIdentity) &&
            row.get("object_created")?.isBoolean == true &&
            outcomesMatch(row.get("outcomes"), expectedEntries)
    }

    private fun identityMatches(
        node: JsonNode?,
        expected: List<String>,
    ): Boolean {
        if (node == null || !node.isArray || node.size() != expected.size) return false
        return expected.indices.all { i -> textEquals(node.get(i), expected[i]) }
    }

    private fun outcomesMatch(
        node: JsonNode?,
        expected: List<PromotionWire.StepEntry>,
    ): Boolean {
        if (node == null || !node.isArray || node.size() != expected.size) return false
        return expected.indices.all { i -> outcomeMatches(node.get(i), expected[i]) }
    }

    private fun outcomeMatches(
        node: JsonNode,
        entry: PromotionWire.StepEntry,
    ): Boolean =
        node.isObject &&
            exactKeys(node, OUTCOME_FIELDS) &&
            intEquals(node.get("version"), entry.version) &&
            textEquals(node.get("body_hash"), entry.bodyHash) &&
            node.get("result")?.let { it.isTextual && it.asText() in RESULTS } == true &&
            node.get("visibility")?.let { it.isTextual && it.asText() in VISIBILITIES } == true

    private fun countsMatch(
        countsNode: JsonNode?,
        objectsNode: JsonNode,
        totalEntries: Int,
    ): Boolean {
        if (countsNode == null || !countsNode.isObject || !exactKeys(countsNode, COUNT_FIELDS)) return false
        var added = 0
        var unchanged = 0
        var staged = 0
        objectsNode.forEach { obj ->
            obj.get("outcomes").forEach { out ->
                if (out.get("result").asText() == PromotionWire.RESULT_ADDED) added++ else unchanged++
                if (out.get("visibility").asText() == PromotionWire.VISIBILITY_STAGED) staged++
            }
        }
        return intEquals(countsNode.get("objects"), objectsNode.size()) &&
            intEquals(countsNode.get("added"), added) &&
            intEquals(countsNode.get("unchanged"), unchanged) &&
            intEquals(countsNode.get("staged"), staged) &&
            added + unchanged == totalEntries
    }

    private fun lakeWarningsValid(node: JsonNode?): Boolean {
        if (node == null || !node.isObject) return false
        val compared = node.get("compared")
        val total = node.get("total")
        val rows = node.get("rows")
        return compared != null &&
            compared.isBoolean &&
            intAtLeast(total, 0) &&
            rows != null &&
            rows.isArray &&
            rows.size() <= MAX_LAKE_ROWS
    }

    private fun exactKeys(
        node: JsonNode,
        expected: Set<String>,
    ): Boolean {
        val actual = node.fieldNames().asSequence().toSet()
        return actual == expected
    }

    private fun textEquals(
        node: JsonNode?,
        expected: String,
    ): Boolean = node != null && node.isTextual && node.asText() == expected

    private fun intEquals(
        node: JsonNode?,
        expected: Int,
    ): Boolean = node != null && node.isIntegralNumber && node.canConvertToInt() && node.intValue() == expected

    private fun intAtLeast(
        node: JsonNode?,
        floor: Int,
    ): Boolean = node != null && node.isIntegralNumber && node.canConvertToInt() && node.intValue() >= floor

    private const val MAX_LAKE_ROWS = 50
}
