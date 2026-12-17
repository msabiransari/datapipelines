package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GroupingPolicy
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.web.pipelines.PromotionPlanDeadline.Phase
import java.util.PriorityQueue

/**
 * R3's two graphs over the PLANNED releases and the order of the steps (#523 §B). The CHECK ([unorderable]) and the
 * ORDERING ([steps]) are two functions: the ordering's precondition is a version graph without a cycle and groups of
 * one family each, and handed anything else it throws [IllegalStateException] — never a refusal code, never a partial
 * order, so a planner that lost its check can neither push nor answer a catalogued refusal.
 *
 * #523 r10 (R11): both take the press's [PromotionPlanDeadline] and count every element they visit on it, so an
 * expired planning deadline ends them in progress with the standalone refusal — never a partial order or offender. Each
 * object's releases are one contiguous range of the version graph's nodes, and the groups and the releases inside a
 * group are ordered by two priority queues over what each waits for: the same order as before (record R3), in work
 * proportional to the nodes, edges and pins rather than their products.
 *
 * #523 r11: every element a pass visits counts, whether or not it holds anything — a release with no pin and no lower
 * number still has its adjacency built, an object with no edge still has its edge set built, a group with nothing to
 * wait for is still laid out — and the steps are counted as they are EMITTED ([Phase.STEPS_EMIT]), apart from the
 * queue's initialization ([Phase.STEPS_ORDER]).
 */
object PromotionOrder {
    /** One planned object: its family, identity, current source name and its planned releases, ascending. */
    data class PlannedObjectReleases(
        val family: FamilyKey,
        val id: String,
        val name: String,
        val releases: List<PlannedRelease>,
        /** An API's typed route, the one its object key orders by; null for the five families. */
        val route: ApiRoute? = null,
        val rank: Int = PromotionFamilies.rankOrDefault(family),
        val keyComponents: List<String> = route?.let { listOf(it.path, it.method) } ?: listOf(id),
    ) {
        val key: PromotionObjectKey get() = PromotionObjectKey(family, name, id, route, rank, keyComponents)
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

    /**
     * The version graph: a node per planned release, an edge to every planned release it uses and to the next lower one;
     * and the object graph over it (X -> Y when a planned release of X uses a planned release of another object Y).
     * #523 r10 (R11): every element visited is one unit of [phase] on [clock], and each object's nodes are ONE contiguous
     * range of [releases] (objects in key order), so no pass scans the releases of another object. #523 r11: each node's
     * adjacency and each object's edge set is one unit on its own, before any pin or edge it holds.
     */
    private class Graph(
        objects: List<PlannedObjectReleases>,
        val clock: PromotionPlanDeadline,
        phase: Phase,
    ) {
        val objects: List<PlannedObjectReleases> =
            clock.whole { objects.sortedWith(clock.ticking(phase, compareBy(PromotionObjectKey.ORDER) { it.key })) }
        private val index = clock.whole { HashMap<Pair<FamilyKey, String>, Int>(capacity(this.objects.size)) }
        val releases = ArrayList<Rel>()

        /** Each node's planned release: its object's FIRST release of that number. */
        val planned = ArrayList<PlannedRelease>()

        /** Object o's nodes are `first[o] until first[o + 1]`. */
        val first = clock.whole { IntArray(this.objects.size + 1) }
        private val position: HashMap<Rel, Int>
        private val lower = ArrayList<Int?>()
        val uses: List<List<Int>>
        val objectEdges: List<Set<Int>>

        init {
            this.objects.forEachIndexed { i, o ->
                clock.tick(phase)
                index[o.family to o.id] = i
                first[i] = releases.size
                val firstOf = HashMap<Int, PlannedRelease>()
                val versions = ArrayList<Int>()
                o.releases.forEach { release ->
                    clock.tick(phase)
                    releases += Rel(i, release.version)
                    planned += firstOf.getOrPut(release.version) { release.also { versions += it.version } }
                }
                // The next lower planned number of each number: the distinct numbers ascending, each after the one below.
                clock.whole { versions.sortWith(clock.ticking(phase, naturalOrder())) }
                val below = HashMap<Int, Int>()
                for (j in 1 until versions.size) {
                    clock.tick(phase)
                    below[versions[j]] = versions[j - 1]
                }
                o.releases.forEach { release ->
                    clock.tick(phase)
                    lower += below[release.version]
                }
            }
            first[this.objects.size] = releases.size
            position = clock.whole { HashMap(capacity(releases.size)) }
            releases.forEachIndexed { i, rel ->
                clock.tick(phase)
                position[rel] = i
            }
            uses = releases.indices.map { usesOf(it, phase) }
            objectEdges = this.objects.indices.map { edgesOf(it, phase) }
        }

        /** The planned releases node [r] uses — each pin's, when planned — then its next lower one; each once. */
        private fun usesOf(
            r: Int,
            phase: Phase,
        ): List<Int> {
            clock.tick(phase)
            val out = ArrayList<Int>()
            val seen = HashSet<Int>()
            planned[r].pins.forEach { pin ->
                clock.tick(phase)
                val target = index[pin.family to pin.id] ?: return@forEach
                position[Rel(target, pin.version)]?.let { if (seen.add(it)) out += it }
            }
            lower[r]?.let { version ->
                clock.tick(phase)
                position.getValue(Rel(releases[r].obj, version)).let { if (seen.add(it)) out += it }
            }
            return out
        }

        /** The other objects object [o]'s planned releases use, in the order its nodes first reach them. */
        private fun edgesOf(
            o: Int,
            phase: Phase,
        ): Set<Int> {
            clock.tick(phase)
            val out = LinkedHashSet<Int>()
            for (r in first[o] until first[o + 1]) {
                clock.tick(phase)
                uses[r].forEach { used ->
                    clock.tick(phase)
                    val other = releases[used].obj
                    if (other != o) out += other
                }
            }
            return out
        }

        fun key(rel: Int): PromotionObjectKey = objects[releases[rel].obj].key
    }

    /**
     * R3's check, before any push: a version-graph cycle (reported first), or a group of more than one family; null when
     * orderable. #523 r10: the work is counted on [clock] — the graphs as [Phase.CHECK_GRAPH], the components and their
     * description as [Phase.CHECK_TRAVERSAL] — and ends with the standalone refusal once the press's deadline has passed.
     */
    fun unorderable(
        objects: List<PlannedObjectReleases>,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        registry: PromotableFamilyRegistry? = null,
    ): Unorderable? {
        val graph = Graph(objects, clock, Phase.CHECK_GRAPH)
        return releaseCycle(graph) ?: mixedFamilies(graph, registry)
    }

    /** A version-graph cycle, the first one in key order described; null when the version graph has none. */
    private fun releaseCycle(graph: Graph): Unorderable? {
        val clock = graph.clock
        val phase = Phase.CHECK_TRAVERSAL
        val cycles = stronglyConnected(graph.releases.size, clock, phase) { graph.uses[it] }.filter { isCycle(graph, it, phase) }
        if (cycles.isEmpty()) return null
        val inSet = compareBy<Int, PromotionObjectKey>(PromotionObjectKey.ORDER) { graph.key(it) }.thenBy { graph.releases[it].version }
        val ordered =
            cycles
                .map { set ->
                    clock.tick(phase)
                    clock.whole { set.sortedWith(clock.ticking(phase, inSet)) }
                }.let { sets ->
                    clock.whole {
                        sets.sortedWith(
                            clock.ticking(
                                phase,
                                compareBy<List<Int>, PromotionObjectKey>(PromotionObjectKey.ORDER) {
                                    graph.key(it.first())
                                }.thenBy { graph.releases[it.first()].version },
                            ),
                        )
                    }
                }
        val described = ordered.first()
        val rows =
            described.take(LISTED).map { r ->
                clock.tick(phase)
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
                    "releases" to rows,
                ),
            first = graph.key(described.first()),
            firstVersion = graph.releases[described.first()].version,
            named =
                described.map { r ->
                    clock.tick(phase)
                    graph.key(r).let { Triple(it.family, it.name, graph.releases[r].version) }
                },
        )
    }

    /** A strongly connected set of the version graph is a cycle: more than one release, or one that uses itself. */
    private fun isCycle(
        graph: Graph,
        set: List<Int>,
        phase: Phase,
    ): Boolean {
        graph.clock.tick(phase)
        return set.size > 1 ||
            set.single().let { r ->
                graph.uses[r].any {
                    graph.clock.tick(phase)
                    it == r
                }
            }
    }

    /** A group of more than one family, or a tied group in a family whose grouping policy forbids ties; null when orderable. */
    private fun mixedFamilies(
        graph: Graph,
        registry: PromotableFamilyRegistry? = null,
    ): Unorderable? {
        val clock = graph.clock
        val phase = Phase.CHECK_TRAVERSAL
        val byKey = compareBy<Int, PromotionObjectKey>(PromotionObjectKey.ORDER) { graph.objects[it].key }
        val mixed =
            groups(graph, phase)
                .filter { group ->
                    clock.tick(phase)
                    val family = graph.objects[group.first()].family
                    val hasOtherFamily =
                        group.any {
                            clock.tick(phase)
                            graph.objects[it].family != family
                        }
                    val disallowedTie =
                        registry != null &&
                            group.size > 1 &&
                            registry.descriptor(family)?.groupingPolicy != GroupingPolicy.SAME_FAMILY_TIED
                    hasOtherFamily || disallowedTie
                }.map { group ->
                    clock.tick(phase)
                    clock.whole { group.sortedWith(clock.ticking(phase, byKey)) }
                }.let { sorted ->
                    clock.whole {
                        sorted.sortedWith(clock.ticking(phase, compareBy(PromotionObjectKey.ORDER) { graph.objects[it.first()].key }))
                    }
                }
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
                            clock.tick(phase)
                            val obj = graph.objects[o]
                            linkedMapOf<String, Any?>("family" to obj.family.wire, "id" to obj.id, "name" to obj.name)
                        },
                ),
            first = graph.objects[described.first()].key,
            firstVersion = null,
            named =
                described.map { o ->
                    clock.tick(phase)
                    graph.objects[o].key.let { Triple(it.family, it.name, null) }
                },
        )
    }

    /**
     * The steps, in R3's order: a group after every group it uses, among those that may come next the one whose smallest
     * object key is smallest; inside a group the releases in an order of the version graph, the smallest object key and
     * then the lower number first. Precondition: [unorderable] answered null — otherwise [IllegalStateException].
     * #523 r10: the graphs and groups are counted as [Phase.STEPS_GRAPH], the ordering of the groups and of the releases
     * inside each as [Phase.STEPS_ORDER], on [clock]; an expired press deadline ends it with the standalone refusal.
     * #523 r11: [Phase.STEPS_ORDER] is now the ready queue's initialization alone; every step EMITTED — the group taken
     * from the queue, the releases inside it laid out and ordered, the step built, the waiting groups released — counts
     * as [Phase.STEPS_EMIT], and [PromotionPlanDeadline.emitted] is told each step appended.
     */
    fun steps(
        objects: List<PlannedObjectReleases>,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        registry: PromotableFamilyRegistry? = null,
    ): List<PlannedStep> {
        if (objects.isEmpty()) return emptyList()
        val graph = Graph(objects, clock, Phase.STEPS_GRAPH)
        val groups = groups(graph, Phase.STEPS_GRAPH)
        val groupOf = groupOf(graph, groups, clock, registry)
        // What each group waits for, and who waits for it: the groups its objects use, each once.
        val waiting = clock.whole { IntArray(groups.size) }
        val waitedBy =
            List(groups.size) {
                clock.tick(Phase.STEPS_GRAPH)
                ArrayList<Int>()
            }
        groups.forEachIndexed { g, members ->
            clock.tick(Phase.STEPS_GRAPH)
            val needs = HashSet<Int>()
            members.forEach { o ->
                clock.tick(Phase.STEPS_GRAPH)
                graph.objectEdges[o].forEach { other ->
                    clock.tick(Phase.STEPS_GRAPH)
                    val need = groupOf[other]
                    if (need != g && needs.add(need)) {
                        waiting[g]++
                        waitedBy[need] += g
                    }
                }
            }
        }
        // Among the groups that may come next, the one whose smallest object key is smallest (members ascend by key). The
        // queue's comparisons count where they happen: initializing it (STEPS_ORDER), then emitting steps (STEPS_EMIT).
        var queuePhase = Phase.STEPS_ORDER
        val byFirst = compareBy<Int> { groups[it].first() }
        val ready =
            PriorityQueue<Int> { a, b ->
                clock.tick(queuePhase)
                byFirst.compare(a, b)
            }
        groups.indices.forEach {
            clock.tick(Phase.STEPS_ORDER)
            if (waiting[it] == 0) ready += it
        }
        queuePhase = Phase.STEPS_EMIT
        val steps = ArrayList<PlannedStep>(groups.size)
        while (ready.isNotEmpty()) {
            clock.tick(Phase.STEPS_EMIT)
            val next = ready.poll()
            steps += step(graph, groups[next], groupOf, next)
            clock.emitted(steps.size)
            waitedBy[next].forEach { other ->
                clock.tick(Phase.STEPS_EMIT)
                if (--waiting[other] == 0) ready += other
            }
        }
        check(steps.size == groups.size) { "no group may come next: the object graph has a cycle between groups" }
        return steps
    }

    /** Each object's group, every group of one permitted family ([Phase.STEPS_GRAPH]). */
    private fun groupOf(
        graph: Graph,
        groups: List<List<Int>>,
        clock: PromotionPlanDeadline,
        registry: PromotableFamilyRegistry? = null,
    ): IntArray {
        val groupOf = clock.whole { IntArray(graph.objects.size) }
        groups.forEachIndexed { g, members ->
            clock.tick(Phase.STEPS_GRAPH)
            val family = graph.objects[members.first()].family
            members.forEach {
                clock.tick(Phase.STEPS_GRAPH)
                check(graph.objects[it].family == family) { "a group of more than one family cannot be a step" }
                groupOf[it] = g
            }
            if (registry != null && members.size > 1) {
                check(registry.descriptor(family)?.groupingPolicy == GroupingPolicy.SAME_FAMILY_TIED) {
                    "family $family does not permit multi-object tied steps"
                }
            }
        }
        return groupOf
    }

    private fun step(
        graph: Graph,
        members: List<Int>,
        groupOf: IntArray,
        g: Int,
    ): PlannedStep {
        val clock = graph.clock
        val phase = Phase.STEPS_EMIT
        val rels = ArrayList<Int>()
        members.forEach { o ->
            for (r in graph.first[o] until graph.first[o + 1]) {
                clock.tick(phase)
                rels += r
            }
        }
        // Each release waits for the releases of this group it uses; once they are sent it may come next.
        val waiting = HashMap<Int, Int>()
        val waitedBy = HashMap<Int, MutableList<Int>>()
        rels.forEach { r ->
            clock.tick(phase)
            var count = 0
            graph.uses[r].forEach { used ->
                clock.tick(phase)
                if (groupOf[graph.releases[used].obj] == g) {
                    count++
                    waitedBy.getOrPut(used) { ArrayList() } += r
                }
            }
            waiting[r] = count
        }
        val order = compareBy<Int> { graph.releases[it].obj }.thenBy { graph.releases[it].version }
        val ready = PriorityQueue(clock.ticking(phase, order))
        rels.forEach { r ->
            clock.tick(phase)
            if (waiting.getValue(r) == 0) ready += r
        }
        val sent = ArrayList<Int>(rels.size)
        while (ready.isNotEmpty()) {
            clock.tick(phase)
            val r = ready.poll()
            sent += r
            waitedBy[r]?.forEach { other ->
                clock.tick(phase)
                val left = waiting.getValue(other) - 1
                waiting[other] = left
                if (left == 0) ready += other
            }
        }
        check(sent.size == rels.size) { "releases remain and none may come next: the version graph has a cycle" }
        return PlannedStep(
            family = graph.objects[members.first()].family,
            objects =
                members.map {
                    clock.tick(phase)
                    val obj = graph.objects[it]
                    PlannedObject(obj.id, obj.name, obj.keyComponents)
                },
            releases =
                sent.map {
                    clock.tick(phase)
                    graph.planned[it]
                },
        )
    }

    /** The groups: strongly connected sets of the object graph, each sorted (ascending object index = object key). */
    private fun groups(
        graph: Graph,
        phase: Phase,
    ): List<List<Int>> =
        stronglyConnected(graph.objects.size, graph.clock, phase) { graph.objectEdges[it] }.map {
            graph.clock.tick(phase)
            graph.clock.whole { it.sortedWith(graph.clock.ticking(phase, naturalOrder())) }
        }

    /** Tarjan's strongly connected components, iterative (a plan can hold thousands of releases); each step one unit. */
    internal fun stronglyConnected(
        size: Int,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        phase: Phase = Phase.CHECK_TRAVERSAL,
        next: (Int) -> Iterable<Int>,
    ): List<List<Int>> = Tarjan(size, clock, phase, next).run()

    /** The state of one [stronglyConnected] run: an explicit frame stack instead of recursion. */
    private class Tarjan(
        private val size: Int,
        private val clock: PromotionPlanDeadline,
        private val phase: Phase,
        private val next: (Int) -> Iterable<Int>,
    ) {
        /** A node's index PLUS ONE; 0 = not visited yet (a zeroed array: no initializing pass over the nodes). */
        private val index = clock.whole { IntArray(size) }
        private val low = clock.whole { IntArray(size) }
        private val onStack = clock.whole { BooleanArray(size) }
        private val stack = ArrayDeque<Int>()
        private val frames = ArrayDeque<Pair<Int, Iterator<Int>>>()
        private val result = ArrayList<List<Int>>()
        private var counter = 0

        fun run(): List<List<Int>> {
            for (start in 0 until size) {
                clock.tick(phase)
                if (index[start] != 0) continue
                enter(start)
                while (frames.isNotEmpty()) step()
            }
            return result
        }

        private fun enter(node: Int) {
            counter++
            index[node] = counter
            low[node] = counter
            stack.addLast(node)
            onStack[node] = true
            frames.addLast(node to next(node).iterator())
        }

        private fun step() {
            clock.tick(phase)
            val (node, children) = frames.last()
            if (!children.hasNext()) {
                leave(node)
                return
            }
            val child = children.next()
            if (index[child] == 0) {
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
                clock.tick(phase)
                val member = stack.removeLast()
                onStack[member] = false
                component += member
            } while (member != node)
            result += component
        }
    }

    /** A hash table's initial capacity for [size] entries at the default load factor: no rehash while it fills. */
    private fun capacity(size: Int): Int = (size / LOAD_FACTOR).toInt() + 1

    private const val LOAD_FACTOR = 0.75f

    const val CASE_RELEASE_CYCLE = "release_cycle"
    const val CASE_MIXED_FAMILIES = "mixed_families"

    /** The most rows a refusal lists (R4.4); every total stays exact. */
    const val LISTED = 50
}
