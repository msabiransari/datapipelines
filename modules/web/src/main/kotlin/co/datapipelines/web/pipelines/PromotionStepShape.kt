package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GroupingPolicy
import co.datapipelines.dependencies.PromotableFamilyDescriptor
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
 *
 * level 2 — the `endpoints` arm is read the same way: an API entry is a node, named by `path` and `method` and
 * carrying no `id`, so its rows are 8 (the route), 9 (`version`), 10 (exactly ONE `pins` row, of family `pipeline`) and
 * 10a (the five members of the release, [REASON_ENTRY_INVALID]), entry by entry; then row 11 (more than one route is
 * refused whole: an API pins no API, so two are never tied) and row 12. The entry's [Entry.id] is the route key
 * ([EndpointRouteKey.of]). Nothing here parses a path: a path that is a string but not the canonical spelling is the
 * receiver's refusal, after the workspace.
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

    /** level 2 — row 10a: a member of an API entry is absent, a JSON `null`, or of another type or range than §A gives. */
    const val REASON_ENTRY_INVALID = "entry_invalid"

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
        val family = PromotionFamilies.ALL.single { PromotionFamilies.arm(it) == arm }
        val entries =
            filled.single().second.mapIndexed { index, node ->
                if (arm == ENDPOINTS) endpointEntryOf(index, node) else entryOf(arm, index, node)
            }
        if (arm == ENDPOINTS) checkOneRoute(entries) else checkTied(family, arm, entries)
        checkAscending(arm, entries)
        return Step(family, arm, runId, entries)
    }

    /**
     * The same rows for a family-keyed step of any registered family: a canonical run id, at least one entry, one format, no
     * pin named twice, objects a single-object family never groups and a grouping family ties, versions strictly ascending.
     * Answers the step's object ids, in the order of each one's first entry.
     */
    @Suppress("ThrowsCount") // each row is its own refusal, in the legacy table's order
    fun checkGeneric(
        step: GenericPromotionStep,
        descriptor: PromotableFamilyDescriptor,
    ): List<String> {
        val arm = descriptor.key.wire
        if (!canonicalUuid(step.runId)) throw malformed(REASON_RUN_ID_INVALID)
        if (step.entries.isEmpty()) throw malformed(REASON_NO_ENTRY)
        step.entries.forEachIndexed { index, entry ->
            if (entry.version < 1) throw malformed(REASON_VERSION_MISSING, "arm" to arm, "path" to "$arm[$index].version")
            val distinct = entry.pins.distinctBy { Triple(it.family, it.key, it.version) }.size
            if (distinct != entry.pins.size) throw malformed(REASON_PINS_INVALID, "arm" to arm, "path" to "$arm[$index].pins")
            if (entry.formatVersion != step.formatVersion) {
                throw malformed(REASON_ENTRY_INVALID, "arm" to arm, "path" to "$arm[$index].format_version")
            }
        }
        val ids = step.entries.map { it.legacyId }.distinct()
        val tied =
            descriptor.groupingPolicy != GroupingPolicy.SINGLE_OBJECT &&
                tied(step.family, step.entries.map { it.legacyId to it.version }.toSet(), step.entries.map { it.legacyId to it.pins })
        if (ids.size > 1 && !tied) throw malformed(REASON_OBJECTS_NOT_TIED, "arm" to arm)
        val ascending =
            step.entries
                .groupBy { it.legacyId }
                .values
                .all { it.zipWithNext().all { (a, b) -> a.version < b.version } }
        if (!ascending) throw malformed(REASON_VERSIONS_NOT_ASCENDING, "arm" to arm)
        return ids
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

    /**
     * level 2 — rows 8, 9, 10 and 10a for one API entry, in that order. The integers are read on the JSON node, BEFORE any
     * narrowing: an integral number in the member's range, so 4294967297 is never read as 1.
     */
    @Suppress("ThrowsCount", "CyclomaticComplexMethod") // each row of §A's table is its own refusal, in the table's order
    private fun endpointEntryOf(
        index: Int,
        raw: Any,
    ): Entry {
        val path = "$ENDPOINTS[$index]"
        val node = raw as? ObjectNode
        val routePath = node?.get("path")?.takeIf { it.isTextual && it.asText().isNotEmpty() }?.asText()
        if (node == null || routePath == null) throw malformed(REASON_IDENTITY_MISSING, "arm" to ENDPOINTS, "path" to "$path.path")
        val method =
            node.get("method")?.takeIf { it.isTextual }?.let { EndpointMethod.of(it.asText()) }
                ?: throw malformed(REASON_IDENTITY_MISSING, "arm" to ENDPOINTS, "path" to "$path.method")
        val version =
            node.get("version")?.takeIf { positiveInt(it) }?.intValue()
                ?: throw malformed(REASON_VERSION_MISSING, "arm" to ENDPOINTS, "path" to "$path.version")
        val pinsNode = node.get("pins") ?: throw malformed(REASON_PINS_MISSING, "arm" to ENDPOINTS, "path" to "$path.pins")
        if (!pinsNode.isArray || pinsNode.size() != 1) {
            throw malformed(REASON_PINS_INVALID, "arm" to ENDPOINTS, "path" to "$path.pins")
        }
        val pin = pinOf(ENDPOINTS, "$path.pins[0]", pinsNode.get(0), emptyList())
        if (pin.family != FamilyKey.PIPELINE) {
            throw malformed(REASON_PINS_INVALID, "arm" to ENDPOINTS, "path" to "$path.pins[0].family")
        }
        ENDPOINT_MEMBERS.firstOrNull { (member, valid) -> node.get(member)?.let(valid) != true }?.let { (member, _) ->
            throw malformed(REASON_ENTRY_INVALID, "arm" to ENDPOINTS, "path" to "$path.$member")
        }
        val body = node.deepCopy().apply { remove("pins") }
        return Entry(index, EndpointRouteKey.of(method, routePath), version, listOf(pin), body)
    }

    /**
     * level 2 — row 11 for the `endpoints` arm: the entries name ONE route, their (`path`, `method`) pairs equal byte for
     * byte. Two routes in one step are refused whole (R10): an API pins no API, so two are never tied.
     */
    private fun checkOneRoute(entries: List<Entry>) {
        if (entries.map { it.id }.distinct().size > 1) throw malformed(REASON_OBJECTS_NOT_TIED, "arm" to ENDPOINTS)
    }

    /** An integral JSON number in [min] to [Int.MAX_VALUE], tested before any conversion to an `Int`. */
    private fun intFrom(
        node: JsonNode,
        min: Int,
    ): Boolean = node.isIntegralNumber && node.canConvertToInt() && node.intValue() >= min

    /** Row 10a's five members, in §A's table order, each with its test on the node. */
    private val ENDPOINT_MEMBERS: List<Pair<String, (JsonNode) -> Boolean>> =
        listOf(
            "body_hash" to { it.isTextual },
            "pipeline" to { it.isTextual && it.asText().isNotBlank() },
            "pipeline_version" to { intFrom(it, 1) },
            "timeout_seconds" to { intFrom(it, Int.MIN_VALUE) },
            "description" to { it.isTextual },
        )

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
