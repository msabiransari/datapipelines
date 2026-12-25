package co.datapipelines.browser

import co.datapipelines.browser.ConfigurationEditorPage.Companion.ACTIVITY
import co.datapipelines.browser.ConfigurationEditorPage.Companion.API
import co.datapipelines.browser.ConfigurationEditorPage.Companion.LINK
import co.datapipelines.browser.ConfigurationEditorPage.Companion.PATH
import co.datapipelines.browser.ConfigurationEditorPage.Companion.WINDOW_METRIC
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.LocatorAssertions.ContainsTextOptions
import com.microsoft.playwright.assertions.LocatorAssertions.HasValueOptions
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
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
    fun pageAuthority() =
        shipped { host, base ->
            refuses(host.guest(), base)
            for (role in listOf("workspace_admin", "viewer", "author", "promoter")) {
                withClue(role) {
                    val member = host.signedIn(base, superAdmin = false, role = role)
                    assertThat(member.locator(LINK)).hasCount(0)
                    refuses(member, base, 403)
                    member.context().close()
                }
            }
            for (inWorkspace in listOf(true, false)) {
                val admin = host.signedIn(base, member = inWorkspace)
                assertThat(admin.locator(LINK)).isVisible()
                val answer = requireNotNull(admin.navigate(base + PATH))
                answer.status() shouldBe 200
                answer.headers()["cache-control"].orEmpty() shouldContain "no-store"
                assertThat(admin.locator("#settings input").first()).isVisible()
                val session = admin.context().cookies()
                admin.context().clearCookies()
                withClue("missing session") { refuses(admin, base) }
                admin.context().addCookies(session)
                requireNotNull(admin.navigate(base + PATH)).status() shouldBe 200
                host.resetFactors()
                withClue("factor reset") { refuses(admin, base) }
            }
        }

    @Test
    fun genericControls() = injected { editor -> ConfigurationEditorControlChecks(editor).run() }

    @Test
    fun formHelpParity() {
        shipped { host, base -> ConfigurationEditorHelpChecks.agree(host.editor(base)) }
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
            editor.previews("7")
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
            editor.page.getByText("Compare revision 2").click()
            assertThat(editor.page.locator("#comparison")).containsText("$ACTIVITY: 7 → 21")
            editor.action("restore").click()
            editor.shows("7")
            editor.previews()
            editor.saves(4)
            assertThat(editor.fleet).containsText("revision 4.")
            assertThat(editor.card).containsText("Saved target 7")
            editor.revisions() shouldBe 4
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
            assertThat(note).containsText(HOSTILE)
            assertThat(page.locator("#revisions")).containsText("Host operator $HOSTILE")
            assertThat(editor.card.locator("tbody")).containsText(HOSTILE)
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
                for (form in listOf(CANDIDATE, ENCODED)) (form in text) shouldBe false
            }
            output.all shouldContain "Configuration validated ("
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

    /** No refusal may hand out the editor or a setting, whatever page the caller is sent to instead. */
    private fun refuses(
        page: Page,
        base: String,
        status: Int? = null,
    ) {
        val first = requireNotNull(page.context().request().get(base + PATH, NO_REDIRECT))
        status?.let { first.status() shouldBe it }
        first.status() shouldNotBe 200
        first.headers()["cache-control"].orEmpty() shouldContain "no-store"
        val answer = requireNotNull(page.navigate(base + PATH))
        answer.headers()["cache-control"].orEmpty() shouldContain "no-store"
        for (body in listOf(first.text(), page.content())) {
            body shouldNotContain "configuration-editor"
            body shouldNotContain ACTIVITY
        }
        for (path in listOf("catalog", "values", "status", "history")) {
            val data = page.context().request().get("$base$API/$path", NO_REDIRECT)
            data.status() shouldNotBe 200
            data.headers()["cache-control"].orEmpty() shouldContain "no-store"
            data.text() shouldNotContain ACTIVITY
        }
    }

    private fun hostile(route: com.microsoft.playwright.Route) {
        val body =
            route
                .fetch()
                .text()
                .replace("\"actor\":\"system:import\"", "\"actor\":\"host:$HOSTILE\"")
                .replace("\"reason_code\":null", "\"reason_code\":\"$HOSTILE\"")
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
        const val HOSTILE = "<img src=x onerror=window.induced=1>"
        val NO_REDIRECT: com.microsoft.playwright.options.RequestOptions =
            com.microsoft.playwright.options.RequestOptions
                .create()
                .setMaxRedirects(0)

        /** Notes the receipt and the first report of the new revision in the order in which the page prints them. */
        const val RECORD_ORDER =
            """() => {
                window.savedThenApplied = [];
                const note = (name, seen) => {
                    if (seen && !window.savedThenApplied.includes(name)) window.savedThenApplied.push(name);
                };
                const table = document.querySelector("#settings article[data-key='$ACTIVITY'] details");
                new MutationObserver(() => {
                    note('saved', document.querySelector('#notice').textContent.startsWith('Saved revision 2.'));
                    note('applied', table.textContent.includes('Applied 2, attempted'));
                }).observe(document.querySelector('#configuration-editor'), {subtree: true, childList: true, characterData: true});
            }"""
    }
}
