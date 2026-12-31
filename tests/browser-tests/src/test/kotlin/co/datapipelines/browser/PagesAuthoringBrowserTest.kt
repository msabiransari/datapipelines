package co.datapipelines.browser

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import java.lang.reflect.Proxy
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real Chromium browser journeys for DP Pages P8 authoring, `pages.demo.readers` notice,
 * saved-version sample isolation with zero live calls, tree removal on non-page screens,
 * role visibility, and `PagesTextProvider` visible copy (#1354 A1, A3).
 */
class PagesAuthoringBrowserTest : BrowserSuite() {
    @Autowired
    private lateinit var server: ApplicationContext

    @Test
    fun `author creates page with synthetic demo notice, inspects saved sample with zero live calls, and navigates cleanly`() {
        startTrace()
        page.setViewportSize(1440, 1000)
        val wsName = "author" + UUID.randomUUID().toString().take(8)
        val user = seedLocalUser(uniqueEmail(wsName), generatedPassword("pw"), mustChange = false)
        login(user.email, user.oneTimePassword)
        landOnDashboard()
        createWorkspace(wsName)
        val workspaceId = lookupWorkspaceId(wsName)

        // 1. Open new page form -> verify pages.demo.readers notice & aria-describedby on initial render
        page.navigate("$baseUrl/pages-admin/$workspaceId/pages/new")
        val notice = page.locator("#pages-demo-readers-notice")
        notice.waitFor()
        notice.textContent() shouldContain DEMO_READERS_NOTICE
        page.locator("#design-demo").getAttribute("aria-describedby") shouldBe "pages-demo-readers-notice"

        // 2. Submit invalid design -> verify validation redisplay preserves pages.demo.readers notice & error
        page.fill("#design-body", """{"name":"Broken"}""")
        page.click("[data-pages-design-form] button[type='submit']:not([formaction])")
        page.waitForSelector("#pages-demo-readers-notice")
        page.locator("#pages-demo-readers-notice").textContent() shouldContain DEMO_READERS_NOTICE
        page.locator("#design-demo").getAttribute("aria-describedby") shouldBe "pages-demo-readers-notice"

        // 3. Submit valid page design with synthetic demo input -> 303 redirect to detail readback
        val validJson =
            """{"name":"BrowserDirectory","site":"community","route":"/browser-dir","title":"Directory",""" +
                """"metadata":{"description":"Synthetic browser directory","index":true},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Synthetic Staff Directory"}}]},""" +
                """"parameters":{},"bindings":{}}"""
        page.fill("#design-body", validJson)
        page.fill("#design-demo", """{"inputs":{},"rows":{}}""")
        verifySavedSampleZeroLiveCalls(workspaceId)
    }

    private fun verifySavedSampleZeroLiveCalls(workspaceId: UUID) {
        val compiler = server.getBean("designCompilation")
        val slot = compiler.javaClass.getDeclaredField("reader").apply { isAccessible = true }
        val original = slot.get(compiler)
        val liveReads = AtomicInteger(0)
        val observed =
            Proxy.newProxyInstance(slot.type.classLoader, arrayOf(slot.type)) { _, method, args ->
                if (method.name == "read") liveReads.incrementAndGet()
                method.invoke(original, *args.orEmpty())
            }
        slot.set(compiler, observed)
        try {
            page.click("[data-pages-design-form] button[type='submit']:not([formaction])")
            page.waitForURL("**/pages-admin/$workspaceId/pages/**")
            val frame = "#app-main iframe"
            page.waitForSelector(frame)
            page.frameLocator(frame).getByText("Synthetic Staff Directory").waitFor()
            liveReads.get() shouldBe 0

            page.reload()
            page.waitForSelector(frame)
            page.frameLocator(frame).getByText("Synthetic Staff Directory").waitFor()
            liveReads.get() shouldBe 0

            page.navigate("$baseUrl/pages-admin/$workspaceId/pages/catalog")
            page.locator("body").textContent() shouldContain "single-column@1"

            page.navigate("$baseUrl/pages-admin/$workspaceId/shapes")
            page.locator("#nav-tree-pages").isVisible shouldBe false
            page.locator("#nav-tree-pages a").count() shouldBe 0

            page.navigate("$baseUrl/pages-admin/$workspaceId/sites")
            page.locator("#nav-tree-pages").isVisible shouldBe false
            page.locator("#nav-tree-pages a").count() shouldBe 0
        } finally {
            slot.set(compiler, original)
        }
    }

    @Test
    fun `viewer role sees saved pages without edit or site controls and is refused authoring form routes`() {
        startTrace()
        page.setViewportSize(1440, 1000)
        val wsName = "viewer" + UUID.randomUUID().toString().take(8)
        val owner = seedLocalUser(uniqueEmail("own$wsName"), generatedPassword("pw"), mustChange = false)
        login(owner.email, owner.oneTimePassword)
        landOnDashboard()
        createWorkspace(wsName)
        val workspaceId = lookupWorkspaceId(wsName)

        val viewer = seedLocalUser(uniqueEmail("vw$wsName"), generatedPassword("pw"), mustChange = false, isAdmin = false, role = "viewer")
        addWorkspaceMember(workspaceId, viewer.email, "viewer")

        page.context().clearCookies()
        login(viewer.email, viewer.oneTimePassword)
        page.navigate("$baseUrl/pages-admin/$workspaceId/pages")
        page.waitForSelector("[data-saved-pages]")
        val html = page.content()
        html shouldNotContain "/pages/new"
        html shouldNotContain "/pages-admin/$workspaceId/sites"

        val resp = page.navigate("$baseUrl/pages-admin/$workspaceId/pages/new")
        resp.status() shouldBe 403
    }

    private fun lookupWorkspaceId(name: String): UUID =
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
            db.prepareStatement("SELECT id FROM workspaces WHERE name = ?").use { ps ->
                ps.setString(1, name)
                ps.executeQuery().use { rs ->
                    rs.next() shouldBe true
                    rs.getObject(1, UUID::class.java)
                }
            }
        }

    private fun addWorkspaceMember(
        workspaceId: UUID,
        email: String,
        role: String,
    ) {
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
            val userId =
                db.prepareStatement("SELECT id FROM users WHERE email = ?").use { ps ->
                    ps.setString(1, email)
                    ps.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getObject(1, UUID::class.java)
                    }
                }
            db.prepareStatement("DELETE FROM workspace_members WHERE user_id = ?").use { ps ->
                ps.setObject(1, userId)
                ps.executeUpdate()
            }
            db
                .prepareStatement(
                    "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, ?) " +
                        "ON CONFLICT (workspace_id, user_id) DO UPDATE SET role = EXCLUDED.role",
                ).use { ps ->
                    ps.setObject(1, workspaceId)
                    ps.setObject(2, userId)
                    ps.setString(3, role)
                    ps.executeUpdate()
                }
        }
    }

    private companion object {
        const val DEMO_READERS_NOTICE =
            "Use synthetic values. Anyone entitled to this design, including a promotion receiver, can read the saved samples."
    }
}
