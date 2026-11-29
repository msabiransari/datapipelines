package co.datapipelines.integration

import co.datapipelines.integration.DashboardErrorReferenceStreamTable.Member
import co.datapipelines.integration.DashboardErrorReferenceStreamTable.Observed
import co.datapipelines.integration.DashboardErrorReferenceStreamTable.Report
import co.datapipelines.integration.DashboardErrorReferenceStreamTable.Row
import com.fasterxml.jackson.databind.JsonNode

/**
 * The three checks of the stream table (record E3) that a row cannot make by looking only at the
 * frames it describes — called by [DashboardErrorReferenceStreamTable.compare]:
 *
 * - [classes]: every observed frame of E3's three failure classes — a `source_failed` frame, a
 *   `visualization_status` frame that carries a `reason`, a `refresh_completed` frame — is described
 *   by some row. A class with frames and no row fails, naming the class and its frame count.
 * - [byVariant]: a payload member written as variants (the `refresh_completed` row's `targets`, one
 *   span per outcome) is held value by value: each target against the members of ITS outcome, both
 *   ways, never pooled with targets of another outcome.
 * - [errorTargetsAgainstStatus]: an `error` target's stage and code are the ones its
 *   `visualization_status` `error` frame carried in the same refresh, matched by `refresh_id` and the
 *   target's name, never by position; and that status frame's refresh ends with the target as `error`
 *   with the same pair. The one exception is the engine's own: a refresh that ends `ABORTED` turns a
 *   target recorded as an error at stage `abort` with `pipeline.execution.aborted` into `abort`.
 */
internal object DashboardErrorReferenceTerminalTargets {
    private const val STATUS = "visualization_status"
    private const val COMPLETED = "refresh_completed"
    private const val ERROR = "error"
    private const val ABORT = "abort"
    private const val ABORTED = "ABORTED"
    private const val ABORTED_CODE = "pipeline.execution.aborted"

    private val CLASSES: List<Pair<String, (Observed) -> Boolean>> =
        listOf(
            "source_failed" to { f -> f.event == "source_failed" },
            "$STATUS with a reason" to { f -> f.event == STATUS && f.data.hasNonNull("reason") },
            COMPLETED to { f -> f.event == COMPLETED },
        )

    // ------------------------------------------------------------------ every failure frame has a row

    fun classes(
        rows: List<Row>,
        frames: List<Observed>,
        report: Report,
    ) {
        CLASSES.forEach { (name, inClass) ->
            val seen = frames.filter(inClass)
            val orphans = seen.filter { frame -> rows.none { it.describes(frame) } }
            if (orphans.isNotEmpty()) {
                report.failures +=
                    "the frame class $name: ${seen.size} frame(s) observed, ${orphans.size} described by no row of the " +
                    "stream table (the first from ${orphans.first().where})"
            }
        }
    }

    // ------------------------------------------------------------------ a target against its own outcome

    fun byVariant(
        row: Row,
        frames: List<Observed>,
        report: Report,
    ) {
        row.payload.filter { it.variants != null }.forEach { spec -> variants(row, spec, frames, report) }
    }

    private fun variants(
        row: Row,
        spec: Member,
        frames: List<Observed>,
        report: Report,
    ) {
        val variants = spec.variants.orEmpty()
        val key = requireNotNull(variants.first().discriminator) { "a variant with no discriminator: ${variants.first()}" }.name
        val counts = variants.associate { valueOf(it) to 0 }.toMutableMap()
        frames.forEach { frame ->
            val holder = frame.data.path(spec.name)
            if (!holder.isMissingNode && !holder.isObject) {
                report.failures += "${row.label()}: ${frame.where}: ${spec.name} is not an object"
            }
            holder.properties().forEach { (name, value) ->
                val seen = value.path(key).asText()
                val where = "${row.label()}: ${frame.where}: ${spec.name} '$name' ($key '$seen')"
                val variant = variants.firstOrNull { valueOf(it) == seen }
                if (variant == null) {
                    report.failures += "$where: $key '$seen' is on the wire and not in the cell"
                } else {
                    counts.merge(seen, 1, Int::plus)
                    exact(where, key, variant.variantObject?.children.orEmpty(), value, report)
                }
            }
        }
        variants.forEach { variant ->
            val n = counts.getValue(valueOf(variant))
            report.variants["${spec.name} $key ${valueOf(variant)}"] = n
            report.item(n > 0, variant.declared, "${row.label()}: ${spec.name} with $key '${valueOf(variant)}'")
        }
    }

    private fun valueOf(variant: Member): String =
        variant.discriminator
            ?.values
            .orEmpty()
            .single()

    /** The members of [node] are exactly [specs], recursively — every miss and every extra named on its own. */
    private fun exact(
        where: String,
        key: String,
        specs: List<Member>,
        node: JsonNode,
        report: Report,
    ) {
        if (!node.isObject) {
            report.failures += "$where: the cell names members, the wire sent ${node.nodeType}"
            return
        }
        node
            .properties()
            .map { it.key }
            .filter { name -> specs.none { it.name == name } }
            .forEach { report.failures += "$where: member '$it' is on the wire and its $key does not name it" }
        specs.forEach { spec -> member(where, key, spec, node.get(spec.name)?.takeUnless { it.isNull }, report) }
    }

    private fun member(
        where: String,
        key: String,
        spec: Member,
        child: JsonNode?,
        report: Report,
    ) {
        when {
            child == null -> {
                report.failures += "$where: its $key names member '${spec.name}' and the wire lacks it"
            }

            spec.children != null -> {
                exact("$where.${spec.name}", key, spec.children, child, report)
            }

            child.isObject && child.size() > 0 -> {
                report.failures += "$where.${spec.name}: the wire sent an object; the cell names no members"
            }

            spec.values != null && child.asText() !in spec.values -> {
                report.failures += "$where.${spec.name}: value '${child.asText()}' is not in the cell"
            }

            else -> {}
        }
    }

    // ------------------------------------------------------------------ an error target against its status frame

    fun errorTargetsAgainstStatus(
        frames: List<Observed>,
        report: Report,
    ) {
        val statusErrors = frames.filter { it.event == STATUS && it.data.path("state").asText() == ERROR }
        val terminals = frames.filter { it.event == COMPLETED }
        (statusErrors + terminals).filter { refreshOf(it).isBlank() }.forEach {
            report.failures += "${it.where}: a ${it.event} frame with no refresh_id — it cannot be matched to its refresh"
        }
        terminals.forEach { terminal -> terminalErrors(terminal, statusErrors, report) }
        statusErrors.forEach { status -> statusAgainstTerminal(status, terminals, report) }
    }

    private fun terminalErrors(
        terminal: Observed,
        statusErrors: List<Observed>,
        report: Report,
    ) {
        terminal.data
            .path("targets")
            .properties()
            .filter { it.value.path("outcome").asText() == ERROR }
            .forEach { (name, target) ->
                val mine = statusErrors.filter { refreshOf(it) == refreshOf(terminal) && it.data.path("name").asText() == name }
                val where = "${terminal.where}: $COMPLETED target '$name' (outcome error, ${pairOf(target)})"
                when {
                    mine.isEmpty() -> {
                        report.failures += "$where: its refresh carried no $STATUS error frame for that target"
                    }

                    mine.none { pairOf(it.data) == pairOf(target) } -> {
                        report.failures += "$where: the $STATUS error frame of the same refresh and target carried " +
                            mine.joinToString(" and ") { "(${pairOf(it.data)})" }
                    }

                    else -> {
                        report.matched++
                    }
                }
            }
    }

    private fun statusAgainstTerminal(
        status: Observed,
        terminals: List<Observed>,
        report: Report,
    ) {
        val name = status.data.path("name").asText()
        val where = "${status.where}: $STATUS error for target '$name' (${pairOf(status.data)})"
        val mine = terminals.filter { refreshOf(it) == refreshOf(status) }
        if (mine.isEmpty()) report.failures += "$where: no $COMPLETED of its refresh was observed"
        mine.forEach { terminal ->
            val target = terminal.data.path("targets").path(name)
            val outcome = target.path("outcome").asText()
            when {
                outcome == ERROR && pairOf(target) == pairOf(status.data) -> {}

                outcome == ABORT && abortRule(terminal, status) -> {
                    report.normalized++
                }

                else -> {
                    report.failures += "$where: the $COMPLETED of the same refresh gives that target outcome '$outcome' (${pairOf(target)})"
                }
            }
        }
    }

    /** The engine's one rewrite: a refresh that ends ABORTED turns the abort stage's `pipeline.execution.aborted` error into `abort`. */
    private fun abortRule(
        terminal: Observed,
        status: Observed,
    ): Boolean =
        terminal.data.path("status").asText() == ABORTED &&
            status.data.path("stage").asText() == ABORT &&
            status.data
                .path("reason")
                .path("code")
                .asText() == ABORTED_CODE

    private fun refreshOf(frame: Observed): String = frame.data.path("refresh_id").asText()

    private fun pairOf(node: JsonNode): String = "stage ${shown(node.path("stage"))}, code ${shown(node.path("reason").path("code"))}"

    private fun shown(node: JsonNode): String =
        when {
            node.isTextual -> "'${node.asText()}'"
            node.isMissingNode -> "<absent>"
            else -> node.toString()
        }
}
