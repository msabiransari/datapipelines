package co.datapipelines.application.results

import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.templates.TemplateImport
import co.datapipelines.templates.TemplateRegistry
import co.datapipelines.templates.TemplateVersion
import java.time.Instant
import java.util.UUID

/** Template versions held in memory, for the reuse rules' own tests. */
internal class MapRegistry(
    vararg versions: TemplateVersion,
) : TemplateRegistry {
    private val stored = versions.associateBy { it.id to it.version }

    override fun lookup(
        id: String,
        version: Int,
    ): TemplateVersion? = stored[id to version]

    override fun existsId(id: String): Boolean = stored.keys.any { it.first == id }
}

internal fun template(
    id: String,
    library: Boolean = false,
    imports: List<String> = emptyList(),
    body: String = "SELECT 1",
    status: PipelineVersionStatus = PipelineVersionStatus.RELEASED,
    hash: String = "hash-$id",
) = TemplateVersion(
    id = id,
    version = 1,
    isLibrary = library,
    imports = imports.map { TemplateImport(it, 1, "x") },
    body = body,
    createdAt = Instant.EPOCH,
    createdBy = UUID(0, 1),
    status = status,
    bodyHash = hash,
)
