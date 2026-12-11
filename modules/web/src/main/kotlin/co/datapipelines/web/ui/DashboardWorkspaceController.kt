package co.datapipelines.web.ui

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardEndUserText
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardService
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.dashboards.runtime.DashboardRuntime
import co.datapipelines.web.dashboards.runtime.EndUserHeader
import jakarta.servlet.http.HttpServletRequest
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import java.util.UUID

/**
 * The canonical dashboard workspace READ page (#400, the parent ruling #396): `GET
 * /dashboards/{id}?version=N&tab=…`. One URL names one dashboard, one viewed version and one
 * tab — the tabbed, version-explicit workspace that replaces the L3b list-plus-viewer pair.
 * The old `/dashboards/{id}/preview` route is a compatibility redirect into it
 * ([DashboardUiController.preview], SEE_OTHER), so the deep links #369 shipped keep working.
 *
 * The floor is [Permission.DASHBOARD_READ] — the page is a read surface for every admitted
 * reader, the promoter through its lens; Execute (the board's runtime and the refreshes pane)
 * and the lifecycle verbs stay their own permission-gated calls, role-hidden in the markup
 * (RoleVisibilityRenderTest; the brief's roles table). The browser never authors a dashboard:
 * there is no create or update control here — agents author over MCP, and a person releases
 * from the Versions tab (#396's sentence).
 *
 * ## The version model
 * [DashboardWorkspaceModel.resolve] decides what the page shows. The default is the current
 * RELEASED version, else the admitted draft labelled (#537); `?version=N` is #369's named-version
 * rule (a DRAFT only to the everything-lens, DISCARDED to nobody, else the family's 404 naming
 * the version). No served release, no named version and no admitted draft is NOT an error —
 * it is the choose-a-version state (#409): the `h1` keeps the name and the admitted history
 * is offered with the "no release yet" sentence. The runtime configuration is read ONCE
 * here for the selected version — a board that can run gets the chart engine's script list
 * ([JsRenderedAssetConfig.scripts]) — and
 * a board that cannot run is the refusal state IN PLACE, the name still in the `h1`.
 *
 * ## Version links
 * A link that names a version is a prepared main-content navigation (`hx-boost="true"`): the
 * shell stays, the main content is replaced, and the page's catalog loads each chart script
 * once per document (`page-assets.mjs`). The tabs
 * themselves are in-page state ([co.datapipelines.web.ui.DashboardWorkspaceModel] resolves the
 * server-side default; `static/js/dashboards/workspace.js` owns the switches) — a tab change
 * swaps no version and cancels no poll.
 */
@Controller
class DashboardWorkspaceController(
    private val workspace: DashboardWorkspaceModel,
    private val runtime: DashboardRuntime,
    private val themeResolver: ThemeResolver,
    /** 178 — the promoter lens: the page resolves and renders the caller's view. */
    private val lens: PromoterLens,
    /** #473 — the dock's History pane is the refreshes partial, server-rendered at load. */
    private val browse: DashboardBrowseModel,
) : ShellPage {
    @GetMapping("/dashboards/{id}")
    @RequiredScope(Permission.DASHBOARD_READ)
    fun workspace(
        @PathVariable id: UUID,
        @RequestParam(required = false) version: String?,
        @RequestParam(required = false) tab: String?,
        model: Model,
        request: HttpServletRequest,
    ): String {
        val principal = currentPrincipal()
        val workspaceId = principal.requireWorkspace().id
        val view = lens.viewFor(principal)
        val requested = DashboardWorkspaceModel.parseRequestedVersion(version)
        val resolved = workspace.resolve(workspaceId, view, id, requested)

        model.addAttribute("activeTheme", themeResolver.resolve(request))
        RoleModel.stamp(model)
        model.addAttribute("dashboardId", id.toString())
        // ALWAYS: the choose-a-version state (#409) and the refusal state keep the name in the
        // h1 — a dashboard the tree just linked to never renders an empty heading again.
        model.addAttribute("dashboardName", resolved.name)
        // #350 — the sidebar tree's current-leaf hook reads the FULL path, so the rail's
        // Dashboards tree can mark this leaf and reveal its folders (editor.html:11's shape).
        model.addAttribute("navCurrentPath", resolved.name)

        // Affordances by PERMISSION check, not a RoleModel flag — RoleModel has no dashboard
        // axis (the brief: derive, never add one). `holds` is the same predicate the routes'
        // @RequiredScope rows judge, so the markup cannot render a verb the route refuses.
        val canBindKeys = principal.holds(Permission.DASHBOARD_KEY_BIND)
        stampAffordances(model, principal)

        // The tab set is closed server-side; requesting Keys without the binding permission
        // resolves to Board BEFORE any keys read is attempted (the page never fetches what
        // the role cannot read — PipelineWorkspaceTab's rule).
        val activeTab = DashboardWorkspaceTab.fromWire(tab, canBindKeys)
        model.addAttribute("activeTab", activeTab.wire)

        // The version state the chip, the selector and the choose-a-version state read.
        val selectedVersion = resolved.selectedVersion
        model.addAttribute("hasSelected", resolved.hasSelected)
        model.addAttribute("viewedVersion", selectedVersion)
        model.addAttribute("viewedLabel", resolved.viewedLabel ?: NO_VERSION_SELECTED)
        model.addAttribute("viewedIsDraft", resolved.selectedIsDraft)
        model.addAttribute("viewedIsCurrent", resolved.selectedIsCurrent)
        model.addAttribute("servedVersion", resolved.served?.version)
        model.addAttribute("hasDraft", resolved.draftVersion != null)
        model.addAttribute("draftVersion", resolved.draftVersion)
        model.addAttribute("boardVersion", selectedVersion)
        model.addAttribute(
            "versions",
            resolved.versions.map {
                VersionRow(
                    version = it.version,
                    status = it.status.name,
                    isServed = it.version == resolved.served?.version,
                    isSelected = it.version == resolved.selectedVersion,
                )
            },
        )

        // A version selected: the runtime configuration read — the release/dependency oracle.
        // A board that cannot run is the refusal state IN PLACE (never a blank pane, never an
        // error page): the name stays in the h1, the code and sentence fill the board pane's
        // refusal region, and no chart script loads (the template renders the script block
        // only with the engine's script list).
        if (selectedVersion != null) {
            try {
                val readsEndUser = runtime.boardRequiresEndUser(principal, id, selectedVersion)
                if (readsEndUser && !EndUserHeader.mayViewAs(principal)) {
                    model.addAttribute("refusalCode", DashboardErrorCodes.END_USER_MISSING)
                    model.addAttribute("refusalMessage", DashboardEndUserText.MISSING)
                } else {
                    model.addAttribute("canViewAs", readsEndUser)
                    model.addAttribute("chartEngineScripts", JsRenderedAssetConfig.scripts)
                }
            } catch (e: DatapipelinesException) {
                model.addAttribute("refusalCode", e.code)
                model.addAttribute("refusalMessage", e.message)
            }
        }
        // #473 — the dock's History pane is the refreshes partial (board.html's th:replace),
        // rendered AT LOAD from the same read the partial route serves. Without this the pane
        // sits empty until its first 15s self-poll. Filled on the board tab only — the other
        // tabs' documents render the same hidden markup but their readers are not in it.
        if (activeTab == DashboardWorkspaceTab.BOARD) {
            browse.fillRefreshes(model, principal, id)
        }
        return VIEW
    }

    /** One row of the version selector and the choose-a-version links: the facts the markup reads. */
    data class VersionRow(
        val version: Int,
        val status: String,
        val isServed: Boolean,
        val isSelected: Boolean,
    )

    /** The tab set the page's query contract admits (#400's floor of five plus #876's Dependencies, Board the default). */
    enum class DashboardWorkspaceTab(
        val wire: String,
    ) {
        BOARD("board"),
        OVERVIEW("overview"),
        REFRESHES("refreshes"),

        /** #876 G6: what the selected version depends on (record §13) — a dependencies/mount.js pane. */
        DEPENDENCIES("dependencies"),
        VERSIONS("versions"),
        KEYS("keys"),
        ;

        companion object {
            /**
             * Unknown or missing resolves to Board; requesting Keys without the key-binding
             * permission ALSO resolves to Board — before any keys read is attempted.
             */
            fun fromWire(
                raw: String?,
                canBindKeys: Boolean,
            ): DashboardWorkspaceTab =
                entries
                    .firstOrNull { it.wire == raw }
                    ?.takeIf { it != KEYS || canBindKeys }
                    ?: BOARD
        }
    }

    companion object {
        /**
         * The affordance booleans, stamped ONCE for every surface that renders the verbs —
         * the workspace PAGE and the lazy Versions partial (whose htmx fetch carries a fresh
         * model: unstamped there, the buttons silently vanish, which is how the browser
         * suite's first run caught it). The booleans are PERMISSION checks, not a RoleModel
         * flag — no dashboard axis exists there and none was added (the brief's rule).
         */
        fun stampAffordances(
            model: Model,
            principal: AuthenticatedPrincipal,
        ) {
            model.addAttribute("canRelease", principal.holds(Permission.DASHBOARD_RELEASE))
            model.addAttribute("canManageVersions", principal.holds(Permission.DASHBOARD_VERSION_MANAGE))
            model.addAttribute("canSwitch", principal.holds(Permission.DASHBOARD_SWITCH_VERSION))
            model.addAttribute("canDelete", principal.holds(Permission.DASHBOARD_DELETE))
            model.addAttribute("canBindKeys", principal.holds(Permission.DASHBOARD_KEY_BIND))
        }

        /** Compatibility anchor: the template file name the render tests consume. */
        const val VIEW = "dashboards/board"

        /** The choose-a-version state's chip word — no version, no invented metadata. */
        const val NO_VERSION_SELECTED = "no release yet"
    }
}
