package co.datapipelines.application.results

import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.executor.ExecuteRequest
import co.datapipelines.executor.ResolvedArtifact
import co.datapipelines.executor.ResolvedDatasource
import co.datapipelines.executor.ResultDependencies
import co.datapipelines.executor.ResultDependencyResolver
import co.datapipelines.pipeline.NodeSource
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineNodeRef
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ResultReuseGraph
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.TemplateRegistry
import java.util.UUID

/**
 * The resolved graph of one run, for the reuse decision (#1288 A.3): the pipeline and every pinned child, every
 * template with its imports, and every datasource at the incarnation and generation it has now.
 *
 * Null — nothing is shared — when [ResultReuseGraph] finds an obstacle, when any part is not RELEASED (a draft's
 * content can change under its version number), or when any part does not resolve in the run's own workspace. The same
 * graph rule refuses the declaration at save, release and transfer; asking it again here covers a version stored before
 * the rule existed and a pin whose target has gone since.
 */
class ReleasedResultDependencies(
    private val graph: ResultReuseGraph,
    private val resolver: PipelineResolver,
    private val pipelines: PipelineRepository,
    private val templates: (UUID) -> TemplateRegistry,
    private val datasources: DatasourceRepository,
) : ResultDependencyResolver {
    @Suppress("ReturnCount") // each early return is one reason the graph is not a shareable one
    override fun resolve(request: ExecuteRequest): ResultDependencies? {
        val workspaceId = request.workspaceId
        if (graph.firstObstacle(request.pipeline, workspaceId) != null) return null
        val bodies = mutableListOf(request.pipeline)
        val artifacts = mutableListOf(released(workspaceId, request.pipelineId, request.pipelineVersion) ?: return null)
        val seen = mutableSetOf<PipelineNodeRef>()
        // The graph rule bounded the tree, so this ends: every child body is appended once and visited once.
        var next = 0
        while (next < bodies.size) {
            for (ref in bodies[next].childPins().filter(seen::add)) {
                val record = pipelines.findByName(workspaceId, ref.name) ?: return null
                artifacts += released(workspaceId, record.id, ref.version) ?: return null
                bodies += resolver.resolve(workspaceId, ref.name, ref.version)?.pipeline ?: return null
            }
            next++
        }
        return ResultDependencies(
            pipelines = artifacts,
            templates = templatesOf(workspaceId, bodies) ?: return null,
            datasources = datasourcesOf(workspaceId, bodies) ?: return null,
        )
    }

    private fun released(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
    ): ResolvedArtifact? =
        pipelines
            .findVersionDetail(workspaceId, pipelineId, version)
            ?.takeIf { it.status == PipelineVersionStatus.RELEASED && it.bodyHash.isNotBlank() }
            ?.let { ResolvedArtifact(pipelineId.toString(), version, it.bodyHash) }

    private fun templatesOf(
        workspaceId: UUID,
        bodies: List<Pipeline>,
    ): List<ResolvedArtifact>? {
        val registry = templates(workspaceId)
        val versions =
            bodies
                .flatMap { it.templatePins() }
                .distinct()
                .flatMap { ImportClosure.complete(registry, it) ?: return null }
                .distinctBy { it.id to it.version }
        if (versions.any { it.status != PipelineVersionStatus.RELEASED || it.bodyHash.isBlank() }) return null
        return versions.map { ResolvedArtifact(it.id, it.version, it.bodyHash) }
    }

    private fun datasourcesOf(
        workspaceId: UUID,
        bodies: List<Pipeline>,
    ): List<ResolvedDatasource>? {
        val names = bodies.flatMapTo(mutableSetOf()) { it.datasourceNames() }
        val facts = datasources.findVisibleGraphFacts(names, workspaceId)
        if (facts.size != names.size) return null
        return facts.map { ResolvedDatasource(it.name, it.incarnationId.toString(), it.generation) }
    }

    private fun Pipeline.childPins(): List<PipelineNodeRef> = nodes.filter { it.type == NodeType.PIPELINE }.mapNotNull { it.pipeline }

    private fun Pipeline.templatePins(): List<TemplateRef> =
        nodes.filter { it.type == NodeType.DQL || it.type == NodeType.SCRIPT }.map { it.template }

    /** DQL is the only type of an eligible graph that names a source; the run's own scratch database is not one. */
    private fun Pipeline.datasourceNames(): List<String> =
        nodes.filter { it.type == NodeType.DQL }.mapNotNull { (it.resolvedSource as? NodeSource.Datasource)?.name }
}
