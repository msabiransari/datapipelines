package co.datapipelines.visualization

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * Judges a visualization's `config` against its renderer's house schema (the spec's §3.1, §11.3 step 1):
 * [RendererConfigValidators.default] owns the `table` and `kpi` schemas (ours — Dashboards §2.1.2). A `chart`
 * document is judged as a WHOLE body by [ChartDocumentRules] (design record 2026-11-06 §4.4), so this port answers
 * no problems for it. What passes is stored verbatim.
 */
fun interface RendererConfigValidator {
    /** Every problem of [config] for [kind]; a path is relative to `config` (`data[0].type`). */
    fun validate(
        kind: RendererKind,
        config: ObjectNode,
    ): List<ConfigProblem>
}

/** One schema problem inside `config`: where, why (`details.reason`), and a message safe to return to the caller. */
data class ConfigProblem(
    val path: String,
    val reason: String,
    val message: String,
)

/** The module's renderer schemas — the production [RendererConfigValidator]. */
object RendererConfigValidators {
    val TABLE_KEYS: Set<String> = setOf("columns", "page_size")
    val TABLE_COLUMN_KEYS: Set<String> = setOf("label", "values", "format", "align")
    val TABLE_FORMATS: List<String> = listOf("text", "number", "integer", "percent", "date", "datetime")
    val TABLE_ALIGNMENTS: List<String> = listOf("left", "center", "right")
    val KPI_KEYS: Set<String> = setOf("value", "format", "unit", "comparison")
    val KPI_COMPARISON_KEYS: Set<String> = setOf("label", "value")
    val KPI_FORMATS: List<String> = listOf("number", "integer", "percent", "currency")

    /** A table shows at most this many columns and pages at most this many rows (the schema's own bounds). */
    const val MAX_TABLE_COLUMNS = 64
    const val MAX_PAGE_SIZE = 1_000
    const val MAX_LABEL_CHARS = 120
    const val MAX_UNIT_CHARS = 16

    /**
     * The production validator: the house `table` and `kpi` schemas; `chart` is a document-level kind
     * ([ChartDocumentRules]) and a reserved kind has no schema (the validator refuses it first).
     */
    fun default(): RendererConfigValidator =
        RendererConfigValidator { kind, config ->
            val problems = mutableListOf<ConfigProblem>()
            when (kind) {
                RendererKind.TABLE -> table(config, problems)
                RendererKind.KPI -> kpi(config, problems)
                RendererKind.CHART, RendererKind.HTML, RendererKind.SVG -> Unit
            }
            problems
        }

    private fun table(
        config: ObjectNode,
        problems: MutableList<ConfigProblem>,
    ) {
        unknownKeys(config, TABLE_KEYS, "", problems)
        val columns = config.get("columns")
        when {
            columns == null || !columns.isArray || columns.isEmpty -> {
                problems += ConfigProblem("columns", "columns_missing", "A table config needs a non-empty columns array.")
            }

            columns.size() > MAX_TABLE_COLUMNS -> {
                problems += ConfigProblem("columns", "too_many_columns", "At most $MAX_TABLE_COLUMNS columns.")
            }

            else -> {
                columns.forEachIndexed { index, column -> tableColumn(column, "columns[$index]", problems) }
            }
        }
        config.get("page_size")?.let { size ->
            if (!size.canConvertToInt() || !size.isIntegralNumber || size.asInt() !in 1..MAX_PAGE_SIZE) {
                problems += ConfigProblem("page_size", "out_of_range", "page_size is an integer 1..$MAX_PAGE_SIZE.")
            }
        }
    }

    private fun tableColumn(
        column: JsonNode,
        path: String,
        problems: MutableList<ConfigProblem>,
    ) {
        if (!column.isObject) {
            problems += ConfigProblem(path, "wrong_type", "A table column is an object.")
            return
        }
        unknownKeys(column, TABLE_COLUMN_KEYS, path, problems)
        label(column.get("label"), "$path.label", required = true, problems)
        if (!column.has("values")) problems += ConfigProblem("$path.values", "missing", "A column's values is the path a binding fills.")
        literal(column.get("format"), "$path.format", TABLE_FORMATS, problems)
        literal(column.get("align"), "$path.align", TABLE_ALIGNMENTS, problems)
    }

    private fun kpi(
        config: ObjectNode,
        problems: MutableList<ConfigProblem>,
    ) {
        unknownKeys(config, KPI_KEYS, "", problems)
        if (!config.has("value")) problems += ConfigProblem("value", "missing", "A KPI's value is the path a binding fills.")
        kpiFormat(config.get("format"), problems)
        config.get("unit")?.let { unit ->
            if (!unit.isTextual || unit.asText().length > MAX_UNIT_CHARS) {
                problems += ConfigProblem("unit", "wrong_type", "unit is a string of at most $MAX_UNIT_CHARS characters.")
            }
        }
        config.get("comparison")?.let { comparison ->
            if (!comparison.isObject) {
                problems += ConfigProblem("comparison", "wrong_type", "comparison is an object.")
            } else {
                unknownKeys(comparison, KPI_COMPARISON_KEYS, "comparison", problems)
                label(comparison.get("label"), "comparison.label", required = false, problems)
            }
        }
    }

    /**
     * A KPI's `format`: one of [KPI_FORMATS] (the bare `currency` among them — it keeps meaning US dollars, D3),
     * or `currency(XXX)` with three capital letters naming a code [ChartSaveRules.CURRENCIES] knows (D1, D2). An
     * unknown code is refused at the `format` path naming the code, in the validator's `literal` form.
     */
    private fun kpiFormat(
        node: JsonNode?,
        problems: MutableList<ConfigProblem>,
    ) {
        if (node == null) return
        val text = if (node.isTextual) node.asText() else null
        if (text != null && text in KPI_FORMATS) return
        val code =
            text
                ?.let { ChartSaveRules.CURRENCY.matchEntire(it) }
                ?.groupValues
                ?.get(1)
        if (code != null) {
            if (code !in ChartSaveRules.CURRENCIES) {
                problems += ConfigProblem("format", "not_allowed", "The currency code '$code' is not an ISO 4217 code this server knows.")
            }
            return
        }
        problems += ConfigProblem("format", "not_allowed", "'format' is one of $KPI_FORMATS, or currency(XXX) with a known ISO 4217 code.")
    }

    private fun label(
        node: JsonNode?,
        path: String,
        required: Boolean,
        problems: MutableList<ConfigProblem>,
    ) {
        when {
            node == null -> {
                if (required) problems += ConfigProblem(path, "missing", "'$path' is required.")
            }

            !node.isTextual || node.asText().isBlank() || node.asText().length > MAX_LABEL_CHARS -> {
                problems += ConfigProblem(path, "wrong_type", "'$path' is a non-blank string of at most $MAX_LABEL_CHARS characters.")
            }
        }
    }

    private fun literal(
        node: JsonNode?,
        path: String,
        allowed: List<String>,
        problems: MutableList<ConfigProblem>,
    ) {
        if (node != null && (!node.isTextual || node.asText() !in allowed)) {
            problems += ConfigProblem(path, "not_allowed", "'$path' is one of $allowed.")
        }
    }

    private fun unknownKeys(
        node: JsonNode,
        allowed: Set<String>,
        path: String,
        problems: MutableList<ConfigProblem>,
    ) {
        node.fieldNames().forEach { key ->
            if (key !in allowed) {
                problems +=
                    ConfigProblem(
                        JsonScan.join(path, key),
                        "unknown_key",
                        "'${key.safeEcho()}' is not a key here; allowed: ${allowed.sorted()}.",
                    )
            }
        }
    }
}
