package co.datapipelines.templates

/**
 * The arguments of a macro call, and the defaults of a macro's parameters, read from FreeMarker's canonical rendering
 * of the node (`@m A="x" B=n`, `@m "x", n`, `#macro m A B=500`) — the only public view of a call's expressions
 * ([FreemarkerAst]). [TemplateOutputWalk] needs exactly one thing from them: which arguments are a single string
 * literal, so a macro that spells a bind from its parameter (`:${BIND}__${K}`, the `in_list` macro) reads as the text
 * the caller wrote. Anything else is an expression whose value the walk does not name.
 */
internal object CallArguments {
    /** `NAME=value` pairs at the top level of [text], or null when [text] carries none but is not blank (positional). */
    fun named(text: String): Map<String, String>? {
        val outside = topLevel(text)
        val starts = NAMED.findAll(text).filter { outside[it.range.first] }.toList()
        if (starts.isEmpty()) return if (text.isBlank()) emptyMap() else null
        return starts
            .mapIndexed { index, match ->
                val valueEnd = starts.getOrNull(index + 1)?.range?.first ?: text.length
                match.groupValues[1] to text.substring(match.range.last + 1, valueEnd).trim()
            }.toMap()
    }

    /** The comma-separated arguments at the top level of [text], or null when it is blank. */
    fun positional(text: String): List<String>? {
        if (text.isBlank()) return null
        val outside = topLevel(text)
        val parts = ArrayList<String>()
        var start = 0
        text.forEachIndexed { index, c ->
            if (c == ',' && outside[index]) {
                parts += text.substring(start, index).trim()
                start = index + 1
            }
        }
        parts += text.substring(start).trim()
        return parts
    }

    /** The text of [expression] when it is exactly one quoted string literal, else null. */
    @Suppress("ReturnCount") // one early refusal per malformed shape
    fun literal(expression: String): String? {
        val trimmed = expression.trim()
        if (trimmed.length < 2) return null
        val quote = trimmed.first()
        if ((quote != '"' && quote != '\'') || trimmed.last() != quote) return null
        val out = StringBuilder()
        var i = 1
        while (i < trimmed.length - 1) {
            val c = trimmed[i]
            when {
                c == quote -> return null
                c != '\\' -> out.append(c)
                else -> out.append(ESCAPES[trimmed.getOrNull(++i)] ?: return null)
            }
            i++
        }
        return out.toString()
    }

    /** For each index of [text], whether it sits outside every string literal and bracket. */
    private fun topLevel(text: String): BooleanArray {
        val outside = BooleanArray(text.length)
        val literal = LiteralState()
        var depth = 0
        text.forEachIndexed { index, c ->
            if (literal.consumes(c)) return@forEachIndexed
            when (c) {
                in OPENERS -> depth++
                in CLOSERS -> depth--
                else -> outside[index] = depth == 0
            }
        }
        return outside
    }

    /** The string-literal state of [topLevel]'s walk: a quote and every character up to its closing quote are a literal's. */
    private class LiteralState {
        private var quote: Char? = null
        private var escaping = false

        /** Whether [c] belongs to a string literal (its quotes included), advancing the state past it. */
        fun consumes(c: Char): Boolean {
            val open = quote
            when {
                open == null && (c == '"' || c == '\'') -> quote = c
                open == null -> return false
                escaping -> escaping = false
                c == '\\' -> escaping = true
                c == open -> quote = null
            }
            return true
        }
    }

    private const val OPENERS = "([{"
    private const val CLOSERS = ")]}"

    /** A parameter name at a token start, then `=` that is not `==`. */
    private val NAMED = Regex("(?<![A-Za-z0-9_.?!])([A-Za-z_][A-Za-z0-9_]*)=(?!=)")

    /** FreeMarker's string-literal escapes, as its canonical form writes them. */
    private val ESCAPES =
        mapOf(
            '"' to "\"",
            '\'' to "'",
            '\\' to "\\",
            'n' to "\n",
            'r' to "\r",
            't' to "\t",
            'f' to "\u000c",
            'b' to "\b",
            'l' to "<",
            'g' to ">",
            'a' to "&",
            '{' to "{",
            '=' to "=",
        )
}
