package co.datapipelines.mcp.docs

import co.datapipelines.application.configuration.SettingsHelpEntry

/** The installed public descriptors, grouped by category and served without splitting a setting between answers. */
internal object ConfigurationReferenceGenerator {
    private const val TITLE = "Configuration reference"
    private const val PURPOSE = "Look up a setting's examples, defaults, constraints and change instructions."
    private const val SEPARATOR = "\n\n"
    private const val WEBSITE_DOCS = "https://datapipelines.co/docs/"
    private const val CODE_SPAN = """(?<!`)(`+)(?!`)[^\n]*?(?<!`)\1(?!`)"""
    private const val DOCUMENT_TARGET = """\]\((?:(?<page>[A-Za-z0-9-]+)\.md(?<anchor>#[a-z0-9_-]+)?|(?<manual>#[a-z0-9_-]+))\)"""
    private val CODE_OR_DOC_LINK = Regex("$CODE_SPAN|$DOCUMENT_TARGET")

    fun render(fields: List<Map<String, Any>>): Doc {
        val categories = fields.map(::SettingsHelpEntry).groupBy(SettingsHelpEntry::category)
        val entries = categories.mapValues { (_, settings) -> settings.map(::entry) }
        val markdown =
            buildString {
                appendLine("# $TITLE")
                appendLine()
                appendLine(PURPOSE)
                entries.forEach { (category, settings) ->
                    appendLine()
                    appendLine("## ${documentationLinks(category)}")
                    appendLine()
                    appendLine(settings.joinToString(SEPARATOR))
                }
            }
        val sections = unique(MarkdownSections.cut(markdown))
        return Doc(
            name = DocSet.CONFIGURATION_NAME,
            area = DocArea.CORE,
            layer = DocLayer.REFERENCE,
            title = TITLE,
            purpose = PURPOSE,
            markdown = markdown,
            sections = sections,
            preparedParts = parts(sections, entries.values.toList()),
        )
    }

    private fun entry(setting: SettingsHelpEntry): String =
        buildString {
            appendLine("### ${setting.heading}")
            appendLine()
            for (name in setting.fieldNames) {
                if (name != "key") appendLine("- $name: ${documentationLinks(setting.display(name))}")
            }
        }.trimEnd()

    private fun documentationLinks(text: String): String =
        CODE_OR_DOC_LINK.replace(text) { link ->
            val page = link.groups["page"]?.value
            val anchor = link.groups["anchor"]?.value.orEmpty()
            val manual = link.groups["manual"]?.value
            when {
                page != null -> "]($WEBSITE_DOCS$page$anchor)"
                manual != null -> "](${WEBSITE_DOCS}configuration$manual)"
                else -> link.value
            }
        }

    private fun unique(sections: List<MarkdownSections.Section>): List<MarkdownSections.Section> {
        val reserved = sections.mapTo(mutableSetOf(), MarkdownSections.Section::id)
        val used = mutableSetOf<String>()
        return sections.map { section ->
            val base = section.id.ifBlank { "configuration" }
            if (used.add(base)) section.copy(id = base) else section.copy(id = nextId(base, reserved, used, 1))
        }
    }

    private fun parts(
        sections: List<MarkdownSections.Section>,
        categories: List<List<String>>,
    ): List<MarkdownSections.Section> {
        val reserved = sections.mapTo(mutableSetOf(), MarkdownSections.Section::id)
        val used = reserved.toMutableSet()
        return sections.zip(categories).flatMap { (section, entries) ->
            val heading = "## ${section.title}$SEPARATOR"
            pack(heading, entries).mapIndexed { index, body ->
                val id = if (index == 0) section.id else nextId(section.id, reserved, used, index + 1)
                section.copy(id = id, markdown = body)
            }
        }
    }

    private fun nextId(
        base: String,
        reserved: Set<String>,
        used: MutableSet<String>,
        start: Int,
    ): String =
        generateSequence(start) { it + 1 }
            .map { "$base-$it" }
            .first { it !in reserved && used.add(it) }

    private fun pack(
        heading: String,
        entries: List<String>,
    ): List<String> =
        buildList {
            val current = StringBuilder(heading)
            for (entry in entries) {
                require(heading.length + entry.length <= DocSet.BUDGET_CHARS) {
                    "A configuration reference entry exceeds the documentation response budget."
                }
                if (current.length > heading.length && current.length + entry.length + SEPARATOR.length > DocSet.BUDGET_CHARS) {
                    add(current.toString())
                    current.clear().append(heading)
                }
                if (current.length > heading.length) current.append(SEPARATOR)
                current.append(entry)
            }
            add(current.toString().trimEnd())
        }
}
