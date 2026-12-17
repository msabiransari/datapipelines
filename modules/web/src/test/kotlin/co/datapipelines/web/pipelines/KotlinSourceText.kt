package co.datapipelines.web.pipelines

/**
 * One Kotlin source file as the completeness scanner reads it. Both views keep the file's length, so an offset found in one
 * is valid in the other: [code] has its comments blanked, [shape] its literals as well — a comment or a string can
 * neither register a family nor unbalance a brace.
 */
internal class KotlinSourceText(
    val path: String,
    raw: String,
) {
    val code: String
    val shape: String

    init {
        val lexer = KotlinBlanker(raw)
        lexer.run()
        code = lexer.code.toString()
        shape = lexer.shape.toString()
    }

    /** One declared type: its simple supertype names, its supertype clause as written, and its body. */
    data class TypeDeclaration(
        val kind: String,
        val name: String,
        val path: String,
        val isAbstract: Boolean,
        val supertypes: List<String>,
        val supertypeClause: String,
        val body: IntRange?,
    ) {
        val isConcrete: Boolean get() = kind != "interface" && !isAbstract
    }

    data class FunctionDeclaration(
        val name: String,
        val parameters: String,
        val offset: Int,
    )

    val types: List<TypeDeclaration> by lazy {
        TYPE.findAll(shape).map { match -> typeAt(match) }.toList()
    }

    fun functionsOf(type: TypeDeclaration): List<FunctionDeclaration> {
        val body = type.body ?: return emptyList()
        return FUNCTION
            .findAll(shape, body.first)
            .takeWhile { it.range.first <= body.last }
            .map { match ->
                val open = match.range.last
                FunctionDeclaration(match.groupValues[1], code.substring(open + 1, closing(open)), match.range.first)
            }.toList()
    }

    /** The innermost type whose body holds [offset]. */
    fun typeAround(offset: Int): TypeDeclaration? =
        types.filter { it.body?.contains(offset) == true }.minByOrNull { it.body!!.last - it.body.first }

    /** The offset of the bracket closing the one at [open] (the end of the text when it never closes). */
    fun closing(open: Int): Int {
        var depth = 0
        for (i in open until shape.length) {
            when (shape[i]) {
                '(', '{', '[' -> depth++
                ')', '}', ']' -> if (--depth == 0) return i
            }
        }
        return shape.length
    }

    private fun typeAt(match: MatchResult): TypeDeclaration {
        val (modifiers, kind, name) = match.destructured
        var i = match.range.last + 1
        var clauseStart = -1
        while (i < shape.length && !headerEndsAt(i, clauseStart >= 0)) {
            val c = shape[i]
            if (c == '(' || c == '[') {
                i = closing(i)
            } else if (c == '<') {
                i = closingAngle(i)
            } else if (c == ':' && clauseStart < 0) {
                clauseStart = i + 1
            }
            i++
        }
        val clause = if (clauseStart < 0) "" else code.substring(clauseStart, minOf(i, code.length))
        val clauseShape = if (clauseStart < 0) "" else shape.substring(clauseStart, minOf(i, shape.length))
        val body = if (i < shape.length && shape[i] == '{') i..closing(i) else null
        return TypeDeclaration(
            kind = kind,
            name = name,
            path = path,
            isAbstract = ABSTRACT.containsMatchIn(modifiers),
            supertypes = simpleNames(clauseShape),
            supertypeClause = clause.trim(),
            body = body,
        )
    }

    private fun headerEndsAt(
        i: Int,
        inClause: Boolean,
    ): Boolean {
        if (shape[i] in HEADER_END) return true
        if (shape[i] != '\n') return false
        val next = shape.drop(i).take(LOOKAHEAD).trimStart()
        val previous = shape.substring(maxOf(0, i - LOOKAHEAD), i).trimEnd().lastOrNull()
        if (inClause) return previous !in setOf(',', ':') && next.firstOrNull() !in setOf(',', '{')
        return next.firstOrNull() !in setOf(':', '(', '<', '{') && !CONSTRUCTOR.containsMatchIn(next)
    }

    private fun closingAngle(open: Int): Int {
        var depth = 0
        for (i in open until shape.length) {
            if (shape[i] == '<') depth++
            if (shape[i] == '>' && shape[i - 1] != '-' && --depth == 0) return i
        }
        return shape.length
    }

    private fun simpleNames(clause: String): List<String> {
        val flat = StringBuilder()
        var depth = 0
        clause.forEachIndexed { i, c ->
            when {
                c == '(' || c == '<' -> depth++
                c == ')' || (c == '>' && clause[i - 1] != '-') -> depth--
                depth == 0 -> flat.append(c)
            }
        }
        return flat
            .split(',')
            .map { it.trim().substringBefore(" by ").substringAfterLast('.') }
            .filter(String::isNotBlank)
    }

    private companion object {
        const val HEADER_END = "{};="
        const val LOOKAHEAD = 160
        val TYPE =
            Regex(
                """((?:\b(?:public|internal|private|protected|abstract|open|sealed|data|final|fun|value|inner|enum|annotation)\s+)*)""" +
                    """\b(class|object|interface)\s+(\w+)""",
            )
        val ABSTRACT = Regex("""\b(abstract|sealed)\b""")
        val CONSTRUCTOR = Regex("""^(?:@\w+\s+|internal\s+|private\s+|protected\s+)*constructor\b""")
        val FUNCTION = Regex("""\bfun\s+(?:<[^>\n]*>\s*)?(\w+)\(""")
    }
}

/** Blanks comments (which nest in Kotlin) and literals (whose templates nest) in one linear pass. */
private class KotlinBlanker(
    private val raw: String,
) {
    val code = StringBuilder(raw)
    val shape = StringBuilder(raw)
    private var i = 0

    fun run() {
        while (i < raw.length) step()
    }

    private fun step() {
        when {
            raw.startsWith("//", i) -> blank(raw.indexOf('\n', i).let { if (it < 0) raw.length else it }, code, shape)
            raw.startsWith("/*", i) -> blank(commentEnd(), code, shape)
            raw.startsWith("\"\"\"", i) -> literal("\"\"\"")
            raw[i] == '"' -> literal("\"")
            raw[i] == '\'' -> blank(charEnd(), shape)
            else -> i++
        }
    }

    private fun commentEnd(): Int {
        var depth = 0
        var at = i
        while (at < raw.length) {
            if (raw.startsWith("/*", at)) {
                depth++
                at += 2
            } else if (raw.startsWith("*/", at)) {
                at += 2
                if (--depth == 0) return at
            } else {
                at++
            }
        }
        return raw.length
    }

    private fun charEnd(): Int {
        val from = if (raw.startsWith("\\", i + 1)) i + 3 else i + 2
        val end = raw.indexOf('\'', from)
        return if (end < 0) raw.length else end + 1
    }

    /** A literal is blanked from [shape] only; the expression inside a template is blanked with it. */
    private fun literal(quote: String) {
        val start = i
        i += quote.length
        while (i < raw.length && !raw.startsWith(quote, i)) {
            when {
                quote.length == 1 && raw[i] == '\\' -> i += 2
                raw.startsWith("\${", i) -> template()
                else -> i++
            }
        }
        while (quote.length > 1 && raw.startsWith("\"", i + quote.length)) i++
        val end = minOf(raw.length, i + quote.length)
        i = start
        blank(end, shape)
    }

    private fun template() {
        var depth = 0
        i++
        while (i < raw.length) {
            val c = raw[i]
            if (c == '{') depth++
            if (c == '}' && --depth == 0) {
                i++
                return
            }
            if (c == '{' || c == '}') i++ else step()
        }
    }

    private fun blank(
        end: Int,
        vararg views: StringBuilder,
    ) {
        for (at in i until end) {
            if (raw[at] != '\n') views.forEach { it.setCharAt(at, ' ') }
        }
        i = end
    }
}
