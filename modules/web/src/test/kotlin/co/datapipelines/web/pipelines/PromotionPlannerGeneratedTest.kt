package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.dependencies.FamilyKey
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * A7 over generated selections and target states (#523 §B, R3, O17): every object is in exactly one step; a step holds
 * more than one object only when its objects are one group (and every group is one step); every pin a step's entry
 * makes to a planned release names an earlier entry of that step or a release of an earlier step; an object's releases
 * ascend. The oracle is NAIVE — reachability by repeated relaxation, order checked as a property — never the planner's
 * own graph code. Floors on the cases that exercised a same-family dependency, a group of two or more objects, and a
 * target that stores part of a group, so the sweep cannot pass vacuously. One fixed seed, and one printed seed.
 *
 * Level 2: the generated selections also hold API roots (drawn from their OWN seeded stream, so the five families'
 * draws are the ones they always were), each release pinning one pipeline release; three facts more over them, each its
 * own assertion — an API step comes after the step of every pipeline its planned releases pin that the plan holds; no
 * API is in a group of two or more objects; no selection without an API plans an API step — with a floor of
 * [FLOOR_WITH_API] cases that hold one.
 */
class PromotionPlannerGeneratedTest {
    @Test
    fun `A7 - the fixed seed`() {
        sweep(FIXED_SEED)
    }

    @Test
    fun `A7 - a printed seed`() {
        val seed = System.nanoTime()
        println("event=promotion.planner.generated seed=$seed")
        sweep(seed)
    }

    private fun sweep(seed: Long) {
        val random = Random(seed)
        val apiRandom = Random(seed + API_STREAM)
        var sameFamily = 0
        var groups = 0
        var partlyStored = 0
        var withApi = 0
        repeat(CASES) { case ->
            val world = generate(random, apiRandom)
            val target =
                world.objects.filter { it.family != FamilyKey.API_ENDPOINT }.associate {
                    it.id to if (random.nextBoolean()) 0 else random.nextInt(0, it.versions + 1)
                } +
                    world.objects.filter { it.family == FamilyKey.API_ENDPOINT }.associate {
                        it.id to if (apiRandom.nextBoolean()) 0 else apiRandom.nextInt(0, it.versions + 1)
                    }
            val planned = plannedOf(world, target)
            if (planned.isEmpty()) return@repeat
            withClue("seed=$seed case=$case") {
                PromotionOrder.unorderable(planned) shouldBe null
                val steps = PromotionOrder.steps(planned)
                check(planned, steps)
                checkApis(planned, steps)
            }
            if (planned.any { it.family == FamilyKey.API_ENDPOINT }) withApi++
            if (sameFamilyDependency(planned)) sameFamily++
            if (groupsOf(planned).any { it.size > 1 }) groups++
            val untouched = groupsOf(plannedOf(world, emptyMap()))
            if (untouched.any { group -> group.size > 1 && group.any { (target[it.second] ?: 0) > 0 } }) partlyStored++
        }
        println(
            "event=promotion.planner.generated seed=$seed same_family=$sameFamily groups=$groups partly_stored=$partlyStored " +
                "with_api=$withApi",
        )
        withApi shouldBeGreaterThanOrEqual FLOOR_WITH_API
        sameFamily shouldBeGreaterThanOrEqual FLOOR_SAME_FAMILY
        groups shouldBeGreaterThanOrEqual FLOOR_GROUPS
        partlyStored shouldBeGreaterThanOrEqual FLOOR_PARTLY_STORED
    }

    /** The three facts, and the ascent, over one plan. */
    @Suppress("CyclomaticComplexMethod") // the oracle states the record's four facts inline, so a reader checks it against R3
    private fun check(
        planned: List<PromotionOrder.PlannedObjectReleases>,
        steps: List<PlannedStep>,
    ) {
        val keys = planned.map { it.family to it.id }
        // (1) every object in exactly one step
        val placed = steps.flatMap { step -> step.objects.map { step.family to it.id } }
        placed.sortedBy { it.toString() } shouldBe keys.sortedBy { it.toString() }

        // (2) a step's objects are exactly one group
        val reach = reachability(planned)
        steps.forEach { step ->
            val objects = step.objects.map { step.family to it.id }
            objects.forEach { x ->
                objects.forEach { y ->
                    withClue("$x and $y share a step") {
                        (
                            x == y ||
                                (reach.getValue(x).contains(y) && reach.getValue(y).contains(x))
                        ) shouldBe
                            true
                    }
                }
            }
        }
        keys.forEach { x ->
            keys.forEach { y ->
                if (x != y && reach.getValue(x).contains(y) && reach.getValue(y).contains(x)) {
                    withClue("$x and $y are one group") { stepOf(steps, x) shouldBe stepOf(steps, y) }
                }
            }
        }

        // (3) every pin to a planned release names an earlier entry of the step or a release of an earlier step
        val plannedReleases = planned.flatMap { o -> o.releases.map { Triple(o.family, o.id, it.version) } }.toSet()
        val sent = HashSet<Triple<FamilyKey, String, Int>>()
        steps.forEach { step ->
            step.releases.forEach { release ->
                release.pins.map { Triple(it.family, it.id, it.version) }.filter { it in plannedReleases }.forEach { pin ->
                    withClue("${release.id}@${release.version} pins $pin") { (pin in sent) shouldBe true }
                }
                sent += Triple(step.family, release.id, release.version)
            }
            // an object's releases ascend inside its step
            step.objects.forEach { obj ->
                val versions = step.releases.filter { it.id == obj.id }.map { it.version }
                versions shouldBe versions.sorted()
            }
        }
    }

    /** Level 2's three facts over one plan, each its own assertion. */
    private fun checkApis(
        planned: List<PromotionOrder.PlannedObjectReleases>,
        steps: List<PlannedStep>,
    ) {
        val plannedReleases = planned.flatMap { o -> o.releases.map { Triple(o.family, o.id, it.version) } }.toSet()
        steps.withIndex().filter { it.value.family == FamilyKey.API_ENDPOINT }.forEach { (index, step) ->
            withClue("an API step ${step.objects.map { it.id }} after the steps of the pipelines it pins") {
                step.releases
                    .flatMap { it.pins }
                    .filter { it.family == FamilyKey.PIPELINE && Triple(it.family, it.id, it.version) in plannedReleases }
                    .forEach { pin -> stepOf(steps, pin.family to pin.id) shouldBeLessThan index }
            }
            withClue("an API is never in a group of two or more objects") { step.objects.size shouldBe 1 }
        }
        if (planned.none { it.family == FamilyKey.API_ENDPOINT }) {
            withClue("no selection without an API plans an API step") { steps.none { it.family == FamilyKey.API_ENDPOINT } shouldBe true }
        }
    }

    private fun stepOf(
        steps: List<PlannedStep>,
        key: Pair<FamilyKey, String>,
    ): Int = steps.indexOfFirst { step -> step.family == key.first && step.objects.any { it.id == key.second } }

    /** Naive reachability over the OBJECT graph of the planned releases: repeated relaxation until nothing changes. */
    private fun reachability(
        planned: List<PromotionOrder.PlannedObjectReleases>,
    ): Map<Pair<FamilyKey, String>, Set<Pair<FamilyKey, String>>> {
        val plannedReleases = planned.flatMap { o -> o.releases.map { Triple(o.family, o.id, it.version) } }.toSet()
        val edges =
            planned.associate { o ->
                (o.family to o.id) to
                    o.releases
                        .flatMap { it.pins }
                        .filter { Triple(it.family, it.id, it.version) in plannedReleases && (it.family to it.id) != (o.family to o.id) }
                        .map { it.family to it.id }
                        .toSet()
            }
        val reach = edges.mapValues { it.value.toMutableSet() }
        var changed = true
        while (changed) {
            changed = false
            reach.forEach { (_, set) ->
                val more = set.flatMap { reach.getValue(it) }.filter { it !in set }
                if (more.isNotEmpty()) {
                    set += more
                    changed = true
                }
            }
        }
        return reach
    }

    private fun groupsOf(planned: List<PromotionOrder.PlannedObjectReleases>): List<Set<Pair<FamilyKey, String>>> {
        val reach = reachability(planned)
        return reach.keys
            .map { x -> setOf(x) + reach.keys.filter { y -> y != x && reach.getValue(x).contains(y) && reach.getValue(y).contains(x) } }
            .distinct()
    }

    private fun sameFamilyDependency(planned: List<PromotionOrder.PlannedObjectReleases>): Boolean {
        val plannedReleases = planned.flatMap { o -> o.releases.map { Triple(o.family, o.id, it.version) } }.toSet()
        return planned.any { o ->
            o.releases.any { r ->
                r.pins.any {
                    it.family == o.family && it.id != o.id &&
                        Triple(it.family, it.id, it.version) in plannedReleases
                }
            }
        }
    }

    // ---- generation ---------------------------------------------------------------------------------------

    private class GeneratedObject(
        val family: FamilyKey,
        val id: String,
        val name: String,
        val route: ApiRoute? = null,
    ) {
        var versions = 0
        val pins = HashMap<Int, List<PlannedPin>>()
    }

    private class World(
        val objects: List<GeneratedObject>,
    )

    /**
     * Templates and pipelines with releases made in ONE global sequence: each new release may pin releases made before
     * it, of its own family or of a lower-ranked one — the version graph is acyclic and every group is of one family,
     * as the product makes them; ties (A1 uses B1, B2 uses A1) arise from the interleaving.
     */
    private fun generate(
        random: Random,
        apiRandom: Random,
    ): World {
        val objects =
            listOf(FamilyKey.TEMPLATE, FamilyKey.PIPELINE).flatMap { family ->
                (1..random.nextInt(2, MAX_OBJECTS + 1)).map { i ->
                    val name = "g/${family.wire}_${'a' + random.nextInt(0, ALPHABET)}$i"
                    GeneratedObject(family, if (family == FamilyKey.TEMPLATE) name else "id-$name", name)
                }
            }
        val made = ArrayList<Pair<GeneratedObject, Int>>()
        repeat(random.nextInt(MIN_RELEASES, MAX_RELEASES + 1)) {
            val obj = objects[random.nextInt(objects.size)]
            obj.versions++
            val candidates = made.filter { (other, _) -> PromotionFamilies.rank(other.family) <= PromotionFamilies.rank(obj.family) }
            val pins =
                (0 until random.nextInt(0, MAX_PINS + 1))
                    .mapNotNull { candidates.randomOrNull(random) }
                    .distinct()
                    .map { (other, version) -> PlannedPin(other.family, other.name, version, other.id, "h-${other.id}-$version") }
            obj.pins[obj.versions] = pins
            made += obj to obj.versions
        }
        return World(objects + apis(made.filter { it.first.family == FamilyKey.PIPELINE }, apiRandom))
    }

    /**
     * Level 2: in about half the cases, up to [MAX_APIS] API roots (route keys over three methods and three paths, so a
     * path is shared by methods), each release pinning ONE pipeline release made before; nothing pins an API.
     */
    private fun apis(
        pipelineReleases: List<Pair<GeneratedObject, Int>>,
        apiRandom: Random,
    ): List<GeneratedObject> {
        if (pipelineReleases.isEmpty() || !apiRandom.nextBoolean()) return emptyList()
        val routes =
            (1..apiRandom.nextInt(1, MAX_APIS + 1))
                .map {
                    ApiRoute("/g/v1/api_${'a' + apiRandom.nextInt(0, API_PATHS)}", API_METHODS[apiRandom.nextInt(0, API_METHODS.size)])
                }.distinct()
        return routes.map { route ->
            val key = EndpointRouteKey.of(EndpointMethod.valueOf(route.method), route.path)
            GeneratedObject(FamilyKey.API_ENDPOINT, key, key, route).apply {
                repeat(apiRandom.nextInt(1, MAX_API_RELEASES + 1)) {
                    versions++
                    val (pipeline, version) = pipelineReleases[apiRandom.nextInt(pipelineReleases.size)]
                    pins[versions] =
                        listOf(PlannedPin(FamilyKey.PIPELINE, pipeline.name, version, pipeline.id, "h-${pipeline.id}-$version"))
                }
            }
        }
    }

    /** Every release above T of every object, with its pins. */
    private fun plannedOf(
        world: World,
        target: Map<String, Int>,
    ): List<PromotionOrder.PlannedObjectReleases> =
        world.objects.mapNotNull { obj ->
            val t = target[obj.id] ?: 0
            val releases =
                ((t + 1)..obj.versions).map { version ->
                    PlannedRelease(obj.id, version, "h-${obj.id}-$version", obj.name, obj.pins[version].orEmpty())
                }
            if (releases.isEmpty()) null else PromotionOrder.PlannedObjectReleases(obj.family, obj.id, obj.name, releases, obj.route)
        }

    private companion object {
        const val FIXED_SEED = 523L
        const val CASES = 600
        const val MAX_OBJECTS = 4
        const val ALPHABET = 26
        const val MIN_RELEASES = 4
        const val MAX_RELEASES = 14
        const val MAX_PINS = 2
        const val FLOOR_SAME_FAMILY = 50
        const val FLOOR_GROUPS = 50
        const val FLOOR_PARTLY_STORED = 20
        const val FLOOR_WITH_API = 50
        const val API_STREAM = 879L
        const val MAX_APIS = 3
        const val MAX_API_RELEASES = 3
        const val API_PATHS = 3
        val API_METHODS = listOf("GET", "POST", "DELETE")
    }
}
