package co.datapipelines.auth.business

/** Shared predicates for the complete human tenant interval set. Callers supply only fixed SQL column expressions. */
internal object BusinessTenantAssignmentSql {
    fun conflict(
        principal: String,
        tenant: String,
    ): String = "(${held(principal, tenant)} OR ${overlapping(principal, tenant)})"

    fun held(
        principal: String,
        tenant: String,
    ): String =
        """
        (EXISTS (
            SELECT 1 FROM business_auth.assignment_hold_members hm
             WHERE hm.principal_id = $principal AND hm.tenant_id = $tenant
        ) OR EXISTS (
            SELECT 1 FROM business_auth.assignments ha
             WHERE ${pair("ha", principal, tenant)} AND ha.hold_assignment_id IS NOT NULL
        ))
        """

    fun overlapping(
        principal: String,
        tenant: String,
    ): String =
        """
        EXISTS (
            SELECT 1 FROM business_auth.assignments x
            JOIN business_auth.assignments y ON ${pair("y", "x.principal_id", "x.tenant_id")}
             AND y.id > x.id AND y.status = 'ACTIVE' AND ${interval("x")} && ${interval("y")}
            WHERE ${pair("x", principal, tenant)} AND x.status = 'ACTIVE'
        )
        """

    fun pair(
        alias: String,
        principal: String,
        tenant: String,
    ): String =
        "$alias.principal_id = $principal AND $alias.tenant_id = $tenant AND $alias.principal_kind = 'human' AND $alias.scope = 'tenant'"

    fun interval(alias: String): String = "tstzrange($alias.valid_from, $alias.valid_until, '[)')"
}
