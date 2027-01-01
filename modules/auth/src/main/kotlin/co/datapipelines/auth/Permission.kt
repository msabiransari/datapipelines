package co.datapipelines.auth

/**
 * The permission CATALOG (#215; the permissions and keys record,
 * `docs/superpowers/specs/2026-09-23-permissions-and-keys-design.md` §2, ratified 2026-09-23):
 * one `<functionality>.<permission>` per piece of functionality a
 * person can take separately (PK1). Every REST handler, UI route and MCP tool declares exactly
 * ONE of these, and code asks whether a principal HOLDS one — it never compares role names.
 *
 * The wire form ([wire], `pipeline.read`) is what auth.md §7.6's catalog table, the refusal's
 * `required` detail and the audit carry; the constant name is its code spelling. Which roles
 * hold a permission is NOT written here: [RolePermissions] is the one role table, and [roles]
 * and [satisfiedBy] are derived from it, so a permission cannot carry a role list that
 * disagrees with the table.
 *
 * Granularity rule (record §2): two permissions stay separate even while every role holds
 * both (`pipeline.create`, `pipeline.import`), so a later ruling can split them without
 * touching a handler. Declaration order is the record's §2 order and auth.md §7.6's row order.
 */
enum class Permission(
    /** The `<functionality>.<permission>` token — auth.md §7.6's first column. */
    val wire: String,
) {
    // §2.1 — pipelines and templates
    PIPELINE_READ("pipeline.read"),
    PIPELINE_CREATE("pipeline.create"),
    PIPELINE_UPDATE("pipeline.update"),
    PIPELINE_VERSION_MANAGE("pipeline.version.manage"),
    PIPELINE_DELETE("pipeline.delete"),
    PIPELINE_IMPORT("pipeline.import"),
    PIPELINE_RELEASE("pipeline.release"),
    PIPELINE_SWITCH_VERSION("pipeline.switch_version"),
    PIPELINE_EXECUTE("pipeline.execute"),
    PIPELINE_RUN_CHECKS("pipeline.run_checks"),
    PIPELINE_EXECUTE_NODE("pipeline.execute_node"),
    TEMPLATE_READ("template.read"),
    TEMPLATE_CREATE("template.create"),
    TEMPLATE_UPDATE("template.update"),
    TEMPLATE_VERSION_MANAGE("template.version.manage"),
    TEMPLATE_DELETE("template.delete"),
    TEMPLATE_IMPORT("template.import"),
    TEMPLATE_RENDER("template.render"),
    TEMPLATE_EVALUATE("template.evaluate"),
    TEMPLATE_RELEASE("template.release"),
    TEMPLATE_SWITCH_VERSION("template.switch_version"),

    // #194 lane D — the parameter engine (the record's §9.3; the `template.*` rows are the
    // mould). `parameter_set.read` is an every-role read (the promoter through the lens) and
    // `parameter_set.evaluate` a VIEWER row: the evaluate fan-out's callers include every
    // viewer (C24) — it runs SQL on the datasources a viewer can already read through.
    PARAMETER_SET_READ("parameter_set.read"),
    PARAMETER_SET_CREATE("parameter_set.create"),
    PARAMETER_SET_UPDATE("parameter_set.update"),
    PARAMETER_SET_VERSION_MANAGE("parameter_set.version.manage"),
    PARAMETER_SET_DELETE("parameter_set.delete"),
    PARAMETER_SET_IMPORT("parameter_set.import"),
    PARAMETER_SET_RELEASE("parameter_set.release"),
    PARAMETER_SET_SWITCH_VERSION("parameter_set.switch_version"),
    PARAMETER_SET_EVALUATE("parameter_set.evaluate"),

    // #10 dashboards (the implementation spec's §5; L1b) — the two artifact families' lifecycle rows, the
    // parameter-set rows' shape. `*_IMPORT` landed with L1c's import routes (between DELETE and RELEASE),
    // `DASHBOARD_EXECUTE` with L2's runtime; `DASHBOARD_KEY_BIND` landed with L5's binding routes — a row
    // nothing claims fails MatrixRowReachabilityTest, so none is declared ahead of its surface.
    PAGE_READ("page.read"),
    SHAPE_READ("shape.read"),
    PAGE_EDIT("page.edit"),
    SHAPE_EDIT("shape.edit"),
    PAGE_PREVIEW("page.preview"),
    CONTENT_READ("content.read"),
    CONTENT_EDIT("content.edit"),
    CONTENT_PUBLISH("content.publish"),
    PAGE_RELEASE("page.release"),
    SHAPE_RELEASE("shape.release"),
    SITE_MANAGE("site.manage"),
    VISUALIZATION_READ("visualization.read"),
    VISUALIZATION_CREATE("visualization.create"),
    VISUALIZATION_UPDATE("visualization.update"),
    VISUALIZATION_VERSION_MANAGE("visualization.version.manage"),
    VISUALIZATION_DELETE("visualization.delete"),

    // #10 L1c — the transfer (rest-api §22). Workspace admin and super admin ONLY (the owner's ruling, the
    // `api_key.bind` cells): the import verb lands RELEASED content with no evidence run, so an author never
    // holds it on an authoring deployment — the promotion receiver lands promoted artifacts through the WIRE.
    VISUALIZATION_IMPORT("visualization.import"),
    VISUALIZATION_RELEASE("visualization.release"),
    VISUALIZATION_SWITCH_VERSION("visualization.switch_version"),
    DASHBOARD_READ("dashboard.read"),
    DASHBOARD_CREATE("dashboard.create"),
    DASHBOARD_UPDATE("dashboard.update"),
    DASHBOARD_VERSION_MANAGE("dashboard.version.manage"),
    DASHBOARD_DELETE("dashboard.delete"),
    DASHBOARD_IMPORT("dashboard.import"),
    DASHBOARD_RELEASE("dashboard.release"),
    DASHBOARD_SWITCH_VERSION("dashboard.switch_version"),

    // #10 L2 — the RUNTIME: read a dashboard's configuration, evaluate its parameters, refresh it (the SSE stream),
    // abort and list its own refreshes. ONE row, D50: it authorizes the delegated act, so the refresh's sources
    // run without consulting the caller's `pipeline.execute`, `parameter_set.evaluate` or `template.evaluate`.
    DASHBOARD_EXECUTE("dashboard.execute"),
    DASHBOARD_VIEW_AS("dashboard.view_as"),

    // #10 L5 — bind a `dashboard` key to dashboard folders (the `api_key.bind` twin; the workspace-admin cells).
    // Landed with its surface: POST/DELETE /api/v1/dashboards/bindings and the Keys page's dashboard-bindings partial.
    DASHBOARD_KEY_BIND("dashboard.key.bind"),

    // §2.2 — executions. The two `_all` rows have no surface of their own: they lift "own"
    // (D11) where a read or cancel path asks for them.
    EXECUTION_READ("execution.read"),
    EXECUTION_RESULT_READ("execution.result.read"),
    EXECUTION_READ_ALL("execution.read_all"),
    EXECUTION_CANCEL("execution.cancel"),
    EXECUTION_CANCEL_ALL("execution.cancel_all"),

    // #1043 (published-mutation-apis §6, §7 "Runtime capture") — the workspace administrator's temporary capture of a
    // published mutation's declared transformer outputs: open, list and stop a capture window on a route, and inspect
    // the private captured details by execution id. Interactive sessions only (RolePermissions.SESSION_ONLY): no key
    // kind or key role holds either, an administrator-role `mcp` key included. Neither grants execution, datasource or
    // ordinary history access.
    EXECUTION_CAPTURE_MANAGE("execution.capture.manage"),
    EXECUTION_CAPTURE_READ("execution.capture.read"),

    // Schedules (#9, scheduler design revision §4, R8, L2). Pause, resume and unblock share one
    // permission (operational controls); Run now is its own (L2, the granularity rule).
    SCHEDULE_READ("schedule.read"),
    SCHEDULE_CREATE("schedule.create"),
    SCHEDULE_UPDATE("schedule.update"),
    SCHEDULE_PAUSE("schedule.pause"),
    SCHEDULE_DELETE("schedule.delete"),
    SCHEDULE_RUN("schedule.run"),

    // §2.3 — datasources and the lake catalog
    DATASOURCE_READ("datasource.read"),
    DATASOURCE_INTROSPECT("datasource.introspect"),
    DATASOURCE_TEST("datasource.test"),
    DATASOURCE_PREVIEW_ROWS("datasource.preview_rows"),
    DATASOURCE_SQL_PROBE("datasource.sql_probe"),
    DATASOURCE_MANAGE("datasource.manage"),
    DATASOURCE_GRANT("datasource.grant"),
    LAKE_TABLE_MANAGE("lake_table.manage"),
    LAKE_APPEND("lake.append"),

    /**
     * #957 — run a managed table's maintenance (the maintenance worker's service check; no route). System only
     * ([RolePermissions.SYSTEM_ONLY]): no member role, no key role and no super admin holds it.
     */
    LAKE_MAINTAIN("lake.maintain"),

    // §2.4 — published endpoints, semantics, reference
    ENDPOINT_READ("endpoint.read"),
    ENDPOINT_PUBLISH("endpoint.publish"),
    ENDPOINT_UNPUBLISH("endpoint.unpublish"),

    /** #786 — release an API draft version through the shared planner (cells copied from `pipeline.release`). */
    ENDPOINT_RELEASE("endpoint.release"),

    /**
     * #786 — an API's version lifecycle: discard the draft, discard/restore/purge a version, and the explicit current
     * switch (record §24 assigns lifecycle management here and proposes no third constant; cells copied from
     * `template.version.manage`).
     */
    ENDPOINT_VERSION_MANAGE("endpoint.version.manage"),
    ENDPOINT_SERVE("endpoint.serve"),
    SEMANTIC_READ("semantic.read"),
    SEMANTIC_RECORD("semantic.record"),
    SEMANTIC_RETIRE("semantic.retire"),
    CALCULATOR_READ("calculator.read"),
    DOCS_READ("docs.read"),

    // §2.5 — promotion. The two receiving rows are FENCED ([RolePermissions.FENCED]).
    PROMOTION_READ("promotion.read"),
    PROMOTION_PROMOTE("promotion.promote"),
    PROMOTION_INVENTORY_READ("promotion.inventory.read"),
    PROMOTION_PUSH("promotion.push"),

    // §2.6 — keys, workspaces, users, profile
    MCP_KEY_OWN("mcp_key.own"),
    MCP_KEY_CREATE("mcp_key.create"),
    MCP_KEY_REVOKE_OWN("mcp_key.revoke_own"),
    API_KEY_READ("api_key.read"),
    API_KEY_CREATE("api_key.create"),
    API_KEY_REVOKE("api_key.revoke"),
    API_KEY_BIND("api_key.bind"),
    SERVER_KEY_CREATE("server_key.create"),
    SERVER_KEY_REVOKE("server_key.revoke"),
    WORKSPACE_SWITCH("workspace.switch"),
    WORKSPACE_READ("workspace.read"),
    WORKSPACE_UPDATE("workspace.update"),
    WORKSPACE_MEMBERS_MANAGE("workspace.members.manage"),
    WORKSPACE_CREATE("workspace.create"),
    WORKSPACE_LIFECYCLE("workspace.lifecycle"),
    USER_MANAGE("user.manage"),
    USER_IDENTITY_RESET("user.identity_reset"),
    PROFILE_READ("profile.read"),
    PROFILE_PREFERENCE("profile.preference"),
    PROFILE_PASSWORD("profile.password"),

    // #1237 (dp-auth §8) — management member authenticator self-replacement and super-admin assisted recovery.
    // Both are interactive session-only (`RolePermissions.SESSION_ONLY`); recovery is also an INSTANCE permission.
    AUTH_FACTOR_OWN("auth.factor.own"),
    AUTH_FACTOR_RECOVER("auth.factor.recover"),

    // #1293 (dp-auth-phase-2 A01b) — shared identity provider registry (System super-admin, session-only, instance)
    // and explicit Business-only administration markers (`RolePermissions.BUSINESS_ONLY`, denied to all System roles,
    // super admins, system actors, and every key role).
    AUTH_PROVIDERS_MANAGE("auth.providers.manage"),
    BUSINESS_AUTH_ADMIN("business.auth.admin"),
    BUSINESS_PROVIDERS_CONFIGURE("business.providers.configure"),
    BUSINESS_CLIENTS_MANAGE("business.clients.manage"),
    BUSINESS_SERVICES_MANAGE("business.services.manage"),
    BUSINESS_PRINCIPALS_MANAGE("business.principals.manage"),
    BUSINESS_TENANTS_MANAGE("business.tenants.manage"),

    // #1365 (dp-configuration §8) — the installation's managed settings: catalog, values, status, preview, save and
    // history. A live System super admin with current MFA, interactive session only and with no workspace needed
    // (`RolePermissions.SESSION_ONLY`, `RolePermissions.INSTANCE`).
    CONFIGURATION_MANAGE("configuration.manage"),
    ;

    /** The workspace roles holding this permission — [RolePermissions]' column read as a row. A super admin is not a role (D7). */
    val roles: Set<WorkspaceRole> get() = RolePermissions.rolesHolding(this)

    /**
     * True when a member holding [role] — or a super admin — holds this permission; the one
     * question [WorkspaceContext.permits] and the principal's predicates ask. A null [role] is
     * "no membership": only the super admin flag can answer yes then.
     */
    fun satisfiedBy(
        role: WorkspaceRole?,
        superAdmin: Boolean,
    ): Boolean = RolePermissions.holds(role, superAdmin, this)

    companion object {
        /** Parses a wire token (`pipeline.read`). Throws on an unknown token — a permission that does not exist is a defect. */
        fun fromWire(token: String): Permission =
            entries.firstOrNull { it.wire == token } ?: throw IllegalArgumentException("Unknown permission: $token")
    }
}
