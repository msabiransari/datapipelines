package co.datapipelines.templates

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType

/**
 * #1135 D3 (r3 F1) — can a pinned SQL template's rendered statement bind a name? The one analysis behind
 * [TemplateDryRendererImpl.bindReading] and its request-scoped [TemplateSnapshot], so the dashboard's validate answer,
 * its runtime and the surfaces that evaluate a set alone read the same verdict over the same content.
 *
 * ## What is read
 * The pinned version and its declared import closure (templates.md §6.3: a body never imports by itself, §4.2), every
 * version through the registry it is given — for a request, the [TemplateSnapshot] its evaluation will render from. The
 * closure is checked under [LibraryResolver]'s admitted bounds (depth [LibraryResolver.MAX_IMPORT_DEPTH], each library
 * expanded once per depth, at most [LibraryResolver.MAX_EXPANSIONS] expansions): a closure the save-time rules admit is
 * never refused here for its size. The statement itself is read by [TemplateOutputWalk]: every branch independently,
 * every called macro's output composed with the caller's lexical state, values the walk cannot name kept explicit.
 *
 * ## The three answers
 * - [BindReading.BINDS] when a path forms the bind from text alone — a known reader, whatever else is unresolved, in any
 *   import order — and no path ends inside a quote or a comment (the translation refuses such a statement outright).
 * - [BindReading.DOES_NOT_BIND] only for a fully resolved closure that parses, ends outside every quote and comment on
 *   every path, and can form the bind on none.
 * - [BindReading.UNDECIDED] otherwise: a pin or an import without a stored version, a library that is not one, a cycle,
 *   a closure past the admitted bounds, a body that does not parse, an unknown construct or call, a value that could
 *   spell the bind, or text that ends inside a quote or a comment.
 *
 * The runtime translation reads the rendered statement with the same reader ([DialectBindLexer]), and an evaluation
 * passes the end user's id only to a set this analysis answered BINDS for: a statement that binds the name otherwise is
 * refused (`pipeline.node.sql_parameter_missing`), never bound with a value.
 */
internal object ExecutableBindAnalysis {
    fun reading(
        registry: TemplateRegistry,
        ref: TemplateRef,
        name: String,
    ): BindReading {
        val root = registry.lookup(ref.id, ref.version) ?: return BindReading.UNDECIDED
        val dialect = root.dialect
        if (root.type != TemplateType.SQL || dialect == null) return BindReading.UNDECIDED
        val closureComplete = ClosureCheck(registry).complete(root)
        val walk = TemplateOutputWalk(registry, dialect, name)
        val ends = walk.statementEnds(root)
        return when {
            // A path that ends inside a quote or a comment is a statement the translation refuses: nothing is decided.
            ends == null || walk.broken(ends) -> BindReading.UNDECIDED

            walk.definite -> BindReading.BINDS

            !closureComplete || walk.possible || !walk.complete(ends) -> BindReading.UNDECIDED

            else -> BindReading.DOES_NOT_BIND
        }
    }

    /**
     * The declared closure under [LibraryResolver]'s rules and bounds: every import resolves to a library that parses,
     * no cycle, no chain deeper than the cap. The walk goes on past a failure, so the answer does not depend on which
     * import is listed first.
     */
    private class ClosureCheck(
        private val registry: TemplateRegistry,
    ) {
        private val expanded = mutableSetOf<String>()
        private val parses = HashMap<String, Boolean>()
        private var expansions = 0
        private var complete = true

        fun complete(root: TemplateVersion): Boolean {
            visit(root.imports, depth = 1, path = setOf(root.key()))
            return complete
        }

        private fun visit(
            imports: List<TemplateImport>,
            depth: Int,
            path: Set<String>,
        ) {
            if (imports.isEmpty()) return
            if (depth > LibraryResolver.MAX_IMPORT_DEPTH) {
                complete = false
                return
            }
            imports.forEach { imp -> visitOne(imp, depth, path) }
        }

        private fun visitOne(
            imp: TemplateImport,
            depth: Int,
            path: Set<String>,
        ) {
            if (!imp.isSafeToSynthesize() || imp.key in path) {
                complete = false
                return
            }
            val library = registry.lookup(imp.id, imp.version)
            val parsed = library != null && parses.getOrPut(imp.key) { TemplateBodyParser.parse(library.body) is BodyParse.Parsed }
            if (library == null || !library.isLibrary || !parsed) {
                complete = false
                return
            }
            if (!expanded.add("${imp.key}#$depth")) return
            if (++expansions > LibraryResolver.MAX_EXPANSIONS) {
                complete = false
                return
            }
            visit(library.imports, depth + 1, path + imp.key)
        }

        private fun TemplateVersion.key() = "$id@$version"
    }
}
