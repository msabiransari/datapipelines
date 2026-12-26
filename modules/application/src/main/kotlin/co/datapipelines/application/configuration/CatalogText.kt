package co.datapipelines.application.configuration

/**
 * What public catalog text may contain. It is Markdown that reaches the manual, the website and the browser documentation,
 * so it is one line without raw HTML, images, invisible characters or links outside the documentation.
 */
internal object CatalogText {
    private const val MAX_CHARS = 8_000
    private val CODE_SPAN = Regex("`[^`]*`")
    private val HTML = Regex("<[A-Za-z/!?]")
    private val LINK_TARGET = Regex("""]\(([^)]*)\)""")
    private val SAFE_TARGET = Regex("""https://[^\s<>"']+|[A-Za-z0-9-]+\.md(#[a-z0-9_-]+)?|#[a-z0-9_-]+""")
    private val PLACEHOLDER = Regex("<[a-z0-9][a-z0-9-]*>")

    /** The rule [text] breaks, or null. */
    fun problem(text: String): String? {
        val prose = CODE_SPAN.replace(text, "")
        return when {
            text.isBlank() -> "it is blank"
            text.length > MAX_CHARS -> "it is longer than $MAX_CHARS characters"
            hasControl(text) -> "it contains a line break or an invisible character"
            '`' in prose -> "it contains an unclosed code span"
            HTML.containsMatchIn(prose) -> "it contains raw HTML"
            "![" in prose -> "it contains an image"
            "](" in prose && !linksAreSafe(prose) -> "it links outside the documentation"
            else -> null
        }
    }

    /** An example is shown inside a code span, so only what would break out of the span is refused. */
    fun exampleProblem(text: String): String? =
        when {
            text.length > MAX_CHARS -> "it is longer than $MAX_CHARS characters"
            hasControl(text) || '`' in text -> "it contains a line break, an invisible character or a backtick"
            else -> null
        }

    fun isPlaceholder(text: String): Boolean = PLACEHOLDER.matches(text)

    private fun linksAreSafe(prose: String): Boolean {
        val targets = LINK_TARGET.findAll(prose).map { it.groupValues[1] }.toList()
        return targets.size == prose.windowed(2).count { it == "](" } && targets.all(SAFE_TARGET::matches)
    }

    private fun hasControl(text: String): Boolean =
        text.any {
            it.isISOControl() || it.category == CharCategory.FORMAT || it.category == CharCategory.LINE_SEPARATOR ||
                it.category == CharCategory.PARAGRAPH_SEPARATOR
        }
}
