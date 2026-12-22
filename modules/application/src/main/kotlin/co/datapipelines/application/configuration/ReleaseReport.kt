package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * What an installation would do with the shipped releases. [ReportedChange.input] and [ReportedChange.proposed] hold only
 * typed values of settings that are not secret. A null value says nothing by itself: [errors] says what was refused.
 */
class ReleaseReport internal constructor(
    val mode: ReleaseMode,
    /** By key and then version. */
    val changes: List<ReportedChange>,
    /** By key, those without one first, and then reason. */
    val errors: List<ReportedError>,
) {
    /** One compact line. Every null is written. */
    fun json(): String {
        val root = JsonNodeFactory.instance.objectNode().put("mode", mode.wire)
        val rows = root.putArray("changes")
        changes.forEach { it.writeTo(rows.addObject()) }
        val refusals = root.putArray("errors")
        errors.forEach { refusals.addObject().put("key", it.key).put("reason", it.reason.wire) }
        return root.toString()
    }

    private fun ReportedChange.writeTo(row: ObjectNode) {
        row.put("key", key).put("version", version).put("policy", policy.wire)
        row.replace("input", input ?: row.nullNode())
        row.replace("proposed", proposed ?: row.nullNode())
    }
}

class ReportedChange internal constructor(
    val key: String,
    val version: Int,
    val policy: SettingPolicy,
    /** The saved head value, or the deployment input that passed the checks of this step's definition. */
    val input: JsonNode?,
    /** The checked target after this step. */
    val proposed: JsonNode?,
)

data class ReportedError(
    val key: String?,
    val reason: ConfigurationReason,
)
