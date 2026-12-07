package co.datapipelines.templates

import co.datapipelines.templates.DialectBindLexer.State
import co.datapipelines.templates.TemplateExpression.Value

/**
 * #1135 r4 F1 — one path of [TemplateOutputWalk]: everything the walk remembers at a point of a template's run.
 *
 * - [lex]: the [DialectBindLexer] state of the statement rendered so far;
 * - [squeeze]: inside a `<#compress>` block, what the block's whitespace collapsing still holds back (null outside one);
 * - [env]: the variables whose value the walk knows on this path (an author's assignment, a macro's argument or default,
 *   a numeric loop variable) — a name absent here is unknown;
 * - [facts]: the truth of each stable condition this path already decided, so a repeated condition takes the same arm.
 */
internal data class WalkPath(
    val lex: State,
    val squeeze: Squeeze?,
    val env: Map<String, Value>,
    val facts: Map<String, Boolean>,
) {
    /** What the walk's output reaches a macro with: its lexical state and the compression around it. */
    val out: Out get() = Out(lex, squeeze)

    /** This path with [name] assigned [value] (unknown when null), and every fact that read [name] forgotten. */
    fun assign(
        name: String,
        value: Value?,
    ): WalkPath = forget(setOf(name)).let { if (value == null) it else it.copy(env = it.env + (name to value)) }

    /** This path with [names] unknown and every fact that read one of them forgotten. */
    fun forget(names: Set<String>): WalkPath {
        if (names.isEmpty()) return this
        val env = env - names
        val facts = facts.filterKeys { condition -> TemplateExpression.variables(condition).none { it in names } }
        return if (env.size == this.env.size && facts.size == this.facts.size) this else copy(env = env, facts = facts)
    }

    /** This path having taken (or not taken) the arm guarded by [condition]. */
    fun assume(
        condition: String,
        holds: Boolean,
    ): WalkPath = if (TemplateExpression.isStable(condition)) copy(facts = facts + (condition to holds)) else this
}

/** The lexical part of a path: the statement's state and the compression around it — what a macro's output depends on. */
internal data class Out(
    val lex: State,
    val squeeze: Squeeze?,
)

/**
 * `<#compress>`'s collapsing, as FreeMarker's standard compress writer applies it to the block's output: whitespace at
 * the start of the block is dropped, every later run of whitespace becomes one line break when it holds one (else one
 * space) and is written only when more text follows, and a run at the end of the block is dropped.
 * [start] is true until the block wrote its first character; [pending] is the run held back (null for none).
 */
internal data class Squeeze(
    val start: Boolean,
    val pending: Char?,
) {
    companion object {
        val OPENED = Squeeze(start = true, pending = null)

        /** The run [pending] extended by the whitespace [c]: a line break wins over a space. */
        fun extend(
            pending: Char?,
            c: Char,
        ): Char =
            when {
                pending == '\n' || c == '\n' -> '\n'
                pending == '\r' || c == '\r' -> '\r'
                else -> ' '
            }
    }
}
