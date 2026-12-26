package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogProblem.Code
import com.fasterxml.jackson.databind.JsonNode

/** The manual shows every setting in exactly one table, and a reworded cell still states the typed default. */
internal object ReferenceLayoutRules {
    fun check(
        tables: List<ReferenceTable>,
        settings: Map<String, SettingDefinition>,
    ): List<CatalogProblem> {
        if (tables.isEmpty()) return emptyList()
        val placed = tables.flatMap { it.keys }
        return tables.flatMap { table(it, settings) } +
            tables
                .groupBy { it.id }
                .filterValues { it.size > 1 }
                .keys
                .map { invalid("table $it", "its `id` is used twice") } +
            placed
                .groupBy { it }
                .filterValues { it.size > 1 }
                .keys
                .map { invalid(it, "it has more than one row") } +
            (settings.keys - placed.toSet()).map { invalid(it, "it has no row in any table") }
    }

    private fun table(
        table: ReferenceTable,
        settings: Map<String, SettingDefinition>,
    ): List<CatalogProblem> {
        val where = "table ${table.id}"
        val shape =
            listOfNotNull(
                "it needs one header for each column".takeIf { table.headers.size != table.columns.size },
                "a header contains a cell separator".takeIf { table.headers.any { '|' in it } },
                "its first column is not the key".takeIf { table.columns.firstOrNull() != ReferenceColumn.KEY },
                "it has no description column".takeIf { ReferenceColumn.DESCRIPTION !in table.columns },
                "it has no rows".takeIf { table.keys.isEmpty() },
            ).map { invalid(where, it) }
        val unknown =
            table.keys.filter { it !in settings }.map {
                CatalogProblem(Code.UNRESOLVED_REFERENCE, where, "`$it` is not a setting of this catalog")
            }
        val cells = table.cells.flatMap { (key, cells) -> cells(table, key, cells, settings[key]) }
        return shape + unknown + cells
    }

    private fun cells(
        table: ReferenceTable,
        key: String,
        cells: Map<ReferenceColumn, String>,
        setting: SettingDefinition?,
    ): List<CatalogProblem> {
        if (setting == null || key !in table.keys) {
            return listOf(invalid("table ${table.id}", "`cells` names a row the table does not have"))
        }
        val stray = (cells.keys - table.columns.toSet()).map { invalid(key, "`cells` fills a `${it.wire}` column its table lacks") }
        val wrong = cells[ReferenceColumn.DEFAULT]?.takeUnless { states(it, setting.shape.default) }
        return stray + listOfNotNull(wrong?.let { invalid(key, "its `default` cell does not state the typed default") })
    }

    /** Whether [cell] mentions every value of [default], or says it is empty or not set. Required and derived defaults are prose. */
    private fun states(
        cell: String,
        default: SettingDefault,
    ): Boolean =
        when (default) {
            SettingDefault.Absent -> "unset" in cell || "none" in cell
            is SettingDefault.Literal -> leaves(default.value).all { if (it.isEmpty()) "empty" in cell else word(it) in cell }
            is SettingDefault.Profile -> states(cell, default.profiles.getValue(SettingDefault.FALLBACK))
            SettingDefault.Required, is SettingDefault.Derived -> true
        }

    private fun word(value: String) = Regex("""(?<![\w.-])${Regex.escape(value)}(?![\w.-])""")

    private fun leaves(value: JsonNode): List<String> = if (value.isValueNode) listOf(value.asText()) else value.flatMap(::leaves)

    private fun invalid(
        where: String,
        detail: String,
    ) = CatalogProblem(Code.INVALID_LAYOUT, where, detail)
}
