package co.datapipelines.pipeline

import java.util.UUID

/**
 * Whether one run's result could stand for another's, judged over the whole resolved graph (pipeline-contract §12.8,
 * #1288): the pipeline, every pinned child, and every template their nodes pin with its imports.
 *
 * A graph is ineligible when any part of it writes, has no result of its own, or reads something the pins do not fix:
 * the platform's `execution_id`, `current_timestamp` and `current_date`, the database's clock, a random source, a
 * script's clock. A name is resolved in the scope of the pipeline that reads it first: a parameter or ANOTHER node's
 * `context_key` of the same spelling shadows the platform key, and is an ordinary input.
 *
 * It is a refusal list, not a proof: SQL can be volatile in ways no scan sees. Passing it lets a pipeline DECLARE
 * reuse; sharing a result needs the server's own reviewed policy on top.
 */
class ResultReuseGraph(
    private val pipelines: PipelineResolver,
    private val templates: TemplateDryRenderer,
    private val volatileReads: VolatileTemplateReads,
    private val maxCompositionDepth: Int,
) {
    /** The first thing that makes a graph ineligible: [node] is the id in the pipeline named by [pipeline]. */
    data class Obstacle(
        val kind: Kind,
        val pipeline: String,
        val node: String,
        /** The volatile names found, for [Kind.VOLATILE]; empty otherwise. */
        val names: List<String> = emptyList(),
    )

    enum class Kind(
        val wire: String,
    ) {
        /** A DML, DDL, datasource writeback or lake delivery node. */
        WRITES("writes"),

        /** A PIPELINE node whose child has no caller node: it is there for its side effects only. */
        NO_OUTPUT_CHILD("child_without_output"),

        /** A value the pins do not fix is read. */
        VOLATILE("volatile_input"),

        /** A child that does not resolve, or a tree deeper than the composition limit. */
        UNRESOLVED("unresolved"),
    }

    /** Null when nothing in the graph rules reuse out. Iterative and bounded, like every walk over pinned children. */
    fun firstObstacle(
        pipeline: Pipeline,
        workspaceId: UUID,
    ): Obstacle? {
        val expandedAt = HashMap<PipelineNodeRef, Int>()
        val stack = ArrayDeque<Walked>()
        stack.addLast(Walked(pipeline, depth = 1))
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            ownObstacle(current.pipeline, workspaceId)?.let { return it }
            for (node in current.pipeline.nodes.filter { it.type == NodeType.PIPELINE }) {
                when (val step = expand(node, current, workspaceId, expandedAt)) {
                    is Expansion.Blocked -> return step.obstacle
                    is Expansion.Child -> stack.addLast(step.walked)
                    Expansion.Known -> Unit
                }
            }
        }
        return null
    }

    private fun ownObstacle(
        pipeline: Pipeline,
        workspaceId: UUID,
    ): Obstacle? {
        pipeline.nodes.firstOrNull { it.writesOutsideTheResult() }?.let { return Obstacle(Kind.WRITES, pipeline.name, it.id) }
        val platform = ContextKeys.PLATFORM.toSet() - pipeline.parameters.keys
        return pipeline.nodes.firstNotNullOfOrNull { node ->
            // What a node reads under a key it writes itself is still the platform's value (ContextProviders.resolve).
            val names = volatileNames(node, workspaceId, platform - pipeline.keysWrittenBesides(node))
            if (names.isEmpty()) null else Obstacle(Kind.VOLATILE, pipeline.name, node.id, names)
        }
    }

    private fun volatileNames(
        node: Node,
        workspaceId: UUID,
        platform: Set<String>,
    ): List<String> {
        val read = node.referencedContextKeys().filter { it in platform }
        if (!node.hasTemplate) return read.distinct()
        val ref = node.template
        val inSql =
            templates.boundParametersInClosure(workspaceId, listOf(ref)).filter { it in platform } +
                templates.interpolatedParametersInClosure(workspaceId, ref, platform, platform)
        return (read + inSql + volatileReads.inClosure(workspaceId, ref)).distinct()
    }

    private fun expand(
        node: Node,
        parent: Walked,
        workspaceId: UUID,
        expandedAt: MutableMap<PipelineNodeRef, Int>,
    ): Expansion {
        val depth = parent.depth + 1
        val ref = node.pipeline
        val child = ref?.takeIf { depth <= maxCompositionDepth }?.let { pipelines.resolve(workspaceId, it.name, it.version)?.pipeline }
        return when {
            ref == null || child == null -> Expansion.Blocked(Obstacle(Kind.UNRESOLVED, parent.pipeline.name, node.id))

            !CallerNodeResolver.hasCallerNode(child) -> Expansion.Blocked(Obstacle(Kind.NO_OUTPUT_CHILD, parent.pipeline.name, node.id))

            // Re-walked only when a strictly longer path reaches it: the depth bound then caps the whole walk.
            (expandedAt[ref] ?: 0) >= depth -> Expansion.Known

            else -> Expansion.Child(Walked(child, depth)).also { expandedAt[ref] = depth }
        }
    }

    private data class Walked(
        val pipeline: Pipeline,
        val depth: Int,
    )

    private sealed interface Expansion {
        data class Child(
            val walked: Walked,
        ) : Expansion

        data class Blocked(
            val obstacle: Obstacle,
        ) : Expansion

        data object Known : Expansion
    }
}

/** #1287's local exclusions: a node that writes anywhere, the run's own scratch database included, or lands a delivery. */
internal fun Node.writesOutsideTheResult(): Boolean =
    type == NodeType.DML || type == NodeType.DDL || output is NodeOutput.Datasource || delivery != null

/** The template-carrying node types (§4.1): the others bind the blank reference [Node.fromJson] fills in. */
private val Node.hasTemplate: Boolean get() = type == NodeType.DQL || type == NodeType.SCRIPT

/** Every Context key a CALCULATOR or a value-mode SCRIPT other than [reader] writes. */
private fun Pipeline.keysWrittenBesides(reader: Node): Set<String> =
    nodes.filter { it.id != reader.id }.flatMapTo(mutableSetOf()) { node ->
        listOfNotNull(node.contextKey) +
            node.contextKeys?.values.orEmpty()
    }
