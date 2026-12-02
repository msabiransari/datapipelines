package co.datapipelines.integration

import co.datapipelines.integration.PromotionChainFixtures.Companion.WORKSPACE_ID
import co.datapipelines.integration.PromotionChainFixtures.Companion.portOf
import co.datapipelines.integration.PromotionChainFixtures.Family
import co.datapipelines.integration.PromotionChainFixtures.Jdbc
import co.datapipelines.integration.PromotionChainFixtures.Refused
import co.datapipelines.integration.PromotionChainFixtures.Sender
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * #523 §H — layer E2: the tree walk between two REAL servers in this JVM. `dev` (authoring on) is booted with a
 * [PromotionRecordingRelay] as its one target; the relay records every request and FORWARDS it to `uat` (authoring
 * off, its own server key, the writer guard's wait at 10 s). Every press is the sender's real press (the mutation entry
 * `PromotionService.promote`, driven by reflection as the chain class drives it, as the workspace administrator); what
 * landed is read from uat's OWN database and inventory, what was sent from the relay's record. Every list of steps a
 * case expects is WRITTEN in the case, never computed by product code.
 *
 * Each case seeds its own objects under names of its own (`test/w523/<case>/…`) and reads the target's state it starts
 * from, so any one case runs alone (D13). Every hold is the test's own lock or latch, bounded by 30 s and released in a
 * `finally`; no case sleeps to let another thread get somewhere.
 *
 * - **E1** — A1, §B's pin rule, A2, A3, A4 (five families, each twice), A5's three sentences, A18.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass") // §H's two-server table is ONE class over one pair of booted servers (r4 brief); a split re-boots both
class PromotionTreeWalkE2eTest {
    // ------------------------------------------------------------------ E1: A1, the whole tree from one tick

    /**
     * A1 — only a dashboard is ticked, on a target that stores nothing of it: two templates (a leaf importing a library),
     * a set, two pipelines (a parent that reads through the leaf and runs the child), two charts and the dashboard land
     * one object per step, in the WRITTEN order, with the source's numbers and hashes.
     */
    @Test
    @Order(10)
    fun `A1 - ticking only a dashboard lands its templates, set, pipelines, charts and itself - the written list of steps`() {
        val n = names("a1")
        fixtures.template(portDev, n.lib, "<#macro one>1</#macro>", isLibrary = true)
        fixtures.template(portDev, n.leaf, "SELECT <@lib.one/> AS n", imports = listOf(n.lib))
        val childId = fixtures.pipeline(portDev, devJdbc, n.child)
        fixtures.pipeline(portDev, devJdbc, n.parent, listOf(fixtures.reader(DATASOURCE, n.leaf, 1), fixtures.runs(n.child, 1)))
        fixtures.set(portDev, devJdbc, n.set)
        fixtures.visualization(portDev, devJdbc, n.chartA)
        fixtures.visualization(portDev, devJdbc, n.chartB)
        fixtures.dashboard(portDev, n.dash, n.parent, 1, listOf(n.chartA, n.chartB), set = n.set)

        val press = press(dashboards = listOf(n.dash))

        val written =
            listOf(
                Sent("template", listOf(n.lib to 1)),
                Sent("template", listOf(n.leaf to 1)),
                Sent("parameter_set", listOf(n.set to 1)),
                Sent("pipeline", listOf(n.child to 1)),
                Sent("pipeline", listOf(n.parent to 1)),
                Sent("visualization", listOf(n.chartA to 1)),
                Sent("visualization", listOf(n.chartB to 1)),
                Sent("dashboard", listOf(n.dash to 1)),
            )
        assertSoftly {
            withClue("the result: ${press.tree}") { press.tree["state"] shouldBe "completed" }
            withClue("the relay's recorded steps, object by object and number by number") { press.sent shouldBe written }
            listOf(
                Family.TEMPLATE to n.lib,
                Family.TEMPLATE to n.leaf,
                Family.PARAMETER_SET to n.set,
                Family.PIPELINE to n.child,
                Family.PIPELINE to n.parent,
                Family.VISUALIZATION to n.chartA,
                Family.VISUALIZATION to n.chartB,
                Family.DASHBOARD to n.dash,
            ).forEach { (family, name) ->
                withClue("$family $name: uat's hash at 1 is dev's") {
                    chain.hashOf(uatJdbc, family, name, 1) shouldBe chain.hashOf(devJdbc, family, name, 1)
                }
            }
            assertA1Pins(press, n, childId)
        }
    }

    /**
     * A1's pins as recorded: the two template pins (the leaf's import of the library, the parent's read of the leaf) name
     * each template by its NAME in `key` and `id`, a WRITTEN pair list; the parent's pipeline pin carries the child's id;
     * every pipeline pin (the parent's, the dashboard's source) carries dev's id of the pipeline it names.
     */
    private fun assertA1Pins(
        press: Press,
        n: Names,
        childId: String,
    ) {
        val pins = press.pushes.flatMap { entries(it) }.flatMap { it.path("pins").toList() }
        withClue("the template pins as (key, id): $pins") {
            pins.filter { it.path("family").asText() == "template" }.map { it.path("key").asText() to it.path("id").asText() } shouldBe
                listOf(n.lib to n.lib, n.leaf to n.leaf)
        }
        val parentEntry = press.pushes.flatMap { entries(it) }.single { nameOf(it) == n.parent }
        val childPin = parentEntry.path("pins").single { it.path("family").asText() == "pipeline" }
        withClue("the parent's pipeline pin carries the child's pipeline id: $childPin") {
            childPin.path("key").asText() shouldBe n.child
            childPin.path("id").asText() shouldBe childId
        }
        pins.filter { it.path("family").asText() == "pipeline" }.forEach { pin ->
            withClue("every pipeline pin carries dev's id of the pipeline it names: $pin") {
                pin.path("id").asText() shouldBe
                    devJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '${pin.path("key").asText()}'")
            }
        }
    }

    // ------------------------------------------------------------------ E1: §B's pin rule

    /**
     * §B — a template is identified by its NAME on the wire, never by either server's internal id. `t` is released on dev
     * at 1 and the same name, number and body are SEEDED on uat (a repository fixture: the release's rows copied, the
     * object row under a UUID of uat's own). The two internal ids are read and are different (the floor). A dev pipeline
     * that pins `t` 1 is pressed: ONE step, the pipeline's; its pins row names `t` by name with dev's hash; no internal id
     * travels; uat answers `added` and the pipeline runs there.
     */
    @Test
    @Order(20)
    fun `B - the pin rule - a template is pinned by its name, neither server's internal id travels, the pipeline runs on uat`() {
        val n = names("b")
        fixtures.template(portDev, n.leaf)
        seedTemplateOnUat(n.leaf)
        val devUuid = devJdbc.scalar("SELECT id::text FROM templates WHERE name = '${n.leaf}'")
        val uatUuid = uatJdbc.scalar("SELECT id::text FROM templates WHERE name = '${n.leaf}'")
        withClue("the floor: each server holds t under an internal id of its own") { uatUuid shouldNotBe devUuid }
        val pipelineId = fixtures.pipeline(portDev, devJdbc, n.parent, listOf(fixtures.reader(DATASOURCE, n.leaf, 1)))

        val press = press(pipelines = listOf(n.parent))

        val body = press.pushes.single().body
        assertSoftly {
            withClue("ONE step, the pipeline's: the template is not newer") {
                press.sent shouldBe
                    listOf(Sent("pipeline", listOf(n.parent to 1)))
            }
            val pin = entries(press.pushes.single()).single().path("pins").single()
            withClue("the pins row: $pin") {
                pin.path("family").asText() shouldBe "template"
                pin.path("key").asText() shouldBe n.leaf
                pin.path("id").asText() shouldBe n.leaf
                pin.path("version").asInt() shouldBe 1
                pin.path("body_hash").asText() shouldBe chain.hashOf(devJdbc, Family.TEMPLATE, n.leaf, 1)
            }
            withClue("no internal id of t anywhere in the recorded body") {
                body shouldNotContain devUuid
                body shouldNotContain uatUuid
            }
            withClue("uat's answer") { outcomes(press.tree) shouldBe listOf(Triple(n.parent, 1, "added")) }
            withClue("the pipeline runs on uat") { fixtures.execute(portUat, uatJdbc, pipelineId) shouldBe "SUCCESS" }
        }
    }

    // ------------------------------------------------------------------ E1: A2 and A3

    /** A2 — uat stores 2; dev has 3 and 5 released and 4 discarded → ONE step carrying 3 then 5. */
    @Test
    @Order(30)
    fun `A2 - a ticked object whose target stores 2, with 3 and 5 released and 4 discarded, is ONE step carrying 3 then 5`() {
        val n = names("a2")
        fixtures.pipeline(portDev, devJdbc, n.child, fixtures.calculator("2026-01-01"))
        fixtures.pipelineNext(portDev, devJdbc, n.child, fixtures.calculator("2026-01-02"))
        press(pipelines = listOf(n.child)).sent shouldBe listOf(Sent("pipeline", listOf(n.child to 1, n.child to 2)))
        (3..5).forEach { fixtures.pipelineNext(portDev, devJdbc, n.child, fixtures.calculator("2026-01-0$it")) }
        chain.discardOn(portDev, devJdbc, n.child, 4)

        val press = press(pipelines = listOf(n.child))

        assertSoftly {
            withClue("ONE recorded step: 3 then 5") { press.sent shouldBe listOf(Sent("pipeline", listOf(n.child to 3, n.child to 5))) }
            withClue("uat's version rows") { versions(uatJdbc, n.child) shouldBe listOf(1, 2, 3, 5) }
            withClue("each landed hash is dev's") {
                listOf(3, 5).forEach {
                    chain.hashOf(uatJdbc, Family.PIPELINE, n.child, it) shouldBe
                        chain.hashOf(devJdbc, Family.PIPELINE, n.child, it)
                }
            }
        }
    }

    /** A3 — a dependency used at 4, uat stores 2, dev has 3, 4 and 5: 3 and 4 travel in its step, 5 does not; it stays listed. */
    @Test
    @Order(31)
    fun `A3 - a dependency used at 4 whose target stores 2 travels 3 and 4 in its step, not 5, and stays listed`() {
        val n = names("a3")
        fixtures.pipeline(portDev, devJdbc, n.child, fixtures.calculator("2026-02-01"))
        fixtures.pipelineNext(portDev, devJdbc, n.child, fixtures.calculator("2026-02-02"))
        fixtures.pipeline(portDev, devJdbc, n.parent, listOf(fixtures.runs(n.child, 2)))
        press(pipelines = listOf(n.parent))
        withClue("the start: uat stores the dependency up to 2") { chain.landedVersion(uatJdbc, Family.PIPELINE, n.child) shouldBe 2 }
        (3..5).forEach { fixtures.pipelineNext(portDev, devJdbc, n.child, fixtures.calculator("2026-02-0$it")) }
        fixtures.pipelineNext(portDev, devJdbc, n.parent, listOf(fixtures.runs(n.child, 4)))

        val press = press(pipelines = listOf(n.parent))

        assertSoftly {
            withClue("the dependency's step ends at the used number, then the root's") {
                press.sent shouldBe listOf(Sent("pipeline", listOf(n.child to 3, n.child to 4)), Sent("pipeline", listOf(n.parent to 2)))
            }
            withClue("5 did not travel") { versions(uatJdbc, n.child) shouldBe listOf(1, 2, 3, 4) }
            withClue("the dependency stays listed, 5 over 4") {
                dev()
                    .plan()
                    .pipelines
                    .filter { it.name == n.child }
                    .map { it.localVersion to it.targetVersion } shouldBe listOf(5 to 4)
            }
        }
    }

    // ------------------------------------------------------------------ E1: A4, five families, twice each

    @Test
    @Order(40)
    fun `A4 - templates - several releases land on an empty target and on one serving an older release, nobody switches`() {
        assertA4(Kit.TEMPLATE)
    }

    @Test
    @Order(41)
    fun `A4 - parameter sets - several releases land on an empty target and on one serving an older release, nobody switches`() {
        assertA4(Kit.SET)
    }

    @Test
    @Order(42)
    fun `A4 - pipelines - several releases land on an empty target and on one serving an older release, nobody switches`() {
        assertA4(Kit.PIPELINE)
    }

    @Test
    @Order(43)
    fun `A4 - visualizations - several releases land on an empty target and on one serving an older release, nobody switches`() {
        assertA4(Kit.VISUALIZATION)
    }

    @Test
    @Order(44)
    fun `A4 - dashboards - several releases land on an empty target and on one serving an older release, nobody switches`() {
        assertA4(Kit.DASHBOARD)
    }

    /**
     * A4 for one family: (1) a new object with releases 1 and 2 → `stored_releases` reports 2, the pointer serves 2 (the
     * first import of an object with no pointer, O13); (2) an object uat serves at 1 gets 2 and 3 → `stored_releases`
     * reports 3, the pointer still serves 1. Each time the row is gone from dev's listing (a second plan has nothing).
     */
    private fun assertA4(kit: Kit) {
        val fresh = "test/w523/a4/${kit.slug}_fresh${kit.suffix}"
        kit.create(fresh)
        kit.next(fresh, 2)
        val first = press(kit.tick(fresh))
        val older = "test/w523/a4/${kit.slug}_older${kit.suffix}"
        kit.create(older)
        press(kit.tick(older))
        withClue("the start: uat serves the older object at 1") { chain.currentVersion(uatJdbc, kit.family, older) shouldBe 1 }
        kit.next(older, 2)
        kit.next(older, 3)
        val second = press(kit.tick(older))

        val inventory = fixtures.inventory(portUat, UAT_KEY)
        val listing = dev().plan()
        assertSoftly {
            listOf(first, second).forEach { withClue("the run: ${it.tree}") { it.tree["state"] shouldBe "completed" } }
            withClue("the object's step carried every release above T") {
                first.sent.single { it.family == kit.wire }.entries shouldBe listOf(fresh to 1, fresh to 2)
                second.sent.single { it.family == kit.wire }.entries shouldBe listOf(older to 2, older to 3)
            }
            listOf(Triple(fresh, 2, 2), Triple(older, 3, 1)).forEach { (name, newest, serving) ->
                val row = fixtures.storedRow(inventory, kit.arm, name)
                withClue("$name's stored_releases row: $row") {
                    row.shouldNotBeNull()
                    row.path("newest_version").asInt() shouldBe newest
                    row.path("pointer").asText() shouldBe "release"
                    row.path("current_version").asInt() shouldBe serving
                    row.path("newest_hash").asText() shouldBe chain.hashOf(devJdbc, kit.family, name, newest)
                }
                withClue(
                    "$name's pointer on uat (O13: nobody switched)",
                ) { chain.currentVersion(uatJdbc, kit.family, name) shouldBe serving }
                withClue("$name's row is gone from dev's listing") { kit.listed(listing).filter { it == name }.shouldBeEmpty() }
            }
        }
    }

    // ------------------------------------------------------------------ E1: A5

    /**
     * A5's first two sentences through the real sender: a new object with three releases ends serving the third; an
     * object that serves a release has a byte-equal pointer row before and after a press that lands 4.
     */
    @Test
    @Order(50)
    fun `A5 - a new object with three releases serves the third, and a served object's pointer row is byte-equal when 4 lands`() {
        val n = names("a5")
        fixtures.pipeline(portDev, devJdbc, n.child, fixtures.calculator("2026-03-01"))
        (2..3).forEach { fixtures.pipelineNext(portDev, devJdbc, n.child, fixtures.calculator("2026-03-0$it")) }
        val first = press(pipelines = listOf(n.child))
        withClue("the new object serves the third") { chain.currentVersion(uatJdbc, Family.PIPELINE, n.child) shouldBe 3 }
        withClue("created") { createdFlags(first.tree) shouldBe listOf(true) }
        val before = registryRow(uatJdbc, n.child)
        fixtures.pipelineNext(portDev, devJdbc, n.child, fixtures.calculator("2026-03-04"))

        val second = press(pipelines = listOf(n.child))

        assertSoftly {
            withClue("4 landed") { outcomes(second.tree) shouldBe listOf(Triple(n.child, 4, "added")) }
            withClue("the pointer row is byte-equal before and after") { registryRow(uatJdbc, n.child) shouldBe before }
            withClue("the answer: still serves 3") { servingVersions(second.tree) shouldBe listOf(3) }
        }
    }

    /**
     * A5 — §6's schedule with two real presses: press 1 creates X (serving 2); a PERSON switches X on uat to 1 through the
     * real route; press 2's step for X lands 3 → X still serves the person's choice, and exactly one answer says created.
     */
    @Test
    @Order(51)
    fun `A5 - section 6's schedule - press 1 creates X, a person switches X on uat, press 2 lands and X still serves the choice`() {
        val n = names("a5s6")
        val id = fixtures.pipeline(portDev, devJdbc, n.child, fixtures.calculator("2026-04-01"))
        fixtures.pipelineNext(portDev, devJdbc, n.child, fixtures.calculator("2026-04-02"))
        val first = press(pipelines = listOf(n.child))
        withClue("press 1 created X serving 2") { chain.currentVersion(uatJdbc, Family.PIPELINE, n.child) shouldBe 2 }
        val switched = fixtures.post(portUat, "/api/v1/pipelines/$id/current", """{"version": 1}""")
        withClue("the person's switch on uat: ${switched.asString().take(EXCERPT)}") { switched.statusCode shouldBe HTTP_OK }
        fixtures.pipelineNext(portDev, devJdbc, n.child, fixtures.calculator("2026-04-03"))

        val second = press(pipelines = listOf(n.child))

        assertSoftly {
            withClue("press 2's step for X landed 3") { outcomes(second.tree) shouldBe listOf(Triple(n.child, 3, "added")) }
            withClue("X still serves the person's choice") { chain.currentVersion(uatJdbc, Family.PIPELINE, n.child) shouldBe 1 }
            withClue("exactly one of the two answers says created") {
                (createdFlags(first.tree) + createdFlags(second.tree)) shouldBe listOf(true, false)
            }
        }
    }

    // ------------------------------------------------------------------ E1: A18

    /**
     * A18 — two presses, two ids. Both press the same new tree (a template and a pipeline that pins it) while the test's
     * own connection holds uat's writer-guard row: press 1's first step is seen WAITING on it, then press 2 reads the
     * inventory (nothing of the tree is stored yet) and its first step waits too. The hold is released: each object is
     * `added` by one press and `unchanged` for the other. Every recorded step carries its own press's id, uat's audit
     * rows carry the same ids (two each), and each all-`unchanged` step has its audit row with the answers.
     */
    @Test
    @Order(60)
    fun `A18 - two presses, two ids in every recorded step and audit row - an all-unchanged step still has its audit row`() {
        val n = names("a18")
        fixtures.template(portDev, n.leaf)
        fixtures.pipeline(portDev, devJdbc, n.parent, listOf(fixtures.reader(DATASOURCE, n.leaf, 1)))
        val mark = relay.mark()
        val auditBefore = auditRows().size

        val trees =
            withGuardHeldOnUat { waitFor ->
                val one = CompletableFuture.supplyAsync { dev().promote(pipelines = listOf(n.parent)) }
                waitFor(1, listOf(one))
                val two = CompletableFuture.supplyAsync { dev().promote(pipelines = listOf(n.parent)) }
                waitFor(2, listOf(one, two))
                listOf(one, two)
            }.map { it.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS) }

        val ids = trees.map { it["run_id"] as String }
        val pushes = relay.pushes(mark)
        val audit = auditRows().drop(auditBefore)
        assertSoftly {
            withClue("two presses, two ids") { ids.toSet().size shouldBe 2 }
            ids.forEachIndexed { i, id ->
                withClue("press ${i + 1}: every recorded step carries its id") {
                    pushes.count { runIdOf(it) == id } shouldBe 2
                    (trees[i]["applied"] as List<*>).size shouldBe 2
                }
                withClue("press ${i + 1}: its two audit rows carry its id") { audit.count { it.path("run_id").asText() == id } shouldBe 2 }
            }
            withClue("every recorded step carries one of the two ids") { pushes.map(::runIdOf).toSet() shouldBe ids.toSet() }
            listOf(n.leaf, n.parent).forEach { name ->
                withClue("$name is added by one press and unchanged for the other") {
                    trees.flatMap { outcomes(it) }.filter { it.first == name }.map { it.third } shouldContainExactlyInAnyOrder
                        listOf("added", "unchanged")
                }
            }
            val unchanged =
                audit.filter { row ->
                    row.path("objects").flatMap { it.path("outcomes") }.all {
                        it.path("outcome").asText() ==
                            "unchanged"
                    }
                }
            withClue("each all-unchanged step has its audit row, with the answers: $audit") {
                unchanged.size shouldBe 2
                unchanged.forEach {
                    it
                        .path("objects")
                        .single()
                        .path("outcomes")
                        .single()
                        .path("version")
                        .asInt() shouldBe 1
                }
            }
        }
    }

    // ------------------------------------------------------------------ the press and the record

    /** One recorded step: its family and its entries (name, number), in the body's order. */
    data class Sent(
        val family: String,
        val entries: List<Pair<String, Int>>,
    )

    /** One press as the relay saw it: the result tree, the recorded steps and the push exchanges. */
    class Press(
        val tree: Map<String, Any?>,
        val sent: List<Sent>,
        val pushes: List<PromotionRecordingRelay.Exchange>,
        val inventoryReads: Int,
    )

    /** A press by the administrator through dev's real press; the relay's record of it. A refusal fails, naming its code. */
    private fun press(
        templates: List<String> = emptyList(),
        sets: List<String> = emptyList(),
        pipelines: List<String> = emptyList(),
        visualizations: List<String> = emptyList(),
        dashboards: List<String> = emptyList(),
    ): Press {
        val mark = relay.mark()
        val tree =
            try {
                dev().promote(templates, pipelines, sets, visualizations, dashboards)
            } catch (e: Refused) {
                throw AssertionError("the press was refused: ${e.message}", e)
            }
        val pushes = relay.pushes(mark)
        return Press(tree, pushes.map(::sentOf), pushes, relay.inventoryReads(mark))
    }

    private fun press(selection: Selection): Press =
        press(selection.templates, selection.sets, selection.pipelines, selection.visualizations, selection.dashboards)

    /** What one press ticks, per family. */
    data class Selection(
        val templates: List<String> = emptyList(),
        val sets: List<String> = emptyList(),
        val pipelines: List<String> = emptyList(),
        val visualizations: List<String> = emptyList(),
        val dashboards: List<String> = emptyList(),
    )

    private fun sentOf(push: PromotionRecordingRelay.Exchange): Sent {
        val body = mapper.readTree(push.body)
        val (arm, entries) = ARMS.map { it to body.path(it).toList() }.single { it.second.isNotEmpty() }
        return Sent(ARM_FAMILY.getValue(arm), entries.map { nameOf(it) to it.path("version").asInt() })
    }

    private fun entries(push: PromotionRecordingRelay.Exchange): List<JsonNode> {
        val body = mapper.readTree(push.body)
        return ARMS.flatMap { body.path(it).toList() }
    }

    /** An entry's name: a template's `id` IS its name (§A); every other family's entry carries `name`. */
    private fun nameOf(entry: JsonNode): String = entry.path("name").asText().ifEmpty { entry.path("id").asText() }

    private fun runIdOf(push: PromotionRecordingRelay.Exchange): String = mapper.readTree(push.body).path("run_id").asText()

    // ------------------------------------------------------------------ reads of a result tree

    private fun appliedObjects(tree: Map<String, Any?>): List<Map<*, *>> =
        (tree["applied"] as List<*>).flatMap { step -> ((step as Map<*, *>)["objects"] as List<*>).map { it as Map<*, *> } }

    /** Every (name, number, outcome) the run's applied steps answered, in order. */
    private fun outcomes(tree: Map<String, Any?>): List<Triple<String, Int, String>> =
        appliedObjects(tree).flatMap { obj ->
            (obj["outcomes"] as List<*>).map { it as Map<*, *> }.map {
                Triple(
                    obj["name"] as String,
                    it["version"] as Int,
                    it["outcome"] as String,
                )
            }
        }

    private fun createdFlags(tree: Map<String, Any?>): List<Boolean> = appliedObjects(tree).map { it["object_created"] as Boolean }

    private fun servingVersions(tree: Map<String, Any?>): List<Int?> = appliedObjects(tree).map { it["serving_version"] as Int? }

    // ------------------------------------------------------------------ reads of a database

    private fun versions(
        jdbc: Jdbc,
        name: String,
    ): List<Int> =
        jdbc
            .scalar(
                "SELECT coalesce(string_agg(v.version::text, ',' ORDER BY v.version), '') FROM pipeline_versions v " +
                    "JOIN pipelines p ON p.id = v.pipeline_id WHERE p.name = '$name'",
            ).split(',')
            .filter { it.isNotEmpty() }
            .map { it.toInt() }

    /** The pipeline's registry row, whole, as text: compared byte for byte around a press that must not switch it. */
    private fun registryRow(
        jdbc: Jdbc,
        name: String,
    ): String = jdbc.scalar("SELECT p::text FROM pipelines p WHERE p.name = '$name'")

    /** uat's accepted audit rows' details, oldest first. */
    private fun auditRows(): List<JsonNode> =
        uatJdbc
            .scalar(
                "SELECT coalesce(json_agg(details_json ORDER BY id)::text, '[]') FROM audit_log WHERE event = 'auth.promotion.accepted'",
            ).let { mapper.readTree(it).toList() }

    /**
     * REPOSITORY FIXTURE — no route writes a released template on a receiver (authoring off): dev's rows of the
     * template [name] are copied to uat, every column as stored, the object row under a UUID of uat's own.
     */
    private fun seedTemplateOnUat(name: String) {
        val uatId = UUID.randomUUID().toString()
        val objectRow = mapper.readTree(devJdbc.scalar("SELECT row_to_json(t)::text FROM templates t WHERE t.name = '$name'")) as ObjectNode
        val devId = objectRow.path("id").asText()
        insertJson(uatJdbc, "templates", objectRow.put("id", uatId))
        val versions = mapper.readTree(devJdbc.scalar("SELECT json_agg(v)::text FROM template_versions v WHERE v.template_id = '$devId'"))
        versions.forEach { insertJson(uatJdbc, "template_versions", (it as ObjectNode).put("template_id", uatId)) }
    }

    private fun insertJson(
        jdbc: Jdbc,
        table: String,
        row: ObjectNode,
    ) {
        val columns = row.fieldNames().asSequence().joinToString(", ")
        val json = row.toString().replace("'", "''")
        jdbc.execute("INSERT INTO $table ($columns) SELECT $columns FROM json_populate_record(NULL::$table, '$json'::json)")
    }

    // ------------------------------------------------------------------ the guard hold on uat

    /**
     * Holds uat's workspace row the writer guard takes (`SELECT … FOR NO KEY UPDATE` on the test's OWN connection, the
     * hold of `PromotionTwoDeploymentE2eTest` Order 46), runs [body] with a bounded wait for N waiting backends, and
     * releases the hold in a `finally`. The waiters are counted as `PromotionStepReceiveIntegrationTest.withGuardHeld`
     * counts them (directly or behind another waiter), from a fresh connection, at most 30 s.
     */
    private fun <T> withGuardHeldOnUat(body: (waitFor: (Int, List<CompletableFuture<*>>) -> Unit) -> T): T {
        val holder: Connection = DriverManager.getConnection(dbUat.jdbcUrl, dbUat.username, dbUat.password)
        try {
            holder.autoCommit = false
            holder.prepareStatement("SELECT id FROM workspaces WHERE id = ?::uuid FOR NO KEY UPDATE").use { ps ->
                ps.setString(1, WORKSPACE_ID.toString())
                ps.execute()
            }
            val pid =
                holder.createStatement().use { s ->
                    s.executeQuery("SELECT pg_backend_pid()").use {
                        it.next()
                        it.getInt(1)
                    }
                }
            return body { count, sends ->
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HOLD_BOUND_SECONDS)
                while (waiters(pid) < count) {
                    check(
                        sends.none { it.isDone },
                    ) { "a press answered without waiting on the held row: ${sends.filter { it.isDone }.map { it.join() }}" }
                    check(System.nanoTime() < deadline) { "fewer than $count backends ever waited on the held row" }
                    Thread.sleep(PROBE_INTERVAL_MS)
                }
            }
        } finally {
            holder.rollback()
            holder.close()
        }
    }

    private fun waiters(pid: Int): Int =
        uatJdbc
            .scalar(
                "WITH RECURSIVE waiting(pid) AS (SELECT a.pid FROM pg_stat_activity a WHERE $pid = ANY(pg_blocking_pids(a.pid)) " +
                    "UNION SELECT a.pid FROM pg_stat_activity a JOIN waiting w ON w.pid = ANY(pg_blocking_pids(a.pid))) " +
                    "SELECT count(*)::text FROM waiting",
            ).toInt()

    // ------------------------------------------------------------------ names and kits

    /** One case's names, all under `test/w523/<case>/`. */
    class Names(
        case: String,
    ) {
        private val root = "test/w523/$case"
        val lib = "$root/lib.sql"
        val leaf = "$root/leaf.sql"
        val child = "$root/child"
        val parent = "$root/parent"
        val set = "$root/filters"
        val chartA = "$root/chart_a"
        val chartB = "$root/chart_b"
        val dash = "$root/dash"
    }

    private fun names(case: String) = Names(case)

    /** A4's five families: how one object is created, released again and ticked, and where it is listed. */
    private enum class Kit(
        val family: Family,
        val wire: String,
        val arm: String,
        val slug: String,
        /** A template's name is a file path (`.sql`); the other families' are not. */
        val suffix: String = "",
    ) {
        TEMPLATE(Family.TEMPLATE, "template", "templates", "template", ".sql") {
            override fun create(name: String) = fixtures.template(portDev, name)

            override fun next(
                name: String,
                version: Int,
            ) = fixtures.templateNext(portDev, name, "SELECT $version AS n")

            override fun tick(name: String) = Selection(templates = listOf(name))

            override fun listed(plan: PromotionChainFixtures.Plan) = plan.templates.map { it.name }
        },
        SET(Family.PARAMETER_SET, "parameter_set", "parameter_sets", "set") {
            override fun create(name: String) {
                fixtures.set(portDev, devJdbc, name)
            }

            override fun next(
                name: String,
                version: Int,
            ) = fixtures.setNext(portDev, devJdbc, name, "REGION_$version")

            override fun tick(name: String) = Selection(sets = listOf(name))

            override fun listed(plan: PromotionChainFixtures.Plan) = plan.parameterSets.map { it.name }
        },
        PIPELINE(Family.PIPELINE, "pipeline", "pipelines", "pipeline") {
            override fun create(name: String) {
                fixtures.pipeline(portDev, devJdbc, name, fixtures.calculator("2026-05-01"))
            }

            override fun next(
                name: String,
                version: Int,
            ) = fixtures.pipelineNext(portDev, devJdbc, name, fixtures.calculator("2026-05-0$version"))

            override fun tick(name: String) = Selection(pipelines = listOf(name))

            override fun listed(plan: PromotionChainFixtures.Plan) = plan.pipelines.map { it.name }
        },
        VISUALIZATION(Family.VISUALIZATION, "visualization", "visualizations", "chart") {
            override fun create(name: String) {
                fixtures.visualization(portDev, devJdbc, name)
            }

            override fun next(
                name: String,
                version: Int,
            ) = fixtures.visualizationNext(portDev, devJdbc, name, "Revenue $version")

            override fun tick(name: String) = Selection(visualizations = listOf(name))

            override fun listed(plan: PromotionChainFixtures.Plan) = plan.visualizations.map { it.name }
        },
        DASHBOARD(Family.DASHBOARD, "dashboard", "dashboards", "dash") {
            override fun create(name: String) {
                // A dashboard's source answers the chart's inputs: a reader (a calculator's output supplies no column).
                fixtures.template(portDev, "$name/read.sql")
                fixtures.pipeline(portDev, devJdbc, "$name/source", listOf(fixtures.reader(DATASOURCE, "$name/read.sql", 1)))
                fixtures.visualization(portDev, devJdbc, "$name/chart")
                fixtures.dashboard(portDev, name, "$name/source", 1, listOf("$name/chart"))
            }

            override fun next(
                name: String,
                version: Int,
            ) = fixtures.dashboardNext(portDev, devJdbc, name, "$name/source", 1, listOf("$name/chart"), REFRESH_SECONDS + version)

            override fun tick(name: String) = Selection(dashboards = listOf(name))

            override fun listed(plan: PromotionChainFixtures.Plan) = plan.dashboards.map { it.name }
        }, ;

        abstract fun create(name: String)

        abstract fun next(
            name: String,
            version: Int,
        )

        abstract fun tick(name: String): Selection

        abstract fun listed(plan: PromotionChainFixtures.Plan): List<String>
    }

    private fun dev() = Sender(checkNotNull(dev))

    companion object {
        private const val DATASOURCE = "promo_w523_ds"
        private const val HTTP_OK = 200
        private const val EXCERPT = 600
        private const val REDIS_PORT = 6379
        private const val REFRESH_SECONDS = 300
        private const val HOLD_BOUND_SECONDS = 30L
        private const val PROBE_INTERVAL_MS = 25L

        /** The receiver's writer-guard wait: the `lock_wait_seconds` a held step's busy refusal reports (A11 (3)). */
        private const val UAT_LOCK_WAIT_SECONDS = 10

        private val ARMS = listOf("templates", "parameter_sets", "pipelines", "visualizations", "dashboards")
        private val ARM_FAMILY =
            mapOf(
                "templates" to "template",
                "parameter_sets" to "parameter_set",
                "pipelines" to "pipeline",
                "visualizations" to "visualization",
                "dashboards" to "dashboard",
            )

        private val mapper = ObjectMapper()

        /** The JWT and encryption secret both servers share, and uat's server key: random per run, never written. */
        private val SECRET: String = E2eSession.newSecret()
        private val UAT_KEY: String = E2eSession.newSecret()

        private val fixtures = PromotionTreeWalkFixtures(SECRET)
        private val chain get() = fixtures.chain

        private val dbUat = SharedE2e.scratchDatabase("promo523_tree_uat")
        private val dbDev = SharedE2e.scratchDatabase("promo523_tree_dev")
        private val redisUat: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(REDIS_PORT)
        private val redisDev: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(REDIS_PORT)

        private var uat: ConfigurableApplicationContext? = null
        private var dev: ConfigurableApplicationContext? = null
        private var portUat = 0
        private var portDev = 0

        private lateinit var relay: PromotionRecordingRelay
        private lateinit var uatJdbc: Jdbc
        private lateinit var devJdbc: Jdbc

        /** uat first: the relay needs its port, and dev's target is the relay. */
        @BeforeAll
        @JvmStatic
        fun bootTheTwoServers() {
            redisUat.start()
            redisDev.start()
            val receiver =
                fixtures.boot(
                    dbUat,
                    redisUat.host,
                    redisUat.getMappedPort(REDIS_PORT),
                    name = "uat",
                    authoring = false,
                    extra =
                        listOf(
                            "--datapipelines.deployment.promotion.server-key=$UAT_KEY",
                            "--datapipelines.release.dependencies.lock-wait-seconds=$UAT_LOCK_WAIT_SECONDS",
                        ),
                )
            uat = receiver
            portUat = portOf(receiver)
            relay = PromotionRecordingRelay("http://localhost:$portUat")
            val sender =
                fixtures.boot(
                    dbDev,
                    redisDev.host,
                    redisDev.getMappedPort(REDIS_PORT),
                    name = "dev",
                    authoring = true,
                    extra =
                        listOf(
                            "--datapipelines.deployment.promotion.target.base-url=${relay.url}",
                            "--datapipelines.deployment.promotion.target.server-key=$UAT_KEY",
                        ),
                )
            dev = sender
            portDev = portOf(sender)
            uatJdbc = Jdbc(dbUat.jdbcUrl, dbUat.username, dbUat.password)
            devJdbc = Jdbc(dbDev.jdbcUrl, dbDev.username, dbDev.password)
            listOf(uatJdbc, devJdbc).forEach(Jdbc::seedAdmin)
            listOf(portDev, portUat).forEach { chain.registerDatasourceOn(it, DATASOURCE) }
        }

        @AfterAll
        @JvmStatic
        fun closeTheTwoServers() {
            dev?.close()
            uat?.close()
            if (::relay.isInitialized) relay.close()
            redisDev.stop()
            redisUat.stop()
        }
    }
}
