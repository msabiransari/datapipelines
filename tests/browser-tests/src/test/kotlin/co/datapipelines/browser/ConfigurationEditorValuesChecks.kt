package co.datapipelines.browser

import co.datapipelines.browser.ConfigurationEditorPage.Companion.ACTIVITY
import co.datapipelines.browser.ConfigurationEditorPage.Companion.EXPIRED
import co.datapipelines.browser.ConfigurationEditorPage.Companion.SETTLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.STORES
import co.datapipelines.browser.ConfigurationEditorPage.Companion.UNAVAILABLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.WINDOW_METRIC
import co.datapipelines.browser.ConfigurationEditorPage.Companion.json
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.Request
import com.microsoft.playwright.Route
import com.microsoft.playwright.assertions.LocatorAssertions.HasTextOptions
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain

/** Browser checks for #1430 running values, server identity switching, privacy indistinguishability and live save proof. */
internal object ConfigurationEditorValuesChecks {
    private const val MAX_PARALLEL = "datapipelines.executor.max-parallel-nodes"
    private const val QUERY_TIMEOUT = "datapipelines.executor.node-query-timeout-seconds"
    private const val DB_URL = "spring.datasource.url"
    private const val FLEET_WAIT = 60_000.0
    private const val CSP_INIT =
        "window.__cspViolations = []; " +
            "document.addEventListener('securitypolicyviolation', e => window.__cspViolations.push(e.violatedDirective));"

    fun serverSwitchingAndPrivacy(host: ConfigurationEditorHost) {
        val serverA = host.start().packaged()
        val serverB =
            host.packaged(
                environment =
                    mapOf(
                        "DATAPIPELINES_EXECUTOR_MAX_PARALLEL_NODES" to "4",
                        "DATAPIPELINES_EXECUTOR_NODE_QUERY_TIMEOUT_SECONDS" to "45",
                    ),
            )
        val baseA = serverA.uri.toString()
        val baseB = serverB.uri.toString()
        val pageA = host.signedIn(baseA)
        val statusB = ConfigurationEditorPage(host.signedIn(baseB), baseB).open().api("status")
        val bootB = servingBootOf(statusB)

        val requests = mutableListOf<String>()
        val errors = mutableListOf<String>()
        pageA.onRequest { requests += it.url() }
        pageA.onPageError { errors += it }
        pageA.onConsoleMessage { msg ->
            if (msg.type() == "error" && "503 (Service Unavailable)" !in msg.text()) errors += msg.text()
        }
        pageA.addInitScript(CSP_INIT)

        pageA.navigate(baseA + ConfigurationEditorPage.PATH)
        assertInitialServerA(pageA)
        val statusA = ConfigurationEditorPage(pageA, baseA).api("status")
        val bootA = servingBootOf(statusA)
        bootA shouldNotBe bootB
        assertThat(pageA.locator("#fleet")).containsText(bootA)

        exerciseSwitchingAndFallbacks(host, pageA, baseA, statusA, bootA, statusB, bootB, requests, errors)
    }

    private fun assertInitialServerA(page: Page) {
        assertThat(page.locator("#fleet")).containsText("Saved revision 1. Values from ")
        assertThat(valueCell(page, MAX_PARALLEL)).hasText("4 · Default")
        assertThat(valueCell(page, QUERY_TIMEOUT)).hasText("60 seconds · Default")
        assertThat(valueCell(page, DB_URL)).hasText("Masked")
        assertThat(valueCell(page, ACTIVITY)).hasText("14 days · Source unknown")
    }

    @Suppress("LongParameterList")
    private fun exerciseSwitchingAndFallbacks(
        host: ConfigurationEditorHost,
        page: Page,
        baseA: String,
        statusA: String,
        bootA: String,
        statusB: String,
        bootB: String,
        requests: List<String>,
        errors: List<String>,
    ) {
        var mode = "B"
        val heldDelayed = mutableListOf<Route>()
        page.route("**/configuration/status") { route ->
            when (mode) {
                "B" -> route.fulfill(json(statusB))
                "A" -> route.fulfill(json(statusA))
                "DELAY" -> heldDelayed += route
                "OLD_SERVER" -> route.fulfill(json(withoutRunningValues(statusA)))
                "FAIL" -> route.fulfill(json(UNAVAILABLE, status = 503))
                else -> route.resume()
            }
        }
        val editor = ConfigurationEditorPage(page, baseA)
        editor.refresh()
        assertThat(page.locator("#fleet")).containsText(bootB)
        assertThat(valueCell(page, MAX_PARALLEL)).hasText("4 · Explicit")
        assertThat(valueCell(page, QUERY_TIMEOUT)).hasText("45 seconds · Explicit")
        assertFilterAndSort(page, requests)

        mode = "DELAY"
        editor.refresh()
        page.waitForCondition { heldDelayed.isNotEmpty() }
        mode = "A"
        editor.refresh()
        assertThat(page.locator("#fleet")).containsText(bootA)
        heldDelayed.forEach { it.fulfill(json(statusB)) }
        page.waitForTimeout(SETTLE)
        assertThat(page.locator("#fleet")).containsText(bootA)
        assertThat(valueCell(page, MAX_PARALLEL)).hasText("4 · Default")

        mode = "OLD_SERVER"
        editor.refresh()
        assertThat(valueCell(page, MAX_PARALLEL)).hasText("Unknown")
        assertThat(valueCell(page, DB_URL)).hasText("Unknown")

        mode = "A"
        editor.refresh()
        page.fill("#value-filter", "60 seconds")
        assertThat(page.locator("#entries tr[data-key='$QUERY_TIMEOUT']")).isVisible()
        mode = "FAIL"
        editor.refresh()
        assertThat(page.locator("#fleet")).containsText("Unknown")
        assertThat(page.locator("#fleet")).not().containsText(bootA)
        assertThat(page.locator("#entries tr:visible")).hasCount(0)
        page.click("#clear")
        assertThat(valueCell(page, QUERY_TIMEOUT)).hasText("Unknown")

        mode = "A"
        editor.refresh()
        assertIndistinguishableAndClean(host, page, editor, errors)
    }

    private fun assertFilterAndSort(
        page: Page,
        requests: List<String>,
    ) {
        val before = requests.size
        page.fill("#value-filter", "45 seconds")
        assertThat(page.locator("#entries tr[data-key='$QUERY_TIMEOUT']")).isVisible()
        assertThat(page.locator("#entries tr[data-key='$MAX_PARALLEL']")).isHidden()
        assertThat(page.locator("#count")).containsText("1 of")
        page.fill("#value-filter", "Explicit")
        assertThat(page.locator("#entries tr:visible")).hasCount(0)
        page.fill("#value-filter", "Masked")
        assertThat(page.locator("#entries tr:visible")).hasCount(0)
        requests.size shouldBe before
        page.click("#clear")

        val valueHeader = page.locator("#settings th").nth(3)
        valueHeader.locator(".dt-sort").click()
        assertThat(valueHeader).hasAttribute("aria-sort", "ascending")
        val first = page.locator("#entries tr:visible td:nth-child(4)").first().innerText()
        val last = page.locator("#entries tr:visible td:nth-child(4)").last().innerText()
        check(first.compareTo(last, ignoreCase = true) <= 0) { "Value sort order invalid: $first .. $last" }
        valueHeader.locator(".dt-sort").click()
        valueHeader.locator(".dt-sort").click()
        assertThat(valueHeader).hasAttribute("aria-sort", "none")
    }

    private fun assertIndistinguishableAndClean(
        host: ConfigurationEditorHost,
        page: Page,
        editor: ConfigurationEditorPage,
        errors: List<String>,
    ) {
        assertThat(valueCell(page, DB_URL)).hasText("Masked")
        for (hidden in listOf("hidden-probe-alpha-1430", "hidden-probe-beta-1430")) {
            page.fill("#value-filter", hidden)
            assertThat(page.locator("#entries tr:visible")).hasCount(0)
        }
        page.fill("#value-filter", "14 days")
        assertThat(page.locator("#entries tr[data-key='$ACTIVITY']")).isVisible()
        page.click("#clear")

        page.evaluate("() => window.__cspViolations") shouldBe emptyList<Any>()
        errors.shouldBeEmpty()
        page.evaluate(STORES).toString() shouldNotContain "45 seconds"
        page.unroute("**/configuration/status")

        host.demote()
        editor.refresh()
        assertThat(page.locator("#configuration-editor")).hasText(EXPIRED)
        assertThat(page.locator("#settings")).hasCount(0)
    }

    /**
     * Isolated live save proof (#1430 Gates, steps 1–4) over two real disposable shipped servers, private DB and real
     * authorized sessions, reading `#settings tr[data-key]` Value cells and origins on each answering boot.
     */
    fun isolatedLiveSaveProof(host: ConfigurationEditorHost) {
        val base1 = host.start().server()
        val base2 = host.server()
        val editor1 = host.editor(base1)
        val editor2 = host.editor(base2)
        editor1.servingBoot() shouldNotBe editor2.servingBoot()
        host.seedOverview()
        val beforeOverview = editor1.overview()
        for (family in ConfigurationEditorPage.FAMILIES) withClue(family) { beforeOverview[family]?.get(WINDOW_METRIC) shouldBe "2" }

        step1PreviewLeavesLiveUnchanged(host, editor1, editor2)
        step2SaveUpdatesBothBootsAndOverview(host, editor1, editor2, beforeOverview)
        step3ResetAndHistoryRestore(editor1)
        step4LostReplyReplaysSingleCommit(host, editor1)
    }

    private fun step1PreviewLeavesLiveUnchanged(
        host: ConfigurationEditorHost,
        editor1: ConfigurationEditorPage,
        editor2: ConfigurationEditorPage,
    ) {
        for (ed in listOf(editor1, editor2)) assertThat(valueCell(ed.page, ACTIVITY)).hasText("14 days · Source unknown")
        val baseline = host.changes()
        editor1.previews("7")
        editor1.shows("7")
        assertThat(editor1.message).containsText("7")
        for (ed in listOf(editor1, editor2)) assertThat(valueCell(ed.page, ACTIVITY)).hasText("14 days · Source unknown")
        host.changes() shouldBe baseline
        editor1.revisions() shouldBe 1
    }

    private fun step2SaveUpdatesBothBootsAndOverview(
        host: ConfigurationEditorHost,
        editor1: ConfigurationEditorPage,
        editor2: ConfigurationEditorPage,
        beforeOverview: Map<String, Map<String, String>>,
    ) {
        val baseline = host.changes()
        val baselineAudits = host.successfulSaveAudits()
        val put = editor1.clickedSaveResponse()
        put.status() shouldBe 200
        val receipt = JsonParser.parseString(put.text()).asJsonObject["data"].asJsonObject
        receipt["revision"].asInt shouldBe 2
        receipt["replayed"].asBoolean shouldBe false
        assertThat(editor1.notice).containsText("Saved revision 2.")
        host.changes() shouldBe listOf(baseline[0] + 1, baseline[1] + 1, baseline[2])
        host.successfulSaveAudits() shouldBe baselineAudits + 1
        for (ed in listOf(editor1, editor2)) {
            assertThat(valueCell(ed.page, ACTIVITY)).hasText("7 days · Explicit", HasTextOptions().setTimeout(FLEET_WAIT))
            ed.overview() shouldBe beforeOverview.mapValues { (_, counts) -> counts + (WINDOW_METRIC to "1") }
            ed.page.reload()
            assertThat(valueCell(ed.page, ACTIVITY)).hasText("7 days · Explicit")
        }
        println("1430-live-proof|step2=rev2,audits=${host.successfulSaveAudits()},changes=${host.changes()}")
    }

    private fun step3ResetAndHistoryRestore(editor: ConfigurationEditorPage) {
        editor.card(ACTIVITY)
        editor.action("reset").click()
        editor.previews()
        editor.saves(3)
        assertThat(valueCell(editor.page, ACTIVITY)).hasText("14 days · Explicit", HasTextOptions().setTimeout(FLEET_WAIT))

        editor.previews("9")
        editor.saves(4)
        assertThat(valueCell(editor.page, ACTIVITY)).hasText("9 days · Explicit", HasTextOptions().setTimeout(FLEET_WAIT))

        editor.page.click("#history-tab")
        editor.page.getByText("Compare revision 1").click()
        editor.page
            .locator("#comparison button")
            .first()
            .click()
        editor.action("restore").click()
        editor.previews()
        editor.saves(5)
        assertThat(valueCell(editor.page, ACTIVITY)).hasText("14 days · Explicit", HasTextOptions().setTimeout(FLEET_WAIT))
        editor.revisions() shouldBe 5
    }

    private fun step4LostReplyReplaysSingleCommit(
        host: ConfigurationEditorHost,
        editor: ConfigurationEditorPage,
    ) {
        val beforeLost = host.changes()
        editor.card(ACTIVITY)
        editor.previews("12")
        val sent = mutableListOf<Request>()
        var replayBody = ""
        editor.page.route("**/configuration/values") { route ->
            val req = route.request()
            if (req.method() == "PUT") sent += req
            when {
                req.method() == "PUT" && sent.size == 1 -> {
                    route.fetch().status() shouldBe 200
                    route.abort()
                }

                req.method() == "PUT" && sent.size == 2 -> {
                    val resp = route.fetch()
                    replayBody = resp.text()
                    route.fulfill(json(replayBody, resp.status()).setHeaders(resp.headers()))
                }

                else -> {
                    route.resume()
                }
            }
        }
        editor.save.click()
        assertThat(editor.page.locator("#retry")).isVisible()
        editor.page.click("#retry")
        assertThat(editor.notice).containsText("Saved revision 6. This is the original receipt.")
        sent shouldHaveSize 2
        sent.map { listOf(it.headers()["idempotency-key"], it.headers()["if-match"], it.postData()) }.distinct() shouldHaveSize 1
        val replayData = JsonParser.parseString(replayBody).asJsonObject["data"].asJsonObject
        replayData["revision"].asInt shouldBe 6
        replayData["replayed"].asBoolean shouldBe true
        host.changes() shouldBe listOf(beforeLost[0] + 1, beforeLost[1] + 1, beforeLost[2])
        editor.page.unroute("**/configuration/values")
        editor.page.reload()
        assertThat(valueCell(editor.page, ACTIVITY)).hasText("12 days · Explicit", HasTextOptions().setTimeout(FLEET_WAIT))
        println("1430-live-proof|step4=rev6,replayed=true,changes=${host.changes()}")
    }

    private fun valueCell(
        page: Page,
        key: String,
    ): Locator = page.locator("#entries tr[data-key='$key'] td").nth(3)

    private fun servingBootOf(statusJson: String): String =
        JsonParser
            .parseString(statusJson)
            .asJsonObject["data"]
            .asJsonObject["serving_boot_id"]
            .asString

    private fun withoutRunningValues(body: String): String {
        val doc: JsonObject = JsonParser.parseString(body).asJsonObject
        doc.getAsJsonObject("data").remove("running_values")
        return doc.toString()
    }
}
