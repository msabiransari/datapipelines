package co.datapipelines.browser

import co.datapipelines.browser.ConfigurationEditorPage.Companion.ACTIVITY
import co.datapipelines.browser.ConfigurationEditorPage.Companion.PATH
import co.datapipelines.browser.ConfigurationEditorPage.Companion.READS
import co.datapipelines.browser.ConfigurationEditorPage.Companion.SETTLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.STORES
import co.datapipelines.browser.ConfigurationEditorPage.Companion.UNAVAILABLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.json
import com.microsoft.playwright.Locator
import com.microsoft.playwright.Response
import com.microsoft.playwright.Route
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe

/** Leaves the page by the shell's own links and comes back: nothing of it is kept, and the server decides again each time. */
internal class ConfigurationEditorHistoryChecks(
    private val host: ConfigurationEditorHost,
    private val base: String,
    private val editor: ConfigurationEditorPage,
    private val probe: String,
    private val forms: List<String>,
) {
    private val page = editor.page
    private val root: Locator = page.locator("#configuration-editor")

    fun run() {
        anotherPageIsKept()
        leavesWithAReplyPending()
        withClue("back as the qualified person") { returnsAlive() }
        withClue("forward") {
            page.goForward()
            page.waitForURL(HOME)
            assertThat(root).hasCount(0)
            keptNothing()
        }
        withClue("back after a demotion") {
            back().status() shouldBe 200
            assertThat(root).isVisible()
            leave()
            host.demote()
            back().status() shouldBe 403
            page.waitForTimeout(SETTLE)
            assertThat(root).hasCount(0)
            for (form in forms) (form in page.content()) shouldBe false
            keptNothing()
        }
    }

    /** The control: the shell does keep a page that does not ask to be left out. */
    private fun anotherPageIsKept() {
        val other = page.context().newPage()
        other.navigate("$base/dashboard")
        other.locator("nav a[href='$USERS']").click()
        other.waitForURL("**$USERS")
        val kept = other.evaluate("() => sessionStorage.getItem('htmx-history-cache') || ''").toString()
        withClue("the dashboard is in the history store") { ("/dashboard" in kept) shouldBe true }
        other.close()
    }

    private fun leavesWithAReplyPending() {
        val held = mutableListOf<Route>()
        page.route(STATUS) { route -> if (held.isEmpty()) held += route else route.fallback() }
        editor.refresh()
        page.waitForCondition { held.isNotEmpty() }
        leave()
        withClue("after a boosted leave") { keptNothing() }
        val asked = editor.asked()
        held.single().fulfill(json(UNAVAILABLE, status = 503))
        page.unroute(STATUS)
        page.waitForTimeout(SETTLE)
        editor.refresh()
        page.waitForTimeout(SETTLE)
        println("1366-history|the editor that was left|requests=${asked.size}")
        withClue("requests of the editor that was left") { asked.shouldBeEmpty() }
    }

    private fun returnsAlive() {
        page.evaluate(ARM_RESTORE)
        back().status() shouldBe 200
        page.waitForFunction("() => window.editorRestored")
        assertThat(page.locator("[data-nav-sub=configuration]")).hasAttribute("aria-current", "page")
        assertThat(page.locator("#app-crumbs .app-crumb-page")).hasAttribute("title", "Admin / Configuration")
        assertThat(editor.card("datapipelines.fixture.note")).containsText("Saved target \"$probe\"")
        keptNothing()
        editor.polled()
        page.waitForTimeout(SETTLE)
        val asked = editor.asked()
        editor.refresh()
        page.waitForCondition { asked.size >= READS.size }
        page.waitForTimeout(SETTLE)
        println("1366-history|the editor that came back|requests of one refresh=${asked.size}")
        withClue("one editor polls") { asked.map { it.substringAfterLast('/') } shouldContainExactlyInAnyOrder READS }
    }

    /** A link of the rail replaces the main region inside the same document. */
    private fun leave() {
        page.locator("nav a[href='/dashboard']").click()
        page.waitForURL(HOME)
        assertThat(root).hasCount(0)
        assertThat(page.locator("[data-nav-sub=configuration]")).hasCount(1)
        assertThat(page.locator("[data-nav-sub=configuration][aria-current]")).hasCount(0)
        assertThat(page.locator("#app-crumbs .app-crumb-page")).hasText("Home")
    }

    /** Back, and the server's answer to the history request that it makes. */
    private fun back(): Response =
        page
            .waitForResponse({ it.url() == base + PATH && it.request().headers()["hx-history-restore-request"] == "true" }) {
                page.goBack()
            }.also { println("1366-history|back|history request=${it.status()}") }

    private fun keptNothing() {
        val stores = page.evaluate(STORES).toString()
        val found = (forms + ACTIVITY + "configuration-editor").filter { it in stores }
        println("1366-history|stores read|address=${page.url().removePrefix(base)}|forms found=${found.size}")
        found.shouldBeEmpty()
    }

    private companion object {
        const val HOME = "**/dashboard"

        /** Another boosted link of the rail. The link to the editor itself loads a new document, and htmx keeps nothing then. */
        const val USERS = "/admin/users"
        const val STATUS = "**/configuration/status"
        const val ARM_RESTORE =
            """() => {
                window.editorRestored = false;
                document.body.addEventListener('htmx:historyRestore', () => { window.editorRestored = true; }, {once: true});
            }"""
    }
}
