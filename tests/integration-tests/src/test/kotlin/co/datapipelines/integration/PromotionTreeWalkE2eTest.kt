package co.datapipelines.integration

import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.integration.PromotionChainFixtures.Companion.WORKSPACE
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
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.restassured.RestAssured.given
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.assertAll
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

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
 * - **E2** — A7, every sentence of its cell (the ties, the groups, `0`, the late refusals, the name inside a group, the
 *   template that imports its own release, a run stopped after each step in turn, a group sent in reverse); A8.
 * - **E3** — A10, A11's three schedules, A13 case 5, A14, A22.
 * - **E4** — A23: 51 and 501 releases in one step each; a step over the target's body cap, then a larger cap (two more
 *   receivers over uat's database and a sender of their own, booted and closed inside the case).
 * - **E5** — A26 through the real sender: one id and two names; the pin (the established name, the hand-made step, a
 *   history renamed back, the option the message names); not yet named; a former name; the hidden pipeline; identity
 *   under the guard (a fixture made on uat while the relay holds the first step's answer, then the sender's own bytes).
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

    // ------------------------------------------------------------------ E1: #1234, a dashboard's end-user lookup

    /**
     * #1234 — the lookup's templates go first, the library before the root that imports it, and the dashboard's entry pins
     * the root alone: the library is the root's pin, and the datasource is in no entry of any step. What landed answers a
     * search there. A target that stores them already is sent none; one without the datasource is sent nothing.
     */
    @Test
    @Order(11)
    fun `1234 - a ticked dashboard's lookup templates land before it, it pins the root alone and the search answers on uat`() {
        val n = Reading("sends")

        val press = press(dashboards = listOf(seedReading(n).dash))

        assertSoftly {
            withClue("the result: ${press.tree}") { press.tree["state"] shouldBe "completed" }
            press.sent shouldBe listOf(Sent("template", listOf(n.lib to 1)), Sent("template", listOf(n.root to 1))) + n.withoutTemplates
            val entries = press.pushes.flatMap { entries(it) }.associateBy { nameOf(it) }
            val pipeId = devJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '${n.pipeline}'")
            val chartId = devJdbc.scalar("SELECT id::text FROM visualizations WHERE name = '${n.chart}'")
            withClue("the pins of the dashboard, and of the root") {
                pinsOf(entries.getValue(n.dash)) shouldBe
                    setOf("template" to n.root, "pipeline" to pipeId, "visualization" to chartId)
                pinsOf(entries.getValue(n.root)) shouldBe setOf("template" to n.lib)
            }
            withClue("the datasource is the dashboard body's own name for it and nothing else") {
                press.pushes.filter { sentOf(it).family == "template" && DATASOURCE in it.body }.size shouldBe 0
                Regex(DATASOURCE).findAll(press.pushes.last().body).count() shouldBe 1
            }
            listOf(Family.TEMPLATE to n.lib, Family.TEMPLATE to n.root, Family.DASHBOARD to n.dash).forEach { (family, name) ->
                withClue("$family $name: uat's hash at 1 is dev's") {
                    chain.hashOf(uatJdbc, family, name, 1) shouldBe chain.hashOf(devJdbc, family, name, 1)
                }
            }
        }
        val id = uatJdbc.scalar("SELECT id::text FROM dashboards WHERE name = '${n.dash}'")
        val found = fixtures.post(portUat, "/api/v1/dashboards/$id/end-users/search", """{"search":"ann"}""")
        withClue(found.asString()) {
            found.statusCode shouldBe HTTP_OK
            found.jsonPath().getList<String>("data.end_users.value").orEmpty() +
                found.jsonPath().getList<String>("end_users.value").orEmpty() shouldBe
                listOf("42")
        }
    }

    @Test
    @Order(12)
    fun `1234 - a target that already stores the lookup's templates is sent none, and they are left as they are`() {
        val n = Reading("holds")
        seedReading(n)
        listOf(n.lib, n.root, n.rows).forEach(::seedTemplateOnUat)
        val templates = uatTables().filterKeys { it.startsWith("template") }

        val press = press(dashboards = listOf(n.dash))

        withClue("the result: ${press.tree}") { press.tree["state"] shouldBe "completed" }
        press.sent shouldBe n.withoutTemplates.drop(1)
        uatTables().filterKeys { it.startsWith("template") } shouldBe templates
    }

    @Test
    @Order(13)
    fun `1234 - a target without the lookup's datasource is sent nothing, and the press names the datasource`() {
        chain.registerDatasourceOn(portDev, DEV_ONLY_DATASOURCE)
        val n = Reading("lacks")
        seedReading(n, DEV_ONLY_DATASOURCE)
        val before = uatTables()

        val refused = refusedBefore(dashboards = listOf(n.dash))

        assertSoftly {
            withClue(refused.message) { offenders(refused).map { it["code"] } shouldBe listOf("pipeline.promotion.missing_datasources") }
            offenderDetails(refused)["name"] shouldBe DEV_ONLY_DATASOURCE
            refused.pushes.size shouldBe 0
            uatTables() shouldBe before
        }
    }

    /** One #1234 case's objects: a lookup of a library and its root, and the dashboard that reads the person. */
    class Reading(
        case: String,
    ) {
        private val base = "test/w1234/$case"
        val lib = "$base/match.sql"
        val root = "$base/people.sql"
        val rows = "$base/rows.sql"
        val pipeline = "$base/reads"
        val chart = "$base/chart"
        val dash = "$base/dash"

        /** The steps beside the lookup's own templates. */
        val withoutTemplates =
            listOf(
                Sent("template", listOf(rows to 1)),
                Sent("pipeline", listOf(pipeline to 1)),
                Sent("visualization", listOf(chart to 1)),
                Sent("dashboard", listOf(dash to 1)),
            )
    }

    private fun pinsOf(entry: JsonNode): Set<Pair<String, String>> =
        entry.path("pins").map { it.path("family").asText() to it.path("identity").path(0).asText() }.toSet()

    /** [n] released on dev, its lookup over [datasource]. */
    private fun seedReading(
        n: Reading,
        datasource: String = DATASOURCE,
    ): Reading {
        fixtures.template(portDev, n.lib, "<#macro search>:search</#macro>", isLibrary = true)
        val people =
            "SELECT '42' AS \"value\", 'Anna' AS \"display_value\" FROM (SELECT 1 AS n) " +
                "WHERE <@lib.search/> IS NOT NULL ORDER BY 1"
        fixtures.template(portDev, n.root, people, imports = listOf(n.lib))
        val reads =
            mapOf(
                "schema_version" to 1,
                "name" to n.pipeline,
                "display_name" to "Reads the person",
                "description" to "#1234",
                "parameters" to mapOf("end_user_id" to mapOf("type" to "STRING", "required" to true)),
                "nodes" to listOf(fixtures.reader(DATASOURCE, n.rows, 1)),
            )
        fixtures.template(portDev, n.rows, "SELECT CAST(:end_user_id AS VARCHAR) AS who")
        saved("/api/v1/pipelines", mapper.writeValueAsString(reads))
        fixtures.visualization(portDev, devJdbc, n.chart)
        saved(
            "/api/v1/dashboards",
            """
            {"name": "${n.dash}", "display_name": "Reads the person", "description": "#1234",
             "sources": [{"name": "src0", "pipeline": {"name": "${n.pipeline}", "version": 1}, "parameters": {}}],
             "visualizations": [{"name": "chart_0", "type": "visualization", "visualization": {"name": "${n.chart}", "version": 1},
                                 "inputs": {"revenue": {"source": "src0"}}}],
             "end_user_lookup": {"template": {"id": "${n.root}", "version": 1}, "datasource": "$datasource"},
             "layout": {"grid": [{"name": "chart_0", "x": 0, "y": 0, "w": 6, "h": 4}], "columns": 12}}
            """.trimIndent(),
        )
        return n
    }

    /** A document created on dev at [path] and released through its route. */
    private fun saved(
        path: String,
        document: String,
    ) {
        val created = fixtures.post(portDev, path, document)
        withClue(created.asString()) { created.statusCode shouldBe 201 }
        val data = created.jsonPath()
        val released = fixtures.post(portDev, "$path/${data.getString("data.id")}/release", "", data.getString("data.body_hash"))
        withClue(released.asString().take(EXCERPT)) { released.statusCode shouldBe HTTP_OK }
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
        withClue("the template pins as identity: $pins") {
            pins.filter { it.path("family").asText() == "template" }.map { it.path("identity").path(0).asText() } shouldBe
                listOf(n.lib, n.leaf)
        }
        val parentEntry = press.pushes.flatMap { entries(it) }.single { nameOf(it) == n.parent }
        val childPin = parentEntry.path("pins").single { it.path("family").asText() == "pipeline" }
        withClue("the parent's pipeline pin carries the child's pipeline id: $childPin") {
            childPin.path("identity").path(0).asText() shouldBe childId
        }
        val devPipelineIds =
            devJdbc
                .scalar("SELECT COALESCE(string_agg(id::text, ','), '') FROM pipelines")
                .split(',')
                .filter { it.isNotBlank() }
                .toSet()
        pins.filter { it.path("family").asText() == "pipeline" }.forEach { pin ->
            withClue("every pipeline pin carries dev's id of a pipeline: $pin") {
                (pin.path("identity").path(0).asText() in devPipelineIds) shouldBe true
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
                pin.path("identity").path(0).asText() shouldBe n.leaf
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
        // The start, uat storing 1 and 2, made by two presses of ONE release each: no setup step carries two releases, so
        // a plant of the step's releases (stage F, row 2111) reaches this case's own assertion and not its setup.
        fixtures.pipeline(portDev, devJdbc, n.child, fixtures.calculator("2026-01-01"))
        press(pipelines = listOf(n.child)).sent shouldBe listOf(Sent("pipeline", listOf(n.child to 1)))
        fixtures.pipelineNext(portDev, devJdbc, n.child, fixtures.calculator("2026-01-02"))
        press(pipelines = listOf(n.child)).sent shouldBe listOf(Sent("pipeline", listOf(n.child to 2)))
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
                    row.path("version").asInt() shouldBe newest
                    row.path("pointer_state").asText() shouldBe "released"
                    row.path("current_version").asInt() shouldBe serving
                    row.path("body_hash").asText() shouldBe chain.hashOf(devJdbc, kit.family, name, newest)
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
            withClue("uat still serves 3") { chain.currentVersion(uatJdbc, Family.PIPELINE, n.child) shouldBe 3 }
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
                withClue("press ${i + 1}: its two audit rows carry its id") {
                    audit.count { it.path("operation_id").asText() == id } shouldBe 2
                }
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
                        it.path("result").asText() ==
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

    // ------------------------------------------------------------------ E2: A7, the order and the groups

    /**
     * A7 — the fixture heavy with ties: two independent objects in each of three families whose names sort one way by
     * bytes and the other way by a locale (`k-z` before `ka`: `-` is below `a` as a byte; `java.text.Collator` for
     * `Locale.US` puts `ka` first — and `k_z` first too, so `_` would not tell the two orders apart), and a
     * pipeline `a/parent` whose release 2 runs `z/child`. Everything ticked, on an empty target: EXACTLY the written list,
     * `z/child` before `a/parent`, each object one step (the parent's two releases in ONE).
     */
    @Test
    @Order(70)
    fun `A7 - the fixture heavy with ties gives exactly the written list, z-child before a-parent, each object one step`() {
        val root = "test/w523/a7t"
        listOf("k-z", "ka").forEach {
            fixtures.template(portDev, "$root/$it.sql")
            fixtures.set(portDev, devJdbc, "$root/$it")
            fixtures.pipeline(portDev, devJdbc, "$root/$it", fixtures.calculator("2026-07-0${it.length}"))
        }
        fixtures.pipeline(portDev, devJdbc, "$root/z/child", fixtures.calculator("2026-07-09"))
        fixtures.pipeline(portDev, devJdbc, "$root/a/parent", fixtures.calculator("2026-07-08"))
        fixtures.pipelineNext(portDev, devJdbc, "$root/a/parent", listOf(fixtures.runs("$root/z/child", 1)))

        val press =
            press(
                templates = listOf("$root/ka.sql", "$root/k-z.sql"),
                sets = listOf("$root/ka", "$root/k-z"),
                pipelines = listOf("$root/ka", "$root/a/parent", "$root/k-z", "$root/z/child"),
            )

        withClue("the written list") {
            press.sent shouldBe
                listOf(
                    Sent("template", listOf("$root/k-z.sql" to 1)),
                    Sent("template", listOf("$root/ka.sql" to 1)),
                    Sent("parameter_set", listOf("$root/k-z" to 1)),
                    Sent("parameter_set", listOf("$root/ka" to 1)),
                    Sent("pipeline", listOf("$root/k-z" to 1)),
                    Sent("pipeline", listOf("$root/ka" to 1)),
                    Sent("pipeline", listOf("$root/z/child" to 1)),
                    Sent("pipeline", listOf("$root/a/parent" to 1, "$root/a/parent" to 2)),
                )
        }
    }

    /**
     * A7 — the two-pipeline group (A1 uses B1, B2 uses A1; three real releases on dev), B ticked, uat EMPTY: ONE push whose
     * `pipelines` entries are exactly B1, A1, B2; both exist on uat and each serves its highest release; the result has one
     * applied step with two `objects`.
     */
    @Test
    @Order(71)
    fun `A7 - the two-pipeline group on an empty target is ONE push of B1, A1, B2 - both created, each serving its highest`() {
        val g = group("a7g")

        val press = press(pipelines = listOf(g.b))

        assertSoftly {
            withClue("ONE push: B1, A1, B2") { press.sent shouldBe listOf(Sent("pipeline", listOf(g.b to 1, g.a to 1, g.b to 2))) }
            withClue("A serves 1, B serves 2") {
                chain.currentVersion(uatJdbc, Family.PIPELINE, g.a) shouldBe 1
                chain.currentVersion(uatJdbc, Family.PIPELINE, g.b) shouldBe 2
            }
            val applied = press.tree["applied"] as List<*>
            withClue("one applied step with two objects: $applied") {
                applied.size shouldBe 1
                appliedObjects(press.tree).map { it["name"] } shouldContainExactlyInAnyOrder listOf(g.a, g.b)
                createdFlags(press.tree) shouldBe listOf(true, true)
            }
        }
    }

    /** A7 — the same selection on a target that stores B1: TWO pushes, A with release 1, then B with release 2; none ties two ids. */
    @Test
    @Order(72)
    fun `A7 - the group with B1 already on uat is TWO pushes, A then B, none with two ids`() {
        val g = names7("a7b1")
        fixtures.pipeline(portDev, devJdbc, g.b, fixtures.calculator("2026-07-11"))
        press(pipelines = listOf(g.b)).sent shouldBe listOf(Sent("pipeline", listOf(g.b to 1)))
        fixtures.pipeline(portDev, devJdbc, g.a, listOf(fixtures.runs(g.b, 1)))
        fixtures.pipelineNext(portDev, devJdbc, g.b, listOf(fixtures.runs(g.a, 1)))

        val press = press(pipelines = listOf(g.b))

        assertSoftly {
            withClue("two pushes, A then B") {
                press.sent shouldBe listOf(Sent("pipeline", listOf(g.a to 1)), Sent("pipeline", listOf(g.b to 2)))
            }
            withClue("no push carries two ids") {
                press.pushes.forEach {
                    entries(it).map { e -> e.path("id").asText() }.toSet().size shouldBe
                        1
                }
            }
        }
    }

    /** A7 — on a target that stores A1 and B1: one push, B with release 2. */
    @Test
    @Order(73)
    fun `A7 - the group with A1 and B1 on uat is one push, B release 2`() {
        val g = names7("a7ab1")
        fixtures.pipeline(portDev, devJdbc, g.b, fixtures.calculator("2026-07-12"))
        fixtures.pipeline(portDev, devJdbc, g.a, listOf(fixtures.runs(g.b, 1)))
        press(pipelines = listOf(g.a)).sent shouldBe listOf(Sent("pipeline", listOf(g.b to 1)), Sent("pipeline", listOf(g.a to 1)))
        fixtures.pipelineNext(portDev, devJdbc, g.b, listOf(fixtures.runs(g.a, 1)))

        press(pipelines = listOf(g.b)).sent shouldBe listOf(Sent("pipeline", listOf(g.b to 2)))
    }

    /** A7 — three in a ring (X1; Y1 uses X1; Z1 uses Y1; X2 uses Z1), X ticked on an empty target: ONE push, all created. */
    @Test
    @Order(74)
    fun `A7 - three pipelines in a ring are ONE push of X1, Y1, Z1, X2 on an empty target`() {
        val root = "test/w523/a7r"
        val (x, y, z) = listOf("$root/x", "$root/y", "$root/z")
        fixtures.pipeline(portDev, devJdbc, x, fixtures.calculator("2026-07-13"))
        fixtures.pipeline(portDev, devJdbc, y, listOf(fixtures.runs(x, 1)))
        fixtures.pipeline(portDev, devJdbc, z, listOf(fixtures.runs(y, 1)))
        fixtures.pipelineNext(portDev, devJdbc, x, listOf(fixtures.runs(z, 1)))

        val press = press(pipelines = listOf(x))

        assertSoftly {
            withClue("ONE push") { press.sent shouldBe listOf(Sent("pipeline", listOf(x to 1, y to 1, z to 1, x to 2))) }
            withClue("all three created, each serving its highest") {
                createdFlags(press.tree) shouldBe listOf(true, true, true)
                listOf(x to 2, y to 1, z to 1).forEach { (name, v) -> chain.currentVersion(uatJdbc, Family.PIPELINE, name) shouldBe v }
            }
        }
    }

    /** A7 — pipeline `0` (its release 2 runs B2) ticked on the empty target: its own push AFTER the group's, not in it. */
    @Test
    @Order(75)
    fun `A7 - pipeline 0 that uses the group, ticked, is its own push after the group's and not in it`() {
        val g = group("a7z")
        val zero = "test/w523/a7z/0"
        fixtures.pipeline(portDev, devJdbc, zero, fixtures.calculator("2026-07-14"))
        fixtures.pipelineNext(portDev, devJdbc, zero, listOf(fixtures.runs(g.b, 2)))

        press(pipelines = listOf(zero)).sent shouldBe
            listOf(Sent("pipeline", listOf(g.b to 1, g.a to 1, g.b to 2)), Sent("pipeline", listOf(zero to 1, zero to 2)))
    }

    /** A7 — the same with `0` NOT ticked (B ticked): no push names `0`, and uat does not have it. */
    @Test
    @Order(76)
    fun `A7 - pipeline 0 not ticked is in no push and uat does not have it`() {
        val g = group("a7n")
        val zero = "test/w523/a7n/0"
        fixtures.pipeline(portDev, devJdbc, zero, fixtures.calculator("2026-07-15"))
        fixtures.pipelineNext(portDev, devJdbc, zero, listOf(fixtures.runs(g.b, 2)))

        val press = press(pipelines = listOf(g.b))

        assertSoftly {
            withClue("only the group's push") { press.sent shouldBe listOf(Sent("pipeline", listOf(g.b to 1, g.a to 1, g.b to 2))) }
            withClue("uat does not have 0") { uatJdbc.scalar("SELECT count(*)::text FROM pipelines WHERE name = '$zero'") shouldBe "0" }
        }
    }

    /**
     * A7 — the group's late refusal (the record's `c` fixture): B2 also reads the template `c` at 1, which uat stores up to
     * 2 with OTHER content at 1 (the sender sees T = 2 with dev's hash, so planning passes). ONE push; the receiver refuses
     * it inside the save with the pinned family's conflict; neither A nor B on uat, uat's tables byte-equal, no accepted
     * audit row; the result's ONE stopped step names both objects.
     */
    @Test
    @Order(77)
    fun `A7 - the group's late refusal - nothing of A or B on uat, the tables byte-equal, the stopped step names both`() {
        val names = names7("a7c")
        val c = "test/w523/a7c/c.sql"
        templateWithOtherContentOnUat(c)
        val g = groupOn(names, lastNodes = { listOf(fixtures.runs(names.a, 1), fixtures.reader(DATASOURCE, c, 1)) })
        val before = uatTables()

        val press = pressRefusedLate(pipelines = listOf(g.b))

        assertLateRefusal(press, g, before)
    }

    /**
     * A7 R7.4 — THE NAME INSIDE A GROUP: B released as `old` at 1 and as `new` at 2 through dev's real routes, A1 calling
     * `new` at 1, B3 calling A1; B ticked, uat EMPTY: ONE push with the four releases in an order of the version graph,
     * saved; uat knows B as `new` and serves 3, A serves 1, and a real execute of A on uat runs B's release 1.
     */
    @Test
    @Order(78)
    fun `A7 - the name inside a group - ONE push of four releases, B known as new serving 3, A's run on uat runs B's release 1`() {
        val root = "test/w523/a7nm"
        val g = renamedGroup(root)

        val press = press(pipelines = listOf("$root/new"))

        val order = press.pushes.single().let { push -> entries(push).map { it.path("identity").path(0).asText() to it.path("version").asInt() } }
        assertSoftly {
            withClue("one push, the four releases") { order shouldContainExactlyInAnyOrder listOf(g.b to 1, g.b to 2, g.a to 1, g.b to 3) }
            withClue("an order of the version graph: $order") {
                order.indexOf(g.b to 1) shouldBe 0
                (order.indexOf(g.b to 2) > order.indexOf(g.b to 1)) shouldBe true
                (order.indexOf(g.a to 1) > order.indexOf(g.b to 1)) shouldBe true
                order.last() shouldBe (g.b to 3)
            }
            withClue("uat knows B as new and serves 3; A serves 1") {
                uatJdbc.scalar("SELECT name || '@' || current_version FROM pipelines WHERE id = '${g.b}'") shouldBe "$root/new@3"
                uatJdbc.scalar("SELECT current_version::text FROM pipelines WHERE id = '${g.a}'") shouldBe "1"
            }
            withClue("A's real run on uat runs B's release 1") {
                fixtures.execute(portUat, uatJdbc, g.a) shouldBe "SUCCESS"
                uatJdbc.scalar(
                    "SELECT coalesce(string_agg(pipeline_version::text, ','), '') FROM pipeline_executions WHERE pipeline_id = '${g.b}'",
                ) shouldBe
                    "1"
            }
        }
    }

    /**
     * A7 R7.4 — the same group refused late: B3 also reads `c` at 1 (other content on uat). ONE push; the receiver's answer
     * is the pinned family's conflict, recorded; the run is `stopped` and its ONE stopped step names both objects; on uat
     * afterwards: no row of A or B, no pipeline named `new` or `old`, no pointer, no accepted audit row.
     */
    @Test
    @Order(79)
    fun `A7 - the name inside a group refused late - no row of A or B, no new or old in the registry, no audit row`() {
        val root = "test/w523/a7nl"
        val c = "$root/c.sql"
        templateWithOtherContentOnUat(c)
        val g = renamedGroup(root, lastExtra = listOf(fixtures.reader(DATASOURCE, c, 1)))
        val auditBefore = auditRows().size

        val press = pressRefusedLate(pipelines = listOf("$root/new"))

        assertSoftly {
            withClue("ONE push, refused by the pinned family's conflict") {
                press.pushes.size shouldBe 1
                press.pushes.single().status shouldBe HTTP_CONFLICT
                mapper
                    .readTree(press.pushes.single().answer)
                    .path("error")
                    .path("code")
                    .asText() shouldBe TEMPLATE_CONFLICT
            }
            withClue("the run stopped; its one stopped step names both objects") {
                stoppedIds(press.tree) shouldContainExactlyInAnyOrder
                    listOf(g.a, g.b)
            }
            withClue("no row of A or B on uat") {
                uatJdbc.scalar("SELECT count(*)::text FROM pipelines WHERE id IN ('${g.a}', '${g.b}')") shouldBe "0"
                uatJdbc.scalar("SELECT count(*)::text FROM pipeline_versions WHERE pipeline_id IN ('${g.a}', '${g.b}')") shouldBe "0"
            }
            withClue("no pipeline named new or old") {
                uatJdbc.scalar("SELECT count(*)::text FROM pipelines WHERE name IN ('$root/new', '$root/old')") shouldBe "0"
            }
            withClue("no accepted audit row") { auditRows().size shouldBe auditBefore }
        }
    }

    /**
     * A7 — a template whose release 2 imports its own release 1. The product releases one when the template is a LIBRARY
     * (the save refuses an import of a non-library, `template.validation.import_not_library`; the other four families have
     * no self-pin at all): ONE push with releases 1 and 2 on an empty target; release 2 alone where uat stores 1.
     */
    @Test
    @Order(80)
    fun `A7 - a template whose release 2 imports its own release 1 - one push of 1 and 2, release 2 alone where 1 is stored`() {
        val fresh = "test/w523/a7s/fresh.sql"
        fixtures.template(portDev, fresh, "<#macro one>1</#macro>", isLibrary = true)
        fixtures.templateNext(portDev, fresh, "<#macro one>2</#macro>", imports = listOf(fresh to 1), isLibrary = true)
        val stored = "test/w523/a7s/stored.sql"
        fixtures.template(portDev, stored, "<#macro one>1</#macro>", isLibrary = true)
        press(templates = listOf(stored))
        fixtures.templateNext(portDev, stored, "<#macro one>2</#macro>", imports = listOf(stored to 1), isLibrary = true)

        assertSoftly {
            withClue("empty target: one push, 1 then 2") {
                press(templates = listOf(fresh)).sent shouldBe listOf(Sent("template", listOf(fresh to 1, fresh to 2)))
            }
            withClue("1 stored: 2 alone") { press(templates = listOf(stored)).sent shouldBe listOf(Sent("template", listOf(stored to 2))) }
        }
    }

    /**
     * A7 — a run stopped after each step in turn: a tree of three steps (`r` at 1; `p` at 1 and 2, reading `r`; `q` running
     * `p` 2), a fresh copy per k; the relay answers step k ITSELF with a refusal (not forwarded). Every object on uat has
     * all its planned releases or none, and the next press sends exactly the remaining steps, as written.
     */
    @Test
    @Order(81)
    fun `A7 - a run stopped after each step in turn - every object has all its releases or none, the next press sends the rest`() {
        (1..STOPPED_TREE_STEPS).forEach { k ->
            val root = "test/w523/a7k$k"
            val (r, p, q) = Triple("$root/r.sql", "$root/p", "$root/q")
            fixtures.template(portDev, r)
            fixtures.pipeline(portDev, devJdbc, p, listOf(fixtures.reader(DATASOURCE, r, 1)))
            fixtures.pipelineNext(portDev, devJdbc, p, listOf(fixtures.reader(DATASOURCE, r, 1)))
            fixtures.pipeline(portDev, devJdbc, q, listOf(fixtures.runs(p, 2)))
            val written =
                listOf(Sent("template", listOf(r to 1)), Sent("pipeline", listOf(p to 1, p to 2)), Sent("pipeline", listOf(q to 1)))
            relay.refusePush(k)
            val stopped = pressRefusedLate(pipelines = listOf(q))
            val landed =
                listOf(Family.TEMPLATE to r, Family.PIPELINE to p, Family.PIPELINE to q).map { (f, name) ->
                    storedVersions(uatJdbc, f, name)
                }

            val next = press(pipelines = listOf(q))

            assertSoftly {
                withClue("k=$k: the press stopped at step k, the relay's own refusal") {
                    stopped.tree["state"] shouldBe "stopped"
                    stopped.sent shouldBe written.take(k)
                    stopped.pushes.last().forwarded shouldBe false
                }
                withClue("k=$k: every object has all its planned releases or none") {
                    landed shouldBe written.mapIndexed { i, step -> if (i < k - 1) step.entries.map { it.second } else emptyList() }
                }
                withClue("k=$k: the next press sends exactly the remaining steps") { next.sent shouldBe written.drop(k - 1) }
            }
        }
    }

    /**
     * A7 — ONE GROUP SENT IN REVERSE (the record's last sentence): the body the relay recorded for a group's push (the relay
     * answered that push itself, so uat stores neither A nor B), its `pipelines` reversed to B2, A1, B1 with the entries
     * unchanged and a `run_id` of its own, sent as the TEST's request through the relay: the relay recorded that one push
     * in that order; the receiver refuses it by its own validation (§A row 12: B's numbers descend); nothing is stored.
     */
    @Test
    @Order(82)
    fun `A7 - one group sent in reverse is refused by the receiver's own validation - B's numbers descend, nothing stored`() {
        val g = group("a7rev")
        relay.refusePush(1)
        val recorded = pressRefusedLate(pipelines = listOf(g.b)).pushes.single()
        val original = mapper.readTree(recorded.body) as ObjectNode
        val reversed =
            original.deepCopy().apply {
                putArray("entries").addAll(original.path("entries").toList().reversed())
                put("operation_id", fixtures.newRunId())
                put("step_id", 1)
                PromotionEnvelopeV1Helper.signStep(this)
            }
        val auditBefore = auditRows().size
        val mark = relay.mark()

        val answer = fixtures.pushThrough(relay.url, UAT_KEY, reversed.toString())

        val sent = relay.pushes(mark)
        assertSoftly {
            withClue("the relay recorded that ONE push, B2, A1, B1, the entries unchanged") {
                sent.size shouldBe 1
                sentOf(sent.single()) shouldBe Sent("pipeline", listOf(g.b to 2, g.a to 1, g.b to 1))
                entries(sent.single()) shouldBe original.path("entries").toList().reversed()
            }
            withClue("the receiver's own refusal: ${answer.second}") {
                answer.first shouldBe HTTP_BAD_REQUEST
                answer.second
                    .path("error")
                    .path("code")
                    .asText() shouldBe STEP_MALFORMED
                answer.second
                    .path("error")
                    .path("details")
                    .path("reason")
                    .asText() shouldBe "versions_not_ascending"
            }
            withClue("uat has neither A nor B, and no accepted audit row") {
                uatJdbc.scalar("SELECT count(*)::text FROM pipelines WHERE id IN ('${g.aId}', '${g.bId}')") shouldBe "0"
                auditRows().size shouldBe auditBefore
            }
        }
    }

    // ------------------------------------------------------------------ E2: A8

    /**
     * A8 — the record's graph as SEEDED: a template whose release 1 imports its OWN release 2 (a repository fixture: the
     * save rules refuse that import), and a pipeline that pins release 1. No exact-version cycle; the VERSION graph has one.
     * Three assertions, each evaluated by itself: (i) the page's POST answers the redirect to a held result whose state is
     * `refused`, its code a `pipeline.promotion.` one; (ii) the code is exactly `cannot_be_ordered` with §A's details
     * naming the template's releases 1 and 2 (the service's refusal) and the held message carries the four sentences and
     * neither calls it a loop nor tells anyone to release; (iii) nothing was sent — with the floor — and uat is byte-equal.
     */
    @Test
    @Order(90)
    fun `A8 - a library whose release 1 imports its own release 2 is refused before any push with cannot_be_ordered`() {
        val lib = "test/w523/a8/lib.sql"
        val user = "test/w523/a8/user"
        fixtures.template(portDev, lib, "SELECT 1 AS n")
        fixtures.templateNext(portDev, lib, "SELECT 2 AS n")
        fixtures.pipeline(portDev, devJdbc, user, listOf(fixtures.reader(DATASOURCE, lib, 1)))
        plantOwnImport(lib)
        val before = uatTables()

        // Both presses are read as values (A8's three assertions are each reached, whatever the press did).
        val page = pagePress(listOf("name" to user), requireRedirect = false)
        val service = refusedBefore(pipelines = listOf(user), requireRefusal = false)

        val message = page.message
        val wording = message.replace("template $lib version 1", "").replace("template $lib version 2", "")
        assertAll(
            {
                withClue("(i) refused before any push: ${page.block}") {
                    page.location shouldContain "error=cannot_be_ordered"
                    page.state shouldBe "refused"
                    page.code shouldStartWith "pipeline.promotion."
                }
            },
            {
                withClue("(ii) the code, the details and the way on: ${service.details}") {
                    page.code shouldBe CANNOT_BE_ORDERED
                    service.code shouldBe CANNOT_BE_ORDERED
                    // §A: a held refusal carries `offenders`; ONE offender, rank 6, with the case's details inside it.
                    val offender = ((service.details as Map<*, *>)["offenders"] as List<*>).single() as Map<*, *>
                    offender["code"] shouldBe CANNOT_BE_ORDERED
                    val details = offender["details"] as Map<*, *>
                    details["case"] shouldBe "release_cycle"
                    (details["releases"] as List<*>).map { (it as Map<*, *>)["name"] to it["version"] } shouldBe listOf(lib to 1, lib to 2)
                    WAY_ON.forEach { message shouldContain it }
                    wording.lowercase() shouldNotContain "loop"
                    wording shouldNotContain Regex("""(?i)\b(release it|release again|rename)\b""")
                }
            },
            {
                withClue("(iii) nothing sent, with the floor; uat byte-equal") {
                    listOf(page.inventoryReads, service.inventoryReads) shouldBe listOf(1, 1)
                    listOf(page.pushes, service.pushes.size) shouldBe listOf(0, 0)
                    uatTables() shouldBe before
                }
            },
        )
    }

    // ------------------------------------------------------------------ E3: A10, the refused middle step and the four exits

    @Test
    @Order(100)
    fun `A10 - a middle step refused at a DISCARDED 4 - lower steps stored, nothing after it, still serves, after the fix it completes`() {
        val (low, mid, top) = seedA10()
        val before = objectOnUat(mid)

        val refused = pagePress(listOf("name" to top))
        assertA10Refused(refused, low, mid, top, before)

        purgeDiscardedOnUat(mid, 4)
        val fixed = pagePress(listOf("name" to top))
        assertAll(
            { assertEquals("completed", checkNotNull(fixed.tree)["state"], "the press after the fix completes") },
            {
                assertEquals(
                    listOf(Sent("pipeline", listOf(mid to 3, mid to 4, mid to 5)), Sent("pipeline", listOf(top to 1))),
                    fixed.recorded.filter { it.isPush }.map(::sentOf),
                )
            },
            { assertEquals(listOf(1, 2, 3, 4, 5), versions(uatJdbc, mid)) },
            {
                assertEquals(
                    listOf(0, 1),
                    listOf(fixed.cachedReads, fixed.followReads),
                    "the complete exit: the next page load asks again",
                )
            },
        )
    }

    /**
     * A10's fixture: `low` (uat serves 1, dev released 2), `mid` (uat stores 1 and 2 and a DISCARDED 4, dev released 3, 4
     * and 5 — 5 runs `low` 2) and `top` (runs `mid` 5): the plan is low 2, then mid 3, 4, 5, then top 1.
     */
    private fun seedA10(): Triple<String, String, String> {
        val low = "test/w523/a10/low"
        val mid = "test/w523/a10/mid"
        val top = "test/w523/a10/top"
        fixtures.pipeline(portDev, devJdbc, low, fixtures.calculator("2026-08-01"))
        fixtures.pipeline(portDev, devJdbc, mid, fixtures.calculator("2026-08-02"))
        fixtures.pipelineNext(portDev, devJdbc, mid, fixtures.calculator("2026-08-03"))
        press(pipelines = listOf(low, mid))
        fixtures.pipelineNext(portDev, devJdbc, low, fixtures.calculator("2026-08-04"))
        fixtures.pipelineNext(portDev, devJdbc, mid, fixtures.calculator("2026-08-05"))
        fixtures.pipelineNext(portDev, devJdbc, mid, fixtures.calculator("2026-08-06"))
        fixtures.pipelineNext(portDev, devJdbc, mid, listOf(fixtures.runs(low, 2)))
        fixtures.pipeline(portDev, devJdbc, top, listOf(fixtures.runs(mid, 5)))
        discardedOnUat(mid, 4)
        return Triple(low, mid, top)
    }

    /** The refused press of A10: the numbers, the record, the page's "still serves", uat's rows, and the refused exit. */
    private fun assertA10Refused(
        refused: PagePress,
        low: String,
        mid: String,
        top: String,
        before: String,
    ) {
        val tree = checkNotNull(refused.tree) { "the session held the run: ${refused.location}" }
        // Read without a cast that throws: a run that did not stop still reports every assertion below.
        val stopped = tree["stopped"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        assertAll(
            { assertEquals("stopped", tree["state"], "the run stopped at the refused step") },
            {
                assertEquals(
                    listOf(Sent("pipeline", listOf(low to 2)), Sent("pipeline", listOf(mid to 3, mid to 4, mid to 5))),
                    refused.recorded.filter { it.isPush }.map(::sentOf),
                    "the lower step, then the refused one",
                )
            },
            {
                // The last request is the refused step's own push: a push of a later step is a request after it.
                val last = refused.recorded.last()
                assertTrue(
                    last.isPush && sentOf(last) == Sent("pipeline", listOf(mid to 3, mid to 4, mid to 5)),
                    "no recorded request after the refused step: ${refused.recorded.map { it.path }}",
                )
            },
            { assertEquals(PIPELINE_CONFLICT, ((stopped["refusal"] as Map<*, *>)["code"]), "the target's own code: $stopped") },
            { assertEquals(listOf(3, 5, 1, 2), numbers(tree), "planned steps, planned releases, applied steps, remaining steps") },
            { assertEquals(listOf(mid), (stopped["objects"] as List<*>).map { (it as Map<*, *>)["name"] }) },
            { assertEquals(listOf(listOf(top)), notAttempted(tree), "the step after the refused one is not attempted") },
            { refused.block shouldContain "still serves version 1; switch on the target when ready" },
            { assertEquals(listOf(1, 2), versions(uatJdbc, low), "the lower step is stored") },
            {
                assertEquals(
                    before,
                    objectOnUat(mid),
                    "the refused object's version rows, index row, pointer and audit count: 3 is NOT there",
                )
            },
            {
                assertEquals(
                    listOf(0, 1),
                    listOf(refused.cachedReads, refused.followReads),
                    "the refused exit: the next page load asks again",
                )
            },
        )
    }

    @Test
    @Order(101)
    fun `A10 - the target unreachable at the press - nothing sent, and the next page load asks for the inventory again`() {
        val name = "test/w523/a10u/only"
        fixtures.pipeline(portDev, devJdbc, name, fixtures.calculator("2026-08-07"))
        val unreachable = pagePress(listOf("name" to name), beforePost = { relay.dropInventoryReads = true })
        assertAll(
            { assertEquals(TARGET_UNREACHABLE, unreachable.code, "the held refusal: ${unreachable.block}") },
            { assertEquals(0, unreachable.pushes, "no push") },
            {
                assertTrue(
                    unreachable.inventoryReads >= 1 && unreachable.recorded.none { it.forwarded },
                    "every request of the press was an inventory read closed unanswered: ${unreachable.recorded.map { it.path }}",
                )
            },
            { assertEquals(emptyList<Int>(), versions(uatJdbc, name)) },
            {
                assertEquals(
                    listOf(0, 1),
                    listOf(unreachable.cachedReads, unreachable.followReads),
                    "the unreachable exit: the next page load asks again",
                )
            },
        )
    }

    // ------------------------------------------------------------------ E3: A11, the three schedules of an unknown answer

    @Test
    @Order(110)
    fun `A11 (1) - the reply dropped - unknown, no_answer, nothing later attempted, the plan without the step, no duplicate row`() {
        val child = "test/w523/a11drop/child"
        val parent = "test/w523/a11drop/parent"
        fixtures.pipeline(portDev, devJdbc, child, fixtures.calculator("2026-08-08"))
        fixtures.pipeline(portDev, devJdbc, parent, listOf(fixtures.runs(child, 1)))
        val dropped =
            try {
                relay.dropNextPushAnswer = true
                press(pipelines = listOf(parent))
            } finally {
                relay.dropNextPushAnswer = false
            }
        // Read without a cast that throws: a run that did not stop still reports every assertion below.
        val stopped = dropped.tree["stopped"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val next = dev().plan().pipelines.map { it.name }
        assertAll(
            { assertEquals("unknown", dropped.tree["state"]) },
            { assertEquals(listOf("unknown", "no_answer"), listOf(stopped["kind"], stopped["reason"]), "the dropped reply: $stopped") },
            { assertEquals(listOf(Sent("pipeline", listOf(child to 1))), dropped.sent, "nothing later attempted") },
            { assertEquals(listOf(listOf(parent)), notAttempted(dropped.tree)) },
            { assertEquals(listOf(1), versions(uatJdbc, child), "the receiver saved the step") },
            { assertFalse(child in next, "the next plan is without the step: $next") },
            { assertTrue(parent in next, "the step after it is still listed: $next") },
        )
        val again = press(pipelines = listOf(parent))
        assertAll(
            { assertEquals(listOf(Sent("pipeline", listOf(parent to 1))), again.sent, "the next press sends only the rest") },
            { assertEquals(listOf(1), versions(uatJdbc, child), "no duplicate version row") },
        )
    }

    @Test
    @Order(111)
    fun `A11 (2) - dev-short held past its 2 s - unknown and R6's sentence, still waiting, released, the step commits`() {
        val on = shortServer()
        val run =
            holdGuardOnUat().use { hold ->
                val pressed = heldPress(on, HELD_STORED, hold)
                val stillWaiting = waiters(hold.pid)
                assertUnknownPress(pressed)
                assertTrue(stillWaiting >= 1, "a uat backend still waits on the row after the press answered")
                checkNotNull(pressed.tree)["run_id"] as String
            }
        awaitUntil("uat's accepted audit row of run $run") { auditRows().any { it.path("operation_id").asText() == run } }
        assertAll(
            { assertEquals(listOf(1), versions(uatJdbc, HELD_STORED), "the release is stored") },
            { assertEquals(1, auditRows().count { it.path("operation_id").asText() == run }, "one audit row") },
            { assertEquals(listOf("not_newer", 1), notNewer(on, HELD_STORED), "the next plan is WITHOUT the step") },
        )
    }

    @Test
    @Order(112)
    fun `A11 (3) - dev-short held until uat's own wait ends - one push, its busy answer given to nobody, uat unchanged`() {
        val on = shortServer()
        val before = uatTables()
        val mark = on.relay.mark()
        holdGuardOnUat().use { hold ->
            val pressed = heldPress(on, HELD_BUSY, hold)
            val forwarded = on.relay.pushes(mark)
            assertEquals(1, forwarded.size, "the relay forwarded exactly ONE push for this press")
            assertUnknownPress(pressed)
            awaitUntil("the receiver's guard gave up its wait on the held row") { waiters(hold.pid) == 0 }
            awaitUntil("the relay recorded the receiver's answer") { forwarded.single().status != null }
            val answer = mapper.readTree(forwarded.single().answer)
            assertAll(
                { assertEquals(HTTP_CONFLICT, forwarded.single().status) },
                { assertEquals(RELEASE_BUSY, answer.path("error").path("code").asText(), "the receiver's own answer: $answer") },
                {
                    assertEquals(
                        UAT_LOCK_WAIT_SECONDS,
                        answer
                            .path("error")
                            .path("details")
                            .path("lock_wait_seconds")
                            .asInt(),
                    )
                },
            )
            val run = checkNotNull(pressed.tree)["run_id"] as String
            hold.close()
            assertAll(
                { assertEquals(before, uatTables(), "uat's tables are byte-equal") },
                { assertEquals(0, auditRows().count { it.path("operation_id").asText() == run }, "no audit row") },
                {
                    assertEquals(
                        listOf(Sent("pipeline", listOf(HELD_BUSY to 1))),
                        press(pipelines = listOf(HELD_BUSY), on = on).sent,
                        "the next plan is WITH the step",
                    )
                },
            )
        }
    }

    // ------------------------------------------------------------------ E3: A13 case 5, A14 and A22 on dev-small

    @Test
    @Order(120)
    fun `A13 case 5 - a root over max-plan-versions - refused with the ways on, its dependency first, then exactly the rest`() {
        val dep = "test/w523/a135/dep"
        val root = "test/w523/a135/root"
        fixtures.pipeline(portDev, devJdbc, dep, fixtures.calculator("2026-08-09"))
        fixtures.pipelineNext(portDev, devJdbc, dep, fixtures.calculator("2026-08-10"))
        fixtures.pipelineNext(portDev, devJdbc, dep, fixtures.calculator("2026-08-11"))
        fixtures.pipeline(portDev, devJdbc, root, listOf(fixtures.runs(dep, 3)))
        fixtures.pipelineNext(portDev, devJdbc, root, listOf(fixtures.runs(dep, 3, id = "run_dep_again")))
        val on = smallServer()
        val mark = relay.mark()
        val refused = runCatching { on.sender.promote(pipelines = listOf(root)) }.exceptionOrNull()
        assertTrue(refused is Refused, "five releases over a limit of $SMALL_MAX_PLAN_VERSIONS are refused: $refused")
        refused as Refused
        val details = refused.details as Map<*, *>
        assertAll(
            { assertEquals(PLAN_LIMIT, refused.code) },
            { assertEquals(listOf("max_plan_versions", SMALL_MAX_PLAN_VERSIONS), listOf(details["limit"], details["maximum"])) },
            { PLAN_LIMIT_WAYS.forEach { way -> refused.message.orEmpty() shouldContain way } },
            { assertEquals(0, relay.pushes(mark).size, "nothing was sent") },
        )
        val first = press(pipelines = listOf(dep), on = on)
        val rest = press(pipelines = listOf(root), on = on)
        assertAll(
            { assertEquals(listOf(Sent("pipeline", listOf(dep to 1, dep to 2, dep to 3))), first.sent, "the dependency's steps") },
            { assertEquals(listOf(Sent("pipeline", listOf(root to 1, root to 2))), rest.sent, "the root's press sends exactly the rest") },
        )
    }

    @Test
    @Order(130)
    fun `A14 - the smallest budget - the held step finishes, none starts after it, the next press continues, the page asks again`() {
        val child = "test/w523/a14/child"
        val parent = "test/w523/a14/parent"
        fixtures.pipeline(portDev, devJdbc, child, fixtures.calculator("2026-08-12"))
        fixtures.pipeline(portDev, devJdbc, parent, listOf(fixtures.runs(child, 1)))
        val on = smallServer()
        val paused = pastTheBudget { pagePress(listOf("name" to parent), on) }
        val tree = checkNotNull(paused.tree) { "the session held the run" }
        assertAll(
            { assertEquals("paused", tree["state"], "no step starts after the budget") },
            { assertEquals(listOf(Sent("pipeline", listOf(child to 1))), paused.recorded.filter { it.isPush }.map(::sentOf)) },
            { assertEquals(listOf(2, 2, 1, 1), numbers(tree), "planned steps, planned releases, applied steps, remaining steps") },
            { assertEquals(listOf(listOf(parent)), notAttempted(tree)) },
            { assertEquals(listOf(1), versions(uatJdbc, child), "the held step finished") },
            {
                assertEquals(
                    listOf(0, 1),
                    listOf(paused.cachedReads, paused.followReads),
                    "the paused exit: the next page load asks again",
                )
            },
        )
        val next = press(pipelines = listOf(parent), on = on)
        assertAll(
            { assertEquals("completed", next.tree["state"]) },
            { assertEquals(listOf(Sent("pipeline", listOf(parent to 1))), next.sent, "the next press continues") },
        )
    }

    @Test
    @Order(140)
    fun `A22 - paused after a dashboard's pipeline - the promoter still sees the dashboard, ticked it completes, a lone chart is a row`() {
        val root = "test/w523/a22"
        fixtures.template(portDev, "$root/read.sql")
        fixtures.pipeline(portDev, devJdbc, "$root/source", listOf(fixtures.reader(DATASOURCE, "$root/read.sql", 1)))
        fixtures.visualization(portDev, devJdbc, "$root/chart")
        fixtures.visualization(portDev, devJdbc, "$root/lone")
        fixtures.dashboard(portDev, "$root/dash", "$root/source", 1, listOf("$root/chart"))
        press(templates = listOf("$root/read.sql"))
        val on = smallServer()
        val paused = pastTheBudget { press(dashboards = listOf("$root/dash"), on = on) }
        assertAll(
            { assertEquals("paused", paused.tree["state"]) },
            { assertEquals(listOf(Sent("pipeline", listOf("$root/source" to 1))), paused.sent, "paused after the dashboard's pipeline") },
        )
        seedPromoterOnDev()
        val listing = on.sender.plan()
        assertAll(
            { assertTrue("$root/dash" in listing.dashboards.map { it.name }, "the lens service still lists the dashboard") },
            { assertTrue("$root/dash" in promoterNames(on.port, "/api/v1/dashboards"), "the promoter still sees the dashboard") },
            { assertFalse("$root/source" in listing.pipelines.map { it.name }, "the pipeline that arrived is not a row") },
            { assertTrue("$root/lone" in listing.visualizations.map { it.name }, "a chart no dashboard pins is a row") },
            { assertTrue("$root/lone" in promoterNames(on.port, "/api/v1/visualizations"), "the promoter sees the unpinned chart") },
        )
        val ticked = press(dashboards = listOf("$root/dash"))
        assertAll(
            { assertEquals("completed", ticked.tree["state"], "ticked, the press completes") },
            {
                assertEquals(
                    listOf(Sent("visualization", listOf("$root/chart" to 1)), Sent("dashboard", listOf("$root/dash" to 1))),
                    ticked.sent,
                )
            },
        )
    }

    // ------------------------------------------------------------------ E4: A23, the size

    /**
     * A23 — no count of entries refuses a step: a chart with 51 small releases and one with 501 (each SEEDED on dev, a
     * repository fixture) travel as ONE recorded push each and are saved whole on uat (every number, dev's hashes). The
     * bytes of each step are printed from the relay's record; uat's cap is the default 2 MiB.
     */
    @Test
    @Order(150)
    fun `A23 - a chart with 51 releases and one with 501 each travel as ONE push and are saved whole on uat`() {
        val charts = listOf(A23_FEW, A23_MANY).associateWith { "test/w523/a23/c$it" }
        charts.forEach { (count, name) -> chartWithReleases(name, count) }
        // ONE soft block over both charts: the 51-release chart failing does not leave the 501-release chart unpressed.
        assertSoftly {
            charts.forEach { (count, name) ->
                val pressed = press(visualizations = listOf(name))
                println("A23: the step of $name ($count releases) is ${pressed.pushes.map(::stepBytes)} bytes")
                withClue("the run of $name: ${pressed.tree["state"]}") { pressed.tree["state"] shouldBe "completed" }
                withClue("ONE push carrying 1 to $count") {
                    pressed.sent shouldBe listOf(Sent("visualization", (1..count).map { name to it }))
                    pressed.pushes.map { it.status } shouldBe listOf(HTTP_OK)
                }
                withClue("uat stores every release of $name with dev's hash") {
                    storedVersions(uatJdbc, Family.VISUALIZATION, name) shouldBe (1..count).toList()
                    chartHashes(uatJdbc, name) shouldBe chartHashes(devJdbc, name)
                }
            }
        }
    }

    /**
     * A23 — the body cap. uat's database is served by a SECOND receiver booted with the smallest cap the setting accepts
     * ([SMALLEST_BODY_CAP]); a sender of its own (`dev-cap`, over dev's database) presses through a relay of its own
     * pointed at it. A chart whose one step is larger than that cap is ticked with a small chart after it: the loop stops
     * at the big step with the target's own `request.body_too_large`; the run names the object, `bytes_sent` (the bytes
     * the relay recorded) and `limit_bytes`; the page says the raise-the-cap sentence and not "cannot be delivered"; the
     * small chart is not attempted; uat's tables are byte-equal. That receiver is closed, a THIRD is booted over the same
     * database with [LARGER_BODY_CAP], the relay is pointed at it, and the next press completes. The two receivers and
     * dev-cap are closed in the case's `finally` (D18), never left for `@AfterAll`.
     *
     * The big chart carries [A23_OVER_CAP] releases, below the old per-arm entry cap of 50, each made large by a
     * description of [A23_DESCRIPTION_CHARS] characters: its step is over the byte cap by its SIZE alone, so the
     * plant that restores the entry cap (orig. `:2154`) leaves this case green.
     */
    @Test
    @Order(151)
    fun `A23 - a step over the target's body cap stops the loop with body_too_large, uat byte-equal, a larger cap completes it`() {
        val big = "test/w523/a23cap/a_big"
        val small = "test/w523/a23cap/b_small"
        chartWithReleases(big, A23_OVER_CAP, description = A23_DESCRIPTION)
        fixtures.visualization(portDev, devJdbc, small)
        val form = listOf("visualization" to big, "visualization" to small)
        val capRelay = PromotionRecordingRelay("http://localhost:$portUat")
        val booted = ArrayList<ConfigurableApplicationContext>()
        try {
            val capped = receiverOverUat(SMALLEST_BODY_CAP).also { booted += it }
            capRelay.upstream = "http://localhost:${portOf(capped)}"
            val sender =
                fixtures
                    .boot(
                        dbDev,
                        redisDev.host,
                        redisDev.getMappedPort(REDIS_PORT),
                        name = "dev-cap",
                        authoring = true,
                        extra = target(capRelay),
                    ).also { booted += it }
            val on = Server(sender, capRelay)
            val before = uatTables()
            val refused = pagePress(form, on)
            val afterRefused = uatTables()
            capped.close()
            booted -= capped
            val larger = receiverOverUat(LARGER_BODY_CAP).also { booted += it }
            capRelay.upstream = "http://localhost:${portOf(larger)}"
            val completed = pagePress(form, on)
            assertA23Capped(refused, before, afterRefused, big, small)
            assertAll(
                { assertEquals("completed", checkNotNull(completed.tree)["state"], "under the larger cap the next press completes") },
                {
                    assertEquals(
                        listOf(Sent("visualization", (1..A23_OVER_CAP).map { big to it }), Sent("visualization", listOf(small to 1))),
                        completed.recorded.filter { it.isPush }.map(::sentOf),
                    )
                },
                { assertEquals(chartHashes(devJdbc, big), chartHashes(uatJdbc, big), "the big chart saved whole") },
            )
        } finally {
            booted.asReversed().forEach { it.close() }
            capRelay.close()
        }
    }

    /** The refused press of A23 under the small cap: the run, the record, the page and uat's tables. */
    private fun assertA23Capped(
        refused: PagePress,
        before: Map<String, String>,
        after: Map<String, String>,
        big: String,
        small: String,
    ) {
        val tree = checkNotNull(refused.tree) { "the session held the run: ${refused.location}" }
        val stopped = tree["stopped"] as Map<*, *>
        val pushes = refused.recorded.filter { it.isPush }
        val sent = pushes.firstOrNull()?.let(::stepBytes)
        println("A23: the refused step of $big is $sent bytes; bytes_sent ${stopped["bytes_sent"]}, limit_bytes ${stopped["limit_bytes"]}")
        val page = unescape(refused.block)
        assertAll(
            { assertEquals("stopped", tree["state"], "the loop stopped") },
            {
                assertEquals(
                    listOf(Sent("visualization", (1..A23_OVER_CAP).map { big to it })),
                    pushes.map(::sentOf),
                    "ONE push, the big one",
                )
            },
            {
                assertEquals(
                    HTTP_PAYLOAD_TOO_LARGE,
                    pushes.single().status,
                    "the target's own refusal: ${pushes.single().answer?.take(EXCERPT)}",
                )
            },
            { assertTrue(refused.recorded.last().isPush, "nothing recorded after the refused step") },
            { assertEquals(BODY_TOO_LARGE, (stopped["refusal"] as Map<*, *>)["code"]) },
            { assertEquals(listOf(big), (stopped["objects"] as List<*>).map { (it as Map<*, *>)["name"] }, "the result names the object") },
            { assertEquals(sent, (stopped["bytes_sent"] as Number).toInt(), "bytes_sent is what was sent") },
            { assertTrue(checkNotNull(sent) > SMALLEST_BODY_CAP, "the refused step is larger than the cap: $sent") },
            { assertEquals(SMALLEST_BODY_CAP, (stopped["limit_bytes"] as Number).toInt(), "limit_bytes is the target's") },
            { assertEquals(listOf(listOf(small)), notAttempted(tree), "the step after it is not attempted") },
            { page shouldContain "Bytes sent: $sent; limit_bytes: $SMALLEST_BODY_CAP." },
            {
                page shouldContain
                    "This step is $sent bytes and the target accepts at most $SMALLEST_BODY_CAP bytes: raise " +
                    "datapipelines.web.max-request-bytes on the target and press again."
            },
            { page shouldNotContain "cannot be delivered" },
            { assertEquals(before, after, "uat's tables byte-equal: the step left nothing") },
        )
    }

    /**
     * REPOSITORY FIXTURE — no route makes 50 or 500 releases in a test's time (each REST release is a draft, a save and
     * the evidence gate's stamp): the chart [name] is made through the route and released at 1, then its release-1 row is
     * copied as RELEASED 2 to [count] (the same small content, the same hash) and the pointer moved to [count]. With a
     * [description], release 2 is made through the route first (a draft with that description, stamped as the chain
     * fixtures stamp) and ITS row is copied as 3 to [count] instead.
     */
    private fun chartWithReleases(
        name: String,
        count: Int,
        description: String? = null,
    ) {
        val id = fixtures.visualization(portDev, devJdbc, name)
        val copied =
            if (description == null) {
                1
            } else {
                fixtures.visualizationNext(portDev, devJdbc, name, "A23 cap", description)
                2
            }
        devJdbc.execute(
            "INSERT INTO visualization_versions (visualization_id, version, body_json, status, body_hash, released_at, " +
                "released_by, created_via, updated_via, created_at, created_by) SELECT v.visualization_id, g, v.body_json, " +
                "'RELEASED', v.body_hash, v.released_at, v.released_by, v.created_via, v.updated_via, v.created_at, v.created_by " +
                "FROM visualization_versions v, generate_series(${copied + 1}, $count) g " +
                "WHERE v.visualization_id = '$id' AND v.version = $copied",
        )
        devJdbc.execute("UPDATE visualizations SET current_version = $count WHERE id = '$id'")
    }

    /** Every version of the chart [name] with its hash, in order. */
    private fun chartHashes(
        jdbc: Jdbc,
        name: String,
    ): String =
        jdbc.scalar(
            "SELECT coalesce(string_agg(v.version || ':' || v.body_hash || ':' || v.status, ',' ORDER BY v.version), '') " +
                "FROM visualization_versions v JOIN visualizations o ON o.id = v.visualization_id WHERE o.name = '$name'",
        )

    private fun stepBytes(push: PromotionRecordingRelay.Exchange): Int = push.body.toByteArray(Charsets.UTF_8).size

    // ------------------------------------------------------------------ E5a: A26, one id and two names

    /**
     * A26 — `old` at 1, renamed `new` at 2 on dev (the rename seeded, #1158), ONE id; uat EMPTY of it: one step carrying both
     * releases under that id with dev's hashes; uat serves 2 and knows it as `new`; a FRESH plan (D21: one inventory GET
     * recorded for it, after the press) lists nothing of it.
     */
    @Test
    @Order(160)
    fun `A26 - old at 1 renamed new at 2 to an empty target - one step, both releases under the id, serves 2 known as new, plan empty`() {
        val root = "test/w523/a26e"
        val id = oldThenNew(root)

        val pressed = press(pipelines = listOf("$root/new"))

        val (listing, reads) = freshPlan()
        assertSoftly {
            withClue("the run: ${pressed.tree["state"]}") { pressed.tree["state"] shouldBe "completed" }
            withClue("ONE step, both releases under the one id") {
                pressed.pushes.map { push -> entries(push).map { it.path("identity").path(0).asText() to it.path("version").asInt() } } shouldBe
                    listOf(listOf(id to 1, id to 2))
            }
            withClue("stored under that id with dev's hashes") { pipelineHashes(uatJdbc, id) shouldBe pipelineHashes(devJdbc, id) }
            withClue("serves 2, known as new") { nameOnUat(id) shouldBe "$root/new@2" }
            withClue("a fresh plan: one inventory GET, nothing of it listed") {
                reads shouldBe 1
                listing.pipelines.filter { it.name.startsWith("$root/") }.shouldBeEmpty()
            }
        }
    }

    /**
     * A26 — uat serves 1 as `old` (pressed before the rename); dev renames it `new` at 2: the press adds 2, the pointer and
     * the name stay (the index row byte-equal), a FRESH plan is EMPTY (T read by identity). A person then switches uat to 2
     * through the real route: it serves 2 and is STILL known as `old` — the fact R4a rests on.
     */
    @Test
    @Order(161)
    fun `A26 - to a target serving 1 as old - 2 is added, pointer and name stay, plan empty, after a switch it serves 2 still as old`() {
        val root = "test/w523/a26s"
        val id = fixtures.pipeline(portDev, devJdbc, "$root/old", fixtures.calculator("2026-06-11"))
        press(pipelines = listOf("$root/old"))
        withClue("the start: uat serves 1 as old") { nameOnUat(id) shouldBe "$root/old@1" }
        val before = indexRowOnUat(id)
        fixtures.pipelineNextAs(checkNotNull(dev), portDev, id, "$root/new", fixtures.calculator("2026-06-12"))

        val pressed = press(pipelines = listOf("$root/new"))

        val (listing, reads) = freshPlan()
        val afterPress = indexRowOnUat(id)
        val switched = fixtures.post(portUat, "/api/v1/pipelines/$id/current", """{"version": 2}""")
        assertSoftly {
            withClue("2 is added") { outcomes(pressed.tree).map { it.second to it.third } shouldBe listOf(2 to "added") }
            withClue("the index row (pointer and name) byte-equal after the press") { afterPress shouldBe before }
            withClue("a fresh plan: one inventory GET, nothing of it listed") {
                reads shouldBe 1
                listing.pipelines.filter { it.name.startsWith("$root/") }.shouldBeEmpty()
            }
            withClue("the person's switch: ${switched.asString().take(EXCERPT)}") { switched.statusCode shouldBe HTTP_OK }
            withClue("serves 2, STILL known as old") { nameOnUat(id) shouldBe "$root/old@2" }
        }
    }

    /**
     * A26 — ANOTHER pipeline holds `new` on uat (pressed while it bore that name on dev, then renamed on dev so the name is
     * free there); ours (`old` at 1, `new` at 2) is absent on uat. Ticked: refused before any push — the floor: ONE
     * inventory GET, no POST — with R4.4's name-held refusal naming both ids, saying ours cannot go to this target while
     * the other holds the name, and telling nobody to release it under another name; uat byte-equal, the other unchanged.
     */
    @Test
    @Order(162)
    fun `A26 - another pipeline named new on the target, ours absent - refused before any push, naming both, the other unchanged`() {
        val root = "test/w523/a26h"
        val other = otherHoldsNew(root)
        val ours = oldThenNew(root)
        val otherBefore = indexRowOnUat(other) + pipelineHashes(uatJdbc, other)
        val before = uatTables()

        val refused = refusedBefore(pipelines = listOf("$root/new"))

        val offender = ((refused.details as Map<*, *>)["offenders"] as List<*>).single() as Map<*, *>
        assertAll(
            { assertEquals(NAME_HELD, refused.code) },
            {
                assertEquals(
                    mapOf("family" to "pipeline", "name" to "$root/new", "id" to ours, "held_by_id" to other),
                    offender["details"],
                    "the offender names both",
                )
            },
            {
                assertEquals(
                    "The pipeline $ours would be shown on the promotion target as '$root/new', and the target holds that name " +
                        "for another pipeline, $other. Nothing done on the target frees that name, so this pipeline cannot go " +
                        "to this target while the other one holds it.",
                    refused.message,
                )
            },
            { refused.message shouldNotContain Regex("(?i)\\brelease") },
            { refused.message shouldNotContain Regex("(?i)renam") },
            { assertEquals(listOf(1, 0), listOf(refused.inventoryReads, refused.pushes.size), "the floor: one GET, no POST") },
            { assertEquals(otherBefore, indexRowOnUat(other) + pipelineHashes(uatJdbc, other), "the other pipeline unchanged") },
            { assertEquals(before, uatTables(), "uat byte-equal") },
        )
    }

    /**
     * A26 — the same other pipeline holds `new` on uat, and ours serves 1 there as `old`: the press stores 2, nothing
     * shown changes (ours still `old` at 1, the other's rows byte-equal), and a fresh plan lists nothing of ours.
     */
    @Test
    @Order(163)
    fun `A26 - another pipeline holds new and ours serves 1 as old - 2 is stored, nothing shown changes, the plan is empty`() {
        val root = "test/w523/a26hs"
        val other = otherHoldsNew(root)
        val ours = fixtures.pipeline(portDev, devJdbc, "$root/old", fixtures.calculator("2026-06-21"))
        press(pipelines = listOf("$root/old"))
        fixtures.pipelineNextAs(checkNotNull(dev), portDev, ours, "$root/new", fixtures.calculator("2026-06-22"))
        val otherBefore = indexRowOnUat(other) + pipelineHashes(uatJdbc, other)
        val oursBefore = indexRowOnUat(ours)

        // The press read as a value: a refusal is reported beside the plan's clue, never thrown before it.
        val pressed = runCatching { press(pipelines = listOf("$root/new")) }

        val (listing, reads) = freshPlan()
        assertSoftly {
            withClue("2 is stored: ${pressed.exceptionOrNull()?.message}") {
                pressed.getOrNull()?.let { outcomes(it.tree) }?.map { it.second to it.third } shouldBe listOf(2 to "added")
            }
            withClue("ours still old at 1, its index row byte-equal") {
                nameOnUat(ours) shouldBe "$root/old@1"
                indexRowOnUat(ours) shouldBe oursBefore
            }
            withClue("the other pipeline unchanged") { indexRowOnUat(other) + pipelineHashes(uatJdbc, other) shouldBe otherBefore }
            withClue("a fresh plan: one inventory GET, nothing of ours listed") {
                reads shouldBe 1
                listing.pipelines.filter { it.name == "$root/new" || it.name == "$root/old" }.shouldBeEmpty()
            }
        }
    }

    /** A26's pipeline on dev: released as `<root>/old` at 1 and renamed `<root>/new` at 2 (the rename seeded, #1158); its id. */
    private fun oldThenNew(root: String): String {
        val id = fixtures.pipeline(portDev, devJdbc, "$root/old", fixtures.calculator("2026-06-01"))
        fixtures.pipelineNextAs(checkNotNull(dev), portDev, id, "$root/new", fixtures.calculator("2026-06-02"))
        return id
    }

    /**
     * ANOTHER pipeline known on uat as `<root>/new`: released on dev under that name, pressed, then released on dev as
     * `<root>/elsewhere` (not pressed) so dev's name is free for ours. Its id.
     */
    private fun otherHoldsNew(root: String): String {
        val other = fixtures.pipeline(portDev, devJdbc, "$root/new", fixtures.calculator("2026-06-05"))
        press(pipelines = listOf("$root/new"))
        fixtures.pipelineNextAs(checkNotNull(dev), portDev, other, "$root/elsewhere", fixtures.calculator("2026-06-06"))
        withClue("the start: uat knows the other pipeline as new") { nameOnUat(other) shouldBe "$root/new@1" }
        return other
    }

    /**
     * The listing dev's lens service computes now, and the inventory GETs the relay recorded for it (D21: 1 proves the
     * target was asked again after the last change; every press clears the cache on its exit).
     */
    private fun freshPlan(): Pair<PromotionChainFixtures.Plan, Int> {
        val mark = relay.mark()
        val plan = dev().plan()
        return plan to relay.inventoryReads(mark)
    }

    /** uat's name for the pipeline [id] and the version it serves (`none` without a pointer). */
    private fun nameOnUat(id: String): String =
        uatJdbc.scalar("SELECT name || '@' || coalesce(current_version::text, 'none') FROM pipelines WHERE id = '$id'")

    /** uat's index row of the pipeline [id], whole, as text. */
    private fun indexRowOnUat(id: String): String = uatJdbc.scalar("SELECT p::text FROM pipelines p WHERE p.id = '$id'")

    /** Every version of the pipeline [id] with its hash and status, in order. */
    private fun pipelineHashes(
        jdbc: Jdbc,
        id: String,
    ): String =
        jdbc.scalar(
            "SELECT coalesce(string_agg(version || ':' || body_hash || ':' || status, ',' ORDER BY version), '') " +
                "FROM pipeline_versions WHERE pipeline_id = '$id'",
        )

    // ------------------------------------------------------------------ E5b: A26, the pin

    /**
     * A26 THE PIN — uat knows the pipeline as `old` (serving 1); dev renamed it `new` at 2 and released a parent that
     * calls `new` at 2. The parent ticked: refused before any push (the floor), R4a's established-name refusal. Then 2
     * lands on uat, a person switches uat to 2, and the parent ticked again is refused with the SAME message, word for
     * word. The message is compared with sentences written here (D20), and each forbidden sentence has its own assertion.
     */
    @Test
    @Order(170)
    fun `A26 - the pin - a parent calling new at 2 while uat knows old, serving 1 and after the switch to 2 - refused, the same message`() {
        val root = "test/w523/a26p"
        val (child, _) = knownAsOld(root)
        val parent = "$root/parent"
        val before = uatTables()
        val serving1 = refusedBefore(pipelines = listOf(parent))
        val after1 = uatTables()
        press(pipelines = listOf("$root/new"))
        val switched = fixtures.post(portUat, "/api/v1/pipelines/$child/current", """{"version": 2}""")
        withClue("the switch to 2: ${switched.asString().take(EXCERPT)}") { switched.statusCode shouldBe HTTP_OK }
        withClue("uat serves 2, still as old") { nameOnUat(child) shouldBe "$root/old@2" }
        val before2 = uatTables()

        val serving2 = refusedBefore(pipelines = listOf(parent))

        val message = serving1.message
        assertAll(
            { assertEquals(listOf(PIN_NAME_UNKNOWN, PIN_NAME_UNKNOWN), listOf(serving1.code, serving2.code)) },
            {
                val details = (((serving1.details as Map<*, *>)["offenders"] as List<*>).single() as Map<*, *>)["details"] as Map<*, *>
                assertEquals(
                    listOf("established", "$root/new", "$root/old"),
                    listOf(details["case"], details["pinned_name"], details["known_name"]),
                )
            },
            { assertEquals(message, serving2.message, "the same message serving 1 and serving 2") },
            { message shouldContain "the promotion target knows that pipeline as '$root/old'" },
            { message shouldContain "Nothing done on the target changes the name it knows a pipeline by." },
            { message shouldContain "This selection pins the pipeline as '$root/new', and this target keeps '$root/old'" },
            { message shouldContain "so the selection cannot be promoted to this target as it is." },
            { message shouldContain "on the source, another pipeline under a name the target can take" },
            { message shouldContain "or, where the target is a test server, the target rebuilt empty." },
            { message shouldNotContain Regex("(?i)\\bswitch") },
            { message shouldNotContain Regex("(?i)\\btick") },
            { message shouldNotContain Regex("(?i)under another name") },
            { message shouldNotContain Regex("(?i)renam") },
            { message shouldNotContain Regex("(?i)\\b(can|cannot|can't|may not) (write|release|rename)") },
            {
                assertEquals(
                    listOf(1, 0, 1, 0),
                    listOf(serving1.inventoryReads, serving1.pushes.size, serving2.inventoryReads, serving2.pushes.size),
                    "the floor, both times",
                )
            },
            { assertEquals(listOf(before, before2), listOf(after1, uatTables()), "uat byte-equal around both refusals") },
        )
    }

    /**
     * A26 THE PIN, a hand-made step — no real sender sends it (the planner refuses first): the parent's step as the relay
     * recorded it from a press while uat did not hold the pipeline (the relay answered that push itself; the pipeline's
     * step landed, known as `new`), then uat's row put back to the name R4a's target keeps — REPOSITORY FIXTURE: the state
     * Order 161 reaches through real routes — and the step sent as the test's own request: refused by the receiver's own
     * lookup of `new`, the parent not saved, no accepted audit row.
     */
    @Test
    @Order(171)
    fun `A26 - the pin by a hand-made step - the parent pinning new at 2 where uat knows the id as old - refused, nothing saved`() {
        val root = "test/w523/a26m"
        val child = oldThenNew(root)
        val parent = fixtures.pipeline(portDev, devJdbc, "$root/parent", listOf(fixtures.runs("$root/new", 2)))
        relay.refusePush(2)
        val recorded = pressRefusedLate(pipelines = listOf("$root/parent")).pushes
        withClue("the pipeline's step forwarded, the parent's answered by the relay") {
            recorded.map { it.forwarded } shouldBe listOf(true, false)
            nameOnUat(child) shouldBe "$root/new@2"
        }
        uatJdbc.execute("UPDATE pipelines SET name = '$root/old' WHERE id = '$child'")
        val auditBefore = auditRows().size
        val body =
            (mapper.readTree(recorded[1].body) as ObjectNode).apply {
                put("operation_id", fixtures.newRunId())
                put("step_id", 1)
                PromotionEnvelopeV1Helper.signStep(this)
            }

        val (status, answer) = fixtures.pushThrough(relay.url, UAT_KEY, body.toString())

        assertAll(
            {
                assertEquals(
                    PIPELINE_DEPENDENCY_NOT_RELEASED,
                    answer.path("error").path("code").asText(),
                    "the receiver's lookup: $answer",
                )
            },
            { assertTrue(status in HTTP_BAD_REQUEST..HTTP_CLIENT_ERROR_LAST, "a refusal: $status") },
            { assertEquals("0", uatJdbc.scalar("SELECT count(*)::text FROM pipelines WHERE id = '$parent'"), "the parent not saved") },
            { assertEquals(auditBefore, auditRows().size, "no accepted audit row") },
        )
    }

    /**
     * A26 A HISTORY RENAMED BACK (a fixture of the baseline, no message's remedy): on dev the pipeline is released at 3
     * as `old`, the parent released again calling `old` at 3 and its release that pins `new` discarded → the plan is the
     * pipeline (3), then the parent (2); it lands; the parent RUNS on uat and its child run is release 3.
     */
    @Test
    @Order(172)
    fun `A26 - a history renamed back - the pipeline at 3 as old, the parent re-pinned - pipeline then parent, it lands and runs on uat`() {
        val root = "test/w523/a26b"
        val (child, parent) = knownAsOld(root)
        fixtures.pipelineNextAs(checkNotNull(dev), portDev, child, "$root/old", fixtures.calculator("2026-06-03"))
        fixtures.pipelineNext(portDev, devJdbc, "$root/parent", listOf(fixtures.runs("$root/old", 3)))
        chain.discardOn(portDev, devJdbc, "$root/parent", 1)

        val pressed = press(pipelines = listOf("$root/parent"))

        assertSoftly {
            withClue("the run: ${pressed.tree["state"]}") { pressed.tree["state"] shouldBe "completed" }
            withClue("the pipeline, then the parent") {
                pressedIds(pressed) shouldBe
                    listOf(listOf(child to 2, child to 3), listOf(parent to 2))
            }
            withClue("uat still knows the pipeline as old, serving 1") { nameOnUat(child) shouldBe "$root/old@1" }
            withClue("the parent runs on uat; its child run is release 3") {
                fixtures.execute(portUat, uatJdbc, parent) shouldBe "SUCCESS"
                executedVersions(child) shouldBe "3"
            }
        }
    }

    /**
     * A26 THE OPTION THE MESSAGE NAMES, followed — no rename: on dev ANOTHER pipeline (a new id under a name uat does not
     * hold) is released with the content of the pipeline's release 2; the parent is released again calling it and its
     * release that pins `new` discarded → the plan is that pipeline, then the parent; it lands and the parent runs on uat.
     */
    @Test
    @Order(173)
    fun `A26 - the option the message names, followed - another pipeline, a new id, the parent re-pinned - it lands and runs on uat`() {
        val root = "test/w523/a26o"
        val (_, parent) = knownAsOld(root)
        val another = fixtures.pipeline(portDev, devJdbc, "$root/another", fixtures.calculator(KNOWN_AS_NEW_SEED))
        fixtures.pipelineNext(portDev, devJdbc, "$root/parent", listOf(fixtures.runs("$root/another", 1)))
        chain.discardOn(portDev, devJdbc, "$root/parent", 1)

        val pressed = press(pipelines = listOf("$root/parent"))

        assertSoftly {
            withClue("the run: ${pressed.tree["state"]}") { pressed.tree["state"] shouldBe "completed" }
            withClue("that pipeline, then the parent") { pressedIds(pressed) shouldBe listOf(listOf(another to 1), listOf(parent to 2)) }
            withClue("uat knows it under its own name") { nameOnUat(another) shouldBe "$root/another@1" }
            withClue("the parent runs on uat; its child run is the other pipeline's release 1") {
                fixtures.execute(portUat, uatJdbc, parent) shouldBe "SUCCESS"
                executedVersions(another) shouldBe "1"
            }
        }
    }

    /**
     * THE PIN's fixture through dev's real routes: the pipeline released as `<root>/old` at 1 and pressed (uat serves 1 as
     * `old`), renamed `<root>/new` at 2 on dev (not pressed), and a parent `<root>/parent` released calling `new` at 2.
     * The two ids.
     */
    private fun knownAsOld(root: String): Pair<String, String> {
        val child = fixtures.pipeline(portDev, devJdbc, "$root/old", fixtures.calculator("2026-06-01"))
        press(pipelines = listOf("$root/old"))
        fixtures.pipelineNextAs(checkNotNull(dev), portDev, child, "$root/new", fixtures.calculator(KNOWN_AS_NEW_SEED))
        val parent = fixtures.pipeline(portDev, devJdbc, "$root/parent", listOf(fixtures.runs("$root/new", 2)))
        withClue("the start: uat serves 1 as old") { nameOnUat(child) shouldBe "$root/old@1" }
        return child to parent
    }

    /** Each recorded step's (id, number) entries, step by step. */
    private fun pressedIds(pressed: Press): List<List<Pair<String, Int>>> =
        pressed.pushes.map { push -> entries(push).map { it.path("identity").path(0).asText() to it.path("version").asInt() } }

    /** The release numbers uat's executions of the pipeline [id] ran, oldest first. */
    private fun executedVersions(id: String): String =
        uatJdbc.scalar(
            "SELECT coalesce(string_agg(pipeline_version::text, ',' ORDER BY started_at), '') FROM pipeline_executions " +
                "WHERE pipeline_id = '$id'",
        )

    // ------------------------------------------------------------------ E5c: A26, not yet named, a former name, the hidden pipeline

    /**
     * A26 NOT YET NAMED — uat EMPTY of the pipeline; a dependent released AFTER the rename calls `new` at 1. Ticked alone:
     * refused before any push (the floor), R4a's not-yet-named message: with this selection the first release made current
     * would name the pipeline `old`, the pin needs `new`, tick the pipeline as well; no release to discard, no name the
     * target knows. The pipeline and the dependent ticked together: the pipeline's ONE step with 1 and 2, known as `new`,
     * then the dependent; a real call of the dependent on uat runs the pipeline's release 1.
     */
    @Test
    @Order(180)
    fun `A26 - not yet named - a dependent of new at 1 alone is refused, tick the pipeline as well - both ticked land, the call runs 1`() {
        val root = "test/w523/a26n"
        val child = oldThenNew(root)
        val dependent = fixtures.pipeline(portDev, devJdbc, "$root/dep", listOf(fixtures.runs("$root/new", 1)))
        val before = uatTables()
        val alone = refusedBefore(pipelines = listOf("$root/dep"))
        val after = uatTables()

        val both = press(pipelines = listOf("$root/new", "$root/dep"))

        val message = alone.message
        assertAll(
            { assertEquals(PIN_NAME_UNKNOWN, alone.code) },
            {
                assertEquals(
                    listOf("not_yet_named", 1, "$root/old", true),
                    offenderDetails(alone).let { listOf(it["case"], it["travels_to"], it["predicted_name"], it["can_tick"]) },
                )
            },
            { message shouldContain "the first release made current on the promotion target would give it the name '$root/old'" },
            { message shouldContain "the pin needs '$root/new'" },
            { message shouldContain "Tick the pipeline '$root/new' as well." },
            { message shouldNotContain Regex("(?i)discard") },
            { message shouldNotContain Regex("(?i)\\bknows?\\b") },
            { assertEquals(listOf(1, 0), listOf(alone.inventoryReads, alone.pushes.size), "the floor") },
            { assertEquals(before, after, "uat byte-equal") },
            { assertEquals("completed", both.tree["state"]) },
            { assertEquals(listOf(listOf(child to 1, child to 2), listOf(dependent to 1)), pressedIds(both)) },
            { assertEquals("$root/new@2", nameOnUat(child), "known as new") },
            { assertEquals("SUCCESS", fixtures.execute(portUat, uatJdbc, dependent), "the call on uat") },
            { assertEquals("1", executedVersions(child), "it ran release 1") },
        )
    }

    /**
     * A26 NOT YET NAMED, the same message when uat stores the pipeline WITHOUT a pointer. A stored row has a RELEASED
     * version, so the plan sends releases only when the pin is above it: the history is `old` at 1 and 2, renamed `new`
     * at 3, the dependent calling `new` at 2. Refused on the EMPTY target, then — REPOSITORY FIXTURE: no route stores a
     * release without a pointer — dev's rows of release 1 copied to uat under the id, named `old`, the pointer NULL; the
     * dependent ticked again: the same code, the same details and the same message, word for word.
     */
    @Test
    @Order(181)
    fun `A26 - not yet named - the same message word for word when the target stores the pipeline without a pointer`() {
        val root = "test/w523/a26np"
        val child = fixtures.pipeline(portDev, devJdbc, "$root/old", fixtures.calculator("2026-06-01"))
        fixtures.pipelineNext(portDev, devJdbc, "$root/old", fixtures.calculator("2026-06-02"))
        fixtures.pipelineNextAs(checkNotNull(dev), portDev, child, "$root/new", fixtures.calculator("2026-06-03"))
        fixtures.pipeline(portDev, devJdbc, "$root/dep", listOf(fixtures.runs("$root/new", 2)))
        val empty = refusedBefore(pipelines = listOf("$root/dep"))
        seedPointerlessOnUat(child, "$root/old", 1)
        val before = uatTables()

        val pointerless = refusedBefore(pipelines = listOf("$root/dep"))

        assertAll(
            { assertEquals("$root/old@none", nameOnUat(child), "the seeded state: stored, no pointer") },
            { assertEquals(listOf(PIN_NAME_UNKNOWN, PIN_NAME_UNKNOWN), listOf(empty.code, pointerless.code)) },
            { assertEquals("not_yet_named", offenderDetails(empty)["case"]) },
            { assertEquals(offenderDetails(empty), offenderDetails(pointerless), "the same details") },
            { assertEquals(empty.message, pointerless.message, "the same message, word for word") },
            { empty.message shouldContain "travels up to release 2" },
            { empty.message shouldContain "would give it the name '$root/old'" },
            {
                assertEquals(
                    listOf(1, 0, 1, 0),
                    listOf(empty.inventoryReads, empty.pushes.size, pointerless.inventoryReads, pointerless.pushes.size),
                )
            },
            { assertEquals(before, uatTables(), "uat byte-equal") },
        )
    }

    /**
     * A26 A FORMER NAME — the dependent's release 1, made BEFORE the rename, calls `old` at 1; its release 2 calls `new`
     * at 2. Ticked: on the real source `old` resolves to nothing (§0), so planning refuses the tree naming `old`, before
     * any push, with nothing about the target's name. A separate fixture where ANOTHER pipeline has taken `old` on dev:
     * the release-1 tree is that other pipeline's and is planned as such (its step lands, the dependent's pin row names it).
     */
    @Test
    @Order(182)
    fun `A26 - a former name - old resolves to nothing on the source, refused naming old - another pipeline taking old is planned`() {
        val root = "test/w523/a26f"
        formerNameHistory(root)
        val before = uatTables()
        val refused = refusedBefore(pipelines = listOf("$root/dep"))
        val after = uatTables()
        val taken = "test/w523/a26ft"
        val (child, dependent) = formerNameHistory(taken)
        val other = fixtures.pipeline(portDev, devJdbc, "$taken/old", fixtures.calculator("2026-06-09"))

        val planned = press(pipelines = listOf("$taken/dep"))

        val oldPin =
            entries(planned.pushes.last()).single { it.path("version").asInt() == 1 }.path("pins").single {
                it.path("identity").path(0).asText() == other
            }
        assertAll(
            { assertEquals(PIPELINE_DEPENDENCY_NOT_RELEASED, refused.code, "the tree refused: ${refused.message}") },
            { assertEquals(listOf("missing"), offenders(refused).map { it["category"] }, "one offender, the unresolved name") },
            { refused.message shouldContain "pipeline '$root/old' version 1" },
            { refused.message shouldContain "does not resolve on this server" },
            { refused.message shouldNotContain Regex("(?i)target") },
            { assertEquals(listOf(1, 0), listOf(refused.inventoryReads, refused.pushes.size), "the floor") },
            { assertEquals(before, after, "uat byte-equal") },
            { assertEquals("completed", planned.tree["state"], "the other pipeline's tree planned and sent") },
            {
                assertEquals(
                    listOf(listOf(child to 1, child to 2), listOf(other to 1), listOf(dependent to 1, dependent to 2)),
                    pressedIds(planned),
                )
            },
            { assertEquals(other, oldPin.path("identity").path(0).asText(), "the dependent's release 1 pins the other pipeline by its id") },
        )
    }

    /**
     * A26 THE HIDDEN PIPELINE — roots A (calling `new` at 1) and B (calling `new` at 2); the pipeline's source pointer is
     * then parked on a draft, so its row is not listed (R2a). A alone: refused before any push; the message says it would
     * travel up to 1 and first be saved as `old`, and has to travel up to a release that bears `new`; it does not say no
     * selection works, names no other object and requires no discard. A and B: ONE step for the pipeline with 1 and 2
     * before both roots, known as `new`; A's call on uat runs release 1 and B's runs release 2.
     */
    @Test
    @Order(183)
    fun `A26 - the hidden pipeline - root A alone refused, travel up to a release that bears new - A and B land, the calls run 1 and 2`() {
        val root = "test/w523/a26x"
        val child = oldThenNew(root)
        val a = fixtures.pipeline(portDev, devJdbc, "$root/a", listOf(fixtures.runs("$root/new", 1)))
        val b = fixtures.pipeline(portDev, devJdbc, "$root/b", listOf(fixtures.runs("$root/new", 2)))
        // REPOSITORY FIXTURE — no route parks a pointer on a draft: the route writes draft 3, SQL moves the pointer to it.
        chain.draftOn(portDev, devJdbc, "$root/new", fixtures.calculator("2026-06-04"))
        devJdbc.execute("UPDATE pipelines SET current_version = 3 WHERE id = '$child'")
        val (listing, _) = freshPlan()
        val before = uatTables()
        val alone = refusedBefore(pipelines = listOf("$root/a"))
        val after = uatTables()

        val both = press(pipelines = listOf("$root/a", "$root/b"))

        val message = alone.message
        assertAll(
            { assertFalse(listing.pipelines.any { it.name == "$root/new" }, "the pipeline's row is not listed") },
            { assertEquals(PIN_NAME_UNKNOWN, alone.code) },
            { assertEquals(false, offenderDetails(alone)["can_tick"]) },
            { message shouldContain "travels up to release 1" },
            { message shouldContain "would give it the name '$root/old'" },
            { message shouldContain "has to carry the pipeline up to a release that bears '$root/new'" },
            { message shouldNotContain Regex("(?i)no selection") },
            { message shouldNotContain "$root/b" },
            { message shouldNotContain Regex("(?i)discard") },
            { message shouldNotContain Regex("(?i)\\btick") },
            { assertEquals(listOf(1, 0), listOf(alone.inventoryReads, alone.pushes.size), "the floor") },
            { assertEquals(before, after, "uat byte-equal") },
            { assertEquals("completed", both.tree["state"]) },
            { assertEquals(listOf(listOf(child to 1, child to 2), listOf(a to 1), listOf(b to 1)), pressedIds(both)) },
            { assertEquals("$root/new@2", nameOnUat(child), "known as new") },
            {
                assertEquals(
                    listOf("SUCCESS", "1", "SUCCESS", "1,2"),
                    listOf(
                        fixtures.execute(portUat, uatJdbc, a),
                        executedVersions(child),
                        fixtures.execute(portUat, uatJdbc, b),
                        executedVersions(child),
                    ),
                    "A's call runs release 1, B's runs release 2",
                )
            },
        )
    }

    /**
     * A FORMER NAME's history on dev: the pipeline released as `<root>/old` at 1, the dependent `<root>/dep` released
     * calling `old` at 1, the pipeline renamed `<root>/new` at 2, the dependent released again calling `new` at 2. The ids.
     */
    private fun formerNameHistory(root: String): Pair<String, String> {
        val child = fixtures.pipeline(portDev, devJdbc, "$root/old", fixtures.calculator("2026-06-07"))
        val dependent = fixtures.pipeline(portDev, devJdbc, "$root/dep", listOf(fixtures.runs("$root/old", 1)))
        fixtures.pipelineNextAs(checkNotNull(dev), portDev, child, "$root/new", fixtures.calculator("2026-06-08"))
        fixtures.pipelineNext(portDev, devJdbc, "$root/dep", listOf(fixtures.runs("$root/new", 2)))
        return child to dependent
    }

    /**
     * REPOSITORY FIXTURE — no route stores a release without a pointer: dev's index row of the pipeline [id] (named [name]
     * here, its pointer NULL) and its release [version] row, copied to uat under the same id.
     */
    private fun seedPointerlessOnUat(
        id: String,
        name: String,
        version: Int,
    ) {
        val index = mapper.readTree(devJdbc.scalar("SELECT row_to_json(p)::text FROM pipelines p WHERE p.id = '$id'")) as ObjectNode
        insertJson(uatJdbc, "pipelines", index.put("name", name).putNull("current_version"))
        val release =
            devJdbc.scalar("SELECT row_to_json(v)::text FROM pipeline_versions v WHERE v.pipeline_id = '$id' AND v.version = $version")
        insertJson(uatJdbc, "pipeline_versions", mapper.readTree(release) as ObjectNode)
    }

    private fun offenders(refused: RefusedPress): List<Map<*, *>> =
        ((refused.details as Map<*, *>)["offenders"] as List<*>).map { it as Map<*, *> }

    /** The one offender's `details` of a refusal before the run. */
    private fun offenderDetails(refused: RefusedPress): Map<*, *> = offenders(refused).single()["details"] as Map<*, *>

    // ------------------------------------------------------------------ E5d: A26, identity under the guard

    /**
     * A26 IDENTITY UNDER THE GUARD — a parent step from a clean plan: the parent (calling the child at 1, the child served
     * on uat) is ticked with a fresh template, whose step goes first; the relay HOLDS that step's answer while a
     * REPOSITORY FIXTURE makes ANOTHER pipeline id, holding a RELEASED 1, the owner of the child's name on uat; released,
     * the parent's step — the sender's own bytes, planned before the change — is refused by its `pins` row naming both
     * ids: no parent release, no accepted audit row naming it. With the name given back to the intended id, the next
     * press saves the parent.
     */
    @Test
    @Order(190)
    fun `A26 - identity under the guard - the child's name taken by another id after the plan - refused by the pins row, then saved`() {
        val root = "test/w523/a26g"
        val child = servedOnUat("$root/child")
        val parent = fixtures.pipeline(portDev, devJdbc, "$root/parent", listOf(fixtures.runs("$root/child", 1)))
        var owner = ""

        val refused =
            pressChangingUatAfterFirstStep(withFirst(root, Selection(pipelines = listOf("$root/parent")))) {
                owner = nameTakenOnUat(Family.PIPELINE, child)
            }
        // Read null-safe, both presses as values: a press not refused, or refused, is reported below, never thrown here.
        val refusal = (refused.tree["stopped"] as? Map<*, *>)?.get("refusal") as? Map<*, *>
        val auditNamingParent = auditNaming(parent)
        uatJdbc.execute("UPDATE pipelines SET name = '$root/child_other' WHERE id = '$owner'")
        uatJdbc.execute("UPDATE pipelines SET name = '$root/child' WHERE id = '$child'")
        val intended = runCatching { press(pipelines = listOf("$root/parent")) }

        assertAll(
            { assertEquals(listOf("template", "pipeline"), refused.sent.map { it.family }, "the first step, then the parent's") },
            { assertEquals("stopped", refused.tree["state"]) },
            { assertEquals(PIN_IDENTITY_MISMATCH, refusal?.get("code"), "refused by its pins row: $refusal") },
            {
                val details = refusal?.get("details") as? Map<*, *>
                assertEquals(listOf(child, owner), listOf(details?.get("expected_id"), details?.get("found_id")), "naming both")
            },
            { assertEquals(0, auditNamingParent, "no accepted audit row names the parent") },
            {
                val state = intended.getOrNull()?.tree?.get("state")
                assertEquals("completed", state, "the intended id: saved: ${intended.exceptionOrNull()?.message}")
            },
            { assertEquals("$root/parent@1", nameOnUat(parent), "the parent saved") },
        )
    }

    /** A26 — a parent with two children whose SECOND child's name another id takes after the plan: refused whole. */
    @Test
    @Order(191)
    fun `A26 - identity under the guard - a parent with two children, the second's name taken after the plan - refused whole`() {
        val root = "test/w523/a26g2"
        servedOnUat("$root/first")
        val second = servedOnUat("$root/second")
        val parent =
            fixtures.pipeline(
                portDev,
                devJdbc,
                "$root/parent",
                listOf(fixtures.runs("$root/first", 1, "run_first"), fixtures.runs("$root/second", 1, "run_second")),
            )

        val refused =
            pressChangingUatAfterFirstStep(withFirst(root, Selection(pipelines = listOf("$root/parent")))) {
                nameTakenOnUat(Family.PIPELINE, second)
            }

        assertAll(
            { assertEquals(PIN_IDENTITY_MISMATCH, refusalOf(refused)["code"]) },
            { assertEquals(second, (refusalOf(refused)["details"] as Map<*, *>)["expected_id"], "the second row") },
            { assertEquals("0", uatJdbc.scalar("SELECT count(*)::text FROM pipelines WHERE id = '$parent'"), "nothing of the parent") },
            { assertEquals(0, auditNaming(parent)) },
        )
    }

    /**
     * A26 — a dashboard whose SOURCE pipeline's name another id takes after the plan, and one whose CHART's name another
     * id takes after the plan: each refused by its `pins` row, nothing of the dashboard on uat.
     */
    @Test
    @Order(192)
    fun `A26 - identity under the guard - a dashboard's source pipeline, then its chart, taken by another id - each refused`() {
        val root = "test/w523/a26gd"
        val (source, chart) = boardPartsOnUat(root)
        val bySource = fixtures.dashboard(portDev, "$root/by_source", "$root/source", 1, listOf("$root/chart"))
        val byChart = fixtures.dashboard(portDev, "$root/by_chart", "$root/source", 1, listOf("$root/chart"))

        val sourceTaken =
            pressChangingUatAfterFirstStep(withFirst("$root/s", Selection(dashboards = listOf("$root/by_source")))) {
                nameTakenOnUat(Family.PIPELINE, source)
            }
        uatJdbc.execute("UPDATE pipelines SET name = '$root/source_other' WHERE name = '$root/source'")
        uatJdbc.execute("UPDATE pipelines SET name = '$root/source' WHERE id = '$source'")
        val chartTaken =
            pressChangingUatAfterFirstStep(withFirst("$root/c", Selection(dashboards = listOf("$root/by_chart")))) {
                nameTakenOnUat(Family.VISUALIZATION, chart)
            }

        assertAll(
            { assertEquals(listOf("template", "dashboard"), sourceTaken.sent.map { it.family }) },
            {
                assertEquals(
                    listOf(PIN_IDENTITY_MISMATCH, PIN_IDENTITY_MISMATCH),
                    listOf(sourceTaken, chartTaken).map { refusalOf(it)["code"] },
                )
            },
            {
                assertEquals(
                    listOf(source, chart),
                    listOf(sourceTaken, chartTaken).map { (refusalOf(it)["details"] as Map<*, *>)["expected_id"] },
                )
            },
            { assertEquals("0", uatJdbc.scalar("SELECT count(*)::text FROM dashboards WHERE id IN ('$bySource', '$byChart')")) },
        )
    }

    /**
     * A26 — a child release BELOW T whose content differs on uat (uat stores the child at 1 and 2, the same as dev's at 2;
     * its 1 given other content, a REPOSITORY FIXTURE): planning compares only T's hash, so the parent calling the child
     * at 1 is sent, and the receiver refuses it with `pipeline.import.version_conflict`; the parent is not saved.
     */
    @Test
    @Order(193)
    fun `A26 - identity under the guard - a child release below T whose content differs on uat - version_conflict, parent not saved`() {
        val root = "test/w523/a26gb"
        val child = fixtures.pipeline(portDev, devJdbc, "$root/child", fixtures.calculator("2026-06-14"))
        fixtures.pipelineNext(portDev, devJdbc, "$root/child", fixtures.calculator("2026-06-15"))
        press(pipelines = listOf("$root/child"))
        uatJdbc.execute(
            "UPDATE pipeline_versions SET body_hash = '$OTHER_HASH', body_json = jsonb_set(body_json, '{description}', " +
                "'\"other content on uat\"') WHERE pipeline_id = '$child' AND version = 1",
        )
        val parent = fixtures.pipeline(portDev, devJdbc, "$root/parent", listOf(fixtures.runs("$root/child", 1)))
        val before = uatTables()

        val pressed = pressRefusedLate(pipelines = listOf("$root/parent"))

        assertAll(
            { assertEquals(listOf(Sent("pipeline", listOf("$root/parent" to 1))), pressed.sent, "planning let it through") },
            { assertEquals(PIPELINE_CONFLICT, refusalOf(pressed)["code"]) },
            { assertEquals("0", uatJdbc.scalar("SELECT count(*)::text FROM pipelines WHERE id = '$parent'")) },
            { assertEquals(before, uatTables(), "uat byte-equal") },
        )
    }

    /**
     * A26 — a dashboard pinning chart 2 while both servers store the same chart 5 and differ at 2 (uat's 2 given other
     * content, a REPOSITORY FIXTURE): `visualization.version.conflict`, never the pipeline's code; uat byte-equal (the
     * dashboard and the audit rows as before).
     */
    @Test
    @Order(194)
    fun `A26 - identity under the guard - a dashboard pinning chart 2, both servers at chart 5, differing at 2 - the chart's conflict`() {
        val root = "test/w523/a26gc"
        chartWithReleases("$root/chart", CHART_FIVE)
        fixtures.template(portDev, "$root/read.sql")
        fixtures.pipeline(portDev, devJdbc, "$root/source", listOf(fixtures.reader(DATASOURCE, "$root/read.sql", 1)))
        press(pipelines = listOf("$root/source"), visualizations = listOf("$root/chart"))
        otherContentOnUat(Family.VISUALIZATION, "$root/chart", 2)
        fixtures.dashboard(portDev, "$root/dash", "$root/source", 1, listOf("$root/chart"), chartVersion = 2)
        val before = uatTables()

        val pressed = press(dashboards = listOf("$root/dash"))

        assertAll(
            { assertEquals(listOf(Sent("dashboard", listOf("$root/dash" to 1))), pressed.sent) },
            { assertEquals("visualization.version.conflict", refusalOf(pressed)["code"]) },
            { assertEquals(before, uatTables(), "uat byte-equal: the dashboard and the audit rows as before") },
        )
    }

    /**
     * A26 — a dashboard whose pinned SET release differs on uat, and a chart whose pinned TEMPLATE release differs on uat
     * (each stored on uat at 1 and 2, its 1 given other content, a REPOSITORY FIXTURE; each pinned at 1): each refused
     * with its own family's conflict, `parameter.version.conflict` and `template.version.conflict`; uat byte-equal.
     */
    @Test
    @Order(195)
    fun `A26 - identity under the guard - a pinned set release and a pinned template release differ on uat - each family's conflict`() {
        val root = "test/w523/a26gs"
        fixtures.set(portDev, devJdbc, "$root/filters")
        fixtures.setNext(portDev, devJdbc, "$root/filters", "APAC")
        fixtures.template(portDev, "$root/read.sql")
        fixtures.pipeline(portDev, devJdbc, "$root/source", listOf(fixtures.reader(DATASOURCE, "$root/read.sql", 1)))
        fixtures.visualization(portDev, devJdbc, "$root/chart")
        fixtures.shapeTemplate(portDev, "$root/shape.jsonata", "amount")
        fixtures.shapeTemplate(portDev, "$root/shape.jsonata", "amount * 2")
        press(
            templates = listOf("$root/shape.jsonata"),
            sets = listOf("$root/filters"),
            pipelines = listOf("$root/source"),
            visualizations = listOf("$root/chart"),
        )
        otherContentOnUat(Family.PARAMETER_SET, "$root/filters", 1)
        otherContentOnUat(Family.TEMPLATE, "$root/shape.jsonata", 1)
        fixtures.dashboard(portDev, "$root/dash", "$root/source", 1, listOf("$root/chart"), set = "$root/filters")
        fixtures.chartOverShape(portDev, devJdbc, "$root/shaped", "$root/shape.jsonata", 1)
        val before = uatTables()

        val bySet = press(dashboards = listOf("$root/dash"))
        val byTemplate = press(visualizations = listOf("$root/shaped"))

        assertAll(
            { assertEquals(listOf(Sent("dashboard", listOf("$root/dash" to 1))), bySet.sent) },
            { assertEquals("parameter.version.conflict", refusalOf(bySet)["code"]) },
            { assertEquals(listOf(Sent("visualization", listOf("$root/shaped" to 1))), byTemplate.sent) },
            { assertEquals(TEMPLATE_CONFLICT, refusalOf(byTemplate)["code"]) },
            { assertEquals(before, uatTables(), "uat byte-equal") },
        )
    }

    // ------------------------------------------------------------------ r9 §C: a step that fails on the SOURCE

    /**
     * #523 r9 §C (D2, R5–R6) — a planned step whose body cannot be built on the SOURCE once the run started is the run's
     * stopped step, `source_failed`, and never a refusal that loses what was applied. Three ordered steps: the template
     * `first.sql` (rank 1), the pipeline `a_gone` (its one RELEASED version, pinned by nothing) and the pipeline
     * `b_reader`, which pins `first.sql` at 1. The relay HOLDS the first step's answer (the receiver has saved it); while
     * it is held, `a_gone`'s release 1 is DISCARDED on dev through the supported discard verb and read back DISCARDED;
     * then the answer is released. The held run and the rendered page show exactly: applied `first.sql` 1; stopped
     * `a_gone` 1, `source_failed`, the pipeline family's not-found code and the no-request sentence; not attempted
     * `b_reader` 1 — and the relay saw ONE push. The next press of `b_reader` (still promotable) reads a fresh inventory,
     * plans against the first save and sends `b_reader` alone, its `pins` row naming `first.sql` at 1, never resending it.
     */
    @Test
    @Order(196)
    fun `r9 C - a later step discarded on the source while the first answer is held - stopped source_failed, then sent alone`() {
        val root = "test/w523/r9c"
        val first = "$root/first.sql"
        val gone = "$root/a_gone"
        val reader = "$root/b_reader"
        fixtures.template(portDev, first)
        val goneId = fixtures.pipeline(portDev, devJdbc, gone)
        fixtures.pipeline(portDev, devJdbc, reader, listOf(fixtures.reader(DATASOURCE, first, 1)))
        var discarded = ""
        val pressed =
            pagePressChangingDevAfterFirstStep(listOf("template" to first, "name" to gone, "name" to reader)) {
                chain.discardOn(portDev, devJdbc, gone, 1)
                discarded = devJdbc.scalar("SELECT status FROM pipeline_versions WHERE pipeline_id = '$goneId' AND version = 1")
            }
        val tree = checkNotNull(pressed.tree) { "the session held no run: ${pressed.block}" }
        val stopped = tree["stopped"] as Map<*, *>
        val sourceError = stopped["source_error"] as? Map<*, *>
        val firstOnUat = fixtures.storedRow(fixtures.inventory(portUat, UAT_KEY), "templates", first)
        val page = unescape(pressed.block)
        val next = press(pipelines = listOf(reader))
        val nextEntry = next.pushes.singleOrNull()?.let { entries(it).single() }
        println("event=r9c.tree $tree\nevent=r9c.next ${next.sent} pins=${nextEntry?.path("pins")}")

        assertAll(
            { assertEquals("DISCARDED", discarded, "the discard completed before the answer was released") },
            { assertEquals("stopped", tree["state"]) },
            { assertEquals(listOf(3, 3, 1, 2), numbers(tree), "planned steps, releases, applied, remaining") },
            { assertEquals(listOf(first), appliedObjects(tree).map { it["name"] }, "applied: first.sql") },
            { assertEquals(listOf(Triple(first, 1, "added")), outcomes(tree), "first.sql 1 added") },
            { assertEquals(listOf("pipeline", "source_failed"), listOf(stopped["family"], stopped["kind"]), "stopped: $stopped") },
            {
                val objects = (stopped["objects"] as List<*>).map { it as Map<*, *> }.map { listOf(it["id"], it["name"], it["versions"]) }
                assertEquals(listOf(listOf(goneId, gone, listOf(1))), objects, "a_gone at 1")
            },
            { assertEquals(PIPELINE_NOT_FOUND, sourceError?.get("code"), "the pipeline family's not-found: $sourceError") },
            { assertTrue((sourceError?.get("message") as? String).orEmpty().contains("$gone@1"), "the message names the release") },
            { assertFalse(stopped.containsKey("refusal") || stopped.containsKey("reason"), "no remote member: $stopped") },
            { assertEquals(listOf(listOf(reader)), notAttempted(tree), "b_reader not attempted") },
            {
                val pushed = pressed.recorded.filter { it.isPush }.map(::sentOf)
                assertEquals(listOf(Sent("template", listOf(first to 1))), pushed, "ONE push: none for a_gone or b_reader")
            },
            { assertEquals(1, firstOnUat?.path("version")?.asInt(), "uat kept first.sql 1: $firstOnUat") },
            { listOf("""data-kind="source_failed"""", "<code>$PIPELINE_NOT_FOUND</code>").forEach { pressed.block shouldContain it } },
            { page shouldContain SOURCE_FAILED_LINE },
            {
                val blocks = STEP_BLOCK.findAll(pressed.block).map { it.groupValues[1] }.toList()
                assertEquals(listOf("applied", "stopped", "not-attempted"), blocks, "the page's three step blocks")
            },
            { assertEquals(listOf(first, gone, reader), PATH.findAll(page).map { it.groupValues[1] }.toList(), "the steps' objects") },
            { assertEquals(1, next.inventoryReads, "the next press read a fresh inventory") },
            { assertEquals("completed", next.tree["state"]) },
            { assertEquals(listOf(Sent("pipeline", listOf(reader to 1))), next.sent, "b_reader alone, first.sql not resent") },
            {
                val pin = nextEntry?.path("pins")?.singleOrNull()
                val named = listOf(pin?.path("family")?.asText(), pin?.path("identity")?.path(0)?.asText(), pin?.path("version")?.asInt())
                assertEquals(listOf("template", first, 1), named, "b_reader's pins row: first.sql at 1")
            },
        )
    }

    /**
     * r9 §C — a PAGE press of [form] whose FIRST step's answer the relay holds (the receiver has answered) while [between]
     * changes dev; the press must still be running when [between] ends; then released. The latch is released in a
     * `finally` and awaited at most 30 s.
     */
    private fun pagePressChangingDevAfterFirstStep(
        form: List<Pair<String, String>>,
        between: () -> Unit,
    ): PagePress {
        val release = CountDownLatch(1)
        val held = CountDownLatch(1)
        relay.held = held
        relay.hold = release
        try {
            val running = CompletableFuture.supplyAsync { pagePress(form) }
            check(held.await(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)) { "the first step's answer never reached the relay" }
            relay.hold = null
            between()
            check(!running.isDone) { "the press answered before the held answer was released" }
            release.countDown()
            return running.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
        } finally {
            relay.hold = null
            relay.held = null
            release.countDown()
        }
    }

    /** The pipeline [name] released on dev at 1 and pressed: uat serves it at 1. Its id. */
    private fun servedOnUat(name: String): String {
        val id = fixtures.pipeline(portDev, devJdbc, name, fixtures.calculator("2026-06-13"))
        press(pipelines = listOf(name))
        return id
    }

    /** A dashboard's parts on dev and uat: its source (reading through a template) and a chart, pressed. Their ids. */
    private fun boardPartsOnUat(root: String): Pair<String, String> {
        fixtures.template(portDev, "$root/read.sql")
        val source = fixtures.pipeline(portDev, devJdbc, "$root/source", listOf(fixtures.reader(DATASOURCE, "$root/read.sql", 1)))
        val chart = fixtures.visualization(portDev, devJdbc, "$root/chart")
        press(pipelines = listOf("$root/source"), visualizations = listOf("$root/chart"))
        return source to chart
    }

    /** [selection] with a fresh template `<root>/first.sql` ticked too: its step goes first (templates rank first). */
    private fun withFirst(
        root: String,
        selection: Selection,
    ): Selection {
        fixtures.template(portDev, "$root/first.sql")
        return selection.copy(templates = selection.templates + "$root/first.sql")
    }

    /**
     * A press of [selection] whose FIRST step's answer the relay holds (the receiver has answered) while [between] changes
     * uat; then released: every later step is the sender's own bytes from the plan made before the change. The latch is
     * released in a `finally` and awaited at most 30 s.
     */
    private fun pressChangingUatAfterFirstStep(
        selection: Selection,
        between: () -> Unit,
    ): Press {
        val release = CountDownLatch(1)
        val held = CountDownLatch(1)
        relay.held = held
        relay.hold = release
        try {
            val running = CompletableFuture.supplyAsync { press(selection) }
            check(held.await(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)) { "the first step's answer never reached the relay" }
            relay.hold = null
            between()
            release.countDown()
            return running.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
        } finally {
            relay.hold = null
            relay.held = null
            release.countDown()
        }
    }

    /**
     * REPOSITORY FIXTURE — the name of uat's object [id] of [family] moved to ANOTHER id holding a RELEASED 1: the object
     * renamed by SQL (`<name>_moved`), then its index row and release-1 row copied under a new id and the freed name.
     * The other id.
     */
    private fun nameTakenOnUat(
        family: Family,
        id: String,
    ): String {
        val index = mapper.readTree(uatJdbc.scalar("SELECT row_to_json(o)::text FROM ${family.table} o WHERE o.id = '$id'")) as ObjectNode
        val name = index.path("name").asText()
        uatJdbc.execute("UPDATE ${family.table} SET name = '${name}_moved' WHERE id = '$id'")
        val other = UUID.randomUUID().toString()
        insertJson(uatJdbc, family.table, index.put("id", other).put("current_version", 1))
        val release =
            uatJdbc.scalar("SELECT row_to_json(v)::text FROM ${family.versions} v WHERE v.${family.fk} = '$id' AND v.version = 1")
        insertJson(uatJdbc, family.versions, (mapper.readTree(release) as ObjectNode).put(family.fk, other))
        return other
    }

    /** REPOSITORY FIXTURE — uat's release [version] of [family]'s [name] given other content: another hash. */
    private fun otherContentOnUat(
        family: Family,
        name: String,
        version: Int,
    ) = uatJdbc.execute(
        "UPDATE ${family.versions} SET body_hash = '$OTHER_HASH' WHERE version = $version AND ${family.fk} = " +
            "(SELECT id FROM ${family.table} WHERE ${family.key} = '$name')",
    )

    /** The stopped step's refusal of a run (code, message, details). */
    private fun refusalOf(pressed: Press): Map<*, *> = (pressed.tree["stopped"] as Map<*, *>)["refusal"] as Map<*, *>

    /** uat's accepted audit rows that name the object [id]. */
    private fun auditNaming(id: String): Int =
        auditRows().count { row -> row.path("objects").any { it.path("identity").path(0).asText() == id } }

    // ------------------------------------------------------------------ E3's helpers

    /** `planned_steps`, `planned_releases`, the applied steps and `remaining_steps` of a run's tree. */
    private fun numbers(tree: Map<String, Any?>): List<Int> =
        listOf(
            tree["planned_steps"] as Int,
            tree["planned_releases"] as Int,
            (tree["applied"] as List<*>).size,
            tree["remaining_steps"] as Int,
        )

    /** The names of each not-attempted step's objects, step by step. */
    private fun notAttempted(tree: Map<String, Any?>): List<List<Any?>> =
        (tree["not_attempted"] as List<*>).map { step -> ((step as Map<*, *>)["objects"] as List<*>).map { (it as Map<*, *>)["name"] } }

    /**
     * One object on uat as bytes: its version rows, its index row with the pointer, and the count of the accepted audit
     * rows that name it (a lower step's own audit row names other objects).
     */
    private fun objectOnUat(name: String): String {
        val id = uatJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$name'")
        val versionRows =
            uatJdbc.scalar(
                "SELECT coalesce(string_agg(v::text, '|' ORDER BY v.version), '') FROM pipeline_versions v WHERE v.pipeline_id = '$id'",
            )
        val audited = auditRows().count { row -> row.path("objects").any { it.path("identity").path(0).asText() == id } }
        return versionRows + "#" + registryRow(uatJdbc, name) + "#" + audited
    }

    /**
     * REPOSITORY FIXTURE — a receiver has no discard route (authoring off): dev's release [version] of [name] is copied to
     * uat's `pipeline_versions` as a DISCARDED row, every other column as dev stores it (the record's DISCARDED 4).
     */
    private fun discardedOnUat(
        name: String,
        version: Int,
    ) {
        val row =
            mapper.readTree(
                devJdbc.scalar(
                    "SELECT row_to_json(v)::text FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id " +
                        "WHERE p.name = '$name' AND v.version = $version",
                ),
            ) as ObjectNode
        insertJson(uatJdbc, "pipeline_versions", row.put("status", "DISCARDED").put("discarded_at", "2026-12-02T00:00:00Z"))
    }

    /** REPOSITORY FIXTURE — A10's fix: the DISCARDED row purged on uat, which no route on a receiver does. */
    private fun purgeDiscardedOnUat(
        name: String,
        version: Int,
    ) = uatJdbc.execute(
        "DELETE FROM pipeline_versions WHERE status = 'DISCARDED' AND version = $version " +
            "AND pipeline_id = (SELECT id FROM pipelines WHERE name = '$name')",
    )

    /**
     * A page press on [on] of the pipeline [name] while [hold] keeps uat's workspace row: FIRST a uat backend is seen
     * waiting on the row (the request reached the receiver's guard; a press that never reached uat fails here and cannot
     * pass as "nobody waits"), then the press is awaited — it answers by itself after dev-short's 2 s.
     */
    private fun heldPress(
        on: Server,
        name: String,
        hold: GuardHold,
    ): PagePress {
        val press = CompletableFuture.supplyAsync { pagePress(listOf("name" to name), on) }
        awaitUntil("a uat backend waits on the held row") {
            check(!press.isDone) { "the press answered before any backend waited on the held row" }
            waiters(hold.pid) >= 1
        }
        return press.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
    }

    /**
     * The next press of [name] on [on], which plans from a fresh inventory (the page's listing is the 60 s cache, and the
     * redirect's page load refilled it while the receiver still waited): refused before any push, its one offender's
     * category and `target_version`.
     */
    private fun notNewer(
        on: Server,
        name: String,
    ): List<Any?> {
        val mark = on.relay.mark()
        val refused = runCatching { on.sender.promote(pipelines = listOf(name)) }.exceptionOrNull()
        check(refused is Refused) { "the press of $name was not refused: $refused" }
        check(on.relay.pushes(mark).isEmpty()) { "the refused press pushed" }
        val offender = ((refused.details as Map<*, *>)["offenders"] as List<*>).single() as Map<*, *>
        return listOf(offender["category"], offender["target_version"])
    }

    /** R6 on the run and on the page: `unknown`, `no_answer`, the two sentences, never "cannot be delivered". */
    private fun assertUnknownPress(pressed: PagePress) {
        val stopped = checkNotNull(pressed.tree)["stopped"] as Map<*, *>
        val page = unescape(pressed.block)
        assertAll(
            { assertEquals(listOf("unknown", "no_answer"), listOf(stopped["kind"], stopped["reason"]), "the wait ended: $stopped") },
            { pressed.block shouldContain """data-kind="unknown"""" },
            { page shouldContain R6_UNKNOWN },
            { page shouldContain R6_UNKNOWN_EXTRA },
            { page shouldNotContain "cannot be delivered" },
        )
    }

    /**
     * Runs [press] with the relay holding the FIRST push's answer (the receiver has answered) until the run budget has
     * passed: the budget opened when planning ended, before that push was sent, so it has passed once the test's own clock
     * reads the moment the answer was held plus the budget. The latch is released in a `finally`, at most 30 s.
     */
    private fun <T> pastTheBudget(press: () -> T): T {
        val release = CountDownLatch(1)
        val held = CountDownLatch(1)
        relay.held = held
        relay.hold = release
        try {
            val running = CompletableFuture.supplyAsync(press)
            check(held.await(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)) { "the first step's answer never reached the relay" }
            val budgetEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(SMALLEST_BUDGET_SECONDS.toLong())
            while (System.nanoTime() < budgetEnd) LockSupport.parkNanos(budgetEnd - System.nanoTime())
            release.countDown()
            return running.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
        } finally {
            relay.hold = null
            relay.held = null
            release.countDown()
        }
    }

    /** At most 30 s for [condition], read every 25 ms; [what] names it when it never holds. */
    private fun awaitUntil(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HOLD_BOUND_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "not within $HOLD_BOUND_SECONDS s: $what" }
            Thread.sleep(PROBE_INTERVAL_MS)
        }
    }

    /** REPOSITORY FIXTURE — a promoter member of dev's workspace, as `PromotionSenderIntegrationTest.seedMembers` makes one. */
    private fun seedPromoterOnDev() {
        devJdbc.execute(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$PROMOTER_ID', '$PROMOTER_EMAIL', 'promoter', 'test', '$PROMOTER_EMAIL', TRUE, FALSE) ON CONFLICT DO NOTHING",
        )
        devJdbc.execute(
            "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$PROMOTER_ID', 'promoter') " +
                "ON CONFLICT DO NOTHING",
        )
    }

    /** One family's REST list as the promoter: the names on it (the lens's surface, `PromoterLensSweepTest`'s read). */
    private fun promoterNames(
        port: Int,
        route: String,
    ): List<String> {
        val body =
            given()
                .port(port)
                .asSession(E2eSession.jwt(SECRET, PROMOTER_ID, PROMOTER_EMAIL, workspace = WORKSPACE))
                .get("$route?limit=200")
        withClue("$route as the promoter: ${body.asString().take(EXCERPT)}") { body.statusCode shouldBe HTTP_OK }
        return mapper
            .readTree(body.asString())
            .path("data")
            .path("items")
            .map { it.path("name").asText() }
    }

    /** One sender and the relay it presses through. */
    internal class Server(
        val context: ConfigurableApplicationContext,
        val relay: PromotionRecordingRelay,
    ) {
        val port: Int get() = portOf(context)
        val sender: Sender get() = Sender(context)
    }

    private fun devServer() = Server(checkNotNull(dev), relay)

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
        on: Server = devServer(),
    ): Press {
        val mark = on.relay.mark()
        val tree =
            try {
                on.sender.promote(templates, pipelines, sets, visualizations, dashboards)
            } catch (e: Refused) {
                throw AssertionError("the press was refused: ${e.message}", e)
            }
        val pushes = on.relay.pushes(mark)
        return Press(tree, pushes.map(::sentOf), pushes, on.relay.inventoryReads(mark))
    }

    /** A press whose run the target stops: a run like any other (the stop is in its tree), never a throw. */
    private fun pressRefusedLate(pipelines: List<String>): Press = press(pipelines = pipelines)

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
        val family = body.path("family").asText()
        val list = body.path("entries").toList()
        return Sent(family, list.map { nameOf(it) to it.path("version").asInt() })
    }

    private fun entries(push: PromotionRecordingRelay.Exchange): List<JsonNode> = mapper.readTree(push.body).path("entries").toList()

    /** An entry's name: read from payload.name, payload.id, or identity[0]. */
    private fun nameOf(entry: JsonNode): String {
        val payload = entry.path("payload")
        return payload.path("name").asText().ifEmpty {
            payload.path("id").asText().ifEmpty { entry.path("identity").path(0).asText() }
        }
    }

    private fun runIdOf(push: PromotionRecordingRelay.Exchange): String = mapper.readTree(push.body).path("operation_id").asText()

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
                    (it["result"] ?: it["outcome"]) as String,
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
    private fun <T> withGuardHeldOnUat(body: (waitFor: (Int, List<CompletableFuture<*>>) -> Unit) -> T): T =
        holdGuardOnUat().use { hold ->
            body { count, sends ->
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HOLD_BOUND_SECONDS)
                while (waiters(hold.pid) < count) {
                    check(
                        sends.none { it.isDone },
                    ) { "a press answered without waiting on the held row: ${sends.filter { it.isDone }.map { it.join() }}" }
                    check(System.nanoTime() < deadline) { "fewer than $count backends ever waited on the held row" }
                    Thread.sleep(PROBE_INTERVAL_MS)
                }
            }
        }

    /** uat's workspace row held on the test's own connection ([pid] is its backend); [close] releases it, once. */
    class GuardHold(
        private val holder: Connection,
        val pid: Int,
    ) : AutoCloseable {
        override fun close() {
            if (holder.isClosed) return
            holder.rollback()
            holder.close()
        }
    }

    /** Takes the hold of `PromotionTwoDeploymentE2eTest` Order 46 on uat; the caller releases it with `use` (a `finally`). */
    private fun holdGuardOnUat(): GuardHold {
        val holder: Connection = DriverManager.getConnection(dbUat.jdbcUrl, dbUat.username, dbUat.password)
        try {
            holder.autoCommit = false
            holder.prepareStatement("SELECT id FROM workspaces WHERE id = ?::uuid FOR NO KEY UPDATE").use { ps ->
                ps.setString(1, WORKSPACE_ID.toString())
                ps.execute()
            }
            val pid =
                holder.createStatement().use { statement ->
                    statement.executeQuery("SELECT pg_backend_pid()").use {
                        it.next()
                        it.getInt(1)
                    }
                }
            return GuardHold(holder, pid)
        } catch (failed: java.sql.SQLException) {
            holder.close()
            throw failed
        }
    }

    private fun waiters(pid: Int): Int =
        uatJdbc
            .scalar(
                "WITH RECURSIVE waiting(pid) AS (SELECT a.pid FROM pg_stat_activity a WHERE $pid = ANY(pg_blocking_pids(a.pid)) " +
                    "UNION SELECT a.pid FROM pg_stat_activity a JOIN waiting w ON w.pid = ANY(pg_blocking_pids(a.pid))) " +
                    "SELECT count(*)::text FROM waiting",
            ).toInt()

    // ------------------------------------------------------------------ E2's fixtures

    /** A two-pipeline group's names (`a`, `b`) and, once made, dev's ids of them. */
    data class Group(
        val a: String,
        val b: String,
        val aId: String = "",
        val bId: String = "",
    )

    private fun names7(case: String) = Group("test/w523/$case/a", "test/w523/$case/b")

    /** The record's group made by three real releases on dev: B1 (free), A1 runs B1, B2 runs A1 (plus [lastNodes]' rest). */
    private fun groupOn(
        g: Group,
        lastNodes: () -> List<Map<String, Any?>> = { listOf(fixtures.runs(g.a, 1)) },
    ): Group {
        val bId = fixtures.pipeline(portDev, devJdbc, g.b, fixtures.calculator("2026-07-21"))
        val aId = fixtures.pipeline(portDev, devJdbc, g.a, listOf(fixtures.runs(g.b, 1)))
        fixtures.pipelineNext(portDev, devJdbc, g.b, lastNodes())
        return g.copy(aId = aId, bId = bId)
    }

    private fun group(case: String): Group = groupOn(names7(case))

    /**
     * R7.4's history on dev through its real routes, B's rename seeded (#1158): B released as `old` at 1 and renamed
     * `new` at 2, A1 calling `new` at 1, B3 (still `new`) calling A1 plus [lastExtra]. The two ids (A's, B's) as
     * [Group.a] and [Group.b].
     */
    private fun renamedGroup(
        root: String,
        lastExtra: List<Map<String, Any?>> = emptyList(),
    ): Group {
        val b = fixtures.pipeline(portDev, devJdbc, "$root/old", fixtures.calculator("2026-07-31"))
        fixtures.pipelineNextAs(checkNotNull(dev), portDev, b, "$root/new", fixtures.calculator("2026-07-30"))
        val a = fixtures.pipeline(portDev, devJdbc, "$root/a", listOf(fixtures.runs("$root/new", 1)))
        fixtures.pipelineNextAs(checkNotNull(dev), portDev, b, "$root/new", listOf(fixtures.runs("$root/a", 1)) + lastExtra)
        return Group(a, b)
    }

    /**
     * The record's `c`: a template released on dev at 1 and 2, and SEEDED on uat (a repository fixture: no route writes on
     * a receiver) with dev's rows, its release 1 then given OTHER content (body and hash) — uat stores `c` up to 2, the
     * same as dev's at 2, different at 1.
     */
    private fun templateWithOtherContentOnUat(c: String) {
        fixtures.template(portDev, c, "SELECT 1 AS n")
        fixtures.templateNext(portDev, c, "SELECT 2 AS n")
        seedTemplateOnUat(c)
        uatJdbc.execute(
            "UPDATE template_versions SET body = 'SELECT 9 AS n', body_hash = '$OTHER_HASH' WHERE version = 1 AND template_id = " +
                "(SELECT id FROM templates WHERE name = '$c')",
        )
    }

    /** REPOSITORY FIXTURE — the save rules refuse a template importing its own later release: [lib]'s RELEASED 1 imports its 2. */
    private fun plantOwnImport(lib: String) {
        devJdbc.execute(
            "UPDATE template_versions SET imports_json = " +
                "jsonb_build_array(jsonb_build_object('id', '$lib', 'version', 2, 'alias', 'lib')) WHERE version = 1 AND template_id = " +
                "(SELECT id FROM templates WHERE name = '$lib')",
        )
    }

    /** A late refusal as A7 asserts it: neither object on uat, uat byte-equal, the ONE stopped step naming both. */
    private fun assertLateRefusal(
        press: Press,
        g: Group,
        before: Map<String, String>,
    ) {
        assertSoftly {
            withClue("ONE push, the group's, refused inside the save: ${press.pushes.map { it.answer }}") {
                press.sent shouldBe listOf(Sent("pipeline", listOf(g.b to 1, g.a to 1, g.b to 2)))
                press.pushes.single().status shouldBe HTTP_CONFLICT
                mapper
                    .readTree(press.pushes.single().answer)
                    .path("error")
                    .path("code")
                    .asText() shouldBe TEMPLATE_CONFLICT
            }
            withClue("the result: ${press.tree}") {
                press.tree["state"] shouldBe "stopped"
                stoppedIds(press.tree) shouldContainExactlyInAnyOrder listOf(g.aId, g.bId)
            }
            withClue("neither A nor B on uat") {
                uatJdbc.scalar("SELECT count(*)::text FROM pipelines WHERE id IN ('${g.aId}', '${g.bId}')") shouldBe "0"
            }
            withClue("uat's tables byte-equal (no accepted audit row)") { uatTables() shouldBe before }
        }
    }

    private fun stoppedIds(tree: Map<String, Any?>): List<Any?> =
        ((tree["stopped"] as Map<*, *>)["objects"] as List<*>).map {
            (it as Map<*, *>)["id"]
        }

    /** The RELEASED-or-not version numbers [name] of [family] stores (empty when it stores none). */
    private fun storedVersions(
        jdbc: Jdbc,
        family: Family,
        name: String,
    ): List<Int> =
        jdbc
            .scalar(
                "SELECT coalesce(string_agg(v.version::text, ',' ORDER BY v.version), '') FROM ${family.versions} v " +
                    "JOIN ${family.table} o ON o.id = v.${family.fk} WHERE o.${family.key} = '$name'",
            ).split(',')
            .filter { it.isNotEmpty() }
            .map { it.toInt() }

    /** uat's object, version and audit tables, each read whole in byte order. */
    private fun uatTables(): Map<String, String> =
        UAT_TABLES.associateWith { table ->
            uatJdbc.scalar(
                "SELECT count(*) || ':' || coalesce(md5(string_agg(t::text, '|' ORDER BY t::text COLLATE \"C\")), '') FROM $table t",
            )
        }

    // ------------------------------------------------------------------ a press refused before the run, by the service and by the page

    /** A refusal before the first push as the service threw it, with the relay's record of the press. */
    class RefusedPress(
        val code: String,
        val details: Any?,
        val message: String,
        val inventoryReads: Int,
        val pushes: List<PromotionRecordingRelay.Exchange>,
    )

    /**
     * A press the service must refuse before the run; a run is a failure. With [requireRefusal] false the press is read as
     * a value instead: a run answers code `""` with the run's tree as `details`, any other exception code `""` with its
     * text as `message` — so a case that asserts the refusal by itself (A8) still reaches every assertion.
     */
    private fun refusedBefore(
        templates: List<String> = emptyList(),
        pipelines: List<String> = emptyList(),
        requireRefusal: Boolean = true,
        dashboards: List<String> = emptyList(),
    ): RefusedPress {
        val mark = relay.mark()
        val refused =
            try {
                val tree = dev().promote(templates = templates, pipelines = pipelines, dashboards = dashboards)
                if (requireRefusal) throw AssertionError("the press ran; a refusal before the run was expected: $tree")
                return RefusedPress("", tree, "", relay.inventoryReads(mark), relay.pushes(mark))
            } catch (e: Refused) {
                e
            } catch (e: IllegalStateException) {
                if (requireRefusal) throw e
                return RefusedPress("", null, e.toString(), relay.inventoryReads(mark), relay.pushes(mark))
            }
        return RefusedPress(refused.code, refused.details, refused.cause?.message.orEmpty(), relay.inventoryReads(mark), relay.pushes(mark))
    }

    /** A press through the page as a user makes it, and the held block the redirect shows. */
    @Suppress("LongParameterList") // what one page press shows: the page, the session's held run and four relay counts
    class PagePress(
        val location: String,
        val block: String,
        val inventoryReads: Int,
        val pushes: Int,
        /** The run the session held for the redirect (§C's tree), read before the redirect took it; null for a refusal. */
        val tree: Map<String, Any?>? = null,
        /** The relay's record of the press itself, read when the POST answered: nothing after it is the press's. */
        val recorded: List<PromotionRecordingRelay.Exchange> = emptyList(),
        /** Inventory GETs of a reload made BEFORE the press, while the cache held the first load's answer: the floor. */
        val cachedReads: Int = 0,
        /** Inventory GETs of the redirect's page load, the first after the press's exit. */
        val followReads: Int = 0,
    ) {
        val state: String get() =
            STATE
                .find(block)
                ?.groupValues
                ?.get(1)
                .orEmpty()
        val code: String get() =
            CODE
                .find(block)
                ?.groupValues
                ?.get(1)
                .orEmpty()

        /** The refusal's message as the held block renders it (`th:text`, its entities read back). */
        val message: String get() =
            unescape(
                MESSAGE
                    .find(block)
                    ?.groupValues
                    ?.get(1)
                    .orEmpty(),
            )
    }

    /**
     * The page's press as the admin, in one session: the page is read first (D12 — the press is made from the page), the
     * relay is marked, the form is POSTed, the relay's counts are read BEFORE the redirect is followed, then the redirect
     * is followed with the servlet's cookie and the held result block is cut out.
     */
    private fun pagePress(
        form: List<Pair<String, String>>,
        on: Server = devServer(),
        beforePost: () -> Unit = {},
        /** False: an answer that is not a redirect is read as a value (location `""`, block `status=<code>`), not a failure. */
        requireRedirect: Boolean = true,
    ): PagePress {
        fixtures.page(on.port, "/promotion", emptyList())
        val warm = on.relay.mark()
        fixtures.page(on.port, "/promotion", emptyList())
        val cachedReads = on.relay.inventoryReads(warm)
        beforePost()
        val mark = on.relay.mark()
        val encodedForm =
            form.map { (key, value) ->
                when (key) {
                    "name" -> "selection" to "pipeline|$value"
                    "template" -> "selection" to "template|$value"
                    "parameter_set" -> "selection" to "parameter_set|$value"
                    "visualization" -> "selection" to "visualization|$value"
                    "dashboard" -> "selection" to "dashboard|$value"
                    "endpoint" -> "selection" to "api_endpoint|$value"
                    else -> key to value
                }
            }
        val response =
            try {
                fixtures.postForm(on.port, "/promotion/promote", encodedForm)
            } finally {
                on.relay.dropInventoryReads = false
            }
        val recorded = on.relay.since(mark)
        if (!requireRedirect && response.statusCode() != HTTP_FOUND) {
            return PagePress(
                "",
                "status=${response.statusCode()}",
                recorded.count { it.isInventoryRead },
                recorded.count { it.isPush },
                null,
                recorded,
            )
        }
        withClue("the press answers a redirect: ${response.body()}") { response.statusCode() shouldBe HTTP_FOUND }
        val location = response.headers().firstValue("Location").orElse("")
        val cookies = response.headers().allValues("Set-Cookie").map { it.substringBefore(';') }
        val tree = heldTree(on.context, cookies)
        val follow = on.relay.mark()
        val html = fixtures.page(on.port, location, cookies)
        val followReads = on.relay.inventoryReads(follow)
        val marker = html.indexOf("data-promotion-result")
        withClue("the held result block ($location)") { marker shouldNotBe -1 }
        val start = html.lastIndexOf("<section", marker)
        return PagePress(
            location,
            html.substring(start, html.indexOf("</section>", start) + "</section>".length),
            recorded.count { it.isInventoryRead },
            recorded.count { it.isPush },
            tree,
            recorded,
            cachedReads,
            followReads,
        )
    }

    /**
     * The run [PromotionRunFlash] held in the servlet session named by [cookies] (Tomcat's in-memory session, no session
     * store is configured), read by reflection BEFORE the redirect's page load takes it: the page renders the run, it does
     * not print `reason`. Null when the session holds a refusal, or no session was made.
     */
    @Suppress("UNCHECKED_CAST")
    private fun heldTree(
        context: ConfigurableApplicationContext,
        cookies: List<String>,
    ): Map<String, Any?>? {
        val server = context.javaClass.getMethod("getWebServer").invoke(context)
        val tomcat = server.javaClass.getMethod("getTomcat").invoke(server)
        val host = tomcat.javaClass.getMethod("getHost").invoke(tomcat)
        val web = checkNotNull((host.javaClass.getMethod("findChildren").invoke(host) as Array<*>).single())
        val manager = web.javaClass.getMethod("getManager").invoke(web)
        val session =
            cookies.firstNotNullOfOrNull { cookie ->
                manager.javaClass.getMethod("findSession", String::class.java).invoke(manager, cookie.substringAfter('='))
            } ?: return null
        val http = session.javaClass.getMethod("getSession").invoke(session)
        val entry = http.javaClass.getMethod("getAttribute", String::class.java).invoke(http, FLASH_KEY) ?: return null
        val content = entry.javaClass.getMethod("getContent").invoke(entry)
        return runCatching { content.javaClass.getMethod("getTree").invoke(content) as Map<String, Any?> }.getOrNull()
    }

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

        /** #1234 — a datasource dev has and uat does not. */
        private const val DEV_ONLY_DATASOURCE = "promo_w1234_dev_only"
        private const val HTTP_OK = 200
        private const val EXCERPT = 600
        private const val REDIS_PORT = 6379
        private const val REFRESH_SECONDS = 300
        private const val HOLD_BOUND_SECONDS = 30L
        private const val PROBE_INTERVAL_MS = 25L
        private const val HTTP_FOUND = 302
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_CONFLICT = 409
        private const val STOPPED_TREE_STEPS = 3
        private const val TEMPLATE_CONFLICT = "template.version.conflict"
        private const val STEP_MALFORMED = "pipeline.promotion.step_malformed"
        private const val CANNOT_BE_ORDERED = "pipeline.promotion.cannot_be_ordered"
        private const val PIPELINE_CONFLICT = "pipeline.import.version_conflict"
        private const val TARGET_UNREACHABLE = "pipeline.promotion.target_unreachable"
        private const val PLAN_LIMIT = "pipeline.promotion.plan_limit_exceeded"
        private const val RELEASE_BUSY = "pipeline.release.busy"
        private const val NAME_HELD = "pipeline.promotion.name_held"
        private const val PIN_NAME_UNKNOWN = "pipeline.promotion.pin_name_unknown"
        private const val PIN_IDENTITY_MISMATCH = "pipeline.promotion.pin_identity_mismatch"
        private const val CHART_FIVE = 5
        private const val PIPELINE_DEPENDENCY_NOT_RELEASED = "pipeline.release.dependency_not_released"
        private const val HTTP_CLIENT_ERROR_LAST = 499

        /** The content of A26's pipeline at its release 2 (`new`): the option followed releases another pipeline with it. */
        private const val KNOWN_AS_NEW_SEED = "2026-06-02"

        /** `PromotionRunFlash.SESSION_KEY`: where the servlet session holds a press's run for its redirect. */
        private const val FLASH_KEY = "dp.promotion.run.flash"

        /** r9 §C — the family not-found of a planned pipeline release the source no longer holds as RELEASED. */
        private const val PIPELINE_NOT_FOUND = "pipeline.execution.not_found"

        /** r9 §C — the stopped block's first line for a `source_failed` step (`PromotionResultView.SOURCE_FAILED`). */
        private const val SOURCE_FAILED_LINE =
            "This step was not sent: this server could not read one of its planned releases, which may have been discarded " +
                "since the plan was made. No request for this step reached the target. Press Promote again to plan from the " +
                "target as it is now."
        private val STEP_BLOCK = Regex("""data-promotion-step="([a-z-]+)"""")
        private val PATH = Regex("""<span class="app-path">([^<]*)</span>""")

        /** R6's two sentences of an unknown step (`PromotionMessages.UNKNOWN`, `UNKNOWN_EXTRA`), as the page renders them. */
        private const val R6_UNKNOWN = "unknown: the target may or may not have saved it; press Promote again"
        private const val R6_UNKNOWN_EXTRA =
            "if this step is unknown again and still listed, it takes longer than this server waits; " +
                "see the deferred item \"Splitting ONE step to fit the target's body cap or its 120 s\" (promotion-tree-walk §10)"

        /** The three ways on of `PromotionMessages.planLimit`. */
        private val PLAN_LIMIT_WAYS =
            listOf(
                "tick fewer objects",
                "promote something it uses first",
                "an operator of this server raises the key",
            )

        /** dev-small (A13 case 5, A14, A22): a plan of five releases is over its limit, and the smallest whole budget. */
        private const val SMALL_MAX_PLAN_VERSIONS = 4
        private const val SMALLEST_BUDGET_SECONDS = 1

        /** dev-short (A11 (2), (3)): its client's wait for an answer, and today's connect wait, unchanged. */
        private const val SHORT_WAIT_SECONDS = 2L
        private const val CONNECT_WAIT_SECONDS = 10L
        private const val CLIENT_CLASS = "co.datapipelines.web.pipelines.PromotionTargetClient"
        private const val CLIENT_PARAMETERS = 7
        private const val HELD_STORED = "test/w523/a11held/stored"
        private const val HELD_BUSY = "test/w523/a11held/busy"

        private const val PROMOTER_ID = "5e000000-0000-0000-0000-000000000523"
        private const val PROMOTER_EMAIL = "promoter@tree523.test"

        /** A hash no release has: uat's "other content" at a number. */
        private val OTHER_HASH = "0".repeat(64)

        /** §A's way on for `release_cycle`: the four sentences, word for word. */
        private val WAY_ON =
            listOf(
                "Releasing a new version does not clear this.",
                "It clears when a release that ties them is discarded on the source.",
                "A release that a live release pins can be discarded only after the releases that pin it, so the discarding " +
                    "starts from the top.",
                "Whether to discard a release is the author's decision.",
            )

        private val UAT_TABLES =
            listOf(
                "templates",
                "template_versions",
                "parameter_sets",
                "parameter_set_versions",
                "pipelines",
                "pipeline_versions",
                "visualizations",
                "visualization_versions",
                "dashboards",
                "dashboard_versions",
                "audit_log",
            )

        private val STATE = Regex("""data-state="([a-z]+)"""")
        private val CODE = Regex("""<code>([a-z0-9_.]+)</code>""")
        private val MESSAGE = Regex("""</code>\s*<span>([^<]*)</span>""")

        /** The entities `th:text` writes, read back. */
        private fun unescape(html: String): String =
            html
                .replace("&#39;", "'")
                .replace("&quot;", "\"")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&")

        /** A23: the two counts of small releases that each travel as one step, and the count whose step is over the cap. */
        private const val A23_FEW = 51
        private const val A23_MANY = 501
        private const val A23_OVER_CAP = 40
        private const val A23_DESCRIPTION_CHARS = 2_000
        private val A23_DESCRIPTION = "a".repeat(A23_DESCRIPTION_CHARS)

        /** A23: the smallest `datapipelines.web.max-request-bytes` a deployment boots with (RequestLimits), and a larger one. */
        private const val SMALLEST_BODY_CAP = 65_536
        private const val LARGER_BODY_CAP = 1_048_576
        private const val HTTP_PAYLOAD_TOO_LARGE = 413
        private const val BODY_TOO_LARGE = "request.body_too_large"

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

        private val dbShort = SharedE2e.scratchDatabase("promo523_tree_devshort")
        private val redisShort: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(REDIS_PORT)
        private var short: ConfigurableApplicationContext? = null
        private var relayShort: PromotionRecordingRelay? = null
        private var small: ConfigurableApplicationContext? = null

        /**
         * `dev-small`: a second sender over dev's database and Redis, through the same relay, booted with
         * [SMALL_MAX_PLAN_VERSIONS] and [SMALLEST_BUDGET_SECONDS] (A13 case 5, A14, A22); booted on first use.
         */
        private fun smallServer(): Server {
            val booted =
                small ?: fixtures
                    .boot(
                        dbDev,
                        redisDev.host,
                        redisDev.getMappedPort(REDIS_PORT),
                        name = "dev-small",
                        authoring = true,
                        extra =
                            target(relay) +
                                listOf(
                                    "--datapipelines.deployment.promotion.max-plan-versions=$SMALL_MAX_PLAN_VERSIONS",
                                    "--datapipelines.deployment.promotion.run-budget-seconds=$SMALLEST_BUDGET_SECONDS",
                                ),
                    ).also { small = it }
            return Server(booted, relay)
        }

        /**
         * `dev-short` (A11 (2), (3)): a sender booted the way dev is, over a database of its own with two released pipelines
         * of its own, through a relay of its own to the same uat, with ONE bean replaced through the builder's
         * `initializers` — its `PromotionTargetClient` waits [SHORT_WAIT_SECONDS] for an answer. Booted on first use.
         */
        private fun shortServer(): Server {
            short?.let { return Server(it, checkNotNull(relayShort)) }
            redisShort.start()
            val ownRelay = PromotionRecordingRelay("http://localhost:$portUat").also { relayShort = it }
            val booted =
                fixtures
                    .boot(
                        dbShort,
                        redisShort.host,
                        redisShort.getMappedPort(REDIS_PORT),
                        name = "dev-short",
                        authoring = true,
                        extra = target(ownRelay),
                        ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                            context.beanFactory.addBeanPostProcessor(ShortWait)
                        },
                    ).also { short = it }
            val jdbc = Jdbc(dbShort.jdbcUrl, dbShort.username, dbShort.password)
            jdbc.seedAdmin()
            chain.registerDatasourceOn(portOf(booted), DATASOURCE)
            fixtures.pipeline(portOf(booted), jdbc, HELD_STORED, fixtures.calculator("2026-08-13"))
            fixtures.pipeline(portOf(booted), jdbc, HELD_BUSY, fixtures.calculator("2026-08-14"))
            return Server(booted, ownRelay)
        }

        /**
         * A23: ANOTHER receiver over uat's database and Redis, with uat's server key and lock wait and the body cap [cap]
         * (D18: booted inside the case and closed in its `finally`).
         */
        private fun receiverOverUat(cap: Int): ConfigurableApplicationContext =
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
                        "--datapipelines.web.max-request-bytes=$cap",
                    ),
            )

        private fun target(through: PromotionRecordingRelay): List<String> =
            listOf(
                "--datapipelines.deployment.promotion.target.base-url=${through.url}",
                "--datapipelines.deployment.promotion.target.server-key=$UAT_KEY",
            )

        /**
         * dev-short's one replaced bean: the client rebuilt by its constructor with its own properties and meter registry,
         * the JVM's clock, today's connect wait, and a [SHORT_WAIT_SECONDS] wait for an answer (`web` is reached by name).
         * #1169 (R5): a context closes the instance its factory CREATED, not this replacement, so [built] keeps every client
         * this builds and `@AfterAll` closes them after the contexts.
         */
        private object ShortWait : BeanPostProcessor {
            val built = java.util.concurrent.CopyOnWriteArrayList<AutoCloseable>()

            override fun postProcessAfterInitialization(
                bean: Any,
                beanName: String,
            ): Any {
                if (bean.javaClass.name != CLIENT_CLASS) return bean

                fun field(name: String): Any? =
                    bean.javaClass
                        .getDeclaredField(name)
                        .apply { isAccessible = true }
                        .get(bean)
                val clock: () -> Long = System::nanoTime
                return bean.javaClass.constructors
                    .single { it.parameterCount == CLIENT_PARAMETERS }
                    .newInstance(
                        field("promotionProperties"),
                        null,
                        field("meterRegistry"),
                        clock,
                        Duration.ofSeconds(CONNECT_WAIT_SECONDS),
                        Duration.ofSeconds(SHORT_WAIT_SECONDS),
                        field("maxResponseBytes"),
                    ).also { built += it as AutoCloseable }
            }
        }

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
                    extra = target(relay),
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
            small?.close()
            short?.close()
            relayShort?.close()
            if (redisShort.isRunning) redisShort.stop()
            dev?.close()
            uat?.close()
            if (::relay.isInitialized) relay.close()
            redisDev.stop()
            redisUat.stop()
            ShortWait.built.forEach { it.close() }
        }
    }
}
