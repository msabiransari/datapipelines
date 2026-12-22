package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode

/**
 * Renders the setting tables and example lists of `docs/configuration.md` between their markers, and leaves every other
 * line as it is. The same catalog and document always give the same text.
 *
 * A marker is a Markdown link definition, which no renderer shows. The browser documentation prints an HTML comment as text.
 */
object SettingsReferenceRenderer {
    private val MARKER = Regex("""^\[//]: # \(settings ([a-z0-9-]+) (begin|end)\)$""")

    fun beginMarker(id: String): String = "[//]: # (settings $id begin)"

    fun endMarker(id: String): String = "[//]: # (settings $id end)"

    /** [document] with each marked section replaced. Throws when its markers do not match the catalog's tables one to one. */
    fun render(
        catalog: SettingsCatalog,
        document: String,
    ): String {
        val lines = document.split("\n")
        val markers = lines.mapIndexedNotNull { index, line -> MARKER.find(line)?.let { index to line } }
        val expected = catalog.reference.flatMap { listOf(beginMarker(it.id), endMarker(it.id)) }
        if (markers.map { it.second } != expected) throw unmatched(markers.map { it.second }, expected)
        val output = mutableListOf<String>()
        var next = 0
        catalog.reference.forEachIndexed { index, table ->
            output += lines.subList(next, markers[2 * index].first + 1)
            output += section(catalog, table)
            next = markers[2 * index + 1].first
        }
        output += lines.subList(next, lines.size)
        return output.joinToString("\n")
    }

    private fun unmatched(
        found: List<String>,
        expected: List<String>,
    ): SettingsCatalogException {
        val at = expected.zip(found).indexOfFirst { (a, b) -> a != b }.takeIf { it >= 0 } ?: minOf(found.size, expected.size)
        val detail = "marker ${at + 1} should be `${expected.getOrNull(at) ?: "absent"}` but is `${found.getOrNull(at) ?: "absent"}`"
        return SettingsCatalogException(listOf(CatalogProblem(CatalogProblem.Code.INVALID_LAYOUT, "the manual", detail)))
    }

    private fun section(
        catalog: SettingsCatalog,
        table: ReferenceTable,
    ): List<String> {
        val settings = table.keys.map { checkNotNull(catalog.find(it)).definition }
        return listOf("", row(table.headers), "|" + "---|".repeat(table.columns.size)) +
            settings.map { setting -> row(table.columns.map { cell(it, setting, table.cells[setting.key].orEmpty()) }) } +
            listOf("", "Examples and how to change these settings:", "") +
            settings.map(::item) + ""
    }

    private fun row(cells: List<String>): String = cells.joinToString(" | ", prefix = "| ", postfix = " |")

    private fun cell(
        column: ReferenceColumn,
        setting: SettingDefinition,
        reworded: Map<ReferenceColumn, String>,
    ): String {
        val text =
            reworded[column] ?: when (column) {
                ReferenceColumn.KEY -> "`${setting.key}`"
                ReferenceColumn.ENVIRONMENT -> setting.aliases.joinToString(" or ") { "`$it`" }
                ReferenceColumn.DEFAULT -> defaultText(setting.shape.default)
                ReferenceColumn.DESCRIPTION -> setting.help.description
            }
        return text.replace("|", "\\|")
    }

    private fun defaultText(default: SettingDefault): String =
        when (default) {
            SettingDefault.Required -> {
                "(required)"
            }

            SettingDefault.Absent -> {
                "(none)"
            }

            is SettingDefault.Literal -> {
                plain(default.value).let { if (it.isEmpty()) "(empty)" else "`$it`" }
            }

            is SettingDefault.Derived -> {
                default.rule
            }

            is SettingDefault.Profile -> {
                default.profiles.entries.joinToString("; ") { (name, value) -> "${defaultText(value)} (`$name`)" }
            }
        }

    private fun item(setting: SettingDefinition): String {
        val help = setting.help
        val unit =
            setting.shape.unit
                ?.let { " $it" }
                .orEmpty()
        val risk = help.risk?.let { " Risk: $it" }.orEmpty()
        val change = setting.change.instructions ?: "Edit it under Configuration."
        return "- `${setting.key}`: for example `${plain(help.example)}`$unit. ${help.exampleHelp}$risk To change it: $change"
    }

    private fun plain(value: JsonNode): String =
        when {
            value.isObject -> value.properties().joinToString(", ", "{", "}") { (key, item) -> "$key: ${plain(item)}" }
            value.isArray -> value.joinToString(", ", "[", "]") { plain(it) }
            value.isBigDecimal -> value.decimalValue().toPlainString()
            else -> value.asText()
        }
}
