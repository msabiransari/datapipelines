package co.datapipelines.browser

import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.Page
import com.microsoft.playwright.PlaywrightException
import com.microsoft.playwright.options.Cookie
import com.microsoft.playwright.options.SelectOption
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.net.URI
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #1146 — after the session ends, the next click lands on the sign-in page with the expired notice
 * (ui-screens §5.1, the `401` bullet; auth.md §8.2). Each case signs in, opens a page, ends the session
 * in the browser — `dp_session` REMOVED, or its value made INVALID (the stale-cookie path,
 * `auth.session.invalid`) — and keeps `dp_csrf`, so a write is judged for authentication rather than
 * refused for CSRF first. Then it acts and asserts on the PAGE: it left for `/login`, the notice is
 * shown, and the address is exactly `/login?error=expired`.
 *
 * Every case also asserts the REQUEST it exists to exercise, recorded off the page, so no case can go
 * green through another path:
 *  - the prepared family link (cases 1, 2) sends only its preparation `GET` (no `HX-Request`) and
 *    moves through `session.js`'s helper — no htmx request for the destination is ever sent;
 *  - an ordinary boosted link, a partial `hx-get` and the theme `hx-patch` (cases 3–6) are answered
 *    `401` WITH `HX-Redirect: /login?error=expired` (the server rule, D2);
 *  - the pipeline editor's execute `fetch` and the Schedules page's `schedules/api.js` (cases 7, 8)
 *    are answered `401` with NO `HX-Redirect` (an API answer) and move through the helper;
 *  - the API console's Unpublish (case 9) is an htmx request to the API, answered `401` with no
 *    header, and moves through `session.js`'s `htmx:responseError` listener — and deleted nothing.
 */
class SessionEndedBrowserTest : BrowserSuite() {
    @Test
    fun `case 1 - a prepared family link with the session removed lands on the expired notice`() {
        preparedFamilyLink(Ending.REMOVED)
    }

    @Test
    fun `case 2 - a prepared family link with an invalid session lands on the expired notice`() {
        preparedFamilyLink(Ending.INVALID)
    }

    @Test
    fun `case 3 - an ordinary boosted link with the session removed lands on the expired notice`() {
        ordinaryBoostedLink(Ending.REMOVED)
    }

    @Test
    fun `case 4 - an ordinary boosted link with an invalid session lands on the expired notice`() {
        ordinaryBoostedLink(Ending.INVALID)
    }

    @Test
    fun `case 5 - the datasources search's partial hx-get lands on the expired notice`() {
        val traffic = signedIn("se5")
        page.navigate("$baseUrl/datasources")
        page.locator("#ds-filter-q").waitFor()
        endSession(Ending.REMOVED)
        page.locator("#ds-filter-q").fill("session-ended")
        assertLandedOnExpiredNotice(traffic)
        traffic.answer("GET", "/partials/datasources", htmx = true).assertRedirectHeader()
    }

    @Test
    fun `case 6 - the theme toggle's hx-patch is a 401, not a 403, and lands on the expired notice`() {
        val traffic = signedIn("se6")
        page.locator("#mode-toggle").waitFor()
        endSession(Ending.REMOVED)
        page.locator("#mode-toggle").click()
        assertLandedOnExpiredNotice(traffic)
        traffic.answer("PATCH", "/partials/profile/theme", htmx = true).assertRedirectHeader()
    }

    /** The editor's Run: `pipeline-editor/sse.js` `connect`, the `fetch` POST to `/api/v1/pipelines/{id}/execute`. */
    @Test
    fun `case 7 - the pipeline editor's execute fetch lands on the expired notice`() {
        val traffic = signedIn("se7")
        val pipelineId = EditorRunFixtures.postPipeline(page, "test/se1146_" + suffix(), CALCULATOR_NODES)
        page.navigate("$baseUrl/pipelines/$pipelineId/editor")
        page.locator(".pe-card[data-node-id='fq']").waitFor()
        val run = page.locator("[data-verb='pipeline-execute']:not([disabled])")
        run.waitFor()
        endSession(Ending.REMOVED)
        run.click()
        assertLandedOnExpiredNotice(traffic)
        traffic.answer("POST", "/api/v1/pipelines/$pipelineId/execute", htmx = false).assertNoRedirectHeader()
    }

    /** The condition filter re-reads the list through `schedules/api.js` (`listAll` → `GET /api/v1/schedules`). */
    @Test
    fun `case 8 - the schedules page's api call lands on the expired notice`() {
        val traffic = signedIn("se8")
        page.navigate("$baseUrl/schedules")
        page.locator("#schedule-list:not([aria-busy])").waitFor()
        endSession(Ending.REMOVED)
        page.locator("#schedule-filter-condition").selectOption(SelectOption().setIndex(1))
        assertLandedOnExpiredNotice(traffic)
        traffic.answer("GET", "/api/v1/schedules", htmx = false).assertNoRedirectHeader()
    }

    @Test
    fun `case 9 - Unpublish on a legacy row is refused, deletes nothing, and lands on the expired notice`() {
        val traffic = signedIn("se9")
        createWorkspace("se9-" + suffix())
        val pipelineId = EditorRunFixtures.postPipeline(page, "test/se1146_" + suffix(), CALCULATOR_NODES)
        val workspaceId = UUID.fromString(page.locator("html").getAttribute("data-dp-workspace-id"))
        val rowId = plantLegacyRow(workspaceId, UUID.fromString(pipelineId), traffic.email)
        try {
            page.navigate("$baseUrl/api-console")
            val unpublish = page.locator("button:has-text('Unpublish')")
            unpublish.waitFor()
            endSession(Ending.REMOVED)
            page.onceDialog { it.accept() }
            unpublish.click()
            assertLandedOnExpiredNotice(traffic)
            traffic.answer("DELETE", "/api/v1/endpoints", htmx = true).assertNoRedirectHeader()
            withClue("the refused Unpublish deleted nothing") { legacyRowCount(rowId) shouldBe 1L }
        } finally {
            deleteLegacyRow(rowId)
        }
    }

    private fun preparedFamilyLink(ending: Ending) {
        val traffic = signedIn("se" + ending.name.lowercase())
        endSession(ending)
        page.click(".app-nav-link[data-nav-section='/pipelines']")
        assertLandedOnExpiredNotice(traffic)
        val asked = traffic.requests.filter { it.path == "/overview/pipelines" }
        withClue("requests for /overview/pipelines: $asked") {
            asked.any { !it.htmx } shouldBe true
            asked.none { it.htmx } shouldBe true
        }
    }

    private fun ordinaryBoostedLink(ending: Ending) {
        val traffic = signedIn("seb" + ending.name.lowercase())
        endSession(ending)
        page.click(".app-nav-link[data-nav-section='/datasources']")
        assertLandedOnExpiredNotice(traffic)
        traffic.answer("GET", "/overview/datasources", htmx = true).assertRedirectHeader()
    }

    /** One request the page sent, with the answer it got (null while unanswered). */
    private data class Seen(
        val method: String,
        val path: String,
        val htmx: Boolean,
        var status: Int? = null,
        var hxRedirect: String? = null,
    ) {
        fun assertRedirectHeader() =
            withClue("$method $path") {
                status shouldBe 401
                hxRedirect shouldBe "/login?error=expired"
            }

        fun assertNoRedirectHeader() =
            withClue("$method $path") {
                status shouldBe 401
                hxRedirect shouldBe null
            }
    }

    private class Traffic(
        val email: String,
    ) {
        val requests = CopyOnWriteArrayList<Seen>()

        fun answer(
            method: String,
            path: String,
            htmx: Boolean,
        ): Seen =
            withClue("the page's requests: $requests") {
                requests.lastOrNull { it.method == method && it.path == path && it.htmx == htmx && it.status != null }
                    ?: throw AssertionError("no answered $method $path with htmx=$htmx was seen")
            }
    }

    private fun signedIn(slug: String): Traffic {
        startTrace()
        val user = seedLocalUser(uniqueEmail("$slug-" + suffix()), generatedPassword("pw"), mustChange = false)
        login(user.email, user.oneTimePassword)
        landOnDashboard()
        awaitDashboardPanels()
        val traffic = Traffic(user.email)
        val byRequest = java.util.IdentityHashMap<com.microsoft.playwright.Request, Seen>()
        page.onRequest { request ->
            val seen = Seen(request.method(), URI(request.url()).path, request.headers().containsKey("hx-request"))
            synchronized(byRequest) { byRequest[request] = seen }
            traffic.requests += seen
        }
        page.onResponse { response ->
            synchronized(byRequest) { byRequest[response.request()] }?.let { seen ->
                seen.status = response.status()
                seen.hxRedirect = response.headers()["hx-redirect"]
            }
        }
        return traffic
    }

    /**
     * #1268: the dashboard loads its stats and recent-runs panels itself (`hx-trigger="load"`, each
     * swapped out by its answer). A panel request still in flight when [endSession] runs races the
     * case: one that leaves with the planted invalid `dp_session` is answered with that cookie
     * cleared (`JwtAuthenticationFilter`), so the plant vanishes before it is read back, and any
     * late `401` can send the page to `/login` before the action under test. Both panels answer first.
     */
    private fun awaitDashboardPanels() {
        named(page, "the dashboard's self-loading panels") {
            page.waitForFunction("() => document.querySelector('[hx-trigger=\"load\"]') === null")
        }
    }

    /** Ends the session the way [ending] says, keeping `dp_csrf`. Cookie NAMES only are ever printed. */
    private fun endSession(ending: Ending) {
        val context: BrowserContext = page.context()
        val session = context.cookies(baseUrl).single { it.name == SESSION_COOKIE }
        context.clearCookies(BrowserContext.ClearCookiesOptions().setName(SESSION_COOKIE))
        if (ending == Ending.INVALID) {
            context.addCookies(
                listOf(
                    Cookie(SESSION_COOKIE, "not-a-session-token-1146")
                        .setDomain(session.domain)
                        .setPath(session.path)
                        .setHttpOnly(true)
                        .setSecure(session.secure)
                        .setSameSite(session.sameSite),
                ),
            )
        }
        val names = context.cookies(baseUrl).map { it.name }
        withClue("cookie names after ending the session ($ending): $names") {
            names.contains("dp_csrf") shouldBe true
            names.contains(SESSION_COOKIE) shouldBe (ending == Ending.INVALID)
        }
    }

    /** The page left for `/login`, shows the expired notice, and its address is exactly `/login?error=expired`. */
    private fun assertLandedOnExpiredNotice(traffic: Traffic) {
        try {
            page.waitForURL({ URI(it).path == "/login" }, Page.WaitForURLOptions().setTimeout(LANDING_TIMEOUT_MS))
        } catch (e: PlaywrightException) {
            val notice = runCatching { page.locator("#dp-navigation-notice").allInnerTexts() }.getOrDefault(emptyList())
            throw AssertionError(
                "the page stayed on ${page.url()} (notice: $notice) after the session ended; requests: ${traffic.requests}",
                e,
            )
        }
        withClue("the expired notice on ${page.url()}") {
            page.getByText(EXPIRED_NOTICE).isVisible shouldBe true
        }
        URI(page.url()).let { it.path + "?" + it.query } shouldBe "/login?error=expired"
    }

    private fun plantLegacyRow(
        workspaceId: UUID,
        pipelineId: UUID,
        email: String,
    ): UUID {
        val id = UUID.randomUUID()
        connection().use { connection ->
            connection
                .prepareStatement(
                    "INSERT INTO published_endpoints (id, workspace_id, path_pattern, pipeline_id, timeout_seconds, description," +
                        " is_enabled, retired_reason, created_by)" +
                        " SELECT ?, ?, ?, ?, 30, '', FALSE, 'pre-R-EP5 path', id FROM users WHERE email = ?",
                ).use { statement ->
                    statement.setObject(1, id)
                    statement.setObject(2, workspaceId)
                    statement.setString(3, LEGACY_PATH)
                    statement.setObject(4, pipelineId)
                    statement.setString(5, email)
                    check(statement.executeUpdate() == 1) { "the legacy row was not planted" }
                }
        }
        return id
    }

    private fun legacyRowCount(id: UUID): Long =
        connection().use { connection ->
            connection.prepareStatement("SELECT COUNT(*) FROM published_endpoints WHERE id = ?").use { statement ->
                statement.setObject(1, id)
                statement.executeQuery().use { rows ->
                    rows.next()
                    rows.getLong(1)
                }
            }
        }

    private fun deleteLegacyRow(id: UUID) =
        connection().use { connection ->
            connection.prepareStatement("DELETE FROM published_endpoints WHERE id = ?").use { statement ->
                statement.setObject(1, id)
                statement.executeUpdate()
            }
        }

    private fun connection() = DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)

    private fun suffix(): String = generatedPassword("s").takeLast(8).lowercase().filter { it.isLetterOrDigit() }

    private enum class Ending { REMOVED, INVALID }

    private companion object {
        const val SESSION_COOKIE = "dp_session"
        const val EXPIRED_NOTICE = "Your login session has expired. Please try again."
        const val LANDING_TIMEOUT_MS = 15_000.0

        /** `LegacyEndpointRowE2eTest`'s legacy path: two segments, which today's grammar refuses. */
        const val LEGACY_PATH = "/nyc/revenue-by-borough"

        /** One calculator node with literal inputs: no datasource, no credential, no parameter. */
        const val CALCULATOR_NODES =
            """[{"id":"fq","type":"CALCULATOR","kind":"fiscal_quarter","context_key":"run_fiscal_quarter",""" +
                """"inputs":{"date":"2026-08-14","fiscal_start":"09-15"}}]"""
    }
}
