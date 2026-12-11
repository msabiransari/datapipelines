package co.datapipelines.templates

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.TemplateReadSession
import co.datapipelines.pipeline.TemplateRef
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * One request's read of a workspace's templates (#1135 r3 F1): each `{id, version}` is read from the workspace registry
 * ONCE, on first use, and that answer — present or absent — is the answer for the rest of the request. The preflight
 * classifies a set's pickers through it ([bindReading]) and the selector runner renders from it
 * ([TemplateEngine.renderFrom]), so the content that was judged is the content that runs, a mutable DRAFT pin and its
 * draft imports included: an edit landing between the two is seen by the NEXT request, never half by this one.
 *
 * A RELEASED or DISCARDED version is immutable, so pinning it changes nothing; a DRAFT is the one key this matters for
 * ([RepositoryTemplateRegistry] re-reads it on every lookup by design). The snapshot lives as long as its request; it is
 * thread-safe because the selectors of one evaluation render on several workers.
 */
class TemplateSnapshot internal constructor(
    override val workspaceId: UUID,
    private val delegate: TemplateRegistry,
) : TemplateRegistry,
    TemplateReadSession {
    private val read = ConcurrentHashMap<String, Optional<TemplateVersion>>()

    override fun lookup(
        id: String,
        version: Int,
    ): TemplateVersion? = read.computeIfAbsent("$id@$version") { Optional.ofNullable(delegate.lookup(id, version)) }.orElse(null)

    override fun existsId(id: String): Boolean = delegate.existsId(id)

    override fun bindReading(
        ref: TemplateRef,
        name: String,
    ): BindReading = ExecutableBindAnalysis.reading(this, ref, name)

    /** The keys read so far — what this request pinned (observable in tests). */
    internal fun pinnedKeys(): Set<String> = read.keys.toSet()
}

/** A transaction-local memo of exact version rows, without the workspace render cache. */
fun TemplateRepository.captureSession(workspaceId: UUID): TemplateSnapshot =
    TemplateSnapshot(
        workspaceId,
        object : TemplateRegistry {
            override fun lookup(
                id: String,
                version: Int,
            ): TemplateVersion? = lookupVersion(workspaceId, id, version)

            override fun existsId(id: String): Boolean = this@captureSession.existsId(workspaceId, id)
        },
    )

/** A closed read of exact repository versions captured in a caller's metadata transaction. */
fun capturedTemplates(
    workspaceId: UUID,
    versions: Map<TemplateRef, TemplateVersion>,
): TemplateSnapshot {
    val captured = versions.toMap()
    val names = captured.keys.mapTo(mutableSetOf()) { it.id }
    return TemplateSnapshot(
        workspaceId,
        object : TemplateRegistry {
            override fun lookup(
                id: String,
                version: Int,
            ): TemplateVersion? = captured[TemplateRef(id, version)]

            override fun existsId(id: String): Boolean = id in names
        },
    )
}
