package co.datapipelines.web.dashboards

import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.templates.LibraryResolver
import co.datapipelines.templates.LookupInterpolationPolicy
import co.datapipelines.templates.TemplateRegistry
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateValidationFailure
import co.datapipelines.templates.TemplateVersion
import java.util.UUID

/** Resolves and holds the exact stored closure the selector will render, including mutable draft imports. */
internal class LookupTemplates(
    private val templates: TemplateRepository,
    private val workspaceId: UUID,
    private val requireReleased: Boolean,
    private val snapshot: TemplateRegistry? = null,
) : TemplateRegistry {
    private val reads = mutableMapOf<TemplateRef, TemplateVersion>()
    private val unavailable = linkedMapOf<TemplateRef, PipelineVersionStatus?>()

    override fun lookup(
        id: String,
        version: Int,
    ): TemplateVersion? {
        val ref = TemplateRef(id, version)
        if (ref in unavailable) return null
        reads[ref]?.let { return it }
        val stored = if (snapshot == null) templates.lookupVersion(workspaceId, id, version) else snapshot.lookup(id, version)
        return if (stored != null && eligible(stored, requireReleased)) {
            reads[ref] = stored
            stored
        } else {
            unavailable[ref] = stored?.status
            null
        }
    }

    fun firstUnavailable(): Map.Entry<TemplateRef, PipelineVersionStatus?>? = unavailable.entries.firstOrNull()

    override fun existsId(id: String): Boolean = templates.existsId(workspaceId, id)

    fun importsResolve(root: TemplateVersion): Boolean =
        LibraryResolver { this }.let { resolver ->
            val failures = mutableListOf<TemplateValidationFailure>()
            resolver.validate(workspaceId, root.imports, failures)
            failures.isEmpty()
        }

    fun hasInterpolation(): Boolean = reads.values.any { LookupInterpolationPolicy.hasInterpolation(it.body) }

    /** [arriving] is what the same import still has to land: one of them may be absent, but never anything else. */
    fun recheck(
        released: Boolean,
        arriving: Set<TemplateRef>,
        unavailable: (TemplateRef, PipelineVersionStatus?, Boolean) -> ValidationFailure,
        changed: () -> ValidationFailure,
    ): ValidationFailure? {
        reads.forEach { (ref, read) ->
            val stored = templates.lookupVersion(workspaceId, ref.id, ref.version)
            if (stored == null && ref in arriving) return@forEach
            if (stored == null || !eligible(stored, released)) return unavailable(ref, stored?.status, released)
            if (stored.bodyHash != read.bodyHash || stored.type != read.type || stored.dialect != read.dialect) return changed()
        }
        return null
    }

    private fun eligible(
        version: TemplateVersion,
        released: Boolean,
    ): Boolean = PipelineVersionStatus.eligibleForPointer(version.status, draftsEligible = !released)
}
