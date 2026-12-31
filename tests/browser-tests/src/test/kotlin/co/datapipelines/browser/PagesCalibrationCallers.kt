package co.datapipelines.browser

import com.microsoft.playwright.Page
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The production entries that raise the live-execution counters of [PagesAuthoringBrowserProbe], driven by the
 * signed-in browser session over the server's own HTTP routes (#1354-r2.9). Nothing here knows an observer:
 * - [releaseThroughConfirmation] submits `POST /pages-admin/{workspaceId}/pages/{id}/release`. Its release probe runs
 *   `designCompilation` → `pagesReadCoordinator` → the source reader over a nested pipeline on the certified source.
 * - [executeAndReadResult] submits `POST /api/v1/pipelines/{id}/execute`, which records an execution and stores its
 *   result, then reads that result back through `GET /api/v1/executions/{id}/result`.
 */
internal class PagesCalibrationCallers(
    private val page: Page,
    private val baseUrl: String,
    private val workspaceId: UUID,
    private val sources: PagesAuthoringBrowserProbe.SeededCalibrationSources,
) {
    private val releases = AtomicInteger(0)

    /** Saves a fresh draft whose pageable binding names the nested pipeline, then releases it through its form. */
    fun releaseThroughConfirmation() {
        val n = releases.incrementAndGet()
        page.navigate("$baseUrl/pages-admin/$workspaceId/pages/new")
        page.fill(
            "#design-body",
            sources.boundPageBody(
                name = "BrowserProbe$n",
                route = "/browser-probe-$n",
                title = "Probe $n",
                pipeline = sources.parentPipelineName,
                site = PagesAuthoringBrowserProbe.CALIBRATION_SITE,
            ),
        )
        page.fill("#design-demo", "")
        page.click("[data-pages-design-form] button[type='submit']:not([formaction])")
        page.waitForURL("**/pages-admin/$workspaceId/pages/*?version=1")
        val pageId = page.url().substringAfterLast("/").substringBefore("?")

        page.navigate("$baseUrl/pages-admin/$workspaceId/pages/$pageId/release?version=1")
        val submit = page.locator("[data-pages-lifecycle-confirm] button[type='submit']")
        val answer =
            page.waitForResponse(
                { it.request().method() == "POST" && it.url().endsWith("/pages/$pageId/release") },
                { submit.click() },
            )
        val refusal = if (answer.status() == SEE_OTHER) "" else answer.text()
        withClue("release of the nested bound page: $refusal") { answer.status() shouldBe SEE_OTHER }
        page.waitForURL("**/pages-admin/$workspaceId/pages/$pageId?version=1")
    }

    /** Runs the recorded pipeline to its end over the event stream and reads its stored rows back. */
    fun executeAndReadResult() {
        val executed = send("POST", "/api/v1/pipelines/${sources.childPipelineId}/execute", """{"version":1}""")
        val executionId = requireNotNull(EXECUTION_ID.find(executed)) { "no execution id in the stream: $executed" }.groupValues[1]
        send("GET", "/api/v1/executions/$executionId/result", null) shouldContain LIVE_MARKER
    }

    @Suppress("UNCHECKED_CAST")
    private fun send(
        method: String,
        url: String,
        body: String?,
    ): String {
        val answer =
            page.evaluate(
                """async (args) => {
                  const csrf = document.cookie.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
                  const headers = {'DP-CSRF-Token': csrf ? decodeURIComponent(csrf[1]) : '', 'Content-Type': 'application/json'};
                  const res = await fetch(args.url, {method: args.method, credentials: 'same-origin', headers, body: args.body ?? undefined});
                  return {status: res.status, body: await res.text()};
                }""",
                mapOf("method" to method, "url" to url, "body" to body),
            ) as Map<String, Any?>
        val text = answer["body"] as String
        withClue("$method $url: $text") { (answer["status"] as Number).toInt() shouldBe OK }
        return text
    }

    private companion object {
        const val OK = 200
        const val SEE_OTHER = 303
        const val LIVE_MARKER = "LivePgMarker"
        val EXECUTION_ID = Regex(""""execution_id"\s*:\s*"([0-9a-f-]{36})"""")
    }
}

/** One page design with a pageable pipeline binding on [pipeline] and a record binding on the seeded shape. */
internal fun PagesAuthoringBrowserProbe.SeededCalibrationSources.boundPageBody(
    name: String,
    route: String,
    title: String,
    pipeline: String = pagedPipelineName,
    site: String = "community",
): String =
    """{"name":"$name","site":"$site","route":"$route","title":"$title",""" +
        """"metadata":{"description":"Synthetic $title","index":true},"layout":"single-column@1",""" +
        """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
        """"slots":{"main":[""" +
        """{"id":"t1","component":"table@1","binding":"pipe_rows",""" +
        """"props":{"caption":"Pipe","columns":[{"field":"label","label":"Label"}]}},""" +
        """{"id":"t2","component":"table@1","binding":"rec_rows",""" +
        """"props":{"caption":"Rec","columns":[{"field":"label","label":"Label"}]}}]},""" +
        """"parameters":{"q":{"from":"query","type":"STRING","label":"Query","nullable":true}},"bindings":{""" +
        """"pipe_rows":{"pipeline":"$pipeline@1","shape":"$shapeName@1/public",""" +
        """"cardinality":"many","required":true,"inputs":{"q":{"parameter":"q"}},"fields":{"label":"label"},""" +
        """"paging":{"size":10,"offset_input":"start_row","limit_input":"fetch_rows","order":["id"]}},""" +
        """"rec_rows":{"type":"faq","records":"$shapeName@1/public","cardinality":"many","required":true}}}"""
