package co.datapipelines.browser

import com.microsoft.playwright.Page
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Paths
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The promotion page's transfer-family rows in a REAL browser (#10 L1c) — the
 * [PromotionSetsBrowserTest] shape: a seeded workspace admin signs in, opens `/promotion`,
 * and the plan must offer the workspace's promotable visualizations and dashboards in their
 * own tables — `name="visualization"` / `name="dashboard"` checkboxes inside the same form as
 * the pipelines' — with the read-only arm for a non-promoter carrying the same rows without
 * any input.
 *
 * The higher environment is a STUB on a loopback port (the browser harness boots ONE app per
 * spec class), so every released object reads "absent on target" — the visible-candidate
 * state the screens photograph. The promotion act itself is `PromotionTwoDeploymentE2eTest`'s
 * (Orders 60–61), and this suite's subject is the PAGE. #791 adds three cases that DO submit the
 * form: the stub's inventory lists the datasources a case registered with it, its push context
 * answers the reply the case set (an `Applied`, or a refusal) and counts the pushes, and its
 * inventory is never cached (`inventory-cache-ttl-seconds` 0), so no page shows another case's
 * inventory. Each such case unticks every checkbox, ticks its own pipeline alone, submits, proves
 * exactly ONE push naming that pipeline arrived, then reads the toast the redirect renders.
 *
 * The fixtures are released BY SQL — the evidence gate refuses every REST release until L4,
 * so the rows a real release writes (V42) are stamped directly, the L2 fixtures' precedent.
 * The dashboard's fixture pipeline is the suite's own (datasource, DQL template, pipeline —
 * each released over REST), so nothing depends on which sample content a deployment ships.
 */
class PromotionTransferBrowserTest : BrowserSuite() {
    @Test
    fun `the page offers the transfer families to a promoter, light and dark`() {
        startTrace()
        val admin = remember(seedLocalUser(uniqueEmail("promo-tx-admin"), generatedPassword("pw"), mustChange = false))
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")

        val suffix = "p" + suffix()
        postForBody(
            sessionAuth(),
            "/api/v1/datasources",
            """{"name": "tx-ds-$suffix", "display_name": "Transfer rows", "dialect": "H2",
               "jdbc_url": "jdbc:h2:mem:tx_$suffix;DB_CLOSE_DELAY=-1", "username": "sa", "password": "sa"}""",
            expected = 201,
        )
        val pipeline = createReleasedPipelineFixture(suffix)
        createReleasedVisualization(suffix)
        createReleasedDashboard(suffix, pipeline)

        // The promoter sees the two family tables inside the form, with the same Send column.
        page.navigate("$baseUrl/promotion")
        page.waitForSelector("#app-main h2:has-text('Visualizations')")
        // The reused browser database holds earlier runs' dashboards too (each admitted) — the
        // assertion is THIS run's rows, pinned by value, the 313 test's shape.
        page.locator("form input[name=visualization][value=\"tx-viz/$suffix\"]").count() shouldBe 1
        page.locator("form table[data-promotion-visualizations=send] th:has-text('Send')").count() shouldBe 1
        page.locator("form input[name=dashboard][value=\"tx-dash/$suffix\"]").count() shouldBe 1
        page.locator("form table[data-promotion-dashboards=send] th:has-text('Send')").count() shouldBe 1

        // One form, one submit — the family checkboxes ride the same form as the pipelines'.
        page.locator("form button[data-verb=promote]").count() shouldBe 1

        // Light and dark, per the screens contract.
        ensureTheme("light")
        screenshot("promotion-transfer-light")
        ensureTheme("dark")
        screenshot("promotion-transfer-dark")
    }

    @Test
    fun `a non-promoter reads the family rows with no input anywhere`() {
        // The datasource is a workspace-admin fixture (datasource.manage); the AUTHOR builds the rest —
        // templates, pipelines, visualizations and dashboards are all author verbs.
        val admin = remember(seedLocalUser(uniqueEmail("promo-tx-admin2"), generatedPassword("pw"), mustChange = false))
        val author =
            remember(
                seedLocalUser(
                    uniqueEmail("promo-tx-author"),
                    generatedPassword("pw"),
                    mustChange = false,
                    isAdmin = false,
                    role = "author",
                ),
            )
        val suffix = "a" + suffix()
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")
        postForBody(
            sessionAuth(),
            "/api/v1/datasources",
            """{"name": "tx-ds-$suffix", "display_name": "Transfer rows", "dialect": "H2",
               "jdbc_url": "jdbc:h2:mem:txa_$suffix;DB_CLOSE_DELAY=-1", "username": "sa", "password": "sa"}""",
            expected = 201,
        )
        // The author signs in on a FRESH context (the admin's page cannot reach /login again) and
        // walks there: the reader arm's subject is what a non-promoter sees.
        val readerPage = newSession().page
        readerPage.navigate("$baseUrl/login")
        readerPage.fill("#login-email", author.email)
        readerPage.fill("#login-password", author.oneTimePassword)
        readerPage.click("form button[type=submit]")
        readerPage.waitForURL("**/dashboard")

        val pipeline = createReleasedPipelineFixture(suffix)
        createReleasedVisualization(suffix)
        createReleasedDashboard(suffix, pipeline)

        readerPage.navigate("$baseUrl/promotion")
        readerPage.waitForSelector("table[data-promotion-plan-visualizations=read-only]")
        readerPage.content() shouldContain "tx-viz/$suffix"
        readerPage.content() shouldContain "tx-dash/$suffix"
        // The reader arm: no form, no checkbox — the same content, no control the server would refuse.
        val main = readerPage.locator("main").innerHTML()
        main.contains("<form") shouldBe false
        main.contains("name=\"visualization\"") shouldBe false
        main.contains("name=\"dashboard\"") shouldBe false
    }

    // ------------------------------------------------------------------ #791 the lake toasts

    @Test
    fun `51 lake warnings - one warning toast, no success toast, the exact count and three samples as text, light and dark`() {
        val pipeline = promotableFixture("w")
        val rows =
            (0 until 50).joinToString(",") { i ->
                val name = if (i == 0) "tx/<b>bold</b>&co" else "tx/row_$i"
                """{"family":"pipeline","name":${json(name)},"version":3,"node_id":"read","datasource":"lake_main",""" +
                    """"written":{"catalog":null,"schema":null,"table":"events"},""" +
                    """"sender":{"namespace":["north"],"table":"events"},"target":{"namespace":["south"],"table":"events"}}"""
            }
        replyWith(200, applied(""","lake_warnings":{"compared":true,"total":51,"rows":[$rows]}"""))
        ensureTheme("light")

        submitOnly(pipeline)

        val toast = page.locator(".ds-toast-warning")
        toast.first().waitFor()
        toast.count() shouldBe 1
        page.locator(".ds-toast-success").count() shouldBe 0
        val text = toast.first().innerText()
        text shouldContain "Promoted with warnings"
        text shouldContain "51 lake table name(s) resolve to a different table on the target"
        text shouldContain "lists 50 of them (pipeline.promotion.lake_warnings)"
        text shouldContain "events in tx/<b>bold</b>&co v3: north.events here, south.events on the target"
        text shouldContain "events in tx/row_1 v3: north.events here, south.events on the target"
        text shouldContain "events in tx/row_2 v3: north.events here, south.events on the target"
        (text.contains("tx/row_3 ")) shouldBe false
        // The name is TEXT: no element was made of it.
        page.locator(".ds-toast-warning .ds-toast-body b").count() shouldBe 0
        screenshot("promotion-lake-warnings-light")

        ensureTheme("dark")
        page.reload()
        page.locator(".ds-toast-warning").first().waitFor()
        screenshot("promotion-lake-warnings-dark")
    }

    @Test
    fun `a lake_table_unavailable refusal - one danger toast naming both remedies`() {
        val pipeline = promotableFixture("r")
        replyWith(
            409,
            """{"schema_version":1,"correlation_id":"stub","error":{"code":"pipeline.promotion.lake_table_unavailable",""" +
                """"message":"The batch reads 1 lake table name(s) this deployment cannot serve (events).",""" +
                """"details":{"unavailable":[],"unavailable_truncated":false}}}""",
        )

        submitOnly(pipeline)

        val toast = page.locator(".ds-toast-danger")
        toast.first().waitFor()
        toast.count() shouldBe 1
        toast.first().innerText() shouldContain
            "The target cannot serve a lake table these objects read: the table is not registered there, or its name is " +
            "written without a namespace and cannot be resolved there. Register the table on the target, or release a " +
            "version that writes the namespace."
        page.locator(".ds-toast-success").count() shouldBe 0
    }

    @Test
    fun `a reply without lake_warnings - an older receiver - shows the success toast and no warning`() {
        val pipeline = promotableFixture("o")
        replyWith(200, applied(""))

        submitOnly(pipeline)

        page.locator(".ds-toast-success").first().waitFor()
        page.locator(".ds-toast-success").count() shouldBe 1
        page.locator(".ds-toast-warning").count() shouldBe 0
    }

    /** Signs a promoter in, registers the case's datasource here AND in the stub's inventory, releases its pipeline. */
    private fun promotableFixture(tag: String): String {
        val admin = remember(seedLocalUser(uniqueEmail("promo-lake-$tag"), generatedPassword("pw"), mustChange = false))
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")
        val suffix = tag + suffix()
        postForBody(
            sessionAuth(),
            "/api/v1/datasources",
            """{"name": "tx-ds-$suffix", "display_name": "Lake warnings", "dialect": "H2",
               "jdbc_url": "jdbc:h2:mem:txl_$suffix;DB_CLOSE_DELAY=-1", "username": "sa", "password": "sa"}""",
            expected = 201,
        )
        stubDatasources += "tx-ds-$suffix"
        return createReleasedPipelineFixture(suffix)
    }

    /** Opens the page, unticks EVERY checkbox, ticks [pipeline] alone, submits; exactly one push naming it alone arrived. */
    private fun submitOnly(pipeline: String) {
        val pushesBefore = pushes.get()
        page.navigate("$baseUrl/promotion")
        val box = page.locator("form input[type=checkbox][name=name][value=\"$pipeline\"]")
        box.waitFor()
        page.evaluate("() => document.querySelectorAll('form input[type=checkbox]').forEach(c => { c.checked = false })")
        box.check()
        page.locator("form input[type=checkbox]:checked").count() shouldBe 1
        page.locator("form button[data-verb=promote]").click()
        page.waitForURL(java.util.function.Predicate { url -> url.contains("/promotion?ok=") || url.contains("/promotion?error=") })
        pushes.get() - pushesBefore shouldBe 1
        // The module's compile classpath carries ObjectMapper but not Jackson's tree types: the page parses the body.
        page.evaluate("body => JSON.parse(body).pipelines.map(p => p.name)", lastPush) shouldBe listOf(pipeline)
    }

    private fun applied(extra: String) =
        """{"schema_version":1,"correlation_id":"stub","data":{"workspace":"default","source_env":"browser",""" +
            """"templates":1,"pipelines":1$extra}}"""

    private fun replyWith(
        status: Int,
        body: String,
    ) {
        pushStatus = status
        pushReply = body
    }

    private fun json(value: String): String = quoted(value)

    // ------------------------------------------------------------------ fixture

    /** Unique per call AND per run — the browser database is a reused container; a reused name is a 409. */
    private fun suffix(): String =
        generatedPassword("s").take(4).lowercase() +
            java.lang.Long
                .toString(System.nanoTime(), 36)
                .takeLast(8)

    /** The response's `data.id` — the server-assigned UUID (the body's own `id` keys are node ids, never UUIDs). */
    private fun dataId(body: String): String =
        Regex("\"id\":\"([0-9a-f-]{36})\"").find(body)?.groupValues?.get(1) ?: error("no data.id (uuid) in $body")

    /** The response's `data.body_hash` — the 64-hex sha256 (the body's node keys never carry one). */
    private fun dataHash(body: String): String =
        Regex("\"body_hash\":\"([0-9a-f]{64})\"").find(body)?.groupValues?.get(1) ?: error("no data.body_hash in $body")

    /** The fixture pipeline over the datasource the CALLER registered (a workspace-admin fixture — see the tests). */
    private fun createReleasedPipelineFixture(suffix: String): String {
        val auth = sessionAuth()
        val template =
            postForBody(
                auth,
                "/api/v1/templates",
                """{"id": "tx-tpl-$suffix/rows.sql", "dialect": "H2", "display_name": "Rows", "description": "the fixture select",
                   "body": "SELECT month, amount FROM revenue ORDER BY month"}""",
                expected = 201,
            )
        post(
            auth,
            "/api/v1/templates/release",
            """{"name": "tx-tpl-$suffix/rows.sql"}""",
            headers = mapOf("If-Match" to dataHash(template)),
            expected = 200,
        )
        val pipeline =
            postForBody(
                auth,
                "/api/v1/pipelines",
                """{"schema_version": 1, "name": "tx-pipe-$suffix/revenue", "display_name": "Revenue", "description": "the fixture source",
                   "nodes": [{"id": "read", "description": "read", "type": "DQL", "source": "tx-ds-$suffix",
                              "template": {"id": "tx-tpl-$suffix/rows.sql", "version": 1},
                              "output": {"target": "caller"}, "depends_on": []}]}""",
                expected = 201,
            )
        post(
            auth,
            "/api/v1/pipelines/${dataId(pipeline)}/release",
            "",
            headers = mapOf("If-Match" to dataHash(pipeline)),
            expected = 200,
        )
        return "tx-pipe-$suffix/revenue"
    }

    /**
     * A released visualization: created as a DRAFT over the session's REST, then stamped by SQL (the L2 precedent). A
     * `table` (#860): the family rows are about the artifact, not its drawing.
     */
    private fun createReleasedVisualization(suffix: String) {
        val created =
            postForBody(
                sessionAuth(),
                "/api/v1/visualizations",
                """
                {"name": "tx-viz/$suffix", "display_name": "Revenue", "description": "the promotion page's family rows (#10 L1c)",
                 "renderer": {"kind": "table", "version": "1"},
                 "inputs": {"revenue": {"columns": [{"name": "month", "type": "DATE", "nullable": false},
                                                    {"name": "amount", "type": "DECIMAL", "nullable": false}]}},
                 "config": {"columns": [{"label": "Month", "values": []}, {"label": "Amount", "values": []}]},
                 "bindings": {"columns[0].values": "month", "columns[1].values": "amount"},
                 "presentation": {"title": "Revenue", "tokens": {"series": "categorical"}},
                 "tests": {"cases": [{"name": "twelve months", "fixtures": {"revenue": [{"month": "2026-01-01", "amount": 10.5}]},
                                      "assertions": [{"kind": "rendered"}]}]}}
                """.trimIndent(),
                expected = 201,
            )
        stampReleased("visualizations", "visualization_versions", "visualization_id", dataId(created))
    }

    /** A released dashboard pinning the visualization over the fixture pipeline (no set pin — the set facts are optional). */
    private fun createReleasedDashboard(
        suffix: String,
        pipeline: String,
    ) {
        val pipelineVersion = scalar("SELECT current_version FROM pipelines WHERE name = '$pipeline'")
        val created =
            postForBody(
                sessionAuth(),
                "/api/v1/dashboards",
                """
                {"name": "tx-dash/$suffix", "display_name": "Revenue overview", "description": "the promotion page's family rows (#10 L1c)",
                 "sources": [
                   {"name": "src0", "pipeline": {"name": "$pipeline", "version": $pipelineVersion}, "parameters": {}}
                 ],
                 "visualizations": [
                   {"name": "chart_a", "type": "visualization", "visualization": {"name": "tx-viz/$suffix", "version": 1},
                    "inputs": {"revenue": {"source": "src0"}}, "timeout_seconds": 120}
                 ],
                 "actions": [{"name": "refresh_overview", "type": "refresh", "scope": "targets",
                              "targets": ["chart_a"], "initial": true}],
                 "action_controls": [{"name": "refresh_button", "type": "action_control",
                                      "action": "refresh_overview", "label": "Apply"}],
                 "layout": {"grid": [
                            {"name": "chart_a", "x": 0, "y": 0, "w": 6, "h": 4},
                            {"name": "refresh_button", "x": 0, "y": 4, "w": 2, "h": 1}], "columns": 12},
                 "timeouts": {"refresh_seconds": 300}}
                """.trimIndent(),
                expected = 201,
            )
        stampReleased("dashboards", "dashboard_versions", "dashboard_id", dataId(created))
    }

    /** The rows a real release writes (V42), stamped by SQL — the evidence gate refuses REST releases until L4. */
    private fun stampReleased(
        table: String,
        versionsTable: String,
        fkColumn: String,
        id: String,
    ) {
        // The seeded member of `default` released these rows (V42's released_by FK needs a real user).
        val admin = scalar("SELECT id FROM users WHERE email = '$seededEmail'")
        DriverManager
            .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
            .use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "UPDATE $versionsTable SET status = 'RELEASED', released_at = NOW(), released_by = '$admin'" +
                            " WHERE $fkColumn = '$id' AND version = 1",
                    )
                    statement.execute("UPDATE $table SET current_version = 1 WHERE id = '$id'")
                }
            }
    }

    private fun scalar(sql: String): String =
        DriverManager
            .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
            .use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { rs ->
                        check(rs.next()) { "no row for: $sql" }
                        rs.getString(1)
                    }
                }
            }

    /** POSTs [body] as the signed-in session and returns the response body — the fixture suites' helper shape. */
    private fun postForBody(
        auth: RestAuth,
        path: String,
        body: String,
        expected: Int,
    ): String {
        val request =
            HttpRequest
                .newBuilder(URI.create("$baseUrl$path"))
                .header("Cookie", auth.cookie)
                .header("DP-CSRF-Token", auth.csrf)
                .header("DP-Workspace", auth.workspace)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != expected) {
            throw AssertionError("POST $path failed (status=${response.statusCode()}): ${response.body()}")
        }
        return response.body()
    }

    private fun post(
        auth: RestAuth,
        path: String,
        body: String,
        expected: Int,
        headers: Map<String, String> = emptyMap(),
    ) {
        val builder =
            HttpRequest
                .newBuilder(URI.create("$baseUrl$path"))
                .header("Cookie", auth.cookie)
                .header("DP-CSRF-Token", auth.csrf)
                .header("DP-Workspace", auth.workspace)
                .header("Content-Type", "application/json")
        headers.forEach { (name, value) -> builder.header(name, value) }
        val response =
            HttpClient
                .newHttpClient()
                .send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != expected) {
            throw AssertionError("POST $path failed (status=${response.statusCode()}): ${response.body()}")
        }
    }

    private fun sessionAuth(): RestAuth {
        val cookies = page.context().cookies().associate { it.name to it.value }
        val session = checkNotNull(cookies["dp_session"]) { "no dp_session cookie in the browser context" }
        val csrf = checkNotNull(cookies["dp_csrf"]) { "no dp_csrf cookie in the browser context" }
        return RestAuth("dp_session=$session; dp_csrf=$csrf", csrf, "default")
    }

    /** A session's REST credentials: the cookie pair, the CSRF double-submit value, the workspace. */
    private class RestAuth(
        val cookie: String,
        val csrf: String,
        val workspace: String,
    )

    private fun screenshot(name: String) {
        val dir = Paths.get("build", "reports", "browser-screenshots").also { it.toFile().mkdirs() }
        page.screenshot(Page.ScreenshotOptions().setPath(dir.resolve("$name.png")))
    }

    private companion object {
        /** The signed-in user's email — `seedLocalUser`'s return carries it, captured per test. */
        var seededEmail: String = ""

        /**
         * A JSON string literal of [value] (RFC 8259 section 7: the quote, the backslash and every control character
         * escaped). The module has no JSON library on its compile classpath, so the stub's bodies are built by hand.
         */
        private fun quoted(value: String): String {
            val out = StringBuilder("\"")
            for (c in value) {
                when {
                    c == '"' || c == '\\' -> out.append('\\').append(c)
                    c < ' ' -> out.append("\\u%04x".format(c.code))
                    else -> out.append(c)
                }
            }
            return out.append('"').toString()
        }

        /** #791 — the datasource names the cases registered with the stub (its inventory lists them). */
        private val stubDatasources: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** #791 — what the stub's push context answers, how many POSTs it took, and the last request body. */
        @Volatile private var pushStatus: Int = 200

        @Volatile private var pushReply: String = ""

        @Volatile private var lastPush: String = ""
        private val pushes = AtomicInteger()

        /**
         * The stub higher environment: the inventory holds NOTHING, so every released object here is a
         * promotable candidate ("absent" on target) — the visible-candidate state the screens photograph.
         * The dashboard lens's target arm reads the EMPTY dashboard list (the target holds none), so an
         * admitted dashboard is always "newer". Answered per request; the walk reads the page, never promotes.
         */
        private val stub: HttpServer =
            HttpServer
                .create(InetSocketAddress("127.0.0.1", 0), 0)
                .also { server ->
                    server.createContext("/api/v1/promotion/inventory") { exchange ->
                        val datasources = stubDatasources.sorted().joinToString(",", "[", "]") { quoted(it) }
                        val body =
                            """{"schema_version":1,"correlation_id":"stub","data":{"deployment":"uat",""" +
                                """"authoring_enabled":false,"workspace":"default",""" +
                                """"pipelines":[],"templates":[],"datasources":$datasources,"parameter_sets":[],""" +
                                """"visualizations":[],"dashboards":[]}}"""
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                    // #791 — the push: the status and body the case set, every POST counted, the last body kept.
                    server.createContext("/api/v1/promotion/push") { exchange ->
                        lastPush = exchange.requestBody.use { String(it.readAllBytes(), Charsets.UTF_8) }
                        pushes.incrementAndGet()
                        val bytes = pushReply.toByteArray(Charsets.UTF_8)
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(pushStatus, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                    server.start()
                }

        @DynamicPropertySource
        @JvmStatic
        fun stubTarget(registry: DynamicPropertyRegistry) {
            registry.add("datapipelines.deployment.promotion.target.base-url") { "http://127.0.0.1:${stub.address.port}" }
            registry.add("datapipelines.deployment.promotion.target.server-key") { "browser-promo-stub-key" }
            // #791 — no page of this class shows an inventory another case cached.
            registry.add("datapipelines.deployment.promotion.inventory-cache-ttl-seconds") { "0" }
        }
    }

    private fun remember(user: LocalUser): LocalUser {
        seededEmail = user.email
        return user
    }
}
