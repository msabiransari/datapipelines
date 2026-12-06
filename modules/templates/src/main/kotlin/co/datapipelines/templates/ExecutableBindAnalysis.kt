package co.datapipelines.templates

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.typesystem.Dialect
import freemarker.core.TemplateElement

/**
 * #1135 D3 — does a pinned SQL template's executable text bind a name? The one analysis behind
 * [TemplateDryRendererImpl.bindReading], so the dashboard's validate answer, its runtime and the surfaces that evaluate a
 * set alone read the same verdict.
 *
 * ## What is read
 * The pinned version and, transitively, every library its `imports` pin (the declared closure the engine opens around a
 * render, templates.md §6.3; a body never imports by itself, §4.2). Each body is PARSED ([TemplateBodyParser]) and its
 * parse tree walked with comments left out: the literal text of every branch of every conditional, of every loop and of
 * every macro (a macro's text is what a call emits) is concatenated in source order, and that text is read by
 * [DialectBindLexer] in the root template's dialect, so a `:name` inside a quoted string or a SQL comment is not a bind.
 * No body is rendered: one render follows one path through the conditionals, and a bind on another path would be missed.
 *
 * ## The three answers, and which way each can err
 * - [BindReading.BINDS] as soon as one body's text binds the name — a known reader, even beside an unreadable part.
 * - [BindReading.DOES_NOT_BIND] only when every version of the closure resolved, parsed and lexed and none binds it.
 * - [BindReading.UNDECIDED] otherwise: a pin or an import without a stored version, a library that is not one, a cycle,
 *   a closure over [MAX_IMPORT_DEPTH] or [MAX_CLOSURE_VERSIONS], a body that does not parse, a body whose expressions
 *   name the name (a bind spelled by an expression is not static text), text that ends inside a quote or a comment.
 *
 * Text interleaved with directives is read as one piece, so a quote opened in one branch and closed in another reads as
 * balanced. Where that reading differs from a render, the runtime still binds only what the rendered statement names, and
 * an evaluation that carries no value for the name refuses the statement rather than binding null
 * (`pipeline.node.sql_parameter_missing`): a wrong answer here can make the dashboard demand an end user it does not need,
 * or refuse a picker, never bind another person's value.
 */
@Suppress("DEPRECATION") // FreemarkerAst's deliberate internal-API dependency (see its KDoc)
internal object ExecutableBindAnalysis {
    /** The deepest import chain read — the save-time cap ([LibraryResolver.MAX_IMPORT_DEPTH]). */
    const val MAX_IMPORT_DEPTH = LibraryResolver.MAX_IMPORT_DEPTH

    /** The most distinct versions one answer reads; a larger closure is UNDECIDED. */
    const val MAX_CLOSURE_VERSIONS = 64

    fun reading(
        registry: TemplateRegistry,
        ref: TemplateRef,
        name: String,
    ): BindReading {
        val root = registry.lookup(ref.id, ref.version) ?: return BindReading.UNDECIDED
        val dialect = root.dialect
        if (root.type != TemplateType.SQL || dialect == null) return BindReading.UNDECIDED
        val closure = Closure(registry).also { it.walk(root) }
        val readings = closure.versions.map { bodyReading(it.body, dialect, name) }
        return when {
            BindReading.BINDS in readings -> BindReading.BINDS
            closure.incomplete || BindReading.UNDECIDED in readings -> BindReading.UNDECIDED
            else -> BindReading.DOES_NOT_BIND
        }
    }

    /** One body: its static text across every branch, lexed; UNDECIDED when it does not parse or an expression names [name]. */
    fun bodyReading(
        body: String,
        dialect: Dialect,
        name: String,
    ): BindReading {
        val parsed = TemplateBodyParser.parse(body) as? BodyParse.Parsed ?: return BindReading.UNDECIDED
        val text = StringBuilder()
        var named = false
        val mention = Regex("(?<![A-Za-z0-9_])${Regex.escape(name)}(?![A-Za-z0-9_])")
        FreemarkerAst.visitExcludingComments(parsed.template.rootTreeNode) { element: TemplateElement ->
            if (FreemarkerAst.typeOf(element) == FreemarkerAst.TEXT_BLOCK) {
                text.append(element.canonicalForm)
            } else if (mention.containsMatchIn(FreemarkerAst.ownText(element))) {
                named = true
            }
        }
        if (named) return BindReading.UNDECIDED
        val binds = DialectBindLexer.binds(text.toString(), dialect) ?: return BindReading.UNDECIDED
        return if (name in binds) BindReading.BINDS else BindReading.DOES_NOT_BIND
    }

    /** The declared import closure, read once per version; [incomplete] when any part of it could not be read. */
    private class Closure(
        private val registry: TemplateRegistry,
    ) {
        val versions = mutableListOf<TemplateVersion>()
        private val seen = mutableSetOf<String>()
        var incomplete = false
            private set

        fun walk(root: TemplateVersion) {
            seen += "${root.id}@${root.version}"
            versions += root
            visit(root.imports, depth = 1, path = setOf("${root.id}@${root.version}"))
        }

        private fun visit(
            imports: List<TemplateImport>,
            depth: Int,
            path: Set<String>,
        ) {
            if (imports.isEmpty() || incomplete) return
            if (depth > MAX_IMPORT_DEPTH) {
                incomplete = true
                return
            }
            imports.forEach { imp -> visitOne(imp, depth, path) }
        }

        private fun visitOne(
            imp: TemplateImport,
            depth: Int,
            path: Set<String>,
        ) {
            if (incomplete) return
            val library = registry.lookup(imp.id, imp.version)
            val reachable = imp.isSafeToSynthesize() && imp.key !in path
            if (!reachable || library == null || !library.isLibrary) {
                incomplete = true
                return
            }
            // A library reached twice (a diamond) is read once: its text and its own imports are already in.
            if (!seen.add(imp.key)) return
            if (versions.size >= MAX_CLOSURE_VERSIONS) {
                incomplete = true
                return
            }
            versions += library
            visit(library.imports, depth + 1, path + imp.key)
        }
    }
}
