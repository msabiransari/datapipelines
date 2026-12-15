package co.datapipelines.browser

import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * Single browser acceptance class for #1287 (R01 — Configure result reuse separately from retention).
 *
 * Verifies the read-only pipeline workspace Overview display across:
 * - omitted caller-controlled retention, cached default SHORT, explicit SHORT, and explicit LONG;
 * - reuse declaration explicitly marked inactive in R01;
 * - `/pipelines/{id}/editor` compatibility redirect;
 * - in-page version switches AND full reloads;
 * - escaped display (no HTML injection), zero edit/save controls for result settings;
 * - zero console/CSP errors.
 */
@Suppress("UNCHECKED_CAST")
class ResultSettingsBrowserTest : BrowserSuite() {
    private fun loginReadyUser(slug: String): String {
        val user =
            seedLocalUser(
                uniqueEmail(slug + generatedPassword("u").take(8)),
                generatedPassword("pw"),
                mustChange = false,
            )
        login(user.email, user.oneTimePassword)
        page.waitForURL("**/dashboard")
        val ws = "r01ui-" + generatedPassword("w").take(8).lowercase()
        createWorkspace(ws)
        return ws
    }

    @Test
    fun `workspace overview displays read-only result reuse and retention across REST, MCP, versions, viewer role, redirect, and reload`() {
        val ws = loginReadyUser("r01")
        val name = "test/r01_ui_${generatedPassword("p").take(6).lowercase()}"
        val templateId = "$name.sql"
        createAndReleaseSqlTemplate(templateId)

        // v1 (released): omitted settings.result -> Caller-controlled (omitted) / Disabled
        val id = createPipeline(name, templateId, resultJson = null)
        release(id, getHash(id))

        // v2 (released): {"cache": true} -> SHORT (default for reuse) / Declared (reuse inactive in R01)
        val hash2 = putDraft(id, name, templateId, resultJson = """{"cache": true}""", ifMatch = getHash(id))
        release(id, hash2)

        // v3 (released): {"retention": "SHORT"} -> SHORT (explicit) / Disabled
        val hash3 = putDraft(id, name, templateId, resultJson = """{"retention": "SHORT"}""", ifMatch = getHash(id))
        release(id, hash3)

        // v4 (draft): {"cache": true, "retention": "LONG"} -> LONG (explicit) / Declared (reuse inactive in R01)
        putDraft(id, name, templateId, resultJson = """{"cache": true, "retention": "LONG"}""", ifMatch = getHash(id))

        // Also author a pipeline via MCP `pipelines_create` with {"cache": true, "retention": "STANDARD"}.
        val mcpKey = createMcpKey("r01-ui-mcp-" + generatedPassword("k").take(6).lowercase())
        val mcpName = "test/r01_mcp_${generatedPassword("m").take(6).lowercase()}"
        val mcpPipelineId = createPipelineViaMcp(mcpKey, mcpName, templateId)

        val errors = collectConsoleAndPageErrors()

        // Compatibility redirect `/pipelines/{id}/editor` lands on `/pipelines/{id}` showing current released v3!
        page.navigate("$baseUrl/pipelines/$id/editor")
        page.waitForURL("**/pipelines/$id**")
        page.locator("#pe-tab-overview").click()
        assertThat(page.locator("[data-pe-result-reuse]")).hasText("Disabled (independent execution)")
        assertThat(page.locator("[data-pe-result-retention]")).hasText("SHORT (explicit)")

        // No edit controls or save actions for result settings anywhere in Overview pane.
        page.locator("#pe-pane-overview input, #pe-pane-overview select, #pe-pane-overview textarea").count() shouldBe 0

        // In-page version switches across v4 (draft LONG + reuse), v2 (cached default SHORT), v1 (omitted)!
        selectVersionInPage(4)
        assertThat(page.locator("[data-pe-result-reuse]")).hasText("Declared (reuse inactive in R01)")
        assertThat(page.locator("[data-pe-result-retention]")).hasText("LONG (explicit)")

        selectVersionInPage(2)
        assertThat(page.locator("[data-pe-result-reuse]")).hasText("Declared (reuse inactive in R01)")
        assertThat(page.locator("[data-pe-result-retention]")).hasText("SHORT (default for reuse)")

        selectVersionInPage(1)
        assertThat(page.locator("[data-pe-result-reuse]")).hasText("Disabled (independent execution)")
        assertThat(page.locator("[data-pe-result-retention]")).hasText("Caller-controlled (omitted)")

        // Full reload on v2 preserves cached-default SHORT display cleanly.
        page.navigate("$baseUrl/pipelines/$id?version=2&tab=overview")
        assertThat(page.locator("[data-pe-result-reuse]")).hasText("Declared (reuse inactive in R01)")
        assertThat(page.locator("[data-pe-result-retention]")).hasText("SHORT (default for reuse)")

        // Verify MCP-authored pipeline displays cleanly in Overview.
        page.navigate("$baseUrl/pipelines/$mcpPipelineId?tab=overview")
        assertThat(page.locator("[data-pe-result-reuse]")).hasText("Declared (reuse inactive in R01)")
        assertThat(page.locator("[data-pe-result-retention]")).hasText("STANDARD (explicit)")
        page.locator("#pe-pane-overview input, #pe-pane-overview select, #pe-pane-overview textarea").count() shouldBe 0

        // Viewer role visibility: viewer sees released v2 read-only, cannot see draft v4, and has zero edit controls.
        val viewer =
            seedLocalUser(
                uniqueEmail("r01v" + generatedPassword("v").take(8)),
                generatedPassword("pw"),
                mustChange = false,
                isAdmin = false,
                role = "viewer",
            )
        addWorkspaceMember(ws, viewer.email, "viewer")
        val viewerSession = newSession()
        try {
            login(viewerSession.page, viewer.email, viewer.oneTimePassword)
            viewerSession.page.waitForURL("**/dashboard")
            enterWorkspace(viewerSession.page, ws)
            viewerSession.page.navigate("$baseUrl/pipelines/$id?version=2&tab=overview")
            assertThat(viewerSession.page.locator("[data-pe-result-reuse]")).hasText("Declared (reuse inactive in R01)")
            assertThat(viewerSession.page.locator("[data-pe-result-retention]")).hasText("SHORT (default for reuse)")
            viewerSession.page.locator("[data-role-note='read-only']").count() shouldBe 1
            viewerSession.page.locator("[data-verb='pipeline-release'], [data-verb='pipeline-purge']").count() shouldBe 0
            viewerSession.page
                .locator("#pe-pane-overview input, #pe-pane-overview select, #pe-pane-overview textarea")
                .count() shouldBe 0
            // Escaped display: rendered nodes contain plain text only, zero child elements.
            viewerSession.page.locator("[data-pe-result-reuse] *, [data-pe-result-retention] *").count() shouldBe 0
        } finally {
            viewerSession.close()
        }

        errors.shouldBeEmpty()
    }

    private fun selectVersionInPage(version: Int) {
        page.locator(".pe-versions a[data-version='$version']").click()
        page.waitForURL("**/pipelines/*?*version=$version*")
    }

    private fun createMcpKey(name: String): String {
        val res =
            page.evaluate(
                """async ([name]) => {
                  const csrf = document.cookie.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
                  const r = await fetch('/api/v1/auth/api-keys', { method: 'POST', credentials: 'same-origin',
                    headers: { 'Content-Type': 'application/json', 'DP-CSRF-Token': csrf ? decodeURIComponent(csrf[1]) : '' },
                    body: JSON.stringify({ name, kind: 'mcp', role: 'author' }) });
                  const d = await r.json();
                  return { status: r.status, key: (d.data && d.data.key) || d.key };
                }""",
                arrayOf(name),
            ) as Map<String, Any?>
        check((res["status"] as Number).toInt() == 201) { "create MCP key failed: $res" }
        return res["key"] as String
    }

    private fun createPipelineViaMcp(
        mcpKey: String,
        name: String,
        templateId: String,
    ): String {
        val res =
            page.evaluate(
                """async ([mcpKey, name, templateId]) => {
                  const msg = {
                    jsonrpc: '2.0', id: 1, method: 'tools/call',
                    params: {
                      name: 'pipelines_create',
                      arguments: {
                        name, display_name: name, description: 'mcp test', parameters: {},
                        settings: { tempdb: { engine: 'H2' }, result: { cache: true, retention: 'STANDARD' } },
                        nodes: [{ id: 'q', description: 'q', type: 'DQL', source: 'tempdb',
                          template: { id: templateId, version: 1 }, depends_on: [] }]
                      }
                    }
                  };
                  const r = await fetch('/mcp', { method: 'POST',
                    headers: { 'DP-API-Key': mcpKey, 'Content-Type': 'application/json', 'Accept': 'application/json, text/event-stream' },
                    body: JSON.stringify(msg) });
                  const text = await r.text();
                  const dataLine = text.split('\n').find(l => l.startsWith('data:'));
                  const root = JSON.parse(dataLine ? dataLine.slice(5).trim() : text);
                  const inner = JSON.parse(root.result.content[0].text);
                  return { status: r.status, id: inner.id || (inner.data && inner.data.id) };
                }""",
                arrayOf(mcpKey, name, templateId),
            ) as Map<String, Any?>
        check((res["status"] as Number).toInt() == 200 && res["id"] != null) { "MCP create failed: $res" }
        return res["id"] as String
    }

    private fun addWorkspaceMember(
        workspaceSlug: String,
        email: String,
        role: String,
    ) {
        val status =
            page.evaluate(
                """async ([ws, email, role]) => {
                  const csrf = document.cookie.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
                  const r = await fetch('/api/v1/workspaces/' + encodeURIComponent(ws) + '/members', {
                    method: 'POST', credentials: 'same-origin',
                    headers: { 'Content-Type': 'application/json', 'DP-CSRF-Token': csrf ? decodeURIComponent(csrf[1]) : '' },
                    body: JSON.stringify({ email, role }) });
                  return r.status;
                }""",
                arrayOf(workspaceSlug, email, role),
            ) as Number
        check(status.toInt() in 200..201) { "add member failed: $status" }
    }

    private fun collectConsoleAndPageErrors(): MutableList<String> {
        val errors = mutableListOf<String>()
        page.onConsoleMessage { msg -> if (msg.type() == "error") errors += msg.text() }
        page.onPageError { err -> errors += err }
        return errors
    }

    private fun createAndReleaseSqlTemplate(id: String) {
        val res =
            page.evaluate(
                """async ([id]) => {
                  const csrf = document.cookie.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
                  const h = { 'Content-Type': 'application/json', 'DP-CSRF-Token': csrf ? decodeURIComponent(csrf[1]) : '' };
                  const c = await fetch('/api/v1/templates', { method: 'POST', credentials: 'same-origin', headers: h,
                    body: JSON.stringify({ id, type: 'sql', dialect: 'H2', display_name: id, description: 'test', body: 'SELECT 1 AS n' }) });
                  const cd = await c.json();
                  const hash = (cd.data && cd.data.body_hash) || cd.body_hash;
                  const r = await fetch('/api/v1/templates/release',
                    { method: 'POST', credentials: 'same-origin', headers: { ...h, 'If-Match': hash },
                      body: JSON.stringify({ name: id }) });
                  return { c: c.status, r: r.status };
                }""",
                arrayOf(id),
            ) as Map<String, Any?>
        check((res["c"] as Number).toInt() == 201 && (res["r"] as Number).toInt() == 200) { "template setup failed: $res" }
    }

    private fun createPipeline(
        name: String,
        templateId: String,
        resultJson: String?,
    ): String {
        val body = buildPipelineBody(name, templateId, resultJson)
        val res =
            page.evaluate(
                """async ([body]) => {
                  const csrf = document.cookie.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
                  const r = await fetch('/api/v1/pipelines', { method: 'POST', credentials: 'same-origin',
                    headers: { 'Content-Type': 'application/json', 'DP-CSRF-Token': csrf ? decodeURIComponent(csrf[1]) : '' },
                    body });
                  const d = await r.json();
                  return { status: r.status, id: (d.data && d.data.id) || d.id };
                }""",
                arrayOf(body),
            ) as Map<String, Any?>
        check((res["status"] as Number).toInt() == 201) { "create pipeline failed: $res" }
        return res["id"] as String
    }

    private fun putDraft(
        id: String,
        name: String,
        templateId: String,
        resultJson: String?,
        ifMatch: String,
    ): String {
        val body = buildPipelineBody(name, templateId, resultJson)
        val res =
            page.evaluate(
                """async ([id, body, ifMatch]) => {
                  const csrf = document.cookie.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
                  const r = await fetch('/api/v1/pipelines/' + id, { method: 'PUT', credentials: 'same-origin',
                    headers: { 'Content-Type': 'application/json', 'If-Match': ifMatch,
                      'DP-CSRF-Token': csrf ? decodeURIComponent(csrf[1]) : '' }, body });
                  const d = await r.json();
                  return { status: r.status, hash: (d.data && d.data.body_hash) || d.body_hash };
                }""",
                arrayOf(id, body, ifMatch),
            ) as Map<String, Any?>
        check((res["status"] as Number).toInt() == 200) { "put draft failed: $res" }
        return res["hash"] as String
    }

    private fun getHash(id: String): String {
        val res =
            page.evaluate(
                """async ([id]) => {
                  const r = await fetch('/api/v1/pipelines/' + id, { credentials: 'same-origin' });
                  const d = await r.json();
                  return (d.data && d.data.body_hash) || d.body_hash;
                }""",
                arrayOf(id),
            )
        return res as String
    }

    private fun release(
        id: String,
        ifMatch: String,
    ) {
        val status =
            page.evaluate(
                """async ([id, ifMatch]) => {
                  const csrf = document.cookie.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
                  const r = await fetch('/api/v1/pipelines/' + id + '/release', { method: 'POST', credentials: 'same-origin',
                    headers: { 'If-Match': ifMatch, 'DP-CSRF-Token': csrf ? decodeURIComponent(csrf[1]) : '' } });
                  return r.status;
                }""",
                arrayOf(id, ifMatch),
            ) as Number
        check(status.toInt() == 200) { "release failed: $status" }
    }

    private fun buildPipelineBody(
        name: String,
        templateId: String,
        resultJson: String?,
    ): String {
        val resultPart = if (resultJson == null) "" else ""","result": $resultJson"""
        return """{"schema_version":1,"name":"$name","display_name":"$name","description":"test","parameters":{},""" +
            """"settings":{"tempdb":{"engine":"H2"}$resultPart},"nodes":[{"id":"q","description":"q","type":"DQL",""" +
            """"source":"tempdb","template":{"id":"$templateId","version":1},"depends_on":[]}]}"""
    }
}
