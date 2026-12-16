package co.datapipelines.application.results

import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.LibraryResolver
import co.datapipelines.templates.TemplateRegistry
import co.datapipelines.templates.TemplateVersion

/** The pinned versions one template reference runs: itself and every library its imports pin, transitively (#1288). */
object ImportClosure {
    /**
     * Every version of the closure, the root first, each once — or null when it is not complete: a pin that resolves to
     * no stored version, an import that is not a library, or a chain deeper than [LibraryResolver] follows.
     */
    fun complete(
        registry: TemplateRegistry,
        ref: TemplateRef,
    ): List<TemplateVersion>? = walk(registry, ref).takeIf { it.complete }?.versions

    /** What of the closure does resolve, for a scan whose caller has the render report the rest. */
    fun resolvable(
        registry: TemplateRegistry,
        ref: TemplateRef,
    ): List<TemplateVersion> = walk(registry, ref).versions

    private class Walk(
        val versions: List<TemplateVersion>,
        val complete: Boolean,
    )

    private fun walk(
        registry: TemplateRegistry,
        ref: TemplateRef,
    ): Walk {
        val root = registry.lookup(ref.id, ref.version) ?: return Walk(emptyList(), complete = false)
        val versions = mutableListOf(root)
        val seen = mutableSetOf(ref.key)
        var complete = true
        var level = listOf(root)
        var depth = 0
        while (level.isNotEmpty()) {
            val pins = level.flatMap { it.imports }.filter { seen.add(it.key) }
            if (pins.isNotEmpty() && ++depth > LibraryResolver.MAX_IMPORT_DEPTH) return Walk(versions, complete = false)
            level = pins.mapNotNull { pin -> registry.lookup(pin.id, pin.version)?.takeIf { it.isLibrary } }
            complete = complete && level.size == pins.size
            versions += level
        }
        return Walk(versions, complete)
    }
}
