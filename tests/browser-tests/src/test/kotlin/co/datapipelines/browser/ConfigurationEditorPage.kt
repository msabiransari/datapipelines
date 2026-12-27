package co.datapipelines.browser

import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.Response
import com.microsoft.playwright.Route
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import java.util.function.Consumer

/** The Configuration page as one signed-in browser uses it, with the activity window as the edited setting. */
internal class ConfigurationEditorPage(
    val page: Page,
    private val base: String,
) {
    val field: Locator = page.locator("#detail input[data-key='$ACTIVITY']")
    val notice: Locator = page.locator("#notice")
    val fleet: Locator = page.locator("#fleet")
    val card: Locator = page.locator("#detail article[data-key='$ACTIVITY']")
    val message: Locator = card.locator("[role=status]")
    val save: Locator = action("save")
    val preview: Locator = action("preview")

    fun open(): ConfigurationEditorPage {
        page.navigate(base + PATH)
        card(ACTIVITY)
        field.waitFor()
        return this
    }

    fun card(key: String): Locator {
        val panel = page.locator("#detail article[data-key='$key']")
        if (!panel.isVisible) {
            page.click("#settings-tab")
            if (page.locator("#panel").isVisible) page.click("#close")
            page.click("#clear")
            page.locator("#entries tr[data-key='$key'] a").click()
        }
        return panel
    }

    fun action(verb: String): Locator = card.locator("[data-verb=configuration-$verb]")

    fun shows(value: String) = assertThat(field).hasValue(value)

    fun previews(value: String) {
        field.fill(value)
        previews()
    }

    fun previews() {
        preview.click()
        assertThat(save).isEnabled()
    }

    fun saves(revision: Int) {
        save.click()
        assertThat(notice).containsText("Saved revision $revision.")
    }

    /** Asks the page to poll now, as it does when its tab becomes visible again. */
    fun refresh() {
        page.evaluate("() => document.dispatchEvent(new Event('visibilitychange'))")
    }

    /** Runs one whole poll now, so that the next one of the page's own timer is seconds away. */
    fun polled() {
        val answered = mutableSetOf<String>()
        val note = Consumer<Response> { if (API in it.url()) answered += it.url().substringAfterLast('/') }
        page.onResponse(note)
        refresh()
        page.waitForCondition { answered.containsAll(READS) }
        page.offResponse(note)
    }

    /** The addresses of the configuration API that this page asks for from now on. */
    fun asked(): List<String> = mutableListOf<String>().also { seen -> page.onRequest { if (API in it.url()) seen += it.url() } }

    fun api(path: String): String =
        page
            .evaluate("async path => (await fetch('$API/' + path, {cache: 'no-store'})).text()", path)
            .toString()

    fun servingBoot(): String = page.evaluate("async () => (await (await fetch('$API/status')).json()).data.serving_boot_id").toString()

    fun revisions(): Int = (page.evaluate("async () => (await (await fetch('$API/history')).json()).data.items.length") as Number).toInt()

    /** Every count that the five overview pages print, by family and metric. */
    @Suppress("UNCHECKED_CAST")
    fun overview(): Map<String, Map<String, String>> = page.evaluate(OVERVIEW, FAMILIES) as Map<String, Map<String, String>>

    fun clickedSaveResponse(): Response =
        page.waitForResponse({ it.request().method() == "PUT" && it.url().endsWith("/values") }) { save.click() }

    companion object {
        const val ACTIVITY = "datapipelines.ui.actively-developed-days"
        const val API = "/api/system/v1/admin/configuration"
        const val PATH = "/admin/configuration"
        const val LINK = "a[href='$PATH']"
        const val WINDOW_METRIC = "actively-developed"
        const val EXPIRED = "Access expired. Sign in again."
        const val STORES = "() => JSON.stringify([{...localStorage}, {...sessionStorage}])"

        /** The time given to a late effect that must not happen. */
        const val SETTLE = 500.0
        const val UNAVAILABLE = """{"error":{"code":"configuration.unavailable","details":{}}}"""

        /** The three reads of one poll. */
        val READS = listOf("catalog", "values", "status")
        val FAMILIES = listOf("pipelines", "templates", "dashboards", "visualizations", "parameter-sets")

        private const val OVERVIEW =
            """async families => {
                const counts = {};
                for (const family of families) {
                    const answer = await fetch('/overview/' + family, {cache: 'no-store'});
                    const page = new DOMParser().parseFromString(await answer.text(), 'text/html');
                    counts[family] = {};
                    for (const metric of page.querySelectorAll('[data-count]')) {
                        const value = metric.querySelector('.app-overview-count-v') || metric;
                        counts[family][metric.dataset.count] = value.textContent.trim().replace(/\s+/g, ' ');
                    }
                }
                return counts;
            }"""

        fun json(
            body: String,
            status: Int = 200,
        ): Route.FulfillOptions =
            Route
                .FulfillOptions()
                .setStatus(status)
                .setContentType("application/json")
                .setBody(body)
    }
}
