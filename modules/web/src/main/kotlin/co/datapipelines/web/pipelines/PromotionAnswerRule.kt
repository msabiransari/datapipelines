package co.datapipelines.web.pipelines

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
 */
object PromotionAnswerRule {
    private val OUTCOMES = setOf(PromotionWire.AppliedOutcome.ADDED, PromotionWire.AppliedOutcome.UNCHANGED)

    fun accepts(
        sent: PromotionWire.Batch,
        data: JsonNode,
    ): Boolean {
        val arms = armsOf(sent)
        val filled = arms.filter { it.second.isNotEmpty() }
        if (filled.size != 1) return false
        val (arm, entries) = filled.single()
        val family = PromotionFamilies.RANKED.single { PromotionFamilies.arm(it) == arm }
        return countsMatch(data, arms) && objectsMatch(data.get("objects"), family.wire, entries)
    }

    private fun armsOf(sent: PromotionWire.Batch): List<Pair<String, List<JsonNode>>> =
        listOf(
            "templates" to sent.templates,
            "parameter_sets" to sent.parameterSets,
            "pipelines" to sent.pipelines,
            "visualizations" to sent.visualizations,
            "dashboards" to sent.dashboards,
        )

    private fun countsMatch(
        data: JsonNode,
        arms: List<Pair<String, List<JsonNode>>>,
    ): Boolean {
        val endpoints = data.get("endpoints")
        if (endpoints == null || !endpoints.isIntegralNumber || endpoints.asLong() != 0L) return false
        return arms.all { (arm, entries) ->
            val count = data.get(arm)
            count != null && count.isIntegralNumber && count.asLong() == entries.size.toLong()
        }
    }

    private fun objectsMatch(
        objects: JsonNode?,
        family: String,
        entries: List<JsonNode>,
    ): Boolean {
        if (objects == null || !objects.isArray) return false
        val byObject = entries.groupBy { it.path("id").asText() }
        if (objects.size() != byObject.size) return false
        return byObject.entries.withIndex().all { (index, sent) ->
            rowMatches(objects.get(index), family, sent.key, sent.value.map { it.path("version").asInt() })
        }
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
