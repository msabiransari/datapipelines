package co.datapipelines.browser

import com.google.gson.JsonParser
import com.microsoft.playwright.Route
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicReference

/**
 * #1135 r3 — what a person SEES when a picker reads the end user, in a real browser.
 *
 * F5: the Parameter Sets page's existing session refusal state, for both reasons a set is evaluated only through a
 * dashboard — it reads `:end_user_id` (`reads_end_user`), or that cannot be decided (`undecided`, a stored version that
 * carries the reserved control). The page shows the code and D4's sentence exactly; the response it consumed keeps the
 * structured reason.
 *
 * F7: the field an embedded caller's failing picker renders. The board page's own parameters request is replayed
 * byte-for-byte against the REAL keyed route (a dashboard key and the end-user header), and the browser is fed that
 * real projected answer: the rendered row carries the retained code and the fixed sentence, and neither the driver's
 * text nor the identity reaches the field. The missing-sentence fallback keeps its own test in
 * [DashboardParametersPaneBrowserTest].
 */
class PickerEndUserBrowserTest : ParameterSetBrowserSuite() {
    @BeforeEach
    fun desktopWidth() {
        desktopBoard()
    }

    @Test
    fun `the Parameter Sets page shows D4's sentence for a set that reads the end user and for an undecided one`() {
        startTrace()
        val root = ready("pseu")
        val datasource = registerSourceDatasource()
        createTemplate("$root/parameters/mine.sql", MY_OPTIONS)
        val picker =
            """{"name":"mine","label":"Mine","type":"STRING","kind":"SELECT","cardinality":"SINGLE","required":true,""" +
                """"source":{"template":{"id":"$root/parameters/mine.sql","version":1},"datasource":"$datasource"}}"""
        val (reader, readerHash) = createSet(setBody("$root/parameters/reader", "[$picker]"))
        release(reader, readerHash, withTemplates = true)
        val (legacy, legacyHash) = createSet(setBody("$root/parameters/legacy", "[${constants("region", listOf("north"))}]"))
        release(legacy, legacyHash)
        // A stored version written before the name was reserved: no route can write it now, so SQL does.
        sql(
            "UPDATE parameter_set_versions SET body_json = jsonb_set(body_json, '{parameters}', body_json->'parameters' || " +
                "'[{\"name\":\"end_user_id\",\"label\":\"Old\",\"type\":\"STRING\",\"kind\":\"INPUT\"}]'::jsonb) " +
                "WHERE version = 1 AND parameter_set_id = '$legacy'::uuid",
        )

        mapOf(reader to "reads_end_user", legacy to "undecided").forEach { (id, reason) ->
            val response =
                page.waitForResponse({ it.request().method() == "POST" && "/parameter-sets/$id/" in it.url() }) {
                    page.navigate("$baseUrl/parameter-sets/$id")
                }
            response.status() shouldBe 409
            val error = JsonParser.parseString(response.text()).asJsonObject.getAsJsonObject("error")
            error.get("code").asString shouldBe END_USER_REQUIRED
            error.getAsJsonObject("details").get("reason").asString shouldBe reason
            page.waitForSelector("#ps-form-error:not([hidden])")
            page.locator("#ps-form-error-code").innerText() shouldBe END_USER_REQUIRED
            page.locator("#ps-form-error-message").innerText() shouldBe EVALUATED_THROUGH_A_DASHBOARD
        }
        drainCspViolations().shouldBeEmpty()
    }

    @Test
    fun `an embedded caller's failing picker renders the real projection - its code and fixed sentence, neither marker`() {
        startTrace()
        val root = ready("pseuf")
        val board = seedBoard(root)
        val datasource = registerSourceDatasource()
        createTemplate("$root/parameters/fails.sql", FAILS_FOR_A_REAL_PERSON)
        val picker =
            """{"name":"child","label":"Child","type":"STRING","kind":"SELECT","cardinality":"SINGLE","required":false,""" +
                """"source":{"template":{"id":"$root/parameters/fails.sql","version":1},"datasource":"$datasource"}}"""
        val setName = "$root/parameters/failing"
        val (set, hash) = createSet(setBody(setName, "[$picker]"))
        release(set, hash, withTemplates = true)
        sql(
            "UPDATE dashboard_versions SET body_json = jsonb_set(body_json, '{parameter_set}', " +
                "'{\"name\":\"$setName\",\"version\":1}'::jsonb) WHERE dashboard_id = '$board'::uuid",
        )
        val key = mintDashboardKey("$root/boards")
        val projected = AtomicReference<HttpResponse<String>>()
        // Optional, so the field carries the query's failure alone (a required picker with no options adds required_missing).
        val relay = "**/picker-test-relay/api/v1/dashboards/$board/runtime/**"
        page.route(relay) { route ->
            val answer = asEmbeddedCaller(route, board, key)
            if (route.request().url().endsWith("/parameters")) projected.set(answer)
            route.fulfill(
                Route
                    .FulfillOptions()
                    .setStatus(answer.statusCode())
                    .setContentType(answer.headers().firstValue("content-type").orElse("application/json"))
                    .setBody(answer.body()),
            )
        }
        try {
            mountRelayClient(board)
            page.waitForSelector("$CHILD_ROW .dp-dashboard-parameter-error[role=alert]")
            val answer = projected.get()
            answer.statusCode() shouldBe 200
            val child =
                JsonParser
                    .parseString(answer.body())
                    .asJsonObject
                    .getAsJsonObject("data")
                    .getAsJsonArray("parameters")
                    .map { it.asJsonObject }
                    .single { it.get("name").asString == "child" }
            val error = child.getAsJsonObject("state").getAsJsonArray("errors")[0].asJsonObject
            error.get("code").asString shouldBe QUERY_FAILED
            error.get("message").asString shouldBe FALLBACK_SENTENCE
            answer.body() shouldNotContain IDENTITY_MARKER
            answer.body() shouldNotContain DRIVER_MARKER
            // The field itself: its words, its code attribute, and the whole row's markup.
            val field = "$CHILD_ROW .dp-dashboard-parameter-error"
            page.textContent(field).orEmpty() shouldContain FALLBACK_SENTENCE
            page.getAttribute(field, "data-dp-code") shouldBe QUERY_FAILED
            val row = page.locator(CHILD_ROW).evaluate("element => element.outerHTML") as String
            row shouldNotContain IDENTITY_MARKER
            row shouldNotContain DRIVER_MARKER
        } finally {
            page.unroute(relay)
        }
    }

    private fun mountRelayClient(board: String) {
        page.navigate("$baseUrl/dashboards/$board")
        page.waitForFunction("() => window.DatapipelinesDashboard && window.__dpPage")
        page.evaluate(
            """(id) => {
              const runtime = window.DatapipelinesDashboard;
              const container = document.getElementById('dp-board');
              window.__dpPage.instance = runtime.init({
                server: { credentials: { proxyBaseUrl: '/picker-test-relay' } },
                dashboard: { id, version: 'released' },
                container,
                adapter: runtime.adapters(container, { parametersContainer: document.getElementById('dp-board-filters') })
              });
            }""",
            board,
        )
    }

    /** Relay the fixture's browser request to the real runtime using a bound dashboard key. */
    private fun asEmbeddedCaller(
        route: Route,
        board: String,
        key: String,
    ): HttpResponse<String> {
        val request = route.request()
        val segment = request.url().substringAfter("/runtime/")
        val body = request.postData()?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val keyed =
            HttpRequest
                .newBuilder(URI("$baseUrl/api/v1/dashboards/$board/runtime/$segment"))
                .header("DP-API-Key", key)
                .header("DP-End-User-Id", IDENTITY_MARKER)
                .header("Content-Type", "application/json")
                .header("Accept", request.headerValue("accept") ?: "application/json")
                .method(request.method(), body)
                .build()
        return HttpClient.newHttpClient().send(keyed, HttpResponse.BodyHandlers.ofString())
    }

    /** A dashboard key minted through the REST route (the signed-in admin's page) and bound to [folder]. */
    @Suppress("UNCHECKED_CAST")
    private fun mintDashboardKey(folder: String): String {
        val result =
            page.evaluate(
                """async (folder) => {
                  const csrf = document.cookie.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
                  const headers = { 'Content-Type': 'application/json', 'DP-CSRF-Token': csrf ? decodeURIComponent(csrf[1]) : '' };
                  const minted = await fetch('/api/v1/auth/api-keys', { method: 'POST', credentials: 'same-origin', headers,
                    body: JSON.stringify({ name: 'end user picker ' + Date.now(), kind: 'dashboard' }) });
                  if (!minted.ok) return { error: 'mint ' + minted.status + ' ' + (await minted.text()).slice(0, 300) };
                  const key = (await minted.json()).data;
                  const bound = await fetch('/api/v1/dashboards/bindings', { method: 'POST', credentials: 'same-origin', headers,
                    body: JSON.stringify({ api_key_id: key.id, name_prefix: folder }) });
                  if (!bound.ok) return { error: 'bind ' + bound.status + ' ' + (await bound.text()).slice(0, 300) };
                  return { key: key.key };
                }""",
                folder,
            ) as Map<String, Any?>
        check(result["error"] == null) { "the dashboard key failed: ${result["error"]}" }
        return result["key"] as String
    }

    private companion object {
        const val CHILD_ROW = "#dp-board-filters [data-dp-parameter=\"child\"]"
        const val END_USER_REQUIRED = "parameter.evaluate.end_user_required"
        const val EVALUATED_THROUGH_A_DASHBOARD = "This set shows each person their own options. It is evaluated through a dashboard."
        const val QUERY_FAILED = "pipeline.node.query_execution_failed"
        const val FALLBACK_SENTENCE = "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team."
        const val DRIVER_MARKER = "DRIVER-MARK-5e1"
        const val IDENTITY_MARKER = "IDENTITY-MARK-9c7"
        const val MY_OPTIONS =
            "SELECT CAST(:end_user_id AS TEXT) AS value, 'Mine' AS display_value, FALSE AS is_default ORDER BY 1"

        /** The save-time trial's sample passes; a real person's id fails the cast, and the driver quotes both markers. */
        const val FAILS_FOR_A_REAL_PERSON =
            "SELECT CASE WHEN CAST(:end_user_id AS TEXT) = 'sample' THEN 'ok' " +
                "ELSE CAST(CAST(CAST(:end_user_id AS TEXT) || '-$DRIVER_MARKER' AS INTEGER) AS TEXT) END AS value, " +
                "'Child' AS display_value, FALSE AS is_default ORDER BY 1"
    }
}
