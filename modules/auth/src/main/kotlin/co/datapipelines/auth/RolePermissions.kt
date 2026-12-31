package co.datapipelines.auth

import co.datapipelines.auth.Permission.API_KEY_BIND
import co.datapipelines.auth.Permission.API_KEY_CREATE
import co.datapipelines.auth.Permission.API_KEY_READ
import co.datapipelines.auth.Permission.API_KEY_REVOKE
import co.datapipelines.auth.Permission.AUTH_FACTOR_OWN
import co.datapipelines.auth.Permission.AUTH_FACTOR_RECOVER
import co.datapipelines.auth.Permission.AUTH_PROVIDERS_MANAGE
import co.datapipelines.auth.Permission.BUSINESS_AUTH_ADMIN
import co.datapipelines.auth.Permission.BUSINESS_CLIENTS_MANAGE
import co.datapipelines.auth.Permission.BUSINESS_PRINCIPALS_MANAGE
import co.datapipelines.auth.Permission.BUSINESS_PROVIDERS_CONFIGURE
import co.datapipelines.auth.Permission.BUSINESS_SERVICES_MANAGE
import co.datapipelines.auth.Permission.BUSINESS_TENANTS_MANAGE
import co.datapipelines.auth.Permission.CALCULATOR_READ
import co.datapipelines.auth.Permission.CONFIGURATION_MANAGE
import co.datapipelines.auth.Permission.CONTENT_EDIT
import co.datapipelines.auth.Permission.CONTENT_PUBLISH
import co.datapipelines.auth.Permission.CONTENT_READ
import co.datapipelines.auth.Permission.DASHBOARD_CREATE
import co.datapipelines.auth.Permission.DASHBOARD_DELETE
import co.datapipelines.auth.Permission.DASHBOARD_EXECUTE
import co.datapipelines.auth.Permission.DASHBOARD_IMPORT
import co.datapipelines.auth.Permission.DASHBOARD_KEY_BIND
import co.datapipelines.auth.Permission.DASHBOARD_READ
import co.datapipelines.auth.Permission.DASHBOARD_RELEASE
import co.datapipelines.auth.Permission.DASHBOARD_SWITCH_VERSION
import co.datapipelines.auth.Permission.DASHBOARD_UPDATE
import co.datapipelines.auth.Permission.DASHBOARD_VERSION_MANAGE
import co.datapipelines.auth.Permission.DASHBOARD_VIEW_AS
import co.datapipelines.auth.Permission.DATASOURCE_GRANT
import co.datapipelines.auth.Permission.DATASOURCE_INTROSPECT
import co.datapipelines.auth.Permission.DATASOURCE_MANAGE
import co.datapipelines.auth.Permission.DATASOURCE_PREVIEW_ROWS
import co.datapipelines.auth.Permission.DATASOURCE_READ
import co.datapipelines.auth.Permission.DATASOURCE_SQL_PROBE
import co.datapipelines.auth.Permission.DATASOURCE_TEST
import co.datapipelines.auth.Permission.DOCS_READ
import co.datapipelines.auth.Permission.ENDPOINT_PUBLISH
import co.datapipelines.auth.Permission.ENDPOINT_READ
import co.datapipelines.auth.Permission.ENDPOINT_RELEASE
import co.datapipelines.auth.Permission.ENDPOINT_SERVE
import co.datapipelines.auth.Permission.ENDPOINT_UNPUBLISH
import co.datapipelines.auth.Permission.ENDPOINT_VERSION_MANAGE
import co.datapipelines.auth.Permission.EXECUTION_CANCEL
import co.datapipelines.auth.Permission.EXECUTION_CANCEL_ALL
import co.datapipelines.auth.Permission.EXECUTION_CAPTURE_MANAGE
import co.datapipelines.auth.Permission.EXECUTION_CAPTURE_READ
import co.datapipelines.auth.Permission.EXECUTION_READ
import co.datapipelines.auth.Permission.EXECUTION_READ_ALL
import co.datapipelines.auth.Permission.EXECUTION_RESULT_READ
import co.datapipelines.auth.Permission.LAKE_APPEND
import co.datapipelines.auth.Permission.LAKE_MAINTAIN
import co.datapipelines.auth.Permission.LAKE_TABLE_MANAGE
import co.datapipelines.auth.Permission.MCP_KEY_CREATE
import co.datapipelines.auth.Permission.MCP_KEY_OWN
import co.datapipelines.auth.Permission.MCP_KEY_REVOKE_OWN
import co.datapipelines.auth.Permission.PAGE_EDIT
import co.datapipelines.auth.Permission.PAGE_PREVIEW
import co.datapipelines.auth.Permission.PAGE_READ
import co.datapipelines.auth.Permission.PAGE_RELEASE
import co.datapipelines.auth.Permission.PARAMETER_SET_CREATE
import co.datapipelines.auth.Permission.PARAMETER_SET_DELETE
import co.datapipelines.auth.Permission.PARAMETER_SET_EVALUATE
import co.datapipelines.auth.Permission.PARAMETER_SET_IMPORT
import co.datapipelines.auth.Permission.PARAMETER_SET_READ
import co.datapipelines.auth.Permission.PARAMETER_SET_RELEASE
import co.datapipelines.auth.Permission.PARAMETER_SET_SWITCH_VERSION
import co.datapipelines.auth.Permission.PARAMETER_SET_UPDATE
import co.datapipelines.auth.Permission.PARAMETER_SET_VERSION_MANAGE
import co.datapipelines.auth.Permission.PIPELINE_CREATE
import co.datapipelines.auth.Permission.PIPELINE_DELETE
import co.datapipelines.auth.Permission.PIPELINE_EXECUTE
import co.datapipelines.auth.Permission.PIPELINE_EXECUTE_NODE
import co.datapipelines.auth.Permission.PIPELINE_IMPORT
import co.datapipelines.auth.Permission.PIPELINE_READ
import co.datapipelines.auth.Permission.PIPELINE_RELEASE
import co.datapipelines.auth.Permission.PIPELINE_RUN_CHECKS
import co.datapipelines.auth.Permission.PIPELINE_SWITCH_VERSION
import co.datapipelines.auth.Permission.PIPELINE_UPDATE
import co.datapipelines.auth.Permission.PIPELINE_VERSION_MANAGE
import co.datapipelines.auth.Permission.PROFILE_PASSWORD
import co.datapipelines.auth.Permission.PROFILE_PREFERENCE
import co.datapipelines.auth.Permission.PROFILE_READ
import co.datapipelines.auth.Permission.PROMOTION_INVENTORY_READ
import co.datapipelines.auth.Permission.PROMOTION_PROMOTE
import co.datapipelines.auth.Permission.PROMOTION_PUSH
import co.datapipelines.auth.Permission.PROMOTION_READ
import co.datapipelines.auth.Permission.SCHEDULE_CREATE
import co.datapipelines.auth.Permission.SCHEDULE_DELETE
import co.datapipelines.auth.Permission.SCHEDULE_PAUSE
import co.datapipelines.auth.Permission.SCHEDULE_READ
import co.datapipelines.auth.Permission.SCHEDULE_RUN
import co.datapipelines.auth.Permission.SCHEDULE_UPDATE
import co.datapipelines.auth.Permission.SEMANTIC_READ
import co.datapipelines.auth.Permission.SEMANTIC_RECORD
import co.datapipelines.auth.Permission.SEMANTIC_RETIRE
import co.datapipelines.auth.Permission.SERVER_KEY_CREATE
import co.datapipelines.auth.Permission.SERVER_KEY_REVOKE
import co.datapipelines.auth.Permission.SHAPE_EDIT
import co.datapipelines.auth.Permission.SHAPE_READ
import co.datapipelines.auth.Permission.SHAPE_RELEASE
import co.datapipelines.auth.Permission.SITE_MANAGE
import co.datapipelines.auth.Permission.TEMPLATE_CREATE
import co.datapipelines.auth.Permission.TEMPLATE_DELETE
import co.datapipelines.auth.Permission.TEMPLATE_EVALUATE
import co.datapipelines.auth.Permission.TEMPLATE_IMPORT
import co.datapipelines.auth.Permission.TEMPLATE_READ
import co.datapipelines.auth.Permission.TEMPLATE_RELEASE
import co.datapipelines.auth.Permission.TEMPLATE_RENDER
import co.datapipelines.auth.Permission.TEMPLATE_SWITCH_VERSION
import co.datapipelines.auth.Permission.TEMPLATE_UPDATE
import co.datapipelines.auth.Permission.TEMPLATE_VERSION_MANAGE
import co.datapipelines.auth.Permission.USER_IDENTITY_RESET
import co.datapipelines.auth.Permission.USER_MANAGE
import co.datapipelines.auth.Permission.VISUALIZATION_CREATE
import co.datapipelines.auth.Permission.VISUALIZATION_DELETE
import co.datapipelines.auth.Permission.VISUALIZATION_IMPORT
import co.datapipelines.auth.Permission.VISUALIZATION_READ
import co.datapipelines.auth.Permission.VISUALIZATION_RELEASE
import co.datapipelines.auth.Permission.VISUALIZATION_SWITCH_VERSION
import co.datapipelines.auth.Permission.VISUALIZATION_UPDATE
import co.datapipelines.auth.Permission.VISUALIZATION_VERSION_MANAGE
import co.datapipelines.auth.Permission.WORKSPACE_CREATE
import co.datapipelines.auth.Permission.WORKSPACE_LIFECYCLE
import co.datapipelines.auth.Permission.WORKSPACE_MEMBERS_MANAGE
import co.datapipelines.auth.Permission.WORKSPACE_READ
import co.datapipelines.auth.Permission.WORKSPACE_SWITCH
import co.datapipelines.auth.Permission.WORKSPACE_UPDATE

/**
 * **The** role table (#215, record §2): which [Permission]s each [WorkspaceRole] holds — auth.md
 * §7.6's catalog read column by column. The ONLY place in main code a role is related to what
 * it may do: [Permission.roles] and [Permission.satisfiedBy] are derived from here, and
 * `ScopeMatrixSpecDriftTest` compares every column with the doc's, in both directions.
 *
 * The roles are not a chain, so each column is written out rather than built from another:
 * the promoter reads and promotes but executes nothing (D5), the author releases but does not
 * promote (D8). A super admin is not a role (D7, `users.is_admin`): it holds [SUPER_ADMIN] —
 * every permission but the two [FENCED] ones — in every workspace.
 *
 * The KEY roles (#215 slice (b), widened by keys v2 — record §3.2, A13/A14/B1) are columns of the
 * same table: [of] a [KeyRole]. The three MEMBER key roles (`author`, `promoter`, `workspace_admin`
 * — what an `mcp` key carries) read the SAME columns the member roles hold; the two transport
 * roles (`api_caller`, `promotion_receiver`) are key-only. A key role never includes an instance
 * permission and never the member-only administration verbs beyond its column's reach —
 * `ScopeMatrixSpecDriftTest` compares the columns with auth.md §7.6, and `RoleMatrixTest`
 * pins that no key role reaches [INSTANCE].
 */
object RolePermissions {
    /** Reads, runs, reads and cancels its OWN executions, tests a connection (D3). Changes nothing. */
    private val VIEWER: Set<Permission> =
        setOf(
            PIPELINE_READ,
            PIPELINE_EXECUTE,
            PIPELINE_RUN_CHECKS,
            TEMPLATE_READ,
            // #194 lane D: reads and evaluate are every role's (the record's §9.3; the evaluate
            // fan-out's callers include every viewer — C24). The promoter's read is LENSED (the
            // lens is a value on the read surface, never a row here).
            PARAMETER_SET_READ,
            PARAMETER_SET_EVALUATE,
            // #10 L1b: every role reads visualizations and dashboards (the parameter-set read row's cells); the
            // promoter's read is LENSED — a value on the read surface, never a row here.
            PAGE_READ,
            SHAPE_READ,
            VISUALIZATION_READ,
            DASHBOARD_READ,
            // #10 L2 (D50): refreshing a dashboard is the viewer's — the row authorizes the delegated act, and the
            // author and the workspace admin inherit it. The promoter's is LENSED, like her read.
            DASHBOARD_EXECUTE,
            EXECUTION_READ,
            EXECUTION_RESULT_READ,
            EXECUTION_CANCEL,
            // #9 R8: every member reads schedules — list, detail, upcoming, runs and their trail.
            SCHEDULE_READ,
            DATASOURCE_READ,
            DATASOURCE_INTROSPECT,
            DATASOURCE_TEST,
            ENDPOINT_READ,
            ENDPOINT_SERVE,
            SEMANTIC_READ,
            CALCULATOR_READ,
            DOCS_READ,
            MCP_KEY_OWN,
            WORKSPACE_SWITCH,
            PROFILE_READ,
            PROFILE_PREFERENCE,
            PROFILE_PASSWORD,
            // #1237: every member role may replace their own authenticator (SESSION_ONLY; all key roles denied).
            AUTH_FACTOR_OWN,
        )

    /** The viewer's column + authoring, release, switch, endpoints, lake tables, facts, row-data probes, promotion page (D4, D8). */
    private val AUTHOR: Set<Permission> =
        VIEWER +
            setOf(
                PIPELINE_CREATE,
                PIPELINE_UPDATE,
                PIPELINE_VERSION_MANAGE,
                PIPELINE_DELETE,
                PIPELINE_IMPORT,
                PIPELINE_RELEASE,
                PIPELINE_SWITCH_VERSION,
                PIPELINE_EXECUTE_NODE,
                TEMPLATE_CREATE,
                TEMPLATE_UPDATE,
                TEMPLATE_VERSION_MANAGE,
                TEMPLATE_DELETE,
                TEMPLATE_IMPORT,
                TEMPLATE_RENDER,
                TEMPLATE_EVALUATE,
                TEMPLATE_RELEASE,
                TEMPLATE_SWITCH_VERSION,
                // #194 lane D: authoring a parameter set is the author's, exactly as templates'.
                PARAMETER_SET_CREATE,
                PARAMETER_SET_UPDATE,
                PARAMETER_SET_VERSION_MANAGE,
                PARAMETER_SET_DELETE,
                PARAMETER_SET_IMPORT,
                PARAMETER_SET_RELEASE,
                PARAMETER_SET_SWITCH_VERSION,
                // #1354 (DP Pages P8): authoring, live preview, editorial content and design lifecycle.
                PAGE_EDIT,
                SHAPE_EDIT,
                PAGE_PREVIEW,
                CONTENT_READ,
                CONTENT_EDIT,
                CONTENT_PUBLISH,
                PAGE_RELEASE,
                SHAPE_RELEASE,
                // #10 L1b: authoring visualizations and dashboards is the author's, exactly as parameter sets'
                // (validate is `dashboard.update` — an authoring verb, owner ruling 2026-09-29).
                VISUALIZATION_CREATE,
                VISUALIZATION_UPDATE,
                VISUALIZATION_VERSION_MANAGE,
                VISUALIZATION_DELETE,
                VISUALIZATION_RELEASE,
                VISUALIZATION_SWITCH_VERSION,
                DASHBOARD_CREATE,
                DASHBOARD_UPDATE,
                DASHBOARD_VIEW_AS,
                DASHBOARD_VERSION_MANAGE,
                DASHBOARD_DELETE,
                DASHBOARD_RELEASE,
                DASHBOARD_SWITCH_VERSION,
                DATASOURCE_PREVIEW_ROWS,
                DATASOURCE_SQL_PROBE,
                LAKE_TABLE_MANAGE,
                LAKE_APPEND,
                ENDPOINT_PUBLISH,
                ENDPOINT_UNPUBLISH,
                // #786: an API's release and its version lifecycle are the author's, exactly as a pipeline's.
                ENDPOINT_RELEASE,
                ENDPOINT_VERSION_MANAGE,
                SEMANTIC_RECORD,
                SEMANTIC_RETIRE,
                PROMOTION_READ,
                MCP_KEY_CREATE,
                MCP_KEY_REVOKE_OWN,
                // #9 R8/L2: authors manage schedules — create, edit, pause/resume/unblock, delete, Run now.
                SCHEDULE_CREATE,
                SCHEDULE_UPDATE,
                SCHEDULE_PAUSE,
                SCHEDULE_DELETE,
                SCHEDULE_RUN,
            )

    /**
     * The ops role (D5): reads (through the LENS, #178 — a value on every read, not a row here),
     * introspects, reads the promotion page and promotes. Executes no pipeline of her own, reads no executions,
     * authors and releases nothing. The one execution she holds is `dashboard.execute` (#10 L2, D50): a
     * dashboard she can read (through the lens) refreshes on her word, the sources running as the delegated act.
     */
    private val PROMOTER: Set<Permission> =
        setOf(
            PIPELINE_READ,
            TEMPLATE_READ,
            // #194 lane D: the promoter reads parameter sets through the LENS (§9.3) — released
            // sets newer than the promotion target's; the lens travels on the read.
            PARAMETER_SET_READ,
            // #10 L1b: the promoter reads dashboards and visualizations through the LENS — since #523 (R2a) each by its
            // own row: current version released and newer than the newest release the promotion target stores.
            PAGE_READ,
            SHAPE_READ,
            VISUALIZATION_READ,
            DASHBOARD_READ,
            // #10 L2: she refreshes a dashboard she can read (the lens is the same value on the runtime routes — a
            // dashboard with an unadmitted pinned pipeline is a 404), though she holds no execution.read.
            DASHBOARD_EXECUTE,
            DATASOURCE_READ,
            DATASOURCE_INTROSPECT,
            ENDPOINT_READ,
            ENDPOINT_SERVE,
            SEMANTIC_READ,
            CALCULATOR_READ,
            DOCS_READ,
            PROMOTION_READ,
            PROMOTION_PROMOTE,
            // #9 R8: the promoter reads schedules through the LENS — those whose target the lens admits.
            SCHEDULE_READ,
            MCP_KEY_OWN,
            MCP_KEY_CREATE,
            MCP_KEY_REVOKE_OWN,
            WORKSPACE_SWITCH,
            PROFILE_READ,
            PROFILE_PREFERENCE,
            PROFILE_PASSWORD,
            // #1237: every member role may replace their own authenticator (SESSION_ONLY; all key roles denied).
            AUTH_FACTOR_OWN,
        )

    /** Everything in the workspace (D6): the author's column + every execution, datasources, promotion, keys, members. */
    private val WORKSPACE_ADMIN: Set<Permission> =
        AUTHOR +
            setOf(
                EXECUTION_READ_ALL,
                EXECUTION_CANCEL_ALL,
                DATASOURCE_MANAGE,
                PROMOTION_PROMOTE,
                API_KEY_READ,
                API_KEY_CREATE,
                API_KEY_REVOKE,
                API_KEY_BIND,
                // #10 L5 — the `api_key.bind` twin: bind a `dashboard` key to dashboard folders. The same cells
                // as `api_key.bind` (the owner's ruling, the transfer rows' shape): never an author, never an
                // MCP author — the binding decides which dashboards a CREDENTIAL may serve.
                DASHBOARD_KEY_BIND,
                WORKSPACE_READ,
                WORKSPACE_UPDATE,
                WORKSPACE_MEMBERS_MANAGE,
                // #10 L1c — the transfer verbs (the owner's ruling, the `api_key.bind` cells): the import lands
                // RELEASED content with no evidence run, so the AUTHOR set must never grow it; an author's
                // deployment exports, the workspace admin imports. SUPER_ADMIN holds both automatically.
                VISUALIZATION_IMPORT,
                DASHBOARD_IMPORT,
                // #1354 (DP Pages P8): workspace site management (SESSION_ONLY, human-only).
                SITE_MANAGE,
                // #1043 — runtime capture of a published mutation: open/list/stop a window, inspect its private
                // details. SESSION_ONLY: the key-role column of the same name does not carry them.
                EXECUTION_CAPTURE_MANAGE,
                EXECUTION_CAPTURE_READ,
            )

    /**
     * An `endpoint` key (record §3.2, owner ruling 2026-09-24): serve the published paths bound to
     * it, and read the executions it started — their metadata and their result, "own" only (the
     * read paths judge ownership against the key's identity). Exactly today's endpoint key.
     */
    private val API_CALLER: Set<Permission> = setOf(ENDPOINT_SERVE, EXECUTION_READ, EXECUTION_RESULT_READ)

    /**
     * A `server` key (record §3.2, C4, B6): the promotion receiver's inventory and push — for any
     * workspace the batch names — and nothing else.
     */
    private val PROMOTION_RECEIVER: Set<Permission> = setOf(PROMOTION_INVENTORY_READ, PROMOTION_PUSH)

    /**
     * A `dashboard` key (L5, the dashboards spec §5): exactly the two dashboard rows — `dashboard.read`
     * (the LENS is its `dashboard_key_bindings` folders; unbound = unservable, R-EP2 verbatim) and
     * `dashboard.execute` — and nothing else. A transport role: the kind's confinement
     * (`ScopeInterceptor.reachableBy`) keeps both rows on the runtime routes only.
     */
    private val DASHBOARD_VIEWER: Set<Permission> = setOf(DASHBOARD_READ, DASHBOARD_EXECUTE)

    /**
     * The promotion RECEIVING rows: no MEMBER role holds them, a super admin included. Their one
     * path is the server-key route family (`PromotionServerKeyFilter`, §7.7), whose principal
     * holds them through the [KeyRole.PROMOTION_RECEIVER] column.
     */
    val FENCED: Set<Permission> = setOf(PROMOTION_INVENTORY_READ, PROMOTION_PUSH)

    /**
     * **The system identity's FIXED set** (#9 R2, scheduler design revision §4): what a schedule
     * fires with — execute a pipeline, read the pipeline version it pins, read the execution the
     * reconciler watches, and append a managed delivery — in ANY workspace, and nothing else. Not a role and not a column of
     * auth.md §7.6: no member holds it, no key carries it, the role walk never sees it. It is
     * answered through [PermissionResolver.holdsAsSystemActor] — the seam's system arm — so a
     * test context can prove a widened set is caught (`SystemActorPrincipalTest`). A later executor
     * (reports) adds its own permission here with that executor. It also carries every [SYSTEM_ONLY] permission (#957).
     */
    val SYSTEM_ACTOR: Set<Permission> = setOf(PIPELINE_EXECUTE, PIPELINE_READ, EXECUTION_READ, LAKE_APPEND, LAKE_MAINTAIN)

    /**
     * #957 D8 — the permissions only the system identity holds: no member role, no key role and no super admin. Their
     * auth.md §7.6 rows are ✗ in every cell and are not fenced (`ScopeMatrixSpecDriftTest`). A workspace-less system
     * principal (`SystemActorPrincipals.forInstance`) holds these and nothing else.
     */
    val SYSTEM_ONLY: Set<Permission> = setOf(LAKE_MAINTAIN)

    /**
     * #1043 — the permissions only an interactive SESSION may hold: a workspace admin's and a super admin's, never a key's.
     * [of] a [KeyRole] subtracts them from the member column it reads (an administrator-role `mcp` key holds neither), and
     * `ScopeMatrix` refuses them to every key principal before it asks the resolver. auth.md §7.6 marks every key-role cell
     * of their rows ✗ (`ScopeMatrixSpecDriftTest`).
     */
    val SESSION_ONLY: Set<Permission> =
        setOf(
            PAGE_READ,
            SHAPE_READ,
            PAGE_EDIT,
            SHAPE_EDIT,
            PAGE_PREVIEW,
            CONTENT_READ,
            CONTENT_EDIT,
            CONTENT_PUBLISH,
            PAGE_RELEASE,
            SHAPE_RELEASE,
            SITE_MANAGE,
            EXECUTION_CAPTURE_MANAGE,
            EXECUTION_CAPTURE_READ,
            AUTH_FACTOR_OWN,
            AUTH_FACTOR_RECOVER,
            AUTH_PROVIDERS_MANAGE,
            CONFIGURATION_MANAGE,
        )

    /**
     * #1293 (A01b) — explicit Business-only authorization markers for Business-side HTTP handlers.
     * Disjoint from [SYSTEM_ONLY], [SYSTEM_ACTOR], and [INSTANCE], and subtracted from [SUPER_ADMIN]
     * so every System member role, System super admin, system actor, and key role is denied;
     * authorization is delegated exclusively to the Business side via [BusinessRequestAuthorizer].
     */
    val BUSINESS_ONLY: Set<Permission> =
        setOf(
            BUSINESS_AUTH_ADMIN,
            BUSINESS_PROVIDERS_CONFIGURE,
            BUSINESS_CLIENTS_MANAGE,
            BUSINESS_SERVICES_MANAGE,
            BUSINESS_PRINCIPALS_MANAGE,
            BUSINESS_TENANTS_MANAGE,
        )

    /**
     * D7: a super admin holds every permission in every workspace — except the [FENCED] ones, which are nobody's, the
     * [SYSTEM_ONLY] ones, which are the system identity's alone (#957), and the [BUSINESS_ONLY] markers (#1293).
     */
    val SUPER_ADMIN: Set<Permission> = Permission.entries.toSet() - FENCED - SYSTEM_ONLY - BUSINESS_ONLY

    /**
     * The INSTANCE permissions: held by a super admin and by no workspace role, because none of
     * them reads or writes a workspace's content. A super admin holds them with no reachable
     * workspace at all (#113's empty-instance recovery) — [holds] and `ScopeMatrix.allowed`
     * both read this set. Explicit rather than computed, and pinned equal to "super admin's
     * column minus every role's" by `RoleMatrixTest`.
     */
    val INSTANCE: Set<Permission> =
        setOf(
            DATASOURCE_GRANT,
            SERVER_KEY_CREATE,
            SERVER_KEY_REVOKE,
            WORKSPACE_CREATE,
            WORKSPACE_LIFECYCLE,
            USER_MANAGE,
            USER_IDENTITY_RESET,
            AUTH_FACTOR_RECOVER,
            AUTH_PROVIDERS_MANAGE,
            CONFIGURATION_MANAGE,
        )

    /** Every permission [role] holds — one column of the table. */
    fun of(role: WorkspaceRole): Set<Permission> =
        when (role) {
            WorkspaceRole.VIEWER -> VIEWER
            WorkspaceRole.AUTHOR -> AUTHOR
            WorkspaceRole.PROMOTER -> PROMOTER
            WorkspaceRole.WORKSPACE_ADMIN -> WORKSPACE_ADMIN
        }

    /**
     * Every permission a key of [role] holds — one key-role column of the table (keys v2 B1: the union enum). A member key
     * role reads its member column minus the [SESSION_ONLY] permissions (#1043).
     */
    fun of(role: KeyRole): Set<Permission> =
        when (role) {
            KeyRole.API_CALLER -> API_CALLER
            KeyRole.PROMOTION_RECEIVER -> PROMOTION_RECEIVER
            KeyRole.DASHBOARD_VIEWER -> DASHBOARD_VIEWER
            KeyRole.AUTHOR -> AUTHOR - SESSION_ONLY
            KeyRole.PROMOTER -> PROMOTER - SESSION_ONLY
            KeyRole.WORKSPACE_ADMIN -> WORKSPACE_ADMIN - SESSION_ONLY
        }

    /**
     * The MEMBER roles an `mcp` key may carry, in dialog order — author first (keys v2 A15).
     * Viewer is never a key role (A15) and super admin is not a role at all (D7, B1).
     */
    val KEY_OFFERABLE: List<WorkspaceRole> = listOf(WorkspaceRole.AUTHOR, WorkspaceRole.PROMOTER, WorkspaceRole.WORKSPACE_ADMIN)

    /**
     * The subset rule (keys v2 A14, record O3 ruled): which key roles [creator]'s permission set
     * may mint — exactly those whose column is a SUBSET of the creator's own permissions in that
     * workspace. No ordinal ladder exists: promoter and author are not comparable, and neither
     * may mint the other; a workspace admin's column contains both, so an admin may mint any of
     * the three; a super admin holds every permission, so any role. The same predicate, applied
     * to the requested role alone, is the service's creation guard (`ApiKeyService.issue`).
     */
    fun offerable(creator: Set<Permission>): Set<WorkspaceRole> =
        KEY_OFFERABLE.filterTo(mutableSetOf()) { role -> creator.containsAll(of(role)) }

    /** The workspace roles whose column holds [permission]. */
    fun rolesHolding(permission: Permission): Set<WorkspaceRole> = WorkspaceRole.entries.filterTo(mutableSetOf()) { permission in of(it) }

    /**
     * Does a member holding [role] (null: no membership) — or a super admin — hold [permission]?
     * Asked of the installed [PermissionResolver] (security-assurance record §7.1, B4), with no
     * workspace named: the callers here judge a role, not a request's context. In production that
     * is [RolePermissionsResolver], which answers from this table.
     */
    fun holds(
        role: WorkspaceRole?,
        superAdmin: Boolean,
        permission: Permission,
    ): Boolean = PermissionResolution.resolver.holds(null, role, superAdmin, permission)
}
