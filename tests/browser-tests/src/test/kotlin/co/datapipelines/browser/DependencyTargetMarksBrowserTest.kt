package co.datapipelines.browser

import com.microsoft.playwright.Page
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetSocketAddress
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * #888 (B) — the dependency tree says what the promotion target holds, in a real browser over the real routes, against
 * this class's own STUB target (`PromotionTransferBrowserTest`'s companion pattern) with `inventory-cache-ttl-seconds`
 * 0: every cached read is one GET the stub counts, and the stub's current document is the one read. A test sets the
 * document (or a status, or a sequence answered in order) and clears the request list immediately before the ONE action
 * it measures. Its documents are VALID level-2 inventories built from the ids and hashes READ BACK from the objects the
 * test authored, with the `workspace` of the signed-in workspace.
 *
 * Who is who: the user `ready` signs in is seeded a DEPLOYMENT admin (`seedLocalUser`'s default) who creates the
 * workspace — **the owner**, never "a workspace admin". The AUTHOR, the VIEWER and the PROMOTER are each a second local
 * user with `is_admin` false, a membership row and their own browser session; [member] asserts, by a read of the users
 * and membership tables, that each is no deployment admin and holds exactly its role — so the AUTHOR's cases prove an
 * ordinary author's authority and nothing a super admin adds.
 *
 * The objects are authored by the owner through the signed-in page's REST helper and RELEASED through the product's
 * routes ([DependencyPaneBrowserSuite]'s release helpers), never by SQL: datasource `D`; templates `q.sql` and `r.sql`,
 * each released once; pipeline `totals` with two nodes on `D`, one pinning each template, released, edited and
 * released again (the root is `totals` at v2); and, when a case needs them, an API over `totals` (released), a
 * visualization over a released jsonata template (released with its evidence) and a schedule of `totals`.
 */
@Suppress("LargeClass") // one method per case of the brief's list; every case shares the authored world and the stub
class DependencyTargetMarksBrowserTest : DependencyPaneBrowserSuite() {
    private data class World(
        val root: String,
        val workspace: String,
        val datasource: String,
        val q: String,
        val r: String,
        val qHash: String,
        val totals: String,
        val totalsId: String,
        val totalsV1Hash: String,
        val totalsV2Hash: String,
        val apiPath: String? = null,
        val apiId: String? = null,
        val apiHash: String? = null,
        val chart: String? = null,
        val chartId: String? = null,
        val chartHash: String? = null,
        val scheduleId: String? = null,
    )

    // ------------------------------------------------------------------ 1. four words at once

    @Test
    fun `case 1 - an ordinary author sees four words at once - list badges, graph lines, the panel, both themes`() {
        startTrace()
        val world = world("tm1")
        answer(OK to case1Document(world))
        val author = member(world, "author")
        val on = author.page
        val errors = CopyOnWriteArrayList<String>()
        on.onConsoleMessage { if (it.type() == "error") errors += it.text() }
        for (theme in listOf("dark", "light")) {
            useTheme(on, theme)
            openPipelinePane(on, world)
            showList(PIPELINE_PANE, on)
            withClue("$theme: the Target column and its four badges, each on its row") {
                headers(on) shouldBe listOf("Kind", "Name", "Version", "Status", "Target", "Relationship", "Constraints")
                badges(on) shouldBe
                    mapOf(
                        world.totals to ("behind" to "Target has v1"),
                        world.q to ("same" to "On target"),
                        world.r to ("absent" to "Not on target"),
                        world.datasource to ("present" to "On target"),
                    )
            }
            shot(on, "case1-list-$theme")
            on.locator("$PIPELINE_PANE tr.dp-deps-row:has([title='${world.q}']) td:nth-child(3)").click()
            graph(on, PIPELINE_PANE)
            withClue("$theme: each marked graph node's label ends with its short line") {
                labels(on, PIPELINE_PANE).map { it.substringAfterLast("\n") } shouldContainExactlyInAnyOrder
                    listOf("Target v1", "On target", "Not on target", "On target")
            }
            withClue("$theme: the selected node's panel line") {
                on.locator("$PIPELINE_PANE .dp-deps-panel").innerText() shouldContain
                    "On target"
            }
            shot(on, "case1-graph-$theme")
        }
        withClue("zero console errors") { errors.shouldBeEmpty() }
        author.close()
    }

    // ------------------------------------------------------------------ 2. the box (owner ruling)

    @Test
    fun `case 2a - the height - every node of the three marked graphs is NODE_HEIGHT_MARKED at both zooms`() {
        startTrace()
        val world = world("tm2a", api = true, chart = true)
        answer(OK to case2Document(world))
        for ((label, open) in markedGraphs(world)) {
            open()
            val (first, second) = twoZooms(page, open.scope)
            withClue("$label: every node's MODEL height at both zooms") {
                (first.nodes + second.nodes).map { it.modelHeight }.distinct() shouldBe listOf(NODE_HEIGHT_MARKED)
            }
            withClue("$label: the rendered height follows the zooms' ratio") {
                val ratio = second.zoom / first.zoom
                first.nodes.zip(second.nodes).forEach { (a, b) -> abs(b.renderedHeight - a.renderedHeight * ratio) shouldBeLessThan 1.0 }
            }
        }
    }

    @Test
    fun `case 2b - the fit - every label lies inside its box at both zooms in both themes`() {
        startTrace()
        val world = world("tm2b", api = true, chart = true)
        answer(OK to case2Document(world))
        for (theme in listOf("dark", "light")) {
            useTheme(page, theme)
            for ((label, open) in markedGraphs(world)) {
                open()
                val (first, second) = twoZooms(page, open.scope)
                (first.nodes + second.nodes).forEach { n ->
                    withClue("$theme $label ${n.text}: label ${n.label} inside node ${n.box} within 1 px") { n.fits() shouldBe true }
                }
                shot(page, "case2-${label.substringBefore(' ')}-$theme")
            }
        }
    }

    @Test
    fun `case 2c - the control - a viewer's graph of totals keeps 64 at both zooms and no third line`() {
        startTrace()
        val world = world("tm2c")
        answer(OK to case2Document(world))
        val viewer = member(world, "viewer")
        openPipelinePane(viewer.page, world)
        graph(viewer.page, PIPELINE_PANE)
        val (first, second) = twoZooms(viewer.page, PIPELINE_PANE)
        withClue("every node's model height is 64 at both zooms") {
            (first.nodes + second.nodes).map { it.modelHeight }.distinct() shouldBe listOf(NODE_HEIGHT)
        }
        withClue("no label has a third line") { first.nodes.all { it.text.split("\n").size == 2 } shouldBe true }
        viewer.close()
    }

    // ------------------------------------------------------------------ 3. a viewer

    @Test
    fun `case 3 - a viewer - six columns, no badge, every target null, and zero inventory requests`() {
        startTrace()
        val world = world("tm3")
        answer(OK to case1Document(world))
        val viewer = member(world, "viewer")
        val on = viewer.page
        clearRequests()
        val response = on.waitForResponse({ it.url().contains(TREE_ROUTE) }) { openPipelinePane(on, world) }
        withClue("the stub received ZERO inventory requests during the tree's load") { stubRequests.toList().shouldBeEmpty() }
        val targets = on.evaluate("t => JSON.parse(t).data.nodes.map(n => n.target)", response.text()) as List<*>
        withClue("non-vacuity: the answer has nodes") { targets.size shouldNotBe 0 }
        withClue("every node's target is null in the answer the page received") { targets.all { it == null } shouldBe true }
        showList(PIPELINE_PANE, on)
        headers(on) shouldBe SIX
        on.locator("[data-dp-deps-target]").count() shouldBe 0
        viewer.close()
    }

    // ------------------------------------------------------------------ 4. unknown is not absent

    @Test
    fun `case 4a - the target answers 500 - the tree renders, every badge unknown, none absent, one GET`() {
        startTrace()
        val world = world("tm4a")
        val author = member(world, "author")
        val on = author.page
        on.navigate("$baseUrl/pipelines/${world.totalsId}?version=2")
        on.locator("#pe-tab-dependencies").waitFor()
        answer(FAILED to FAILURE_BODY)
        clearRequests()
        on.locator("#pe-tab-dependencies").click()
        awaitSettled(PIPELINE_PANE, on) shouldBe "ready"
        withClue("one GET: the mark's own read") { stubRequests.size shouldBe 1 }
        showList(PIPELINE_PANE, on)
        val words = badges(on).values
        withClue("every node unknown: $words") {
            words.map { it.second }.distinct() shouldBe listOf("Target state unknown")
            words.size shouldBe 4
        }
        withClue("no badge says Not on target") { words.none { it.second == "Not on target" } shouldBe true }
        author.close()
    }

    @Test
    fun `case 4b - a promoter's datasource tree with the target at 500 - 200, unknown, one GET`() {
        startTrace()
        val world = world("tm4b")
        answer(OK to case1Document(world))
        val promoter = member(world, "promoter")
        promoter.page.navigate("$baseUrl/pipelines/${world.totalsId}?version=2")
        answer(FAILED to FAILURE_BODY)
        clearRequests()
        val read = fetch(promoter.page, datasourceRoute(world))
        read.status shouldBe OK
        marks(promoter.page, read.text) shouldBe mapOf(world.datasource to "unknown")
        withClue("exactly ONE GET: that root has no lens; the mark's own read failed") { stubRequests.size shouldBe 1 }
        promoter.close()
    }

    @Test
    fun `case 4c - a viewer's tree with the target at 500 - 200, every target null, zero GETs`() {
        startTrace()
        val world = world("tm4c")
        answer(OK to case1Document(world))
        val viewer = member(world, "viewer")
        viewer.page.navigate("$baseUrl/pipelines/${world.totalsId}?version=2")
        answer(FAILED to FAILURE_BODY)
        clearRequests()
        val read = fetch(viewer.page, pipelineRoute(world))
        read.status shouldBe OK
        marks(viewer.page, read.text).values.all { it == null } shouldBe true
        withClue("ZERO GETs") { stubRequests.toList().shouldBeEmpty() }
        viewer.close()
    }

    // ------------------------------------------------------------------ 5. the cost, counted, and the changing target

    @Test
    fun `case 5a - the promoter's tree of totals - 200 with marks, exactly TWO GETs (L 1, M 1)`() {
        val (world, promoter) = costWorld("tm5a")
        val read = fetch(promoter.page, pipelineRoute(world))
        read.status shouldBe OK
        marks(promoter.page, read.text)[world.totals] shouldBe "behind v1"
        stubRequests.size shouldBe 2
        promoter.close()
    }

    @Test
    fun `case 5b - the promoter's tree of datasource D - 200, present, exactly ONE GET (L 0, M 1)`() {
        val (world, promoter) = costWorld("tm5b")
        val read = fetch(promoter.page, datasourceRoute(world))
        read.status shouldBe OK
        marks(promoter.page, read.text) shouldBe mapOf(world.datasource to "present")
        stubRequests.size shouldBe 1
        promoter.close()
    }

    @Test
    fun `case 5c - the promoter's tree of the schedule of totals - 200, and FOUR GETs (L 3, M 1)`() {
        val (world, promoter) = costWorld("tm5c", schedule = true)
        val read = fetch(promoter.page, "/api/v1/dependencies/schedule?id=${world.scheduleId}")
        read.status shouldBe OK
        // §M.3 (a) on this base: rootLensOf (1) + ScheduleService.get -> visible -> executor.visibleTargets ->
        // PipelineJobExecutor viewFor, once in each admission half (2), + the marks' one cached read (1).
        stubRequests.size shouldBe SCHEDULE_GETS
        promoter.close()
    }

    @Test
    fun `case 5d - the promoter's tree of the API over totals - 200, and FOUR GETs (L 3, M 1)`() {
        val (world, promoter) = costWorld("tm5d", api = true)
        val read = fetch(promoter.page, apiRoute(world))
        withClue("the API's tree: ${read.text.take(EXCERPT)}") { read.status shouldBe OK }
        // §M.3 (a) on this base: rootLensOf (1) + EndpointPublishService.get -> visibleOrNull -> apiLens viewFor (1)
        // + EndpointVersionService.version -> versions -> apiArm viewFor (1), + the marks' one cached read (1).
        stubRequests.size shouldBe API_GETS
        promoter.close()
    }

    @Test
    fun `case 5e - the author's trees of totals, the schedule and the API - exactly ONE GET each (L 0, M 1)`() {
        startTrace()
        val world = world("tm5e", api = true, schedule = true)
        answer(OK to case1Document(world))
        val author = member(world, "author")
        author.page.navigate("$baseUrl/pipelines/${world.totalsId}?version=2")
        for (route in listOf(pipelineRoute(world), "/api/v1/dependencies/schedule?id=${world.scheduleId}", apiRoute(world))) {
            clearRequests()
            withClue(route) {
                fetch(author.page, route).status shouldBe OK
                stubRequests.size shouldBe 1
            }
        }
        author.close()
    }

    @Test
    fun `case 5f - the target changes between the lens's read and the mark's - admitted under the first, marked under the second`() {
        val (world, promoter) = costWorld("tm5f")
        val v2 = PromotionStubInventory.Row("pipeline", world.totalsId, world.totals, 2, world.totalsV2Hash)
        answer(OK to case1Document(world), OK to document(world, listOf(v2, qRow(world))))
        clearRequests()
        val read = fetch(promoter.page, pipelineRoute(world))
        read.status shouldBe OK
        marks(promoter.page, read.text)[world.totals] shouldBe "same v2"
        stubRequests.size shouldBe 2
        promoter.close()
    }

    // ------------------------------------------------------------------ 6. the promoter's target fails after the page is open

    @Test
    fun `case 6a - the pane opened after the target fails shows try-again, its sentence and its Retry button`() {
        startTrace()
        val world = world("tm6a")
        answer(OK to case1Document(world))
        val promoter = member(world, "promoter")
        val on = promoter.page
        on.navigate("$baseUrl/pipelines/${world.totalsId}?version=2")
        on.locator("#pe-tab-dependencies").waitFor()
        answer(FAILED to FAILURE_BODY)
        on.locator("#pe-tab-dependencies").click()
        awaitSettled(PIPELINE_PANE, on) shouldBe "try-again"
        on.locator("$PIPELINE_PANE [data-dp-deps-note]").innerText() shouldContain "couldn't be read right now"
        on.locator("$PIPELINE_PANE button:has-text('Try again')").count() shouldBe 1
        promoter.close()
    }

    @Test
    fun `case 6b - one fetch after the target fails - 503 navigation view unavailable, exactly ONE GET`() {
        startTrace()
        val world = world("tm6b")
        answer(OK to case1Document(world))
        val promoter = member(world, "promoter")
        promoter.page.navigate("$baseUrl/pipelines/${world.totalsId}?version=2")
        answer(FAILED to FAILURE_BODY)
        clearRequests()
        val read = fetch(promoter.page, pipelineRoute(world))
        read.status shouldBe UNAVAILABLE
        read.text shouldContain "\"code\":\"navigation.view.unavailable\""
        withClue("the lens's first read failed; the marks were never asked") { stubRequests.size shouldBe 1 }
        promoter.close()
    }

    // ------------------------------------------------------------------ 7. a hidden root is an absent root

    @Test
    fun `case 7 - a root the lens hides answers the same 404 as a name that never existed`() {
        startTrace()
        val world = world("tm7")
        val hidden = PromotionStubInventory.Row("pipeline", world.totalsId, world.totals, 2, world.totalsV2Hash)
        answer(OK to document(world, listOf(hidden)))
        val promoter = member(world, "promoter")
        promoter.page.navigate("$baseUrl/dashboard")
        val hiddenRead = fetch(promoter.page, pipelineRoute(world))
        val neverRead = fetch(promoter.page, "/api/v1/dependencies/pipeline?name=${enc("${world.root}/never")}&version=2")
        hiddenRead.status shouldBe NOT_FOUND
        neverRead.status shouldBe NOT_FOUND
        withClue("apart from the correlation id, the same body") {
            withoutCorrelation(hiddenRead.text) shouldBe
                withoutCorrelation(neverRead.text)
        }
        promoter.close()
    }

    // ------------------------------------------------------------------ the world

    /** The owner signs in, creates the workspace and authors the released world through the routes. */
    private fun world(
        slug: String,
        api: Boolean = false,
        chart: Boolean = false,
        schedule: Boolean = false,
    ): World {
        val root = ready(slug)
        val workspace = page.evaluate("() => document.getElementById('workspace-switcher').selectedOptions[0].text") as String
        val datasource = registerDatasource()
        val q = sqlTemplate("$root/q.sql")
        val r = sqlTemplate("$root/r.sql")
        val qHash = releaseWorkingTemplate(q)
        releaseWorkingTemplate(r)
        val totals = "$root/totals"
        val totalsId = api("POST", "/api/v1/pipelines", totalsDocument(totals, datasource, q, r, revision = 1)).data("id")
        val v1 = releasePipeline(totalsId)
        val v2 = releaseNextPipelineVersion(totalsId, totalsDocument(totals, datasource, q, r, revision = 2))
        var world = World(root, workspace, datasource, q, r, qHash, totals, totalsId, v1, v2)
        if (api) {
            val path = "/${root.replace('/', '_')}/v1/totals"
            val (id, hash) = releasedEndpoint(path, totals, version = 2)
            world = world.copy(apiPath = path, apiId = id, apiHash = hash)
        }
        if (chart) {
            val shape = jsonataTemplate("$root/shape.jsonata")
            releaseWorkingTemplate(shape)
            val created = api("POST", "/api/v1/visualizations", chartDocument("$root/chart", shape))
            val id = created.data("id")
            val hash = created.data("body_hash")
            releaseVisualizationWithEvidence(id, hash, CHART_CASE)
            world = world.copy(chart = "$root/chart", chartId = id, chartHash = hash)
        }
        if (schedule) world = world.copy(scheduleId = schedule("$root/totals_yearly", totals, 2))
        return world
    }

    /** A second local user of [role] in the world's workspace, signed in on their own session — asserted ordinary first. */
    private fun member(
        world: World,
        role: String,
    ): Session {
        val email = uniqueEmail("tm-$role-" + generatedPassword("u").take(8).lowercase())
        val user = seedLocalUser(email, generatedPassword("pw"), mustChange = false, isAdmin = false, role = role)
        sql(
            "INSERT INTO workspace_members (workspace_id, user_id, role) SELECT w.id, u.id, '$role'" +
                " FROM workspaces w, users u WHERE w.name = '${world.workspace}' AND u.email = '$email'",
        )
        withClue("$role: no deployment admin, exactly that role in the workspace") {
            scalar("SELECT is_admin::text FROM users WHERE email = '$email'") shouldBe "false"
            scalar(
                "SELECT m.role FROM workspace_members m JOIN workspaces w ON w.id = m.workspace_id JOIN users u ON u.id = m.user_id" +
                    " WHERE w.name = '${world.workspace}' AND u.email = '$email'",
            ) shouldBe role
        }
        val session = newSession()
        login(session.page, user.email, user.oneTimePassword)
        session.page.waitForURL("**/dashboard")
        session.page.waitForSelector("#workspace-switcher")
        session.page.selectOption(
            "#workspace-switcher",
            arrayOf(world.workspace),
            Page.SelectOptionOptions().setForce(true),
        )
        session.page.waitForFunction("() => document.querySelector('.app-ws b')?.textContent?.trim() === '${world.workspace}'")
        session.page.setViewportSize(DESKTOP_W, DESKTOP_H)
        return session
    }

    /**
     * Case 5's promoter: the page on `totals` opened under case 1's COMPLETE level-2 document (no row for the API), then
     * the list cleared.
     */
    private fun costWorld(
        slug: String,
        api: Boolean = false,
        schedule: Boolean = false,
    ): Pair<World, Session> {
        startTrace()
        val world = world(slug, api = api, schedule = schedule)
        answer(OK to case1Document(world))
        val promoter = member(world, "promoter")
        promoter.page.navigate("$baseUrl/pipelines/${world.totalsId}?version=2")
        promoter.page.locator("#pe-tab-dependencies").waitFor()
        clearRequests()
        return world to promoter
    }

    private fun totalsDocument(
        name: String,
        datasource: String,
        q: String,
        r: String,
        revision: Int,
    ): String =
        """{"name":"$name","display_name":"totals","description":"#888 revision $revision","nodes":[""" +
            """{"id":"q","type":"DQL","source":"$datasource","description":"Q","template":{"id":"$q","version":1},""" +
            """"output":{"target":"caller"},"depends_on":[]},""" +
            """{"id":"r","type":"DQL","source":"$datasource","description":"R","template":{"id":"$r","version":1},""" +
            """"output":{"target":"tempdb","table":"r_rows"},"depends_on":[]}]}"""

    /** #873's chart document over the jsonata [shape], with ONE test case named [CHART_CASE]. */
    private fun chartDocument(
        name: String,
        shape: String,
    ): String =
        """{"name":"$name","display_name":"Chart","description":"#888","renderer":{"kind":"chart","version":"1"},""" +
            """"inputs":{"revenue":{"columns":[{"name":"month","type":"DATE","nullable":false},""" +
            """{"name":"amount","type":"DECIMAL","nullable":false}]}},""" +
            """"transform":{"template":{"name":"$shape","version":1},"inputs":{"rows":"revenue"}},""" +
            """"config":{"mark":{"type":"bar"},"encoding":{"x":{"field":"month_labels","type":"nominal","sort":"ascending"},""" +
            """"y":{"field":"amounts","type":"quantitative","aggregate":"sum"}}},""" +
            """"bindings":{"amounts":"amounts","month_labels":"month_labels"},""" +
            """"tests":{"cases":[{"name":"$CHART_CASE","fixtures":{"revenue":[{"month":"2026-01-01","amount":10.5}]},""" +
            """"assertions":[{"kind":"rendered"},{"kind":"mark_count","equals":1}]}]}}"""

    // ------------------------------------------------------------------ the stub's documents

    private fun qRow(world: World) = PromotionStubInventory.Row("template", world.q, world.q, 1, world.qHash)

    /** Case 1 (and 5's): D listed, `totals` at T = 1 with v1's hash, `q.sql` at T = 1 with its hash, no row for `r.sql`. */
    private fun case1Document(world: World): String =
        document(world, listOf(PromotionStubInventory.Row("pipeline", world.totalsId, world.totals, 1, world.totalsV1Hash), qRow(world)))

    /** Case 2: `totals` at T = 2147483647; the API's own number and hash; the chart's number and ANOTHER hash. */
    private fun case2Document(world: World): String {
        val rows =
            listOfNotNull(
                PromotionStubInventory.Row("pipeline", world.totalsId, world.totals, Int.MAX_VALUE, world.totalsV2Hash),
                world.chartId?.let { PromotionStubInventory.Row("visualization", it, requireNotNull(world.chart), 1, OTHER_HASH) },
            )
        val endpoints =
            listOfNotNull(world.apiPath?.let { PromotionStubInventory.EndpointRow(it, "GET", 1, requireNotNull(world.apiHash)) })
        return document(world, rows, endpoints)
    }

    /** A COMPLETE level-2 inventory of the world's workspace: every list there, `endpoints` included. */
    private fun document(
        world: World,
        rows: List<PromotionStubInventory.Row>,
        endpoints: List<PromotionStubInventory.EndpointRow> = emptyList(),
    ): String =
        PromotionStubInventory.document(
            world.workspace,
            """"pipelines":[],"templates":[],"datasources":["${world.datasource}"],"parameter_sets":[],""" +
                """"visualizations":[],"dashboards":[]""",
            rows,
            promotionSteps = 2,
            endpoints = endpoints,
        )

    // ------------------------------------------------------------------ the page

    private fun openPipelinePane(
        on: Page,
        world: World,
    ) {
        on.navigate("$baseUrl/pipelines/${world.totalsId}?version=2&tab=dependencies")
        awaitSettled(PIPELINE_PANE, on)
    }

    /** One graph the owner opens in case 2, by the pane it lives in. */
    private class Opener(
        val scope: String,
        private val open: () -> Unit,
    ) {
        operator fun invoke() = open()
    }

    private fun markedGraphs(world: World): Map<String, Opener> =
        linkedMapOf(
            "totals (a pipeline and a read-write datasource)" to
                Opener(PIPELINE_PANE) {
                    openPipelinePane(page, world)
                    graph(page, PIPELINE_PANE)
                },
            "the API (enabled, on target)" to
                Opener(API_PANE) {
                    page.navigate("$baseUrl/api-console/endpoints/${world.apiId}")
                    page.locator("$API_PANE > summary").click()
                    awaitSettled(API_PANE)
                    graph(page, API_PANE)
                },
            "the chart (evidence ready, differs on target)" to
                Opener(CHART_PANE) {
                    page.navigate("$baseUrl/visualizations/${world.chartId}?tab=dependencies")
                    awaitSettled(CHART_PANE)
                    graph(page, CHART_PANE)
                },
        )

    private fun graph(
        on: Page,
        scope: String,
    ) {
        on.locator("$scope [data-dp-deps-view='graph']").click()
        on.waitForFunction("s => { const c = document.querySelector(s + ' .dp-deps-canvas'); return c && c._cyreg; }", scope)
    }

    @Suppress("UNCHECKED_CAST")
    private fun labels(
        on: Page,
        scope: String,
    ): List<String> =
        on.evaluate("s => document.querySelector(s + ' .dp-deps-canvas')._cyreg.cy.nodes().map(n => n.data('text'))", scope) as List<String>

    @Suppress("UNCHECKED_CAST")
    private fun headers(on: Page): List<String> =
        on.evaluate(
            "() => [...document.querySelectorAll(\"[data-dp-deps-list='nodes'] thead th\")].map(t => t.textContent)",
        ) as List<String>

    /** Each badged row's name → its `data-dp-deps-target` word and the badge's text. */
    @Suppress("UNCHECKED_CAST")
    private fun badges(on: Page): Map<String, Pair<String, String>> =
        (
            on.evaluate(
                "() => [...document.querySelectorAll('[data-dp-deps-target]')].map(b => [" +
                    "b.closest('tr').querySelector('td.dp-deps-name [title]').getAttribute('title'), " +
                    "b.getAttribute('data-dp-deps-target'), b.textContent])",
            ) as List<List<String>>
        ).associate { (name, word, text) -> name to (word to text) }

    private data class Box(
        val x1: Double,
        val y1: Double,
        val x2: Double,
        val y2: Double,
    )

    private data class Drawn(
        val text: String,
        val modelHeight: Int,
        val renderedHeight: Double,
        val box: Box,
        val label: Box,
    ) {
        fun fits() = label.x1 >= box.x1 - 1 && label.x2 <= box.x2 + 1 && label.y1 >= box.y1 - 1 && label.y2 <= box.y2 + 1
    }

    private data class Reading(
        val zoom: Double,
        val nodes: List<Drawn>,
    )

    /** The graph read at the zoom the page gives, then after the graph's own control twice: out when above 1, in otherwise. */
    private fun twoZooms(
        on: Page,
        scope: String,
    ): Pair<Reading, Reading> {
        val first = reading(on, scope)
        val control = if (first.zoom > 1) "Zoom out" else "Zoom in"
        repeat(2) { on.locator("$scope .dp-deps-toolbar button:has-text('$control')").click() }
        val second = reading(on, scope)
        withClue("the two zooms differ by at least a fifth: ${first.zoom} -> ${second.zoom}") {
            (abs(second.zoom - first.zoom) / first.zoom >= MIN_ZOOM_CHANGE) shouldBe true
        }
        return first to second
    }

    @Suppress("UNCHECKED_CAST")
    private fun reading(
        on: Page,
        scope: String,
    ): Reading {
        val raw =
            on.evaluate(
                """s => { const cy = document.querySelector(s + ' .dp-deps-canvas')._cyreg.cy;
                  const box = b => [b.x1, b.y1, b.x2, b.y2];
                  return { zoom: cy.zoom(), nodes: cy.nodes().map(n => ({ text: n.data('text'), model: n.height(),
                    rendered: n.renderedHeight(),
                    box: box(n.renderedBoundingBox({ includeLabels: false, includeOverlays: false })),
                    label: box(n.renderedBoundingBox({ includeNodes: false, includeLabels: true, includeOverlays: false })) })) }; }""",
                scope,
            ) as Map<String, Any?>
        val nodes =
            (raw["nodes"] as List<Map<String, Any?>>).map { n ->
                val box = (n["box"] as List<Number>).map { it.toDouble() }
                val label = (n["label"] as List<Number>).map { it.toDouble() }
                Drawn(
                    n["text"] as String,
                    (n["model"] as Number).toInt(),
                    (n["rendered"] as Number).toDouble(),
                    Box(box[0], box[1], box[2], box[3]),
                    Box(label[0], label[1], label[2], label[3]),
                )
            }
        return Reading((raw["zoom"] as Number).toDouble(), nodes)
    }

    private class Fetched(
        val status: Int,
        val text: String,
    )

    /** ONE direct `fetch` of [route] from the already open [on] — never a page load. */
    @Suppress("UNCHECKED_CAST")
    private fun fetch(
        on: Page,
        route: String,
    ): Fetched {
        val result =
            on.evaluate(
                "async u => { const r = await fetch(u, { credentials: 'same-origin' });" +
                    " return { status: r.status, text: await r.text() }; }",
                route,
            ) as Map<String, Any?>
        return Fetched((result["status"] as Number).toInt(), result["text"] as String)
    }

    /** Each node's name → its `target` as `state` or `state vN`, or null, from a tree answer's text. */
    @Suppress("UNCHECKED_CAST")
    private fun marks(
        on: Page,
        text: String,
    ): Map<String, String?> =
        (
            on.evaluate(
                "t => JSON.parse(t).data.nodes.map(n => [n.name, n.target === null ? null : " +
                    "n.target.state + (n.target.version === null ? '' : ' v' + n.target.version)])",
                text,
            ) as List<List<String?>>
        ).associate { (name, mark) -> requireNotNull(name) to mark }

    private fun withoutCorrelation(body: String) = body.replace(Regex("\"correlation_id\":\"[^\"]*\""), "")

    private fun pipelineRoute(world: World) = "/api/v1/dependencies/pipeline?name=${enc(world.totals)}&version=2"

    private fun datasourceRoute(world: World) = "/api/v1/dependencies/datasource?name=${enc(world.datasource)}"

    private fun apiRoute(world: World) = "/api/v1/dependencies/api_endpoint?name=${enc(requireNotNull(world.apiPath))}&version=1"

    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8)

    /** The user's own theme select (the renderer class's walk), on [on]. */
    private fun useTheme(
        on: Page,
        theme: String,
    ) {
        on.navigate("$baseUrl/settings")
        if (on.inputValue("#themeSelect") != theme) {
            on.waitForResponse("**/partials/profile/theme") { on.selectOption("#themeSelect", theme) }
        }
    }

    private fun shot(
        on: Page,
        name: String,
    ) {
        Files.createDirectories(SHOTS)
        on.screenshot(Page.ScreenshotOptions().setPath(SHOTS.resolve("$name.png")).setFullPage(false))
    }

    private infix fun Double.shouldBeLessThan(limit: Double) = withClue("$this < $limit") { (this < limit) shouldBe true }

    private companion object {
        const val OK = 200
        const val FAILED = 500
        const val NOT_FOUND = 404
        const val UNAVAILABLE = 503
        const val NODE_HEIGHT = 64
        const val NODE_HEIGHT_MARKED = 79
        const val MIN_ZOOM_CHANGE = 0.2
        const val SCHEDULE_GETS = 4
        const val API_GETS = 4
        const val CHART_CASE = "one month"
        const val PIPELINE_PANE = "#pe-pane-dependencies"
        const val API_PANE = "[data-api-deps]"
        const val CHART_PANE = "#viz-pane-dependencies"
        const val FAILURE_BODY = """{"schema_version":1,"correlation_id":"stub","error":{"code":"stub.failed","message":"stub"}}"""
        const val OTHER_HASH = "1111111111111111111111111111111111111111111111111111111111111111"
        val SIX = listOf("Kind", "Name", "Version", "Status", "Relationship", "Constraints")
        val SHOTS = Paths.get("build", "reports", "888-screenshots")

        /** Every inventory request the stub received (its query string), in order; cleared before the action measured. */
        val stubRequests = CopyOnWriteArrayList<String>()

        /** What the stub answers, in order; the last answer repeats. */
        @Volatile
        var stubAnswers: List<Pair<Int, String>> = listOf(OK to "{}")
        private val answered = AtomicInteger()

        fun answer(vararg answers: Pair<Int, String>) {
            stubAnswers = answers.toList()
            answered.set(0)
        }

        fun clearRequests() = stubRequests.clear()

        private val stub: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { server ->
                server.createContext("/api/v1/promotion/inventory") { exchange ->
                    stubRequests += exchange.requestURI.rawQuery.orEmpty()
                    val answers = stubAnswers
                    val (status, body) = answers[minOf(answered.getAndIncrement(), answers.size - 1)]
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                server.executor = Executors.newFixedThreadPool(2)
                server.start()
            }

        @DynamicPropertySource
        @JvmStatic
        fun stubTarget(registry: DynamicPropertyRegistry) {
            registry.add("datapipelines.deployment.promotion.target.base-url") { "http://127.0.0.1:${stub.address.port}" }
            registry.add("datapipelines.deployment.promotion.target.server-key") { "browser-marks-stub-key" }
            // Every cached read is a GET the stub counts, and the stub's current document is the one read.
            registry.add("datapipelines.deployment.promotion.inventory-cache-ttl-seconds") { "0" }
        }
    }
}
