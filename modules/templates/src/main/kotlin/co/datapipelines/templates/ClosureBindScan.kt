package co.datapipelines.templates

import co.datapipelines.pipeline.TemplateRef

/**
 * #1245 — [SqlBindScanner] over whole pinned import closures: the roots and every library their `imports` pin,
 * transitively. A library macro's SQL runs inside its caller's statement, so `:org_region` there needs the key on this
 * deployment exactly as it would in the root.
 *
 * Breadth-first over exact `{id, version}` keys, each body once across ALL the roots: a library many roots reach is read
 * once, a cycle terminates, and every key is reached at its shallowest depth, so [LibraryResolver]'s depth cap cannot
 * hide a library a longer route also reaches. A version that is missing, or an import that is not a library, is skipped
 * here — the render and the import rules report it.
 */
object ClosureBindScan {
    /** Every distinct `:name` the closures of [refs] carry, in first-seen order. */
    fun scan(
        registry: TemplateRegistry,
        refs: Collection<TemplateRef>,
    ): List<String> {
        val found = LinkedHashSet<String>()
        val seen = mutableSetOf<String>()
        var level = refs.filter { seen.add(it.key) }.mapNotNull { registry.lookup(it.id, it.version) }
        var depth = 0
        while (level.isNotEmpty()) {
            level.forEach { found += SqlBindScanner.scan(it.body) }
            if (++depth > LibraryResolver.MAX_IMPORT_DEPTH) break
            level =
                level
                    .flatMap { it.imports }
                    .filter { it.isSafeToSynthesize() && seen.add(it.key) }
                    .mapNotNull { imp -> registry.lookup(imp.id, imp.version)?.takeIf { it.isLibrary } }
        }
        return found.toList()
    }
}
