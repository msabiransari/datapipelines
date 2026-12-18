package co.datapipelines.browser

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/**
 * Focused browser verification for #1293 (A01b) authentication administration navigation,
 * rendered visibility, and CSP-clean interaction in real Chromium.
 *
 * - A System super admin sees ONE `Admin -> Auth` rail link (`[data-nav-sub="admin-auth"]`),
 *   navigates to `/admin/auth`, `/admin/auth/system`, and `/admin/auth/providers`, and sees
 *   System provider administration controls with ZERO Business UI controls while Business is off.
 * - A non-super-admin workspace administrator sees NO `Admin -> Auth` rail link and is refused
 *   on direct navigation to `/admin/auth`, `/admin/auth/system`, `/admin/auth/providers`, and
 *   `/admin/auth/business`.
 */
class AdminAuthRegistryBrowserTest : BrowserSuite() {
    @Test
    fun `super admin navigates Admin to Auth and sees System provider actions with Business absent when off`() {
        val email = "auth-admin-${generatedPassword("u").take(8).lowercase()}@browser.test"
        val password = generatedPassword("pw")
        seedLocalUser(email = email, password = password, mustChange = false, isAdmin = true)
        login(email, password)
        landOnDashboard()

        val authNav = page.locator("""[data-nav-sub="admin-auth"]""")
        authNav.count() shouldBe 1
        authNav.first().isVisible shouldBe true
        authNav.first().click()
        page.waitForURL("**/admin/auth")

        // Overview page shows System Auth & Shared Providers cards, and NO Business link when off.
        page.content() shouldContain "/admin/auth/system"
        page.content() shouldContain "/admin/auth/providers"
        page.locator("""a[href="/admin/auth/business"]""").count() shouldBe 0

        // System auth administration page renders cleanly with ZERO CSP errors.
        page.navigate("$baseUrl/admin/auth/system")
        page.locator("main").isVisible shouldBe true

        // Shared providers page renders provider creation form and System controls with ZERO CSP errors.
        page.navigate("$baseUrl/admin/auth/providers")
        page.locator("#system-provider-create-form").count() shouldBe 1
        page.locator("#system-provider-create-form").isVisible shouldBe true

        // Business auth page is absent (404) when datapipelines.business.enabled=false.
        val bizResp = page.navigate("$baseUrl/admin/auth/business")
        bizResp.status() shouldBe 404
    }

    @Test
    fun `non-admin workspace administrator sees no Admin Auth nav link and is refused on direct navigation`() {
        val email = "ws-admin-${generatedPassword("u").take(8).lowercase()}@browser.test"
        val password = generatedPassword("pw")
        seedLocalUser(email = email, password = password, mustChange = false, isAdmin = false, role = "workspace_admin")
        login(email, password)
        landOnDashboard()

        page.locator("""[data-nav-sub="admin-auth"]""").count() shouldBe 0

        listOf("/admin/auth", "/admin/auth/system", "/admin/auth/providers").forEach { path ->
            val resp = page.navigate("$baseUrl$path")
            resp.status() shouldBe 403
            page.locator("#system-provider-create-form").count() shouldBe 0
        }
        val bizResp = page.navigate("$baseUrl/admin/auth/business")
        bizResp.status() shouldBe 404
    }
}
