package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.dependencies.FamilyKey
import com.fasterxml.jackson.databind.JsonNode

/**
 * #523 (§C, "A 2xx is an answer only when") — whether a 2xx's `data` is the answer to the step that was SENT. A
 * well-formed answer that belongs to another step is not this step's answer: the runner calls it `unknown`.
 *
 * The rule, all of it: `objects` an array with exactly one row per object sent, in the order of each object's first
 * entry, each row's `family` and `id` the sent ones; in every row `object_created` a JSON boolean, the member
 * `serving_version` PRESENT and an integer of 1 or more or JSON `null`, and `outcomes` an array with exactly one row per
 * entry sent for that object, in the same order, each `version` the entry's and each `outcome` `added` or `unchanged`;
 * the six counts integers, the step's arm equal to the number of entries sent and the other five 0.
 *
 * level 2 — an API step is the sixth arm: its `endpoints` count is the entries sent, its ONE `objects` row is matched by the
 * route key compared as a string, and `callable_keys` and `bound_nodes` stand beside `objects`, both present and integers
 * of 0 or more when that row's `object_created` is true, both absent when it is false. Every other step answers neither.
 */
object PromotionAnswerRule {
    private val OUTCOMES = setOf(PromotionWire.AppliedOutcome.ADDED, PromotionWire.AppliedOutcome.UNCHANGED)
    private val NUMBERS = listOf("callable_keys", "bound_nodes")

    fun accepts(
        sent: PromotionWire.Batch,
        data: JsonNode,
    ): Boolean {
        val arms = armsOf(sent)
        val filled = arms.filter { it.second.isNotEmpty() }
        if (filled.size != 1) return false
        val (arm, entries) = filled.single()
        val family = PromotionFamilies.ALL.single { PromotionFamilies.arm(it) == arm }
        return countsMatch(data, arms) &&
            objectsMatch(data.get("objects"), family.wire, entries) &&
            numbersMatch(data, family == FamilyKey.API_ENDPOINT)
    }

    /**
     * level 2 (R9) — the two numbers: for an API step both present, integers of 0 or more, exactly when its one row says
     * `object_created` true; for every other step both absent.
     */
    private fun numbersMatch(
        data: JsonNode,
        api: Boolean,
    ): Boolean {
        val created =
            api &&
                data
                    .path("objects")
                    .path(0)
                    .path("object_created")
                    .booleanValue()
        return NUMBERS.all { member ->
            val value = data.get(member)
            if (created) value != null && intAtLeast(value, 0) else value == null
        }
    }

    private fun armsOf(sent: PromotionWire.Batch): List<Pair<String, List<JsonNode>>> =
        listOf(
            "templates" to sent.templates,
            "parameter_sets" to sent.parameterSets,
            "pipelines" to sent.pipelines,
            "visualizations" to sent.visualizations,
            "dashboards" to sent.dashboards,
            "endpoints" to sent.endpoints,
        )

    private fun countsMatch(
        data: JsonNode,
        arms: List<Pair<String, List<JsonNode>>>,
    ): Boolean =
        arms.all { (arm, entries) ->
            val count = data.get(arm)
            count != null && count.isIntegralNumber && count.canConvertToInt() && count.intValue() == entries.size
        }

    private fun objectsMatch(
        objects: JsonNode?,
        family: String,
        entries: List<JsonNode>,
    ): Boolean {
        if (objects == null || !objects.isArray) return false
        val byObject = entries.groupBy(::idOf)
        if (objects.size() != byObject.size) return false
        return byObject.entries.withIndex().all { (index, sent) ->
            rowMatches(objects.get(index), family, sent.key, sent.value.map { it.path("version").asInt() })
        }
    }

    /** An entry's object id: its `id`, or for an API entry (no `id` member) its route key. */
    private fun idOf(entry: JsonNode): String {
        if (entry.has("id")) return entry.path("id").asText()
        val method = EndpointMethod.of(entry.path("method").asText()) ?: return ""
        return EndpointRouteKey.of(method, entry.path("path").asText())
    }

    private fun rowMatches(
        row: JsonNode,
        family: String,
        id: String,
        versions: List<Int>,
    ): Boolean =
        row.isObject &&
            textIs(row.path("family"), family) &&
            textIs(row.path("id"), id) &&
            row.path("object_created").isBoolean &&
            servingWellFormed(row.get("serving_version")) &&
            outcomesMatch(row.get("outcomes"), versions)

    private fun textIs(
        node: JsonNode,
        expected: String,
    ): Boolean = node.isTextual && node.asText() == expected

    /** The member PRESENT, and JSON `null` or an integer of 1 or more. */
    private fun servingWellFormed(serving: JsonNode?): Boolean = serving != null && (serving.isNull || intAtLeast(serving, 1))

    private fun intAtLeast(
        node: JsonNode,
        floor: Int,
    ): Boolean = node.isIntegralNumber && node.canConvertToInt() && node.intValue() >= floor

    private fun outcomesMatch(
        outcomes: JsonNode?,
        versions: List<Int>,
    ): Boolean {
        if (outcomes == null || !outcomes.isArray || outcomes.size() != versions.size) return false
        return versions.withIndex().all { (index, version) -> outcomeMatches(outcomes.get(index), version) }
    }

    private fun outcomeMatches(
        outcome: JsonNode,
        version: Int,
    ): Boolean =
        outcome.isObject &&
            outcome.path("version").let { it.isIntegralNumber && it.canConvertToInt() && it.intValue() == version } &&
            outcome.path("outcome").let { it.isTextual && it.asText() in OUTCOMES }
}
