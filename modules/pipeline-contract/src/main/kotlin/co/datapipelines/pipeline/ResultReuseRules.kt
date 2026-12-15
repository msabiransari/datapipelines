package co.datapipelines.pipeline

import co.datapipelines.pipeline.PipelineErrorCodes.Validation
import java.util.UUID

/**
 * pipeline-contract §12.8 (#1288) — `settings.result.cache: true` over a graph that cannot be reused: #1287's
 * `ineligible_graph` refusal, extended from the pipeline's own writes ([SettingsRules]) to its children and to the
 * values it reads. The validator runs on every save, at release and on the receiving side of a transfer, so one rule
 * holds at all three.
 */
internal object ResultReuseRules {
    fun check(
        pipeline: Pipeline,
        graph: ResultReuseGraph,
        workspaceId: UUID,
        into: FailureCollector,
    ) {
        if (pipeline.settings.result?.cacheEnabled != true) return
        // No caller output and the pipeline's own writes are SettingsRules' verdicts; one failure per cause.
        if (!pipeline.nodes.any { it.isCallerNode } || pipeline.nodes.any { it.writesOutsideTheResult() }) return
        val obstacle = graph.firstObstacle(pipeline, workspaceId) ?: return
        // A child that does not resolve, and a tree that is too deep, are §12.9's own failures on the same save.
        if (obstacle.kind == ResultReuseGraph.Kind.UNRESOLVED) return
        into.add(
            Validation.RESULT_OUTPUT_INVALID,
            "settings.result.cache",
            "Result reuse cannot be enabled: node '${obstacle.node.truncateForError()}' of " +
                "'${obstacle.pipeline.truncateForError()}' ${obstacle.why()}.",
            mapOf(
                "reason" to SettingsRules.RESULT_OUTPUT_REASON_INELIGIBLE_GRAPH,
                "cause" to obstacle.kind.wire,
                "pipeline" to obstacle.pipeline.truncateForError(),
                "node" to obstacle.node.truncateForError(),
                "names" to obstacle.names.map { it.truncateForError() },
            ),
        )
    }

    private fun ResultReuseGraph.Obstacle.why(): String =
        when (kind) {
            ResultReuseGraph.Kind.WRITES -> "writes"
            ResultReuseGraph.Kind.NO_OUTPUT_CHILD -> "calls a child with no output, which runs for its side effects"
            ResultReuseGraph.Kind.VOLATILE -> "reads ${names.joinToString { it.truncateForError() }}, which changes between runs"
            ResultReuseGraph.Kind.UNRESOLVED -> "does not resolve"
        }
}
