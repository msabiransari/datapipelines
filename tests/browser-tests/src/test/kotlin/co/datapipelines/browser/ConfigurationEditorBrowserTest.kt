package co.datapipelines.browser

import co.datapipelines.browser.ConfigurationEditorPage.Companion.ACTIVITY
import co.datapipelines.browser.ConfigurationEditorPage.Companion.WINDOW_METRIC
import com.microsoft.playwright.assertions.LocatorAssertions.ContainsTextOptions
import com.microsoft.playwright.assertions.LocatorAssertions.HasValueOptions
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension

/**
 * The Configuration page in Chromium, always through the caching proxy. Each case has its own installation: the shipped jar
 * for what a release does, and an application with an injected catalog for the controls that no shipped setting uses yet.
 */
@ExtendWith(OutputCaptureExtension::class)
class ConfigurationEditorBrowserTest {
    @Test
    fun allSettingsTable() =
        shipped { host, base ->
            val page = host.signedIn(base)
            page.navigate(base + ConfigurationEditorPage.PATH)
            assertThat(page.locator("#fleet")).containsText("Saved revision")
            val rows = page.locator("#settings tr[data-key]")
            assertThat(page.locator("[data-nav-sub=configuration]")).hasAttribute("aria-current", "page")
            assertThat(page.locator("[data-nav-section='/admin'][aria-current]")).hasCount(0)
            assertThat(page.locator("#app-crumbs .app-crumb-page")).hasAttribute("title", "Admin / Configuration")
            val api = ConfigurationEditorPage.API
            val expected = page.evaluate("async () => (await (await fetch('$api/catalog')).json()).data.descriptors.map(d => d.key)")
            assertThat(rows).hasCount((expected as List<*>).size)
            rows.evaluateAll("rows => rows.map(row => row.dataset.key).sort()") shouldBe expected.map { it.toString() }.sorted()
            ConfigurationEditorTableChecks(page).checkCatalog()
        }

    @Test
    fun pageAuthority() {
        for (business in listOf(false, true)) {
            withClue("Business enabled: $business") {
                ConfigurationEditorHost().use { host ->
                    val base = host.start().server(deployedDays = ConfigurationEditorCallerChecks.TARGET, business = business)
                    ConfigurationEditorCallerChecks(host, base, business).run()
                }
            }
        }
    }

    @Test
    fun genericControls() = injected { editor -> ConfigurationEditorControlChecks(editor).run() }

    @Test
    fun formHelpParity() {
        shipped { host, base ->
            val editor = host.editor(base)
            ConfigurationEditorHelpChecks.agree(editor)
            ConfigurationEditorHelpChecks.lands(editor)
        }
        ConfigurationEditorHost().use { host ->
            val base = host.start().server(fixture = true)
            val editor = host.editor(base)
            ConfigurationEditorHelpChecks.agree(editor)
            editor.previews("7")
            editor.saves(2)
            val next = host.server(fixture = true, revised = true)
            val upgraded = host.editor(next)
            upgraded.shows("7")
            assertThat(upgraded.card).containsText(ConfigurationEditorFixture.REVISED)
            ConfigurationEditorHelpChecks.agree(upgraded)
        }
    }

    @Test
    fun saveAcrossProcesses() =
        shipped { host, base ->
            val editor = host.editor(base)
            val peer = host.editor(host.server(deployedDays = 9))
            for (it in listOf(editor, peer)) {
                it.shows("14")
                assertThat(it.fleet).containsText("revision 1.")
            }
            editor.servingBoot() shouldNotBe peer.servingBoot()
            host.seedOverview()
            val before = editor.overview()
            for (family in ConfigurationEditorPage.FAMILIES) withClue(family) { before[family]?.get(WINDOW_METRIC) shouldBe "2" }
            peer.overview() shouldBe before
            val baseline = host.changes()
            editor.previews("7")
            host.changes() shouldBe baseline
            editor.revisions() shouldBe 1
            editor.overview() shouldBe before
            peer.overview() shouldBe before
            peer.shows("14")
            editor.page.evaluate(RECORD_ORDER)
            editor.saves(2)
            assertThat(peer.field).hasValue("7", HasValueOptions().setTimeout(FLEET_WAIT))
            for (it in listOf(editor, peer)) {
                assertThat(it.fleet).containsText("revision 2.")
                assertThat(it.card.locator("summary"))
                    .containsText("Applied on 2 of 2 reporting servers", ContainsTextOptions().setTimeout(FLEET_WAIT))
                val after = it.overview()
                after shouldBe before.mapValues { (_, counts) -> counts + (WINDOW_METRIC to "1") }
            }
            assertThat(editor.save).isFocused()
            val order = editor.page.evaluate("() => window.savedThenApplied") as List<*>
            order.first() shouldBe "saved"
            order.last() shouldBe "applied"
        }

    @Test
    fun conflictAndReplay() {
        shipped { host, base -> ConfigurationEditorFailureChecks.conflictThenLostReply(host, base) }
        shipped { host, base -> ConfigurationEditorFailureChecks.demotionBeforeSave(host, base) }
        shipped { host, base -> ConfigurationEditorFailureChecks.demotionBeforeReplay(host, base) }
        shipped { host, base -> ConfigurationEditorFailureChecks.denialBehindATransientFailure(host, base) }
        shipped { host, base -> ConfigurationEditorFailureChecks.denialBehindATransientFailureWhileUncertain(host, base) }
    }

    @Test
    fun resetAndUndo() {
        ConfigurationEditorHost().use { host ->
            val editor = host.editor(host.start().server(deployedDays = 21))
            host.seedOverview()
            editor.shows("21")
            editor.previews("7")
            editor.saves(2)
            editor.shows("7")
            editor.action("reset").click()
            editor.shows("21")
            editor.previews()
            editor.saves(3)
            assertThat(editor.card).containsText("Saved target 21")
            val errors = mutableListOf<String>()
            editor.page.onPageError { errors.add(it) }
            editor.page.click("#history-tab")
            editor.page.getByText("Compare revision 2").click()
            val comparison = editor.page.locator("#comparison")
            assertThat(comparison).containsText("$ACTIVITY: 7 → 21")
            assertThat(comparison.locator("h3")).isInViewport()
            assertThat(comparison.locator("h3")).isFocused()
            editor.page.click("#history")
            assertThat(editor.page.locator("#timeline > #comparison")).hasCount(1)
            assertThat(editor.page.locator("#timeline")).not().containsText("null")
            editor.page.getByText("Compare revision 2").click()
            assertThat(comparison).containsText("$ACTIVITY: 7 → 21")
            editor.page
                .locator("#comparison button")
                .first()
                .click()
            editor.action("restore").click()
            editor.shows("7")
            editor.previews()
            editor.saves(4)
            assertThat(editor.fleet).containsText("revision 4.")
            assertThat(editor.card).containsText("Saved target 7")
            editor.revisions() shouldBe 4
            errors.shouldBeEmpty()
            for ((family, counts) in editor.overview()) withClue(family) { counts[WINDOW_METRIC] shouldBe "1" }
        }
    }

    @Test
    fun forgedControl() = injectedHost { host, editor -> ConfigurationEditorFailureChecks.forgedControl(host, editor) }

    @Test
    fun literalContent(output: CapturedOutput) {
        ConfigurationEditorHost().use { host ->
            val base = host.start().server(fixture = true)
            val page = host.signedIn(base)
            val requests = mutableListOf<String>()
            val console = mutableListOf<String>()
            page.onRequest { requests += it.url() }
            page.onConsoleMessage { console += it.text() }
            page.onPageError { console += it }
            page.route("**/configuration/{catalog,history,status}*") { route -> hostile(route) }
            val editor = ConfigurationEditorPage(page, base).open()
            val note = editor.card("datapipelines.fixture.note")
            val induced = page.locator("#configuration-editor :is(img, i, script:not([src]))")
            assertThat(induced).hasCount(0)
            assertThat(note.locator("h3")).hasText(HOSTILE)
            assertThat(note.locator("div > p").first()).hasText(HOSTILE)
            assertThat(note.locator("div > p").nth(1)).containsText(HOSTILE)
            assertThat(note.locator("label")).hasText(HOSTILE)
            page.click("#history-tab")
            assertThat(page.locator("#revisions")).containsText("Host operator $HOSTILE")
            editor.card(ACTIVITY)
            assertThat(editor.card.locator("tbody")).containsText(HOSTILE)
            editor.card("datapipelines.fixture.note")
            note.locator("input").fill(CANDIDATE)
            note.locator("[data-verb=configuration-preview]").click()
            assertThat(note.locator("[role=status]")).containsText(CANDIDATE)
            note.locator("[data-verb=configuration-save]").click()
            assertThat(editor.notice).containsText("Saved revision 2.")
            assertThat(induced).hasCount(0)
            page.evaluate("() => window.induced === undefined") shouldBe true
            val link = note.locator("a").getAttribute("href")
            link shouldBe "/docs/configuration#datapipelines.fixture.note"
            page.evaluate("href => new URL(href, location.href).origin", link) shouldBe base
            requests.filterNot { it.startsWith("$base/") || it.startsWith("data:") || it.startsWith("blob:") }.shouldBeEmpty()
            requests.filter { "configuration/preview" in it || "configuration/values" in it }.size shouldNotBe 0
            val disclosed = page.evaluate("() => JSON.stringify([location.href, {...localStorage}, {...sessionStorage}])").toString()
            for (text in requests + console + disclosed + output.all) {
                for (form in FORMS) (form in text) shouldBe false
            }
            output.all shouldContain "Configuration validated ("
            ConfigurationEditorHistoryChecks(host, base, editor, CANDIDATE, FORMS).run()
            for (text in requests + console + output.all) for (form in FORMS) (form in text) shouldBe false
        }
    }

    @Test
    fun statusAndErrors() {
        shipped { host, base ->
            val checks = ConfigurationEditorStatusChecks(host, base)
            checks.everyReading()
            checks.retiredAndUnavailable()
            checks.lateAnswer()
        }
        injected { editor -> ConfigurationEditorFailureChecks.refusalsKeepTheirRecovery(editor) }
    }

    @Test
    fun runningValuesAndServerSwitching() {
        ConfigurationEditorHost().use { host -> ConfigurationEditorValuesChecks.serverSwitchingAndPrivacy(host) }
    }

    @Test
    fun isolatedLiveSaveProof() {
        ConfigurationEditorHost().use { host -> ConfigurationEditorValuesChecks.isolatedLiveSaveProof(host) }
    }

    private fun hostile(route: com.microsoft.playwright.Route) {
        val body =
            route
                .fetch()
                .text()
                .replace("\"actor\":\"system:import\"", "\"actor\":\"host:$HOSTILE\"")
                .replace("\"reason_code\":null", "\"reason_code\":\"$HOSTILE\"")
                .replace("\"label\":\"Fixture note\"", "\"label\":\"$HOSTILE\"")
                .replace("May be empty.", HOSTILE)
                .replace("Shows a greeting.", HOSTILE)
        route.fulfill(ConfigurationEditorPage.json(body))
    }

    private fun shipped(work: (ConfigurationEditorHost, String) -> Unit) =
        ConfigurationEditorHost().use { host -> work(host, host.start().server()) }

    private fun injectedHost(work: (ConfigurationEditorHost, ConfigurationEditorPage) -> Unit) =
        ConfigurationEditorHost().use { host -> work(host, host.editor(host.start().server(fixture = true))) }

    private fun injected(work: (ConfigurationEditorPage) -> Unit) = injectedHost { _, editor -> work(editor) }

    private companion object {
        const val FLEET_WAIT = 60_000.0
        const val CANDIDATE = "<i>q9"
        const val ENCODED = "%3Ci%3Eq9"

        /** The probe as typed, in an address, and in stored markup. */
        val FORMS = listOf(CANDIDATE, ENCODED, "&lt;i&gt;q9")
        const val HOSTILE = "<img src=x onerror=window.induced=1>"

        /** Notes the receipt and the first report of the new revision in the order in which the page prints them. */
        const val RECORD_ORDER =
            """() => {
                window.savedThenApplied = [];
                const note = (name, seen) => {
                    if (seen && !window.savedThenApplied.includes(name)) window.savedThenApplied.push(name);
                };
                const table = document.querySelector("#detail article[data-key='$ACTIVITY'] details");
                new MutationObserver(() => {
                    note('saved', document.querySelector('#notice').textContent.startsWith('Saved revision 2.'));
                    note('applied', table.textContent.includes('Applied 2, attempted'));
                }).observe(document.querySelector('#configuration-editor'), {subtree: true, childList: true, characterData: true});
            }"""
    }
}
