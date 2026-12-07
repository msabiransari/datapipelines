package co.datapipelines.templates

import co.datapipelines.templates.DialectBindLexer.Prev
import co.datapipelines.templates.DialectBindLexer.State
import co.datapipelines.templates.DialectBindLexer.isComplete
import co.datapipelines.templates.TemplateExpression.Value
import co.datapipelines.typesystem.Dialect
import freemarker.core.Macro
import freemarker.core.TemplateElement

/**
 * #1135 r3 F1, r4 F1 — what the rendered statement of a pinned SQL template can bind, read without rendering it: the parse
 * tree is walked as the engine runs it, over [WalkPath]s that carry the [DialectBindLexer] state, the compression around
 * the output, the values the walk knows and the conditions each path already decided.
 *
 * - **Text** is read from each path's state, so a quote, a comment or a bind's name that spans a directive boundary reads
 *   as the concatenated statement does. Inside `<#compress>` the output is collapsed first ([Squeeze]), as the engine's
 *   compress writer does, and the lexer reads what remains.
 * - **Values**: an author's `<#assign>`/`<#local>`/`<#global>` (a captured body of plain text included), a macro's
 *   argument or default and a numeric loop variable are tracked per path when [TemplateExpression] can evaluate them; an
 *   interpolation of a known string is that text, of a numeric value digits. An interpolation whose value is not known
 *   is UNKNOWN output: text that could open or close a quote or a comment, form a bind or change one, so the path's
 *   statement is no longer read ([State.Unknown]). So is any value inside an escaping or output-format block.
 * - **Branches** (`#if`/`#elseif`/`#else`, `#switch`, `#attempt`/`#recover`, `#sep`): an arm whose condition is known
 *   false on a path is not taken, an arm known true takes every path that reaches it, and an undecided arm splits the
 *   path, each side remembering the condition's truth — so a later identical condition on that path takes the same arm.
 *   An assignment to a variable forgets every fact that read it.
 * - **Loops** (`#list`, `#items`) run their body zero or more times to a fixpoint; each iteration starts with the loop
 *   variables and every variable the body assigns unknown, so the fixpoint is finite. `#break`, `#continue`, `#return` and
 *   `#stop` route their paths to the construct they leave.
 * - **Macros**: a call (`<@m/>`, `<@alias.m/>`) runs the macro's body — in the library its alias names in the calling
 *   template's pinned `imports`, or the calling template itself — from the caller's output, with only its arguments and
 *   defaults known and no facts; `#nested` runs the call's own body in the caller's values. After the call the caller
 *   forgets every variable any loaded macro, or the call's body, may assign outside its own locals. A library's
 *   top-level text is never output, and a macro nobody calls emits nothing. A call that does not resolve, or recurses,
 *   is unknown output.
 * - **A mention** of the looked-for name in a directive or an interpolation that runs (`<#if end_user_id??>`, an
 *   unevaluated assignment, a captured body the walk cannot read) is a possible bind.
 * - Any other construct is unknown output.
 *
 * [definite] is set when a path forms the bind from text alone; [possible] when an unknown part could form it. A work
 * bound ([MAX_STEPS], [MAX_PATHS]) far above any template's needs ends the walk as unknown output.
 */
@Suppress("DEPRECATION", "TooManyFunctions", "LargeClass") // FreemarkerAst's internal-API dependency; one reader per node kind
internal class TemplateOutputWalk(
    private val registry: TemplateRegistry,
    dialect: Dialect,
    private val name: String,
) {
    private val machine = DialectBindLexer.Machine(dialect, name)
    private val mention = Regex("(?<![A-Za-z0-9_])${Regex.escape(name)}(?![A-Za-z0-9_])")
    private val units = HashMap<String, Unit?>()
    private val memo = HashMap<CallKey, CallResult>()
    private val active = ArrayList<String>()

    /** Every name a loaded macro may assign outside its own locals — forgotten by a caller after any call. */
    private val namespaceAssigned = LinkedHashSet<String>()
    private var steps = 0L

    /** A path formed the bind from text alone. */
    var definite = false
        private set

    /** An unknown or dynamic part could form the bind. */
    var possible = false
        private set

    /** One parsed template version and its macros by name. */
    private class Unit(
        val version: TemplateVersion,
        val root: TemplateElement?,
        val macros: Map<String, Macro>,
    )

    /** Where a body runs: its template, the call body `#nested` runs, and whether interpolations are escaped. */
    private class Frame(
        val unit: Unit,
        val nested: Nested?,
        val escaping: Boolean = false,
    )

    /** A call's body, the frame it was written in, and the caller's values and facts it runs with. */
    private class Nested(
        val body: List<TemplateElement>,
        val caller: Frame,
        val env: Map<String, Value>,
        val facts: Map<String, Boolean>,
    )

    /** Where `#break`, `#continue` and `#return` send their paths. */
    private class Flow(
        val breakTo: MutableSet<WalkPath>?,
        val continueTo: MutableSet<WalkPath>?,
        val returnTo: MutableSet<WalkPath>,
    )

    private data class CallKey(
        val macro: String,
        val values: Map<String, Value>,
        val entry: Set<Out>,
    )

    private class CallResult(
        val exit: Set<Out>,
        val definite: Boolean,
        val possible: Boolean,
    )

    private class OutOfBudget : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    /**
     * The states [root]'s rendered statement can END in (each name ended), or null when it does not parse. Sets
     * [definite] and [possible] on the way; an over-budget walk ends as [State.Unknown].
     */
    fun statementEnds(root: TemplateVersion): Set<State>? {
        val unit = unitOf(root) ?: return null
        val stopped = LinkedHashSet<WalkPath>()
        val ends =
            try {
                val start = setOf(WalkPath(DialectBindLexer.START, null, emptyMap(), emptyMap()))
                run(FreemarkerAst.topLevelOf(unit.root), start, Frame(unit, null), Flow(null, null, stopped)) + stopped
            } catch (_: OutOfBudget) {
                possible = true
                setOf(WalkPath(State.Unknown, null, emptyMap(), emptyMap()))
            }
        return ends.mapTo(LinkedHashSet()) { endName(it.lex) }
    }

    /** The statement ends: a name still being read ends here. */
    private fun endName(state: State): State {
        if (state is State.BindName) {
            nameEnded(state)
            return State.Normal(Prev.WORD)
        }
        return state
    }

    private fun nameEnded(state: State.BindName) {
        if (!machine.matchedWhole(state.match)) return
        if (state.dynamic) possible = true else definite = true
    }

    /** Whether a known path ends inside a quote, a quoted name or a block comment (unknown output aside). */
    fun broken(ends: Set<State>): Boolean = ends.any { it != State.Unknown && !it.isComplete() }

    /** Whether every state may end a statement (outside every quote and comment, nothing unknown). */
    fun complete(ends: Set<State>): Boolean = ends.all { it.isComplete() }

    private fun unitOf(version: TemplateVersion): Unit? =
        units.getOrPut("${version.id}@${version.version}") {
            val parsed = TemplateBodyParser.parse(version.body) as? BodyParse.Parsed ?: return@getOrPut null
            val root = parsed.template.rootTreeNode
            val macros = LinkedHashMap<String, Macro>()
            FreemarkerAst.visitExcludingComments(root) { element ->
                if (element is Macro && !element.isFunction) {
                    macros.putIfAbsent(element.name, element)
                    namespaceAssigned += Assignments.targets(FreemarkerAst.childrenOf(element), includeLocals = false)
                }
            }
            Unit(version, root, macros)
        }

    private fun run(
        elements: List<TemplateElement>,
        entry: Set<WalkPath>,
        frame: Frame,
        flow: Flow,
    ): Set<WalkPath> = elements.fold(entry) { paths, element -> if (paths.isEmpty()) paths else one(element, paths, frame, flow) }

    private fun one(
        element: TemplateElement,
        paths: Set<WalkPath>,
        frame: Frame,
        flow: Flow,
    ): Set<WalkPath> {
        charge(paths.size.toLong())
        if (paths.size > MAX_PATHS) throw OutOfBudget()
        val kind = FreemarkerAst.typeOf(element)
        if (kind !in SILENT) noteMention(element)
        return structure(kind, element, paths, frame, flow) ?: leaf(kind, element, paths, frame, flow)
    }

    /** The arms that descend: text, the silent nodes, blocks, conditionals and loops — null for any other kind. */
    @Suppress("CyclomaticComplexMethod") // one arm per node kind the engine runs
    private fun structure(
        kind: String,
        element: TemplateElement,
        paths: Set<WalkPath>,
        frame: Frame,
        flow: Flow,
    ): Set<WalkPath>? =
        when (kind) {
            FreemarkerAst.TEXT_BLOCK -> feed(paths, element.canonicalForm)
            FreemarkerAst.COMMENT, FreemarkerAst.MACRO, SETTING, FLUSH -> paths
            FreemarkerAst.ASSIGNMENT -> assign(element, paths)
            ASSIGNMENTS -> assignAll(element, paths)
            FreemarkerAst.MIXED_CONTENT, NO_ESCAPE, NO_AUTO_ESC -> run(FreemarkerAst.childrenOf(element), paths, frame, flow)
            ESCAPE, AUTO_ESC, OUTPUT_FORMAT -> run(FreemarkerAst.childrenOf(element), paths, Frame(frame.unit, frame.nested, true), flow)
            COMPRESS -> compress(element, paths, frame, flow)
            FreemarkerAst.IF_BLOCK -> branches(FreemarkerAst.childrenOf(element), paths, frame, flow)
            FreemarkerAst.CONDITIONAL_BLOCK -> branches(listOf(element), paths, frame, flow)
            SWITCH -> switch(element, paths, frame, flow)
            FreemarkerAst.ITERATOR_BLOCK -> list(element, paths, frame, flow)
            LIST_ELSE -> FreemarkerAst.childrenOf(element).flatMapTo(LinkedHashSet()) { one(it, paths, frame, flow) }
            ELSE_OF_LIST -> run(FreemarkerAst.childrenOf(element), paths, frame, flow)
            ITEMS -> loop(FreemarkerAst.childrenOf(element), paths, frame, flow.returnTo, loopVariables(element), null)
            SEP -> paths + run(FreemarkerAst.childrenOf(element), paths, frame, flow)
            else -> null
        }

    /** The arms that emit, call or route: interpolations, calls, the flow directives — any other kind is unknown output. */
    @Suppress("CyclomaticComplexMethod") // one arm per node kind the engine runs
    private fun leaf(
        kind: String,
        element: TemplateElement,
        paths: Set<WalkPath>,
        frame: Frame,
        flow: Flow,
    ): Set<WalkPath> =
        when (kind) {
            ATTEMPT -> attempt(element, paths, frame, flow)
            BREAK -> route(paths, flow.breakTo ?: flow.returnTo)
            CONTINUE -> route(paths, flow.continueTo ?: flow.returnTo)
            RETURN, STOP -> route(paths, flow.returnTo)
            CAPTURE -> capture(element, paths)
            FreemarkerAst.DOLLAR_VARIABLE -> paths.flatMapTo(LinkedHashSet()) { interpolate(it, element, frame) }
            NUMERICAL_OUTPUT -> paths.mapTo(LinkedHashSet()) { unknownOutput(it) }
            FreemarkerAst.UNIFIED_CALL -> call(element, paths, frame)
            MACRO_BODY_CALL -> nested(paths, frame)
            else -> paths.mapTo(LinkedHashSet()) { unknownOutput(it) }
        }

    /** [paths] leave by `#break`, `#continue`, `#return` or `#stop`: nothing falls through. */
    private fun route(
        paths: Set<WalkPath>,
        target: MutableSet<WalkPath>,
    ): Set<WalkPath> {
        target += paths
        return emptySet()
    }

    private fun noteMention(element: TemplateElement) {
        val kind = FreemarkerAst.typeOf(element)
        if (kind == FreemarkerAst.ASSIGNMENT || kind == CAPTURE) return // judged where the value is (not) evaluated
        if (mention.containsMatchIn(FreemarkerAst.ownText(element))) possible = true
    }

    private fun unknownOutput(path: WalkPath): WalkPath {
        possible = true
        return path.copy(lex = State.Unknown)
    }

    // ---- values ----------------------------------------------------------------------------------------------------

    private fun assign(
        element: TemplateElement,
        paths: Set<WalkPath>,
    ): Set<WalkPath> {
        val text = FreemarkerAst.ownText(element)
        val assignment = Assignments.parse(text) ?: return paths.mapTo(LinkedHashSet()) { it.forget(TemplateExpression.variables(text)) }
        return paths.mapTo(LinkedHashSet()) { path ->
            val value = assignment.valueOn(path.env, path.facts)
            if (value == null && mention.containsMatchIn(assignment.expression)) possible = true
            path.assign(assignment.target, value)
        }
    }

    /** `<#assign a = 1 b = 2>` (and `in ns`): each child in order; a namespace target makes every target unknown. */
    private fun assignAll(
        element: TemplateElement,
        paths: Set<WalkPath>,
    ): Set<WalkPath> {
        val children = FreemarkerAst.childrenOf(element)
        val texts = children.map { FreemarkerAst.ownText(it) }
        if (texts.any { text -> Assignments.parse(text)?.target in Assignments.KEYWORD_TARGETS }) {
            val targets = texts.mapNotNull { Assignments.parse(it)?.target }.toSet()
            texts.forEach { if (mention.containsMatchIn(it)) possible = true }
            return paths.mapTo(LinkedHashSet()) { it.forget(targets) }
        }
        return children.fold(paths) { acc, child -> assign(child, acc) }
    }

    /** `<#assign x>…</#assign>`: plain text is a known value; anything else is unknown, and a mention in it possible. */
    private fun capture(
        element: TemplateElement,
        paths: Set<WalkPath>,
    ): Set<WalkPath> {
        val target = CAPTURE_TARGET.find(FreemarkerAst.ownText(element))?.groupValues?.get(1) ?: return paths.also { captured(element) }
        val children = FreemarkerAst.childrenOf(element)
        val text =
            children
                .takeIf { all -> all.all { FreemarkerAst.typeOf(it) == FreemarkerAst.TEXT_BLOCK } }
                ?.joinToString("") { it.canonicalForm }
        if (text == null) captured(element)
        return paths.mapTo(LinkedHashSet()) { it.assign(target, text?.let(Value::Text)) }
    }

    private fun captured(element: TemplateElement) {
        FreemarkerAst.visitExcludingComments(element) { inner ->
            val text = if (FreemarkerAst.typeOf(inner) == FreemarkerAst.TEXT_BLOCK) inner.canonicalForm else FreemarkerAst.ownText(inner)
            if (mention.containsMatchIn(text)) possible = true
        }
    }

    private fun interpolate(
        path: WalkPath,
        element: TemplateElement,
        frame: Frame,
    ): Set<WalkPath> {
        if (frame.escaping) return setOf(unknownOutput(path))
        val expression = INTERPOLATION.matchEntire(FreemarkerAst.ownText(element))?.groupValues?.get(1) ?: return setOf(unknownOutput(path))
        val computer = expression.endsWith(COMPUTER_FORMAT)
        val value = TemplateExpression.evaluate(expression.removeSuffix(COMPUTER_FORMAT), path.env, path.facts)
        return when {
            value is Value.Text && !computer -> feed(setOf(path), value.text)
            value is Value.Number -> feed(setOf(path), value.digits)
            value == Value.Digits -> digits(path)
            else -> setOf(unknownOutput(path))
        }
    }

    // ---- branches --------------------------------------------------------------------------------------------------

    private fun branches(
        blocks: List<TemplateElement>,
        paths: Set<WalkPath>,
        frame: Frame,
        flow: Flow,
    ): Set<WalkPath> {
        val out = LinkedHashSet<WalkPath>()
        var remaining: Set<WalkPath> = paths
        for (block in blocks) {
            if (remaining.isEmpty()) break
            noteMention(block)
            val condition = CONDITION.matchEntire(FreemarkerAst.ownText(block))?.groupValues?.get(2)
            val (taken, passed) = if (condition == null) remaining to emptySet() else split(remaining, condition.trim())
            out += run(FreemarkerAst.childrenOf(block), taken, frame, flow)
            remaining = passed
        }
        return out + remaining
    }

    /** The paths that take an arm guarded by [condition], and those that go on to the next arm. */
    private fun split(
        paths: Set<WalkPath>,
        condition: String,
    ): Pair<Set<WalkPath>, Set<WalkPath>> {
        val taken = LinkedHashSet<WalkPath>()
        val passed = LinkedHashSet<WalkPath>()
        paths.forEach { path ->
            val truth = path.facts[condition] ?: TemplateExpression.truth(condition, path.env, path.facts)
            if (truth != false) taken += path.assume(condition, holds = true)
            if (truth != true) passed += path.assume(condition, holds = false)
        }
        return taken to passed
    }

    private fun switch(
        element: TemplateElement,
        paths: Set<WalkPath>,
        frame: Frame,
        flow: Flow,
    ): Set<WalkPath> {
        val subject = FreemarkerAst.ownText(element).removePrefix("#switch").trim()
        val cases = FreemarkerAst.childrenOf(element)
        val exit = LinkedHashSet<WalkPath>()
        val caseFlow = Flow(breakTo = exit, continueTo = flow.continueTo, returnTo = flow.returnTo)
        val fallsThrough = cases.none { FreemarkerAst.ownText(it).startsWith("#on") }
        val starts = cases.map { LinkedHashSet<WalkPath>() }
        paths.forEach { path ->
            caseStarts(subject, cases, path).forEach { index -> if (index == NO_CASE) exit += path else starts[index] += path }
        }
        var carried = emptySet<WalkPath>()
        cases.forEachIndexed { index, case ->
            noteMention(case)
            carried = run(FreemarkerAst.childrenOf(case), starts[index] + if (fallsThrough) carried else emptySet(), frame, caseFlow)
            if (!fallsThrough) exit += carried
        }
        return exit + carried
    }

    /**
     * Where [path] enters the switch: the first case whose value equals the subject when both are known (else the
     * `#default`, else past the switch, [NO_CASE]); every case, and past the switch when it has no `#default`, otherwise.
     */
    private fun caseStarts(
        subject: String,
        cases: List<TemplateElement>,
        path: WalkPath,
    ): List<Int> {
        val defaultAt = cases.indexOfFirst { FreemarkerAst.ownText(it).startsWith("#default") }
        val every = cases.indices.toList() + listOfNotNull(NO_CASE.takeIf { defaultAt < 0 })
        val value = TemplateExpression.evaluate(subject, path.env, path.facts) ?: return every
        val values =
            cases.mapIndexed { index, case ->
                if (index == defaultAt) {
                    emptyList()
                } else {
                    CallArguments.positional(FreemarkerAst.ownText(case).substringAfter(' ', "")).orEmpty().map {
                        TemplateExpression.evaluate(it, path.env, path.facts)
                    }
                }
            }
        if (values.flatten().any { it == null }) return every
        val first = values.indexOfFirst { value in it }
        return listOf(
            if (first >= 0) {
                first
            } else if (defaultAt >= 0) {
                defaultAt
            } else {
                NO_CASE
            },
        )
    }

    private fun attempt(
        element: TemplateElement,
        paths: Set<WalkPath>,
        frame: Frame,
        flow: Flow,
    ): Set<WalkPath> {
        val (recovery, body) = FreemarkerAst.childrenOf(element).partition { FreemarkerAst.typeOf(it) == RECOVERY }
        // An #attempt buffers its output and discards it on failure: the recovery starts from the entry paths.
        return run(body, paths, frame, flow) + recovery.flatMapTo(LinkedHashSet()) { run(FreemarkerAst.childrenOf(it), paths, frame, flow) }
    }

    private fun compress(
        element: TemplateElement,
        paths: Set<WalkPath>,
        frame: Frame,
        flow: Flow,
    ): Set<WalkPath> {
        // A compress inside a compress collapses already-collapsed text in a way this walk does not model.
        if (paths.any { it.squeeze != null }) return paths.mapTo(LinkedHashSet()) { unknownOutput(it) }
        val inside = run(FreemarkerAst.childrenOf(element), paths.mapTo(LinkedHashSet()) { it.copy(squeeze = Squeeze.OPENED) }, frame, flow)
        return inside.mapTo(LinkedHashSet()) { it.copy(squeeze = null) }
    }

    // ---- loops -----------------------------------------------------------------------------------------------------

    /** `#list … as x` loops its body; a `#list` wrapping `#items` runs its body at most once (`#items` loops). */
    private fun list(
        element: TemplateElement,
        paths: Set<WalkPath>,
        frame: Frame,
        flow: Flow,
    ): Set<WalkPath> {
        val body = FreemarkerAst.childrenOf(element)
        if (hasItems(body)) return paths + run(body, paths, frame, flow)
        val text = FreemarkerAst.ownText(element)
        val range = RANGE_LOOP.matchEntire(text)?.groupValues?.get(1)
        return loop(body, paths, frame, flow.returnTo, loopVariables(element), range)
    }

    private fun loopVariables(element: TemplateElement): Set<String> =
        LOOP_VARIABLES
            .find(FreemarkerAst.ownText(element))
            ?.groupValues
            ?.drop(1)
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()

    private fun hasItems(body: List<TemplateElement>): Boolean =
        body.any { child ->
            when (FreemarkerAst.typeOf(child)) {
                ITEMS -> true
                FreemarkerAst.ITERATOR_BLOCK -> false
                else -> hasItems(FreemarkerAst.childrenOf(child))
            }
        }

    /**
     * Zero or more runs of [body] from [entry], to a fixpoint. Each iteration starts with the loop [variables] (the
     * numeric [range] variable as digits) and every variable the body assigns unknown; after the loop they are unknown.
     */
    @Suppress("LongParameterList") // the loop's frame, its exits and its variables
    private fun loop(
        body: List<TemplateElement>,
        entry: Set<WalkPath>,
        frame: Frame,
        returnTo: MutableSet<WalkPath>,
        variables: Set<String>,
        range: String?,
    ): Set<WalkPath> {
        val varying = variables + Assignments.targets(body, includeLocals = true)
        val seen = LinkedHashSet<WalkPath>()
        val breaks = LinkedHashSet<WalkPath>()
        val outputs = LinkedHashSet<WalkPath>()
        var frontier: Set<WalkPath> =
            entry.mapTo(LinkedHashSet()) { iteration(it, varying, range) }.filterTo(LinkedHashSet()) { seen.add(it) }
        while (frontier.isNotEmpty()) {
            val continues = LinkedHashSet<WalkPath>()
            val out = run(body, frontier, frame, Flow(breakTo = breaks, continueTo = continues, returnTo = returnTo)) + continues
            outputs += out
            frontier = out.mapTo(LinkedHashSet()) { iteration(it, varying, range) }.filterTo(LinkedHashSet()) { seen.add(it) }
        }
        return (entry + outputs + breaks).mapTo(LinkedHashSet()) { it.forget(variables) }
    }

    private fun iteration(
        path: WalkPath,
        varying: Set<String>,
        range: String?,
    ): WalkPath = path.forget(varying).let { if (range == null) it else it.assign(range, Value.Digits) }

    // ---- text ------------------------------------------------------------------------------------------------------

    /** [text] written on each of [paths], through the compression around it. */
    private fun feed(
        paths: Set<WalkPath>,
        text: String,
    ): Set<WalkPath> {
        charge(text.length.toLong() * paths.size)
        return paths.mapTo(LinkedHashSet()) { path -> write(path, text) }
    }

    private fun write(
        path: WalkPath,
        text: String,
    ): WalkPath {
        if (path.lex == State.Unknown) return path
        val squeeze = path.squeeze ?: return path.copy(lex = read(path.lex, text))
        var lex = path.lex
        var start = squeeze.start
        var pending = squeeze.pending
        text.forEach { c ->
            if (Character.isWhitespace(c)) {
                pending = Squeeze.extend(pending, c)
            } else {
                val run = pending
                if (!start && run != null) lex = read(lex, run.toString())
                lex = read(lex, c.toString())
                start = false
                pending = null
            }
        }
        return path.copy(lex = lex, squeeze = Squeeze(start, if (start) null else pending))
    }

    private fun read(
        start: State,
        text: String,
    ): State {
        if (start == State.Unknown) return start
        var state = start
        var i = 0
        while (i < text.length) {
            val step = machine.next(state, text[i])
            if (step.event == DialectBindLexer.Event.BIND_ENDED) nameEnded(state as State.BindName)
            state = step.state
            if (step.consumed) i++
        }
        return state
    }

    /** A non-empty run of digits of unknown length written on [path] (a numeric loop variable). */
    @Suppress("CyclomaticComplexMethod") // one arm per lexical context
    private fun digits(path: WalkPath): Set<WalkPath> {
        val held = path.squeeze?.takeIf { !it.start }?.pending
        val lex = if (held != null) read(path.lex, held.toString()) else path.lex
        val squeeze = path.squeeze?.let { Squeeze(start = false, pending = null) }
        val states =
            when (lex) {
                is State.Normal -> {
                    listOf(State.Normal(machine.lookBehind(lex.prev, '0')))
                }

                is State.BindName -> {
                    listOf(State.BindName(digitRun(lex.match), dynamic = true).also { if (it.match != 0L) possible = true })
                }

                is State.Quoted -> {
                    listOf(lex.copy(escaping = false))
                }

                is State.Bracket -> {
                    if (lex.closing) listOf(State.Normal(Prev.WORD)) else listOf(lex)
                }

                State.LineComment -> {
                    listOf(lex)
                }

                is State.BlockComment -> {
                    listOf(lex.copy(star = false, slash = false))
                }

                is State.DollarBody -> {
                    listOf(lex.copy(matched = 0))
                }

                is State.OracleBody -> {
                    listOf(lex.copy(closing = false), lex.copy(closing = true))
                }

                is State.DollarTag -> {
                    if (lex.tag.isEmpty()) listOf(State.Normal(Prev.WORD)) else listOf(State.Unknown)
                }

                State.OracleOpen, State.Unknown -> {
                    listOf(State.Unknown)
                }
            }
        if (State.Unknown in states) possible = true
        return states.mapTo(LinkedHashSet()) { path.copy(lex = it, squeeze = squeeze) }
    }

    /** The positions a name can reach from [match] through a non-empty run of digits. */
    private fun digitRun(match: Long): Long {
        var all = 0L
        var frontier = match
        while (frontier != 0L) {
            var next = 0L
            for (k in name.indices) {
                if ((frontier ushr k) and 1L == 1L && name[k].isDigit()) next = next or (1L shl (k + 1))
            }
            frontier = next and all.inv()
            all = all or next
        }
        return all
    }

    // ---- calls -----------------------------------------------------------------------------------------------------

    private fun call(
        element: TemplateElement,
        paths: Set<WalkPath>,
        frame: Frame,
    ): Set<WalkPath> {
        val description = FreemarkerAst.ownText(element)
        val callee = CALLEE.find(description)?.groupValues
        val target = callee?.let { resolve(frame.unit, it[1], it[2]) }
        if (callee == null || target == null) return paths.mapTo(LinkedHashSet()) { unknownOutput(it) }
        val key = target.let { (unit, macro) -> "${unit.version.id}@${unit.version.version}#${macro.name}" }
        if (key in active) return paths.mapTo(LinkedHashSet()) { unknownOutput(it) }
        val body = FreemarkerAst.childrenOf(element)
        val forgotten = namespaceAssigned + Assignments.targets(body, includeLocals = false)
        val out = LinkedHashSet<WalkPath>()
        paths.groupBy { it.env to it.facts }.forEach { (scope, group) ->
            val (env, facts) = scope
            val values = bindArguments(target.second, description.substring(callee[0].length), env, facts)
            val nested = Nested(body, frame, env, facts).takeIf { body.isNotEmpty() }
            val exits = enter(target, key, values, group.mapTo(LinkedHashSet()) { it.out }, nested)
            exits.forEach { exit -> out += WalkPath(exit.lex, exit.squeeze, env, facts).forget(forgotten + namespaceAssigned) }
        }
        return out
    }

    /** Runs the resolved macro's body for one call, memoized when the call has no nested body. */
    private fun enter(
        target: Pair<Unit, Macro>,
        key: String,
        values: Map<String, Value>,
        entry: Set<Out>,
        nested: Nested?,
    ): Set<Out> {
        val (unit, macro) = target
        val memoKey = CallKey(key, values, entry).takeIf { nested == null }
        val cached = memoKey?.let { memo[it] }
        if (cached != null) {
            if (cached.definite) definite = true
            if (cached.possible) possible = true
            return cached.exit
        }
        val (wasDefinite, wasPossible) = definite to possible
        definite = false
        possible = false
        active += key
        val returned = LinkedHashSet<WalkPath>()
        try {
            val start = entry.mapTo(LinkedHashSet()) { WalkPath(it.lex, it.squeeze, values, emptyMap()) }
            val exit =
                (run(FreemarkerAst.childrenOf(macro), start, Frame(unit, nested), Flow(null, null, returned)) + returned)
                    .mapTo(LinkedHashSet()) { it.out }
            memoKey?.let { memo[it] = CallResult(exit, definite, possible) }
            return exit
        } finally {
            active.removeAt(active.lastIndex)
            definite = definite || wasDefinite
            possible = possible || wasPossible
        }
    }

    /** `#nested`: the call's body runs in the caller's frame and values; the macro's own values resume after it. */
    private fun nested(
        paths: Set<WalkPath>,
        frame: Frame,
    ): Set<WalkPath> {
        val nested = frame.nested ?: return paths
        val forgotten = Assignments.targets(nested.body, includeLocals = true) + namespaceAssigned
        val out = LinkedHashSet<WalkPath>()
        paths.groupBy { it.env to it.facts }.forEach { (scope, group) ->
            val returned = LinkedHashSet<WalkPath>()
            val start = group.mapTo(LinkedHashSet()) { WalkPath(it.lex, it.squeeze, nested.env, nested.facts) }
            val exits = run(nested.body, start, nested.caller, Flow(null, null, returned)) + returned
            exits.forEach { out += WalkPath(it.lex, it.squeeze, scope.first, scope.second).forget(forgotten) }
        }
        return out
    }

    /** `m` in [unit] itself, or `alias.m` in the library [unit]'s pinned `imports` names by that alias. */
    private fun resolve(
        unit: Unit,
        first: String,
        second: String,
    ): Pair<Unit, Macro>? {
        if (second.isEmpty()) return unit.macros[first]?.let { unit to it }
        val libraryUnit =
            unit.version.imports
                .firstOrNull { it.alias == first && it.isSafeToSynthesize() }
                ?.let { registry.lookup(it.id, it.version) }
                ?.takeIf { it.isLibrary }
                ?.let { unitOf(it) }
        return libraryUnit?.macros?.get(second)?.let { libraryUnit to it }
    }

    /** The macro's parameters with a value the walk can name: an argument evaluated in the caller's values, or a default. */
    private fun bindArguments(
        macro: Macro,
        arguments: String,
        env: Map<String, Value>,
        facts: Map<String, Boolean>,
    ): Map<String, Value> {
        val parameters = macro.argumentNames.toList()
        val defaults = CallArguments.named(FreemarkerAst.ownText(macro).substringAfter(macro.name, "")).orEmpty()
        val supplied = CallArguments.named(arguments) ?: CallArguments.positional(arguments)?.let { parameters.zip(it).toMap() }.orEmpty()
        return parameters
            .mapNotNull { parameter ->
                val argument = supplied[parameter]
                val value =
                    if (argument != null) {
                        TemplateExpression.evaluate(argument, env, facts)
                    } else {
                        defaults[parameter]?.let { TemplateExpression.evaluate(it, emptyMap()) }
                    }
                value?.let { parameter to it }
            }.toMap()
    }

    private fun charge(cost: Long) {
        steps += cost
        if (steps > MAX_STEPS) throw OutOfBudget()
    }

    companion object {
        /** The most character-state steps one walk spends before it ends as unknown output. */
        const val MAX_STEPS = 20_000_000L

        /** The most paths one point of a walk may hold before it ends as unknown output. */
        const val MAX_PATHS = 4_096

        /** [caseStarts]' answer for a path that enters no case. */
        private const val NO_CASE = -1

        private const val SWITCH = "freemarker.core.SwitchBlock"
        private const val LIST_ELSE = "freemarker.core.ListElseContainer"
        private const val ELSE_OF_LIST = "freemarker.core.ElseOfList"
        private const val ITEMS = "freemarker.core.Items"
        private const val SEP = "freemarker.core.Sep"
        private const val ATTEMPT = "freemarker.core.AttemptBlock"
        private const val RECOVERY = "freemarker.core.RecoveryBlock"
        private const val BREAK = "freemarker.core.BreakInstruction"
        private const val CONTINUE = "freemarker.core.ContinueInstruction"
        private const val RETURN = "freemarker.core.ReturnInstruction"
        private const val STOP = "freemarker.core.StopInstruction"
        private const val CAPTURE = "freemarker.core.BlockAssignment"
        private const val ASSIGNMENTS = "freemarker.core.AssignmentInstruction"
        private const val SETTING = "freemarker.core.PropertySetting"
        private const val FLUSH = "freemarker.core.FlushInstruction"
        private const val NUMERICAL_OUTPUT = "freemarker.core.NumericalOutput"
        private const val MACRO_BODY_CALL = "freemarker.core.BodyInstruction"
        private const val COMPRESS = "freemarker.core.CompressedBlock"
        private const val ESCAPE = "freemarker.core.EscapeBlock"
        private const val NO_ESCAPE = "freemarker.core.NoEscapeBlock"
        private const val AUTO_ESC = "freemarker.core.AutoEscBlock"
        private const val NO_AUTO_ESC = "freemarker.core.NoAutoEscBlock"
        private const val OUTPUT_FORMAT = "freemarker.core.OutputFormatBlock"

        /** Nodes whose own text is not judged for a mention: text, comments, an uncalled definition, `#nested`. */
        private val SILENT = setOf(FreemarkerAst.TEXT_BLOCK, FreemarkerAst.COMMENT, FreemarkerAst.MACRO, MACRO_BODY_CALL)

        /** `@m` or `@alias.m`, then the arguments. */
        private val CALLEE = Regex("^@([A-Za-z_][A-Za-z0-9_]*)(?:\\.([A-Za-z_][A-Za-z0-9_]*))?(?=\\s|$)")

        /** `${expression}`. */
        private val INTERPOLATION = Regex("^\\$\\{(.*)}$", RegexOption.DOT_MATCHES_ALL)

        private const val COMPUTER_FORMAT = "?c"

        /** `#if c` / `#elseif c` — the condition; `#else` carries none. */
        private val CONDITION = Regex("^#(if|elseif) (.*)$", RegexOption.DOT_MATCHES_ALL)

        /** `#assign x` (a captured body) — the target. */
        private val CAPTURE_TARGET = Regex("^#(?:assign|local|global) ([A-Za-z_][A-Za-z0-9_]*)")

        /** `#list 1..N as K` (any range from a non-negative literal): `K` is digits. */
        private val RANGE_LOOP = Regex("^#list [0-9]+\\s*\\.\\.[^ ]*(?: [^ ]+)* as ([A-Za-z_][A-Za-z0-9_]*)$")

        /** `as k` or `as k, v` — one or two loop variables. */
        private val LOOP_VARIABLES = Regex("""\bas\s+([A-Za-z_][A-Za-z0-9_]*)(?:\s*,\s*([A-Za-z_][A-Za-z0-9_]*))?""")
    }
}
