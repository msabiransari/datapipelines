package co.datapipelines.web.ui

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.pipeline.SearchNeedle
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication
import java.util.UUID

/**
 * Pins the layout-chrome attributes [UiWorkspaceAdvice] adds globally (027 UI pass):
 * `activeTheme` must resolve on EVERY screen — a controller forgetting it renders a
 * `themes/null.css` URL that 404s and leaves every design token unresolved (no borders,
 * no surfaces) — `authenticated` gates the nav links, and `currentPath` drives the
 * active-link state.
 */
class UiLayoutChromeAdviceTest {
    private val themeResolver = mockk<ThemeResolver>()
    private val workspaceService = mockk<WorkspaceService>()

    private val advice = UiWorkspaceAdvice(workspaceService, themeResolver)

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    private fun authenticate() {
        val principal =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "a@b.c",
                "A",
                AuthMethod.OIDC,
                workspace = null,
            )
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun membership(
        name: String,
        active: Boolean = true,
    ) = co.datapipelines.auth.WorkspaceMembership(
        workspaceId = UUID.randomUUID(),
        workspaceName = name,
        role = co.datapipelines.auth.WorkspaceRole.VIEWER,
        joinedAt = java.time.Instant.EPOCH,
        workspaceActive = active,
    )

    /** 143 — the rail's Admin entry rides the advice, so a controller that never stamps roles still gets it right. */
    @Test
    fun `the advice stamps the Admin entry from the principal's instance authority and active membership`() {
        advice.navConfiguration() shouldBe false
        advice.navAdminUsers() shouldBe false
        advice.navAdminMembers() shouldBe false

        authenticateAs(co.datapipelines.auth.WorkspaceRole.VIEWER)
        advice.navConfiguration() shouldBe false
        advice.navAdminUsers() shouldBe false
        advice.navAdminMembers() shouldBe false

        authenticateAs(co.datapipelines.auth.WorkspaceRole.WORKSPACE_ADMIN)
        advice.navConfiguration() shouldBe false
        advice.navAdminUsers() shouldBe false
        advice.navAdminMembers() shouldBe true

        // A super admin with NO active workspace keeps the instance entry.
        authenticateAs(role = null, superAdmin = true)
        advice.navAdminUsers() shouldBe true
        advice.navAdminMembers() shouldBe false
    }

    /** 2026-09-20 — the three row-following rail items ride the advice for the same reason. */
    @Test
    fun `the advice stamps the Executions, Promotion and Workspaces items from the principal's row`() {
        authenticateAs(co.datapipelines.auth.WorkspaceRole.PROMOTER)
        advice.navExecutions() shouldBe false
        advice.navPromotion() shouldBe true
        advice.navWorkspaces() shouldBe false

        authenticateAs(co.datapipelines.auth.WorkspaceRole.VIEWER)
        advice.navExecutions() shouldBe true
        advice.navPromotion() shouldBe false
        advice.navWorkspaces() shouldBe false

        authenticateAs(co.datapipelines.auth.WorkspaceRole.WORKSPACE_ADMIN)
        advice.navWorkspaces() shouldBe true
    }

    private fun authenticateAs(
        role: co.datapipelines.auth.WorkspaceRole?,
        superAdmin: Boolean = false,
    ) {
        val principal =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "a@b.c",
                "A",
                AuthMethod.OIDC,
                workspace = role?.let { co.datapipelines.auth.WorkspaceContext(UUID.randomUUID(), "acme", it) },
                superAdmin = superAdmin,
            )
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    @Test
    fun `activeTheme resolves through the theme resolver for any request`() {
        every { themeResolver.resolve(any()) } returns "ocean"

        advice.activeTheme(MockHttpServletRequest()) shouldBe "ocean"
    }

    @Test
    fun `authenticated reflects the presence of a principal`() {
        advice.authenticated() shouldBe false

        authenticate()

        advice.authenticated() shouldBe true
    }

    @Test
    fun `the switcher offers every workspace the caller may enter, and no deactivated one`() {
        // `listOwn`, not `memberships`: a super admin holds no explicit membership in the
        // workspaces they administer (D-R8) and creates workspaces themselves (D-R11), so a
        // switcher built from explicit memberships would offer them nothing — not even the
        // workspace they just created. A DEACTIVATED workspace is filtered here: /workspaces
        // still lists it (that screen reactivates it), but it is not a destination.
        authenticate()
        every { workspaceService.listOwn(any()) } returns
            listOf(
                membership("live"),
                membership("retired", active = false),
            )

        advice.workspaceOptions()?.map { it.workspaceName } shouldBe listOf("live")
    }

    @Test
    fun `an anonymous screen gets no switcher at all`() {
        advice.workspaceOptions() shouldBe null
    }

    /** #513 — the sidebar search boxes' `maxLength` is the server's one constant, rendered once. */
    @Test
    fun `the advice exposes the shared search bound as a page attribute`() {
        advice.searchMaxLength() shouldBe SearchNeedle.MAX_LENGTH
    }

    @Test
    fun `currentPath is the request URI used for nav active state`() {
        val request = MockHttpServletRequest().apply { requestURI = "/executions" }

        advice.currentPath(request) shouldBe "/executions"
    }

    private val engine =
        SpringTemplateEngine().apply {
            setTemplateResolver(
                ClassLoaderTemplateResolver().apply {
                    prefix = "templates/"
                    suffix = ".html"
                    characterEncoding = "UTF-8"
                },
            )
        }

    /** Renders `layouts/default` (via test-stub) with the given chrome variables. */
    private fun renderLayout(
        authenticated: Boolean,
        currentPath: String,
    ): String {
        val application = JakartaServletWebApplication.buildApplication(MockServletContext())
        val exchange = application.buildExchange(MockHttpServletRequest(), MockHttpServletResponse())
        val context = WebContext(exchange)
        context.setVariable("_csrf", mapOf("token" to "csrf-token-123"))
        context.setVariable("workspaceHeaderFragment", "")
        context.setVariable("workspaceOptions", emptyList<Any>())
        context.setVariable("activeWorkspace", null)
        context.setVariable("activeTheme", "light")
        context.setVariable("authenticated", authenticated)
        context.setVariable("currentPath", currentPath)
        // 2026-09-20: the three row-following rail items (RoleModel.Shell) — a member who holds
        // every row, so the section-active assertion has an Executions anchor to find.
        context.setVariable("navExecutions", authenticated)
        context.setVariable("navPromotion", authenticated)
        context.setVariable("navWorkspaces", authenticated)
        return engine.process("test-stub", context)
    }

    @Test
    fun `anonymous requests render no rail, no nav links and no logout`() {
        val html = renderLayout(authenticated = false, currentPath = "/login")

        // 079 §A: the whole rail is gated on `authenticated`, which is also what keeps
        // `nav.app-nav` at zero occurrences for an anonymous request
        // (NavigationGoldenPathBrowserTest). The BRAND survives, in the slim anonymous
        // top bar — the login page has to say whose login it is.
        html shouldNotContain "app-nav-link"
        html shouldNotContain "app-rail\""
        // #554: the resource browser is the rail's sibling under the same `authenticated` gate.
        html shouldNotContain "id=\"app-browser\""
        html shouldNotContain "Log out"
        html shouldContain "app-brand"
        html shouldContain "app-topbar-anon"
    }

    @Test
    fun `authenticated requests render the rail with the current section active`() {
        val html = renderLayout(authenticated = true, currentPath = "/executions")

        html shouldContain "app-nav-link"
        html shouldContain "Log out"
        // The highlight is a class AND aria-current, both server-computed for the first
        // paint and both mirrored by shell.js after a boosted swap (079 §A). Asserted on
        // the WHOLE opening tag rather than on an attribute order Thymeleaf is free to
        // change: the two states must land on the SAME anchor, and only that one.
        val active = Regex("""<a[^>]*\bclass="app-nav-link active"[^>]*>""").findAll(html).map { it.value }.toList()
        active.size shouldBe 1
        active.single() shouldContain "data-nav-label=\"Executions\""
        active.single() shouldContain "aria-current=\"page\""
    }

    @Test
    fun `the top bar renders the breadcrumb the nav table derived`() {
        val html = renderLayout(authenticated = true, currentPath = "/executions")

        html shouldContain "app-crumbs"
        // crumbGroup/crumbPage are AppShellAdvice's, so this stub render leaves them null
        // and the crumb falls back to the brand word — the point pinned here is that the
        // top bar's three crumb elements exist for shell.js to write into after a swap.
        html shouldContain "app-crumb-page"
    }
}
