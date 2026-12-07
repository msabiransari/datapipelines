package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.PriorityQueue
import kotlin.random.Random

/**
 * #523 r10 — [PromotionOrder] after r10 against the r9 algorithm it replaced, copied VERBATIM below as [R9Order] (from
 * `f04dcda19`, `PromotionOrder.kt:34-299`; only its visibility and the qualified names changed). r10 made both graph
 * operations count their work on the press's deadline and replaced the per-object scans of all releases and the
 * repeated scans of all groups with contiguous ranges and two priority queues; the record's order (R3) must not move.
 * Over generated plans — cycles between releases, groups of one and of several families, pins to unplanned numbers —
 * the check answers the SAME case, details, first key and named list, and the ordering the SAME steps (or the same
 * failure), unbounded and under a bounded deadline far in the future. Floors keep the sweep from passing vacuously.
 */
class PromotionOrderParityTest {
    @Test
    fun `r10 - the check and the order are the r9 algorithm's, over generated plans, unbounded and bounded`() {
        val random = Random(SEED)
        var cycles = 0
        var mixed = 0
        var grouped = 0
        repeat(CASES) { case ->
            val planned = generate(random)
            val bounded = PromotionPlanDeadline(Deadline.after(Duration.ofHours(1)), DEADLINE_SECONDS)
            withClue("seed=$SEED case=$case") {
                val expected = R9Order.unorderable(planned)
                // toString as well: the details maps' member ORDER is the wire's, and map equality ignores it.
                PromotionOrder.unorderable(planned).toString() shouldBe expected.toString()
                PromotionOrder.unorderable(planned, bounded).toString() shouldBe expected.toString()
                PromotionOrder.unorderable(planned) shouldBe expected
                when (expected?.case) {
                    PromotionOrder.CASE_RELEASE_CYCLE -> cycles++
                    PromotionOrder.CASE_MIXED_FAMILIES -> mixed++
                    else -> if (R9Order.steps(planned).any { it.objects.size > 1 }) grouped++
                }
                val steps = runCatching { R9Order.steps(planned) }
                listOf(PromotionPlanDeadline.UNBOUNDED, bounded).forEach { clock ->
                    val actual = runCatching { PromotionOrder.steps(planned, clock) }
                    actual.getOrNull() shouldBe steps.getOrNull()
                    actual.exceptionOrNull()?.let { it::class to it.message } shouldBe
                        steps.exceptionOrNull()?.let { it::class to it.message }
                }
            }
        }
        println("event=promotion.order.parity seed=$SEED cases=$CASES cycles=$cycles mixed=$mixed grouped=$grouped")
        cycles shouldBeGreaterThanOrEqual FLOOR
        mixed shouldBeGreaterThanOrEqual FLOOR
        grouped shouldBeGreaterThanOrEqual FLOOR
    }

    /**
     * One generated plan: objects with ascending distinct numbers, pins to any object's numbers. Half the cases are
     * "tidy" — one family, and every pin to a LOWER number than the pinning release's — so the version graph has no
     * cycle and the plan is ordered, often with groups of several objects; the others mix families freely.
     */
    private fun generate(random: Random): List<PromotionOrder.PlannedObjectReleases> {
        val tidy = random.nextBoolean()
        val only = PromotionFamilies.RANKED[random.nextInt(PromotionFamilies.RANKED.size)]
        val count = random.nextInt(1, MAX_OBJECTS + 1)
        val shapes =
            List(count) { i ->
                val family = if (tidy) only else PromotionFamilies.RANKED[random.nextInt(PromotionFamilies.RANKED.size)]
                val versions = (1..MAX_VERSION).shuffled(random).take(random.nextInt(1, MAX_RELEASES + 1)).sorted()
                Triple(family, "id-$i", versions)
            }
        return shapes.map { (family, id, versions) ->
            val releases =
                versions.map { version ->
                    val pins =
                        List(random.nextInt(0, MAX_PINS + 1)) {
                            val (pinFamily, pinId, pinVersions) = shapes[random.nextInt(shapes.size)]
                            val choices = if (tidy) pinVersions.filter { it < version } else pinVersions
                            // Mostly a planned number; sometimes one the plan does not carry (no edge).
                            val pinVersion =
                                if (choices.isEmpty() || random.nextInt(4) == 0) MAX_VERSION + 1 else choices[random.nextInt(choices.size)]
                            PlannedPin(pinFamily, pinId, pinVersion, pinId, "h")
                        }
                    PlannedRelease(id, version, "h-$id-$version", "acme/n${random.nextInt(NAMES)}", pins)
                }
            PromotionOrder.PlannedObjectReleases(family, id, "acme/n${random.nextInt(NAMES)}", releases)
        }
    }

    /** The r9 algorithm, verbatim. */
    @Suppress("detekt:all")
    private object R9Order {
        private data class Rel(
            val obj: Int,
            val version: Int,
        )

        /** The version graph: node per planned release, an edge to every planned release it uses and to the next lower one. */
        private class Graph(
            objects: List<PromotionOrder.PlannedObjectReleases>,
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
        fun unorderable(objects: List<PromotionOrder.PlannedObjectReleases>): PromotionOrder.Unorderable? {
            val graph = Graph(objects)
            return releaseCycle(graph) ?: mixedFamilies(graph)
        }

        /** A version-graph cycle, the first one in key order described; null when the version graph has none. */
        private fun releaseCycle(graph: Graph): PromotionOrder.Unorderable? {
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
            return PromotionOrder.Unorderable(
                case = PromotionOrder.CASE_RELEASE_CYCLE,
                details =
                    linkedMapOf(
                        "case" to PromotionOrder.CASE_RELEASE_CYCLE,
                        "sets" to cycles.size,
                        "releases_total" to described.size,
                        "releases" to rows.take(PromotionOrder.LISTED),
                    ),
                first = graph.key(described.first()),
                firstVersion = graph.releases[described.first()].version,
                named = described.map { r -> graph.key(r).let { Triple(it.family, it.name, graph.releases[r].version) } },
            )
        }

        /** A group of more than one family, the first in key order described; null when every group is one family. */
        private fun mixedFamilies(graph: Graph): PromotionOrder.Unorderable? {
            val mixed =
                groups(graph)
                    .filter { group -> group.map { graph.objects[it].family }.toSet().size > 1 }
                    .map { group -> group.sortedWith(compareBy(PromotionObjectKey.ORDER) { graph.objects[it].key }) }
                    .sortedWith(compareBy(PromotionObjectKey.ORDER) { graph.objects[it.first()].key })
            if (mixed.isEmpty()) return null
            val described = mixed.first()
            return PromotionOrder.Unorderable(
                case = PromotionOrder.CASE_MIXED_FAMILIES,
                details =
                    linkedMapOf(
                        "case" to PromotionOrder.CASE_MIXED_FAMILIES,
                        "groups" to mixed.size,
                        "objects_total" to described.size,
                        "objects" to
                            described.take(PromotionOrder.LISTED).map { o ->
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
        fun steps(objects: List<PromotionOrder.PlannedObjectReleases>): List<PlannedStep> {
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
        private fun stronglyConnected(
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
    }

    private companion object {
        const val SEED = 523_10L
        const val CASES = 4000
        const val MAX_OBJECTS = 9
        const val MAX_RELEASES = 3
        const val MAX_VERSION = 5
        const val MAX_PINS = 2
        const val NAMES = 4
        const val DEADLINE_SECONDS = 20
        const val FLOOR = 50
    }
}
