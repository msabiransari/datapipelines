package co.datapipelines.web.api

import co.datapipelines.auth.Permission
import co.datapipelines.auth.PublicPaths
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import org.junit.jupiter.api.Test
import org.springframework.http.server.PathContainer
import org.springframework.web.util.pattern.PathPatternParser

/**
 * Gate 2 of the roles design (§4, 177), re-keyed to the permission catalog (#215): **every GET
 * declares the LOWEST permission whose §7.6 row admits it** — a read of admin-only data under an
 * every-role read permission fails by name.
 *
 * The rule is stated per RESOURCE FAMILY, keyed on the path the handler is mapped to, because
 * that is what a reader can see and what the record's §2 rows are about: the executions family
 * is `execution.read` / `execution.result.read` (own unless `execution.read_all`, promoter none —
 * NOT an every-role read, whose row admits the promoter); the workspaces page and the reads OF a
 * workspace are `workspace.read` (a workspace admin's, D13) while the caller's own list is the
 * switcher's `workspace.switch`; the promotion page is `promotion.read` (rule 13); user
 * administration is `user.manage`; a dialog fetched by a verb's route floors at that verb's
 * permission; the self reads are the self rows; everything else a signed-in person may read is
 * one of the every-role reads (`pipeline.read`, `template.read`, `datasource.read`,
 * `endpoint.read`, `semantic.read`, and since #9 `schedule.read` — the same five cells, the lens
 * aside).
 *
 * A family refuses every permission outside its set: `pipeline.read` on an executions GET would
 * admit the promoter to runs the record says it may not see; `execution.read` on a pipelines GET
 * would refuse the promoter reads it holds. Both directions are drift, both fail here by handler
 * name.
 *
 * Non-vacuous: each family must classify at least the handlers it exists for, so a path rule
 * that stopped matching cannot pass by matching nothing. Falsified at birth: re-declare
 * `ExecutionHistoryController#list` as `pipeline.read` and the first test names it.
 */
class ReadFloorTest {
    private val parser = PathPatternParser()
    private val publicPatterns = PublicPaths.PATTERNS.map { parser.parse(it) }

    @Test
    fun `every non-public GET declares the lowest permission its family admits`() {
        val wrong = mutableListOf<String>()
        readers().forEach { handler ->
            val family = familyOf(handler.path)
            val declared = handler.permission
            if (declared == null) {
                wrong += "${handler.name} GET ${handler.path}: no permission at all"
            } else if (declared !in family.permissions) {
                val admitted = family.permissions.map { it.wire }
                wrong += "${handler.name} GET ${handler.path}: declares ${declared.wire}, but the ${family.name} family is $admitted"
            }
        }
        wrong.joinToString("\n").also { withClue(it) { wrong.shouldBeEmpty() } }
    }

    /** #875: a dependency tree route is its own family, never the family whose word is its segment. */
    @Test
    fun `the dependency tree routes classify as their own family`() {
        familyOf("/api/v1/dependencies/parameter_set") shouldBeFamily Family.DEPENDENCY_TREES
        familyOf("/api/v1/dependencies/dashboard") shouldBeFamily Family.DEPENDENCY_TREES
        familyOf("/api/v1/dependencies/pipeline") shouldBeFamily Family.DEPENDENCY_TREES
    }

    /** #1043 — a captured run's detail is the capture family's, never the executions family's every-role read. */
    @Test
    fun `the runtime capture routes classify as their own family`() {
        familyOf("/api/v1/executions/{id}/capture") shouldBeFamily Family.RUNTIME_CAPTURE
        familyOf("/executions/{id}/capture") shouldBeFamily Family.RUNTIME_CAPTURE
        familyOf("/api/v1/endpoints/{id}/captures") shouldBeFamily Family.RUNTIME_CAPTURE
        familyOf("/partials/endpoints/{id}/capture") shouldBeFamily Family.RUNTIME_CAPTURE
    }

    /** Non-vacuity: every family classifies the handlers it exists for. */
    @Test
    @Suppress("LongMethod")
    fun `every family actually classifies handlers`() {
        val byFamily = readers().groupBy { familyOf(it.path).name }
        Family.entries.forEach { family ->
            withClue("family ${family.name} classified no GET handler — its path rule has stopped matching") {
                (byFamily[family.name]?.size ?: 0) shouldBeGreaterThanOrEqual family.floor
            }
        }
        // …and the sharp ones by name, so the classifier has to get the DIRECTION right.
        familyOf("/api/v1/parameter-sets") shouldBeFamily Family.PARAMETER_SETS
        familyOf("/api/v1/parameter-sets/{id}/versions/{version}") shouldBeFamily Family.PARAMETER_SETS
        familyOf("/parameter-sets") shouldBeFamily Family.PARAMETER_SETS
        familyOf("/parameter-sets/{id}") shouldBeFamily Family.PARAMETER_SETS
        familyOf("/partials/parameter-sets/tree") shouldBeFamily Family.PARAMETER_SETS
        familyOf("/partials/parameter-sets/{id}/evaluations") shouldBeFamily Family.PARAMETER_SETS
        familyOf("/partials/parameter-sets/{id}/evaluations/{evaluationId}") shouldBeFamily Family.PARAMETER_SETS
        familyOf("/api/v1/visualizations") shouldBeFamily Family.VISUALIZATIONS
        familyOf("/api/v1/visualizations/{id}/versions/{version}") shouldBeFamily Family.VISUALIZATIONS
        // #399 — the visualization pages and partials are the family's reads; its dialogs floor at their verbs.
        familyOf("/visualizations") shouldBeFamily Family.VISUALIZATIONS
        familyOf("/visualizations/{id}") shouldBeFamily Family.VISUALIZATIONS
        familyOf("/partials/visualizations") shouldBeFamily Family.VISUALIZATIONS
        familyOf("/partials/visualizations/{id}/evidence/{runId}") shouldBeFamily Family.VISUALIZATIONS
        familyOf("/partials/visualizations/{id}/lifecycle/switch") shouldBeFamily Family.LIFECYCLE_DIALOGS
        familyOf("/api/v1/dashboards") shouldBeFamily Family.DASHBOARDS
        familyOf("/api/v1/dashboards/{id}/versions") shouldBeFamily Family.DASHBOARDS
        familyOf("/api/v1/dashboards/{id}") shouldBeFamily Family.DASHBOARDS
        familyOf("/api/v1/dashboards/{id}/runtime/config") shouldBeFamily Family.DASHBOARD_RUNTIME
        familyOf("/api/v1/dashboards/{id}/refreshes") shouldBeFamily Family.DASHBOARD_RUNTIME
        familyOf("/api/v1/dashboards/{id}/refreshes/{refresh_id}") shouldBeFamily Family.DASHBOARD_RUNTIME
        familyOf("/executions") shouldBeFamily Family.EXECUTIONS
        familyOf("/api/v1/executions/{id}/result") shouldBeFamily Family.EXECUTIONS
        familyOf("/partials/recent-executions") shouldBeFamily Family.EXECUTIONS
        // #10 L3b: the dashboards PAGES are the family's reads (DASHBOARD_READ — D50 makes
        // every reader an executor, and the page must not "simplify" into execute), while the
        // events-pane partial is the refresh routes' data and floors with them. #369: the
        // draft preview page is the family's read too — never an execute declaration. #400:
        // the catalog partial, the Overview partial and the Versions partial are the same
        // read surface (`/partials/dashboards/…` — the workspace's lazy tabs).
        familyOf("/dashboards") shouldBeFamily Family.DASHBOARDS
        familyOf("/dashboards/{id}") shouldBeFamily Family.DASHBOARDS
        familyOf("/dashboards/{id}/preview") shouldBeFamily Family.DASHBOARDS
        familyOf("/partials/dashboards") shouldBeFamily Family.DASHBOARDS
        familyOf("/partials/dashboards/{id}/overview") shouldBeFamily Family.DASHBOARDS
        familyOf("/partials/dashboards/{id}/versions") shouldBeFamily Family.DASHBOARDS
        // #400 — the Keys tab is the ONE dashboard surface below every role: its route floors
        // at `dashboard.key.bind` (the lowest row whose cells match the tab's visibility), so
        // it is its OWN family — an every-role read row would show workspace-admin facts to
        // an author, and the family rule refuses exactly that.
        familyOf("/partials/dashboards/{id}/keys") shouldBeFamily Family.DASHBOARD_KEYS
        // #400 — a dialog fetched by a verb's route floors at that verb's permission (the
        // record's rule, the dashboard family's rows now named here).
        familyOf("/partials/dashboards/{id}/lifecycle/release") shouldBeFamily Family.LIFECYCLE_DIALOGS
        familyOf("/partials/dashboards/{id}/lifecycle/purge-entity") shouldBeFamily Family.LIFECYCLE_DIALOGS
        // #876 §F.3 — the parameter set's release dialog is a lifecycle dialog, never the family's read.
        familyOf("/partials/parameter-sets/{id}/lifecycle/release") shouldBeFamily Family.LIFECYCLE_DIALOGS
        familyOf("/partials/dashboards/{id}/refreshes") shouldBeFamily Family.DASHBOARD_RUNTIME
        // #556 — each family overview is its family's read, never the catch-all.
        familyOf("/overview/parameter-sets") shouldBeFamily Family.PARAMETER_SETS
        familyOf("/overview/visualizations") shouldBeFamily Family.VISUALIZATIONS
        familyOf("/overview/dashboards") shouldBeFamily Family.DASHBOARDS
        familyOf("/overview/pipelines") shouldBeFamily Family.RESOURCES
        familyOf("/overview/templates") shouldBeFamily Family.RESOURCES
        familyOf("/workspaces") shouldBeFamily Family.WORKSPACES
        familyOf("/api/v1/workspaces") shouldBeFamily Family.WORKSPACES_LIST_OWN
        familyOf("/api/v1/workspaces/{name}/members") shouldBeFamily Family.WORKSPACES
        familyOf("/promotion") shouldBeFamily Family.PROMOTION
        familyOf("/admin/users") shouldBeFamily Family.USER_ADMINISTRATION
        familyOf("/admin/auth") shouldBeFamily Family.AUTH_PROVIDERS
        familyOf("/admin/auth/system") shouldBeFamily Family.AUTH_PROVIDERS
        familyOf("/admin/auth/providers") shouldBeFamily Family.AUTH_PROVIDERS
        familyOf("/api/system/v1/admin/auth/providers") shouldBeFamily Family.AUTH_PROVIDERS
        familyOf("/api/system/v1/admin/auth/providers/{id}") shouldBeFamily Family.AUTH_PROVIDERS
        familyOf("/admin/auth/business") shouldBeFamily Family.BUSINESS_AUTH_ADMIN
        familyOf("/api/business/v1/admin/auth/provider-bindings") shouldBeFamily Family.BUSINESS_AUTH_ADMIN
        familyOf("/api/business/v1/admin/auth/clients") shouldBeFamily Family.BUSINESS_AUTH_ADMIN
        familyOf("/api/business/v1/admin/auth/services") shouldBeFamily Family.BUSINESS_AUTH_ADMIN
        familyOf("/api/business/v1/admin/auth/admissions") shouldBeFamily Family.BUSINESS_AUTH_ADMIN
        familyOf("/api/business/v1/admin/auth/tenant-bindings") shouldBeFamily Family.BUSINESS_AUTH_ADMIN
        familyOf("/pages-admin/{workspaceId}/pages") shouldBeFamily Family.SAVED_PAGES
        familyOf("/pages-admin/{workspaceId}/pages/{id}") shouldBeFamily Family.SAVED_PAGES
        familyOf("/pages-admin/{workspaceId}/pages/{id}/sample") shouldBeFamily Family.SAVED_PAGES
        familyOf("/pages-admin/{workspaceId}/pages/catalog") shouldBeFamily Family.SAVED_PAGES
        familyOf("/api/system/v1/workspaces/{workspaceId}/pages") shouldBeFamily Family.SAVED_PAGES
        familyOf("/api/system/v1/workspaces/{workspaceId}/pages/{id}") shouldBeFamily Family.SAVED_PAGES
        familyOf("/api/system/v1/workspaces/{workspaceId}/pages/catalog") shouldBeFamily Family.SAVED_PAGES
        familyOf("/api/system/v1/workspaces/{workspaceId}/pages/tree") shouldBeFamily Family.SAVED_PAGES
        familyOf("/api/system/v1/workspaces/{workspaceId}/pages/tree/search") shouldBeFamily Family.SAVED_PAGES
        familyOf("/pages-admin/{workspaceId}/shapes") shouldBeFamily Family.PAGES_SHAPES
        familyOf("/api/system/v1/workspaces/{workspaceId}/shapes/{id}") shouldBeFamily Family.PAGES_SHAPES
        familyOf("/pages-admin/{workspaceId}/pages/new") shouldBeFamily Family.PAGES_EDIT_FORMS
        familyOf("/pages-admin/{workspaceId}/shapes/{id}/edit") shouldBeFamily Family.PAGES_SHAPE_EDIT_FORMS
        familyOf("/pages-admin/{workspaceId}/pages/{id}/preview") shouldBeFamily Family.PAGES_PREVIEW_FORMS
        familyOf("/pages-admin/{workspaceId}/pages/{id}/release") shouldBeFamily Family.PAGES_LIFECYCLE_FORMS
        familyOf("/pages-admin/{workspaceId}/shapes/{id}/discard") shouldBeFamily Family.PAGES_SHAPE_LIFECYCLE_FORMS
        familyOf("/pages-admin/{workspaceId}/sites/{site}/grants/{grantId}/edit") shouldBeFamily Family.PAGES_SITES
        familyOf("/api/system/v1/workspaces/{workspaceId}/sites/{site}") shouldBeFamily Family.PAGES_SITES
        familyOf("/api/system/v1/workspaces/{workspaceId}/sites/{site}/types/{type}/records") shouldBeFamily Family.PAGES_CONTENT_READ
        familyOf("/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/new") shouldBeFamily Family.PAGES_CONTENT_EDIT_FORMS
        familyOf("/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/publish") shouldBeFamily
            Family.PAGES_CONTENT_PUBLISH_FORMS
        familyOf("/pages-admin/{workspaceId}/pages/{id}/other") shouldBeFamily Family.RESOURCES
        familyOf("/api/v1/pipelines") shouldBeFamily Family.RESOURCES
        familyOf("/pipelines/{id}") shouldBeFamily Family.RESOURCES
        familyOf("/pipelines/{id}/editor") shouldBeFamily Family.PIPELINE_EDITOR
        familyOf("/api-keys") shouldBeFamily Family.API_KEYS
        familyOf("/partials/mcp-key/secret") shouldBeFamily Family.SELF
        familyOf("/settings/password") shouldBeFamily Family.SELF
        familyOf("/avatar") shouldBeFamily Family.SELF
        familyOf("/auth/mfa/replace") shouldBeFamily Family.MFA_SELF
    }

    private infix fun Family.shouldBeFamily(expected: Family) {
        withClue("classified as $name, expected ${expected.name}") { (this == expected).also { require(it) } }
    }

    /** Every non-public GET handler on the classpath. */
    private fun readers(): List<HandlerInventory.Handler> = HandlerInventory.handlers().filter { it.verb == "GET" && !isPublic(it.path) }

    private fun isPublic(path: String): Boolean = publicPatterns.any { it.matches(PathContainer.parsePath(path)) }

    /**
     * The resource families, each the set of permissions a GET in it may declare. Order matters:
     * the first match wins, and the specific families come before the general reads.
     */
    private enum class Family(
        val floor: Int,
        val permissions: Set<Permission>,
        val matches: (String) -> Boolean,
    ) {
        /**
         * #875 (G4) — the eight dependency tree routes, `GET /api/v1/dependencies/<family>`: each declares its OWN
         * family's READ (design record erratum (8)(a)), so the family admits exactly those eight and its floor is the
         * eight routes. FIRST, so no family below can claim a tree route by a substring of its family segment.
         */
        DEPENDENCY_TREES(
            floor = 8,
            permissions =
                setOf(
                    Permission.PIPELINE_READ,
                    Permission.TEMPLATE_READ,
                    Permission.PARAMETER_SET_READ,
                    Permission.VISUALIZATION_READ,
                    Permission.DASHBOARD_READ,
                    Permission.ENDPOINT_READ,
                    Permission.SCHEDULE_READ,
                    Permission.DATASOURCE_READ,
                ),
            matches = { path -> path.startsWith("/api/v1/dependencies/") },
        ),

        SAVED_PAGES(
            floor = 9,
            permissions = setOf(Permission.PAGE_READ),
            matches = { path ->
                path in
                    setOf(
                        "/pages-admin/{workspaceId}/pages",
                        "/pages-admin/{workspaceId}/pages/{id}",
                        "/pages-admin/{workspaceId}/pages/{id}/sample",
                        "/pages-admin/{workspaceId}/pages/catalog",
                        "/api/system/v1/workspaces/{workspaceId}/pages",
                        "/api/system/v1/workspaces/{workspaceId}/pages/{id}",
                        "/api/system/v1/workspaces/{workspaceId}/pages/catalog",
                        "/api/system/v1/workspaces/{workspaceId}/pages/tree",
                        "/api/system/v1/workspaces/{workspaceId}/pages/tree/search",
                    )
            },
        ),

        PAGES_SHAPES(
            floor = 4,
            permissions = setOf(Permission.SHAPE_READ),
            matches = { path ->
                path in
                    setOf(
                        "/pages-admin/{workspaceId}/shapes",
                        "/pages-admin/{workspaceId}/shapes/{id}",
                        "/api/system/v1/workspaces/{workspaceId}/shapes",
                        "/api/system/v1/workspaces/{workspaceId}/shapes/{id}",
                    )
            },
        ),

        PAGES_EDIT_FORMS(
            floor = 2,
            permissions = setOf(Permission.PAGE_EDIT),
            matches = { path ->
                path in setOf("/pages-admin/{workspaceId}/pages/new", "/pages-admin/{workspaceId}/pages/{id}/edit")
            },
        ),

        PAGES_SHAPE_EDIT_FORMS(
            floor = 2,
            permissions = setOf(Permission.SHAPE_EDIT),
            matches = { path ->
                path in setOf("/pages-admin/{workspaceId}/shapes/new", "/pages-admin/{workspaceId}/shapes/{id}/edit")
            },
        ),

        PAGES_PREVIEW_FORMS(
            floor = 1,
            permissions = setOf(Permission.PAGE_PREVIEW),
            matches = { path -> path == "/pages-admin/{workspaceId}/pages/{id}/preview" },
        ),

        PAGES_LIFECYCLE_FORMS(
            floor = 5,
            permissions = setOf(Permission.PAGE_RELEASE),
            matches = { path ->
                path in
                    setOf(
                        "/pages-admin/{workspaceId}/pages/{id}/release",
                        "/pages-admin/{workspaceId}/pages/{id}/switch",
                        "/pages-admin/{workspaceId}/pages/{id}/discard",
                        "/pages-admin/{workspaceId}/pages/{id}/restore",
                        "/pages-admin/{workspaceId}/pages/{id}/purge",
                    )
            },
        ),

        PAGES_SHAPE_LIFECYCLE_FORMS(
            floor = 5,
            permissions = setOf(Permission.SHAPE_RELEASE),
            matches = { path ->
                path in
                    setOf(
                        "/pages-admin/{workspaceId}/shapes/{id}/release",
                        "/pages-admin/{workspaceId}/shapes/{id}/switch",
                        "/pages-admin/{workspaceId}/shapes/{id}/discard",
                        "/pages-admin/{workspaceId}/shapes/{id}/restore",
                        "/pages-admin/{workspaceId}/shapes/{id}/purge",
                    )
            },
        ),

        PAGES_CONTENT_READ(
            floor = 4,
            permissions = setOf(Permission.CONTENT_READ),
            matches = { path ->
                path in
                    setOf(
                        "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records",
                        "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}",
                        "/api/system/v1/workspaces/{workspaceId}/sites/{site}/types/{type}/records",
                        "/api/system/v1/workspaces/{workspaceId}/sites/{site}/types/{type}/records/{id}",
                    )
            },
        ),

        PAGES_CONTENT_EDIT_FORMS(
            floor = 2,
            permissions = setOf(Permission.CONTENT_EDIT),
            matches = { path ->
                path in
                    setOf(
                        "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/new",
                        "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/edit",
                    )
            },
        ),

        PAGES_CONTENT_PUBLISH_FORMS(
            floor = 3,
            permissions = setOf(Permission.CONTENT_PUBLISH),
            matches = { path ->
                path in
                    setOf(
                        "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/publish",
                        "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/withdraw",
                        "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/archive",
                    )
            },
        ),

        PAGES_SITES(
            floor = 15,
            permissions = setOf(Permission.SITE_MANAGE),
            matches = { path ->
                path in
                    setOf(
                        "/api/system/v1/workspaces/{workspaceId}/sites",
                        "/api/system/v1/workspaces/{workspaceId}/sites/{site}",
                        "/pages-admin/{workspaceId}/sites",
                        "/pages-admin/{workspaceId}/sites/new",
                        "/pages-admin/{workspaceId}/sites/{site}",
                        "/pages-admin/{workspaceId}/sites/{site}/origin/edit",
                        "/pages-admin/{workspaceId}/sites/{site}/enabled/edit",
                        "/pages-admin/{workspaceId}/sites/{site}/branding/edit",
                        "/pages-admin/{workspaceId}/sites/{site}/store/edit",
                        "/pages-admin/{workspaceId}/sites/{site}/grants/{grantId}/edit",
                        "/pages-admin/{workspaceId}/sites/{site}/policies/{name}/edit",
                        "/pages-admin/{workspaceId}/sites/{site}/editor-shapes/{type}/edit",
                        "/pages-admin/{workspaceId}/sites/{site}/pages/{id}/activate",
                        "/pages-admin/{workspaceId}/sites/{site}/pages/{id}/deactivate",
                        "/pages-admin/{workspaceId}/sites/{site}/reconcile",
                    )
            },
        ),

        /**
         * #1043 — runtime capture of published mutations: the route's capture card and list (`execution.capture.manage`)
         * and a captured run's private detail (`execution.capture.read`), both workspace-admin, session-only rows. BEFORE
         * the executions family, whose substring would otherwise claim the detail reads and floor them at an every-role
         * read; the floor is the four GETs.
         */
        RUNTIME_CAPTURE(
            floor = 4,
            permissions = setOf(Permission.EXECUTION_CAPTURE_MANAGE, Permission.EXECUTION_CAPTURE_READ),
            matches = { path -> path.endsWith("/capture") || path.endsWith("/captures") },
        ),

        /** D11: own unless workspace admin, promoter none — never READ_RESOURCES. */
        EXECUTIONS(
            floor = 6,
            permissions = setOf(Permission.EXECUTION_READ, Permission.EXECUTION_RESULT_READ),
            matches = { path -> path.contains("executions") },
        ),

        /** The caller's own memberships — the list the switcher draws from, every member's (D13 narrowed the PAGE). */
        WORKSPACES_LIST_OWN(
            floor = 1,
            permissions = setOf(Permission.WORKSPACE_SWITCH),
            matches = { path -> path == "/api/v1/workspaces" },
        ),

        /** D13: the page and the reads OF a workspace (one workspace, its members) are a workspace admin's. */
        WORKSPACES(
            floor = 3,
            permissions = setOf(Permission.WORKSPACE_READ),
            matches = { path -> path == "/workspaces" || path.startsWith("/api/v1/workspaces/") },
        ),

        /** Owner rule 13: author, promoter, admins. */
        PROMOTION(floor = 1, permissions = setOf(Permission.PROMOTION_READ), matches = { path -> path == "/promotion" }),

        /** The instance verbs' reads (the users screen and its partials). */
        USER_ADMINISTRATION(
            floor = 2,
            permissions = setOf(Permission.USER_MANAGE),
            matches = { path ->
                path.startsWith("/admin/users") || path.startsWith("/api/v1/auth/users") ||
                    path.startsWith("/partials/admin/users")
            },
        ),

        /** #1293 — Business-side authentication registry screen and collection reads (conditional on Business + caller port). */
        BUSINESS_AUTH_ADMIN(
            floor = 11,
            permissions =
                setOf(
                    Permission.BUSINESS_AUTH_ADMIN,
                    Permission.BUSINESS_PROVIDERS_CONFIGURE,
                    Permission.BUSINESS_CLIENTS_MANAGE,
                    Permission.BUSINESS_SERVICES_MANAGE,
                    Permission.BUSINESS_PRINCIPALS_MANAGE,
                    Permission.BUSINESS_TENANTS_MANAGE,
                ),
            matches = { path ->
                path == "/admin/auth/business" || path.startsWith("/api/business/v1/admin/auth/")
            },
        ),

        /** #1293 — System-side identity provider registry pages and API reads (`auth.providers.manage`, super admin + MFA). */
        AUTH_PROVIDERS(
            floor = 5,
            permissions = setOf(Permission.AUTH_PROVIDERS_MANAGE),
            matches = { path ->
                path == "/admin/auth" || path == "/admin/auth/system" || path == "/admin/auth/providers" ||
                    path.startsWith("/api/system/v1/admin/auth/providers")
            },
        ),

        /** #1365 — the managed settings' five administration reads (`configuration.manage`, super admin + MFA, session only). */
        CONFIGURATION(
            floor = 5,
            permissions = setOf(Permission.CONFIGURATION_MANAGE),
            matches = { path -> path == "/admin/configuration" || path.startsWith("/api/system/v1/admin/configuration/") },
        ),

        /** A super admin's dialog: which workspaces may see a datasource (D-R7). */
        DATASOURCE_GRANTS(
            floor = 1,
            permissions = setOf(Permission.DATASOURCE_GRANT),
            matches = { path -> path.contains("/grants") },
        ),

        /** The workspace admin's datasource dialogs (the pool-fields fragment they embed is a plain read). */
        DATASOURCE_DIALOGS(
            floor = 2,
            permissions = setOf(Permission.DATASOURCE_MANAGE),
            matches = { path -> path.startsWith("/partials/datasources/{") && (path.endsWith("/edit") || path.endsWith("/delete")) },
        ),

        /** Introspection is reading (ratified) — its own row for the credential axis (`author` scope). */
        INTROSPECTION(
            floor = 3,
            permissions = setOf(Permission.DATASOURCE_INTROSPECT, Permission.DATASOURCE_READ),
            matches = { path -> path.startsWith("/api/v1/datasources/") && (path.contains("/schemas") || path.contains("/tables")) },
        ),

        /** The lifecycle dialogs: a GET that returns the FORM of a verb floors at that verb's permission. */
        LIFECYCLE_DIALOGS(
            // #400 — the dashboard family's dialogs join the pipeline and template ones: each
            // GET floors at the verb's own permission, the same rule one more family over.
            // #399 — the visualization family's seven join on the same rule.
            // #786 — the API family's six join too: the draft dialog is the form of the draft save (`endpoint.publish`),
            // the release dialog `endpoint.release`, and discard / restore / purge / switch `endpoint.version.manage`.
            // #876 §F.3 — the parameter set's release dialog joins on the same rule: its GET is the form of the
            // release, so it floors at `parameter_set.release`. The floor is the family's measured count with it (32).
            floor = 32,
            permissions =
                setOf(
                    Permission.PIPELINE_VERSION_MANAGE,
                    Permission.PIPELINE_DELETE,
                    Permission.PIPELINE_RELEASE,
                    Permission.PIPELINE_SWITCH_VERSION,
                    Permission.TEMPLATE_VERSION_MANAGE,
                    Permission.TEMPLATE_DELETE,
                    Permission.TEMPLATE_RELEASE,
                    Permission.DASHBOARD_VERSION_MANAGE,
                    Permission.DASHBOARD_DELETE,
                    Permission.DASHBOARD_RELEASE,
                    Permission.DASHBOARD_SWITCH_VERSION,
                    Permission.VISUALIZATION_VERSION_MANAGE,
                    Permission.VISUALIZATION_DELETE,
                    Permission.VISUALIZATION_RELEASE,
                    Permission.VISUALIZATION_SWITCH_VERSION,
                    Permission.ENDPOINT_PUBLISH,
                    Permission.ENDPOINT_RELEASE,
                    Permission.ENDPOINT_VERSION_MANAGE,
                    Permission.PARAMETER_SET_RELEASE,
                ),
            matches = { path -> path.contains("/lifecycle/") },
        ),

        /**
         * #348 — the OLD editor route's floor is the read it is now: a compatibility REDIRECT
         * into the canonical `/pipelines/{id}` read page (workspace spec §3.2), so the family
         * admits [Permission.PIPELINE_READ] and nothing higher — the promoter walks through it
         * to the released content exactly as the canonical route admits. 122's execute floor
         * described the page the route USED to serve; that page is gone, and auth.md §7.6's
         * rows moved with this family in the same commit.
         */
        PIPELINE_EDITOR(
            floor = 1,
            permissions = setOf(Permission.PIPELINE_READ),
            matches = { path -> path == "/pipelines/{id}/editor" },
        ),

        /** #1237 — voluntary own authenticator replacement: session-only, all 5 member roles, never a key. */
        MFA_SELF(
            floor = 1,
            permissions = setOf(Permission.AUTH_FACTOR_OWN),
            matches = { path -> path == "/auth/mfa/replace" },
        ),

        /** The self verbs' reads — and, since #215, the settings pages that serve them (every role's rows). */
        SELF(
            floor = 5,
            permissions = setOf(Permission.PROFILE_READ, Permission.PROFILE_PASSWORD, Permission.MCP_KEY_OWN),
            matches = { path ->
                path == "/api/v1/auth/me" || path.startsWith("/api/v1/auth/api-keys") ||
                    path.startsWith("/partials/mcp-key") || path == "/settings" || path.startsWith("/settings/") ||
                    path == "/avatar" // #197 — the signed-in principal's own picture
            },
        ),

        /** Keys v2 (A15): the Keys page is EVERY signed-in person's — the mcp_key.own row. */
        API_KEYS(
            floor = 1,
            permissions = setOf(Permission.MCP_KEY_OWN),
            matches = { path -> path == "/api-keys" },
        ),

        /** The promotion RECEIVER's inventory read — the server-key route family (§7.7); its row is the second gate. */
        PROMOTION_RECEIVER(
            floor = 1,
            permissions = setOf(Permission.PROMOTION_INVENTORY_READ),
            matches = { path -> path.startsWith("/api/v1/promotion/") },
        ),

        /** The published-endpoint serve: `read` is the floor, the binding is the gate (§7.7). */
        PUBLISHED_ENDPOINT(
            floor = 1,
            permissions = setOf(Permission.ENDPOINT_SERVE),
            matches = { path -> path.startsWith("/api/{") },
        ),

        /** #194 lane D: the parameter sets — an every-role read (the lens aside, one row shape). #374 added the
         * three pages (catalog, workspace, tree partial): the family's reads, never an evaluate declaration. #376
         * added the History tab's two partials (the list and the record detail) — reads of the set, §11.2. #556
         * added the family's overview page (/overview/parameter-sets), a read of the family's inventory. */
        PARAMETER_SETS(
            floor = 10,
            permissions = setOf(Permission.PARAMETER_SET_READ),
            matches = { path ->
                path.startsWith("/api/v1/parameter-sets") ||
                    path == "/overview/parameter-sets" ||
                    path == "/parameter-sets" ||
                    path.startsWith("/parameter-sets/") ||
                    path.startsWith("/partials/parameter-sets/")
            },
        ),

        /** #10 L1b: the visualizations — an every-role read (the lens aside); the family's six API GET handlers (L1c's
         * export joined), and #399's two pages and eight partials (the sidebar tree, the catalog's swap root, the five
         * workspace tabs and the run detail), and #556's overview page. The public capability preview is not a reader. */
        VISUALIZATIONS(
            floor = 17,
            permissions = setOf(Permission.VISUALIZATION_READ),
            matches = { path ->
                path.startsWith("/api/v1/visualizations") ||
                    path == "/overview/visualizations" ||
                    path == "/visualizations" ||
                    path.startsWith("/visualizations/") ||
                    path == "/partials/visualizations" ||
                    path.startsWith("/partials/visualizations/")
            },
        ),

        /**
         * #10 L2: the dashboard RUNTIME's three GETs — the configuration and the caller's refresh list and read — floor
         * `dashboard.execute` (D50), not `dashboard.read`: reading a runtime configuration is the act of running the
         * dashboard. L3b's events-pane partial (/partials/dashboards/{id}/refreshes) is the SAME rows through the page,
         * so it floors here too — the page that embeds it stays on [DASHBOARDS]. AHEAD of [DASHBOARDS] because the first
         * match wins and both start with the same prefix.
         */
        DASHBOARD_RUNTIME(
            floor = 4,
            permissions = setOf(Permission.DASHBOARD_EXECUTE),
            matches = { path ->
                (
                    path.startsWith("/api/v1/dashboards/") &&
                        (path.contains("/runtime/") || path.endsWith("/refreshes") || path.contains("/refreshes/"))
                ) ||
                    (path.startsWith("/partials/dashboards/") && path.contains("/refreshes"))
            },
        ),

        /** #10 L1b the API family (six GET handlers, L1c's export joined), L3b the three pages, #369 the preview,
         * #400 the catalog and the Overview/Versions tabs, #556 the family overview page: the dashboards — the same
         * row shape; the family's reads. */
        DASHBOARDS(
            floor = 14,
            permissions = setOf(Permission.DASHBOARD_READ),
            matches = { path ->
                path.startsWith("/api/v1/dashboards") ||
                    path == "/overview/dashboards" ||
                    path == "/dashboards" ||
                    path.startsWith("/dashboards/") ||
                    path == "/partials/dashboards" ||
                    (path.startsWith("/partials/dashboards/") && !path.endsWith("/keys"))
            },
        ),

        /** #400 — the workspace's Keys tab: `dashboard.key.bind` is the lowest row whose cells
         * match the tab's visibility (workspace admin and super admin only), so the partial is
         * its own family and can never drift into an every-role read. */
        DASHBOARD_KEYS(
            floor = 1,
            permissions = setOf(Permission.DASHBOARD_KEY_BIND),
            matches = { path -> path.startsWith("/partials/dashboards/") && path.endsWith("/keys") },
        ),

        /**
         * Everything else a signed-in person reads: the every-role reads (the lens aside, one row shape). #556's
         * Pipelines and Templates overview pages land here, under their family's read.
         */
        RESOURCES(
            floor = 42,
            permissions =
                setOf(
                    Permission.PIPELINE_READ,
                    Permission.TEMPLATE_READ,
                    Permission.DATASOURCE_READ,
                    Permission.ENDPOINT_READ,
                    Permission.SEMANTIC_READ,
                    // #9 (R8): every member reads schedules, the promoter through the lens — the same row shape.
                    Permission.SCHEDULE_READ,
                ),
            matches = { true },
        ),
    }

    private fun familyOf(path: String): Family = Family.entries.first { it.matches(path) }
}
