package co.datapipelines.browser

import co.datapipelines.browser.ConfigurationEditorPage.Companion.ACTIVITY
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe

/** The controls that the page builds from an injected catalog, compared with the entries that the fixture marked editable. */
internal class ConfigurationEditorControlChecks(
    private val editor: ConfigurationEditorPage,
) {
    private val page = editor.page
    private val visible = page.locator("#entries tr:visible")
    private val marked = ConfigurationEditorFixture.EDITABLE + ACTIVITY

    fun run() {
        assertThat(page.locator("#visibility")).hasValue("all")
        page.click("#close")
        page.selectOption("#visibility", "editable")
        reachable() shouldBe marked.sorted()
        filters()
        search()
        typedControls()
        externalSettings()
        keyboard()
        drafts()
    }

    private fun reachable(): Any? =
        visible.evaluateAll("nodes => nodes.filter(n => n.querySelector('a').textContent === 'Edit').map(n => n.dataset.key).sort()")

    private fun filters() {
        counts(marked.size)
        // No adapter reads the rotated credential, so its report is Unknown and it is the one that needs attention.
        page.selectOption("#visibility", "attention")
        counts(1)
        assertThat(visible).hasAttribute("data-key", TOKEN)
        visible.locator("a").click()
        assertThat(page.locator("#detail summary")).containsText("Unknown")
        page.click("#close")
        page.selectOption("#visibility", "all")
        counts(TOTAL)
        page.selectOption("#category", "Fixture editing")
        counts(EDITING)
        page.click("#clear")
        counts(TOTAL)
        reachable() shouldBe marked.sorted()
    }

    private fun search() {
        val days = "datapipelines.fixture.window-days"
        val searches =
            mapOf(
                "fixture.WINDOW-days" to days,
                "FIXTURE_WINDOW_DAYS" to days,
                "Fixture stance" to STANCE,
                "Zero means no" to WAIT,
            )
        for ((text, key) in searches) {
            withClue(text) {
                page.fill("#query", text)
                counts(1)
                assertThat(visible).hasAttribute("data-key", key)
            }
        }
        page.fill("#query", "no setting has these words")
        counts(0)
        page.click("#clear")
    }

    private fun counts(expected: Int) {
        assertThat(visible).hasCount(expected)
        assertThat(page.locator("#count")).hasText("$expected of $TOTAL settings")
    }

    private fun typedControls() {
        editor.card(ACTIVITY)
        assertThat(editor.field).hasAttribute("type", "number")
        assertThat(editor.field).hasAttribute("min", "1")
        assertThat(editor.field).hasAttribute("max", "36500")
        assertThat(editor.field).hasAccessibleName("Actively developed window (days)")
        assertThat(control(ENABLED)).hasValue("false")
        assertThat(control(ENABLED)).hasAccessibleName("Fixture switch")
        assertThat(control(ENABLED).locator("option")).hasText(arrayOf("true", "false"))
        assertThat(control(STANCE).locator("option")).hasText(arrayOf("relaxed", "strict"))
        assertThat(control(WAIT)).hasValue("0")
        assertThat(control(WAIT)).hasAttribute("max", "60")
        assertThat(control(WAIT)).hasAccessibleName("Fixture wait (seconds)")
        assertThat(control(NOTE)).hasValue("")
        assertThat(control(NOTE)).hasAttribute("type", "text")
        val targets = mapOf(ENABLED to "false", WAIT to "0", NOTE to "Empty text")
        for ((key, text) in targets) assertThat(editor.card(key)).containsText("Saved target $text ·")
        control(NOTE).fill("sixsix")
        action(NOTE, "preview").click()
        assertThat(control(NOTE)).hasAttribute("aria-invalid", "true")
        assertThat(editor.card(NOTE).locator("[role=status]")).containsText("at most 5 characters")
    }

    private fun externalSettings() {
        for ((key, facts) in mapOf(FIXED to FIXED_FACTS, TOKEN to TOKEN_FACTS)) {
            val card = editor.card(key)
            assertThat(card.locator("input, select, [data-verb]")).hasCount(0)
            for ((name, text) in facts) assertThat(card.locator("[data-fact=$name]")).hasText(text)
        }
        assertThat(editor.card(TOKEN)).containsText("Its value is not shown. Changed through rotation.")
        assertThat(editor.card(TOKEN).locator("tbody td").nth(ACTUAL)).hasText("Not reported")
        editor.card(FIXED)
        assertThat(page.locator("#detail [data-fact=change_via]").getByText("fixed")).hasCount(1)
    }

    private fun keyboard() {
        editor.card(ACTIVITY)
        editor.field.focus()
        page.keyboard().press("ControlOrMeta+a")
        page.keyboard().type("0")
        var steps = 0
        while (editor.preview.evaluate("node => node !== document.activeElement") == true) {
            page.keyboard().press("Tab")
            check(++steps < MAX_TABS) { "Preview is not reachable from its field" }
        }
        page.keyboard().press("Enter")
        assertThat(editor.field).isFocused()
        assertThat(editor.field).hasAttribute("aria-invalid", "true")
        editor.shows("0")
        val described = editor.field.getAttribute("aria-describedby").substringBefore(' ')
        assertThat(editor.message).hasAttribute("id", described)
        assertThat(editor.message).containsText("at least 1 days")
    }

    private fun drafts() {
        editor.card(ACTIVITY)
        editor.field.fill("17")
        page.click("#close")
        page.fill("#query", NOTE)
        visible.locator("a").click()
        control(NOTE).fill("draft")
        page.click("#history-tab")
        page.keyboard().press("ArrowLeft")
        assertThat(page.locator("#settings-tab")).isFocused()
        page.keyboard().press("Escape")
        page.click("#clear")
        page.locator("#settings th .dt-sort").first().click()
        val opener = page.locator("#entries tr[data-key='$ACTIVITY'] a")
        opener.click()
        editor.shows("17")
        page.keyboard().press("Escape")
        assertThat(opener).isFocused()
        page.locator("#entries tr[data-key='$NOTE'] a").click()
        assertThat(control(NOTE)).hasValue("draft")
        assertThat(page.locator("#detail article")).hasCount(1)
        page.keyboard().press("Escape")
        page.locator("#settings th .dt-sort").first().click()
        page.locator("#settings th .dt-sort").first().click()
        editor.card(ACTIVITY)
        editor.field.fill("14")
        control(NOTE).fill("")
    }

    private fun control(key: String) = editor.card(key).locator("input, select")

    private fun action(
        key: String,
        verb: String,
    ) = editor.card(key).locator("[data-verb=configuration-$verb]")

    private companion object {
        const val FIXED = "spring.datasource.url"
        const val TOKEN = "datapipelines.fixture.access-token"
        const val ENABLED = "datapipelines.fixture.enabled"
        const val WAIT = "datapipelines.fixture.wait-seconds"
        const val STANCE = "datapipelines.fixture.stance"
        const val NOTE = "datapipelines.fixture.note"
        const val TOTAL = 9
        const val EDITING = 3
        const val MAX_TABS = 5
        const val ACTUAL = 2
        val FIXED_FACTS =
            mapOf(
                "change_via" to "fixed",
                "apply_mode" to "fixed",
                "instructions" to "It never changes.",
                "default" to "Required, no default",
            )
        val TOKEN_FACTS =
            mapOf(
                "change_via" to "rotation",
                "default" to "Absent",
                "apply_mode" to "next request",
                "instructions" to "Issue a new token, then revoke the old one.",
            )
    }
}
