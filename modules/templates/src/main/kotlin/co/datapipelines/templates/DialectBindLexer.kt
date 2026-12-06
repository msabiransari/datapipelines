package co.datapipelines.templates

import co.datapipelines.typesystem.Dialect

/**
 * The `:name` binds of one piece of SQL text, read the way the dialect reads its text (#1135 D3): what sits inside a
 * quoted string, a quoted identifier or a comment is never a bind. [SqlBindScanner] answers a different question (any
 * `:word` in a body, refusing rather than missing); this lexer is the executable-bind half of
 * [ExecutableBindAnalysis].
 *
 * Every dialect: `'…'` (a doubled quote stays inside), `"…"`, a backtick-quoted name, `--` to the end of the line,
 * a block comment. Then, by dialect:
 * - MYSQL: a backslash escapes inside `'…'` and `"…"`; `#` starts a comment to the end of the line;
 * - POSTGRES: `E'…'` takes backslash escapes, a block comment nests; POSTGRES, DUCKDB, LAKE and H2: `$tag$…$tag$`;
 * - MSSQL and SQLITE: `[…]` names (a doubled `]` stays inside);
 * - ORACLE: `q'X…X'`, the closing delimiter the bracket partner of an opening bracket.
 *
 * A bind is a `:` that neither starts nor ends a cast (`::`), follows no word character, and is followed by a name.
 * Text that ends inside a quote or a block comment answers null: the structure cannot say where the SQL resumes.
 */
internal object DialectBindLexer {
    /** The distinct bind names of [sql], or null when [sql] ends inside a quote or a block comment. */
    fun binds(
        sql: String,
        dialect: Dialect,
    ): Set<String>? = Lexer(sql, dialect).run()

    @Suppress("TooManyFunctions") // one small reader per construct the dialects quote
    private class Lexer(
        private val sql: String,
        private val dialect: Dialect,
    ) {
        private var i = 0
        private val found = LinkedHashSet<String>()

        fun run(): Set<String>? {
            while (i < sql.length) {
                if (!step()) return null
            }
            return found
        }

        /** Consumes one token; false when the text ended inside a quote or a block comment. */
        @Suppress("CyclomaticComplexMethod", "ReturnCount") // one arm per construct, read in the order the dialects need
        private fun step(): Boolean {
            val c = sql[i]
            return when {
                c == '\'' -> quoted('\'', escapes = dialect == Dialect.MYSQL || escapeString())
                c == '"' -> quoted('"', escapes = dialect == Dialect.MYSQL)
                c == '`' -> quoted('`', escapes = false)
                c == '[' && dialect in BRACKET_NAMES -> quoted(']', escapes = false, open = '[')
                c == '-' && at(i + 1) == '-' -> lineComment()
                c == '#' && dialect == Dialect.MYSQL -> lineComment()
                c == '/' && at(i + 1) == '*' -> blockComment()
                c == '$' && dialect in DOLLAR_QUOTES && !wordBefore(i) -> dollar()
                (c == 'q' || c == 'Q') && dialect == Dialect.ORACLE && at(i + 1) == '\'' && !wordBefore(i) -> oracleQuote()
                c == ':' -> colon()
                else -> true.also { i++ }
            }
        }

        private fun at(index: Int): Char? = sql.getOrNull(index)

        private fun wordBefore(index: Int): Boolean = at(index - 1)?.let { it.isLetterOrDigit() || it == '_' } == true

        /** POSTGRES `E'…'`: the quote follows a lone `E`. */
        private fun escapeString(): Boolean = dialect == Dialect.POSTGRES && (at(i - 1) == 'E' || at(i - 1) == 'e') && !wordBefore(i - 1)

        /** From the opening character to its close; [open] is the opening character when it differs from [close]. */
        private fun quoted(
            close: Char,
            escapes: Boolean,
            open: Char = close,
        ): Boolean {
            check(sql[i] == open)
            i++
            while (i < sql.length) {
                val c = sql[i]
                when {
                    escapes && c == '\\' -> i += 2
                    c == close && at(i + 1) == close -> i += 2
                    c == close -> return true.also { i++ }
                    else -> i++
                }
            }
            return false
        }

        private fun lineComment(): Boolean {
            val end = sql.indexOf('\n', i)
            i = if (end < 0) sql.length else end + 1
            return true
        }

        private fun blockComment(): Boolean {
            val nests = dialect == Dialect.POSTGRES
            var depth = 0
            while (i < sql.length) {
                when {
                    sql.startsWith("/*", i) -> {
                        if (depth == 0 || nests) depth++
                        i += 2
                    }

                    sql.startsWith("*/", i) -> {
                        depth--
                        i += 2
                        if (depth == 0) return true
                    }

                    else -> {
                        i++
                    }
                }
            }
            return false
        }

        /** `$tag$…$tag$` (the tag may be empty); a `$` that opens no tag (`$1`) is ordinary text. */
        private fun dollar(): Boolean {
            val tag = DOLLAR_TAG.matchAt(sql, i)?.value ?: return true.also { i++ }
            val end = sql.indexOf(tag, i + tag.length)
            if (end < 0) return false
            i = end + tag.length
            return true
        }

        private fun oracleQuote(): Boolean {
            val delimiter = at(i + 2) ?: return false
            val close = ORACLE_PAIRS[delimiter] ?: delimiter
            val end = sql.indexOf("$close'", i + ORACLE_OPENING_LENGTH)
            if (end < 0) return false
            i = end + 2
            return true
        }

        private fun colon(): Boolean {
            if (at(i + 1) == ':') return true.also { i += 2 }
            val castTail = at(i - 1) == ':'
            val name = if (castTail || wordBefore(i)) null else NAME.matchAt(sql, i + 1)?.value
            if (name != null) {
                found += name
                i += 1 + name.length
            } else {
                i++
            }
            return true
        }
    }

    private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

    private val DOLLAR_TAG = Regex("""\$(?:[A-Za-z_][A-Za-z0-9_]*)?\$""")

    private val BRACKET_NAMES = setOf(Dialect.MSSQL, Dialect.SQLITE)

    private val DOLLAR_QUOTES = setOf(Dialect.POSTGRES, Dialect.DUCKDB, Dialect.LAKE, Dialect.H2)

    /** `q'` and the delimiter: the text a closing delimiter can start after. */
    private const val ORACLE_OPENING_LENGTH = 3

    private val ORACLE_PAIRS = mapOf('[' to ']', '(' to ')', '{' to '}', '<' to '>')
}
