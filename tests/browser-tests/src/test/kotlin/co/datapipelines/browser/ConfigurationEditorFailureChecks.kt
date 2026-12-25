package co.datapipelines.browser

import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.matchers.shouldBe

/** The error presentations use the same editor and host as the success paths. */
internal object ConfigurationEditorFailureChecks {
    private const val API = "/api/system/v1/admin/configuration"
    private const val ACTIVITY = "datapipelines.ui.actively-developed-days"
    private const val INPUT = "#settings input[data-key='$ACTIVITY']"
    private const val PREVIEW = "[data-verb=configuration-preview]:visible"
    private const val SAVE = "[data-verb=configuration-save]:visible"
    private const val HELP_CHECK =
            """async () => {
                const response = await fetch('$API/catalog');
                const entries = (await response.json()).data.descriptors;
                const html = await (await fetch('/docs/configuration')).text();
                const help = new DOMParser().parseFromString(html, 'text/html');
                const errors = [];
                const cards = Array.from(document.querySelectorAll('#settings article'));
                if (cards.length !== entries.length) errors.push("form count");
                for (const d of entries) {
                    const row = cards.find(article => article.dataset.key === d.key);
                    const url = row?.querySelector("a")?.getAttribute("href");
                    const section = help.getElementById(d.help_anchor);
                    const content = row?.textContent || '';
                    const text = [d.label, d.description, d.example_help, d.unit,
                        JSON.stringify(d.constraints), JSON.stringify(d.default), d.apply_mode];
                    if (!section || !url || decodeURIComponent(url.split('#')[1]) !== d.help_anchor ||
                        text.filter(Boolean).some(t => !content.includes(t))) errors.push(d.key);
                }
                return errors;
            }"""

    private const val PAGE = "/admin/configuration"

    fun demotionBeforeSave() {
        ConfigurationEditorHost().use { host ->
            val base = host.start().server()
            val admin = host.signedIn(base)
            admin.navigate(base + PAGE)
            preview(admin, "7")
            val before = host.changes()
            host.demote()
            val refused = admin.waitForResponse({ it.request().method() == "PUT" && it.url().endsWith("/values") }) { admin.click(SAVE) }
            refused.status() shouldBe 403
            assertThat(admin.locator("#settings")).hasCount(0)
            host.changes() shouldBe before
        }
    }

    fun formHelpParity() {
        for (injected in listOf(false, true)) {
            ConfigurationEditorHost().use { host ->
                val base = host.start().server(fixture = injected)
                val page = host.signedIn(base)
                page.navigate(base + PAGE)
                page.locator(INPUT).waitFor()
                page.selectOption("#visibility", "all")
                page.evaluate(HELP_CHECK) shouldBe emptyList<String>()
                if (injected) {
                    val next = host.server(fixture = true, revised = true)
                    val upgraded = host.signedIn(next)
                    upgraded.navigate(next + PAGE)
                    assertThat(upgraded.locator(INPUT)).hasValue("14")
                    upgraded.selectOption("#visibility", "all")
                    assertThat(upgraded.locator("#settings")).containsText("Changed explanation for the editor.")
                    upgraded.evaluate(HELP_CHECK) shouldBe emptyList<String>()
                }
            }
        }
    }

    fun refusalsKeepTheirRecovery() {
        fixture { page ->
            val responses = listOf(
                Triple(400, "invalid", "Check the proposed value"),
                Triple(428, "precondition_required", "Reload the target"),
                Triple(403, "read_only", "Read only"),
                Triple(404, "revision_missing", "no longer available"),
                Triple(412, "stale", "target changed"),
                Triple(409, "command_conflict", "Check history"),
                Triple(503, "unavailable", "Unknown"),
                Triple(409, "incompatible", "compatible server"),
            )
            page.fill(INPUT, "8")
            val preview = page.locator("article[data-key='$ACTIVITY'] [data-verb=configuration-preview]")
            for ((status, code, message) in responses) {
                val reference = java.util.UUID.randomUUID().toString()
                val reply =
                    """{"schema_version":1,"correlation_id":"$reference","error":{"code":"configuration.$code","details":{}}}"""
                page.route("**/configuration/preview") { route ->
                    route.fulfill(
                        com.microsoft.playwright.Route.FulfillOptions().setStatus(status).setContentType("application/json").setBody(reply),
                    )
                }
                preview.click()
                assertThat(page.locator("#notice")).containsText(message)
                assertThat(page.locator("#notice")).containsText(reference)
                assertThat(page.locator(INPUT)).hasValue("8")
                page.unroute("**/configuration/preview")
            }
            assertThat(preview).isDisabled()
        }
    }

    private fun preview(page: Page, value: String) {
        page.fill(INPUT, value)
        page.click(PREVIEW)
        assertThat(page.locator(SAVE)).isEnabled()
    }

    private fun fixture(work: (Page) -> Unit) {
        ConfigurationEditorHost().use { host ->
            val base = host.start().server(fixture = true)
            val page = host.signedIn(base)
            page.navigate(base + PAGE)
            page.locator("#settings input").first().waitFor()
            work(page)
        }
    }

}
