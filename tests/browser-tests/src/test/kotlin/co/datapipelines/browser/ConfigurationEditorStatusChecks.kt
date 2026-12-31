package co.datapipelines.browser

import co.datapipelines.browser.ConfigurationEditorPage.Companion.ACTIVITY
import co.datapipelines.browser.ConfigurationEditorPage.Companion.SETTLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.UNAVAILABLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.json
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.microsoft.playwright.Route
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.matchers.shouldBe

/** The page over replies that a healthy server never sends on demand. Each one is the server's own reply with one change. */
internal class ConfigurationEditorStatusChecks(
    private val host: ConfigurationEditorHost,
    private val base: String,
) {
    private val editor = host.editor(base)
    private val original = editor.api("status")
    private val summary = editor.card.locator("summary")
    private val table = editor.card.locator("tbody")
    private var answer: (Route) -> Unit = { it.fulfill(json(original)) }

    init {
        editor.page.route("**/configuration/status") { route -> answer(route) }
    }

    fun everyReading() {
        editor.field.fill(DRAFT)
        summary.click()
        for ((status, reasons) in REASONS) {
            for (reason in reasons) {
                feed { boot ->
                    val reading = boot.getAsJsonObject("settings").getAsJsonObject(ACTIVITY)
                    reading.addProperty("status", status)
                    reading.addProperty("reason_code", reason)
                }
                assertThat(table).containsText("${status.replaceFirstChar(Char::uppercase)}: ${reason.replace('_', ' ')}")
                assertThat(table).containsText("(serving this page)")
                val known = table.getByText("Last known 14")
                assertThat(known).hasCount(if (reason == "expired") 1 else 0)
                val seen = document(original).instance().get("observed_at")
                assertThat(table).containsText(seen.asString)
                editor.shows(DRAFT)
                editor.page.selectOption("#visibility", "attention")
                assertThat(editor.page.locator("#entries tr[data-key='$ACTIVITY']")).isVisible()
                assertThat(editor.card).isVisible()
                editor.page.selectOption("#visibility", "editable")
                assertThat(editor.page.locator("#entries tr[data-key='$ACTIVITY']")).isVisible()
            }
        }
        feed { }
        assertThat(table.locator("td").nth(1)).hasText("Applied")
    }

    fun retiredAndUnavailable() {
        val second = document(original)
        val boot = second.instance().deepCopy()
        boot.addProperty("boot_id", RETIRED)
        second.instances().add(boot)
        answer = { it.fulfill(json(second.toString())) }
        editor.refresh()
        assertThat(table.locator("tr")).hasCount(2)
        assertThat(summary).containsText("Applied on 2 of 2 reporting servers")
        feed { }
        assertThat(table.locator("tr")).hasCount(1)
        assertThat(table).not().containsText(RETIRED)
        answer = { it.fulfill(json(UNAVAILABLE, status = 503)) }
        editor.refresh()
        assertThat(editor.fleet).containsText("Unknown")
        assertThat(summary).containsText("Unknown")
        editor.shows(DRAFT)
        answer = { it.resume() }
        editor.refresh()
        assertThat(editor.fleet).containsText("revision 1.")
        assertThat(summary).containsText("Applied on 1 of 1")
        editor.shows(DRAFT)
    }

    /** An answer that was asked for first and arrives last changes nothing. */
    fun lateAnswer() {
        val old = editor.api("values")
        val held = mutableListOf<Route>()
        editor.page.route("**/configuration/values") { route -> held += route }
        editor.refresh()
        editor.page.waitForCondition { held.isNotEmpty() }
        editor.page.unroute("**/configuration/values")
        val rival = host.editor(base)
        rival.previews("9")
        rival.saves(2)
        editor.refresh()
        assertThat(editor.fleet).containsText("revision 2.")
        editor.shows(DRAFT)
        for (route in held) route.fulfill(json(old).setHeaders(mapOf("ETag" to "\"late\"", "Content-Type" to "application/json")))
        editor.page.waitForTimeout(SETTLE)
        assertThat(editor.fleet).containsText("revision 2.")
        assertThat(editor.card).containsText("Saved target 9")
        editor.shows(DRAFT)
        host.changes().first() shouldBe 2
    }

    private fun feed(change: (JsonObject) -> Unit) {
        val next = document(original)
        change(next.instance())
        answer = { it.fulfill(json(next.toString())) }
        editor.refresh()
    }

    private fun document(text: String): JsonObject = JsonParser.parseString(text).asJsonObject

    private fun JsonObject.instances() = getAsJsonObject("data").getAsJsonArray("instances")

    private fun JsonObject.instance(): JsonObject = instances().single().asJsonObject

    private companion object {
        const val DRAFT = "8"
        const val RETIRED = "00000000-0000-4000-8000-0000000000ff"
        val REASONS =
            mapOf(
                "pending" to listOf("awaiting_revision"),
                "failed" to listOf("validation_failed", "bind_failed", "readback_mismatch"),
                "unknown" to listOf("expired", "no_sample", "inactive", "unsupported_key"),
            )
    }
}
