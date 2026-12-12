package co.datapipelines.locale

/**
 * A message's text, cut once into literal text and named placeholders. [render] copies each value into its place
 * and never reads it, so braces or markup inside a value come out exactly as they went in.
 */
internal class MessageTemplate private constructor(
    private val segments: List<Segment>,
) {
    /** The distinct names between braces in the text. */
    val placeholders: Set<String> = segments.filterIsInstance<Segment.Placeholder>().map { it.name }.toSet()

    /** [values] must hold every name in [placeholders]. */
    fun render(values: Map<String, String>): String =
        segments.joinToString("") { segment ->
            when (segment) {
                is Segment.Literal -> segment.text
                is Segment.Placeholder -> values.getValue(segment.name)
            }
        }

    private sealed interface Segment {
        data class Literal(
            val text: String,
        ) : Segment

        data class Placeholder(
            val name: String,
        ) : Segment
    }

    companion object {
        /** The placeholder a plural message's count fills. No consumer may declare or supply it. */
        const val COUNT = "count"

        private const val NAME = "[A-Za-z][A-Za-z0-9_]*"
        private val NAME_PATTERN = Regex(NAME)
        private val PLACEHOLDER = Regex("""\{($NAME)\}""")

        fun isName(candidate: String): Boolean = NAME_PATTERN.matches(candidate)

        /** The parsed text, or null when it holds a brace that is not part of a `{name}`. */
        fun parseOrNull(text: String): MessageTemplate? {
            val segments = mutableListOf<Segment>()
            var position = 0
            for (match in PLACEHOLDER.findAll(text)) {
                segments += Segment.Literal(text.substring(position, match.range.first))
                segments += Segment.Placeholder(match.groupValues[1])
                position = match.range.last + 1
            }
            segments += Segment.Literal(text.substring(position))
            val strayBrace = segments.any { it is Segment.Literal && it.text.any { char -> char == '{' || char == '}' } }
            return if (strayBrace) null else MessageTemplate(segments)
        }
    }
}
