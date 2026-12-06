package co.datapipelines.templates

import co.datapipelines.typesystem.Dialect

/**
 * The `:name` binds of SQL text, read the way the dialect reads its text (#1135 D3, r3 F1): what sits inside a quoted
 * string, a quoted identifier or a comment is never a bind. ONE reader with two consumers, so a picker's statement means
 * the same thing to both:
 *  - the selector runner's translation (`SelectorBinds`, through [scan]): which `:name` becomes which `?`, in order;
 *  - the save-time and runtime classification ([ExecutableBindAnalysis], through [step]): whether any rendering of a
 *    pinned closure can bind a name, with the reader resumed across every fragment boundary of the template.
 *
 * The reader is a resumable state machine: [State] is everything it remembers between two characters (the lexical
 * context and the one or two characters of look-behind a construct needs), so text split into fragments by template
 * directives — `:end_` in one branch and `user_id` after it, a quote opened before an `<#if>` and closed after it — is
 * read exactly as the concatenated statement is.
 *
 * Every dialect: `'…'` (a doubled quote stays inside), `"…"`, a backtick-quoted name, `--` to the end of the line,
 * a block comment. Then, by dialect:
 * - MYSQL: a backslash escapes inside `'…'` and `"…"`; `#` starts a comment to the end of the line;
 * - POSTGRES: `E'…'` takes backslash escapes, a block comment nests; POSTGRES, DUCKDB, LAKE and H2: `$tag$…$tag$`;
 * - MSSQL and SQLITE: `[…]` names (a doubled `]` stays inside);
 * - ORACLE: `q'X…X'`, the closing delimiter the bracket partner of an opening bracket.
 *
 * A bind is a `:` that neither starts nor ends a cast (`::`), follows no word character, and is followed by a name
 * (`[A-Za-z_][A-Za-z0-9_]*`). A `?` outside every quote and comment is a bare positional placeholder, which a selector
 * never writes — except POSTGRES `??`, the PostgreSQL JDBC driver's escape for a literal `?` operator (`??`, `??|`,
 * `??&`, the JSON key operators), which reaches the driver as written and takes no position (#1135 r4 F1). Text that
 * ends inside a quote, a quoted name or a block comment is incomplete: the structure cannot say where the SQL resumes.
 */
object DialectBindLexer {
    /** One bind of [scan]: [name], from its `:` at [start] to [end] (exclusive). */
    data class Bind(
        val name: String,
        val start: Int,
        val end: Int,
    )

    /** What [scan] read: every bind and bare `?` in order, and whether the text ended outside every quote and comment. */
    data class Scan(
        val binds: List<Bind>,
        val placeholders: List<Int>,
        val complete: Boolean,
    )

    /** The distinct bind names of [sql], or null when [sql] ends inside a quote or a block comment. */
    fun binds(
        sql: String,
        dialect: Dialect,
    ): Set<String>? = scan(sql, dialect).takeIf { it.complete }?.binds?.mapTo(LinkedHashSet()) { it.name }

    /** Reads [sql] from the start of a statement. */
    fun scan(
        sql: String,
        dialect: Dialect,
    ): Scan {
        val machine = Machine(dialect, target = null)
        val binds = ArrayList<Bind>()
        val placeholders = ArrayList<Int>()
        var state: State = START
        var bindStart = -1
        var i = 0
        while (i < sql.length) {
            val step = machine.next(state, sql[i])
            when (step.event) {
                Event.BIND_STARTED -> bindStart = i - 1
                Event.BIND_ENDED -> binds += Bind(sql.substring(bindStart + 1, i), bindStart, i)
                Event.PLACEHOLDER -> placeholders += if (step.consumed) i else i - 1
                null -> Unit
            }
            state = step.state
            if (step.consumed) i++
        }
        if (state is State.BindName) binds += Bind(sql.substring(bindStart + 1), bindStart, sql.length)
        if (state == State.Normal(Prev.QUESTION)) placeholders += sql.length - 1
        return Scan(binds, placeholders, state.isComplete())
    }

    /** The state a statement starts in. */
    val START: State = State.Normal(Prev.NONE)

    /** What a [Machine] step produced; [consumed] false means the same character is read again in [state]. */
    class Step internal constructor(
        val state: State,
        val consumed: Boolean,
        val event: Event?,
    )

    /** What a step observed. */
    enum class Event {
        /** A `:` that may start a bind was followed by a name character: the bind's name begins. */
        BIND_STARTED,

        /** The character ending the current bind's name (it is read again, as ordinary text). */
        BIND_ENDED,

        /** A bare `?` outside every quote and comment. */
        PLACEHOLDER,
    }

    /** The look-behind ordinary text keeps: what the previous character can still start. */
    enum class Prev {
        /** The start, or a character that starts nothing. */
        NONE,

        /** A word character (a letter, a digit or `_`). */
        WORD,

        /** A POSTGRES `E`/`e` after a non-word character: a quote now opens an escape string. */
        LONE_E,

        /** An ORACLE `q`/`Q` after a non-word character: a quote now opens a `q'…'` literal. */
        LONE_Q,

        /** A `:` that may start a bind. */
        COLON,

        /** A `:` that cannot start one (it follows a word character, or ends or continues a `::` cast). */
        SPENT_COLON,

        /** A `-` (a second one starts a line comment). */
        DASH,

        /** A `/` (a `*` next starts a block comment). */
        SLASH,

        /** A POSTGRES `?`: a second `?` makes the driver's escaped operator, anything else leaves a bare placeholder. */
        QUESTION,
    }

    /** The reader's memory between two characters. Value-equal, so a set of them is a finite abstract state. */
    sealed interface State {
        /** Ordinary SQL text. */
        data class Normal(
            val prev: Prev,
        ) : State

        /**
         * Inside a bind's name. [match] is, for a classification, the bit set of how many leading characters of the
         * name looked for can still be matched (bit `k` = the first `k` characters matched); [dynamic] is true when part
         * of the name came from a value the analysis cannot spell.
         */
        data class BindName(
            val match: Long,
            val dynamic: Boolean,
        ) : State

        /** Inside a quote closed by [close]; [escapes] when a backslash escapes, [escaping] right after one. */
        data class Quoted(
            val close: Char,
            val escapes: Boolean,
            val escaping: Boolean,
        ) : State

        /** Inside an MSSQL or SQLITE `[…]` name; [closing] right after a `]` (a second one stays inside). */
        data class Bracket(
            val closing: Boolean,
        ) : State

        /** A comment to the end of the line. */
        data object LineComment : State

        /** A block comment [depth] deep; [star] after a `*`, [slash] after a `/`. */
        data class BlockComment(
            val depth: Int,
            val star: Boolean,
            val slash: Boolean,
        ) : State

        /** After a `$` that may open a dollar quote: the tag read so far. */
        data class DollarTag(
            val tag: String,
        ) : State

        /** Inside `$tag$…`; [matched] characters of the closing `$tag$` seen. */
        data class DollarBody(
            val tag: String,
            val matched: Int,
        ) : State

        /** After ORACLE `q'`: the next character is the delimiter. */
        data object OracleOpen : State

        /** Inside ORACLE `q'X…`; [closing] right after the closing delimiter. */
        data class OracleBody(
            val close: Char,
            val closing: Boolean,
        ) : State

        /** A classification's "anything": text no analysis can read (an unresolved call's output). */
        data object Unknown : State
    }

    /** Whether text may END in this state — outside every quote, quoted name and block comment. */
    fun State.isComplete(): Boolean =
        when (this) {
            is State.Normal, is State.BindName, State.LineComment, is State.DollarTag -> true
            is State.Bracket -> closing
            is State.Quoted, is State.BlockComment, is State.DollarBody, State.OracleOpen, is State.OracleBody, State.Unknown -> false
        }

    /** True for a character that continues a bind's name. */
    fun isNameChar(c: Char): Boolean = c == '_' || c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    /** True for a character that may start a bind's name. */
    fun isNameStart(c: Char): Boolean = c == '_' || c in 'a'..'z' || c in 'A'..'Z'

    /**
     * The transition function. [target] is the name a classification looks for (it maintains [State.BindName.match]);
     * null for a translation, which reads names from the text itself.
     */
    class Machine(
        val dialect: Dialect,
        val target: String?,
    ) {
        init {
            require(target == null || target.length < Long.SIZE_BITS - 1) { "a looked-for name is shorter than 63 characters" }
        }

        /** The match set of a name that has just started, before its first character. */
        val freshMatch: Long = 1L

        /** True when [match] says the whole looked-for name was matched. */
        fun matchedWhole(match: Long): Boolean = target != null && (match ushr target.length) and 1L == 1L

        /** [match] advanced by one name character [c]. */
        fun advance(
            match: Long,
            c: Char,
        ): Long {
            val name = target ?: return 0L
            var next = 0L
            for (k in name.indices) {
                if ((match ushr k) and 1L == 1L && name[k] == c) next = next or (1L shl (k + 1))
            }
            return next
        }

        @Suppress("CyclomaticComplexMethod") // one arm per lexical context
        fun next(
            state: State,
            c: Char,
        ): Step =
            when (state) {
                is State.Normal -> normal(state.prev, c)
                is State.BindName -> bindName(state, c)
                is State.Quoted -> quoted(state, c)
                is State.Bracket -> bracket(state, c)
                State.LineComment -> Step(if (c == '\n') START else State.LineComment, consumed = true, event = null)
                is State.BlockComment -> blockComment(state, c)
                is State.DollarTag -> dollarTag(state, c)
                is State.DollarBody -> dollarBody(state, c)
                State.OracleOpen -> Step(State.OracleBody(ORACLE_PAIRS[c] ?: c, closing = false), consumed = true, event = null)
                is State.OracleBody -> oracleBody(state, c)
                State.Unknown -> Step(State.Unknown, consumed = true, event = null)
            }

        @Suppress("CyclomaticComplexMethod") // one arm per construct, read in the order the dialects need
        private fun normal(
            prev: Prev,
            c: Char,
        ): Step {
            if (prev == Prev.QUESTION) {
                // PostgreSQL JDBC's escape: `??` (and so `??|`, `??&`) reaches the driver as written and is sent as the
                // operator, taking no bind position; a lone `?` is a bare placeholder, and this character is read again.
                return if (c == '?') consumed(State.Normal(Prev.NONE)) else Step(START, consumed = false, event = Event.PLACEHOLDER)
            }
            val afterWord = prev == Prev.WORD || prev == Prev.LONE_E || prev == Prev.LONE_Q
            return when {
                c == '\'' && prev == Prev.LONE_Q && dialect == Dialect.ORACLE -> consumed(State.OracleOpen)

                c == '\'' -> consumed(State.Quoted('\'', escapes = dialect == Dialect.MYSQL || prev == Prev.LONE_E, escaping = false))

                c == '"' -> consumed(State.Quoted('"', escapes = dialect == Dialect.MYSQL, escaping = false))

                c == '`' -> consumed(State.Quoted('`', escapes = false, escaping = false))

                c == '[' && dialect in BRACKET_NAMES -> consumed(State.Bracket(closing = false))

                c == '-' && prev == Prev.DASH -> consumed(State.LineComment)

                c == '-' -> consumed(State.Normal(Prev.DASH))

                c == '#' && dialect == Dialect.MYSQL -> consumed(State.LineComment)

                c == '*' && prev == Prev.SLASH -> consumed(State.BlockComment(1, star = false, slash = false))

                c == '/' -> consumed(State.Normal(Prev.SLASH))

                c == '$' && dialect in DOLLAR_QUOTES && !afterWord -> consumed(State.DollarTag(""))

                c == ':' && prev == Prev.COLON -> consumed(State.Normal(Prev.SPENT_COLON))

                c == ':' -> consumed(State.Normal(if (afterWord || prev == Prev.SPENT_COLON) Prev.SPENT_COLON else Prev.COLON))

                prev == Prev.COLON &&
                    isNameStart(
                        c,
                    )
                -> Step(State.BindName(advance(freshMatch, c), dynamic = false), true, Event.BIND_STARTED)

                c == '?' && dialect == Dialect.POSTGRES -> consumed(State.Normal(Prev.QUESTION))

                c == '?' -> Step(START, consumed = true, event = Event.PLACEHOLDER)

                else -> consumed(State.Normal(lookBehind(prev, c)))
            }
        }

        /** The look-behind after an ordinary character [c] that followed [prev]. */
        fun lookBehind(
            prev: Prev,
            c: Char,
        ): Prev {
            val afterWord = prev == Prev.WORD || prev == Prev.LONE_E || prev == Prev.LONE_Q
            return when {
                !(c.isLetterOrDigit() || c == '_') -> Prev.NONE
                afterWord -> Prev.WORD
                (c == 'E' || c == 'e') && dialect == Dialect.POSTGRES -> Prev.LONE_E
                (c == 'q' || c == 'Q') && dialect == Dialect.ORACLE -> Prev.LONE_Q
                else -> Prev.WORD
            }
        }

        private fun bindName(
            state: State.BindName,
            c: Char,
        ): Step =
            if (isNameChar(c)) {
                consumed(state.copy(match = advance(state.match, c)))
            } else {
                Step(State.Normal(Prev.WORD), consumed = false, event = Event.BIND_ENDED)
            }

        private fun quoted(
            state: State.Quoted,
            c: Char,
        ): Step =
            when {
                state.escaping -> consumed(state.copy(escaping = false))

                state.escapes && c == '\\' -> consumed(state.copy(escaping = true))

                // A doubled quote reads as a close and a reopening: the same text stays inside the literal.
                c == state.close -> consumed(START)

                else -> consumed(state)
            }

        private fun bracket(
            state: State.Bracket,
            c: Char,
        ): Step =
            when {
                state.closing && c == ']' -> consumed(State.Bracket(closing = false))
                state.closing -> Step(START, consumed = false, event = null)
                c == ']' -> consumed(State.Bracket(closing = true))
                else -> consumed(state)
            }

        private fun blockComment(
            state: State.BlockComment,
            c: Char,
        ): Step =
            when {
                state.star && c == '/' -> {
                    consumed(
                        if (state.depth ==
                            1
                        ) {
                            START
                        } else {
                            State.BlockComment(state.depth - 1, star = false, slash = false)
                        },
                    )
                }

                state.slash && c == '*' && dialect == Dialect.POSTGRES -> {
                    consumed(State.BlockComment(state.depth + 1, star = false, slash = false))
                }

                else -> {
                    consumed(State.BlockComment(state.depth, star = c == '*', slash = c == '/'))
                }
            }

        private fun dollarTag(
            state: State.DollarTag,
            c: Char,
        ): Step =
            when {
                c == '$' -> consumed(State.DollarBody(state.tag, matched = 0))

                if (state.tag.isEmpty()) isNameStart(c) else isNameChar(c) -> consumed(State.DollarTag(state.tag + c))

                // Not a tag after all (`$1`, `$x y`): the `$` and what followed it were ordinary text.
                else -> Step(State.Normal(if (state.tag.isEmpty()) Prev.NONE else Prev.WORD), consumed = false, event = null)
            }

        private fun dollarBody(
            state: State.DollarBody,
            c: Char,
        ): Step {
            val closing = "$" + state.tag + "$"
            return when {
                c == closing[state.matched] && state.matched + 1 == closing.length -> consumed(START)
                c == closing[state.matched] -> consumed(state.copy(matched = state.matched + 1))
                else -> consumed(state.copy(matched = if (c == '$') 1 else 0))
            }
        }

        private fun oracleBody(
            state: State.OracleBody,
            c: Char,
        ): Step =
            when {
                state.closing && c == '\'' -> consumed(START)
                else -> consumed(state.copy(closing = c == state.close))
            }

        private fun consumed(state: State) = Step(state, consumed = true, event = null)
    }

    private val BRACKET_NAMES = setOf(Dialect.MSSQL, Dialect.SQLITE)

    private val DOLLAR_QUOTES = setOf(Dialect.POSTGRES, Dialect.DUCKDB, Dialect.LAKE, Dialect.H2)

    private val ORACLE_PAIRS = mapOf('[' to ']', '(' to ')', '{' to '}', '<' to '>')
}
