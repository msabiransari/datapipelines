package co.datapipelines.templates

/**
 * #1135 r4 F1 — the FreeMarker expressions [TemplateOutputWalk] can evaluate without rendering, read from the canonical
 * text FreeMarker prints for a node ([FreemarkerAst.ownText]): string, boolean and integer literals, a variable whose
 * value the walk knows, `+` of known strings, `!`, `&&`, `||`, `==`/`=`/`!=` of known values, `x??` of a known variable,
 * and parentheses. Anything else — a built-in, a default operator, a member, a call, an unknown variable — is unknown
 * (null): the walk then keeps every outcome possible. Nothing here guesses: an answer is the value the engine computes.
 */
internal object TemplateExpression {
    /** A value the walk can name. */
    sealed interface Value {
        /** A string; a statement's text when interpolated. */
        data class Text(
            val text: String,
        ) : Value

        /** A boolean. */
        data class Bool(
            val value: Boolean,
        ) : Value

        /** A non-negative integer whose digits are unknown (a numeric range's loop variable). */
        data object Digits : Value

        /** A non-negative integer literal. */
        data class Number(
            val digits: String,
        ) : Value
    }

    /** The value of [expression] where [env] names the known variables and [facts] the known truth of earlier conditions. */
    fun evaluate(
        expression: String,
        env: Map<String, Value>,
        facts: Map<String, Boolean> = emptyMap(),
    ): Value? = Parser(tokens(expression) ?: return null, env, facts).whole()

    /** The truth of the condition [expression], or null when it is not known. */
    fun truth(
        expression: String,
        env: Map<String, Value>,
        facts: Map<String, Boolean>,
    ): Boolean? = (evaluate(expression, env, facts) as? Value.Bool)?.value

    /**
     * Whether the truth of [condition] can be remembered for a later identical condition in the same scope: it reads
     * only variables (no call, no `.now`, no `?eval`-family built-in), so its value changes only when one of them is
     * assigned.
     */
    fun isStable(condition: String): Boolean = UNSTABLE.none { it in condition }

    /** The variable names [expression] reads (identifiers outside string literals, not after a `?` or a `.`). */
    fun variables(expression: String): Set<String> =
        VARIABLE.findAll(STRING_LITERAL.replace(expression, "\"\"")).map { it.groupValues[1] }.toSet() - KEYWORDS

    // ---- the reader ------------------------------------------------------------------------------------------------

    private sealed interface Token {
        data class Literal(
            val value: Value,
        ) : Token

        data class Name(
            val name: String,
        ) : Token

        data class Op(
            val op: String,
        ) : Token
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount") // one arm per token kind; a token no arm reads ends the reading
    private fun tokens(text: String): List<Token>? {
        val out = ArrayList<Token>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isWhitespace() -> {
                    i++
                }

                c == '"' || c == '\'' -> {
                    val end = literalEnd(text, i) ?: return null
                    out += Token.Literal(Value.Text(CallArguments.literal(text.substring(i, end)) ?: return null))
                    i = end
                }

                c.isDigit() -> {
                    val end = text.indexOfFirst(i) { !it.isDigit() }
                    if (end < text.length && (text[end] == '.' && text.getOrNull(end + 1)?.isDigit() == true)) return null
                    out += Token.Literal(Value.Number(text.substring(i, end)))
                    i = end
                }

                c == '_' || c.isLetter() -> {
                    val end = text.indexOfFirst(i) { !(it == '_' || it.isLetterOrDigit()) }
                    out += word(text.substring(i, end))
                    i = end
                }

                else -> {
                    val op = OPERATORS.firstOrNull { text.startsWith(it, i) } ?: return null
                    out += Token.Op(op)
                    i += op.length
                }
            }
        }
        return out
    }

    private fun word(word: String): Token =
        when (word) {
            "true" -> Token.Literal(Value.Bool(true))
            "false" -> Token.Literal(Value.Bool(false))
            else -> Token.Name(word)
        }

    private fun String.indexOfFirst(
        from: Int,
        stop: (Char) -> Boolean,
    ): Int {
        var j = from
        while (j < length && !stop(this[j])) j++
        return j
    }

    /** The index after the string literal opening at [start], or null when it does not close. */
    private fun literalEnd(
        text: String,
        start: Int,
    ): Int? {
        var j = start + 1
        while (j < text.length) {
            when (text[j]) {
                '\\' -> j += 2
                text[start] -> return j + 1
                else -> j++
            }
        }
        return null
    }

    /**
     * Recursive descent, lowest precedence first: `||`, `&&`, comparison, `+`, `!`, then a primary with an optional `??`.
     * An unknown operand is carried as null; a construct the grammar does not read makes the whole expression unknown.
     */
    private class Parser(
        private val tokens: List<Token>,
        private val env: Map<String, Value>,
        private val facts: Map<String, Boolean>,
    ) {
        private var at = 0
        private var unreadable = false

        fun whole(): Value? {
            val value = or()
            return if (unreadable || at != tokens.size) null else value
        }

        private fun peek(op: String) = (tokens.getOrNull(at) as? Token.Op)?.op == op

        private fun take(op: String) = peek(op).also { if (it) at++ }

        private fun or(): Value? {
            var left = and()
            while (take("||")) {
                val right = and()
                left = logic(left, right, short = true)
            }
            return left
        }

        private fun and(): Value? {
            var left = comparison()
            while (take("&&")) {
                val right = comparison()
                left = logic(left, right, short = false)
            }
            return left
        }

        /** `||` ([short] true) or `&&`: a known deciding operand decides, whatever the other is. */
        private fun logic(
            left: Value?,
            right: Value?,
            short: Boolean,
        ): Value? {
            val l = (left as? Value.Bool)?.value
            val r = (right as? Value.Bool)?.value
            return when {
                l == short || r == short -> Value.Bool(short)
                l != null && r != null -> Value.Bool(!short)
                else -> null
            }
        }

        private fun comparison(): Value? {
            val left = sum()
            val op = listOf("==", "!=", "=").firstOrNull { take(it) } ?: return left
            val right = sum()
            if (left == null || right == null || !comparable(left, right)) return null
            return Value.Bool((left == right) == (op != "!="))
        }

        /** Two values of one kind compare; an unknown run of digits compares with nothing. */
        private fun comparable(
            left: Value,
            right: Value,
        ): Boolean = left != Value.Digits && left::class == right::class

        private fun sum(): Value? {
            var left = unary()
            while (take("+")) {
                val right = unary()
                left = if (left is Value.Text && right is Value.Text) Value.Text(left.text + right.text) else null
            }
            return left
        }

        private fun unary(): Value? {
            if (!take("!")) return primary()
            val start = at
            val operand = unary()
            val fact = facts[text(start, at)]
            return when {
                operand is Value.Bool -> Value.Bool(!operand.value)
                fact != null -> Value.Bool(!fact)
                else -> null
            }
        }

        @Suppress("ReturnCount") // one answer per primary shape
        private fun primary(): Value? {
            val start = at
            val token = tokens.getOrNull(at++)
            if (!opensPrimary(token)) return null.also { unreadable = true }
            val value = operand(token)
            if (take("??")) return if (token is Token.Name && value != null) Value.Bool(true) else null
            if (POSTFIX.any { peek(it) }) return null.also { unreadable = true }
            return value ?: facts[text(start, at)]?.let(Value::Bool)
        }

        /** A literal, a name or an opening parenthesis starts a primary; anything else is unreadable here. */
        private fun opensPrimary(token: Token?): Boolean =
            when (token) {
                is Token.Literal, is Token.Name -> true
                is Token.Op -> token.op == "("
                null -> false
            }

        /** The value of a primary [opensPrimary] admitted: a literal, a name's known value, or a parenthesised condition. */
        private fun operand(token: Token?): Value? =
            when (token) {
                is Token.Literal -> token.value
                is Token.Name -> env[token.name]
                else -> or().also { if (!take(")")) unreadable = true }
            }

        /** The canonical text of tokens [from] until [to], as FreeMarker prints a condition, for a fact lookup. */
        private fun text(
            from: Int,
            to: Int,
        ): String =
            tokens.subList(from, to).joinToString(" ") { token ->
                when (token) {
                    is Token.Name -> token.name
                    is Token.Op -> token.op
                    is Token.Literal -> literalText(token.value)
                }
            }

        private fun literalText(value: Value): String =
            when (value) {
                is Value.Text -> "\"${value.text}\""
                is Value.Bool -> value.value.toString()
                is Value.Number -> value.digits
                Value.Digits -> "0"
            }
    }

    /** Longest first, so `??` is never read as two `?`. */
    private val OPERATORS =
        listOf("??", "&&", "||", "==", "!=", "(", ")", "!", "=", "+", "?", ".", "[", "]", ",", "<", ">", "-", "*", "/", "%")

    /** Operators after a primary that the grammar does not read: a built-in, a member, an index, a call, a default. */
    private val POSTFIX = listOf("?", ".", "[", "(", "!")

    private val UNSTABLE = listOf("(", ".now", "?eval", "?interpret", ".vars", ".globals", ".locals", ".main", ".namespace")

    private val VARIABLE = Regex("(?<![A-Za-z0-9_?.])([A-Za-z_][A-Za-z0-9_]*)")

    private val STRING_LITERAL = Regex(""""(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'""")

    private val KEYWORDS = setOf("true", "false", "gt", "gte", "lt", "lte", "as", "in", "using")
}
