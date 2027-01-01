package co.datapipelines.web.ui

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.WorkspaceMembership
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pipeline.SearchNeedle
import co.datapipelines.web.configuration.ConfigurationSessionAccess
import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

/**
 * Fills the layout's workspace switcher for every [ShellPage] screen (ui-screens.md §3):
 * the caller's memberships and the ACTIVE workspace's name.
 *
 * Selection rule (#652): `assignableTypes = [ShellPage::class]` — the shell model is
 * computed for controllers whose views render inside the shell, and for nothing else. A
 * `@RestController` never implements [ShellPage], so its handlers pay none of these
 * reads; until #652 the selector was `annotations = [Controller::class]`, which matched
 * `@RestController` through its meta-annotation.
 *
 * Also supplies the global layout chrome attributes so no controller can forget them:
 * `activeTheme` (a missing value renders a `themes/null.css` URL, which 404s and leaves
 * every design token unresolved — no borders, no surfaces), `authenticated` (the layout
 * hides the nav links and logout for anonymous requests), and `currentPath` (nav active
 * state). Controllers that still set `activeTheme` themselves simply override the
 * advice's value with the same one.
 *
 * Reads go through [WorkspaceService]'s 60s liveness cache, so one membership read is
 * shared by the advice and any controller that asks again in the same request.
 *
 * Screens without an authenticated principal (the login page) get nothing: the advice
 * silently omits the workspace attributes rather than erroring, and `layouts/default`
 * hides the switcher when `workspaceOptions` is absent.
 *
 * The top bar's MCP-key chip (179, D16) is GONE — keys v2 A15 retired the login mint, and
 * the Keys page is the one creation path — so this advice no longer reads keys at all.
 */
@ControllerAdvice(assignableTypes = [ShellPage::class])
class UiWorkspaceAdvice(
    private val workspaceService: WorkspaceService,
    private val themeResolver: ThemeResolver,
    private val configurationAccess: ConfigurationSessionAccess? = null,
) {
    /**
     * The switcher's options.
     *
     * `listOwn`, not `memberships`: a SUPER ADMIN holds no explicit membership in the
     * workspaces they administer (D-R8 makes them an implicit member of every one), and
     * D-R11 made creating a workspace their act — so a switcher built from explicit
     * memberships offers a super admin nothing, not even the workspace they just created,
     * while `/workspaces` lists them all. Deactivated workspaces are filtered out here and
     * only here: `/workspaces` shows them greyed because that screen is where they are
     * reactivated, but a workspace nobody may enter must not be offered as a destination.
     */
    @ModelAttribute("workspaceOptions")
    fun workspaceOptions(): List<WorkspaceMembership>? =
        principal()?.let { principal -> workspaceService.listOwn(principal).filter { it.workspaceActive } }

    /** Server-derived identity used to admit personalized navigation projections. */
    @ModelAttribute("pagesFailure")
    fun pagesFailure(): String = PagesTextKey.NAVIGATION_ERROR.english

    @ModelAttribute("activeWorkspaceId")
    fun activeWorkspaceId(): String? = principal()?.workspace?.id?.toString()

    @ModelAttribute("activeWorkspace")
    fun activeWorkspace(): String? = principal()?.workspace?.name

    /**
     * #513 — the shared search bound, rendered once into the layout's `<html>` data
     * attributes so every sidebar search box takes its `maxLength` from the server's
     * one constant, [SearchNeedle.MAX_LENGTH], and no script retypes a second literal.
     * Shell chrome like [activeWorkspace]: the five boxes live on different screens, and
     * a per-controller stamp is a rule each screen would have to remember.
     */
    @ModelAttribute("searchMaxLength")
    fun searchMaxLength(): Int = SearchNeedle.MAX_LENGTH

    /**
     * 114 §C.4 — the role badge beside the switcher's workspace name.
     *
     * Shell chrome, so it lives here with `activeWorkspace` and not in a controller: the badge
     * is on EVERY page, and a per-controller stamp would be a rule sixteen screens have to
     * remember (and the seventeenth would not). The verb booleans stay per-controller —
     * [RoleModel.stamp] — because the direct-invocation controller tests must see them.
     */
    @ModelAttribute("roleLabel")
    fun roleLabel(): String = RoleModel.roles(principal()).roleLabel

    /**
     * 143 (T315) — the rail's Admin entry, on EVERY page for the same reason as the badge:
     * the rail is painted at each full paint (login, a workspace switch) and persists across
     * boosted swaps, so it must be right wherever the first paint happens — including on
     * screens whose controllers never call [RoleModel.stamp]. Two booleans, at most one true
     * ([RoleModel.shell]): the layout renders the instance-users link or the current
     * workspace's members link, or no Admin item at all.
     */
    @ModelAttribute("navAdminUsers")
    fun navAdminUsers(): Boolean = RoleModel.shell(principal()).adminUsers

    @ModelAttribute("navAdminMembers")
    fun navAdminMembers(): Boolean = RoleModel.shell(principal()).adminMembers

    /** #1293: single Admin -> Auth entry visible to System super admin or verified Business auth admin. */
    @ModelAttribute("navAdminAuth")
    fun navAdminAuth(): Boolean =
        RoleModel.shell(principal()).adminAuth || (currentBusinessPrincipal()?.grantedPermissions?.isNotEmpty() == true)

    @ModelAttribute("navConfiguration")
    fun navConfiguration(): Boolean =
        principal()?.let {
            it.isSuperAdmin && currentBusinessPrincipal() == null && configurationAccess != null &&
                configurationAccess.refusalNow(it) == null
        } == true

    /** 2026-09-20 — the three rail items that follow a §7.6 row ([RoleModel.Shell]). */
    @ModelAttribute("navExecutions")
    fun navExecutions(): Boolean = RoleModel.shell(principal()).executions

    @ModelAttribute("navPromotion")
    fun navPromotion(): Boolean = RoleModel.shell(principal()).promotion

    @ModelAttribute("navWorkspaces")
    fun navWorkspaces(): Boolean = RoleModel.shell(principal()).workspaces

    /** 179 (D17) — the avatar menu's "API keys" link. The `/api-keys` page's route is
     * `MCP_KEY_OWN` (every member with a workspace); the flag mirrors `RoleModel.shell().apiKeys`. */
    @ModelAttribute("navApiKeys")
    fun navApiKeys(): Boolean = RoleModel.shell(principal()).apiKeys

    @ModelAttribute("activeTheme")
    fun activeTheme(request: HttpServletRequest): String = themeResolver.resolve(request)

    @ModelAttribute("authenticated")
    fun authenticated(): Boolean = principal() != null || currentBusinessPrincipal() != null

    @ModelAttribute("currentPath")
    fun currentPath(request: HttpServletRequest): String = request.requestURI

    /**
     * The `DP-Workspace` entry spliced into the layout's `hx-headers` JSON (ui-screens.md
     * §3): present exactly when an active workspace resolved, so every htmx partial call
     * rides the switched workspace even before the re-stamped session claim takes over on
     * the next full-page load.
     *
     * The fragment carries RAW quotes: `th:attr` HTML-escapes the whole attribute exactly
     * once, and the browser decodes it back to valid JSON. Baking `&quot;` entities in
     * here double-escapes (htmx then sends no headers and every mutation 403s) —
     * `LayoutHxHeadersTest` pins the rendered attribute.
     */
    @ModelAttribute("workspaceHeaderFragment")
    fun workspaceHeaderFragment(): String =
        principal()
            ?.workspace
            ?.name
            ?.let { name -> ",\"DP-Workspace\":\"${name.replace("\"", "")}\"" }
            ?: ""

    private fun principal(): AuthenticatedPrincipal? =
        SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal

    private fun currentBusinessPrincipal(): BusinessBrowserPrincipal? {
        val req = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request ?: return null
        return req.getAttribute(BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR) as? BusinessBrowserPrincipal
    }
}
