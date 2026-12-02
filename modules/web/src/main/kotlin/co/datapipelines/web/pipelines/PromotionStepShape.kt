package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * #523 (promotion-tree-walk R10; §A, "What the receiver answers to what arrives", rows 3 to 12) — the receiver's reading
 * of a push as ONE step: one object, or the objects of one group, of ONE family. Pure: it reads the request alone, no
 * stored row, so a refusal here changes nothing and the workspace has not been resolved yet. Rows 2 and 13 and the
 * workspace are the receiver's, around it.
 *
 * Rows 8 to 10 are checked entry by entry in the arm's order, the first failure answering; then row 11, then row 12.
 */
object PromotionStepShape {
    /** One step entry as the receiver reads it: its identity, number and pins, and the entry WITHOUT `pins`. */
    data class Entry(
        val index: Int,
        val id: String,
        val version: Int,
        val pins: List<PlannedPin>,
        val body: ObjectNode,
    )

    /** A step the receiver can read: its family, its arm word and its entries in the step's order. */
    data class Step(
        val family: FamilyKey,
        val arm: String,
        val runId: String,
        val entries: List<Entry>,
    ) {
        /** The step's objects, each once, in the order of its first entry. */
        val ids: List<String> get() = entries.map { it.id }.distinct()
    }

    /** The arms in §A's table order; `endpoints` counts as an arm (row 6). */
    private const val ENDPOINTS = "endpoints"

    const val REASON_RUN_ID_INVALID = "run_id_invalid"
    const val REASON_NO_ENTRY = "no_entry"
    const val REASON_TWO_ARMS = "two_arms"
    const val REASON_IDENTITY_MISSING = "identity_missing"
    const val REASON_VERSION_MISSING = "version_missing"
    const val REASON_PINS_MISSING = "pins_missing"
    const val REASON_PINS_INVALID = "pins_invalid"
    const val REASON_OBJECTS_NOT_TIED = "objects_not_tied"
    const val REASON_VERSIONS_NOT_ASCENDING = "versions_not_ascending"
    const val REASON_PINS_MISMATCH = "pins_mismatch"

    /** The five members of a `pins` row. */
    private val PIN_MEMBERS = listOf("family", "key", "version", "id", "body_hash")

    /** Rows 3 to 12, in that order; answers the readable step. */
    @Suppress("ThrowsCount") // each row of the table of answers (§C) is its own refusal, tested in the table's order
    fun check(batch: PromotionWire.Batch): Step {
        val runId = batch.runId ?: throw senderOutdated()
        if (!canonicalUuid(runId)) throw malformed(REASON_RUN_ID_INVALID)
        val arms = armsOf(batch)
        val filled = arms.filter { (_, entries) -> entries.isNotEmpty() }
        if (filled.isEmpty()) throw malformed(REASON_NO_ENTRY)
        if (filled.size > 1) throw malformed(REASON_TWO_ARMS, "arms" to filled.map { it.first })
        val arm = filled.single().first
        if (arm == ENDPOINTS) throw PromotionRefusals.stepsUnsupported(required = 2, reported = PromotionWire.PROMOTION_STEPS)
        val family = PromotionFamilies.RANKED.single { PromotionFamilies.arm(it) == arm }
        val entries = filled.single().second.mapIndexed { index, node -> entryOf(arm, index, node) }
        checkTied(family, arm, entries)
        checkAscending(arm, entries)
        return Step(family, arm, runId, entries)
    }

    /** True when [text] is the canonical text of a UUID (`UUID.fromString(x).toString() == x`). Never throws. */
    fun canonicalUuid(text: String?): Boolean = text != null && runCatching { UUID.fromString(text).toString() == text }.getOrDefault(false)

    /** `pipeline.promotion.sender_outdated` (row 3): no details. */
    fun senderOutdated(): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED,
            "This push comes from an older sender that does not promote in steps. Upgrade the sending server to this " +
                "version, then press Promote again. Nothing was saved.",
        )

    /** `pipeline.promotion.step_malformed` with [reason] and exactly the [members] the row names. */
    fun malformed(
        reason: String,
        vararg members: Pair<String, Any?>,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED,
            "The push is not one step the receiver can read (${reason.replace('_', ' ')}). Nothing was saved.",
            linkedMapOf<String, Any?>("reason" to reason).apply { members.forEach { (k, v) -> put(k, v) } },
        )

    /** The six arms with their entries, in §A's table order. */
    private fun armsOf(batch: PromotionWire.Batch): List<Pair<String, List<Any>>> =
        listOf(
            "templates" to batch.templates,
            "parameter_sets" to batch.parameterSets,
            "pipelines" to batch.pipelines,
            "visualizations" to batch.visualizations,
            "dashboards" to batch.dashboards,
            ENDPOINTS to batch.endpoints,
        )

    /** Rows 8, 9 and 10 for one entry. */
    @Suppress("ThrowsCount") // each row of the table of answers (§C) is its own refusal, tested in the table's order
    private fun entryOf(
        arm: String,
        index: Int,
        raw: Any,
    ): Entry {
        val path = "$arm[$index]"
        val node = raw as? ObjectNode
        val id = node?.get("id")?.takeIf { it.isTextual && it.asText().isNotEmpty() }?.asText()
        if (node == null || id == null) throw malformed(REASON_IDENTITY_MISSING, "arm" to arm, "path" to "$path.id")
        val version =
            node.get("version")?.takeIf { positiveInt(it) }?.intValue()
                ?: throw malformed(REASON_VERSION_MISSING, "arm" to arm, "path" to "$path.version")
        val pinsNode = node.get("pins")
        if (pinsNode == null || !pinsNode.isArray) throw malformed(REASON_PINS_MISSING, "arm" to arm, "path" to "$path.pins")
        val pins = ArrayList<PlannedPin>()
        pinsNode.forEachIndexed { pinIndex, row -> pins += pinOf(arm, "$path.pins[$pinIndex]", row, pins) }
        val body = node.deepCopy().apply { remove("pins") }
        return Entry(index, id, version, pins, body)
    }

    /** An integer of 1 or more that fits an `Int`. */
    private fun positiveInt(node: JsonNode): Boolean = node.isIntegralNumber && node.canConvertToInt() && node.intValue() >= 1

    /** Row 10's rules for one `pins` row; [earlier] are the entry's rows before it. */
    @Suppress("ThrowsCount") // each row of the table of answers (§C) is its own refusal, tested in the table's order
    private fun pinOf(
        arm: String,
        path: String,
        row: JsonNode,
        earlier: List<PlannedPin>,
    ): PlannedPin {
        val invalid = { at: String -> malformed(REASON_PINS_INVALID, "arm" to arm, "path" to at) }
        if (!row.isObject) throw invalid(path)
        PIN_MEMBERS.forEach { member ->
            val value = row.get(member) ?: throw invalid("$path.$member")
            val ok =
                if (member == "version") {
                    value.isIntegralNumber && value.canConvertToInt() && value.intValue() >= 1
                } else {
                    value.isTextual && value.asText().isNotEmpty()
                }
            if (!ok) throw invalid("$path.$member")
        }
        val family =
            PromotionFamilies.RANKED.firstOrNull { it.wire == row.get("family").asText() } ?: throw invalid("$path.family")
        val pin =
            PlannedPin(
                family,
                row.get("key").asText(),
                row.get("version").intValue(),
                row.get("id").asText(),
                row.get("body_hash").asText(),
            )
        if (earlier.any { it.family == pin.family && it.key == pin.key && it.version == pin.version }) throw invalid(path)
        return pin
    }

    /**
     * Row 11 — a step of two or more ids passes only when every id reaches every other along the edges its own `pins`
     * draw: an entry's id → a pinned id, when the row's family is the arm's and the step carries that id AT that version.
     */
    private fun checkTied(
        family: FamilyKey,
        arm: String,
        entries: List<Entry>,
    ) {
        if (!tied(family, entries.map { it.id to it.version }.toSet(), entries.map { entry -> entry.id to entry.pins })) {
            throw malformed(REASON_OBJECTS_NOT_TIED, "arm" to arm)
        }
    }

    /**
     * The tie rule, over [carried] (the step's (id, version) pairs) and the rows that COUNT, per entry id. Shared with the
     * receiver's second count under the guard (R7.4 (iv)), which hands in only verified rows. One id is always tied.
     */
    fun tied(
        family: FamilyKey,
        carried: Set<Pair<String, Int>>,
        rows: List<Pair<String, List<PlannedPin>>>,
    ): Boolean {
        val ids = carried.map { it.first }.distinct()
        if (ids.size < 2) return true
        val edges = HashMap<String, MutableSet<String>>()
        rows.forEach { (from, pins) ->
            pins
                .filter { it.family == family && (it.id to it.version) in carried && it.id != from }
                .forEach { edges.getOrPut(from) { HashSet() } += it.id }
        }
        return ids.all { start -> reach(start, edges).containsAll(ids) }
    }

    private fun reach(
        start: String,
        edges: Map<String, Set<String>>,
    ): Set<String> {
        val seen = linkedSetOf(start)
        val queue = ArrayDeque(listOf(start))
        while (queue.isNotEmpty()) {
            edges[queue.removeFirst()].orEmpty().forEach { if (seen.add(it)) queue.addLast(it) }
        }
        return seen
    }

    /** Row 12 — the versions of one id strictly ascend along the arm. */
    private fun checkAscending(
        arm: String,
        entries: List<Entry>,
    ) {
        val last = HashMap<String, Int>()
        entries.forEach { entry ->
            val before = last[entry.id]
            if (before != null && entry.version <= before) throw malformed(REASON_VERSIONS_NOT_ASCENDING, "arm" to arm)
            last[entry.id] = entry.version
        }
    }
}
