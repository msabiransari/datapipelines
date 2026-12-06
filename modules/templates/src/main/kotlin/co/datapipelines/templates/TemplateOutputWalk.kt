package co.datapipelines.templates

import co.datapipelines.templates.DialectBindLexer.Prev
import co.datapipelines.templates.DialectBindLexer.State
import co.datapipelines.templates.DialectBindLexer.isComplete
import co.datapipelines.typesystem.Dialect
import freemarker.core.Macro
import freemarker.core.TemplateElement

/**
 * #1135 r3 F1 — what the rendered statement of a pinned SQL template can bind, read without rendering it: the parse
 * tree is walked as the engine would run it, with the [DialectBindLexer] state carried through every path. The walk is
 * an abstract interpretation over the reader's finite states:
 *
 * - **Text** is read from each state the walk can be in at that point, so a quote, a comment or a bind's name that
 *   spans a directive boundary reads as the concatenated statement does.
 * - **Branches** (`#if`/`#elseif`/`#else`, `#switch` with its fall-through, `#attempt`/`#recover`, `#sep`) are read
 *   independently from the same entry states and their exits joined; a branch with no `#else` joins its entry.
 * - **Loops** (`#list`, `#items`) are read to a fixpoint over zero or more iterations; `#break`, `#continue`, `#return`
 *   and `#stop` route their states to the construct they leave.
 * - **Macros**: a call (`<@m/>`, `<@alias.m/>`) runs the macro's body — in the library its alias names in the calling
 *   template's pinned `imports`, or the calling template itself — from the caller's states, `#nested` running the call's
 *   own body in the caller's frame. A library's top-level text is never output (an import discards it), and a macro
 *   nobody calls emits nothing. A call that does not resolve, or that recurses, is unknown output.
 * - **Interpolations** are values, never read as text unless their value is known: a macro parameter bound to a string
 *   literal at the call site (or a default) is that text; a numeric range's loop variable is digits; anything else is
 *   *opaque structure*: text of name characters and neutral punctuation that opens no quote or comment and holds no
 *   `:` (templates.md §4.4: `${}` is for structure; a parent or a tier key inside one is refused at save). An opaque or
 *   digit value that can spell part of a bind's name makes that bind possible, never certain.
 * - **A mention** of the looked-for name in any directive or interpolation that runs (`<#if end_user_id??>`,
 *   `${":end_user_id"}`, a captured `<#assign x>` body) is a possible bind: a value an expression builds is not text.
 * - Any other construct is unknown output.
 *
 * [definite] is set when a path forms the bind from text alone; [possible] when an unknown or a dynamic part could form
 * it. A work bound ([MAX_STEPS]) far above any template's text ends the walk as unknown output.
 */
@Suppress("DEPRECATION", "TooManyFunctions") // FreemarkerAst's deliberate internal-API dependency; one reader per node kind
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

    /** A value the walk can name: known text, digits, or opaque structure (null). */
    private sealed interface Value {
        data class Text(
            val text: String,
        ) : Value

        data object Digits : Value
    }

    /** Where a body runs: its template, its known values, and the call body `#nested` runs. */
    private class Frame(
        val unit: Unit,
        val values: Map<String, Value>,
        val nested: Nested?,
    )

    private class Nested(
        val body: List<TemplateElement>,
        val caller: Frame,
    )

    /** Where `#break`, `#continue` and `#return` send their states. */
    private class Flow(
        val breakTo: MutableSet<State>?,
        val continueTo: MutableSet<State>?,
        val returnTo: MutableSet<State>,
    )

    private data class CallKey(
        val macro: String,
        val values: Map<String, Value>,
        val entry: Set<State>,
    )

    private class CallResult(
        val exit: Set<State>,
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
        val stopped = mutableSetOf<State>()
        val ends =
            try {
                val flow = Flow(breakTo = null, continueTo = null, returnTo = stopped)
                run(FreemarkerAst.topLevelOf(unit.root), setOf(DialectBindLexer.START), Frame(unit, emptyMap(), null), flow) + stopped
            } catch (_: OutOfBudget) {
                possible = true
                setOf(State.Unknown)
            }
        return ends.mapTo(LinkedHashSet()) { endName(it) }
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
                if (element is Macro && !element.isFunction) macros.putIfAbsent(element.name, element)
            }
            Unit(version, root, macros)
        }

    private fun run(
        elements: List<TemplateElement>,
        entry: Set<State>,
        frame: Frame,
        flow: Flow,
    ): Set<State> = elements.fold(entry) { states, element -> if (states.isEmpty()) states else one(element, states, frame, flow) }

    private fun one(
        element: TemplateElement,
        states: Set<State>,
        frame: Frame,
        flow: Flow,
    ): Set<State> {
        charge(1)
        val kind = FreemarkerAst.typeOf(element)
        if (kind !in SILENT) noteMention(element)
        return structure(kind, element, states, frame, flow) ?: leaf(kind, element, states, frame, flow)
    }

    /** The arms that descend: text, the silent nodes, blocks, conditionals and loops — null for any other kind. */
    @Suppress("CyclomaticComplexMethod") // one arm per node kind the engine runs
    private fun structure(
        kind: String,
        element: TemplateElement,
        states: Set<State>,
        frame: Frame,
        flow: Flow,
    ): Set<State>? =
        when (kind) {
            FreemarkerAst.TEXT_BLOCK -> {
                feed(states, element.canonicalForm)
            }

            FreemarkerAst.COMMENT, FreemarkerAst.MACRO, FreemarkerAst.ASSIGNMENT, ASSIGNMENTS, SETTING, FLUSH -> {
                states
            }

            FreemarkerAst.MIXED_CONTENT, COMPRESS, ESCAPE, NO_ESCAPE, AUTO_ESC, NO_AUTO_ESC, OUTPUT_FORMAT -> {
                run(FreemarkerAst.childrenOf(element), states, frame, flow)
            }

            FreemarkerAst.IF_BLOCK -> {
                branches(FreemarkerAst.childrenOf(element), states, frame, flow)
            }

            FreemarkerAst.CONDITIONAL_BLOCK -> {
                branches(listOf(element), states, frame, flow)
            }

            SWITCH -> {
                switch(element, states, frame, flow)
            }

            FreemarkerAst.ITERATOR_BLOCK -> {
                list(element, states, frame, flow)
            }

            LIST_ELSE -> {
                FreemarkerAst.childrenOf(element).flatMapTo(LinkedHashSet()) { one(it, states, frame, flow) }
            }

            ELSE_OF_LIST -> {
                run(FreemarkerAst.childrenOf(element), states, frame, flow)
            }

            ITEMS -> {
                loop(FreemarkerAst.childrenOf(element), states, frame, flow.returnTo)
            }

            SEP -> {
                states + run(FreemarkerAst.childrenOf(element), states, frame, flow)
            }

            else -> {
                null
            }
        }

    /** The arms that emit, call or route: interpolations, calls, the flow directives — any other kind is unknown output. */
    @Suppress("CyclomaticComplexMethod") // one arm per node kind the engine runs
    private fun leaf(
        kind: String,
        element: TemplateElement,
        states: Set<State>,
        frame: Frame,
        flow: Flow,
    ): Set<State> =
        when (kind) {
            ATTEMPT -> {
                attempt(element, states, frame, flow)
            }

            BREAK -> {
                route(states, flow.breakTo ?: flow.returnTo)
            }

            CONTINUE -> {
                route(states, flow.continueTo ?: flow.returnTo)
            }

            RETURN, STOP -> {
                route(states, flow.returnTo)
            }

            CAPTURE -> {
                states.also { captured(element) }
            }

            FreemarkerAst.DOLLAR_VARIABLE -> {
                interpolate(states, valueOf(element, frame))
            }

            NUMERICAL_OUTPUT -> {
                interpolate(states, null)
            }

            FreemarkerAst.UNIFIED_CALL -> {
                call(element, states, frame)
            }

            MACRO_BODY_CALL -> {
                nested(states, frame)
            }

            else -> {
                unknown()
            }
        }

    /** [states] leave by `#break`, `#continue`, `#return` or `#stop`: nothing falls through. */
    private fun route(
        states: Set<State>,
        target: MutableSet<State>,
    ): Set<State> {
        target += states
        return emptySet()
    }

    private fun noteMention(element: TemplateElement) {
        if (mention.containsMatchIn(FreemarkerAst.ownText(element))) possible = true
    }

    /** A captured `<#assign x>…</#assign>` body is output later, through an interpolation: a mention in it is possible. */
    private fun captured(element: TemplateElement) {
        FreemarkerAst.visitExcludingComments(element) { inner ->
            val text = if (FreemarkerAst.typeOf(inner) == FreemarkerAst.TEXT_BLOCK) inner.canonicalForm else FreemarkerAst.ownText(inner)
            if (mention.containsMatchIn(text)) possible = true
        }
    }

    private fun unknown(): Set<State> {
        possible = true
        return setOf(State.Unknown)
    }

    private fun branches(
        blocks: List<TemplateElement>,
        states: Set<State>,
        frame: Frame,
        flow: Flow,
    ): Set<State> {
        val out = LinkedHashSet<State>()
        blocks.forEach { block ->
            noteMention(block)
            out += run(FreemarkerAst.childrenOf(block), states, frame, flow)
        }
        val exhaustive = blocks.lastOrNull()?.let { FreemarkerAst.ownText(it).startsWith("#else") } == true
        if (!exhaustive) out += states
        return out
    }

    private fun switch(
        element: TemplateElement,
        states: Set<State>,
        frame: Frame,
        flow: Flow,
    ): Set<State> {
        val cases = FreemarkerAst.childrenOf(element)
        val exit = LinkedHashSet<State>()
        val caseFlow = Flow(breakTo = exit, continueTo = flow.continueTo, returnTo = flow.returnTo)
        val fallsThrough = cases.none { FreemarkerAst.ownText(it).startsWith("#on") }
        var carried = emptySet<State>()
        cases.forEach { case ->
            noteMention(case)
            carried = run(FreemarkerAst.childrenOf(case), states + if (fallsThrough) carried else emptySet(), frame, caseFlow)
            if (!fallsThrough) exit += carried
        }
        exit += carried
        if (cases.none { FreemarkerAst.ownText(it).startsWith("#default") }) exit += states
        return exit
    }

    private fun attempt(
        element: TemplateElement,
        states: Set<State>,
        frame: Frame,
        flow: Flow,
    ): Set<State> {
        val (recovery, body) = FreemarkerAst.childrenOf(element).partition { FreemarkerAst.typeOf(it) == RECOVERY }
        return run(body, states, frame, flow) +
            recovery.flatMapTo(LinkedHashSet()) { run(FreemarkerAst.childrenOf(it), states, frame, flow) }
    }

    /** `#list … as x` loops its body; a `#list` wrapping `#items` runs its body at most once (`#items` loops). */
    private fun list(
        element: TemplateElement,
        states: Set<State>,
        frame: Frame,
        flow: Flow,
    ): Set<State> {
        val body = FreemarkerAst.childrenOf(element)
        if (hasItems(body)) return states + run(body, states, frame, Flow(flow.breakTo, flow.continueTo, flow.returnTo))
        val loopVariable = RANGE_LOOP.matchEntire(FreemarkerAst.ownText(element))?.groupValues?.get(1)
        val inner = if (loopVariable == null) frame else Frame(frame.unit, frame.values + (loopVariable to Value.Digits), frame.nested)
        return loop(body, states, inner, flow.returnTo)
    }

    private fun hasItems(body: List<TemplateElement>): Boolean =
        body.any { child ->
            when (FreemarkerAst.typeOf(child)) {
                ITEMS -> true
                FreemarkerAst.ITERATOR_BLOCK -> false
                else -> hasItems(FreemarkerAst.childrenOf(child))
            }
        }

    /** Zero or more runs of [body] from [entry], to a fixpoint. */
    private fun loop(
        body: List<TemplateElement>,
        entry: Set<State>,
        frame: Frame,
        returnTo: MutableSet<State>,
    ): Set<State> {
        val seen = LinkedHashSet(entry)
        val breaks = LinkedHashSet<State>()
        var frontier: Set<State> = entry
        while (frontier.isNotEmpty()) {
            val continues = LinkedHashSet<State>()
            val out = run(body, frontier, frame, Flow(breakTo = breaks, continueTo = continues, returnTo = returnTo)) + continues
            frontier = out.filterTo(LinkedHashSet()) { seen.add(it) }
        }
        return seen + breaks
    }

    // ---- values ----------------------------------------------------------------------------------------------------

    private fun valueOf(
        element: TemplateElement,
        frame: Frame,
    ): Value? {
        val expression = INTERPOLATION.matchEntire(FreemarkerAst.ownText(element))?.groupValues ?: return null
        val value = frame.values[expression[1]] ?: return null
        return if (expression[2].isEmpty() || value == Value.Digits) value else null
    }

    private fun interpolate(
        states: Set<State>,
        value: Value?,
    ): Set<State> =
        when (value) {
            is Value.Text -> feed(states, value.text)
            Value.Digits -> states.flatMapTo(LinkedHashSet()) { digits(it) }
            null -> states.flatMapTo(LinkedHashSet()) { opaque(it) }
        }

    /** Every state ordinary text can leave after a non-empty run of name characters and neutral punctuation. */
    private fun afterStructure(): List<State> =
        listOf(
            State.Normal(Prev.NONE),
            State.Normal(Prev.WORD),
            State.Normal(machine.lookBehind(Prev.NONE, 'E')),
            State.Normal(machine.lookBehind(Prev.NONE, 'q')),
        )

    /** The positions a name can reach from [match] through any run of name characters. */
    private fun anyNameRun(match: Long): Long {
        if (match == 0L) return 0L
        val lowest = java.lang.Long.numberOfTrailingZeros(match)
        var all = 0L
        for (k in lowest..name.length) all = all or (1L shl k)
        return all
    }

    @Suppress("CyclomaticComplexMethod") // one arm per lexical context
    private fun opaque(state: State): List<State> =
        when (state) {
            is State.Normal -> {
                if (state.prev == Prev.COLON) {
                    possible = true
                    listOf(state, State.BindName(anyNameRun(machine.freshMatch), dynamic = true)) + afterStructure()
                } else {
                    listOf(state) + afterStructure()
                }
            }

            is State.BindName -> {
                if (state.match != 0L) possible = true
                listOf(state, State.BindName(anyNameRun(state.match), dynamic = true)) + afterStructure()
            }

            is State.Quoted -> {
                listOf(state, state.copy(escaping = false))
            }

            is State.Bracket -> {
                if (state.closing) listOf(state) + afterStructure() else listOf(state)
            }

            State.LineComment -> {
                listOf(state) + afterStructure()
            }

            is State.BlockComment -> {
                listOf(state, state.copy(star = false, slash = false))
            }

            is State.DollarBody -> {
                listOf(state, state.copy(matched = 0))
            }

            is State.OracleBody -> {
                listOf(state, state.copy(closing = false), state.copy(closing = true))
            }

            is State.DollarTag, State.OracleOpen, State.Unknown -> {
                unknown().toList()
            }
        }

    @Suppress("CyclomaticComplexMethod") // one arm per lexical context
    private fun digits(state: State): List<State> =
        when (state) {
            is State.Normal -> listOf(state, State.Normal(machine.lookBehind(state.prev, '0')))
            is State.BindName -> listOf(state, State.BindName(digitRun(state.match), dynamic = true))
            is State.Quoted -> listOf(state, state.copy(escaping = false))
            is State.Bracket -> if (state.closing) listOf(state, State.Normal(Prev.WORD)) else listOf(state)
            State.LineComment -> listOf(state)
            is State.BlockComment -> listOf(state, state.copy(star = false, slash = false))
            is State.DollarBody -> listOf(state, state.copy(matched = 0))
            is State.OracleBody -> listOf(state, state.copy(closing = false), state.copy(closing = true))
            is State.DollarTag -> if (state.tag.isEmpty()) listOf(state, State.Normal(Prev.WORD)) else unknown().toList()
            State.OracleOpen, State.Unknown -> unknown().toList()
        }

    /** The positions a name can reach from [match] through any run of digits. */
    private fun digitRun(match: Long): Long {
        var all = match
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

    // ---- text ------------------------------------------------------------------------------------------------------

    /** [text] read from each of [states]. */
    private fun feed(
        states: Set<State>,
        text: String,
    ): Set<State> {
        charge(text.length.toLong() * states.size)
        return states.mapTo(LinkedHashSet()) { start -> read(start, text) }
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

    // ---- calls -----------------------------------------------------------------------------------------------------

    private fun call(
        element: TemplateElement,
        states: Set<State>,
        frame: Frame,
    ): Set<State> {
        val description = FreemarkerAst.ownText(element)
        val callee = CALLEE.find(description)?.groupValues ?: return unknown()
        val target = resolve(frame.unit, callee[1], callee[2])
        val key = target?.let { (unit, macro) -> "${unit.version.id}@${unit.version.version}#${macro.name}" }
        if (target == null || key == null || key in active) return unknown()
        val values = bindArguments(target.second, description.substring(callee[0].length), frame)
        return enter(element, target, key, values, states, frame)
    }

    /** Runs the resolved macro's body for one call, memoized when the call has no nested body. */
    private fun enter(
        element: TemplateElement,
        target: Pair<Unit, Macro>,
        key: String,
        values: Map<String, Value>,
        states: Set<State>,
        frame: Frame,
    ): Set<State> {
        val (unit, macro) = target
        val body = FreemarkerAst.childrenOf(element)
        val memoKey = CallKey(key, values, states).takeIf { body.isEmpty() }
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
        val returned = LinkedHashSet<State>()
        try {
            val callFrame = Frame(unit, values, Nested(body, frame).takeIf { body.isNotEmpty() })
            val exit =
                run(FreemarkerAst.childrenOf(macro), states, callFrame, Flow(breakTo = null, continueTo = null, returnTo = returned)) +
                    returned
            memoKey?.let { memo[it] = CallResult(exit, definite, possible) }
            return exit
        } finally {
            active.removeAt(active.lastIndex)
            definite = definite || wasDefinite
            possible = possible || wasPossible
        }
    }

    private fun nested(
        states: Set<State>,
        frame: Frame,
    ): Set<State> {
        val nested = frame.nested ?: return states
        val returned = LinkedHashSet<State>()
        return run(nested.body, states, nested.caller, Flow(breakTo = null, continueTo = null, returnTo = returned)) + returned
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

    /** The macro's parameters with a value the walk can name: a string literal argument or default, or a known variable. */
    private fun bindArguments(
        macro: Macro,
        arguments: String,
        frame: Frame,
    ): Map<String, Value> {
        val parameters = macro.argumentNames.toList()
        val defaults = CallArguments.named(FreemarkerAst.ownText(macro).substringAfter(macro.name, "")).orEmpty()
        val supplied = CallArguments.named(arguments) ?: CallArguments.positional(arguments)?.let { parameters.zip(it).toMap() }.orEmpty()
        return parameters
            .mapNotNull { parameter ->
                val argument = supplied[parameter]
                val value =
                    when {
                        argument != null -> CallArguments.literal(argument)?.let(Value::Text) ?: frame.values[argument.trim()]
                        else -> defaults[parameter]?.let(CallArguments::literal)?.let(Value::Text)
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

        /** `${x}` or `${x?c}`: a plain variable, the one shape whose value the walk can name. */
        private val INTERPOLATION = Regex("^\\$\\{([A-Za-z_][A-Za-z0-9_]*)(\\?c)?}$")

        /** `#list 1..N as K` (any range from a non-negative literal): `K` is digits. */
        private val RANGE_LOOP = Regex("^#list [0-9]+\\s*\\.\\.[^ ]*(?: [^ ]+)* as ([A-Za-z_][A-Za-z0-9_]*)$")
    }
}
