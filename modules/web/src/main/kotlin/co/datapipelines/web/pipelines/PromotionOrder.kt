package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import java.util.PriorityQueue

/**
 * R3's two graphs over the PLANNED releases and the order of the steps (#523 §B). The CHECK ([unorderable]) and the
 * ORDERING ([steps]) are two functions: the ordering's precondition is a version graph without a cycle and groups of
 * one family each, and handed anything else it throws [IllegalStateException] — never a refusal code, never a partial
 * order, so a planner that lost its check can neither push nor answer a catalogued refusal.
 */
object PromotionOrder {
    /** One planned object: its family, identity, current source name and its planned releases, ascending. */
    data class PlannedObjectReleases(
        val family: FamilyKey,
        val id: String,
        val name: String,
        val releases: List<PlannedRelease>,
    ) {
        val key: PromotionObjectKey get() = PromotionObjectKey(family, name, id)
    }

    /** What R3 refuses before any push (§A `cannot_be_ordered`): the case and its details, built by [describe]. */
    data class Unorderable(
        val case: String,
        val details: Map<String, Any?>,
        /** The first release (case `release_cycle`) or object (case `mixed_families`) the details list. */
        val first: PromotionObjectKey,
        val firstVersion: Int?,
        /** Each release (or object) the details name, for the message: family, name, version. */
        val named: List<Triple<FamilyKey, String, Int?>>,
    )

    private data class Rel(
        val obj: Int,
        val version: Int,
    )

    /** The version graph: node per planned release, an edge to every planned release it uses and to the next lower one. */
    private class Graph(
        objects: List<PlannedObjectReleases>,
    ) {
        val objects = objects.sortedWith(compareBy(PromotionObjectKey.ORDER) { it.key })
        val index = this.objects.withIndex().associate { (i, o) -> (o.family to o.id) to i }
        val releases: List<Rel> = this.objects.flatMapIndexed { i, o -> o.releases.map { Rel(i, it.version) } }
        val position = releases.withIndex().associate { (i, r) -> r to i }
        val uses: List<List<Int>> =
            releases.map { rel ->
                val release = this.objects[rel.obj].releases.first { it.version == rel.version }
                val out = LinkedHashSet<Int>()
                release.pins.forEach { pin ->
                    val target = index[pin.family to pin.id] ?: return@forEach
                    position[Rel(target, pin.version)]?.let(out::add)
                }
                this.objects[rel.obj]
                    .releases
                    .map { it.version }
                    .filter { it < rel.version }
                    .maxOrNull()
                    ?.let { lower -> out += position.getValue(Rel(rel.obj, lower)) }
                out.toList()
            }

        fun key(rel: Int): PromotionObjectKey = objects[releases[rel].obj].key

        /** The object graph: X -> Y when a planned release of X uses a planned release of another object Y. */
        fun objectEdges(): List<Set<Int>> =
            objects.indices.map { o ->
                releases.indices
                    .filter { releases[it].obj == o }
                    .flatMap { r -> uses[r].map { releases[it].obj } }
                    .filter { it != o }
                    .toSet()
            }
    }

    /** R3's check, before any push: a version-graph cycle (reported first), or a group of more than one family; null when orderable. */
    fun unorderable(objects: List<PlannedObjectReleases>): Unorderable? {
        val graph = Graph(objects)
        return releaseCycle(graph) ?: mixedFamilies(graph)
    }

    /** A version-graph cycle, the first one in key order described; null when the version graph has none. */
    private fun releaseCycle(graph: Graph): Unorderable? {
        val cycles =
            stronglyConnected(graph.releases.size) { graph.uses[it] }
                .filter { set -> set.size > 1 || set.single().let { r -> r in graph.uses[r] } }
        if (cycles.isEmpty()) return null
        val ordered =
            cycles
                .map { set ->
                    set.sortedWith(
                        compareBy<Int, PromotionObjectKey>(
                            PromotionObjectKey.ORDER,
                        ) { graph.key(it) }.thenBy { graph.releases[it].version },
                    )
                }.sortedWith(
                    compareBy<List<Int>, PromotionObjectKey>(PromotionObjectKey.ORDER) {
                        graph.key(it.first())
                    }.thenBy { graph.releases[it.first()].version },
                )
        val described = ordered.first()
        val rows =
            described.map { r ->
                val o = graph.objects[graph.releases[r].obj]
                linkedMapOf<String, Any?>(
                    "family" to o.family.wire,
                    "id" to o.id,
                    "name" to o.name,
                    "version" to graph.releases[r].version,
                )
            }
        return Unorderable(
            case = CASE_RELEASE_CYCLE,
            details =
                linkedMapOf(
                    "case" to CASE_RELEASE_CYCLE,
                    "sets" to cycles.size,
                    "releases_total" to described.size,
                    "releases" to rows.take(LISTED),
                ),
            first = graph.key(described.first()),
            firstVersion = graph.releases[described.first()].version,
            named = described.map { r -> graph.key(r).let { Triple(it.family, it.name, graph.releases[r].version) } },
        )
    }

    /** A group of more than one family, the first in key order described; null when every group is one family. */
    private fun mixedFamilies(graph: Graph): Unorderable? {
        val mixed =
            groups(graph)
                .filter { group -> group.map { graph.objects[it].family }.toSet().size > 1 }
                .map { group -> group.sortedWith(compareBy(PromotionObjectKey.ORDER) { graph.objects[it].key }) }
                .sortedWith(compareBy(PromotionObjectKey.ORDER) { graph.objects[it.first()].key })
        if (mixed.isEmpty()) return null
        val described = mixed.first()
        return Unorderable(
            case = CASE_MIXED_FAMILIES,
            details =
                linkedMapOf(
                    "case" to CASE_MIXED_FAMILIES,
                    "groups" to mixed.size,
                    "objects_total" to described.size,
                    "objects" to
                        described.take(LISTED).map { o ->
                            val obj = graph.objects[o]
                            linkedMapOf<String, Any?>("family" to obj.family.wire, "id" to obj.id, "name" to obj.name)
                        },
                ),
            first = graph.objects[described.first()].key,
            firstVersion = null,
            named = described.map { o -> graph.objects[o].key.let { Triple(it.family, it.name, null) } },
        )
    }

    /**
     * The steps, in R3's order: a group after every group it uses, among those that may come next the one whose smallest
     * object key is smallest; inside a group the releases in an order of the version graph, the smallest object key and
     * then the lower number first. Precondition: [unorderable] answered null — otherwise [IllegalStateException].
     */
    fun steps(objects: List<PlannedObjectReleases>): List<PlannedStep> {
        if (objects.isEmpty()) return emptyList()
        val graph = Graph(objects)
        val groups = groups(graph)
        groups.forEach { group ->
            check(group.map { graph.objects[it].family }.toSet().size == 1) { "a group of more than one family cannot be a step" }
        }
        val groupOf = IntArray(graph.objects.size)
        groups.forEachIndexed { g, members -> members.forEach { groupOf[it] = g } }
        val objectEdges = graph.objectEdges()
        val needs =
            groups.map { members ->
                members
                    .flatMap { objectEdges[it] }
                    .map { groupOf[it] }
                    .filter { it != groupOf[members.first()] }
                    .toSet()
            }
        val smallest = groups.map { members -> members.minOf { it } } // objects are sorted by key: the lowest index is the smallest key
        val done = BooleanArray(groups.size)
        val steps = ArrayList<PlannedStep>()
        repeat(groups.size) {
            val next =
                groups.indices
                    .filter { !done[it] && needs[it].all { n -> done[n] } }
                    .minByOrNull { smallest[it] }
            checkNotNull(next) { "no group may come next: the object graph has a cycle between groups" }
            done[next] = true
            steps += step(graph, groups[next])
        }
        return steps
    }

    private fun step(
        graph: Graph,
        members: List<Int>,
    ): PlannedStep {
        val inGroup = members.toSet()
        val rels =
            graph.releases.indices
                .filter { graph.releases[it].obj in inGroup }
                .toSet()
        val waiting = rels.associateWith { r -> graph.uses[r].filter { it in rels }.toMutableSet() }
        val order = compareBy<Int> { graph.releases[it].obj }.thenBy { graph.releases[it].version }
        val ready = PriorityQueue(order)
        waiting.filterValues { it.isEmpty() }.keys.forEach(ready::add)
        val sent = ArrayList<Int>()
        val placed = HashSet<Int>()
        while (ready.isNotEmpty()) {
            val r = ready.poll()
            sent += r
            placed += r
            waiting.forEach { (other, needs) ->
                if (other !in placed && needs.remove(r) && needs.isEmpty()) ready += other
            }
        }
        check(sent.size == rels.size) { "releases remain and none may come next: the version graph has a cycle" }
        val sorted = members.sorted()
        return PlannedStep(
            family = graph.objects[sorted.first()].family,
            objects = sorted.map { PlannedObject(graph.objects[it].id, graph.objects[it].name) },
            releases =
                sent.map { r ->
                    val rel = graph.releases[r]
                    graph.objects[rel.obj].releases.first { it.version == rel.version }
                },
        )
    }

    /** The groups: strongly connected sets of the object graph, each sorted (ascending object index = object key). */
    private fun groups(graph: Graph): List<List<Int>> {
        val edges = graph.objectEdges()
        return stronglyConnected(graph.objects.size) { edges[it].toList() }.map { it.sorted() }
    }

    /** Tarjan's strongly connected components, iterative (a plan can hold thousands of releases). */
    internal fun stronglyConnected(
        size: Int,
        next: (Int) -> List<Int>,
    ): List<List<Int>> = Tarjan(size, next).run()

    /** The state of one [stronglyConnected] run: an explicit frame stack instead of recursion. */
    private class Tarjan(
        private val size: Int,
        private val next: (Int) -> List<Int>,
    ) {
        private val index = IntArray(size) { -1 }
        private val low = IntArray(size)
        private val onStack = BooleanArray(size)
        private val stack = ArrayDeque<Int>()
        private val frames = ArrayDeque<Pair<Int, Iterator<Int>>>()
        private val result = ArrayList<List<Int>>()
        private var counter = 0

        fun run(): List<List<Int>> {
            for (start in 0 until size) {
                if (index[start] != -1) continue
                enter(start)
                while (frames.isNotEmpty()) step()
            }
            return result
        }

        private fun enter(node: Int) {
            index[node] = counter
            low[node] = counter
            counter++
            stack.addLast(node)
            onStack[node] = true
            frames.addLast(node to next(node).iterator())
        }

        private fun step() {
            val (node, children) = frames.last()
            if (!children.hasNext()) {
                leave(node)
                return
            }
            val child = children.next()
            if (index[child] == -1) {
                enter(child)
            } else if (onStack[child]) {
                low[node] = minOf(low[node], index[child])
            }
        }

        private fun leave(node: Int) {
            frames.removeLast()
            frames.lastOrNull()?.let { (parent, _) -> low[parent] = minOf(low[parent], low[node]) }
            if (low[node] != index[node]) return
            val component = ArrayList<Int>()
            do {
                val member = stack.removeLast()
                onStack[member] = false
                component += member
            } while (member != node)
            result += component
        }
    }

    const val CASE_RELEASE_CYCLE = "release_cycle"
    const val CASE_MIXED_FAMILIES = "mixed_families"

    /** The most rows a refusal lists (R4.4); every total stays exact. */
    const val LISTED = 50
}
