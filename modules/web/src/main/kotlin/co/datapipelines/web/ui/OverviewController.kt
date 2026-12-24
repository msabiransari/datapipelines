package co.datapipelines.web.ui

import co.datapipelines.application.configuration.ConfigurationUnavailableException
import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.configuration.ActivityWindow
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import java.time.Instant

/**
 * #556 — the five family overviews (ui-screens.md §4.25; shell design §8): the page a family's
 * menu item lands on, in the shell with that family's resource browser open (the layout's path
 * rule reads `/overview/<family>` as the family, `AppNav.matches`).
 *
 * Five literal mappings rather than one path variable: each family's read permission is its own
 * [RequiredScope], and a literal leaves no value a variable would have to refuse. One template,
 * `overview/family`, renders all five from an [OverviewPage].
 *
 * One request renders the whole page: the charts are read ONCE ([FamilyInventory.chartsFor],
 * one SQL snapshot for every family)
 * and so is Recently updated, both under the caller's [PromoterLens] view — a
 * promoter's numbers and list are the admitted ones, never the workspace's. The clock is read
 * ONCE per request too (#598b): the chart read's weeks and the recent list's ages share it, and
 * the actively developed window is captured once, from [ActivityWindow]. Nothing here writes;
 * the page's one interaction, copying the starter prompt, is clipboard-only (`overview.mjs`).
 */
@Controller
class OverviewController(
    private val inventory: FamilyInventory,
    private val recent: FamilyRecent,
    private val themeResolver: ThemeResolver,
    private val lens: PromoterLens,
    private val window: ActivityWindow,
) : ShellPage {
    @GetMapping("/overview/pipelines")
    @RequiredScope(Permission.PIPELINE_READ)
    fun pipelines(
        model: Model,
        request: HttpServletRequest,
    ): String = render(OverviewFamily.PIPELINES, model, request)

    @GetMapping("/overview/templates")
    @RequiredScope(Permission.TEMPLATE_READ)
    fun templates(
        model: Model,
        request: HttpServletRequest,
    ): String = render(OverviewFamily.TEMPLATES, model, request)

    @GetMapping("/overview/dashboards")
    @RequiredScope(Permission.DASHBOARD_READ)
    fun dashboards(
        model: Model,
        request: HttpServletRequest,
    ): String = render(OverviewFamily.DASHBOARDS, model, request)

    @GetMapping("/overview/visualizations")
    @RequiredScope(Permission.VISUALIZATION_READ)
    fun visualizations(
        model: Model,
        request: HttpServletRequest,
    ): String = render(OverviewFamily.VISUALIZATIONS, model, request)

    @GetMapping("/overview/parameter-sets")
    @RequiredScope(Permission.PARAMETER_SET_READ)
    fun parameterSets(
        model: Model,
        request: HttpServletRequest,
    ): String = render(OverviewFamily.PARAMETER_SETS, model, request)

    private fun render(
        family: OverviewFamily,
        model: Model,
        request: HttpServletRequest,
    ): String {
        model.addAttribute("activeTheme", themeResolver.resolve(request))
        RoleModel.stamp(model)
        val principal = currentPrincipal()
        val workspaceId = principal.requireWorkspace().id
        val view = lens.viewFor(principal)
        val latest = recent.forFamily(family.navigation, workspaceId, view)
        // A lazy dashboard arm whose derivation failed has already made both reads Unavailable;
        // asking it again must not turn the page into a 500, and an unknown arm reads as lensed.
        val lensed = runCatching { !family.lens(view).isEverything }.getOrDefault(true)
        val now = Instant.now()
        // One chart read per request: the lifecycle strip, activity columns and release history.
        val charts = inventory.chartsFor(family.navigation, workspaceId, view, now, window.activeDays())
        val page = OverviewPage.of(family, lensed, charts, latest, now)
        model.addAttribute(MODEL, page)
        return VIEW
    }

    /**
     * A new capture of the managed activity window that the configuration admission refuses (#1365 A4): a fixed page, 503 and
     * no-store, which names no reason, value or stored text. A capture already held finishes, and nothing else on the server
     * is refused because of it.
     */
    @ExceptionHandler(ConfigurationUnavailableException::class)
    fun unavailable(): ResponseEntity<String> =
        ResponseEntity
            .status(HttpStatus.SERVICE_UNAVAILABLE)
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType(MediaType.TEXT_HTML, Charsets.UTF_8))
            .body(UNAVAILABLE_PAGE)

    companion object {
        /** The one model attribute the template reads every number from. */
        const val MODEL = "overview"
        const val VIEW = "overview/family"

        /** The page of a refused capture. Fixed text: no template, model or request value reaches it. */
        const val UNAVAILABLE_PAGE =
            "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Overview unavailable</title></head><body>" +
                "<h1>Overview unavailable</h1><p>Settings are temporarily unavailable on this server. Try again in a moment.</p>" +
                "</body></html>\n"
    }
}
