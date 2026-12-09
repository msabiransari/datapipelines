package co.datapipelines.web.dashboards

import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.templates.ClosureInterpolationScan
import co.datapipelines.templates.LibraryResolver
import co.datapipelines.templates.SqlBindScanner
import co.datapipelines.templates.TemplateRegistry
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateValidator
import co.datapipelines.templates.TemplateValidationFailure
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.web.templates.TemplateImportService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/** Resolves and holds the exact closure the selector will render, including mutable draft imports. */
internal class LookupTemplates(
    private val templates: TemplateRepository,
    private val imports: TemplateImportService,
    private val validator: TemplateValidator,
) {
    fun capture(
        workspaceId: UUID,
        incoming: List<JsonNode>,
        requireReleased: Boolean,
    ): LookupTemplateClosure {
        val overlay = incoming.map(::incomingVersion).associateBy { TemplateRef(it.id, it.version) }
        return LookupTemplateClosure(templates, workspaceId, overlay, requireReleased)
    }

    private fun incomingVersion(entry: JsonNode): TemplateVersion {
        if (entry !is ObjectNode || !entry.path("id").isTextual || !entry.path("version").isInt || entry.path("version").asInt() < 1) {
            throw LookupQueries.CannotPrepare(LookupQueries.Problem.TEMPLATE)
        }
        val release = imports.readStepEntry(entry)
        val draft = release.draft
        validator.validateBody(draft).orThrow()
        return TemplateVersion(
            id = release.id,
            version = release.version,
            engine = draft.engine,
            type = draft.type ?: TemplateType.SQL,
            dialect = draft.dialect,
            isLibrary = draft.isLibrary,
            imports = draft.imports,
            body = draft.body,
            createdAt = release.releasedAt ?: Instant.EPOCH,
            createdBy = UUID(0L, 0L),
            bodyHash = release.bodyHash,
        )
    }
}

internal class LookupTemplateClosure(
    private val templates: TemplateRepository,
    private val workspaceId: UUID,
    private val overlay: Map<TemplateRef, TemplateVersion>,
    private val requireReleased: Boolean,
) : TemplateRegistry {
    private val reads = mutableMapOf<TemplateRef, TemplateVersion>()

    override fun lookup(id: String, version: Int): TemplateVersion? {
        val ref = TemplateRef(id, version)
        return reads[ref] ?: (overlay[ref] ?: templates.lookupVersion(workspaceId, id, version))
            ?.takeIf { eligible(it, requireReleased) }
            ?.also { reads[ref] = it }
    }

    override fun existsId(id: String): Boolean = overlay.keys.any { it.id == id } || templates.existsId(workspaceId, id)

    fun importsResolve(root: TemplateVersion): Boolean = LibraryResolver { this }.let { resolver ->
        val failures = mutableListOf<TemplateValidationFailure>()
        resolver.validate(workspaceId, root.imports, failures)
        failures.isEmpty()
    }

    fun usesOnly(ref: TemplateRef, bind: String): Boolean =
        reads.values.all { version -> SqlBindScanner.scan(version.body).all { it == bind } } &&
            ClosureInterpolationScan.scan(this, ref, setOf(bind), setOf(bind)).isEmpty()

    fun stillMatches(released: Boolean): Boolean =
        reads.all { (ref, read) ->
            val stored = templates.lookupVersion(workspaceId, ref.id, ref.version)
            stored != null && eligible(stored, released) && stored.bodyHash == read.bodyHash && stored.type == read.type
        }

    private fun eligible(version: TemplateVersion, released: Boolean): Boolean =
        PipelineVersionStatus.eligibleForPointer(version.status, draftsEligible = !released)
}
