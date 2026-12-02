package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.Diagnostic
import co.datapipelines.dependencies.DiagnosticKind
import co.datapipelines.dependencies.Edge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.LimitKind
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.Relationship
import co.datapipelines.dependencies.Resolution
import co.datapipelines.dependencies.ResolvedIdentity
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.VersionInfo
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * [PromotionPlanner] (#523 §B, layer U): the posture, R4.2's names, R2's versions, R3's steps, R4.4's ranks with their
 * order and cut, and R11's two limits — over a FAKE source whose snapshots are real [GraphSnapshot]s built from a small
 * world of objects, releases and pins. The rows handed in are §E's, computed by [PromotableView] from the world's
 * projection and the target's `stored_releases`, as the press computes them.
 */
class PromotionPlannerTest {
    // ---- R4.1 and R4.2 -------------------------------------------------------------------------------------

    @Test
    fun `posture - an authoring target, then a target without promotion steps, each alone`() {
        val planner = PromotionPlanner(MAX_VERSIONS, DEADLINE_SECONDS)

        shouldThrow<ApiException> { planner.checkPosture(inventory(authoring = true)) }.code shouldBe
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING
        listOf(null, 0).forEach { reported ->
            val refusal = shouldThrow<ApiException> { planner.checkPosture(inventory(steps = reported)) }
            refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
            refusal.details shouldBe mapOf("required" to 1, "reported" to reported)
        }
    }

    @Test
    fun `a lensed caller's miss is absent, and nothing about the object is read`() {
        // Not a row (its source pointer is on a draft): a lensed caller cannot tell it from an object that does not exist.
        val world = World().apply { pipeline("acme/hidden", 1, pointer = StoredReleaseRow.POINTER_OTHER) }

        val refusal = refused(world, lensed = true, pipelines = listOf("acme/hidden", "acme/nowhere"))

        refusal.code shouldBe ApiErrors.pipelineNotFound("acme/hidden").code
        offenders(refusal).map { it["category"] } shouldBe listOf("absent", "absent")
        world.reads shouldBe 0
    }

    @Test
    fun `a caller who is not lensed - absent, not released and not newer told apart, each not_newer row its own T`() {
        val world =
            World().apply {
                pipeline("acme/draft_only", 1, pointer = StoredReleaseRow.POINTER_OTHER)
                pipeline("acme/old_b", 2)
                pipeline("acme/old_a", 3)
                stored(FamilyKey.PIPELINE, "acme/old_b", 2)
                stored(FamilyKey.PIPELINE, "acme/old_a", 3)
            }

        val first = refused(world, pipelines = listOf("acme/old_b", "acme/nowhere", "acme/old_a", "acme/draft_only"))
        val second = refused(world, pipelines = listOf("acme/old_a", "acme/draft_only", "acme/nowhere", "acme/old_b"))

        bytes(first) shouldBe bytes(second)
        offenders(first).map { it["name"] to it["category"] } shouldBe
            listOf(
                "acme/draft_only" to "not_released",
                "acme/nowhere" to "absent",
                "acme/old_a" to "not_newer",
                "acme/old_b" to "not_newer",
            )
        offenders(first).map { it["target_version"] } shouldBe listOf(null, null, 3, 2)
    }

    // ---- R2 and R3: the versions and the steps ----------------------------------------------------------

    @Test
    fun `the two-pipeline group on an empty target - ONE step, objects in key order, releases B1, A1, B2`() {
        val plan = planOf(tiedPair(), pipelines = listOf("acme/b"))

        plan.steps.size shouldBe 1
        plan.steps
            .single()
            .objects
            .map { it.name } shouldBe listOf("acme/a", "acme/b")
        plan.steps
            .single()
            .releases
            .map { it.name to it.version } shouldBe listOf("acme/b" to 1, "acme/a" to 1, "acme/b" to 2)
    }

    @Test
    fun `the same selection with B1 stored - TWO steps, A then B`() {
        val world = tiedPair().apply { stored(FamilyKey.PIPELINE, "acme/b", 1) }

        val plan = planOf(world, pipelines = listOf("acme/b"))

        plan.steps.map { step -> step.objects.map { it.name } to step.releases.map { it.version } } shouldBe
            listOf(listOf("acme/a") to listOf(1), listOf("acme/b") to listOf(2))
    }

    @Test
    fun `with A1 and B1 stored - one step, B release 2`() {
        val world =
            tiedPair().apply {
                stored(FamilyKey.PIPELINE, "acme/a", 1)
                stored(FamilyKey.PIPELINE, "acme/b", 1)
            }

        val plan = planOf(world, pipelines = listOf("acme/b"))

        plan.steps.map { step -> step.objects.map { it.name } to step.releases.map { it.version } } shouldBe
            listOf(listOf("acme/b") to listOf(2))
    }

    @Test
    fun `a ring of three objects is one step, its releases in the version graph's order`() {
        val world =
            World().apply {
                pipeline("acme/a", 1, pins = mapOf(1 to listOf(pin("acme/b", 1))))
                pipeline("acme/b", 2, pins = mapOf(2 to listOf(pin("acme/c", 1))))
                pipeline("acme/c", 2, pins = mapOf(2 to listOf(pin("acme/a", 1))))
            }

        val plan = planOf(world, pipelines = listOf("acme/a", "acme/b", "acme/c"))

        plan.steps.size shouldBe 1
        plan.steps
            .single()
            .objects
            .map { it.name } shouldBe listOf("acme/a", "acme/b", "acme/c")
        plan.steps
            .single()
            .releases
            .map { it.name to it.version } shouldBe
            listOf("acme/b" to 1, "acme/a" to 1, "acme/c" to 1, "acme/b" to 2, "acme/c" to 2)
    }

    @Test
    fun `an object that USES a group is its own later step when ticked, and in NO step when not`() {
        val world = tiedPair().apply { pipeline("acme/0", 1, pins = mapOf(1 to listOf(pin("acme/b", 2)))) }

        planOf(world, pipelines = listOf("acme/0", "acme/b")).steps.map { step -> step.objects.map { it.name } } shouldBe
            listOf(listOf("acme/a", "acme/b"), listOf("acme/0"))
        planOf(world, pipelines = listOf("acme/b")).steps.map { step -> step.objects.map { it.name } } shouldBe
            listOf(listOf("acme/a", "acme/b"))
    }

    @Test
    fun `a template whose release 2 imports its own release 1 - one step, releases 1 then 2`() {
        val world = World().apply { template("acme/lib", 2, pins = mapOf(2 to listOf(pin("acme/lib", 1, FamilyKey.TEMPLATE)))) }

        val plan = planOf(world, templates = listOf("acme/lib"))

        plan.steps.map { step -> step.objects.map { it.name } to step.releases.map { it.version } } shouldBe
            listOf(listOf("acme/lib") to listOf(1, 2))
    }

    @Test
    fun `R2 - a dependency travels up to the highest number any planned release uses, and nothing at or below T`() {
        val world =
            World().apply {
                template("acme/lib", 5)
                pipeline("acme/p", 3, pins = mapOf(3 to listOf(pin("acme/lib", 3, FamilyKey.TEMPLATE))))
                stored(FamilyKey.TEMPLATE, "acme/lib", 1)
                stored(FamilyKey.PIPELINE, "acme/p", 2)
            }

        val plan = planOf(world, pipelines = listOf("acme/p"))

        plan.steps.map { step -> step.objects.single().name to step.releases.map { it.version } } shouldBe
            listOf("acme/lib" to listOf(2, 3), "acme/p" to listOf(3))
    }

    @Test
    fun `the template-pin case - key and id are the name, the node's UUID is nowhere in the plan, a pipeline pin's id is its id`() {
        val world =
            World().apply {
                template("t", 1)
                pipeline("acme/child", 1)
                pipeline("acme/root", 1, pins = mapOf(1 to listOf(pin("t", 1, FamilyKey.TEMPLATE), pin("acme/child", 1))))
            }

        val plan = planOf(world, pipelines = listOf("acme/root"))

        val pins =
            plan.steps
                .last()
                .releases
                .single()
                .pins
        pins.map { Triple(it.family, it.key, it.id) } shouldContainExactly
            listOf(Triple(FamilyKey.PIPELINE, "acme/child", world.idOf("acme/child")), Triple(FamilyKey.TEMPLATE, "t", "t"))
        plan.toString() shouldNotContain world.templateUuid("t")
    }

    @Test
    fun `the ordering, handed a two-release cycle directly, throws an internal error - never a partial order`() {
        val a = PromotionOrder.PlannedObjectReleases(FamilyKey.PIPELINE, "ia", "acme/a", listOf(rel("ia", 1, "ib")))
        val b = PromotionOrder.PlannedObjectReleases(FamilyKey.PIPELINE, "ib", "acme/b", listOf(rel("ib", 1, "ia")))

        shouldThrow<IllegalStateException> { PromotionOrder.steps(listOf(a, b)) }
    }

    @Test
    fun `a version graph with a cycle is ONE unorderable offender, release_cycle, and no plan`() {
        val world =
            World().apply {
                pipeline("acme/a", 1, pins = mapOf(1 to listOf(pin("acme/b", 1))))
                pipeline("acme/b", 1, pins = mapOf(1 to listOf(pin("acme/a", 1))))
            }

        val refusal = refused(world, pipelines = listOf("acme/a"))

        refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_CANNOT_BE_ORDERED
        offenders(refusal).single()["category"] shouldBe "unorderable"
        (offenders(refusal).single()["details"] as Map<*, *>)["case"] shouldBe PromotionOrder.CASE_RELEASE_CYCLE
    }

    // ---- R4.4: the ranks, the order, the cut --------------------------------------------------------------

    @Test
    fun `ranks - not released, missing, incomplete, cycle, datasource, content, name held, each its category and code`() {
        val cases: List<Triple<String, World.() -> Unit, Pair<String, String>>> =
            listOf(
                Triple("a draft dependency", { pipeline("acme/c", 1, lifecycle = Lifecycle.DRAFT) }, "not_released" to notReleased()),
                Triple("a missing dependency", { }, "missing" to notReleased()),
                Triple("a LIMIT diagnostic", {
                    pipeline("acme/c", 1)
                    limitOn("acme/root")
                }, "incomplete" to ReleaseFamily.PIPELINE.code(ReleaseRefusal.DEPENDENCY_LIMIT)),
                Triple("a CYCLE diagnostic", {
                    pipeline("acme/c", 1)
                    cycleOn("acme/root")
                }, "cycle" to ReleaseFamily.PIPELINE.code(ReleaseRefusal.DEPENDENCY_CYCLE)),
            )
        cases.forEach { (name, setup, expected) ->
            withClue(name) {
                val world = World().apply { pipeline("acme/root", 1, pins = mapOf(1 to listOf(pin("acme/c", 1)))) }.apply(setup)
                val first = offenders(refused(world, pipelines = listOf("acme/root"))).first()
                first["category"] to first["code"] shouldBe expected
            }
        }

        val datasource = World().apply { pipeline("acme/root", 1, datasources = listOf("lake_x")) }
        offenders(refused(datasource, pipelines = listOf("acme/root"))).single().let {
            it["category"] to it["code"] shouldBe ("missing_datasource" to PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES)
        }

        val content =
            World()
                .apply {
                    pipeline("acme/root", 2, hashAt = mapOf(1 to "h-mine"))
                }.apply { stored(FamilyKey.PIPELINE, "acme/root", 1, hash = "h-theirs") }
        offenders(refused(content, pipelines = listOf("acme/root"))).single().let {
            it["category"] to it["code"] shouldBe ("content_differs" to PipelineErrorCodes.Import.VERSION_CONFLICT)
        }

        val held = World().apply { pipeline("acme/root", 1) }.apply { storedOther(FamilyKey.PIPELINE, "acme/root", "someone-else") }
        offenders(refused(held, pipelines = listOf("acme/root"))).single().let {
            it["category"] to it["code"] shouldBe ("name_held" to PipelineErrorCodes.Versioning.PROMOTION_NAME_HELD)
        }
    }

    @Test
    fun `two missing datasource names on one release - two offenders by the name, total 2`() {
        val world = World().apply { pipeline("acme/root", 1, datasources = listOf("lake_z", "lake_a")) }

        val refusal = refused(world, pipelines = listOf("acme/root"))

        refusal.details["total"] shouldBe 2
        offenders(refusal).map { (it["details"] as Map<*, *>)["name"] } shouldBe listOf("lake_a", "lake_z")
    }

    @Test
    fun `two releases whose keys order them AGAINST the names they miss - the same bytes both ways, acme_a first`() {
        val world =
            World().apply {
                pipeline("acme/a", 1, datasources = listOf("lake_z"))
                pipeline("acme/z", 1, datasources = listOf("lake_a"))
            }

        val first = refused(world, pipelines = listOf("acme/a", "acme/z"))
        val second = refused(world, pipelines = listOf("acme/z", "acme/a"))

        bytes(first) shouldBe bytes(second)
        offenders(first).first()["name"] shouldBe "acme/a"
        first.message shouldContain "lake_z"
    }

    @Test
    fun `51 distinct offenders list 50 with total 51, 52 list the 50 smallest names in order`() {
        val fiftyOne = World().apply { pipeline("acme/root", 1, datasources = (1..51).map { "lake_%03d".format(it) }) }
        refused(fiftyOne, pipelines = listOf("acme/root")).details.let {
            it["total"] shouldBe 51
            it["listed"] shouldBe 50
        }

        val names = (1..52).map { "lake_%03d".format(it) }
        val fiftyTwo = World().apply { pipeline("acme/root", 1, datasources = names.reversed()) }
        val refusal = refused(fiftyTwo, pipelines = listOf("acme/root"))
        refusal.details["total"] shouldBe 52
        offenders(refusal).map { (it["details"] as Map<*, *>)["name"] } shouldBe names.take(50)
    }

    @Test
    fun `the same finding reached through two roots is ONE offender, the same bytes in both orders`() {
        val world =
            World().apply {
                pipeline("acme/c", 1, lifecycle = Lifecycle.DRAFT)
                pipeline("acme/p1", 1, pins = mapOf(1 to listOf(pin("acme/c", 1))))
                pipeline("acme/p2", 1, pins = mapOf(1 to listOf(pin("acme/c", 1), pin("acme/missing", 4))))
            }

        val first = refused(world, pipelines = listOf("acme/p1", "acme/p2"))
        val second = refused(world, pipelines = listOf("acme/p2", "acme/p1"))

        bytes(first) shouldBe bytes(second)
        offenders(first).map { it["category"] to it["name"] } shouldBe listOf("not_released" to "acme/c", "missing" to "acme/missing")
        offenders(first).last()["key"] shouldBe "acme/missing"
    }

    @Test
    fun `two offenders of different ranks are ordered by rank with the exact total`() {
        val world =
            World().apply {
                pipeline("acme/a", 1, datasources = listOf("lake_a"))
                pipeline("acme/z", 1, pins = mapOf(1 to listOf(pin("acme/missing", 1))))
            }

        val refusal = refused(world, pipelines = listOf("acme/a", "acme/z"))

        offenders(refusal).map { it["category"] } shouldBe listOf("missing", "missing_datasource")
        refusal.details["total"] shouldBe 2
        refusal.code shouldBe notReleased()
    }

    // ---- R11 and the walk's own bound -------------------------------------------------------------------

    @Test
    fun `max-plan-versions counts distinct releases - one past it is plan_limit_exceeded, alone`() {
        val world = World().apply { pipeline("acme/p", 3, datasources = listOf("lake_missing")) }

        val refusal = refused(world, pipelines = listOf("acme/p"), maxVersions = 2)

        refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
        refusal.details shouldBe mapOf("limit" to PromotionRefusals.LIMIT_VERSIONS, "maximum" to 2)
        planOf(world.apply { datasources += "lake_missing" }, pipelines = listOf("acme/p"), maxVersions = 3).plannedReleases shouldBe 3
    }

    @Test
    fun `a deadline that expires in the third walk after an offender was found in the first - plan_limit_exceeded, no offenders`() {
        val world =
            World().apply {
                pipeline("acme/a", 1, datasources = listOf("lake_missing"))
                pipeline("acme/b", 1)
                pipeline("acme/c", 1)
                onSnapshot("acme/c") { clock.advance(Duration.ofSeconds(DEADLINE_SECONDS.toLong() + 1)) }
            }

        val refusal = refused(world, pipelines = listOf("acme/a", "acme/b", "acme/c"))

        refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
        refusal.details shouldBe mapOf("limit" to PromotionRefusals.LIMIT_DEADLINE, "maximum" to DEADLINE_SECONDS)
        (refusal.details as Map<*, *>).containsKey("offenders") shouldBe false
    }

    @Test
    fun `a walk the press's deadline ended inside it is plan_limit_exceeded`() {
        val world = World().apply { pipeline("acme/a", 1) }.apply { onSnapshot("acme/a") { throw DeadlineExceeded(FamilyKey.PIPELINE) } }

        refused(world, pipelines = listOf("acme/a")).code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
    }

    @Test
    fun `a walk ended by its OWN bound passes metadata_unavailable through, alone, after an offender was already found`() {
        val own = ApiException("pipeline.release.metadata_unavailable", "The walk's own bound.")
        val world =
            World().apply {
                pipeline("acme/a", 1, datasources = listOf("lake_missing"))
                pipeline("acme/b", 1)
                onSnapshot("acme/b") { throw own }
            }

        val refusal = refused(world, pipelines = listOf("acme/a", "acme/b"))

        (refusal === own) shouldBe true
    }

    @Test
    fun `a LIMIT diagnostic together with a draft dependency - both listed, and NOT plan_limit_exceeded`() {
        val world =
            World().apply {
                pipeline("acme/c", 1, lifecycle = Lifecycle.DRAFT)
                pipeline("acme/root", 1, pins = mapOf(1 to listOf(pin("acme/c", 1))))
                limitOn("acme/root")
            }

        val refusal = refused(world, pipelines = listOf("acme/root"))

        offenders(refusal).map { it["category"] } shouldBe listOf("not_released", "incomplete")
        refusal.code shouldBe notReleased()
    }

    // ---- harness ----------------------------------------------------------------------------------------

    private val clock = MutableClock(Instant.parse("2026-12-02T00:00:00Z"))

    private fun notReleased(): String = ReleaseFamily.PIPELINE.code(ReleaseRefusal.DEPENDENCY_NOT_RELEASED)

    /** A1 uses B1, B2 uses A1: two tied pipelines (R3, O17). */
    private fun tiedPair() =
        World().apply {
            pipeline("acme/a", 1, pins = mapOf(1 to listOf(pin("acme/b", 1))))
            pipeline("acme/b", 2, pins = mapOf(2 to listOf(pin("acme/a", 1))))
        }

    private fun rel(
        id: String,
        version: Int,
        uses: String,
    ) = PlannedRelease(id, version, "h", id, listOf(PlannedPin(FamilyKey.PIPELINE, uses, 1, uses, "h")))

    private fun planOf(
        world: World,
        templates: List<String> = emptyList(),
        pipelines: List<String> = emptyList(),
        maxVersions: Int = MAX_VERSIONS,
    ): PromotionPlan = PromotionPlanner(maxVersions, DEADLINE_SECONDS).plan(input(world, false, templates, pipelines))

    private fun refused(
        world: World,
        lensed: Boolean = false,
        templates: List<String> = emptyList(),
        pipelines: List<String> = emptyList(),
        maxVersions: Int = MAX_VERSIONS,
    ): ApiException =
        shouldThrow<ApiException> {
            PromotionPlanner(maxVersions, DEADLINE_SECONDS).plan(input(world, lensed, templates, pipelines))
        }

    private fun input(
        world: World,
        lensed: Boolean,
        templates: List<String>,
        pipelines: List<String>,
    ): PromotionPlanner.Input {
        val inventory = inventory(stored = world.targetRows(), datasources = world.datasources)
        val projection = world.projection()
        val view = PromotableView.of(projection, inventory)
        world.reads = 0
        return PromotionPlanner.Input(
            workspaceId = WS,
            lensed = lensed,
            selection = mapOf(FamilyKey.TEMPLATE to templates, FamilyKey.PIPELINE to pipelines),
            rows = PromotionFamilies.RANKED.associateWith { view.rows(it) },
            projection = PromotionFamilies.RANKED.associateWith { projection.of(it) },
            inventory = inventory,
            source = world.source(),
            deadline = Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS.toLong()), clock),
        )
    }

    private fun inventory(
        authoring: Boolean = false,
        steps: Int? = 1,
        stored: PromotionWire.StoredReleases =
            PromotionWire.StoredReleases(
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
            ),
        datasources: List<String> = emptyList(),
    ) = PromotionWire.Inventory("uat", authoring, "acme", datasources = datasources, promotionSteps = steps, storedReleases = stored)

    @Suppress("UNCHECKED_CAST")
    private fun offenders(refusal: ApiException): List<Map<String, Any?>> = refusal.details["offenders"] as List<Map<String, Any?>>

    private fun bytes(refusal: ApiException): String =
        PipelineJson.objectMapper().writeValueAsString(
            mapOf(
                "code" to refusal.code,
                "message" to refusal.message,
                "details" to refusal.details,
            ),
        )

    private fun pin(
        name: String,
        version: Int,
        family: FamilyKey = FamilyKey.PIPELINE,
    ) = Pin(family, name, version)

    /** The source and the target of one case: objects with their releases and pins, and what the target stores. */
    private inner class World {
        inner class Obj(
            val family: FamilyKey,
            val id: String,
            val name: String,
            val newest: Int,
            val pointer: String,
            val lifecycle: Lifecycle,
            val pins: Map<Int, List<Pin>>,
            val datasources: List<String>,
            val hashAt: Map<Int, String>,
        ) {
            fun hash(version: Int): String = hashAt[version] ?: "h-$name-$version"
        }

        val objects = ArrayList<Obj>()
        private val target = HashMap<FamilyKey, MutableList<PromotionWire.StoredRelease>>()
        private val hooks = HashMap<String, () -> Unit>()
        private val diagnostics = HashMap<String, (Node) -> Diagnostic>()
        val datasources = ArrayList<String>()
        var reads = 0

        fun pipeline(
            name: String,
            newest: Int,
            pins: Map<Int, List<Pin>> = emptyMap(),
            datasources: List<String> = emptyList(),
            pointer: String = StoredReleaseRow.POINTER_RELEASE,
            lifecycle: Lifecycle = Lifecycle.RELEASED,
            hashAt: Map<Int, String> = emptyMap(),
        ) {
            objects += Obj(FamilyKey.PIPELINE, "id-$name", name, newest, pointer, lifecycle, pins, datasources, hashAt)
        }

        fun template(
            name: String,
            newest: Int,
            pins: Map<Int, List<Pin>> = emptyMap(),
        ) {
            objects +=
                Obj(
                    FamilyKey.TEMPLATE,
                    name,
                    name,
                    newest,
                    StoredReleaseRow.POINTER_RELEASE,
                    Lifecycle.RELEASED,
                    pins,
                    emptyList(),
                    emptyMap(),
                )
        }

        fun idOf(name: String): String = objects.single { it.name == name }.id

        fun templateUuid(name: String): String = UUID.nameUUIDFromBytes(name.toByteArray()).toString()

        fun stored(
            family: FamilyKey,
            name: String,
            newest: Int,
            hash: String? = null,
        ) {
            val obj = objects.single { it.family == family && it.name == name }
            target.getOrPut(family) { ArrayList() } +=
                PromotionWire.StoredRelease(obj.id, name, newest, hash ?: obj.hash(newest), PromotionWire.Pointer.RELEASE, newest)
        }

        fun storedOther(
            family: FamilyKey,
            name: String,
            id: String,
        ) {
            target.getOrPut(family) { ArrayList() } += PromotionWire.StoredRelease(id, name, 1, "h-other", PromotionWire.Pointer.RELEASE, 1)
        }

        fun onSnapshot(
            name: String,
            hook: () -> Unit,
        ) {
            hooks[name] = hook
        }

        fun limitOn(name: String) {
            diagnostics[name] = { root -> Diagnostic(DiagnosticKind.LIMIT, root.nodeId, null, "limit", LimitKind.entries.first(), 3) }
        }

        fun cycleOn(name: String) {
            diagnostics[name] =
                { root -> Diagnostic(DiagnosticKind.CYCLE, root.nodeId, null, "cycle", trail = listOf(root.nodeId, root.nodeId)) }
        }

        fun targetRows(): PromotionWire.StoredReleases =
            PromotionWire.StoredReleases(
                target[FamilyKey.TEMPLATE].orEmpty(),
                target[FamilyKey.PARAMETER_SET].orEmpty(),
                target[FamilyKey.PIPELINE].orEmpty(),
                target[FamilyKey.VISUALIZATION].orEmpty(),
                target[FamilyKey.DASHBOARD].orEmpty(),
            )

        fun projection(): PromotionStoredReleases.Projection {
            fun rows(family: FamilyKey) =
                objects.filter { it.family == family && it.lifecycle == Lifecycle.RELEASED }.map {
                    StoredReleaseRow(
                        it.id,
                        it.name,
                        it.name,
                        it.newest,
                        it.hash(it.newest),
                        it.pointer,
                        it.newest.takeIf { _ ->
                            it.pointer ==
                                StoredReleaseRow.POINTER_RELEASE
                        },
                    )
                }
            return PromotionStoredReleases.Projection(
                rows(FamilyKey.TEMPLATE),
                rows(FamilyKey.PARAMETER_SET),
                rows(FamilyKey.PIPELINE),
                rows(FamilyKey.VISUALIZATION),
                rows(FamilyKey.DASHBOARD),
            )
        }

        fun source(): PromotionSource =
            object : PromotionSource {
                override fun exists(
                    family: FamilyKey,
                    name: String,
                    deadline: Deadline,
                ): Boolean {
                    reads++
                    return objects.any { it.family == family && it.name == name }
                }

                override fun releases(
                    family: FamilyKey,
                    id: String,
                    deadline: Deadline,
                ): List<SourceRelease> {
                    reads++
                    val obj = objects.single { it.family == family && it.id == id }
                    return (1..obj.newest).map { SourceRelease(it, obj.hash(it), obj.name) }
                }

                override fun snapshot(
                    family: FamilyKey,
                    key: String,
                    version: Int,
                    deadline: Deadline,
                ): GraphSnapshot {
                    reads++
                    hooks[key]?.invoke()
                    return snapshotOf(objects.single { it.family == family && it.name == key }, version)
                }
            }

        private fun snapshotOf(
            obj: Obj,
            version: Int,
        ): GraphSnapshot {
            val root = node("n0", obj.family, obj.name, version, entity(obj), obj.hash(version), Lifecycle.RELEASED)
            val nodes = arrayListOf(root)
            val edges = ArrayList<Edge>()
            obj.pins[version].orEmpty().forEach { pin ->
                val pinned = objects.singleOrNull { it.family == pin.family && it.name == pin.name }
                val id = "n${nodes.size}"
                nodes +=
                    if (pinned == null) {
                        node(id, pin.family, pin.name, pin.version, null, null, null)
                    } else {
                        node(id, pin.family, pin.name, pin.version, entity(pinned), pinned.hash(pin.version), pinned.lifecycle)
                    }
                edges += edge("e${edges.size}", root, nodes.last())
            }
            obj.datasources.forEach { name ->
                nodes += node("n${nodes.size}", FamilyKey.DATASOURCE, name, null, "ds-$name", null, null)
                edges += edge("e${edges.size}", root, nodes.last())
            }
            val found = listOfNotNull(diagnostics[obj.name]?.invoke(root))
            val complete = found.isEmpty()
            return GraphSnapshot(
                1,
                listOf("n0"),
                nodes,
                edges,
                found,
                complete,
                if (complete) true else null,
                if (complete) emptyList() else null,
                Instant.EPOCH,
                "x",
            )
        }

        private fun entity(obj: Obj): String = if (obj.family == FamilyKey.TEMPLATE) templateUuid(obj.name) else obj.id

        private fun node(
            nodeId: String,
            family: FamilyKey,
            name: String,
            version: Int?,
            entity: String?,
            hash: String?,
            lifecycle: Lifecycle?,
        ): Node {
            val resolved = entity != null
            return Node(
                nodeId = nodeId,
                identity = entity?.let { ResolvedIdentity(family, OwnerScope.Workspace(WS), it, version) },
                requestedAddress = ObjectAddress(family, LookupScope(WS), name),
                requestedSelector = version?.let { Selector.ExactVersion(it) } ?: Selector.Entity,
                name = name,
                displayName = name,
                subtype = null,
                versionInfo = if (!resolved) null else version?.let { VersionInfo.Artifact(it) } ?: VersionInfo.Unversioned,
                resolution = if (resolved) Resolution.RESOLVED else Resolution.MISSING,
                lifecycle = lifecycle,
                operational = null,
                capabilities = Capabilities.NONE,
                currentVersion = version,
                bodyHash = hash,
                generation = null,
                observations = emptyList(),
            )
        }

        private fun edge(
            id: String,
            from: Node,
            to: Node,
        ) = Edge(
            edgeId = id,
            fromNodeId = from.nodeId,
            toNodeId = to.nodeId,
            relationship =
                Relationship.entries.firstOrNull {
                    it.from == from.family && it.to == to.family
                } ?: Relationship.entries.first(),
            sourcePath = null,
            requestedSelector = to.requestedSelector,
            resolvedVersion = to.versionInfo?.number,
            constraints = emptyList(),
        )
    }

    /** A pin as the body writes it: the family, the NAME, the exact number. */
    private data class Pin(
        val family: FamilyKey,
        val name: String,
        val version: Int,
    )

    private class MutableClock(
        private var now: Instant,
    ) : Clock() {
        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        val WS: UUID = UUID.fromString("00000000-0000-4000-8000-0000000000a1")
        const val MAX_VERSIONS = 1000
        const val DEADLINE_SECONDS = 20
    }
}
