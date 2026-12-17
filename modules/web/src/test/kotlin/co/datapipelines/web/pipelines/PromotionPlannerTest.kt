package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.application.endpoints.StoredEndpointReleaseRow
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
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import io.kotest.assertions.assertSoftly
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
        listOf(0, 2).forEach { reported ->
            val refusal = shouldThrow<ApiException> { planner.checkPosture(inventory(envelopeVersion = reported)) }
            refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
            refusal.details shouldBe mapOf("required" to 1, "reported" to reported.takeIf { it > 0 })
        }
    }

    /**
     * D43 (r8 D44): the sender's `target_is_authoring` as built — the code, its one `details` member `authoring_enabled`
     * true, and the sender's own sentence (the spec tip named the target deployment and carried three members).
     */
    @Test
    fun `D43 - the sender's target_is_authoring carries authoring_enabled true and the sender's own sentence`() {
        val planner = PromotionPlanner(MAX_VERSIONS, DEADLINE_SECONDS)

        val refusal = shouldThrow<ApiException> { planner.checkPosture(inventory(authoring = true)) }

        refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING
        refusal.details shouldBe mapOf("authoring_enabled" to true)
        refusal.message shouldBe "The promotion target has authoring enabled and does not accept promoted content (versioning D7)."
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
    fun `A2 - the target stores 2, the source released 3 and 5 and discarded 4 - ONE step that carries 3 then 5`() {
        val world =
            World().apply {
                pipeline("acme/p", 5, discarded = setOf(4))
                stored(FamilyKey.PIPELINE, "acme/p", 2)
            }

        val plan = planOf(world, pipelines = listOf("acme/p"))

        plan.steps.map { step -> step.objects.map { it.name } to step.releases.map { it.version } } shouldBe
            listOf(listOf("acme/p") to listOf(3, 5))
        plan.plannedReleases shouldBe 2
    }

    /**
     * A7's first sentence at U, over the two families the fake world builds (the three-family form is
     * PromotionTreeWalkE2eTest's): two independent objects per family whose names sort differently by bytes and by a
     * locale (`Z` 0x5A and `B` 0x42 come before `a` 0x61 by bytes; a locale puts `a` first), and a pipeline `a/parent`
     * whose release 2 uses `z/child`. The steps are EXACTLY the hand-written list: templates (rank 1) before pipelines
     * (rank 3); inside a rank by UTF-8 bytes; `z/child` before `a/parent` although `a/parent` is the smaller name.
     */
    @Test
    fun `A7 - a fixture heavy with ties gives exactly the hand-written steps, byte order not a locale's, z-child before a-parent`() {
        val world =
            World().apply {
                template("acme/alpha.sql", 1)
                template("acme/Zeta.sql", 1)
                pipeline("acme/a", 1)
                pipeline("acme/B", 1)
                pipeline("z/child", 1)
                pipeline("a/parent", 2, pins = mapOf(2 to listOf(pin("z/child", 1))))
            }
        val pipelines = listOf("a/parent", "acme/a", "acme/B", "z/child")
        val templates = listOf("acme/alpha.sql", "acme/Zeta.sql")

        val forward = planOf(world, templates = templates, pipelines = pipelines)
        val reversed = planOf(world, templates = templates.reversed(), pipelines = pipelines.reversed())

        val expected =
            listOf(
                listOf("acme/Zeta.sql") to listOf(1),
                listOf("acme/alpha.sql") to listOf(1),
                listOf("acme/B") to listOf(1),
                listOf("acme/a") to listOf(1),
                listOf("z/child") to listOf(1),
                listOf("a/parent") to listOf(1, 2),
            )
        forward.steps.map { step -> step.objects.map { it.name } to step.releases.map { it.version } } shouldBe expected
        reversed.steps.map { step -> step.objects.map { it.name } to step.releases.map { it.version } } shouldBe expected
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

    /**
     * O7 (the #344 rule; r8 D45, base line 45a): the promoter's lens selects ROOTS only. A dependency the lens hides — here
     * a child whose source pointer is parked on a draft, so it is no row of the view — still travels when a lensed caller
     * ticks the root that pins it, ahead of the root.
     */
    @Test
    fun `O7 - a dependency the promoter's lens hides still travels - a lensed press of its root carries it first`() {
        val world =
            World().apply {
                pipeline("acme/child", 1, pointer = StoredReleaseRow.POINTER_OTHER)
                pipeline("acme/p", 1, pins = mapOf(1 to listOf(pin("acme/child", 1))))
            }
        val input = input(world, lensed = true, templates = emptyList(), pipelines = listOf("acme/p"))
        withClue("the control: the lens hides the child - it is no row of the view, its root is") {
            input.rows.getValue(FamilyKey.PIPELINE).map { it.name } shouldBe listOf("acme/p")
        }

        val plan = PromotionPlanner(MAX_VERSIONS, DEADLINE_SECONDS).plan(input)

        plan.steps.map { step -> step.objects.map { it.name } to step.releases.map { it.version } } shouldBe
            listOf(listOf("acme/child") to listOf(1), listOf("acme/p") to listOf(1))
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

    /**
     * A8's message at U, on two fixtures: a template whose release 1 imports its OWN release 2, named `acme/lib` and named
     * `acme/loop` (the second name holds the word the wording must not use, so the check reads the message with the named
     * releases taken out). THE RELEASES: the message names both releases. THE WORDING: it never calls them a loop. THE WAY
     * ON: its four sentences, word for word.
     */
    @Test
    fun `A8 - the cycle's message on acme_lib and on acme_loop - THE RELEASES, THE WORDING and THE WAY ON`() {
        assertSoftly {
            listOf("acme/lib", "acme/loop").forEach { name -> assertCycleMessage(name) }
        }
    }

    /** A8's three checks of the release-cycle message over one fixture name; each is reported by itself under `assertSoftly`. */
    private fun assertCycleMessage(name: String) {
        withClue(name) {
            val world = World().apply { template(name, 2, pins = mapOf(1 to listOf(pin(name, 2, FamilyKey.TEMPLATE)))) }

            val refusal = refused(world, templates = listOf(name))

            refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_CANNOT_BE_ORDERED
            val message = refusal.message.orEmpty()
            val releases = listOf("template $name version 1", "template $name version 2")
            withClue("THE RELEASES: $message") { releases.forEach { message shouldContain it } }
            val wording = releases.fold(message) { text, release -> text.replace(release, "") }
            withClue("THE WORDING: $wording") { wording.lowercase() shouldNotContain "loop" }
            withClue("THE WAY ON: $message") { CYCLE_WAY_ON.forEach { message shouldContain it } }
        }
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

    /**
     * §A rank 3 (A9's "an unsupported one"): a dependency the source answers UNSUPPORTED is its own category, with the
     * pinning family's not-released code, listed after a missing one (rank 2) and after a draft one (rank 1); total 3.
     */
    @Test
    fun `rank 3 - an unsupported dependency is its own category, after a draft one and a missing one, total 3`() {
        val world =
            World().apply {
                pipeline("acme/root", 1, pins = mapOf(1 to listOf(pin("acme/odd", 1), pin("acme/gone", 1), pin("acme/draft", 1))))
                pipeline("acme/draft", 1, lifecycle = Lifecycle.DRAFT)
                unsupported += "acme/odd"
            }

        val refusal = refused(world, pipelines = listOf("acme/root"))

        refusal.details["total"] shouldBe 3
        offenders(refusal).map { it["category"] to it["code"] } shouldBe
            listOf("not_released" to notReleased(), "missing" to notReleased(), "unsupported" to notReleased())
        (offenders(refusal)[2]["details"] as Map<*, *>)["blocker"].toString() shouldContain "acme/odd"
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

    /**
     * A13 case 1: two roots that SHARE a release, exactly at `max-plan-versions` counted as distinct releases (lib 1, p 1,
     * q 1 = 3): the press runs in either tick order and the steps are the hand-written list. Counting per walk would make
     * it 4 (lib twice) and refuse it. Case 2 beside it: one more distinct release (r 1) is refused, alone.
     */
    @Test
    fun `A13 cases 1 and 2 - two roots sharing a release, exactly at the bound, run in either order - one more is refused`() {
        val world =
            World().apply {
                template("acme/lib", 1)
                pipeline("acme/p", 1, pins = mapOf(1 to listOf(pin("acme/lib", 1, FamilyKey.TEMPLATE))))
                pipeline("acme/q", 1, pins = mapOf(1 to listOf(pin("acme/lib", 1, FamilyKey.TEMPLATE))))
                pipeline("acme/r", 1)
            }
        val expected = listOf(listOf("acme/lib") to listOf(1), listOf("acme/p") to listOf(1), listOf("acme/q") to listOf(1))

        listOf(listOf("acme/p", "acme/q"), listOf("acme/q", "acme/p")).forEach { order ->
            withClue("tick order $order") {
                val plan = planOf(world, pipelines = order, maxVersions = 3)
                plan.plannedReleases shouldBe 3
                plan.steps.map { step -> step.objects.map { it.name } to step.releases.map { it.version } } shouldBe expected
            }
        }
        val refusal = refused(world, pipelines = listOf("acme/p", "acme/q", "acme/r"), maxVersions = 3)
        refusal.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
        refusal.details shouldBe mapOf("limit" to PromotionRefusals.LIMIT_VERSIONS, "maximum" to 3)
    }

    /**
     * A13 case 4: fifty rejected names as a PROMOTER (lensed) — one bounded answer: one code, every name absent, listed
     * and total exact, nothing about any object read; fifty-one lists fifty with the exact total. The planner refuses, so
     * no plan exists to push (the push count at the entry is PromotionServiceTest's).
     */
    @Test
    fun `A13 case 4 - fifty names a promoter may not tick are one bounded answer, nothing read`() {
        val world = World().apply { pipeline("acme/real", 1, pointer = StoredReleaseRow.POINTER_OTHER) }
        val fifty = (1..49).map { "acme/ghost_%02d".format(it) } + "acme/real"

        val refusal = refused(world, lensed = true, pipelines = fifty)

        refusal.code shouldBe ApiErrors.pipelineNotFound("acme/real").code
        offenders(refusal).map { it["category"] }.distinct() shouldBe listOf("absent")
        offenders(refusal).size shouldBe 50
        refusal.details["total"] shouldBe 50
        world.reads shouldBe 0

        val fiftyOne = refused(world, lensed = true, pipelines = fifty + "acme/ghost_50")
        offenders(fiftyOne).size shouldBe 50
        fiftyOne.details["total"] shouldBe 51
        world.reads shouldBe 0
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

    // ---- level 2: an API is a promotion row (§C) -----------------------------------------------------------

    /** An API whose release 1 pins `ord/q` at 1 and release 2 pins `ord/p` at 5; the two pipelines on the source only. */
    private fun apiWorld(apiNewest: Int = 2) =
        World().apply {
            pipeline("ord/p", 5)
            pipeline("ord/q", 1)
            api(API_X, apiNewest, pins = (1..apiNewest).associateWith { if (it == 1) listOf(pin("ord/q", 1)) else listOf(pin("ord/p", 5)) })
        }

    @Test
    fun `an API ticked alone against T = 0 - its two pipelines by object key, then the API with releases 1 and 2, each its one pin`() {
        val plan = planOf(apiWorld(), endpoints = listOf(API_X))

        plan.steps.map { step -> step.family to step.objects.map { it.name } } shouldBe
            listOf(
                FamilyKey.PIPELINE to listOf("ord/p"),
                FamilyKey.PIPELINE to listOf("ord/q"),
                FamilyKey.API_ENDPOINT to listOf(API_X),
            )
        val api = plan.steps.last()
        api.releases.map { it.version } shouldBe listOf(1, 2)
        withClue("the dependency itself: the plan HOLDS a step for p and one for q, neither ticked") {
            plan.steps
                .filter { it.family == FamilyKey.PIPELINE }
                .flatMap { step -> step.objects.map { it.name } }
                .toSet() shouldBe
                setOf("ord/p", "ord/q")
        }
        withClue("and the API step waits for exactly those two: release 1 pins q at 1, release 2 pins p at 5, one pin each") {
            api.releases.map { release -> release.pins.map { it.key to it.version } } shouldBe
                listOf(listOf("ord/q" to 1), listOf("ord/p" to 5))
        }
    }

    @Test
    fun `an API against T = 2 with N = 4 - releases 3 and 4 only, and N = T is not planned - not_newer for a caller who is not lensed`() {
        val newer = apiWorld(apiNewest = 4).apply { stored(FamilyKey.API_ENDPOINT, API_X, 2) }
        planOf(newer, endpoints = listOf(API_X)).steps.last().let {
            it.family shouldBe FamilyKey.API_ENDPOINT
            it.releases.map { release -> release.version } shouldBe listOf(3, 4)
        }

        val same = apiWorld().apply { stored(FamilyKey.API_ENDPOINT, API_X, 2) }
        val refusal = refused(same, endpoints = listOf(API_X))
        offenders(refusal).single().let {
            it["category"] shouldBe "not_newer"
            it["name"] shouldBe API_X
            it["target_version"] shouldBe 2
        }
    }

    @Test
    fun `a pipeline ticked alone whose API has a newer release - no API step, and the API and its pipeline ticked - the pipeline first`() {
        val world =
            World().apply {
                pipeline("ord/p", 1)
                api(API_X, 1, pins = mapOf(1 to listOf(pin("ord/p", 1))))
            }
        planOf(world, pipelines = listOf("ord/p")).steps.map { it.family } shouldBe listOf(FamilyKey.PIPELINE)

        planOf(world, pipelines = listOf("ord/p"), endpoints = listOf(API_X)).steps.map { step ->
            step.family to step.objects.map { it.name }
        } shouldBe listOf(FamilyKey.PIPELINE to listOf("ord/p"), FamilyKey.API_ENDPOINT to listOf(API_X))
    }

    @Test
    fun `the order of APIs - by path bytes then method, never by the route key's bytes`() {
        val world =
            World().apply {
                pipeline("ord/p", 1)
                stored(FamilyKey.PIPELINE, "ord/p", 1)
                listOf("/ord/v1/y", API_X, "DELETE $API_X").forEach { api(it, 1, pins = mapOf(1 to listOf(pin("ord/p", 1)))) }
            }

        val plan = planOf(world, endpoints = listOf("/ord/v1/y", API_X, "DELETE $API_X"))

        plan.steps.map { it.objects.single().name } shouldBe listOf("DELETE $API_X", API_X, "/ord/v1/y")
    }

    @Test
    fun `rank 8 for an API - content_differs, the API's version conflict code, reason version_taken, the route's sentence`() {
        val world =
            World().apply {
                pipeline("ord/p", 1)
                stored(FamilyKey.PIPELINE, "ord/p", 1)
                api(API_X, 2, pins = (1..2).associateWith { listOf(pin("ord/p", 1)) }, hashAt = mapOf(1 to "h-mine"))
                stored(FamilyKey.API_ENDPOINT, API_X, 1, hash = "h-theirs")
            }

        val refusal = refused(world, endpoints = listOf(API_X))

        refusal.code shouldBe PipelineErrorCodes.Endpoint.VERSION_CONFLICT
        withClue("the refusal's message is its one offender's: the route's sentence, which names no delete") {
            refusal.message shouldBe EndpointPromotion.versionTakenMessage(API_X, 1)
            refusal.message.orEmpty() shouldNotContain "delete"
        }
        offenders(refusal).single().let {
            it["category"] shouldBe "content_differs"
            it["code"] shouldBe PipelineErrorCodes.Endpoint.VERSION_CONFLICT
            it["name"] shouldBe API_X
            it["details"] shouldBe mapOf("reason" to EndpointPromotion.REASON_VERSION_TAKEN, "version" to 1)
        }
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
        endpoints: List<String> = emptyList(),
    ): PromotionPlan = PromotionPlanner(maxVersions, DEADLINE_SECONDS).plan(input(world, false, templates, pipelines, endpoints))

    private fun refused(
        world: World,
        lensed: Boolean = false,
        templates: List<String> = emptyList(),
        pipelines: List<String> = emptyList(),
        maxVersions: Int = MAX_VERSIONS,
        endpoints: List<String> = emptyList(),
    ): ApiException =
        shouldThrow<ApiException> {
            PromotionPlanner(maxVersions, DEADLINE_SECONDS).plan(input(world, lensed, templates, pipelines, endpoints))
        }

    private fun input(
        world: World,
        lensed: Boolean,
        templates: List<String>,
        pipelines: List<String>,
        endpoints: List<String> = emptyList(),
    ): PromotionPlanner.Input {
        val inventory = inventory(families = world.targetFamilies(), datasources = world.datasources)
        val projection = world.projection()
        val view = PromotableView.of(projection, inventory)
        world.reads = 0
        return PromotionPlanner.Input(
            workspaceId = WS,
            lensed = lensed,
            selection =
                mapOf(FamilyKey.TEMPLATE to templates, FamilyKey.PIPELINE to pipelines, FamilyKey.API_ENDPOINT to endpoints)
                    .filterValues { it.isNotEmpty() },
            rows = PromotionFamilies.ALL.associateWith { view.rows(it) },
            projection =
                PromotionFamilies.RANKED.associateWith { projection.of(it) } +
                    (FamilyKey.API_ENDPOINT to projection.endpoints.filterNot { it.legacy }.map { it.asReleaseRow() }),
            inventory = inventory,
            source = world.source(),
            deadline = Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS.toLong()), clock),
        )
    }

    private fun inventory(
        authoring: Boolean = false,
        envelopeVersion: Int = PromotionWire.ENVELOPE_VERSION,
        families: Map<String, PromotionWire.FamilyInventory> =
            linkedMapOf(
                "template" to PromotionWire.FamilyInventory(),
                "parameter_set" to PromotionWire.FamilyInventory(),
                "pipeline" to PromotionWire.FamilyInventory(),
                "visualization" to PromotionWire.FamilyInventory(),
                "dashboard" to PromotionWire.FamilyInventory(),
                "api_endpoint" to PromotionWire.FamilyInventory(),
            ),
        datasources: List<String> = emptyList(),
    ) = PromotionWire.Inventory(
        envelopeVersion = envelopeVersion,
        deployment = "uat",
        authoringEnabled = authoring,
        workspace = "acme",
        datasources = datasources,
        families = families,
    )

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
            val discarded: Set<Int> = emptySet(),
        ) {
            fun hash(version: Int): String = hashAt[version] ?: "h-$name-$version"
        }

        val objects = ArrayList<Obj>()
        private val target = HashMap<FamilyKey, MutableList<PromotionWire.StoredRelease>>()
        private val hooks = HashMap<String, () -> Unit>()
        private val diagnostics = HashMap<String, (Node) -> Diagnostic>()
        val datasources = ArrayList<String>()

        /** Names the source answers UNSUPPORTED (§A rank 3): a pin to one is a node of that resolution. */
        val unsupported = HashSet<String>()
        var reads = 0

        fun pipeline(
            name: String,
            newest: Int,
            pins: Map<Int, List<Pin>> = emptyMap(),
            datasources: List<String> = emptyList(),
            pointer: String = StoredReleaseRow.POINTER_RELEASE,
            lifecycle: Lifecycle = Lifecycle.RELEASED,
            hashAt: Map<Int, String> = emptyMap(),
            discarded: Set<Int> = emptySet(),
        ) {
            objects += Obj(FamilyKey.PIPELINE, "id-$name", name, newest, pointer, lifecycle, pins, datasources, hashAt, discarded)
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

        /** A level-2 API: its route key is its id and its name (a GET's the bare path, a mutation's `METHOD path`). */
        fun api(
            key: String,
            newest: Int,
            pins: Map<Int, List<Pin>> = emptyMap(),
            hashAt: Map<Int, String> = emptyMap(),
        ) {
            objects +=
                Obj(
                    FamilyKey.API_ENDPOINT,
                    key,
                    key,
                    newest,
                    StoredReleaseRow.POINTER_RELEASE,
                    Lifecycle.RELEASED,
                    pins,
                    emptyList(),
                    hashAt,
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
            if (family == FamilyKey.API_ENDPOINT) {
                val route = checkNotNull(EndpointRouteKey.parse(name)) { "an API's name is its route key" }
                target.getOrPut(family) { ArrayList() } +=
                    PromotionWire.StoredRelease(
                        identity = listOf(route.path, route.method.name),
                        name = route.path,
                        version = newest,
                        bodyHash = hash ?: obj.hash(newest),
                        formatVersion = 1,
                        visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                        currentVersion = newest,
                        pointerState = PromotionWire.POINTER_RELEASED,
                    )
                return
            }
            target.getOrPut(family) { ArrayList() } +=
                PromotionWire.StoredRelease(
                    identity = listOf(obj.id),
                    name = name,
                    version = newest,
                    bodyHash = hash ?: obj.hash(newest),
                    formatVersion = 1,
                    visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                    currentVersion = newest,
                    pointerState = PromotionWire.POINTER_RELEASED,
                )
        }

        fun storedOther(
            family: FamilyKey,
            name: String,
            id: String,
        ) {
            target.getOrPut(family) { ArrayList() } +=
                PromotionWire.StoredRelease(
                    identity = listOf(id),
                    name = name,
                    version = 1,
                    bodyHash = "h-other",
                    formatVersion = 1,
                    visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                    currentVersion = 1,
                    pointerState = PromotionWire.POINTER_RELEASED,
                )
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

        fun targetFamilies(): Map<String, PromotionWire.FamilyInventory> =
            linkedMapOf(
                "template" to PromotionWire.FamilyInventory(storedReleases = target[FamilyKey.TEMPLATE].orEmpty()),
                "parameter_set" to PromotionWire.FamilyInventory(storedReleases = target[FamilyKey.PARAMETER_SET].orEmpty()),
                "pipeline" to PromotionWire.FamilyInventory(storedReleases = target[FamilyKey.PIPELINE].orEmpty()),
                "visualization" to PromotionWire.FamilyInventory(storedReleases = target[FamilyKey.VISUALIZATION].orEmpty()),
                "dashboard" to PromotionWire.FamilyInventory(storedReleases = target[FamilyKey.DASHBOARD].orEmpty()),
                "api_endpoint" to PromotionWire.FamilyInventory(storedReleases = target[FamilyKey.API_ENDPOINT].orEmpty()),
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
                objects.filter { it.family == FamilyKey.API_ENDPOINT }.map {
                    val route = checkNotNull(EndpointRouteKey.parse(it.name)) { "an API's name is its route key" }
                    StoredEndpointReleaseRow(route.path, route.method.name, false, it.newest, it.hash(it.newest), it.pointer, it.newest)
                },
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
                    progress: ReadProgress,
                ): List<SourceRelease> {
                    reads++
                    val obj = objects.single { it.family == family && it.id == id }
                    // The source's RELEASED numbers: a DISCARDED one is not a release (A2's 4).
                    return (1..obj.newest).filterNot { it in obj.discarded }.map { SourceRelease(it, obj.hash(it), obj.name) }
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
                        unresolvedNode(id, pin)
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

        /** A pin the source does not resolve: MISSING, or UNSUPPORTED for a name in [unsupported]. */
        private fun unresolvedNode(
            nodeId: String,
            pin: Pin,
        ): Node {
            val missing = node(nodeId, pin.family, pin.name, pin.version, null, null, null)
            return if (pin.name in unsupported) missing.copy(resolution = Resolution.UNSUPPORTED) else missing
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
        const val API_X = "/ord/v1/x"

        /** A8's way on, the four sentences of the release-cycle message (record R4.4), word for word. */
        val CYCLE_WAY_ON =
            listOf(
                "Releasing a new version does not clear this.",
                "It clears when a release that ties them is discarded on the source.",
                "A release that a live release pins can be discarded only after the releases that pin it, so the discarding " +
                    "starts from the top.",
                "Whether to discard a release is the author's decision.",
            )
    }
}
