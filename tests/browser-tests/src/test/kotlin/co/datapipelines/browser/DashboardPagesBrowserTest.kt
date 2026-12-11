package co.datapipelines.browser

import com.google.gson.JsonParser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.Page
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Path
import java.util.function.Predicate

/**
 * #10 L3b — the first-party PAGES in a real browser (ui-screens.md §4.21): the tree page, the
 * board page, the sidebar's lazy branch, the events pane and the promoter's lens, over the real
 * application with the real vendored runtime. The conformance page half lives in
 * [DashboardPageConformanceBrowserTest]; this suite owns what is PAGE-shaped — navigation,
 * rendering, roles, the pane, the disposal story, and the light/dark handback screens.
 *
 * ## The CSP measurement is POSITIVE here too
 * The pages load the chart engine's files (#987) and never an inline script; the collector's zero
 * on both pages is asserted with the same empty-element-hash set-aside the conformance host suite
 * states (the one Playwright's own screenshot path produces).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class DashboardPagesBrowserTest : DashboardBrowserSuite() {
    private companion object {
        /** #1124 D8 — the one sentence, the server's `message` and `user_message` alike. */
        const val END_USER_MISSING =
            "This dashboard shows each person their own data. It shows data when it is opened in the application that embeds it."
    }

    private fun openCatalog() {
        page.navigate("$baseUrl/dashboards")
        page.waitForSelector("#dash-list-wrapper")
    }

    @Test
    @Order(1)
    fun `the catalog lists rows - not folders - and a row navigates un-boosted into the workspace`() {
        startTrace()
        val root = ready("dpageto")
        // #987: the charts draw only in a frame large enough for them; the auto-placed 1/12 cell is too small (pinGrid).
        val board = seedBoardWithGrid(root)
        openCatalog()

        // #400: the catalog is a FLAT list of the dashboards the caller may read — folders
        // are NOT its axis (the tree is the sidebar's). One row, linking the workspace.
        page.waitForSelector("#dash-list-wrapper a.tpl-result")
        page.locator("#dash-list-wrapper a.tpl-result").count() shouldBe 1
        page.locator("#dash-list-wrapper a[data-leaf-id='$board']").count() shouldBe 1
        // No tree anywhere on the page: the L3b tree page is retired.
        page.locator("#dash-list-wrapper .tpl-summary").count() shouldBe 0

        // A row NAVIGATES — the URL moves to the workspace and the document is a FULL
        // navigation (the workspace loads the chart engine's files, #987).
        page.click("#dash-list-wrapper a[data-leaf-id='$board']")
        page.waitForURL("**/dashboards/$board")
        page.waitForFunction("() => window.__dpPage && window.__dpPage.ready === true")
        page.locator("#dp-board svg.dp-chart").first().waitFor()
    }

    @Test
    @Order(2)
    fun `the browser's Dashboards panel expands lazily, expands search paths, and clearing returns the tree`() {
        startTrace()
        val root = ready("dpbranch")
        seedBoard(root)
        page.navigate("$baseUrl/dashboard")

        // #554: mounted lazily — nothing on a non-family page; the family's page shows it in the
        // resource browser.
        page.locator("#app-browser").isVisible shouldBe false
        page.locator("#nav-tree-dashboards [role=tree]").count() shouldBe 0
        openBrowserTree("dashboards")
        page.waitForSelector("#nav-tree-dashboards [role=tree]")
        page.waitForSelector("#nav-tree-dashboards [aria-expanded]")
        page.locator("#nav-tree-dashboards").isVisible shouldBe true

        // #400 — the branch's search: a non-empty query swaps the FLAT results into the same
        // nav root (role=listbox), the shared engine serving it with no JS change.
        page.fill("#nav-tree-dashboards input[type=search]", root)
        page.waitForSelector("#nav-tree-dashboards a.dp-tree-activate")
        page.locator("#nav-tree-dashboards a.dp-tree-activate").count() shouldBe 1
        // Clearing the box returns the tree, by construction: the dispatcher answers the
        // empty query with the root level again.
        page.fill("#nav-tree-dashboards input[type=search]", "")
        page.waitForSelector("#nav-tree-dashboards [aria-expanded]")
        // The shared engine's NAV context: the arrows move focus through the tree and navigate
        // nowhere (L3b left this tree unwired for exactly that reason; the context solves it).
        val start = page.url()
        page.focus("#nav-tree-dashboards .dp-tree-rows > [role=treeitem]")
        page.keyboard().press("ArrowRight")
        page.waitForSelector("#nav-tree-dashboards [aria-expanded=true] > .dp-tree-group[aria-busy=false]")
        page.keyboard().press("ArrowDown")
        page.evaluate("() => !!document.activeElement.closest('#nav-tree-dashboards')") shouldBe true
        page.url() shouldBe start
        page.locator("#nav-tree-dashboards [aria-expanded=true]").count() shouldBe 1
        page.locator("#nav-tree-dashboards .dp-tree-group[aria-busy=true]").count() shouldBe 0
    }

    @Test
    @Order(3)
    fun `the board page boots, the events pane shows the completed refresh with its execution link, and no CSP violation`() {
        startTrace()
        val root = ready("dpboard")
        // #987: the charts draw only in a frame large enough for them; the auto-placed 1/12 cell is too small (pinGrid).
        val board = seedBoardWithGrid(root)
        page.navigate("$baseUrl/dashboards/$board")

        // The glue boots the vendored runtime on the real page; the initial action renders.
        page.waitForFunction("() => window.__dpPage && window.__dpPage.ready === true")
        page.waitForFunction("() => window.__dpPage.notifications.some(function (n) { return n.code === 'refresh.completed'; })")
        page.locator("#dp-board svg.dp-chart").first().waitFor()
        page.locator("#dp-board .dp-dashboard-kpi-number").first().waitFor()

        // The refreshes listing moved (#473) into the activity dock's History tab — the same
        // server partial, the same bounded poll. The tab click is part of the moved contract;
        // the pane is hidden until then, so a visible-state wait would hang.
        page.click("[data-dp-dock-tab='history']")
        page.waitForSelector(".dp-refreshes-row")
        val pane = page.locator(".dp-refreshes").first().innerText()
        pane shouldContain "COMPLETED"
        page.locator(".dp-refreshes-executions a[href*='/executions/']").first().waitFor()

        // Zero CSP refusals across the tree page, the board page and the reload.
        drainCspViolations().shouldBeEmpty()
    }

    @Test
    @Order(4)
    fun `disposal - away to the tree and back leaves exactly one instance, and forward again one more`() {
        startTrace()
        val root = ready("dpback")
        val board = seedBoard(root)
        page.navigate("$baseUrl/dashboards/$board")
        page.waitForFunction("() => window.__dpPage && window.__dpPage.ready === true")

        // AWAY: the nav's Dashboards link is a BOOSTED navigation (#580: to the family's
        // overview, an ordinary page); the board document is left.
        page.click("a[data-nav-section='/dashboards']")
        page.waitForURL("**/overview/dashboards")
        page.waitForSelector("[data-overview='dashboards']")

        // BACK: htmx restores its snapshot first (the glue disposed on the way out, so the
        // snapshot is the unmarked shell) and then fetches the page — the settled state is
        // the fetched page's mount, exactly one. (Measured on the suite's earlier runs: a
        // marker-carrying snapshot answered DashboardAlreadyMounted on the re-run init; the
        // bare snapshot swaps in with no script re-run — an empty region until the fetch.)
        page.goBack()
        page.waitForURL("**/dashboards/$board")
        // The settled mount, not a middle state: htmx restores the (unmarked) snapshot first
        // and fetches the page second — the count reaches 1 only when the fetched page's
        // runtime has mounted.
        page.waitForFunction("() => document.querySelectorAll('[data-datapipelines-dashboard]').length === 1")
        page.waitForFunction("() => window.__dpPage && (window.__dpPage.ready || window.__dpPage.code)")
        (page.evaluate("() => window.__dpPage.code") as String?) shouldBe null

        // FORWARD to the tree, BACK again: the same answer on the second traversal — the
        // fresh fetch re-mounts exactly once. Each hop is synchronised on the DOM the hop
        // lands (a boosted restore swaps; no load event fires), never on the URL alone.
        page.goForward()
        page.waitForSelector("[data-overview='dashboards']")
        page.waitForTimeout(250.0) // the boosted swap's own settle before the next history hop
        page.goBack()
        page.waitForURL("**/dashboards/$board")
        page.waitForFunction("() => document.querySelectorAll('[data-datapipelines-dashboard]').length === 1")
        page.waitForFunction("() => window.__dpPage && (window.__dpPage.ready || window.__dpPage.code)")
        (page.evaluate("() => window.__dpPage.code") as String?) shouldBe null
        (page.evaluate("() => document.getElementById('dp-board-refusal').hidden") as Boolean) shouldBe true
    }

    @Test
    @Order(5)
    fun `a viewer executes the board - a promoter without a promotion target sees no boards at all`() {
        startTrace()
        val root = ready("dproles")
        // #987: the charts draw only in a frame large enough for them; the auto-placed 1/12 cell is too small (pinGrid).
        val board = seedBoardWithGrid(root)

        // --- viewer: holds dashboard.read (D50: every reader an executor) and the board runs.
        val viewerEmail = uniqueEmail("dproles-v-" + generatedPassword("u").take(8))
        val viewer = seedLocalUser(viewerEmail, generatedPassword("pw"), mustChange = false, isAdmin = false, role = "viewer")
        seedMember(rootWorkspaceName(), viewerEmail, "viewer")
        val viewerSession = newSession()
        val vpage = viewerSession.page
        vpage.navigate("$baseUrl/login")
        vpage.fill("#login-email", viewer.email)
        vpage.fill("#login-password", viewer.oneTimePassword)
        vpage.click("form button[type=submit]")
        vpage.waitForURL("**/dashboard")
        switchWorkspace(vpage, rootWorkspaceName())
        vpage.navigate("$baseUrl/dashboards/$board")
        vpage.waitForFunction("() => window.__dpPage && window.__dpPage.ready === true")
        vpage.locator("#dp-board svg.dp-chart").first().waitFor()

        // --- promoter: the lens fails closed without a promotion target — the tree is the
        // lens's own sentence, not a lie about emptiness, and the board is the family's 404.
        val promoterEmail = uniqueEmail("dproles-p-" + generatedPassword("u").take(8))
        val promoter = seedLocalUser(promoterEmail, generatedPassword("pw"), mustChange = false, isAdmin = false, role = "promoter")
        seedMember(rootWorkspaceName(), promoterEmail, "promoter")
        val promoterSession = newSession()
        val ppage = promoterSession.page
        ppage.navigate("$baseUrl/login")
        ppage.fill("#login-email", promoter.email)
        ppage.fill("#login-password", promoter.oneTimePassword)
        ppage.click("form button[type=submit]")
        ppage.waitForURL("**/dashboard")
        switchWorkspace(ppage, rootWorkspaceName())
        ppage.navigate("$baseUrl/dashboards")
        // The lens's own sentence (the fail-closed notice), and no row anywhere.
        ppage.waitForSelector("#app-main [data-lens-unavailable]")
        ppage.locator("#app-main a.tpl-result").count() shouldBe 0
        val hidden = ppage.navigate("$baseUrl/dashboards/$board")
        // The family's 404 for a hidden dashboard — the error page, never a board.
        hidden!!.status() shouldBe 404
        (ppage.evaluate("() => window.__dpPage === undefined || window.__dpPage === null") as Boolean) shouldBe true
    }

    @Test
    @Order(6)
    fun `two instances of one dashboard on one page - the page's glue and a test-only second container`() {
        startTrace()
        val root = ready("dptwo")
        val board = seedBoard(root)
        page.navigate("$baseUrl/dashboards/$board")
        page.waitForFunction("() => window.__dpPage && window.__dpPage.ready === true")
        page.evaluate(
            """
            () => {
              const second = document.createElement('div');
              second.id = 'dp-board-2';
              document.body.appendChild(second);
              window.__dpPage2 = { ready: false, instance: null };
              const instance = window.DatapipelinesDashboard.init({
                server: { baseUrl: '', credentials: 'session' },
                dashboard: { id: '$board', version: 'released' },
                container: second,
                adapter: window.DatapipelinesDashboard.adapters(second),
              });
              window.__dpPage2.instance = instance;
              instance.ready.then(function () { window.__dpPage2.ready = true; }, function () {});
            }
            """.trimIndent(),
        )
        page.waitForFunction("() => window.__dpPage2 && window.__dpPage2.ready === true")
        // Independent refreshes; disposing the page's instance leaves the second working.
        page.evaluate("() => window.__dpPage.instance.refresh({ scope: 'targets', targets: ['revenue'] })")
        page.evaluate("() => window.__dpPage2.instance.refresh({ scope: 'targets', targets: ['revenue'] })")
        page.waitForFunction("() => document.querySelectorAll('#dp-board svg.dp-chart, #dp-board-2 svg.dp-chart').length >= 2")
        page.evaluate("() => window.__dpPage.instance.dispose()")
        page.evaluate("() => window.__dpPage2.instance.refresh({ scope: 'all' })")
        page.waitForFunction("() => document.querySelectorAll('#dp-board-2 svg.dp-chart').length > 0")
    }

    @Test
    @Order(7)
    fun `light and dark - the handback screenshots of both pages`() {
        val root = ready("dpshots")
        val board = seedBoardWithGrid(root)

        // The catalog, light then dark.
        openCatalog()
        page.waitForSelector("#dash-list-wrapper a.tpl-result")
        ensureTheme("light")
        page.waitForTimeout(300.0)
        page.screenshot(
            com.microsoft.playwright.Page
                .ScreenshotOptions()
                .setPath(
                    java.nio.file.Paths
                        .get("build", "reports", "dashboards-catalog-light.png"),
                ),
        )
        ensureTheme("dark")
        page.waitForTimeout(300.0)
        page.screenshot(
            com.microsoft.playwright.Page
                .ScreenshotOptions()
                .setPath(
                    java.nio.file.Paths
                        .get("build", "reports", "dashboards-catalog-dark.png"),
                ),
        )

        // The board page, light then dark: the shutter waits for the draws to settle, and the
        // dock's History tab holds the completed row in the shot (#473 — the pane is server-
        // rendered at load; the tab click is the moved contract).
        ensureTheme("light")
        page.navigate("$baseUrl/dashboards/$board")
        page.waitForFunction("() => window.__dpPage && window.__dpPage.ready === true")
        page.waitForFunction("() => window.__dpPage.notifications.some(function (n) { return n.code === 'refresh.completed'; })")
        page.reload()
        page.waitForFunction("() => window.__dpPage && window.__dpPage.ready === true")
        page.click("[data-dp-dock-tab='history']")
        page.waitForSelector(".dp-refreshes-row")
        page.waitForTimeout(500.0)
        page.screenshot(
            com.microsoft.playwright.Page
                .ScreenshotOptions()
                .setPath(
                    java.nio.file.Paths
                        .get("build", "reports", "dashboards-board-light.png"),
                ),
        )
        ensureTheme("dark")
        page.reload()
        page.waitForFunction("() => window.__dpPage && window.__dpPage.ready === true")
        page.waitForTimeout(500.0)
        page.screenshot(
            com.microsoft.playwright.Page
                .ScreenshotOptions()
                .setPath(
                    java.nio.file.Paths
                        .get("build", "reports", "dashboards-board-dark.png"),
                ),
        )
    }

    @Test
    @Order(8)
    fun `a dashboard that reads the end user, opened on the application's page, says why it shows no data (#1124 D8)`() {
        startTrace()
        val root = ready("dpenduser")
        val board = seedParameterisedBoard(root)
        // A historical reader still serves the per-person explanation to someone without View as.
        sql(
            "UPDATE pipeline_versions v SET body_json = jsonb_set(v.body_json, '{parameters,end_user_id}', " +
                "'{\"type\":\"STRING\",\"required\":true}'::jsonb) FROM pipelines p, workspaces w " +
                "WHERE v.pipeline_id = p.id AND p.workspace_id = w.id AND w.name = '${currentWorkspaceName()}' " +
                "AND p.name = '$root/pipelines/by_country'",
        )

        val viewer =
            seedLocalUser(uniqueEmail("dpend-viewer"), generatedPassword("pw"), mustChange = false, isAdmin = false, role = "viewer")
        val workspace = rootWorkspaceName()
        seedMember(workspace, viewer.email, "viewer")
        val viewerPage = newSession().page
        login(viewerPage, viewer.email, viewer.oneTimePassword)
        viewerPage.waitForURL("**/dashboard")
        switchWorkspace(viewerPage, workspace)
        viewerPage.navigate("$baseUrl/dashboards/$board")
        viewerPage.locator("#dp-board-view-as").count() shouldBe 0
        viewerPage.locator("#dp-board-refusal").isVisible shouldBe true
        viewerPage.locator("#dp-board-refusal-message").innerText().trim() shouldBe END_USER_MISSING
        viewerPage.locator("#dp-board-refusal-code").innerText().trim() shouldBe "dashboard.end_user.missing"
    }

    @Test
    @Order(9)
    fun `View as stays idle until pick and clears both people before navigation history`() {
        startTrace()
        val board = seedViewAsBoard()
        val versioned = mutableListOf<String>()
        page.onRequest { request -> if ("/dashboards/$board/runtime/" in request.url()) versioned += request.url() }
        page.navigate("$baseUrl/dashboards/$board")
        page.locator("[data-dp-choose-person]").innerText() shouldBe "Choose who to view this dashboard as."
        versioned.shouldBeEmpty()

        findPeople()
        page.locator("#dp-board-people [role=option]").first().innerText() shouldBe "Person <b>First</b>"
        page.locator("#dp-board-people b").count() shouldBe 0
        leaveViewAsAndCheckSnapshot(board)
        page.goBack()
        page.waitForSelector("[data-dp-choose-person]")
        page.locator("#dp-board-person").inputValue() shouldBe ""
        findPeople()
        page.keyboard().press("ArrowDown")
        page.keyboard().press("Enter")
        page.locator("[data-dp-person-label]").innerText() shouldBe "Viewing as Person <b>First</b>"
        expectPerson("North")
        page.url() shouldBe "$baseUrl/dashboards/$board"

        findPeople()
        page.keyboard().press("ArrowUp")
        page.keyboard().press("Enter")
        page.locator("[data-dp-person-label]").innerText() shouldBe "Viewing as Person Second"
        expectPerson("South")
        versioned.all { it.endsWith("?version=1") } shouldBe true
        val copied = page.url()
        copied shouldBe "$baseUrl/dashboards/$board"

        leaveViewAsAndCheckSnapshot(board)
        val sends = versioned.size
        page.goBack()
        expectIdleView()
        page.goForward()
        page.waitForURL("**/overview/dashboards")
        page.navigate(copied)
        expectIdleView()
        page.reload()
        expectIdleView()
        versioned.size shouldBe sends
        page.url().substringAfter("/dashboards/") shouldBe board
    }

    private fun leaveViewAsAndCheckSnapshot(board: String) {
        page.click("a[data-nav-section='/dashboards']")
        page.waitForURL("**/overview/dashboards")
        val saved = page.evaluate("() => sessionStorage.getItem('htmx-history-cache') || ''") as String
        saved shouldContain "/dashboards/$board"
        for (marker in listOf("view-as-alpha", "view-as-beta", "Person Second", "Person <b>First", "Person &lt;b&gt;First")) {
            saved shouldNotContain marker
            withClue("client storage and cookies contain identity marker $marker") {
                page.evaluate(
                    "(marker) => JSON.stringify([localStorage, sessionStorage, document.cookie]).includes(marker)",
                    marker,
                ) shouldBe
                    false
            }
        }
    }

    private fun expectIdleView() {
        page.waitForSelector("[data-dp-choose-person]")
        page.locator("#dp-board .dp-dashboard-card").count() shouldBe 0
        page.locator("#dp-board-filters .dp-dashboard-parameter").count() shouldBe 0
        page.locator("#dp-board-person").inputValue() shouldBe ""
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    @Order(10)
    fun `runtime and search keep the opened version after the current release moves`(explicit: Boolean) {
        startTrace()
        val board = seedViewAsBoard()
        val path = "/api/v1/dashboards/$board"
        val observed = mutableListOf<Pair<String, String?>>()
        page.onRequest { request ->
            val uri = URI.create(request.url())
            when {
                uri.path.startsWith("$path/runtime/") -> {
                    observed += uri.path.removePrefix("$path/runtime/") to uri.query
                }

                uri.path == "$path/end-users/search" -> {
                    val version = JsonParser.parseString(request.postData()).asJsonObject.get("version")
                    observed += "search" to version?.toString()
                }
            }
        }
        val url = "$baseUrl/dashboards/$board" + if (explicit) "?version=1" else ""
        page.navigate(url)
        page.locator("[data-dp-choose-person]").isVisible shouldBe true
        page.locator("#dp-board").getAttribute("data-dp-dashboard-version") shouldBe "1"
        observed.shouldBeEmpty()
        moveViewAsRelease(board)

        findPeople()
        page.keyboard().press("ArrowDown")
        page.keyboard().press("Enter")
        expectPerson("North")

        val refresh = Predicate<String> { URI.create(it).path == "$path/runtime/visualizations" }
        // Hold a second refresh before the response so Stop must abort an outstanding request.
        page.route(refresh) { }
        try {
            page.waitForRequest({ refresh.test(it.url()) }) {
                page.evaluate("() => { window.__dpPage.instance.refresh({ scope: 'all' }).catch(() => {}); }")
            }
            val abort =
                page.waitForRequest({ request ->
                    val pathname = URI.create(request.url()).path
                    pathname.startsWith("$path/runtime/refreshes/") && pathname.endsWith("/abort")
                }) { page.locator("[data-dp-view-as-stop]").click() }
            abort.headers()["dp-end-user-id"] shouldBe null
        } finally {
            page.unroute(refresh)
        }
        page.locator("[data-dp-viewing]").isVisible shouldBe false
        page.locator("#dp-board .dp-dashboard-card").count() shouldBe 0
        page.locator("#dp-board-filters .dp-dashboard-parameter").count() shouldBe 0
        page.evaluate("() => document.activeElement.id") shouldBe "dp-board-person"

        val byRoute = observed.groupBy({ (route) -> if (route.endsWith("/abort")) "abort" else route }, { it.second })
        byRoute.keys shouldBe setOf("search", "config", "parameters", "visualizations", "abort")
        byRoute.getValue("search").toSet() shouldBe setOf("1")
        for (route in listOf("config", "parameters", "visualizations", "abort")) {
            byRoute.getValue(route).toSet() shouldBe setOf("version=1")
        }
    }

    private fun moveViewAsRelease(board: String) {
        sql(
            "INSERT INTO dashboard_versions (dashboard_id, version, body_json, status, body_hash, released_at, released_by, created_by) " +
                "SELECT dashboard_id, 2, body_json - 'end_user_lookup', status, 'view-as-moved', NOW(), released_by, created_by " +
                "FROM dashboard_versions WHERE dashboard_id = '$board'::uuid AND version = 1",
        )
        sql("UPDATE dashboards SET current_version = 2 WHERE id = '$board'::uuid")
        val current = page.request().get("$baseUrl/api/v1/dashboards/$board/runtime/config")
        current.status() shouldBe 200
        JsonParser
            .parseString(current.text())
            .asJsonObject
            .getAsJsonObject("data")
            .getAsJsonObject("dashboard")
            .get("version")
            .asInt shouldBe 2
    }

    @Test
    @Order(11)
    fun `a search expiry uses the shared sign-in path before the runtime mounts`() {
        startTrace()
        val board = seedViewAsBoard()
        val path = "/api/v1/dashboards/$board"
        val runtimeRequests = mutableListOf<String>()
        page.onRequest { request ->
            if (URI.create(request.url()).path.startsWith("$path/runtime/")) runtimeRequests += request.url()
        }
        page.navigate("$baseUrl/dashboards/$board")
        page.context().clearCookies(BrowserContext.ClearCookiesOptions().setName("dp_session"))
        val refused =
            page.waitForResponse({ response -> URI.create(response.url()).path == "$path/end-users/search" }) {
                page.fill("#dp-board-person", "Person")
            }
        refused.status() shouldBe 401
        page.waitForURL("$baseUrl/login?error=expired")
        runtimeRequests.shouldBeEmpty()
    }

    @Test
    @Order(12)
    fun `typing below the minimum invalidates a delayed answer and equal labels stay distinct`() {
        startTrace()
        val board = seedViewAsBoard()
        page.navigate("$baseUrl/dashboards/$board")
        page.waitForSelector("#dp-board-person:enabled")
        holdFirstSearch()
        page.fill("#dp-board-person", "Old search")
        page.waitForFunction("() => typeof window.completeOldSearch === 'function'")
        page.fill("#dp-board-person", "P")
        page.evaluate("() => window.completeOldSearch()")
        page.waitForFunction("() => window.oldSearchDecoded === true")
        page.locator("#dp-board-person").getAttribute("aria-expanded") shouldBe "false"
        page.locator("#dp-board-people [role=option]").count() shouldBe 0

        page.fill("#dp-board-person", "Equal labels")
        page.waitForSelector("#dp-board-people [role=option]:nth-child(2)")
        page.locator("#dp-board-people [role=option]").allTextContents() shouldBe listOf("Same person label", "Same person label")
        page.keyboard().press("ArrowUp")
        page.keyboard().press("Enter")
        expectPerson("South")
        page.evaluate("() => document.activeElement.id") shouldBe "dp-board-person"
    }

    private fun holdFirstSearch() {
        page.evaluate(
            """() => {
              const send = window.fetch.bind(window);
              const answer = {end_users: [
                {value: 'view-as-alpha', display_value: 'Same person label'},
                {value: 'view-as-beta', display_value: 'Same person label'}
              ], truncated: false};
              window.fetch = (url, options) => {
                if (!String(url).endsWith('/end-users/search')) return send(url, options);
                if (JSON.parse(options.body).search !== 'Old search') {
                  return Promise.resolve({ok: true, json: () => Promise.resolve(answer)});
                }
                return new Promise(resolve => {
                  window.completeOldSearch = () => {
                    resolve({ok: true, json: () => Promise.resolve(answer)});
                    requestAnimationFrame(() => { window.oldSearchDecoded = true; });
                  };
                });
              };
            }""",
        )
    }

    @Test
    @Order(13)
    fun `capture the searching and active View as states`() {
        startTrace()
        desktopBoard(height = 960)
        val board = seedViewAsBoard()
        page.navigate("$baseUrl/dashboards/$board")
        findPeople()
        page.screenshot(Page.ScreenshotOptions().setPath(Path.of("build", "reports", "view-as-searching.png")))
        page.keyboard().press("ArrowDown")
        page.keyboard().press("Enter")
        expectPerson("North")
        page.screenshot(Page.ScreenshotOptions().setPath(Path.of("build", "reports", "view-as-viewing.png")))
    }

    private fun findPeople() {
        page.fill("#dp-board-person", "Person")
        page.waitForSelector("#dp-board-people [role=option]:nth-child(2)")
    }

    private fun expectPerson(region: String) {
        page.waitForFunction("(region) => document.querySelector('#dp-board .dp-chart')?.textContent.includes(region)", region)
        page.locator("#dp-board-filters .dp-dashboard-parameter select option:checked").textContent() shouldBe region
    }

    private fun seedViewAsBoard(): String {
        val root = ready("dpendview")
        val board = seedParameterisedBoard(root)
        pinGrid(board, """[{"name":"countrychart","x":0,"y":0,"w":12,"h":6}]""")
        val datasource = registerSourceDatasource()
        val people = "test/${root}_people.sql"
        val picker = "test/${root}_view_filters.sql"
        createTemplate(
            people,
            "SELECT id AS value, label AS display_value " +
                "FROM (VALUES ('view-as-alpha', 'Person <b>First</b>'), ('view-as-beta', 'Person Second')) AS people(id, label) " +
                "WHERE strpos(label, :search) > 0 ORDER BY id",
        )
        createTemplate(
            picker,
            "SELECT CASE WHEN :end_user_id = 'view-as-alpha' THEN 'North' ELSE 'South' END AS value, " +
                "CASE WHEN :end_user_id = 'view-as-alpha' THEN 'North' ELSE 'South' END AS display_value, " +
                "true AS is_default ORDER BY value",
        )
        sql(
            "UPDATE template_versions v SET status = 'RELEASED', released_at = NOW(), released_by = v.created_by " +
                "FROM templates t WHERE t.id = v.template_id AND t.name IN ('$people', '$picker')",
        )
        sql(
            "UPDATE parameter_set_versions v SET body_json = jsonb_set(v.body_json, '{parameters,0,source}', " +
                """'{"template":{"id":"$picker","version":1},"datasource":"$datasource"}'::jsonb) """ +
                "FROM parameter_sets s WHERE s.id = v.parameter_set_id AND s.name = '$root/parameters/geo'",
        )
        sql(
            "UPDATE dashboard_versions SET body_json = jsonb_set(body_json, '{end_user_lookup}', " +
                """'{"template":{"id":"$people","version":1},"datasource":"$datasource"}'::jsonb) """ +
                "WHERE dashboard_id = '$board'::uuid",
        )
        return board
    }

    // ------------------------------------------------------------------ fixtures

    /** The workspace `ready(slug)` created — its name is the root the fixtures live under. */
    private fun rootWorkspaceName(): String = currentWorkspaceName()

    private fun currentWorkspaceName(): String =
        page.evaluate("() => document.getElementById('workspace-switcher').selectedOptions[0].text") as String

    /** One membership row, granted before the member's first login (AuthCache holds memberships). */
    private fun seedMember(
        workspaceName: String,
        email: String,
        role: String,
    ) {
        java.sql.DriverManager
            .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
            .use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        """
                        INSERT INTO workspace_members (workspace_id, user_id, role)
                        SELECT w.id, u.id, '$role'
                          FROM workspaces w, users u
                         WHERE w.name = '$workspaceName' AND u.email = '$email'
                        """.trimIndent(),
                    )
                }
            }
    }

    /** The chrome's switcher, synchronised on the badge's workspace NAME (the 273 pattern). */
    private fun switchWorkspace(
        target: com.microsoft.playwright.Page,
        workspaceName: String,
    ) {
        target.waitForSelector("#workspace-switcher")
        target.selectOption(
            "#workspace-switcher",
            arrayOf(workspaceName),
            com.microsoft.playwright.Page
                .SelectOptionOptions()
                .setForce(true),
        )
        target.waitForFunction("() => document.querySelector('.app-ws b')?.textContent?.trim() === '$workspaceName'")
    }
}
