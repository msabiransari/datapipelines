package co.datapipelines.templates

import co.datapipelines.pipeline.TemplateRef

/**
 * #1135 r3 F2 — [InterpolatedParameterScanner] over a template's whole pinned import closure: the root and every library
 * its `imports` pin, transitively, each body once. A library macro's text renders inside the caller's statement, so a
 * guarded name tested or interpolated there (`<#if end_user_id??>`, `${end_user_id}`) shapes the statement exactly as
 * in the root, even where the save-time sample leaves that branch dormant. Bounded by [LibraryResolver]'s admitted
 * closure (depth and expansions); a version that is missing or not a library is skipped here — the import rules report
 * it at the template's own save, and the bind analysis reads it as undecided.
 */
object ClosureInterpolationScan {
    /** Every [declared] (or [guarded]) name the closure of [ref] interpolates (or tests), in first-use order. */
    fun scan(
        registry: TemplateRegistry,
        ref: TemplateRef,
        declared: Set<String>,
        guarded: Set<String>,
    ): List<String> {
        val root = registry.lookup(ref.id, ref.version) ?: return emptyList()
        val found = LinkedHashSet(InterpolatedParameterScanner.scan(root.body, declared, guarded))
        val scanned = mutableSetOf("${root.id}@${root.version}")
        var expansions = 0

        fun visit(
            imports: List<TemplateImport>,
            depth: Int,
        ) {
            if (depth > LibraryResolver.MAX_IMPORT_DEPTH) return
            imports.filter { it.isSafeToSynthesize() }.forEach { imp ->
                if (!scanned.add(imp.key) || ++expansions > LibraryResolver.MAX_EXPANSIONS) return@forEach
                val library = registry.lookup(imp.id, imp.version)?.takeIf { it.isLibrary } ?: return@forEach
                found += InterpolatedParameterScanner.scan(library.body, declared, guarded)
                visit(library.imports, depth + 1)
            }
        }
        visit(root.imports, depth = 1)
        return found.toList()
    }
}
