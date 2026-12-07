package co.datapipelines.browser

import com.jayway.jsonpath.JsonPath
import com.microsoft.playwright.Page
import com.microsoft.playwright.Route
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Paths
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The promotion page in a REAL browser — the transfer-family rows (#10 L1c), #791's lake toasts and, since #523, the
 * press as STEPS and its held result (§F): the [PromotionSetsBrowserTest] shape, a seeded workspace admin signs in,
 * opens `/promotion`, ticks rows and presses Promote.
 *
 * The higher environment is a STUB on a loopback port (the browser harness boots ONE app per spec class). It is a
 * level-2 target unless a case asks for level 1 (#879): its inventory says `promotion_steps` and reports in
 * `stored_releases` exactly what it stored — the API arm too at level 2 — so a released object here is a row until the
 * stub stores it (R2a). An API step is answered like any other, its object row of family `api_endpoint` named by the
 * route key; the two key numbers of a created route are the case's own, scripted as the answer's extra members. Its
 * push context answers each step with a valid step answer built from the request — one `objects` row per object in
 * the order of its first entry, each release `added` (or `unchanged` when stored with the same hash), `object_created`
 * when the stub did not store the object before — and stores what it answered. A case can script the replies of its
 * next pushes, in order: an answer with extra members (#791's `lake_warnings`), a refusal, a dropped reply (the
 * connection closed with no answer), or an answer HELD until the test releases it. Every push body is kept for the
 * case. Its inventory is never cached (`inventory-cache-ttl-seconds` 0), so no page shows another case's inventory.
 *
 * `run-budget-seconds` is booted at its smallest, 1 (A22's pause): the press's other cases send at most four steps to a
 * loopback stub, each well inside it. The held case never sleeps for a fixed time to let the server get somewhere: it
 * waits for the stub to have RECEIVED the step, then holds it until its own clock says the budget has passed since
 * then, and releases it in a `finally`.
 *
 * The visualization and dashboard fixtures are released BY SQL — the rows a real release writes (V42) stamped directly,
 * the L2 fixtures' precedent. The pipelines and templates are released over REST.
 */
@Suppress("LargeClass") // one stub target and one booted app per spec class; a split boots both again per part
class PromotionTransferBrowserTest : BrowserSuite() {
    @BeforeEach
    fun freshScript() {
        script.clear()
        pushBodies.clear()
        stubLevel = API_LEVEL
        lakeMember = false
        lakeState.set("available")
        questionBodies.clear()
        requestLog.clear()
    }

    // ------------------------------------------------------------------ #879: an API ticked alone, and the level-1 line

    /**
     * #879 (§F, A25) — an API ticked alone is promoted: its pipeline and template travel first as prerequisites, then
     * its own step, and the block shows, inside the API's object element, `GET`, the path, and the ONE sentence the
     * stub's two numbers give — the element's whole text equals that sentence. Three routes, one per `data-case`. A
     * reload of the result URL shows no block.
     */
    @Test
    fun `an API ticked alone is promoted - the block shows the sentence its two numbers give, one route per case`() {
        val fixture = promotableFixture("api")
        val cases =
            listOf(
                Triple("callable", 1 to 1, "1 key there can call this API now"),
                Triple("unbound", 0 to 0, "No key can call it yet: nothing is bound at or above it. An administrator there binds a key."),
                Triple(
                    "no-live-key",
                    0 to 1,
                    "No key can call it yet: the folder that decides is bound, but none of its keys is live. An administrator " +
                        "there binds a live key.",
                ),
            )
        cases.forEachIndexed { index, (case, numbers, sentence) ->
            val path = "/txk/v1/${fixture.suffix}/r$index"
            publishGet(path, fixture.pipeline)
            val prerequisites = if (index == 0) 2 else 0
            repeat(prerequisites) { script += Reply.Answer() }
            script += Reply.Answer(""","callable_keys":${numbers.first},"bound_nodes":${numbers.second}""")

            press(listOf("endpoint" to path), expectedPushes = prerequisites + 1)

            JsonPath.read<List<Map<String, Any?>>>(pushBodies.last(), "$.endpoints").map { it["path"] } shouldBe listOf(path)
            val api = page.locator("[data-promotion-step=applied] [data-promotion-object]").last()
            api.locator("[data-promotion-api-method]").innerText() shouldBe "GET"
            api.locator("[data-promotion-api-path]").innerText() shouldBe path
            val keys = api.locator("[data-promotion-api-keys]")
            keys.count() shouldBe 1
            keys.getAttribute("data-case") shouldBe case
            keys.innerText().trim() shouldBe sentence
            page.content() shouldNotContain "binds a key first"
        }
        page.reload()
        page.waitForSelector("#app-main")
        page.locator("[data-promotion-result]").count() shouldBe 0
    }

    /** #879 (A19) — the same page against a stub at level 1 shows the line and no API table, an API published here. */
    @Test
    fun `a level-1 target - the page shows the line and no API table`() {
        val fixture = promotableFixture("lvl1")
        publishGet("/txk/v1/${fixture.suffix}/one", fixture.pipeline)
        stubLevel = 1

        page.navigate("$baseUrl/promotion")
        page.waitForSelector("#app-main")

        page.locator("[data-promotion-apis-note]").count() shouldBe 1
        page.locator("[data-promotion-apis-note]").innerText().trim() shouldBe
            "APIs are not listed: this target does not accept API promotion yet"
        page.locator("[data-promotion-endpoints]").count() shouldBe 0
        page.locator("form input[name=endpoint]").count() shouldBe 0
    }

    @Test
    fun `the page offers the transfer families to a promoter, light and dark`() {
        startTrace()
        val admin = remember(seedLocalUser(uniqueEmail("promo-tx-admin"), generatedPassword("pw"), mustChange = false))
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")

        val suffix = "p" + suffix()
        postForBody(
            sessionAuth(),
            "/api/v1/datasources",
            """{"name": "tx-ds-$suffix", "display_name": "Transfer rows", "dialect": "H2",
               "jdbc_url": "jdbc:h2:mem:tx_$suffix;DB_CLOSE_DELAY=-1", "username": "sa", "password": "sa"}""",
            expected = 201,
        )
        val pipeline = createReleasedPipelineFixture(suffix)
        createReleasedVisualization(suffix)
        createReleasedDashboard(suffix, pipeline)

        // The promoter sees the family tables inside the form, with the same Send column.
        page.navigate("$baseUrl/promotion")
        page.waitForSelector("#app-main h2:has-text('Visualizations')")
        // The reused browser database holds earlier runs' objects too (each a row) — the assertion is THIS run's rows,
        // pinned by value, the 313 test's shape.
        page.locator("form input[name=visualization][value=\"tx-viz/$suffix\"]").count() shouldBe 1
        page.locator("form table[data-promotion-visualizations=send] th:has-text('Send')").count() shouldBe 1
        page.locator("form input[name=dashboard][value=\"tx-dash/$suffix\"]").count() shouldBe 1
        page.locator("form table[data-promotion-dashboards=send] th:has-text('Send')").count() shouldBe 1
        // #523 — the fifth table: the template the pipeline pins is a row of its own.
        page.locator("form input[name=template][value=\"tx-tpl-$suffix/rows.sql\"]").count() shouldBe 1
        page.locator("form table[data-promotion-templates=send] th:has-text('Send')").count() shouldBe 1

        // One form, one submit — every family's checkboxes ride the same form.
        page.locator("form button[data-verb=promote]").count() shouldBe 1

        // Light and dark, per the screens contract.
        ensureTheme("light")
        screenshot("promotion-transfer-light")
        ensureTheme("dark")
        screenshot("promotion-transfer-dark")
    }

    @Test
    fun `a non-promoter reads the family rows with no input anywhere`() {
        // The datasource is a workspace-admin fixture (datasource.manage); the AUTHOR builds the rest —
        // templates, pipelines, visualizations and dashboards are all author verbs.
        val admin = remember(seedLocalUser(uniqueEmail("promo-tx-admin2"), generatedPassword("pw"), mustChange = false))
        val author =
            remember(
                seedLocalUser(
                    uniqueEmail("promo-tx-author"),
                    generatedPassword("pw"),
                    mustChange = false,
                    isAdmin = false,
                    role = "author",
                ),
            )
        val suffix = "a" + suffix()
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")
        postForBody(
            sessionAuth(),
            "/api/v1/datasources",
            """{"name": "tx-ds-$suffix", "display_name": "Transfer rows", "dialect": "H2",
               "jdbc_url": "jdbc:h2:mem:txa_$suffix;DB_CLOSE_DELAY=-1", "username": "sa", "password": "sa"}""",
            expected = 201,
        )
        // The author signs in on a FRESH context (the admin's page cannot reach /login again) and
        // walks there: the reader arm's subject is what a non-promoter sees.
        val readerPage = newSession().page
        readerPage.navigate("$baseUrl/login")
        readerPage.fill("#login-email", author.email)
        readerPage.fill("#login-password", author.oneTimePassword)
        readerPage.click("form button[type=submit]")
        readerPage.waitForURL("**/dashboard")

        val pipeline = createReleasedPipelineFixture(suffix)
        createReleasedVisualization(suffix)
        createReleasedDashboard(suffix, pipeline)

        readerPage.navigate("$baseUrl/promotion")
        readerPage.waitForSelector("table[data-promotion-plan-visualizations=read-only]")
        readerPage.content() shouldContain "tx-viz/$suffix"
        readerPage.content() shouldContain "tx-dash/$suffix"
        readerPage.locator("table[data-promotion-plan-templates=read-only]").innerText() shouldContain "tx-tpl-$suffix/rows.sql"
        // The reader arm: no form, no checkbox — the same content, no control the server would refuse.
        val main = readerPage.locator("main").innerHTML()
        main.contains("<form") shouldBe false
        main.contains("name=\"visualization\"") shouldBe false
        main.contains("name=\"dashboard\"") shouldBe false
        main.contains("name=\"template\"") shouldBe false
    }

    // ------------------------------------------------------------------ #523 the press as steps (§F)

    /**
     * A template ticked alone is ONE step. The redirect's GET is held back (aborted by the test) so that the result URL
     * can first be opened in ANOTHER session: it shows no block and takes nothing. This session then shows the block from
     * the taken entry, and a reload of the same URL shows no block and no toast.
     */
    @Test
    fun `a template ticked alone is promoted - the block says so, another session takes nothing, a reload shows nothing`() {
        startTrace()
        val admin = remember(seedLocalUser(uniqueEmail("promo-tpl"), generatedPassword("pw"), mustChange = false))
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")
        val template = createReleasedTemplate("tpl" + suffix())

        val resultUrl = pressHoldingTheRedirect(listOf("template" to template))

        resultUrl shouldStartWith "$baseUrl/promotion?ok=promoted&result="
        pushBodies.size shouldBe 1
        armNames(pushBodies.single(), "templates") shouldBe listOf(template)
        armNames(pushBodies.single(), "pipelines") shouldBe emptyList()

        // Another session (a second promoter of the workspace) opens the URL first: no block, no toast, nothing taken.
        val other = remember(seedLocalUser(uniqueEmail("promo-tpl-other"), generatedPassword("pw"), mustChange = false))
        val otherPage = newSession().page
        login(otherPage, other.email, other.oneTimePassword)
        otherPage.waitForURL("**/dashboard")
        otherPage.navigate(resultUrl)
        otherPage.waitForSelector("#app-main")
        otherPage.locator("[data-promotion-result]").count() shouldBe 0
        otherPage.locator(".ds-toast").count() shouldBe 0

        page.navigate(resultUrl)
        val block = page.locator("[data-promotion-result]")
        block.waitFor()
        block.getAttribute("data-state") shouldBe "completed"
        page.locator("[data-promotion-step=applied]").count() shouldBe 1
        val applied = page.locator("[data-promotion-step=applied] [data-promotion-object]").innerText()
        applied shouldContain template
        applied shouldContain "created"
        applied shouldContain "v1"
        applied shouldContain "added"
        page.locator("[data-promotion-step=stopped]").count() shouldBe 0
        page.locator("[data-promotion-step=not-attempted]").count() shouldBe 0
        page.locator(".ds-toast-success").count() shouldBe 1

        page.reload()
        page.waitForSelector("#app-main")
        page.locator("[data-promotion-result]").count() shouldBe 0
        page.locator(".ds-toast").count() shouldBe 0
        // The stub stores it now: N = T, so the template is no longer a row.
        page.locator("form input[name=template][value=\"$template\"]").count() shouldBe 0
    }

    @Test
    fun `a run the target refuses at its second step shows applied, stopped and not attempted`() {
        val first = promotableFixture("s1")
        val second = createReleasedPipelineFixture("s2" + suffix(), datasource = first.datasource)
        script += Reply.Answer()
        script +=
            Reply.Refuse(
                409,
                """{"schema_version":1,"correlation_id":"stub","error":{"code":"template.version.conflict",""" +
                    """"message":"Version 1 of this template is stored on the target with other content.","details":{}}}""",
            )

        press(listOf("name" to first.pipeline, "name" to second), expectedPushes = 2)

        val block = page.locator("[data-promotion-result]")
        block.getAttribute("data-state") shouldBe "stopped"
        page.locator("[data-promotion-planned-steps]").innerText() shouldBe "4"
        page.locator("[data-promotion-step=applied]").count() shouldBe 1
        val stopped = page.locator("[data-promotion-step=stopped]")
        stopped.getAttribute("data-kind") shouldBe "refused"
        stopped.innerText() shouldContain "template.version.conflict"
        stopped.innerText() shouldContain "Version 1 of this template is stored on the target with other content."
        page.locator("[data-promotion-step=not-attempted]").count() shouldBe 2
        page.locator("[data-promotion-step=not-attempted]").allInnerTexts().joinToString(" ").let {
            it shouldContain first.pipeline
            it shouldContain second
        }
        page.locator(".ds-toast-danger").count() shouldBe 1
        page.locator(".ds-toast-danger").innerText() shouldContain "Promotion stopped"
        page.locator(".ds-toast-success").count() shouldBe 0
    }

    @Test
    fun `a reply the target drops by closing the connection shows unknown`() {
        val admin = remember(seedLocalUser(uniqueEmail("promo-drop"), generatedPassword("pw"), mustChange = false))
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")
        val template = createReleasedTemplate("drop" + suffix())
        script += Reply.Drop

        press(listOf("template" to template), expectedPushes = 1)

        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "stopped"
        val stopped = page.locator("[data-promotion-step=stopped]")
        stopped.getAttribute("data-kind") shouldBe "unknown"
        stopped.innerText() shouldContain template
        stopped.innerText() shouldContain "unknown: the target may or may not have saved it; press Promote again"
        stopped.innerText() shouldNotContain "cannot be delivered"
        page.locator("[data-promotion-step=applied]").count() shouldBe 0
        page.locator(".ds-toast-danger").count() shouldBe 1
        page.locator(".ds-toast-success").count() shouldBe 0
    }

    /**
     * A22 (layer B) — a press paused after a dashboard's pipelines: the dashboard pins the pipeline and the chart, so the
     * plan is the pipeline's template, the pipeline, the chart, the dashboard. The stub holds the pipeline's answer until
     * the one-second budget has passed: that step finishes, none starts after it. The first step's answer carries 51 lake
     * warnings with 50 rows, so the paused toast carries the sentence with both numbers. Reloaded as the promoter, the
     * dashboard is still a row; ticked alone, the press sends the rest and completes.
     */
    @Test
    fun `A22 - a press paused after a dashboard's pipelines leaves the dashboard a row, and ticked again it completes`() {
        val fixture = promotableFixture("pz")
        createReleasedVisualization(fixture.suffix)
        createReleasedDashboard(fixture.suffix, fixture.pipeline)
        val dashboard = "tx-dash/${fixture.suffix}"
        val held = Reply.Hold()
        script += Reply.Answer(lakeWarnings(51, 50))
        script += held

        page.navigate("$baseUrl/promotion")
        tickOnly(listOf("dashboard" to dashboard))
        page.locator("form button[data-verb=promote]").click()
        try {
            held.received.await(HOLD_WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
            // Held past the budget by the test's own clock: the budget opened before the stub received this step.
            val until = held.receivedAtNanos.get() + TimeUnit.SECONDS.toNanos(BUDGET_SECONDS) + HOLD_MARGIN_NANOS
            while (System.nanoTime() < until) Thread.onSpinWait()
        } finally {
            held.release.countDown()
        }
        page.waitForURL(java.util.function.Predicate { url -> url.contains("/promotion?ok=") || url.contains("/promotion?error=") })
        pushBodies.size shouldBe 2

        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "paused"
        page.locator("[data-promotion-step=applied]").count() shouldBe 2
        page.locator("[data-promotion-step=not-attempted]").count() shouldBe 2
        page.locator("[data-promotion-step=not-attempted]").allInnerTexts().joinToString(" ") shouldContain dashboard
        page.locator("[data-promotion-paused]").innerText() shouldContain "2 step(s) remain"
        val toast = page.locator(".ds-toast-warning")
        toast.count() shouldBe 1
        toast.innerText() shouldContain "Promotion paused"
        toast.innerText() shouldContain
            "51 lake table name(s) in the steps already sent resolve to a different table on the target; the result below lists 50 of them."
        page.content() shouldNotContain "Promoted with warnings"
        page.locator(".ds-toast-success").count() shouldBe 0

        // Reloaded as the promoter: the dashboard is still a row (the target lacks it); the pipeline it uses is not.
        page.navigate("$baseUrl/promotion")
        page.locator("form input[name=dashboard][value=\"$dashboard\"]").count() shouldBe 1
        page.locator("form input[name=name][value=\"${fixture.pipeline}\"]").count() shouldBe 0
        press(listOf("dashboard" to dashboard), expectedPushes = 2)
        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
        armNames(pushBodies[2], "visualizations") shouldBe listOf("tx-viz/${fixture.suffix}")
        armNames(pushBodies[3], "dashboards") shouldBe listOf(dashboard)
    }

    // ------------------------------------------------------------------ #791 the lake toasts, as steps

    @Test
    fun `51 lake warnings - one warning toast, no success toast, the exact count and three samples as text, light and dark`() {
        listOf("light", "dark").forEach { theme ->
            pushBodies.clear()
            // One promoter for both presses: each press takes its own result once, so each theme gets its own fixture.
            val fixture = promotableFixture("w$theme", signIn = theme == "light")
            ensureTheme(theme)
            script += Reply.Answer()
            script += Reply.Answer(lakeWarnings(51, 50, firstName = "tx/<b>bold</b>&co"))

            press(listOf("name" to fixture.pipeline), expectedPushes = 2)
            armNames(pushBodies[1], "pipelines") shouldBe listOf(fixture.pipeline)

            val toast = page.locator(".ds-toast-warning")
            toast.first().waitFor()
            toast.count() shouldBe 1
            page.locator(".ds-toast-success").count() shouldBe 0
            val text = toast.first().innerText()
            text shouldContain "Promoted with warnings"
            text shouldContain "51 lake table name(s) resolve to a different table on the target"
            text shouldContain "lists 50 of them (pipeline.promotion.lake_warnings)"
            text shouldContain "events in tx/<b>bold</b>&co v3: north.events here, south.events on the target"
            text shouldContain "events in tx/row_1 v3: north.events here, south.events on the target"
            text shouldContain "events in tx/row_2 v3: north.events here, south.events on the target"
            (text.contains("tx/row_3 ")) shouldBe false
            // The name is TEXT: no element was made of it.
            page.locator(".ds-toast-warning .ds-toast-body b").count() shouldBe 0
            page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
            screenshot("promotion-lake-warnings-$theme")
        }
    }

    @Test
    fun `a lake_table_unavailable refusal at the pipeline's step - a stopped block with the target's code and one danger toast`() {
        val fixture = promotableFixture("r")
        script += Reply.Answer()
        script +=
            Reply.Refuse(
                409,
                """{"schema_version":1,"correlation_id":"stub","error":{"code":"pipeline.promotion.lake_table_unavailable",""" +
                    """"message":"The batch reads 1 lake table name(s) this deployment cannot serve (events).",""" +
                    """"details":{"unavailable":[],"unavailable_truncated":false}}}""",
            )

        press(listOf("name" to fixture.pipeline), expectedPushes = 2)

        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "stopped"
        val stopped = page.locator("[data-promotion-step=stopped]")
        stopped.innerText() shouldContain "pipeline.promotion.lake_table_unavailable"
        stopped.innerText() shouldContain "The batch reads 1 lake table name(s) this deployment cannot serve (events)."
        stopped.innerText() shouldContain fixture.pipeline
        page.locator("[data-promotion-step=applied]").count() shouldBe 1
        val toast = page.locator(".ds-toast-danger")
        toast.count() shouldBe 1
        toast.innerText() shouldContain "Promotion stopped"
        page.locator(".ds-toast-success").count() shouldBe 0
    }

    @Test
    fun `a reply without lake_warnings - an older receiver - shows the success toast and no warning`() {
        val fixture = promotableFixture("o")
        script += Reply.Answer()
        script += Reply.Answer()

        press(listOf("name" to fixture.pipeline), expectedPushes = 2)

        page.locator(".ds-toast-success").first().waitFor()
        page.locator(".ds-toast-success").count() shouldBe 1
        page.locator(".ds-toast-warning").count() shouldBe 0
        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
    }

    @Test
    fun `51 lake warnings on the first step and a refusal at the second - the stopped toast has both numbers, 50 rows under it`() {
        val fixture = promotableFixture("ws")
        script += Reply.Answer(lakeWarnings(51, 50))
        script +=
            Reply.Refuse(
                409,
                """{"schema_version":1,"correlation_id":"stub","error":{"code":"pipeline.import.version_conflict",""" +
                    """"message":"Version 1 of this pipeline is stored on the target with other content.","details":{}}}""",
            )

        press(listOf("name" to fixture.pipeline), expectedPushes = 2)

        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "stopped"
        page.locator("[data-promotion-step=applied] [data-promotion-lake-warnings] li").count() shouldBe 50
        page.locator("[data-promotion-step=applied] [data-promotion-lake-note]").innerText() shouldBe "51 in all; 50 listed"
        val toast = page.locator(".ds-toast-danger")
        toast.count() shouldBe 1
        toast.innerText() shouldContain
            "51 lake table name(s) in the steps already sent resolve to a different table on the target; the result below lists 50 of them."
        page.content() shouldNotContain "Promoted with warnings"
        page.locator(".ds-toast-success").count() shouldBe 0
    }

    // ------------------------------------------------------------------ #792 the lake question inside Promote

    /**
     * #792 (§D case 1) — the target answers `absent` for the lake table the pipeline reads: the press is refused before
     * any push — the refused block with the offender's marked line, ONE danger toast, ONE question, ZERO pushes. Light
     * and dark, each photographed (one fixture per theme: each press takes its own result once).
     */
    @Test
    fun `the target answers absent - refused before any push, the marked line and the danger toast, light and dark`() {
        listOf("light", "dark").forEach { theme ->
            questionBodies.clear()
            requestLog.clear()
            val fixture = lakeFixture("la$theme", signIn = theme == "light")
            ensureTheme(theme)
            lakeMember = true
            lakeState.set("absent")

            press(listOf("name" to fixture.pipeline), expectedPushes = 0)

            page.url() shouldContain "error="
            questionBodies.size shouldBe 1
            requestLog shouldBe listOf("question")
            page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "refused"
            page.locator("[data-promotion-result]").innerText() shouldContain LAKE_CODE
            val line = page.locator("[data-promotion-offenders] li")
            line.count() shouldBe 1
            line.innerText() shouldContain "pipeline ${fixture.pipeline}: $LAKE_CODE"
            page.locator("[data-promotion-lake-table]").innerText() shouldBe "${fixture.datasource}: north.events (absent)"
            val toast = page.locator(".ds-toast-danger")
            toast.count() shouldBe 1
            toast.innerText() shouldContain "Register the table on the target, or release a version that writes the namespace."
            page.locator(".ds-toast-success").count() shouldBe 0
            screenshot("promotion-lake-refused-$theme")
        }
    }

    /**
     * #792 (§D case 2) — the target answers `available`: the press is promoted; ONE question, received BEFORE the first
     * push (the stub's request log is ordered), and it asked the pipeline's table through the case's datasource.
     */
    @Test
    fun `the target answers available - promoted, one question before the first push`() {
        val fixture = lakeFixture("lv")
        lakeMember = true

        press(listOf("name" to fixture.pipeline), expectedPushes = 2)

        page.url() shouldContain "ok=promoted"
        questionBodies.size shouldBe 1
        requestLog shouldBe listOf("question", "push", "push")
        JsonPath.read<List<String>>(questionBodies.single(), "$.rows[*].datasource") shouldBe listOf(fixture.datasource)
        JsonPath.read<List<String>>(questionBodies.single(), "$.rows[*].written.table") shouldBe listOf("events")
        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
        page.locator(".ds-toast-success").count() shouldBe 1
        page.locator(".ds-toast-danger").count() shouldBe 0
    }

    /**
     * #792 (§D case 3) — the inventory has no `lake_table_states` (an older target): promoted, ZERO questions. The stub's
     * question context still ANSWERS (a valid answer echoing any asked row as `available`), so a question that should not
     * have been asked is seen by its COUNT, never by a stub error.
     */
    @Test
    fun `the inventory has no lake_table_states - promoted, no question`() {
        val fixture = lakeFixture("ln")

        press(listOf("name" to fixture.pipeline), expectedPushes = 2)

        page.url() shouldContain "ok=promoted"
        questionBodies.size shouldBe 0
        requestLog shouldBe listOf("push", "push")
        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
    }

    /**
     * #792 — signs a promoter in, registers a LAKE datasource here (in-memory DuckDB, no table registered) AND in the
     * stub's inventory, releases a LAKE template reading `north.events` and a pipeline of one node reading it through
     * that datasource — so the source's lake reference index holds one row for release 1 (asserted).
     */
    private fun lakeFixture(
        tag: String,
        signIn: Boolean = true,
    ): Fixture {
        if (signIn) {
            val admin = remember(seedLocalUser(uniqueEmail("promo-lakeq-$tag"), generatedPassword("pw"), mustChange = false))
            login(admin.email, admin.oneTimePassword)
            page.waitForURL("**/dashboard")
        }
        val suffix = tag + suffix()
        val datasource = "tx-lk-$suffix"
        val auth = sessionAuth()
        postForBody(
            auth,
            "/api/v1/datasources",
            """{"name": "$datasource", "display_name": "Lake question", "dialect": "LAKE",
               "jdbc_url": "jdbc:duckdb::memory:", "credential": {"kind": "none"}}""",
            expected = 201,
        )
        stubDatasources += datasource
        val templateName = "tx-lk-$suffix/read.sql"
        val template =
            postForBody(
                auth,
                "/api/v1/templates",
                """{"id": "$templateName", "dialect": "LAKE", "display_name": "Lake read", "description": "reads one lake table",
                   "body": "SELECT id FROM north.events"}""",
                expected = 201,
            )
        post(
            auth,
            "/api/v1/templates/release",
            """{"name": "$templateName"}""",
            headers = mapOf("If-Match" to dataHash(template)),
            expected = 200,
        )
        val pipeline =
            postForBody(
                auth,
                "/api/v1/pipelines",
                """{"schema_version": 1, "name": "tx-lk-$suffix/pipe", "display_name": "Lake pipe", "description": "the lake reader",
                   "nodes": [{"id": "read", "description": "read", "type": "DQL", "source": "$datasource",
                              "template": {"id": "$templateName", "version": 1},
                              "output": {"target": "caller"}, "depends_on": []}]}""",
                expected = 201,
            )
        val id = dataId(pipeline)
        post(auth, "/api/v1/pipelines/$id/release", "", headers = mapOf("If-Match" to dataHash(pipeline)), expected = 200)
        scalar("SELECT count(*) FROM lake_table_references WHERE entity_id = '$id' AND version = 1") shouldBe "1"
        return Fixture(suffix, datasource, "tx-lk-$suffix/pipe")
    }

    // ------------------------------------------------------------------ the press

    /** What the stub does with one push: the next entry of [script], or [Reply.Answer] when the script is empty. */
    private sealed interface Reply {
        /** A valid step answer built from the request, with [extra] members (`,"lake_warnings":{…}`) inside `data`. */
        data class Answer(
            val extra: String = "",
        ) : Reply

        /** The [status] and [body] the case wrote; nothing is stored. */
        data class Refuse(
            val status: Int,
            val body: String,
        ) : Reply

        /** The connection is closed with no answer; nothing is stored. */
        data object Drop : Reply

        /** A valid answer, sent only after the test counts [release] down; [received] is counted down on arrival. */
        class Hold(
            val received: CountDownLatch = CountDownLatch(1),
            val release: CountDownLatch = CountDownLatch(1),
            val receivedAtNanos: AtomicLong = AtomicLong(),
        ) : Reply
    }

    /** A pipeline fixture over a datasource the stub's inventory lists: the case's names. */
    private class Fixture(
        val suffix: String,
        val datasource: String,
        val pipeline: String,
    )

    /** Signs a promoter in, registers the case's datasource here AND in the stub's inventory, releases its pipeline. */
    private fun promotableFixture(
        tag: String,
        signIn: Boolean = true,
    ): Fixture {
        if (signIn) {
            val admin = remember(seedLocalUser(uniqueEmail("promo-lake-$tag"), generatedPassword("pw"), mustChange = false))
            login(admin.email, admin.oneTimePassword)
            page.waitForURL("**/dashboard")
        }
        val suffix = tag + suffix()
        postForBody(
            sessionAuth(),
            "/api/v1/datasources",
            """{"name": "tx-ds-$suffix", "display_name": "Lake warnings", "dialect": "H2",
               "jdbc_url": "jdbc:h2:mem:txl_$suffix;DB_CLOSE_DELAY=-1", "username": "sa", "password": "sa"}""",
            expected = 201,
        )
        stubDatasources += "tx-ds-$suffix"
        return Fixture(suffix, "tx-ds-$suffix", createReleasedPipelineFixture(suffix))
    }

    /** Opens the page and leaves exactly [ticks] (form field name to value) ticked. */
    private fun tickOnly(ticks: List<Pair<String, String>>) {
        val boxes = ticks.map { (field, value) -> page.locator("form input[type=checkbox][name=$field][value=\"$value\"]") }
        boxes.first().waitFor()
        page.evaluate("() => document.querySelectorAll('form input[type=checkbox]').forEach(c => { c.checked = false })")
        boxes.forEach { it.check() }
        page.locator("form input[type=checkbox]:checked").count() shouldBe ticks.size
    }

    /** Ticks [ticks] alone, presses Promote, follows the redirect; exactly [expectedPushes] steps reached the stub. */
    private fun press(
        ticks: List<Pair<String, String>>,
        expectedPushes: Int,
    ) {
        val before = pushBodies.size
        page.navigate("$baseUrl/promotion")
        tickOnly(ticks)
        page.locator("form button[data-verb=promote]").click()
        page.waitForURL(java.util.function.Predicate { url -> url.contains("/promotion?ok=") || url.contains("/promotion?error=") })
        page.locator("[data-promotion-result]").waitFor()
        pushBodies.size - before shouldBe expectedPushes
    }

    /**
     * Presses with [ticks] while the test, not the browser, sends the form's POST: the route fetches it WITHOUT following
     * the redirect (Playwright routes no redirect hop), reads its `Location`, and answers the browser with a page of its
     * own — so the result is held and nothing has taken it yet. Answers the absolute result URL.
     */
    private fun pressHoldingTheRedirect(ticks: List<Pair<String, String>>): String {
        val captured = AtomicReference<String>()
        val promote = java.util.function.Predicate<String> { url -> url.endsWith("/promotion/promote") }
        val handler =
            java.util.function.Consumer<Route> { route ->
                val response = route.fetch(Route.FetchOptions().setMaxRedirects(0))
                captured.compareAndSet(null, response.headers()["location"])
                route.fulfill(
                    Route
                        .FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/plain")
                        .setBody("held by the test"),
                )
            }
        page.route(promote, handler)
        try {
            page.navigate("$baseUrl/promotion")
            tickOnly(ticks)
            page.locator("form button[data-verb=promote]").click()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HOLD_WAIT_SECONDS)
            while (captured.get() == null && System.nanoTime() < deadline) page.waitForTimeout(POLL_MILLIS)
        } finally {
            page.unroute(promote, handler)
        }
        val location = checkNotNull(captured.get()) { "the press answered no redirect" }
        return if (location.startsWith("http")) location else "$baseUrl$location"
    }

    /** The `name` (a template's `id`) of each entry of [arm] in a recorded push body. */
    private fun armNames(
        body: String,
        arm: String,
    ): List<String> = JsonPath.read<List<Map<String, Any?>>>(body, "$.$arm").map { (it["name"] ?: it["id"]) as String }

    /** #791's member: `total` warnings, the first [rows] of them listed; the first row's name is [firstName]. */
    private fun lakeWarnings(
        total: Int,
        rows: Int,
        firstName: String = "tx/row_0",
    ): String {
        val listed =
            (0 until rows).joinToString(",") { i ->
                val name = if (i == 0) firstName else "tx/row_$i"
                """{"family":"pipeline","name":${quoted(name)},"version":3,"node_id":"read","datasource":"lake_main",""" +
                    """"written":{"catalog":null,"schema":null,"table":"events"},""" +
                    """"sender":{"namespace":["north"],"table":"events"},"target":{"namespace":["south"],"table":"events"}}"""
            }
        return ""","lake_warnings":{"compared":true,"total":$total,"rows":[$listed]}"""
    }

    /** A released template of its own (REST create, then release); answers its name. */
    private fun createReleasedTemplate(suffix: String): String {
        val name = "tx-tpl-$suffix/alone.sql"
        val template =
            postForBody(
                sessionAuth(),
                "/api/v1/templates",
                """{"id": "$name", "dialect": "H2", "display_name": "Alone", "description": "a template ticked by itself",
                   "body": "SELECT 1 AS one"}""",
                expected = 201,
            )
        post(
            sessionAuth(),
            "/api/v1/templates/release",
            """{"name": "$name"}""",
            headers = mapOf("If-Match" to dataHash(template)),
            expected = 200,
        )
        return name
    }

    // ------------------------------------------------------------------ fixture

    /** Unique per call AND per run — the browser database is a reused container; a reused name is a 409. */
    private fun suffix(): String =
        generatedPassword("s").take(4).lowercase() +
            java.lang.Long
                .toString(System.nanoTime(), 36)
                .takeLast(8)

    /** The response's `data.id` — the server-assigned UUID (the body's own `id` keys are node ids, never UUIDs). */
    private fun dataId(body: String): String =
        Regex("\"id\":\"([0-9a-f-]{36})\"").find(body)?.groupValues?.get(1) ?: error("no data.id (uuid) in $body")

    /** The response's `data.body_hash` — the 64-hex sha256 (the body's node keys never carry one). */
    private fun dataHash(body: String): String =
        Regex("\"body_hash\":\"([0-9a-f]{64})\"").find(body)?.groupValues?.get(1) ?: error("no data.body_hash in $body")

    /** The fixture pipeline over the datasource the CALLER registered (a workspace-admin fixture — see the tests). */
    private fun createReleasedPipelineFixture(
        suffix: String,
        datasource: String = "tx-ds-$suffix",
    ): String {
        val auth = sessionAuth()
        val template =
            postForBody(
                auth,
                "/api/v1/templates",
                """{"id": "tx-tpl-$suffix/rows.sql", "dialect": "H2", "display_name": "Rows", "description": "the fixture select",
                   "body": "SELECT month, amount FROM revenue ORDER BY month"}""",
                expected = 201,
            )
        post(
            auth,
            "/api/v1/templates/release",
            """{"name": "tx-tpl-$suffix/rows.sql"}""",
            headers = mapOf("If-Match" to dataHash(template)),
            expected = 200,
        )
        val pipeline =
            postForBody(
                auth,
                "/api/v1/pipelines",
                """{"schema_version": 1, "name": "tx-pipe-$suffix/revenue", "display_name": "Revenue", "description": "the fixture source",
                   "nodes": [{"id": "read", "description": "read", "type": "DQL", "source": "$datasource",
                              "template": {"id": "tx-tpl-$suffix/rows.sql", "version": 1},
                              "output": {"target": "caller"}, "depends_on": []}]}""",
                expected = 201,
            )
        post(
            auth,
            "/api/v1/pipelines/${dataId(pipeline)}/release",
            "",
            headers = mapOf("If-Match" to dataHash(pipeline)),
            expected = 200,
        )
        return "tx-pipe-$suffix/revenue"
    }

    /** Publishes a GET API at [path] pinning [pipeline] at 1 over the session's REST, and releases it. */
    private fun publishGet(
        path: String,
        pipeline: String,
    ) {
        val auth = sessionAuth()
        val created =
            postForBody(
                auth,
                "/api/v1/endpoints",
                """{"path": "$path", "method": "GET", "pipeline": "$pipeline", "pipeline_version": 1}""",
                expected = 201,
            )
        val id = dataId(created)
        val version = getBody(auth, "/api/v1/endpoints/$id/versions/1")
        post(auth, "/api/v1/endpoints/$id/release", "", headers = mapOf("If-Match" to dataHash(version)), expected = 200)
    }

    private fun getBody(
        auth: RestAuth,
        path: String,
    ): String {
        val request =
            HttpRequest
                .newBuilder(URI.create("$baseUrl$path"))
                .header("Cookie", auth.cookie)
                .header("DP-Workspace", auth.workspace)
                .GET()
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) throw AssertionError("GET $path failed (status=${response.statusCode()}): ${response.body()}")
        return response.body()
    }

    /**
     * A released visualization: created as a DRAFT over the session's REST, then stamped by SQL (the L2 precedent). A
     * `table` (#860): the family rows are about the artifact, not its drawing.
     */
    private fun createReleasedVisualization(suffix: String) {
        val created =
            postForBody(
                sessionAuth(),
                "/api/v1/visualizations",
                """
                {"name": "tx-viz/$suffix", "display_name": "Revenue", "description": "the promotion page's family rows (#10 L1c)",
                 "renderer": {"kind": "table", "version": "1"},
                 "inputs": {"revenue": {"columns": [{"name": "month", "type": "DATE", "nullable": false},
                                                    {"name": "amount", "type": "DECIMAL", "nullable": false}]}},
                 "config": {"columns": [{"label": "Month", "values": []}, {"label": "Amount", "values": []}]},
                 "bindings": {"columns[0].values": "month", "columns[1].values": "amount"},
                 "presentation": {"title": "Revenue", "tokens": {"series": "categorical"}},
                 "tests": {"cases": [{"name": "twelve months", "fixtures": {"revenue": [{"month": "2026-01-01", "amount": 10.5}]},
                                      "assertions": [{"kind": "rendered"}]}]}}
                """.trimIndent(),
                expected = 201,
            )
        stampReleased("visualizations", "visualization_versions", "visualization_id", dataId(created))
    }

    /** A released dashboard pinning the visualization over the fixture pipeline (no set pin — the set facts are optional). */
    private fun createReleasedDashboard(
        suffix: String,
        pipeline: String,
    ) {
        val pipelineVersion = scalar("SELECT current_version FROM pipelines WHERE name = '$pipeline'")
        val created =
            postForBody(
                sessionAuth(),
                "/api/v1/dashboards",
                """
                {"name": "tx-dash/$suffix", "display_name": "Revenue overview", "description": "the promotion page's family rows (#10 L1c)",
                 "sources": [
                   {"name": "src0", "pipeline": {"name": "$pipeline", "version": $pipelineVersion}, "parameters": {}}
                 ],
                 "visualizations": [
                   {"name": "chart_a", "type": "visualization", "visualization": {"name": "tx-viz/$suffix", "version": 1},
                    "inputs": {"revenue": {"source": "src0"}}, "timeout_seconds": 120}
                 ],
                 "actions": [{"name": "refresh_overview", "type": "refresh", "scope": "targets",
                              "targets": ["chart_a"], "initial": true}],
                 "action_controls": [{"name": "refresh_button", "type": "action_control",
                                      "action": "refresh_overview", "label": "Apply"}],
                 "layout": {"grid": [
                            {"name": "chart_a", "x": 0, "y": 0, "w": 6, "h": 4},
                            {"name": "refresh_button", "x": 0, "y": 4, "w": 2, "h": 1}], "columns": 12},
                 "timeouts": {"refresh_seconds": 300}}
                """.trimIndent(),
                expected = 201,
            )
        stampReleased("dashboards", "dashboard_versions", "dashboard_id", dataId(created))
    }

    /** The rows a real release writes (V42), stamped by SQL — the evidence gate refuses REST releases until L4. */
    private fun stampReleased(
        table: String,
        versionsTable: String,
        fkColumn: String,
        id: String,
    ) {
        // The seeded member of `default` released these rows (V42's released_by FK needs a real user).
        val admin = scalar("SELECT id FROM users WHERE email = '$seededEmail'")
        DriverManager
            .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
            .use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "UPDATE $versionsTable SET status = 'RELEASED', released_at = NOW(), released_by = '$admin'" +
                            " WHERE $fkColumn = '$id' AND version = 1",
                    )
                    statement.execute("UPDATE $table SET current_version = 1 WHERE id = '$id'")
                }
            }
    }

    private fun scalar(sql: String): String =
        DriverManager
            .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
            .use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { rs ->
                        check(rs.next()) { "no row for: $sql" }
                        rs.getString(1)
                    }
                }
            }

    /** POSTs [body] as the signed-in session and returns the response body — the fixture suites' helper shape. */
    private fun postForBody(
        auth: RestAuth,
        path: String,
        body: String,
        expected: Int,
    ): String {
        val request =
            HttpRequest
                .newBuilder(URI.create("$baseUrl$path"))
                .header("Cookie", auth.cookie)
                .header("DP-CSRF-Token", auth.csrf)
                .header("DP-Workspace", auth.workspace)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != expected) {
            throw AssertionError("POST $path failed (status=${response.statusCode()}): ${response.body()}")
        }
        return response.body()
    }

    private fun post(
        auth: RestAuth,
        path: String,
        body: String,
        expected: Int,
        headers: Map<String, String> = emptyMap(),
    ) {
        val builder =
            HttpRequest
                .newBuilder(URI.create("$baseUrl$path"))
                .header("Cookie", auth.cookie)
                .header("DP-CSRF-Token", auth.csrf)
                .header("DP-Workspace", auth.workspace)
                .header("Content-Type", "application/json")
        headers.forEach { (name, value) -> builder.header(name, value) }
        val response =
            HttpClient
                .newHttpClient()
                .send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != expected) {
            throw AssertionError("POST $path failed (status=${response.statusCode()}): ${response.body()}")
        }
    }

    private fun sessionAuth(): RestAuth {
        val cookies = page.context().cookies().associate { it.name to it.value }
        val session = checkNotNull(cookies["dp_session"]) { "no dp_session cookie in the browser context" }
        val csrf = checkNotNull(cookies["dp_csrf"]) { "no dp_csrf cookie in the browser context" }
        return RestAuth("dp_session=$session; dp_csrf=$csrf", csrf, "default")
    }

    /** A session's REST credentials: the cookie pair, the CSRF double-submit value, the workspace. */
    private class RestAuth(
        val cookie: String,
        val csrf: String,
        val workspace: String,
    )

    private fun screenshot(name: String) {
        val dir = Paths.get("build", "reports", "browser-screenshots").also { it.toFile().mkdirs() }
        page.screenshot(Page.ScreenshotOptions().setPath(dir.resolve("$name.png")))
    }

    private companion object {
        /** The signed-in user's email — `seedLocalUser`'s return carries it, captured per test. */
        var seededEmail: String = ""

        /** `run-budget-seconds` as this class boots it: the key's smallest value (A22). */
        const val BUDGET_SECONDS = 1L

        /** How long past the budget the held answer is kept, by the test's clock. */
        val HOLD_MARGIN_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(300)

        /** Every wait of this class on another thread is bounded (§H's rule: 30 s at most). */
        const val HOLD_WAIT_SECONDS = 30L
        const val POLL_MILLIS = 50.0

        /** The five level-1 arms of a step, each with its family's wire word. */
        val ARMS =
            listOf(
                "templates" to "template",
                "parameter_sets" to "parameter_set",
                "pipelines" to "pipeline",
                "visualizations" to "visualization",
                "dashboards" to "dashboard",
            )

        /**
         * A JSON string literal of [value] (RFC 8259 section 7: the quote, the backslash and every control character
         * escaped). The stub's bodies are built by hand; json-path (already on the test classpath through the Spring
         * Boot test starter) only READS the recorded requests.
         */
        private fun quoted(value: String): String {
            val out = StringBuilder("\"")
            for (c in value) {
                when {
                    c == '"' || c == '\\' -> out.append('\\').append(c)
                    c < ' ' -> out.append("\\u%04x".format(c.code))
                    else -> out.append(c)
                }
            }
            return out.append('"').toString()
        }

        /** #792 — the code of a lake refusal, and of each of its offenders. */
        const val LAKE_CODE = "pipeline.promotion.lake_table_unavailable"

        /** #791 — the datasource names the cases registered with the stub (its inventory lists them). */
        private val stubDatasources: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** The case's scripted replies, in push order (reset before each case). */
        val script = ConcurrentLinkedQueue<Reply>()

        /** Every push body the stub took in the current case, in order (reset before each case). */
        val pushBodies: MutableList<String> = CopyOnWriteArrayList()

        /** #792 — whether the stub's inventory carries `"lake_table_states":true` (reset to false before each case). */
        @Volatile
        var lakeMember = false

        /** #792 — the state the stub answers for every asked row (reset to `available` before each case). */
        val lakeState = AtomicReference("available")

        /** #792 — every lake question body the stub took in the current case, in order. */
        val questionBodies: MutableList<String> = CopyOnWriteArrayList()

        /** #792 — the stub's ordered request log of the current case: `question` and `push`, in arrival order. */
        val requestLog: MutableList<String> = CopyOnWriteArrayList()

        /**
         * #792 — a valid answer to the question [body]: one row per asked row, in order, its `datasource` and its
         * `written` three members echoed, the state [state], and for `available` and `absent` a `resolved` (the written
         * schema, or `lk`, and the table).
         */
        private fun questionAnswer(
            body: String,
            state: String,
        ): String {
            val rows =
                JsonPath.read<List<Map<String, Any?>>>(body, "$.rows").joinToString(",", "[", "]") { row ->
                    val written = row["written"] as Map<*, *>
                    val table = written["table"] as String
                    val echoed =
                        listOf("catalog", "schema").joinToString(",") { member ->
                            quoted(member) + ":" + ((written[member] as String?)?.let(::quoted) ?: "null")
                        } + ",\"table\":" + quoted(table)
                    val resolved =
                        if (state == "available" || state == "absent") {
                            val namespace = quoted(written["schema"] as String? ?: "lk")
                            ",\"resolved\":{\"namespace\":[" + namespace + "],\"table\":" + quoted(table) + "}"
                        } else {
                            ""
                        }
                    "{\"datasource\":" + quoted(row["datasource"] as String) + ",\"written\":{" + echoed + "},\"state\":" + quoted(state) +
                        resolved + "}"
                }
            return "{\"schema_version\":1,\"correlation_id\":\"stub\",\"data\":{\"rows\":" + rows + "}}"
        }

        /** One object the stub stores: its family word, its name, each stored number's hash, the number it serves. */
        private class Stored(
            val family: String,
            val name: String,
            val hashes: MutableMap<Int, String>,
            var serving: Int?,
        )

        /** What the stub stores, by identity (a template's name; another family's id). Never reset: names are unique. */
        private val stored = ConcurrentHashMap<String, Stored>()

        /** One API the stub stores: its route, each stored number's hash, the number it serves. */
        private class StoredApi(
            val path: String,
            val method: String,
            val hashes: MutableMap<Int, String>,
            var serving: Int?,
        )

        /** The APIs the stub stores, by route key. Never reset: paths are unique per case. */
        private val storedApis = ConcurrentHashMap<String, StoredApi>()

        /** The level the stub's inventory reports: 2 (the API arm), unless a case asks for 1. */
        const val API_LEVEL = 2

        @Volatile
        var stubLevel: Int = API_LEVEL

        /**
         * The step answer for [body] (§A): the six counts (the step's arm its entry count, the others 0) and one `objects`
         * row per object in the order of its first entry. An object the stub did not store is created and serves the
         * step's highest number; one it stored keeps the number it served. Each release is `unchanged` when stored with
         * the same hash, else `added`. The answer is what the stub then stores.
         */
        @Synchronized
        private fun answerTo(
            body: String,
            extra: String,
        ): String {
            val apis = JsonPath.read<List<Map<String, Any?>>>(body, "$.endpoints")
            if (apis.isNotEmpty()) return apiAnswerTo(apis, extra)
            val arms = ARMS.map { (arm, family) -> Triple(arm, family, JsonPath.read<List<Map<String, Any?>>>(body, "$.$arm")) }
            val (_, family, entries) = arms.single { it.third.isNotEmpty() }
            val byObject = LinkedHashMap<String, MutableList<Map<String, Any?>>>()
            entries.forEach { byObject.getOrPut(it["id"] as String) { ArrayList() } += it }
            val objects =
                byObject.entries.joinToString(",", "[", "]") { (id, own) ->
                    val before = stored[id]
                    val outcomes =
                        own.map { entry ->
                            val version = (entry["version"] as Number).toInt()
                            val hash = entry["body_hash"] as String
                            version to if (before?.hashes?.get(version) == hash) "unchanged" else "added"
                        }
                    val target =
                        before ?: Stored(family, (own.first()["name"] ?: id) as String, HashMap(), null)
                    own.forEach { target.hashes[(it["version"] as Number).toInt()] = it["body_hash"] as String }
                    if (before == null) target.serving = outcomes.maxOf { it.first }
                    stored[id] = target
                    """{"family":"$family","id":${quoted(id)},"object_created":${before == null},""" +
                        """"serving_version":${target.serving ?: "null"},"outcomes":""" +
                        outcomes.joinToString(",", "[", "]") { (v, o) -> """{"version":$v,"outcome":"$o"}""" } + "}"
                }
            val counts = arms.joinToString(",") { (arm, _, list) -> "\"$arm\":${list.size}" }
            return """{"schema_version":1,"correlation_id":"stub","data":{"workspace":"default","source_env":"browser",""" +
                """$counts,"endpoints":0,"objects":$objects$extra}}"""
        }

        /**
         * #879 — the step answer for an API step: one `objects` row per route in the order of its first entry, of family
         * `api_endpoint`, named by its route key (a GET's is the bare path); a route the stub did not store is created and
         * serves its highest number. The answer is what the stub then stores.
         */
        private fun apiAnswerTo(
            entries: List<Map<String, Any?>>,
            extra: String,
        ): String {
            val byRoute = LinkedHashMap<String, MutableList<Map<String, Any?>>>()
            entries.forEach { entry ->
                val method = entry["method"] as String
                val key = if (method == "GET") entry["path"] as String else "$method ${entry["path"]}"
                byRoute.getOrPut(key) { ArrayList() } += entry
            }
            val objects =
                byRoute.entries.joinToString(",", "[", "]") { (key, own) ->
                    val before = storedApis[key]
                    val target = before ?: StoredApi(own.first()["path"] as String, own.first()["method"] as String, HashMap(), null)
                    val outcomes =
                        own.map { entry ->
                            val version = (entry["version"] as Number).toInt()
                            version to if (before?.hashes?.get(version) == entry["body_hash"]) "unchanged" else "added"
                        }
                    own.forEach { target.hashes[(it["version"] as Number).toInt()] = it["body_hash"] as String }
                    if (before == null) target.serving = outcomes.maxOf { it.first }
                    storedApis[key] = target
                    """{"family":"api_endpoint","id":${quoted(key)},"object_created":${before == null},""" +
                        """"serving_version":${target.serving ?: "null"},"outcomes":""" +
                        outcomes.joinToString(",", "[", "]") { (v, o) -> """{"version":$v,"outcome":"$o"}""" } + "}"
                }
            return """{"schema_version":1,"correlation_id":"stub","data":{"workspace":"default","source_env":"browser",""" +
                """"templates":0,"parameter_sets":0,"pipelines":0,"visualizations":0,"dashboards":0,""" +
                """"endpoints":${entries.size},"objects":$objects$extra}}"""
        }

        /** The stored APIs as level-2 rows. */
        private fun storedApiRows(): List<PromotionStubInventory.EndpointRow> =
            storedApis.values.map { api ->
                val newest = api.hashes.keys.max()
                PromotionStubInventory.EndpointRow(api.path, api.method, newest, api.hashes.getValue(newest), currentVersion = api.serving)
            }

        private fun respond(
            exchange: HttpExchange,
            status: Int,
            body: String,
        ) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        /** The stored objects as level-1 rows (N = T for each: it is no longer a row of the page). */
        private fun storedRows(): List<PromotionStubInventory.Row> =
            stored.entries.map { (id, obj) ->
                val newest = obj.hashes.keys.max()
                PromotionStubInventory.Row(obj.family, id, obj.name, newest, obj.hashes.getValue(newest))
            }

        /**
         * The stub higher environment: a level-1 inventory of what it stores, and a push context that answers each step
         * as [script] says. Answered per request.
         */
        private val stub: HttpServer =
            HttpServer
                .create(InetSocketAddress("127.0.0.1", 0), 0)
                .also { server ->
                    server.createContext("/api/v1/promotion/inventory") { exchange ->
                        val datasources = stubDatasources.sorted().joinToString(",", "[", "]") { quoted(it) }
                        val body =
                            PromotionStubInventory.document(
                                "default",
                                """"pipelines":[],"templates":[],"datasources":$datasources,"parameter_sets":[],""" +
                                    """"visualizations":[],"dashboards":[]""" +
                                    if (lakeMember) "," + "\"lake_table_states\":true" else "",
                                storedRows(),
                                promotionSteps = stubLevel,
                                endpoints = storedApiRows(),
                            )
                        respond(exchange, 200, body)
                    }
                    server.createContext("/api/v1/promotion/push") { exchange ->
                        val body = exchange.requestBody.use { String(it.readAllBytes(), Charsets.UTF_8) }
                        pushBodies += body
                        requestLog += "push"
                        when (val reply = script.poll() ?: Reply.Answer()) {
                            is Reply.Answer -> {
                                respond(exchange, 200, answerTo(body, reply.extra))
                            }

                            is Reply.Refuse -> {
                                respond(exchange, reply.status, reply.body)
                            }

                            is Reply.Drop -> {
                                exchange.close()
                            }

                            is Reply.Hold -> {
                                reply.receivedAtNanos.set(System.nanoTime())
                                reply.received.countDown()
                                reply.release.await(HOLD_WAIT_SECONDS, TimeUnit.SECONDS)
                                respond(exchange, 200, answerTo(body, ""))
                            }
                        }
                    }
                    // #792 — the lake question: counted, its body kept, answered with the case's state for every asked row.
                    server.createContext("/api/v1/promotion/lake-table-states") { exchange ->
                        val body = exchange.requestBody.use { String(it.readAllBytes(), Charsets.UTF_8) }
                        questionBodies += body
                        requestLog += "question"
                        respond(exchange, 200, questionAnswer(body, lakeState.get()))
                    }
                    // Two threads: a held push must not keep the next page load's inventory GET waiting.
                    server.executor =
                        java.util.concurrent.Executors
                            .newFixedThreadPool(2)
                    server.start()
                }

        @DynamicPropertySource
        @JvmStatic
        fun stubTarget(registry: DynamicPropertyRegistry) {
            registry.add("datapipelines.deployment.promotion.target.base-url") { "http://127.0.0.1:${stub.address.port}" }
            registry.add("datapipelines.deployment.promotion.target.server-key") { "browser-promo-stub-key" }
            // #791 — no page of this class shows an inventory another case cached.
            registry.add("datapipelines.deployment.promotion.inventory-cache-ttl-seconds") { "0" }
            // #523 (A22) — the budget at its smallest: the held step outlives it.
            registry.add("datapipelines.deployment.promotion.run-budget-seconds") { BUDGET_SECONDS.toString() }
        }
    }

    private fun remember(user: LocalUser): LocalUser {
        seededEmail = user.email
        return user
    }
}
