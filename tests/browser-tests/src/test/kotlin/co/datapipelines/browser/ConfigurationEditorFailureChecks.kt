package co.datapipelines.browser

import co.datapipelines.browser.ConfigurationEditorPage.Companion.ACTIVITY
import co.datapipelines.browser.ConfigurationEditorPage.Companion.API
import co.datapipelines.browser.ConfigurationEditorPage.Companion.EXPIRED
import co.datapipelines.browser.ConfigurationEditorPage.Companion.SETTLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.UNAVAILABLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.json
import com.microsoft.playwright.Request
import com.microsoft.playwright.Route
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.util.UUID

/** Saves that the server refuses, or whose reply never reaches the page. */
internal object ConfigurationEditorFailureChecks {
    fun conflictThenLostReply(
        host: ConfigurationEditorHost,
        base: String,
    ) {
        val editor = host.editor(base)
        val rival = host.editor(base)
        val (revisions, commands, settings) = host.changes()
        editor.previews("7")
        host.changes() shouldBe listOf(revisions, commands, settings)
        editor.revisions() shouldBe 1
        rival.previews("9")
        rival.saves(2)
        assertThat(editor.fleet).containsText("revision 2.")
        editor.shows("7")
        assertThat(editor.card).containsText("Saved target 9")
        assertThat(editor.message).containsText("preview again")
        assertThat(editor.save).isDisabled()
        host.changes() shouldBe listOf(revisions + 1, commands + 1, settings)
        editor.previews()
        val sent = dropFirstReply(editor)
        editor.save.click()
        editor.page.click("#retry")
        assertThat(editor.notice).containsText("Saved revision 3. This is the original receipt.")
        sent shouldHaveSize 2
        sent.map(::identity).distinct() shouldHaveSize 1
        host.changes() shouldBe listOf(revisions + 2, commands + 2, settings)
        editor.revisions() shouldBe 3
    }

    fun demotionBeforeSave(
        host: ConfigurationEditorHost,
        base: String,
    ) {
        val editor = host.editor(base)
        editor.previews("7")
        val before = host.changes()
        host.demote()
        val refused = editor.clickedSaveResponse()
        refused.status() shouldBe 403
        refused.text() shouldNotContain "\"data\""
        assertCleared(editor)
        host.changes() shouldBe before
    }

    fun demotionBeforeReplay(
        host: ConfigurationEditorHost,
        base: String,
    ) {
        val editor = host.editor(base)
        val (revisions, commands, settings) = host.changes()
        editor.previews("7")
        val sent = dropFirstReply(editor)
        editor.save.click()
        assertThat(editor.page.locator("#retry")).isVisible()
        val saved = host.changes()
        saved shouldBe listOf(revisions + 1, commands + 1, settings)
        host.demote()
        val refused = editor.page.waitForResponse({ it.request().method() == "PUT" }) { editor.page.click("#retry") }
        refused.status() shouldBe 403
        for (part in listOf("operation_id", "changed_keys", "\"data\"")) refused.text() shouldNotContain part
        sent.map(::identity).distinct() shouldHaveSize 1
        assertCleared(editor)
        host.changes() shouldBe saved
    }

    /** The server's denial arrives after another read of the same poll has already failed for a passing reason. */
    fun denialBehindATransientFailure(
        host: ConfigurationEditorHost,
        base: String,
    ) {
        val person = host.person(base)
        val editor = ConfigurationEditorPage(person.page, base).open()
        editor.previews("7")
        val before = host.changes()
        deniedAfterAFailure(host, editor)
        val asked = editor.asked()
        host.changes() shouldBe before
        editor.page.unroute(LATER)
        editor.page.unroute(FIRST)
        host.promote(person.id)
        editor.refresh()
        editor.page.waitForTimeout(SETTLE)
        assertCleared(editor)
        asked.shouldBeEmpty()
        editor.page.reload()
        editor.card(ACTIVITY)
        editor.shows("14")
        assertThat(editor.card).containsText("Saved target 14")
        assertThat(editor.fleet).containsText("revision 1.")
    }

    /** The same order while a committed save still waits for its repeat. */
    fun denialBehindATransientFailureWhileUncertain(
        host: ConfigurationEditorHost,
        base: String,
    ) {
        val editor = host.editor(base)
        val (revisions, commands, settings) = host.changes()
        editor.previews("7")
        val sent = dropFirstReply(editor)
        editor.save.click()
        val retry = editor.page.locator("#retry")
        assertThat(retry).isVisible()
        val saved = host.changes()
        saved shouldBe listOf(revisions + 1, commands + 1, settings)
        deniedAfterAFailure(host, editor) { assertThat(retry).isVisible() }
        assertThat(retry).hasCount(0)
        sent shouldHaveSize 1
        host.changes() shouldBe saved
    }

    /**
     * Fails the catalog at once and holds the other two reads, so the page is at "Unknown" with its draft before the server
     * says that the person is no longer an administrator. Any read of a later poll is held for good: a page that loses the
     * denial is not rescued by asking again.
     */
    private fun deniedAfterAFailure(
        host: ConfigurationEditorHost,
        editor: ConfigurationEditorPage,
        meanwhile: () -> Unit = {},
    ) {
        val held = mutableListOf<Route>()
        editor.polled()
        editor.page.route(LATER) { route -> if (route.request().method() == "GET") held += route else route.fallback() }
        editor.page.route(FIRST) { route -> route.fulfill(json(UNAVAILABLE, status = 503)) }
        host.demote()
        editor.refresh()
        editor.page.waitForCondition { held.map { it.request().url().substringAfterLast('/') }.containsAll(listOf("values", "status")) }
        assertThat(editor.notice).hasText("Unknown. The server cannot reach the configuration store.")
        editor.shows("7")
        assertThat(editor.page.locator("#settings")).isVisible()
        meanwhile()
        // A successful read from the previous poll can still arrive. Only the reads released here prove the denial.
        val released = held.toList()
        val requests = released.map { it.request() }
        val answer = editor.page.waitForResponse({ it.request() in requests }) { released.forEach { it.resume() } }
        answer.status() shouldBe 403
        answer.text() shouldContain "\"auth.role_required\""
        assertCleared(editor)
        editor.page.content() shouldNotContain ACTIVITY
    }

    fun forgedControl(
        host: ConfigurationEditorHost,
        editor: ConfigurationEditorPage,
    ) {
        editor.page.selectOption("#visibility", "all")
        val fixed = editor.card("spring.datasource.url")
        assertThat(fixed).isVisible()
        assertThat(fixed.locator("input, select")).hasCount(0)
        val before = host.changes()
        val head = editor.api("values")
        fixed.evaluate(FORGE_CONTROL)
        assertThat(fixed.locator("input")).isVisible()
        val refusals = editor.page.evaluate(SEND_FORGED)
        refusals shouldBe listOf(listOf(403, "configuration.read_only"), listOf(400, "configuration.invalid"))
        host.changes() shouldBe before
        parsed(editor.api("values")) shouldBe parsed(head)
        editor.revisions() shouldBe 1
        editor.card(ACTIVITY)
        editor.previews("7")
        editor.saves(2)
        host.changes() shouldBe listOf(before[0] + 1, before[1] + 1, before[2])
    }

    fun refusalsKeepTheirRecovery(editor: ConfigurationEditorPage) {
        val page = editor.page
        editor.field.fill("8")
        for ((status, code, message) in RECOVERIES) {
            withClue(code) {
                val reference = UUID.randomUUID().toString()
                val reply = """{"correlation_id":"$reference","error":{"code":"configuration.$code","message":"m","details":{}}}"""
                page.route("**/configuration/preview") { route -> route.fulfill(json(reply, status)) }
                editor.preview.click()
                assertThat(editor.notice).containsText(message)
                assertThat(editor.notice).containsText(reference)
                editor.shows("8")
                assertThat(editor.save).isDisabled()
                if (code == "read_only") assertThat(editor.message).containsText("Changed through configuration")
                if (code == "invalid") assertThat(editor.field).hasAttribute("aria-invalid", "true")
                page.unroute("**/configuration/preview")
            }
        }
        assertThat(editor.preview).isDisabled()
        assertThat(editor.field).isDisabled()
    }

    /** Lets the server finish the first save and then loses its reply. */
    private fun dropFirstReply(editor: ConfigurationEditorPage): List<Request> {
        val sent = mutableListOf<Request>()
        editor.page.route("**/configuration/values") { route ->
            val request = route.request()
            if (request.method() == "PUT") sent += request
            if (request.method() == "PUT" && sent.size == 1) {
                route.fetch().status() shouldBe 200
                route.abort()
            } else {
                route.resume()
            }
        }
        return sent
    }

    private fun identity(request: Request): List<String?> =
        listOf(request.headers().getValue("idempotency-key"), request.headers().getValue("if-match"), request.postData())

    private fun assertCleared(editor: ConfigurationEditorPage) {
        assertThat(editor.page.locator("#configuration-editor")).hasText(EXPIRED)
        assertThat(editor.page.locator("#settings")).hasCount(0)
    }

    private fun parsed(text: String) =
        com.google.gson.JsonParser
            .parseString(text)
            .asJsonObject
            .get("data")

    private const val FIRST = "**/configuration/catalog"
    private const val LATER = "**/configuration/{values,status}"

    private val RECOVERIES =
        listOf(
            Triple(400, "invalid", "Check the proposed value"),
            Triple(428, "precondition_required", "Reload the target"),
            Triple(403, "read_only", "Read only"),
            Triple(404, "revision_missing", "no longer available"),
            Triple(412, "stale", "target changed"),
            Triple(409, "command_conflict", "Check history"),
            Triple(503, "unavailable", "Unknown"),
            Triple(409, "incompatible", "compatible server"),
        )

    private const val FORGE_CONTROL =
        """card => {
            const field = document.createElement('input');
            field.value = 'jdbc:postgresql://example.invalid/fixture';
            field.dataset.key = card.dataset.key;
            card.append(field);
        }"""

    private const val SEND_FORGED =
        """async () => {
            const headers = {'Content-Type': 'application/json', 'DP-CSRF-Token': window.DpCsrf.token()};
            headers['If-Match'] = (await fetch('$API/values')).headers.get('ETag');
            const field = document.querySelector("input[data-key='spring.datasource.url']");
            const change = {key: field.dataset.key, action: 'set', value: field.value};
            const replies = [];
            for (const extra of [{}, {ui_editable: true}]) {
                headers['Idempotency-Key'] = crypto.randomUUID();
                const body = JSON.stringify({changes: [{...change, ...extra}]});
                const response = await fetch('$API/values', {method: 'PUT', headers, body});
                replies.push([response.status, (await response.json()).error.code]);
            }
            return replies;
        }"""
}
