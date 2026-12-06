package co.datapipelines.templates

import co.datapipelines.templates.TemplateExpression.Value
import freemarker.core.TemplateElement

/**
 * #1135 r4 F1 — FreeMarker's assignment directives as [TemplateOutputWalk] reads them, from the canonical text of an
 * `Assignment` node (pinned in `FreemarkerAstDriftTest`): a freestanding `#assign x = e` (`#local`, `#global` likewise),
 * a container child `x = e`, a compound `x += e`, an increment `x++`. A captured `<#assign x>…</#assign>` is a different
 * node, read by the walk itself.
 */
@Suppress("DEPRECATION") // freemarker.core.TemplateElement — see FreemarkerAst
internal object Assignments {
    /** One assignment: its [target], its operator and the value [expression] (empty for an increment). */
    class Assignment(
        val target: String,
        private val operator: String,
        val expression: String,
    ) {
        /** The value [target] holds after the assignment on a path with [env] and [facts], or null when it is not known. */
        fun valueOn(
            env: Map<String, Value>,
            facts: Map<String, Boolean>,
        ): Value? =
            when (operator) {
                "=" -> {
                    TemplateExpression.evaluate(expression, env, facts)
                }

                "+=" -> {
                    val before = env[target]
                    val added = TemplateExpression.evaluate(expression, env, facts)
                    if (before is Value.Text && added is Value.Text) Value.Text(before.text + added.text) else null
                }

                else -> {
                    null
                }
            }
    }

    /** The directive's own parameters, printed as container children (`scope = "global"`, `namespace = ns`): never variables. */
    val KEYWORD_TARGETS = setOf("scope", "namespace")

    /** The assignment [text] describes, or null when it is no assignment the walk reads. */
    fun parse(text: String): Assignment? {
        val body = KEYWORDS.fold(text) { acc, keyword -> acc.removePrefix(keyword) }
        val match = SHAPE.matchEntire(body.trim()) ?: return null
        val (target, operator, value) = match.destructured
        return Assignment(target, operator, value.trim())
    }

    /**
     * Every variable a run of [elements] may assign — freestanding, container and captured assignments, at any depth,
     * macro definitions excluded (their bodies run only when called). [includeLocals] false leaves out `#local`, which
     * never outlives its macro.
     */
    fun targets(
        elements: List<TemplateElement>,
        includeLocals: Boolean,
    ): Set<String> {
        val out = LinkedHashSet<String>()
        elements.forEach { visit(it, includeLocals, out) }
        return out
    }

    private fun visit(
        element: TemplateElement,
        includeLocals: Boolean,
        out: MutableSet<String>,
    ) {
        val kind = FreemarkerAst.typeOf(element)
        if (kind == FreemarkerAst.MACRO || kind == FreemarkerAst.COMMENT) return
        val text = FreemarkerAst.ownText(element)
        val local = text.startsWith("#local")
        if (kind == FreemarkerAst.ASSIGNMENT || kind == CAPTURE) {
            val target = parse(text)?.target ?: CAPTURE_TARGET.find(text)?.groupValues?.get(1)
            val outlives = includeLocals || !local
            if (target != null && target !in KEYWORD_TARGETS && outlives) out += target
        }
        if (kind == CONTAINER && !includeLocals && local) return
        FreemarkerAst.childrenOf(element).forEach { visit(it, includeLocals, out) }
    }

    private const val CAPTURE = "freemarker.core.BlockAssignment"
    private const val CONTAINER = "freemarker.core.AssignmentInstruction"

    private val KEYWORDS = listOf("#assign ", "#local ", "#global ")

    /** `TARGET op VALUE`, or an increment/decrement. */
    private val SHAPE = Regex("""^([A-Za-z_][A-Za-z0-9_]*)\s*(\+=|-=|\*=|/=|%=|=|\+\+|--)\s*(.*)$""", RegexOption.DOT_MATCHES_ALL)

    private val CAPTURE_TARGET = Regex("^#(?:assign|local|global) ([A-Za-z_][A-Za-z0-9_]*)")
}
