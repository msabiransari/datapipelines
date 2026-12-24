package co.datapipelines.application.configuration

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
    ): String = render(catalog, SettingsProjection.of(catalog), document)

    /** Applies the release layout to a public projection, which may contain a different set of installed keys. */
    fun render(
        release: SettingsCatalog,
        fields: List<Map<String, Any>>,
        document: String,
    ): String {
        val settings = fields.map(::SettingsHelpEntry).associateBy(SettingsHelpEntry::key)
        val releaseFields = SettingsProjection.of(release).associateBy { it.getValue("key") }
        val lines = document.split("\n")
        val markers = lines.mapIndexedNotNull { index, line -> MARKER.find(line)?.let { index to line } }
        val expected = release.reference.flatMap { listOf(beginMarker(it.id), endMarker(it.id)) }
        if (markers.map { it.second } != expected) throw unmatched(markers.map { it.second }, expected)
        val output = mutableListOf<String>()
        var next = 0
        release.reference.forEachIndexed { index, table ->
            output += lines.subList(next, markers[2 * index].first + 1)
            val placed = table.keys.mapNotNull(settings::get)
            output += section(table, placed, releaseFields)
            next = markers[2 * index + 1].first
        }
        output += lines.subList(next, lines.size)
        val marked = output.joinToString("\n")
        val placedKeys = release.reference.flatMap(ReferenceTable::keys).toSet()
        val unplaced = settings.values.filterNot { it.key in placedKeys }
        if (unplaced.isEmpty()) return marked
        val separator = if (marked.endsWith("\n")) "\n" else "\n\n"
        return marked + separator + additional(unplaced)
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
        table: ReferenceTable,
        settings: List<SettingsHelpEntry>,
        releaseFields: Map<Any, Map<String, Any>>,
    ): List<String> =
        listOf("", row(table.headers), "|" + "---|".repeat(table.columns.size)) +
            settings.map { setting ->
                val release = releaseFields[setting.key].orEmpty()
                val wording = table.cells[setting.key].orEmpty()
                row(table.columns.map { column -> cell(column, setting, wording[column], release) })
            } +
            listOf("", "Examples and how to change these settings:", "") +
            settings.map(SettingsHelpEntry::exampleItem) + ""

    private fun row(cells: List<String>): String = cells.joinToString(" | ", prefix = "| ", postfix = " |")

    private fun cell(
        column: ReferenceColumn,
        setting: SettingsHelpEntry,
        wording: String?,
        release: Map<String, Any>,
    ): String {
        val text =
            when (column) {
                ReferenceColumn.KEY -> setting.heading
                ReferenceColumn.ENVIRONMENT -> setting.cell("aliases", wording, release)
                ReferenceColumn.DEFAULT -> setting.cell("default", wording, release)
                ReferenceColumn.DESCRIPTION -> setting.display("description")
            }
        return SettingsHelpEntry.tableCell(text)
    }

    private fun additional(settings: List<SettingsHelpEntry>): String =
        buildString {
            appendLine("## Additional installed settings")
            for (setting in settings) {
                appendLine()
                appendLine("### " + setting.heading)
                appendLine()
                appendLine("| Field | Definition |")
                appendLine("|---|---|")
                setting.fieldNames.forEach { name ->
                    if (name != "key") appendLine(row(listOf(name, SettingsHelpEntry.tableCell(setting.display(name)))))
                }
                appendLine()
                appendLine(setting.exampleItem())
            }
        }
}
