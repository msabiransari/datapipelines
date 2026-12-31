package co.datapipelines.browser

import co.datapipelines.browser.ConfigurationEditorPage.Companion.ACTIVITY
import co.datapipelines.browser.ConfigurationEditorPage.Companion.EXPIRED
import co.datapipelines.browser.ConfigurationEditorPage.Companion.SETTLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.STORES
import co.datapipelines.browser.ConfigurationEditorPage.Companion.UNAVAILABLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.WINDOW_METRIC
import co.datapipelines.browser.ConfigurationEditorPage.Companion.json
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.Request
import com.microsoft.playwright.Response
import com.microsoft.playwright.Route
import com.microsoft.playwright.assertions.LocatorAssertions.HasTextOptions
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.util.function.Consumer

/** Browser checks for #1430 running values, server identity switching, privacy indistinguishability and live save proof. */
internal object ConfigurationEditorValuesChecks {
    private const val MAX_PARALLEL = "datapipelines.executor.max-parallel-nodes"
    private const val QUERY_TIMEOUT = "datapipelines.executor.node-query-timeout-seconds"
    private const val DB_URL = "spring.datasource.url"
    private const val DEPRECATED_GLOBAL = "datapipelines.executor.max-concurrent-executions-global"
    private const val POLL_SECONDS = "datapipelines.configuration.poll-seconds"
    private const val RETENTION_SECONDS = "datapipelines.configuration.retention-seconds"
    private const val VISIBLE_CONTROL = "14 days"
    private const val FLEET_WAIT = 60_000.0
    private const val CSP_INIT =
        "window.__cspViolations = []; " +
            "document.addEventListener('securitypolicyviolation', e => window.__cspViolations.push(e.violatedDirective));"

    /** Two synthetic, clearly non-credential probes, delivered only through routed status replies. */
    private val HIDDEN_MARKERS = listOf("hidden-probe-alpha-1430", "hidden-probe-beta-1430")

    /** What the settings table shows a reader or an assistive technology: cells, every attribute, names and live text. */
    private const val TABLE_SNAPSHOT = """() => {
        const attributes = el => [...el.attributes].map(a => a.name + '=' + a.value);
        const text = el => el.innerText.replace(/\s+/g, ' ').trim();
        const filter = document.querySelector('#value-filter');
        return {
            rows: [...document.querySelectorAll('#entries tr[data-key]')].map(tr => ({
                key: tr.dataset.key, hidden: tr.hidden, cells: [...tr.children].map(text),
                attributes: [tr, ...tr.querySelectorAll('*')].flatMap(attributes),
                action: tr.querySelector('td:last-child a')?.getAttribute('aria-label') ?? null
            })),
            fleet: text(document.querySelector('#fleet')), count: text(document.querySelector('#count')),
            notice: text(document.querySelector('#notice')), valueFilter: [filter.getAttribute('aria-label'), attributes(filter)]
        };
    }"""
    private const val ROW_ORDER = "rows => rows.map(row => row.dataset.key)"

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
                "HIDDEN_A" -> route.fulfill(json(marked(statusA, HIDDEN_MARKERS[0])))
                "HIDDEN_B" -> route.fulfill(json(marked(statusA, HIDDEN_MARKERS[1])))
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
        assertIndistinguishableAndClean(host, page, editor, { mode = it }, requests, errors)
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
        route: (String) -> Unit,
        requests: List<String>,
        errors: List<String>,
    ) {
        assertThat(valueCell(page, DB_URL)).hasText("Masked")
        assertThat(page.locator("#panel")).isHidden()
        val snapshotA = hiddenMarkerSnapshot(page, editor, route, "HIDDEN_A", HIDDEN_MARKERS[0])
        val snapshotB = hiddenMarkerSnapshot(page, editor, route, "HIDDEN_B", HIDDEN_MARKERS[1])
        withClue("two status replies that differ only in hidden markers must leave the same table") { snapshotA shouldBe snapshotB }
        for (marker in HIDDEN_MARKERS) {
            withClue("$marker must reach none of the page, its names, its addresses or its stores") {
                (marker in snapshotA.table.toString()) shouldBe false
                (marker in snapshotB.table.toString()) shouldBe false
                (marker in page.locator("#configuration-editor").innerHTML()) shouldBe false
                (marker in requests.joinToString()) shouldBe false
                (marker in page.evaluate(STORES).toString()) shouldBe false
                (marker in page.url()) shouldBe false
            }
            for (snapshot in listOf(snapshotA, snapshotB)) {
                snapshot.filters
                    .getValue(marker)
                    .first
                    .shouldBeEmpty()
                snapshot.filters.getValue(marker).second shouldStartWith "0 of "
            }
        }
        for (snapshot in listOf(snapshotA, snapshotB)) {
            withClue("the visible control stays findable") {
                snapshot.filters.getValue(VISIBLE_CONTROL).first shouldBe listOf(ACTIVITY)
                snapshot.filters.getValue(VISIBLE_CONTROL).second shouldStartWith "1 of "
            }
        }

        route("A")
        editor.refresh()
        page.evaluate("() => window.__cspViolations") shouldBe emptyList<Any>()
        errors.shouldBeEmpty()
        page.evaluate(STORES).toString() shouldNotContain "45 seconds"
        page.unroute("**/configuration/status")

        host.demote()
        editor.refresh()
        assertThat(page.locator("#configuration-editor")).hasText(EXPIRED)
        assertThat(page.locator("#settings")).hasCount(0)
    }

    private data class TableSnapshot(
        val rows: List<Any?>,
        val fleet: String,
        val count: String,
        val notice: String,
        val valueFilter: List<Any?>,
    )

    private data class MarkerSnapshot(
        val table: TableSnapshot,
        val ascending: List<String>,
        val descending: List<String>,
        val filters: Map<String, Pair<List<String>, String>>,
    )

    /** Routes one status reply carrying [marker], proves Chromium received it, and records all the page shows. */
    private fun hiddenMarkerSnapshot(
        page: Page,
        editor: ConfigurationEditorPage,
        route: (String) -> Unit,
        mode: String,
        marker: String,
    ): MarkerSnapshot {
        val delivered = mutableListOf<Response>()
        val note = Consumer<Response> { if (it.url().endsWith("/configuration/status")) delivered += it }
        page.onResponse(note)
        route(mode)
        editor.refresh()
        page.waitForCondition { delivered.any { marker in it.text() } }
        page.offResponse(note)
        page.waitForTimeout(SETTLE)
        assertThat(valueCell(page, DB_URL)).hasText("Masked")
        val shown = page.locator("#configuration-editor").innerHTML()
        withClue("neither probe may appear anywhere in the editor") { HIDDEN_MARKERS.none { it in shown } shouldBe true }

        val header = page.locator("#settings th").nth(3)
        header.locator(".dt-sort").click()
        val ascending = rowOrder(page)
        header.locator(".dt-sort").click()
        val descending = rowOrder(page)
        header.locator(".dt-sort").click()
        assertThat(header).hasAttribute("aria-sort", "none")
        val filters = HIDDEN_MARKERS.plus(VISIBLE_CONTROL).associateWith { filterOutcome(page, it) }
        page.click("#clear")
        @Suppress("UNCHECKED_CAST")
        val table = page.evaluate(TABLE_SNAPSHOT) as Map<String, Any?>
        return MarkerSnapshot(
            TableSnapshot(
                table["rows"] as List<Any?>,
                table["fleet"].toString(),
                table["count"].toString(),
                table["notice"].toString(),
                table["valueFilter"] as List<Any?>,
            ),
            ascending,
            descending,
            filters,
        )
    }

    /** The keys of the rows a selector finds, in the order the table shows them. */
    private fun rowOrder(
        page: Page,
        rows: String = "#entries tr[data-key]",
    ): List<String> = (page.locator(rows).evaluateAll(ROW_ORDER) as List<*>).map { it.toString() }

    /** The keys still listed under [query] in the Value filter, with the count the page prints. */
    private fun filterOutcome(
        page: Page,
        query: String,
    ): Pair<List<String>, String> {
        page.fill("#value-filter", query)
        val keys = rowOrder(page, "#entries tr[data-key]:visible")
        return keys to page.locator("#count").innerText()
    }

    /** [status] carrying [marker] in every hidden carrier a status reply has. Nothing visible changes. */
    private fun marked(
        status: String,
        marker: String,
    ): String {
        val doc: JsonObject = JsonParser.parseString(status).asJsonObject
        val data = doc.getAsJsonObject("data")
        val servingBoot = data["serving_boot_id"].asString
        val serving = data.getAsJsonArray("instances").first { it.asJsonObject["boot_id"].asString == servingBoot }.asJsonObject
        val settings = serving["settings"]?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject().also { serving.add("settings", it) }
        settings.add(DB_URL, reading(marker, "no_sample", null))
        settings.add(POLL_SECONDS, reading(marker, "expired", "DATAPIPELINES_CONFIGURATION_POLL_SECONDS"))
        val running = data.getAsJsonObject("running_values")
        running.add(DEPRECATED_GLOBAL, row("state" to "masked", "hidden" to marker, "value" to marker))
        running.add(POLL_SECONDS, row("state" to "unknown"))
        running.add(RETENTION_SECONDS, row("state" to "unrecognized_state", "value" to marker))
        running.add("datapipelines.unreviewed.hidden", row("state" to "value", "value" to marker, "origin" to "explicit"))
        return doc.toString()
    }

    /** An instance reading whose status withholds a value, carrying [marker] where a leak would show it. */
    private fun reading(
        marker: String,
        reason: String,
        alias: String?,
    ): JsonObject =
        JsonObject().apply {
            addProperty("status", "unknown")
            addProperty("reason_code", reason)
            addProperty("actual", marker)
            addProperty("source", "unknown")
            add(
                "startup_input",
                JsonObject().apply {
                    addProperty("state", "observed")
                    addProperty("input_kind", "environment")
                    add("alias", if (alias == null) JsonNull.INSTANCE else JsonPrimitive(alias))
                    addProperty("value", marker)
                },
            )
        }

    private fun row(vararg fields: Pair<String, String>): JsonObject =
        JsonObject().apply {
            fields.forEach { (name, value) -> addProperty(name, value) }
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
