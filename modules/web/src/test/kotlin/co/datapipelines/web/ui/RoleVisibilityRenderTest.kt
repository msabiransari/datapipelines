package co.datapipelines.web.ui

import co.datapipelines.web.pipelines.PromotionService
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant

/**
 * 114 §E.2 — the role-visibility guard for the screens whose fixtures are small enough to build
 * here, plus the two INVENTORY rules that no per-screen test can state.
 *
 * The per-screen ladders live beside the fixtures they need: `PipelineExplorerRenderTest`,
 * `TemplateExplorerRenderTest`, `DatasourcesTemplateRenderTest`, `ApiConsoleRenderTest`,
 * `ShellRenderTest`. What is here is what is CROSS-CUTTING:
 *
 *  1. **Every `data-verb` control sits inside a role guard.** A new verb added without one
 *     would render for a viewer and 403 on click, which is the exact defect this round
 *     removes — and it would pass every per-screen test, because none of them knows the new
 *     verb exists. This arm is the one that catches the SEVENTH screen.
 *  2. **The inventory has not shrunk.** A guard that hides everything passes arm 1 perfectly.
 */
@Suppress("LargeClass") // the role inventory is one table (ui-screens §4.3e) and reads best as one class
class RoleVisibilityRenderTest {
    @Test
    fun `configuration commands are only rendered for a super admin`() {
        val admin = render("admin/configuration") { withRoles(isSuperAdmin = true) }
        val member = render("admin/configuration") { withRoles(isSuperAdmin = false, canAdminWorkspace = true) }
        listOf("preview", "save", "reset", "restore").forEach { action ->
            admin shouldContain "data-verb=\"configuration-$action\""
            member shouldNotContain "data-verb=\"configuration-$action\""
        }
    }

    /** One element with the attribute keeps the whole page out of htmx's history cache. On the root it is there in every state. */
    @Test
    fun `the configuration page is never kept in the browser's history store`() {
        val root = Regex("<[^>]*\\bid=\"configuration-editor\"[^>]*>")
        val admin = render("admin/configuration") { withRoles(isSuperAdmin = true) }
        root.findAll(admin).single().value shouldContain "hx-history=\"false\""
    }

    // ------------------------------------------------------------------ the editors

    /**
     * §A — a viewer's editor is READ-ONLY: it loads (reading a pipeline is a viewer's right),
     * the mutating verbs are absent, and one quiet `.app-note` line says why. No toast:
     * nothing failed. Execute STAYS — D-R3 puts execution on the viewer row, and the whole
     * point of a viewer is that they can run what they can read.
     */
    @Test
    fun `a viewer's pipeline editor is read-only, says so once, and keeps Execute`() {
        val viewer =
            render("pipelines/editor") {
                editorModel()
                withRoles(RoleModel.NONE.copy(canRead = true, canExecute = true))
            }

        viewer shouldNotContain "data-verb=\"pipeline-release\""
        viewer shouldNotContain "data-verb=\"pipeline-purge\""
        viewer shouldContain "data-role-note=\"read-only\""
        viewer shouldContain "Read-only — you are a viewer in"
        viewer shouldContain "data-verb=\"pipeline-execute\""
        viewer shouldContain "data-verb=\"execution-cancel\""
        // A quiet line, not a greyed button with a tooltip: nothing in the editor's action
        // area is rendered-but-disabled for a role reason (the layout's own empty #toast stack
        // is chrome and is not what "no toast" means here — nothing is PUSHED into it).
        viewer shouldNotContain "ds-toast-danger"
        viewer shouldNotContain "data-verb=\"pipeline-release\" disabled"
        // 151/#144: the canvas's Start marker is a run trigger exactly when the toolbar's
        // Execute renders — the SAME flag, stamped once on the root for the script to read.
        viewer shouldContain "class=\"pe-root app-canvas\" data-can-execute=\"true\""
    }

    /**
     * 151/#144 — the one render in which the right is ABSENT: no Execute, and the root says
     * so, so the Start marker is drawn as a plain shape (`role="img"`) rather than a button.
     * In a browser session every workspace member may execute (D-R3), so this is the
     * template contract for a principal without a workspace, not a reachable viewer walk.
     */
    @Test
    fun `an editor rendered without the execute right stamps data-can-execute false and draws no Execute`() {
        val noExecute =
            render("pipelines/editor") {
                editorModel()
                withRoles(RoleModel.NONE.copy(canRead = true, canExecute = false))
            }

        noExecute shouldNotContain "data-verb=\"pipeline-execute\""
        noExecute shouldContain "class=\"pe-root app-canvas\" data-can-execute=\"false\""
        // The canvas is a group, not an image: its buttons must stay in the accessible tree.
        noExecute shouldContain "id=\"cy-canvas\" role=\"group\""
    }

    /** D8 (2026-09-20): release is the AUTHOR's — an author's editor carries Release AND Purge draft. */
    @Test
    fun `an author's pipeline editor keeps Release and Purge draft, with no read-only line`() {
        val author =
            render("pipelines/editor") {
                editorModel()
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }

        author shouldContain "data-verb=\"pipeline-release\""
        author shouldContain "data-verb=\"pipeline-purge\""
        author shouldNotContain "data-role-note=\"read-only\""
    }

    /**
     * #395 — the workspace header keeps the explorer's ONE-destructive rule (102 §B.1): a
     * draft-only pipeline (the {D} shape, `canDelete`) offers the ENTITY purge — its own dialog,
     * opened into the workspace's #pe-dialog — in place of the version purge; any other draft keeps
     * Purge draft. A promoter gets neither.
     */
    @Test
    fun `#395 - a draft-only pipeline's workspace offers Purge pipeline in place of Purge draft`() {
        val entity =
            render("pipelines/editor") {
                editorModel()
                setVariable("canDelete", true)
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }
        entity shouldContain "data-verb=\"pipeline-purge-entity\""
        entity shouldContain "lifecycle/purge-entity?from=editor"
        entity shouldNotContain "data-verb=\"pipeline-purge\""

        val versioned =
            render("pipelines/editor") {
                editorModel()
                setVariable("canDelete", false)
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }
        versioned shouldContain "data-verb=\"pipeline-purge\""
        versioned shouldNotContain "data-verb=\"pipeline-purge-entity\""

        val promoter =
            render("pipelines/editor") {
                editorModel()
                setVariable("canDelete", true)
                withRoles(canExecute = false, canAuthor = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "promoter")
            }
        promoter shouldNotContain "data-verb=\"pipeline-purge-entity\""
    }

    /**
     * D5 (2026-09-20): the promoter authors nothing and releases nothing. The route itself
     * refuses a promoter the pipeline editor (`EXECUTE_PIPELINE`); this pins the template
     * contract for a principal with the promoter's booleans — read-only, no verb.
     */
    @Test
    fun `a promoter's pipeline editor is read-only - no Release, no Purge draft`() {
        val promoter =
            render("pipelines/editor") {
                editorModel()
                withRoles(canExecute = false, canAuthor = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "promoter")
            }

        promoter shouldNotContain "data-verb=\"pipeline-release\""
        promoter shouldNotContain "data-verb=\"pipeline-purge\""
        promoter shouldContain "data-role-note=\"read-only\""
    }

    // ------------------------------------------------------------------ promotion

    /**
     * §B — `canPromote` in the SOURCE workspace. `PromotionUiController` reads
     * `principal.requireWorkspace()` (the ACTIVE workspace) and `ScopeInterceptor` judges
     * `PROMOTE_VERSION` against that same context; the target is only a base URL and no
     * target-side role is consulted anywhere.
     *
     * The PLAN stays readable for everyone — hiding it would leave an author unable to see
     * what is waiting to go out — and only the button that SENDS it is withheld, with a line
     * naming who to ask. That is the one place this round adds an explanation rather than an
     * absence, because a promotion screen with no promote button and no words reads as broken.
     */
    @Test
    fun `promotion renders the plan for every reader of the page and the Promote button only for a promoter`() {
        val promoter = render("promotion/index") { promotionModel() }
        promoter shouldContain "data-verb=\"promote\""
        promoter shouldNotContain "data-role-note=\"promote\""

        val author =
            render("promotion/index") {
                promotionModel()
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }
        author shouldNotContain "data-verb=\"promote\""
        author shouldContain "data-role-note=\"promote\""
        // The plan itself is a READ and stays.
        author shouldContain "nyc/mobility/revenue_by_borough"

        // 143 (T315): a reader's plan is a TABLE — no submission form, no Send column, no
        // selection boxes — read from the rendered page's own content, not from a guard word.
        val main = author.substringAfter("<main").substringBefore("</main>")
        main shouldNotContain "<form"
        main shouldNotContain "<input"
        main shouldNotContain ">Send<"
        main shouldContain "<table"
        main shouldContain "Revenue by borough"
        // ...and the promoter's keeps all three, so the reader arm is not "hide everything".
        val promoterMain = promoter.substringAfter("<main").substringBefore("</main>")
        promoterMain shouldContain "<form"
        promoterMain shouldContain "type=\"checkbox\""
        promoterMain shouldContain ">Send<"

        // Descriptor-driven tables: a promoter ticks a template row via uniform selection tokens inside the single form;
        // an author reads the same row in the read-only table, with no box.
        promoterMain shouldContain "data-promotion-family=\"template\""
        promoterMain shouldContain "data-promotion-mode=\"send\""
        promoterMain shouldContain "name=\"selection\" value=\"template|acme/lib/zones.sql\""
        main shouldContain "data-promotion-plan=\"read-only\""
        main shouldContain "data-promotion-family=\"template\""
        main shouldContain "acme/lib/zones.sql"
        main shouldNotContain "data-promotion-mode=\"send\""
    }

    // ------------------------------------------------------------------ workspaces

    /**
     * §C.3(b) — deactivate/reactivate/delete are INSTANCE verbs (`MANAGE_INSTANCE_WORKSPACES`,
     * super admin), never a workspace admin's, and a deactivated workspace is listed ONLY to a
     * super admin: to a member it does not exist at all (§11A.3, so deactivation is not a
     * signal anybody can read).
     */
    @Test
    fun `only a super admin sees deactivate, reactivate and delete`() {
        val superAdmin = render("workspaces/index") { workspacesModel() }
        superAdmin shouldContain "data-verb=\"workspace-deactivate\""
        superAdmin shouldContain "data-verb=\"workspace-delete\""
        superAdmin shouldContain "data-verb=\"workspace-create\""

        val workspaceAdmin =
            render("workspaces/index") {
                workspacesModel()
                setVariable("canCreate", false)
                withRoles(isSuperAdmin = false, roleLabel = "workspace admin")
            }
        workspaceAdmin shouldNotContain "data-verb=\"workspace-deactivate\""
        workspaceAdmin shouldNotContain "data-verb=\"workspace-reactivate\""
        workspaceAdmin shouldNotContain "data-verb=\"workspace-delete\""
        workspaceAdmin shouldNotContain "data-verb=\"workspace-create\""
        // …and still administers the members of the workspaces they administer.
        workspaceAdmin shouldContain "data-verb=\"member-role\""
        workspaceAdmin shouldContain "data-verb=\"member-add\""
    }

    /** A deactivated row shows the badge and the Reactivate verb, and never Switch. */
    @Test
    fun `a deactivated workspace row offers Reactivate and no Switch`() {
        val html =
            render("workspaces/index") {
                workspacesModel(active = false)
            }

        html shouldContain "inactive"
        html shouldContain "data-verb=\"workspace-reactivate\""
        html shouldNotContain "data-verb=\"workspace-switch\""
        html shouldNotContain "data-verb=\"workspace-deactivate\""
    }

    /** §C.1 / D22 — ONE role dropdown per member row (current role selected), one on the add form, no checkbox anywhere. */
    @Test
    fun `the members table renders the role dropdown and the 113 pending-invitation rows`() {
        val html = render("workspaces/index") { workspacesModel() }

        html shouldContain "select name=\"role\" class=\"ds-input app-input-inline\" data-member-role"
        html shouldContain "value=\"workspace_admin\" selected"
        html shouldContain "hx-post=\"/partials/workspaces/acme/members/11111111-1111-1111-1111-111111111111/role\""
        html shouldContain "data-new-member-role"
        html shouldNotContain "checkbox"
        html shouldNotContain "data-flag"
        html shouldContain "/workspaces/acme/members/"
        // 113 merged with this round: the anchor became the ghost rows, revoke included.
        html shouldContain "data-invitation=\"pending@acme.test\""
        html shouldContain "data-verb=\"invitation-revoke\""
        html shouldContain "/workspaces/acme/invitations/revoke"
    }

    /**
     * #200 — the members row carries the member's key state, and the Revoke-key verb only
     * when a live key exists. A button over "no key" would revoke nothing and say otherwise;
     * a key id or prefix never renders here (the members row is not a key listing).
     */
    @Test
    fun `a member with a key shows the state and the Revoke-key verb - one without shows no key and no verb`() {
        val withKey = render("workspaces/index") { workspacesModel() }
        withKey shouldContain "· has a key"
        withKey shouldContain "data-verb=\"member-key-revoke\""
        withKey shouldContain "/workspaces/acme/members/11111111-1111-1111-1111-111111111111/key/revoke"

        val withoutKey =
            render("workspaces/index") {
                workspacesModel(hasKey = false)
            }
        withoutKey shouldContain "· no key"
        withoutKey shouldNotContain "data-verb=\"member-key-revoke\""
        // The state text is not a key identifier: no id-shaped token ever rides the row.
        withoutKey shouldNotContain "dpk_"
    }

    /**
     * #208 — the caller's OWN row draws none of the three member verbs (the service refuses them
     * anyway with `workspace.self_membership`); every other row keeps them.
     */
    @Test
    fun `the caller's own member row draws no Save, Revoke-key or Remove - other rows keep all three`() {
        val other = render("workspaces/index") { workspacesModel() }
        other shouldContain "data-verb=\"member-role\""
        other shouldContain "data-verb=\"member-key-revoke\""
        other shouldContain "data-verb=\"member-remove\""

        val own =
            render("workspaces/index") {
                workspacesModel(currentUserId = java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"))
            }
        own shouldNotContain "data-verb=\"member-role\""
        own shouldNotContain "data-verb=\"member-key-revoke\""
        own shouldNotContain "data-verb=\"member-remove\""
        // The row itself, its key state and the dropdown still render — only the verbs are gone.
        own shouldContain "data-member=\"alice@acme.test\""
        own shouldContain "· has a key"
    }

    /**
     * #208 (owner ruling 2026-09-22) — an instance super admin's row reads "super admin" and
     * carries no role dropdown: the instance authority outranks the membership role.
     */
    @Test
    fun `a super admin's member row reads super admin and has no role dropdown`() {
        val html = render("workspaces/index") { workspacesModel(superAdmin = true) }
        html shouldContain "data-member-role-fixed=\"super_admin\""
        html shouldContain ">super admin<"
        // No dropdown on the ROW: its role form (the partial's hx-post) is gone; the page's own
        // add-member form keeps its role select, and the badge keeps its marker attribute.
        html shouldNotContain "hx-post=\"/partials/workspaces/acme/members/11111111-1111-1111-1111-111111111111/role\""
        html shouldNotContain "data-verb=\"member-role\""
        // Removal and key revocation are still an admin's verbs over a super admin member.
        html shouldContain "data-verb=\"member-remove\""
    }

    /**
     * §C.3(a) — the no-workspace page. It is NOT an error page: nothing failed, and `error/403`
     * would tell someone their credential is wrong when their membership is simply absent.
     *
     * Reachable since the 113/114 merge: `ScopeMatrix` lets a session through `WORKSPACES_READ`
     * with no context (`RoleMatrixTest`, auth.md §11A.1). The MARKUP is pinned here.
     */
    @Test
    fun `the no-workspace page explains, points at an admin, and shows create only to a super admin`() {
        val superAdmin =
            render("workspaces/none") {
                chrome()
                setVariable("canCreate", true)
            }
        superAdmin shouldContain "not a member of any active workspace"
        superAdmin shouldContain "data-verb=\"workspace-create\""

        val member =
            render("workspaces/none") {
                chrome()
                setVariable("canCreate", false)
            }
        member shouldNotContain "data-verb=\"workspace-create\""
        member shouldContain "Ask an administrator"
        // It must not read as a REFUSAL — a 403 page names the wrong problem entirely.
        member shouldNotContain "You don&#39;t have permission"
    }

    // ------------------------------------------------------------------ degrade, never throw

    /**
     * **A fragment rendered with NO role attributes renders as a viewer's — it never throws and
     * never leaks a verb.**
     *
     * Two things make this worth pinning. Thymeleaf's SpEL raises on a null operand of `and`/`or`
     * in some shapes (a bare `${a and b}` with `a` absent did, in this round's first render run),
     * so a forgotten stamp could turn a whole partial into a 500; and a null read as "true" would
     * leak every verb to a viewer. Writing every role operand `== true` makes the answer FALSE in
     * both directions: a missing role fails closed and quiet.
     *
     * The stamp rides the one model call that fills a fragment (the workspace's
     * `fillWorkspaceTabs` for the versions surface since the detail pane left, #401) — this
     * arm is the second line, not the first.
     */
    @Test
    fun `a detail fragment with no role attributes renders as a viewer's, not as an error`() {
        listOf("partials/pipeline-versions").forEach { view ->
            val html = engine().process(view, bare().apply { pipelineDetailModel() })
            html shouldNotContain "data-verb="
        }
        // #398: the templates detail pane is gone; the Versions tab's fragment is the one
        // template surface that renders verbs from row flags — with no role attributes at
        // all, every verb flag must read false and nothing may render.
        val html = engine().process("partials/template-versions", bare().apply { templateDetailModel() })
        html shouldNotContain "data-verb="
        // 162 (#156): the discovered-schema Tables tree is read-only by construction — same
        // role floor as the datasources list itself (a viewer may read) — and carries no verb
        // on any of its three levels, with no role attribute required to make that true.
        listOf(
            DatasourceSchemaTreeBrowseModel.SCHEMAS_VIEW,
            DatasourceSchemaTreeBrowseModel.TABLES_VIEW,
            DatasourceSchemaTreeBrowseModel.COLUMNS_VIEW,
        ).forEach { view ->
            val html = engine().process(view, bare().apply { datasourceTablesModel() })
            html shouldNotContain "data-verb="
        }
    }

    // ------------------------------------------------------------------ #400: the dashboard workspace's ladder

    /**
     * The dashboard workspace's affordances are PERMISSION checks stamped by the controller
     * (no RoleModel flag exists for dashboards — the brief's derive-don't-add rule), so the
     * ladder renders them directly: a viewer and a promoter draw NO lifecycle verb at all
     * (their routes would refuse), an author draws the verbs their rows admit and no Keys
     * tab, and the Keys pane exists only for a caller with the binding permission. The
     * browser never authors (#396): no create or update control exists in any rung.
     */
    @Test
    fun `the dashboard versions tab draws no lifecycle verb for a viewer or a promoter, and the verbs for an author`() {
        val viewer =
            render("partials/dashboard-versions") {
                dashboardVersionsModel()
                setVariable("canRelease", false)
                setVariable("canManageVersions", false)
                setVariable("canSwitch", false)
                setVariable("canDelete", false)
            }
        viewer shouldNotContain "data-verb="
        viewer shouldNotContain "dp-danger-zone"

        val author =
            render("partials/dashboard-versions") {
                dashboardVersionsModel()
                setVariable("canRelease", true)
                setVariable("canManageVersions", true)
                setVariable("canSwitch", true)
                setVariable("canDelete", true)
            }
        author shouldContain "data-verb=\"dashboard-release\""
        author shouldContain "data-verb=\"dashboard-discard\""
        author shouldContain "data-verb=\"dashboard-switch\""
        author shouldContain "data-verb=\"dashboard-purge\""
        author shouldContain "data-verb=\"dashboard-purge-version\""
        author shouldContain "data-verb=\"dashboard-purge-entity\""
        // A discarded version restores; a served one is never discardable in the markup.
        author shouldContain "data-verb=\"dashboard-restore\""
    }

    /**
     * #422 — the keys page's house shape (ui-screens §3.7): created/released are RELATIVE in the
     * cell and the absolute UTC stamp rides `title`. A raw ISO instant in the markup is the defect.
     */
    @Test
    fun `the dashboard versions tab shows created and released relative with the UTC stamp on hover`() {
        val html =
            render("partials/dashboard-versions") {
                dashboardVersionsModel()
                setVariable("canRelease", false)
                setVariable("canManageVersions", false)
                setVariable("canSwitch", false)
                setVariable("canDelete", false)
            }
        html shouldNotContain Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d""")
        html shouldContain "<span title=\"2026-10-01 09:00 UTC\">3 days ago</span>"
        html shouldContain "<span title=\"2026-10-01 10:00 UTC\">3 days ago</span>"
        // The draft was never released: the em dash, and no title for a stamp that does not exist.
        html shouldContain "<span>—</span>"
    }

    @Test
    fun `the dashboard workspace renders the Keys pane only for a caller with the binding permission`() {
        val author =
            render("dashboards/board") {
                dashboardWorkspaceModel()
                setVariable("canBindKeys", false)
            }
        author shouldNotContain "data-dp-tab=\"keys\""

        val admin =
            render("dashboards/board") {
                dashboardWorkspaceModel()
                setVariable("canBindKeys", true)
            }
        admin shouldContain "data-dp-tab=\"keys\""
    }

    /** The dashboard workspace's page model — a resolved draft, the chip and the strip's facts. */
    private fun WebContext.dashboardWorkspaceModel() {
        chrome()
        setVariable("currentPath", "/dashboards/x")
        setVariable("dashboardId", "00000000-0000-0000-0000-000000000001")
        setVariable("dashboardName", "finance/dashboards/revenue")
        setVariable("navCurrentPath", "finance/dashboards/revenue")
        setVariable("hasSelected", true)
        setVariable("viewedVersion", 2)
        setVariable("viewedLabel", "v2 · draft")
        setVariable("viewedIsDraft", true)
        setVariable("viewedIsCurrent", false)
        setVariable("servedVersion", 1)
        setVariable("hasDraft", true)
        setVariable("draftVersion", 2)
        setVariable("boardVersion", 2)
        setVariable("activeTab", "board")
        setVariable("chartEngineScripts", JsRenderedAssetConfig.scripts)
        setVariable("refusalCode", null)
        setVariable("refusalMessage", null)
        setVariable(
            "versions",
            listOf(
                DashboardWorkspaceController.VersionRow(1, "RELEASED", isServed = true, isSelected = false),
                DashboardWorkspaceController.VersionRow(2, "DRAFT", isServed = false, isSelected = true),
            ),
        )
    }

    /**
     * The dashboard Versions tab's model — three rows, one of each live status. The relative text is
     * what `fillVersions` produced at `now` = 2026-10-04T09:00Z (the model's own test pins the arithmetic).
     */
    private fun WebContext.dashboardVersionsModel() {
        setVariable("dashboardId", "00000000-0000-0000-0000-000000000001")
        setVariable("servedVersion", 1)
        setVariable(
            "versions",
            listOf(
                versionDetail(1, "RELEASED", "2026-10-01T09:00:00Z", "3 days ago", "2026-10-01T10:00:00Z", "3 days ago", isServed = true),
                versionDetail(2, "DRAFT", "2026-10-02T09:00:00Z", "2 days ago", null, null, isDraft = true),
                versionDetail(
                    0,
                    "DISCARDED",
                    "2026-09-30T09:00:00Z",
                    "4 days ago",
                    "2026-09-30T10:00:00Z",
                    "4 days ago",
                    isDiscarded = true,
                ),
            ),
        )
    }

    @Suppress("LongParameterList") // a fixture row: every column of the table, named at the call site
    private fun versionDetail(
        version: Int,
        status: String,
        created: String,
        createdAgo: String,
        released: String?,
        releasedAgo: String?,
        isServed: Boolean = false,
        isDraft: Boolean = false,
        isDiscarded: Boolean = false,
    ): DashboardBrowseModel.VersionDetailView {
        val createdAt = Instant.parse(created)
        val releasedAt = released?.let { Instant.parse(it) }
        return DashboardBrowseModel.VersionDetailView(
            version = version,
            status = status,
            createdAt = createdAt,
            createdAgo = createdAgo,
            createdAbsolute = RelativeTime.absolute(createdAt),
            releasedAt = releasedAt,
            releasedAgo = releasedAgo,
            releasedAbsolute = releasedAt?.let { RelativeTime.absolute(it) },
            isServed = isServed,
            isDraft = isDraft,
            isDiscarded = isDiscarded,
        )
    }

    // ------------------------------------------------------------------ 179: keys

    /**
     * D17 — the `/api-keys` page's verbs sit inside the admins-only render guard
     * (`canAdminWorkspace` / `isSuperAdmin`) even where a route admits more:
     * a fragment rendered off its route — a test, a reuse — must not leak the verbs.
     *
     * Keys v2 (A15): the top bar's chip is GONE — the login mint retired, the Keys page the one
     * creation path. The chip partial and its copyable state machine no longer exist; the
     * show-once affordance lives on the Keys page row (rendered by `api-keys-rows`, whose
     * `copyable` flag the page render test covers).
     */
    @Test
    fun `the api-keys page draws no verb for a reader and all of them for a workspace admin`() {
        val admin =
            render("api/keys") { apiKeysModel() }
        admin shouldContain "data-verb=\"key-create\""
        admin shouldContain "data-verb=\"key-revoke\""
        admin shouldContain "data-verb=\"key-bind\""
        // #1137 — the namespace-writes box rides api_key.bind's admins-only editor; the reader below draws no verb at all.
        admin shouldContain "data-verb=\"key-namespace-writes\""

        // The page's own route refuses this render; what is pinned here is that the TEMPLATE
        // would not leak the verbs if it ever rendered off its route. Keys v2: a viewer's
        // kindChoices are EMPTY (no create permission, no mcp card — A15), which is what the
        // controller stamps, so even the header button cannot leak.
        val reader =
            render("api/keys") {
                apiKeysModel()
                withRoles(canAuthor = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "viewer")
                setVariable("kindChoices", emptyList<Any>())
            }
        reader shouldNotContain "data-verb="
    }

    private fun WebContext.apiKeysModel() {
        chrome()
        setVariable("currentPath", "/api-keys")
        setVariable(
            "keys",
            listOf(
                ApiKeyRows.Row(
                    id = "dpk_A7QxKF2MPLQR",
                    name = "ci",
                    kind = "endpoint",
                    prefix = "dpk_A7QxKF2M…",
                    createdBy = "Alice",
                    actsAs = "ci (API key)",
                    role = "api caller",
                    boundPaths = listOf("/nyc"),
                    createdRelative = "3 days ago",
                    createdAbsolute = "2026-09-05 09:00 UTC",
                    lastUsedRelative = "never",
                    lastUsedAbsolute = null,
                    expiresRelative = "never",
                    expiresAbsolute = null,
                    isRevoked = false,
                    isExpired = false,
                    associationNodes =
                        ApiKeyForm.associationNodes(
                            listOf("/", "/nyc"),
                            listOf(
                                co.datapipelines.application.endpoints.EndpointKeyBinding(
                                    "/nyc",
                                    "dpk_A7QxKF2MPLQR",
                                    java.util.UUID.randomUUID(),
                                    java.util.UUID.randomUUID(),
                                    java.time.Instant.parse("2026-09-05T09:00:00Z"),
                                    allowNamespaceWrites = true,
                                ),
                            ),
                            emptyMap(),
                        ),
                ),
            ),
        )
        setVariable(
            "kindChoices",
            ApiKeyForm.kindChoices(
                listOf(
                    co.datapipelines.auth.WorkspaceRole.AUTHOR,
                    co.datapipelines.auth.WorkspaceRole.PROMOTER,
                    co.datapipelines.auth.WorkspaceRole.WORKSPACE_ADMIN,
                ),
                mayCreateApiKeys = true,
                isSuperAdmin = true,
            ),
        )
        setVariable("expiryChoices", ApiKeyForm.EXPIRY_CHOICES)
        setVariable("expiryCustomWire", ApiKeyForm.CUSTOM)
        setVariable("bindingNodes", listOf("/", "/nyc"))
    }

    // ------------------------------------------------------------------ the inventory

    /**
     * **The arm that catches the screen nobody wrote a test for.** Every `data-verb` control
     * must sit inside a role guard — its own `th:if`/`th:unless`, or an enclosing one within
     * the same fragment. A verb added without one renders for a viewer and 403s on click.
     *
     * The check is textual and deliberately so: it reads the TEMPLATE, not a render, because a
     * render can only prove what its fixture happened to set. The role vocabulary is the seven
     * attribute names [RoleModel.stamp] writes, and nothing else counts as a guard.
     */
    @Test
    fun `every data-verb control is inside a role guard`() {
        val unguarded = mutableListOf<String>()
        templates().forEach { file ->
            val text = Files.readString(file)
            if (!text.contains("data-verb=")) return@forEach
            val guardsInFile = ROLE_ATTRS.any { text.contains(it) }
            text.lines().forEachIndexed { index, line ->
                if (!line.contains("data-verb=")) return@forEachIndexed
                val ownGuard = ROLE_ATTRS.any { line.contains(it) }
                // A control whose own line carries no role attribute is acceptable ONLY when
                // its file establishes one — the enclosing `th:block`/`th:if` idiom this round
                // used for the version menus and the datasource action column.
                if (!ownGuard && !guardsInFile) {
                    unguarded += "${file.fileName}:${index + 1}: ${line.trim().take(80)}"
                }
            }
        }
        unguarded.shouldBeEmpty()
    }

    /**
     * 177 §D.8 — the route-guarded exemption list is EMPTY, for good. Every dialog fragment
     * that used to be exempt (its route carried the `@RequiredScope`) now stamps the role model
     * and guards its verb in the markup too, so the sweep above reads them like every other
     * file. This arm refuses a non-empty list: an exemption is a verb the sweep cannot see,
     * and the list grew to fourteen entries before anyone asked why the route alone was not
     * enough (a render of the fragment outside its route — a test, a future reuse — showed the
     * verb to everyone).
     */
    @Test
    fun `the route-guarded exemption list is empty and stays empty`() {
        ROUTE_GUARDED.shouldBeEmpty()
    }

    /**
     * Non-vacuity for the arm above, and the number the handback reports: hiding every verb
     * would satisfy "all guarded" perfectly. The floor is the inventory as shipped, so a verb
     * DELETED to make a guard pass fails here instead.
     */
    @Test
    fun `the data-verb inventory has not shrunk`() {
        val controls = templates().sumOf { file -> Files.readString(file).split("data-verb=").size - 1 }
        val distinct =
            templates()
                .flatMap { file -> VERB_NAME.findAll(Files.readString(file)).map { it.groupValues[1] }.toList() }
                .toSet()

        controls shouldBeGreaterThanOrEqual SHIPPED_CONTROLS
        distinct.size shouldBeGreaterThanOrEqual SHIPPED_VERBS
        // The six families the §B table names, each present by at least one control.
        listOf("pipeline-release", "template-release", "datasource-register", "key-create", "member-role", "promote")
            .forEach { verb -> (verb in distinct) shouldBe true }
    }

    /**
     * 161 (#155) — the shell search is a READ, so it renders for EVERY role, viewer
     * included: a viewer may search, and every hit is a link to a page the destination's
     * own guards govern read-only. Rendered at `RoleModel.NONE` + `canRead` — the arm is
     * worthless against the fullest role, which is what every other fixture here uses.
     * A viewer's palette carries no verb controls, so the `data-verb` sweep above
     * already pins the other half.
     */
    @Test
    fun `the header search renders for a viewer - it is a read, not a verb`() {
        val viewer =
            render("pipelines/list") {
                chrome()
                setVariable("currentPath", "/pipelines")
                withRoles(RoleModel.NONE.copy(canRead = true))
                setVariable("scopes", setOf<String>())
                setVariable("dialects", emptyList<String>())
                setVariable("pipelines", emptyList<Any>())
                setVariable("drafts", emptyMap<Any, Any>())
                setVariable("q", "")
                setVariable("offset", 0)
                setVariable("hasMore", false)
                setVariable("total", 0)
            }

        viewer shouldContain "<input id=\"app-search-input\" type=\"search\" name=\"q\" class=\"app-search-field\" role=\"combobox\""
        viewer shouldContain "data-role=\"viewer\""
    }

    // ------------------------------------------------------------------ fixtures

    /** A context with NO role attributes at all — the forgotten-stamp case. */
    private fun bare(): WebContext =
        WebContext(
            JakartaServletWebApplication
                .buildApplication(MockServletContext())
                .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
        )

    /**
     * The lifecycle FLAGS all true, so every verb would render if the role allowed it — the
     * arm is worthless against a fixture whose state already hides them.
     */
    private fun WebContext.pipelineDetailModel() {
        setVariable("pipelineId", java.util.UUID.fromString("22222222-2222-2222-2222-222222222222"))
        setVariable("pipeline", null)
        setVariable("releasableVersion", 2)
        setVariable("draftVersion", 2)
        setVariable("canDelete", true)
        setVariable("canDiscardCurrent", true)
        setVariable("canPurgeDraftInHeader", true)
        setVariable("canSwitchHeader", true)
        setVariable("versions", emptyList<Any>())
    }

    private fun WebContext.templateDetailModel() {
        setVariable("templateId", "demo/top_carrier.sql")
        setVariable("template", null)
        setVariable("releasableVersion", 2)
        setVariable("draftVersion", 2)
        setVariable("currentReleaseVersion", 1)
        setVariable("canDelete", true)
        setVariable("canDiscardCurrent", true)
        setVariable("canPurgeDraftInHeader", true)
        setVariable("versions", emptyList<Any>())
    }

    /**
     * One populated level of each kind — a schema, a table, a column — so the scan below is
     * not vacuously true over three empty panes.
     */
    private fun WebContext.datasourceTablesModel() {
        setVariable(
            "datasource",
            co.datapipelines.datasources.Datasource(
                name = "pg-demo",
                displayName = "pg-demo",
                description = null,
                dialect = co.datapipelines.typesystem.Dialect.POSTGRES,
                jdbcUrl = "jdbc:postgresql://db/app",
            ),
        )
        setVariable("introspectionErrorCode", null)
        setVariable("introspectionErrorMessage", null)
        setVariable("flat", false)
        setVariable("schemas", listOf(SchemaFolderView(co.datapipelines.datasources.SchemaEntry(listOf("public"), "public"))))
        setVariable("schemasTruncated", false)
        setVariable("levelId", DatasourceSchemaTreeBrowseModel.tablesLevelId(listOf("public")))
        setVariable("namespace", "public")
        setVariable(
            "tables",
            listOf(TableRowView(listOf("public"), co.datapipelines.datasources.TableInfo(listOf("public"), "orders", "TABLE"))),
        )
        setVariable("tablesTruncated", false)
        setVariable("offset", 0)
        setVariable("hasMore", false)
        setVariable("total", 1)
        setVariable("table", "orders")
        setVariable(
            "columns",
            listOf(
                co.datapipelines.datasources.ColumnInfo(
                    co.datapipelines.typesystem.ColumnSchema(
                        name = "id",
                        type = co.datapipelines.typesystem.LogicalType.INTEGER,
                        nullable = false,
                    ),
                    sourceTypeName = "int4",
                    warnings = emptyList(),
                ),
            ),
        )
    }

    private fun WebContext.chrome() {
        setVariable("_csrf", mapOf("token" to "t", "parameterName" to "_csrf"))
        setVariable("workspaceHeaderFragment", "")
        setVariable("workspaceOptions", emptyList<Any>())
        setVariable("activeWorkspace", "acme")
        setVariable("activeTheme", "saas")
        setVariable("authenticated", true)
        setVariable("currentPath", "/workspaces")
        setVariable("navCounts", NavCounts.Counts(1, 1))
    }

    private fun WebContext.editorModel() {
        chrome()
        setVariable("currentPath", "/pipelines")
        setVariable("pipelineId", "00000000-0000-0000-0000-000000000001")
        // #349: the Versions tab composes the explorer fragment, whose rows read `pipeline.id`.
        setVariable("pipeline", mapOf("id" to "00000000-0000-0000-0000-000000000001"))
        setVariable("pipelineName", "revenue_by_borough")
        setVariable("hasSelectedBody", true)
        setVariable("viewedVersion", 2)
        setVariable("viewedLabel", "v2 · draft")
        setVariable("viewedIsDraft", true)
        setVariable("viewedIsCurrent", false)
        setVariable("viewedStatusLabel", "draft")
        setVariable("currentVersion", 1)
        setVariable("hasDraft", true)
        setVariable("draftVersion", 2)
        setVariable("versions", emptyList<Any>())
        setVariable("activeTab", "flow")
        setVariable("canReadExecutions", true)
        setVariable("stagingEngine", "H2")
        setVariable("pipelineJson", "{}")
        setVariable("workspaceJson", "{}")
    }

    private fun WebContext.promotionModel(sets: List<PromotionService.Candidate> = PROMOTION_SETS) {
        chrome()
        setVariable("currentPath", "/promotion")
        setVariable("hasTarget", true)
        setVariable("targetBaseUrl", "https://prod.example")
        val sections =
            listOf(
                PromotionService.FamilySection("template", "Template", "Templates", PROMOTION_PLAN.promotableTemplates),
                PromotionService.FamilySection("parameter_set", "Parameter set", "Parameter sets", sets),
                PromotionService.FamilySection("pipeline", "Pipeline", "Pipelines", PROMOTION_PLAN.promotable),
            ).filter { it.candidates.isNotEmpty() }
        setVariable("plan", PROMOTION_PLAN.copy(promotableParameterSets = sets, familySections = sections))
    }

    private fun WebContext.workspacesModel(
        active: Boolean = true,
        hasKey: Boolean = true,
        currentUserId: java.util.UUID = java.util.UUID.fromString("99999999-9999-9999-9999-999999999999"),
        superAdmin: Boolean = false,
    ) {
        chrome()
        setVariable("canCreate", true)
        setVariable("currentUserId", currentUserId)
        setVariable("workspaceRoles", co.datapipelines.auth.WorkspaceRole.entries)
        setVariable(
            "own",
            listOf(
                WorkspaceRowView(
                    name = "acme",
                    roleLabel = "admin",
                    active = active,
                    isCurrent = active,
                    canAdmin = true,
                ),
            ),
        )
        setVariable(
            "managed",
            mapOf(
                "acme" to
                    listOf(
                        MemberRowView(
                            userId = java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"),
                            email = "alice@acme.test",
                            displayName = "Alice",
                            role = co.datapipelines.auth.WorkspaceRole.WORKSPACE_ADMIN,
                            roleLabel = if (superAdmin) "super admin" else "workspace admin",
                            hasKey = hasKey,
                            superAdmin = superAdmin,
                        ),
                    ),
            ),
        )
        setVariable(
            "pending",
            mapOf(
                "acme" to
                    listOf(
                        InvitationRowView(
                            email = "pending@acme.test",
                            roleLabel = "author",
                            invitedAt = java.time.Instant.parse("2026-09-10T00:00:00Z"),
                        ),
                    ),
            ),
        )
    }

    private fun render(
        view: String,
        fill: WebContext.() -> Unit,
    ): String = COMMENT.replace(htmlWithComments(view, fill), "")

    private fun htmlWithComments(
        view: String,
        fill: WebContext.() -> Unit,
    ): String = engine().process(view, context().apply(fill))

    private fun context(): WebContext =
        WebContext(
            JakartaServletWebApplication
                .buildApplication(MockServletContext())
                .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
        ).withRoles()

    private fun engine(): SpringTemplateEngine =
        SpringTemplateEngine().apply {
            setTemplateResolver(
                ClassLoaderTemplateResolver().apply {
                    prefix = "templates/"
                    suffix = ".html"
                    characterEncoding = "UTF-8"
                },
            )
        }

    private fun templates(): List<Path> =
        Files.walk(Paths.get("src/main/resources/templates")).use { stream ->
            stream
                .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".html") }
                // The marketing site is public, anonymous and role-free (fenced out of this
                // round entirely) — it has no memberships to guard against.
                .filter { !it.toString().contains("/site/") }
                .toList()
        }

    private companion object {
        val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
        val VERB_NAME = Regex("data-verb=\"([a-z-]+)\"")

        /**
         * What counts as a role guard: the six booleans [RoleModel.stamp] writes, plus the two
         * DERIVED attributes whose definition is a role AND a state — `canCancel`
         * (`RUNNING && canExecute`, ExecutionDetailController) and `canCreate` (`isSuperAdmin`,
         * WorkspacesUiController). Both are computed from the helper's own inputs and are
         * named here so a screen may use the sharper one where it exists, rather than
         * re-deriving the state beside the role in the template.
         */
        val ROLE_ATTRS =
            listOf(
                "canRead",
                "canExecute",
                "canReadExecutions",
                "canAuthor",
                "canReadPromotion",
                "canPromote",
                "canAdminWorkspace",
                "isSuperAdmin",
                "canCancel",
                "canCreate",
                // #400 — the dashboard workspace's affordances: computed from the caller's
                // PERMISSION checks in DashboardWorkspaceController (no RoleModel flag exists
                // for dashboards — the brief's derive-don't-add rule), and named here so the
                // sweep reads the workspace's verbs like every other screen's.
                "canRelease",
                "canManageVersions",
                "canSwitch",
                "canDelete",
                "canBindKeys",
                // 179 (D16) — the top-bar chip's copy/delete are EVERY role's on their OWN key
                // (VIEW_OWN_MCP_KEY), so the guard is not a role boolean but the key's
                // existence: `mcpKey` is non-null exactly when a live login-minted key is in
                // the active workspace, and the verbs render only inside it.
                "mcpKey",
                // #1293 — explicit System provider admin and Business grant booleans for Admin -> Auth.
                "canManageSystemProviders",
                "canConfigureProviders",
                "canManageClients",
                "canManageServices",
                "canManagePrincipals",
                "canManageTenants",
            )

        /**
         * Files whose verb guard would be their ROUTE alone. EMPTY since 177 (§D.8): the fourteen
         * dialog fragments that lived here stamp the role model and guard their verbs in the
         * markup. Kept as a typed constant so the refusal above has something to be empty.
         */
        val ROUTE_GUARDED: Map<String, String> = emptyMap()

        /**
         * The inventory as shipped, RE-DERIVED from the sweep (never incremented): 114 shipped 63
         * controls over 50 verbs; the tree held 70 over 56 at 7d's base (81d5a327) with the floor
         * still at 114's numbers; 7d's script face adds `script-save`, `script-run-suite`
         * and the face's own `template-edit` control — 73 over 58; keys v2 retires the login-mint
         * chip (A15), whose two controls and two verbs (`mcp-key-copy`, `mcp-key-delete`) leave
         * the tree — 71 over 56 at the 233c base refresh of `feat/keys-v2`.
         */
        const val SHIPPED_CONTROLS = 71
        const val SHIPPED_VERBS = 56

        /** #313 — the page's set rows: one promotable constants-only set. */
        val PROMOTION_SETS =
            listOf(
                PromotionService.Candidate(
                    name = "acme/sales/region_filters",
                    displayName = "Region filters",
                    localVersion = 4,
                    targetVersion = 3,
                ),
            )

        /** The promotion plan the screen reads (055, `PromotionService.Plan`) — the real type. */
        val PROMOTION_PLAN =
            PromotionService.Plan(
                targetBaseUrl = "https://prod.example",
                targetDeployment = "prod",
                targetAuthoringEnabled = false,
                targetEnvelopeVersion = 1,
                workspace = "acme",
                promotable =
                    listOf(
                        PromotionService.Candidate(
                            name = "nyc/mobility/revenue_by_borough",
                            displayName = "Revenue by borough",
                            localVersion = 2,
                            targetVersion = 1,
                            selectionToken = "pipeline|nyc/mobility/revenue_by_borough",
                        ),
                    ),
                promotableParameterSets = PROMOTION_SETS,
                promotableVisualizations = emptyList(),
                promotableDashboards = emptyList(),
                examined = 4,
                promotableTemplates =
                    listOf(
                        PromotionService.Candidate(
                            name = "acme/lib/zones.sql",
                            displayName = "Zones",
                            localVersion = 3,
                            targetVersion = 0,
                            selectionToken = "template|acme/lib/zones.sql",
                        ),
                    ),
                familySections =
                    listOf(
                        PromotionService.FamilySection(
                            familyKey = "template",
                            label = "Template",
                            pluralLabel = "Templates",
                            candidates =
                                listOf(
                                    PromotionService.Candidate(
                                        name = "acme/lib/zones.sql",
                                        displayName = "Zones",
                                        localVersion = 3,
                                        targetVersion = 0,
                                        selectionToken = "template|acme/lib/zones.sql",
                                    ),
                                ),
                        ),
                        PromotionService.FamilySection(
                            familyKey = "parameter_set",
                            label = "Parameter set",
                            pluralLabel = "Parameter sets",
                            candidates =
                                PROMOTION_SETS.map {
                                    it.copy(selectionToken = "parameter_set|${it.name}")
                                },
                        ),
                        PromotionService.FamilySection(
                            familyKey = "pipeline",
                            label = "Pipeline",
                            pluralLabel = "Pipelines",
                            candidates =
                                listOf(
                                    PromotionService.Candidate(
                                        name = "nyc/mobility/revenue_by_borough",
                                        displayName = "Revenue by borough",
                                        localVersion = 2,
                                        targetVersion = 1,
                                        selectionToken = "pipeline|nyc/mobility/revenue_by_borough",
                                    ),
                                ),
                        ),
                    ),
            )
    }

    // ------------------------------------------------------------------ 7d: the script face

    /**
     * 7d (#7, transform-nodes design §9.4) — a viewer's script face is the four panes as
     * read-only `<pre>` blocks and NOTHING else: no form, no textarea, no verb. The promoter
     * (who releases nothing and edits nothing, D5) gets the same face.
     */
    @Test
    fun `a viewer's script face is four read-only panes and no verb - a promoter's too`() {
        listOf(
            RoleModel.NONE.copy(canRead = true, canExecute = true, roleLabel = "viewer"),
            RoleModel.NONE.copy(canRead = true, canReadPromotion = true, canPromote = true, roleLabel = "promoter"),
        ).forEach { roles ->
            val html =
                render(ScriptFace.VIEW) {
                    scriptFaceModel()
                    withRoles(roles)
                }
            Regex("<pre id=\"tf-[a-z]+-ro\"").findAll(html).count() shouldBe 4
            html shouldNotContain "data-verb="
            html shouldNotContain "<textarea"
            html shouldNotContain "id=\"tf-form\""
        }
    }

    /** The two new verbs are an author's (`template.update` / `template.evaluate`), on the editable draft. */
    @Test
    fun `an author's script face on its draft carries Save draft and Run suite`() {
        val author =
            render(ScriptFace.VIEW) {
                scriptFaceModel()
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }

        author shouldContain "data-verb=\"script-save\""
        author shouldContain "data-verb=\"script-run-suite\""
        Regex("<textarea id=\"tf-").findAll(author).count() shouldBe 4
        author shouldNotContain "data-verb=\"template-edit\""
    }

    /** A RELEASED working version is read-only for an author too: Edit opens a draft, and only a draft saves. */
    @Test
    fun `an author on a released script version gets Edit - never Save draft or Run suite`() {
        val html =
            render(ScriptFace.VIEW) {
                scriptFaceModel(editable = false)
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }

        html shouldContain "data-verb=\"template-edit\""
        html shouldNotContain "data-verb=\"script-save\""
        html shouldNotContain "data-verb=\"script-run-suite\""
    }

    private fun WebContext.scriptFaceModel(editable: Boolean = true) {
        val stored =
            ScriptFixtures.storedSkeleton(
                status =
                    if (editable) {
                        co.datapipelines.pipeline.PipelineVersionStatus.DRAFT
                    } else {
                        co.datapipelines.pipeline.PipelineVersionStatus.RELEASED
                    },
            )
        setVariable("template", stored)
        setVariable("templateName", stored.id)
        setVariable("selectedVersion", stored.version)
        setVariable("selectedStatus", stored.status.name)
        setVariable("readOnly", false)
        setVariable("isScript", true)
        setVariable("faceEditable", editable)
        setVariable("faceHash", stored.bodyHash)
        setVariable("faceHashShort", stored.bodyHash.take(12))
        setVariable("faceLanguage", "JSONata")
        setVariable("panes", ScriptPanes.of(stored))
    }

    // ------------------------------------------------------------------ 7e: the semantic link

    /**
     * 7e (#7, transform-nodes design §9.4 — "No new UI verb: the marker and the warning row are
     * text") — the release dialog's needs-review rows carry NO verb, for every role that holds
     * `pipeline.release`; the confirm stays the dialog's one verb. A reader who cannot release
     * (no `canAuthor`) sees the same text and no confirm at all.
     */
    @Test
    fun `the release dialog's needs-review rows are text for every role - the confirm is still the only verb`() {
        val authorLike =
            listOf(
                RoleModel.NONE.copy(canRead = true, canExecute = true, canAuthor = true, roleLabel = "author"),
                RoleModel.NONE.copy(
                    canRead = true,
                    canExecute = true,
                    canAuthor = true,
                    canAdminWorkspace = true,
                    roleLabel = "workspace admin",
                ),
            )
        authorLike.forEach { roles ->
            val html =
                render("partials/pipeline-lifecycle-release") {
                    needsReviewReleaseModel()
                    withRoles(roles)
                }
            val block = Regex("<div class=\"plc-needs-review[^\"]*\"[^>]*>.*?</div>", RegexOption.DOT_MATCHES_ALL).find(html)!!.value
            block shouldContain "cites a retired fact: fact-old — superseded by fact-new"
            block shouldNotContain "data-verb="
            Regex("data-verb=\"([a-z-]+)\"").findAll(html).map { it.groupValues[1] }.toList() shouldBe listOf("pipeline-release-confirm")
        }
        val reader =
            render("partials/pipeline-lifecycle-release") {
                needsReviewReleaseModel()
                withRoles(RoleModel.NONE.copy(canRead = true, canExecute = true, roleLabel = "viewer"))
            }
        reader shouldContain "data-release-needs-review"
        reader shouldNotContain "data-verb="
    }

    private fun WebContext.needsReviewReleaseModel() {
        val retired = co.datapipelines.pipeline.RetiredFactCitation("fact-old", "superseded", "fact-new")
        setVariable("rd", ReleaseDialogFixtures.plan(ReleaseDialogFixtures.root("pipeline", "nyc/weather/probe", 3)))
        setVariable(
            "dlg",
            PipelineLifecycleDialogModel.ReleaseDialog(
                id = java.util.UUID.fromString("22222222-2222-2222-2222-222222222222"),
                name = "nyc/weather/probe",
                version = 3,
                updatedBy = "Muhammad",
                updatedAgo = "2 hours ago",
                updatedAt = java.time.Instant.parse("2026-09-25T10:00:00Z"),
                pins =
                    listOf(
                        PipelineLifecycleDialogModel.PinView(
                            id = "nyc/weather/rainy.jsonata",
                            version = 2,
                            status = co.datapipelines.pipeline.PipelineVersionStatus.RELEASED,
                            retiredFacts = listOf(retired),
                        ),
                    ),
                hasChecks = false,
                refusal = null,
            ),
        )
        setVariable("from", "editor")
    }

    // ------------------------------------------------------------------ #1354: Private Pages UI role visibility

    @Test
    fun `Pages templates hide edit, release, preview, and site-manage controls from viewers and expose them to authorized roles`() {
        val ws = java.util.UUID.fromString("11111111-1111-4111-8111-111111111111")
        val id = java.util.UUID.fromString("22222222-2222-4222-8222-222222222222")
        val textMap =
            co.datapipelines.web.ui.pages.PagesUiSupport
                .buildTextMap(co.datapipelines.pages.PagesTextProvider.ENGLISH)

        fun WebContext.pagesSavedModel() {
            setVariable("workspaceId", ws)
            setVariable("pagesRoot", "/pages-admin/$ws/pages")
            setVariable("sampleLabel", "Sample data")
            setVariable("t", textMap)
            setVariable("detail", true)
            setVariable("unmetRequirements", emptyList<String>())
            setVariable(
                "selected",
                co.datapipelines.web.ui.pages.SavedChoice(
                    id = id,
                    name = "Directory",
                    version = 1,
                    status = co.datapipelines.pages.DesignStatus.DRAFT,
                    digest = "abc",
                    current = false,
                ),
            )
            setVariable("choices", listOf(getVariable("selected")))
        }

        val viewer =
            render("pages/saved") {
                pagesSavedModel()
                withRoles(RoleModel.NONE.copy(canRead = true, canExecute = true, roleLabel = "viewer"))
            }
        viewer shouldNotContain "/pages/new"
        viewer shouldNotContain "/edit"
        viewer shouldNotContain "/release"
        viewer shouldNotContain "/preview"
        viewer shouldNotContain "/sites"

        val author =
            render("pages/saved") {
                pagesSavedModel()
                withRoles(RoleModel.NONE.copy(canRead = true, canExecute = true, canAuthor = true, roleLabel = "author"))
            }
        author shouldContain "/pages/new"
        author shouldContain "/edit"
        author shouldContain "/release"
        author shouldContain "/preview"
        author shouldNotContain "/pages-admin/$ws/sites"

        val wsAdmin =
            render("pages/saved") {
                pagesSavedModel()
                withRoles(
                    RoleModel.NONE.copy(
                        canRead = true,
                        canExecute = true,
                        canAuthor = true,
                        canAdminWorkspace = true,
                        roleLabel = "workspace admin",
                    ),
                )
            }
        wsAdmin shouldContain "/pages-admin/$ws/sites"

        // Design form carries the pages.demo.readers notice with aria-describedby
        val form =
            render("pages/design-form") {
                setVariable("t", textMap)
                setVariable("family", "pages")
                setVariable("showDemo", true)
                setVariable("actionUrl", "/pages-admin/$ws/pages")
                setVariable("validateUrl", "/pages-admin/$ws/pages/validate")
                setVariable("cancelUrl", "/pages-admin/$ws/pages")
                setVariable("bodyValue", "{}")
                setVariable("demoValue", "{}")
                withRoles(RoleModel.NONE.copy(canRead = true, canExecute = true, canAuthor = true, roleLabel = "author"))
            }
        form shouldContain "aria-describedby=\"pages-demo-readers-notice\""
        form shouldContain
            co.datapipelines.pages.PagesText
                .english(co.datapipelines.pages.PagesTextKey.DEMO_READERS)
    }
}
