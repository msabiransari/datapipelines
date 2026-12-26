package co.datapipelines.browser

import com.microsoft.playwright.Route
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

class PagesSelectionBrowserTest : BrowserSuite() {
    @Test
    fun `selecting a saved version replaces the sandbox and keeps the workspace tree mounted`() {
        val detail = openSavedPages()
        val leaf = "#nav-tree-pages a[href='$detail']"
        page.click(leaf)
        page.waitForURL("**$detail")
        checkSample(2)
        page.waitForSelector("$leaf[aria-current='page']")
        page.evaluate(
            """() => {
                const frame = document.querySelector('#app-main iframe');
                document.body.addEventListener('dp:pages-clear', () => {
                    window.cleared = !frame.isConnected && !document.querySelector('#app-main [aria-current]');
                }, {once:true});
            }""",
        )
        page.click("#app-main a[href='$detail?version=1']")
        page.waitForURL("**$detail?version=1")
        page.evaluate("() => window.cleared") shouldBe true
        checkSample(1)
        page.evaluate("() => window.originalTree === document.querySelector('#nav-tree-pages')") shouldBe true
    }

    private fun openSavedPages(): String {
        startTrace()
        page.setViewportSize(1440, 1000)
        val name = "saved" + UUID.randomUUID().toString().take(8)
        val user = seedLocalUser(uniqueEmail(name), generatedPassword("pw"), mustChange = false)
        login(user.email, user.oneTimePassword)
        landOnDashboard()
        createWorkspace(name)
        val id = UUID.randomUUID()
        val workspace = seed(name, user.email, id)
        val detail = "/pages-admin/$workspace/pages/$id"
        page.navigate("$baseUrl/dashboard")
        page.evaluate("() => { window.originalTree = document.querySelector('#nav-tree-pages'); }")
        page.click(".app-nav-link[data-nav-section='/pages']")
        page.waitForSelector("[data-saved-pages]")
        val leaf = "#nav-tree-pages a[href='$detail']"
        page.waitForSelector(leaf)
        return detail
    }

    @Test
    fun `a preparation refusal cannot leave the last version selected`() = refuseSelection(1)

    @Test
    fun `a boosted refusal cannot restore the previous frame after successful preparation`() = refuseSelection(2)

    private fun refuseSelection(failingRead: Int) {
        val detail = openSavedPages()
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        var reads = 0
        page.route("**$detail?version=1") { route ->
            reads++
            if (reads == failingRead) {
                route.fulfill(Route.FulfillOptions().setStatus(503).setBody("Down"))
            } else {
                route.resume()
            }
        }
        page.click("#app-main a[href='$detail?version=1']")
        page.waitForSelector("#dp-navigation-notice")
        reads shouldBe failingRead
        page.url() shouldBe "$baseUrl$detail"
        page.locator("#app-main iframe, #app-main [aria-current], #nav-tree-pages [aria-current]").count() shouldBe 0
    }

    @Test
    fun `history reads the saved version again after leaving the page`() {
        val detail = openSavedPages()
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        page.click("#app-main a[href='$detail?version=1']")
        checkSample(1)
        page.goBack()
        page.waitForURL("**$detail")
        checkSample(2)
        page.goForward()
        page.waitForURL("**$detail?version=1")
        checkSample(1)
    }

    @Test
    fun `every theme and the refusal use only their packaged sheet inside an opaque child`() {
        val detail = openSavedPages()
        val subrequests = mutableListOf<String>()
        page.onRequest { request ->
            if (request.frame() != page.mainFrame() && !request.isNavigationRequest) subrequests.add(request.url())
        }
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        for (version in listOf(2, 1, 3, 4)) {
            if (version != 2) {
                page.click("#app-main a[href='$detail?version=$version']")
                checkSample(version)
            }
            checkSheet("theme-" + theme(version))
        }
        page.route("**$detail/sample?**") { route ->
            route.resume(Route.ResumeOptions().setUrl("$baseUrl$detail/sample"))
        }
        val refusal =
            page.waitForResponse({ it.url().contains("/sample") }) {
                page.click("#app-main a[href='$detail?version=1']")
            }
        refusal.status() shouldBe 400
        page.url() shouldBe "$baseUrl$detail?version=1"
        page.locator("#app-main [aria-current='page']").count() shouldBe 1
        checkSheet("status")
        subrequests shouldBe emptyList<String>()
    }

    @Test
    fun `a delayed preparation cannot supersede a newer version even if cancellation arrives too late`() {
        val detail = openSavedPages()
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        page.evaluate(
            """() => {
                const original = window.fetch.bind(window);
                window.fetch = async (path, options) => {
                    const response = await original(path, options);
                    if (new URL(path, location.href).search === '?version=1') {
                        const text = await response.text();
                        await new Promise(resolve => { window.finishEarlier = resolve; });
                        return new Response(text, {headers: {'Content-Type': 'text/html'}});
                    }
                    return response;
                };
            }""",
        )
        page.click("#app-main a[href='$detail?version=1']")
        page.waitForFunction("() => typeof window.finishEarlier === 'function'")
        page.locator("#app-main iframe, #nav-tree-pages [aria-current]").count() shouldBe 0
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        page.evaluate("() => { window.finishEarlier(); return new Promise(resolve => requestAnimationFrame(() => resolve(true))); }")
        page.url() shouldBe "$baseUrl$detail"
        checkSample(2)
    }

    @Test
    fun `expiring a session before the next choice leaves the shell and destroys the old sandbox`() {
        val detail = openSavedPages()
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        page.context().clearCookies()
        page.click("#app-main a[href='$detail?version=1']")
        page.waitForURL("**/login**")
        page.locator("#login-email").isVisible shouldBe true
        page.locator("iframe[data-saved-sample], #app-main iframe").count() shouldBe 0
    }

    private fun theme(version: Int): String =
        when (version) {
            1 -> "light-ocean"
            2 -> "dark-ocean"
            3 -> "light-neutral"
            else -> "dark-neutral"
        }

    private fun checkSheet(name: String) {
        val path = "/co/datapipelines/styles/pages/v1/$name.css"
        val packaged = requireNotNull(javaClass.getResourceAsStream(path)).use { it.readBytes() }
        val child = page.frameLocator("#app-main iframe")
        val inline = child.locator("style").textContent()
        val hash = MessageDigest.getInstance("SHA-256")
        hash.digest(inline.toByteArray()).toList() shouldBe hash.digest(packaged).toList()
        val accent = inline.substringAfter("--dp-accent:").substringBefore(';')
        child.locator("html").evaluate("el => getComputedStyle(el).getPropertyValue('--dp-accent').trim()") shouldBe accent
        child.locator("html[lang='en-US'][dir='ltr']").count() shouldBe 1
        page.locator("#app-main iframe").getAttribute("sandbox") shouldBe ""
    }

    private fun checkSample(version: Int) {
        val frame = "#app-main iframe"
        page.waitForSelector("$frame[src*='/sample?version=$version&hash=']")
        page.locator(frame).getAttribute("sandbox") shouldBe ""
        page.locator(frame).getAttribute("title") shouldBe "Guide · Sample data · $version"
        page.frameLocator(frame).getByText("Welcome $version").waitFor()
        page.locator("#app-main [aria-current='page']").count() shouldBe 1
    }

    private fun seed(
        workspace: String,
        email: String,
        id: UUID,
    ): UUID =
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
            db.autoCommit = false
            val owner = lookup(db, "SELECT id FROM users WHERE email = ?", email)
            val scope = lookup(db, "SELECT id FROM workspaces WHERE name = ?", workspace)
            db.prepareStatement("INSERT INTO pages (id,workspace_id,name,next_version) VALUES (?,?,'Guide',5)").use {
                it.setObject(1, id)
                it.setObject(2, scope)
                it.executeUpdate() shouldBe 1
            }
            for (version in 1..4) insertVersion(db, scope, id, owner, version)
            db.prepareStatement("UPDATE pages SET current_version = 2 WHERE id = ?").use {
                it.setObject(1, id)
                it.executeUpdate() shouldBe 1
            }
            db.commit()
            scope
        }

    private fun lookup(
        db: Connection,
        query: String,
        key: String,
    ): UUID =
        db.prepareStatement(query).use {
            it.setString(1, key)
            it.executeQuery().use { rows ->
                check(rows.next())
                rows.getObject(1, UUID::class.java)
            }
        }

    private fun insertVersion(
        db: Connection,
        workspace: UUID,
        id: UUID,
        actor: UUID,
        version: Int,
    ) {
        val (preset, accent) = theme(version).split('-')
        val body =
            """
            {"access_policy":"public-directory","bindings":{},"layout":"single-column@1",
            "metadata":{"description":"Who we are","index":true},"name":"Guide","parameters":{},"route":"/guide",
            "site":"community","slots":{"main":[{"component":"heading@1","id":"intro","props":{"text":"Welcome $version"}}]},
            "theme":{"accent":"$accent","preset":"$preset"},"title":"Guide"}
            """.trimIndent().replace("\n", "")
        val digest = MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).joinToString("") { "%02x".format(it) }
        val sql = """
            INSERT INTO page_versions (workspace_id, object_id, version, status, schema_format, body_json,
                body_hash, pins_json, requirements_json, created_by, released_at, released_by)
            VALUES (?, ?, ?, 'RELEASED', 1, ?::jsonb, ?, '[]', '[]', ?, now(), ?)
        """
        db.prepareStatement(sql).use {
            it.setObject(1, workspace)
            it.setObject(2, id)
            it.setInt(3, version)
            it.setString(4, body)
            it.setString(5, digest)
            it.setObject(6, actor)
            it.setObject(7, actor)
            it.executeUpdate() shouldBe 1
        }
    }
}
