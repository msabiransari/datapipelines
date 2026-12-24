package co.datapipelines.auth.business

import co.datapipelines.auth.business.BusinessTenantAssignmentSql.held
import co.datapipelines.auth.business.BusinessTenantAssignmentSql.interval
import co.datapipelines.auth.business.BusinessTenantAssignmentSql.overlapping
import co.datapipelines.auth.business.BusinessTenantAssignmentSql.pair
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** Write-side queries for a human tenant's assignments. Callers hold the installation and target principal locks. */
class BusinessTenantAssignmentRepository internal constructor(
    private val jdbc: JdbcTemplate,
) {
    /** A held pair, an overlapping active interval, or an ended predecessor without settled closure evidence. */
    fun grantRefusal(
        principalId: UUID,
        tenantId: UUID,
        from: Instant,
        until: Instant?,
    ): String? =
        jdbc.queryForObject(
            """
            WITH req AS (SELECT ?::uuid AS principal_id, ?::uuid AS tenant_id, tstzrange(?, ?, '[)') AS proposed)
            SELECT CASE
                WHEN ${held("req.principal_id", "req.tenant_id")} OR EXISTS (
                    SELECT 1 FROM business_auth.assignments a
                     WHERE ${pair("a", "req.principal_id", "req.tenant_id")} AND a.status = 'ACTIVE'
                       AND a.hold_assignment_id IS NULL AND ${interval("a")} && req.proposed
                ) THEN 'overlapping_active_assignment'
                WHEN EXISTS (
                    SELECT 1 FROM business_auth.assignments a
                     WHERE ${pair("a", "req.principal_id", "req.tenant_id")} AND a.status <> 'ACTIVE'
                       AND ${interval("a")} && req.proposed AND NOT ${settled("NULL::uuid")}
                ) THEN 'settlement_pending'
            END FROM req
            """,
            String::class.java,
            principalId,
            tenantId,
            Timestamp.from(from),
            until?.let(Timestamp::from),
        )

    /** Stores the command and transition IDs alongside the pin already stored in the command receipt. */
    fun recordHeldReduction(
        assignmentId: UUID,
        receiptId: UUID,
        transitionId: UUID,
    ) {
        check(
            jdbc.update(
                """
                UPDATE business_auth.assignments
                   SET hold_reduction_request_id = ?, hold_reduction_transition_id = ?
                 WHERE id = ? AND hold_assignment_id IS NOT NULL AND status <> 'ACTIVE'
                """,
                receiptId,
                transitionId,
                assignmentId,
            ) == 1,
        ) { "The reduced assignment cannot record its held settlement pin" }
    }

    /** The interval and hold guard, independent of how an ended assignment's closure is established. */
    fun conflictsWithActiveOrHeld(
        principalId: UUID,
        tenantId: UUID,
        from: Instant,
        until: Instant?,
    ): Boolean =
        jdbc.queryForObject(
            """
            WITH req AS (SELECT ?::uuid AS principal_id, ?::uuid AS tenant_id, tstzrange(?, ?, '[)') AS proposed)
            SELECT ${held("req.principal_id", "req.tenant_id")} OR EXISTS (
                SELECT 1 FROM business_auth.assignments a
                 WHERE ${pair("a", "req.principal_id", "req.tenant_id")} AND a.status = 'ACTIVE'
                   AND a.hold_assignment_id IS NULL AND ${interval("a")} && req.proposed
            ) FROM req
            """,
            Boolean::class.javaObjectType,
            principalId,
            tenantId,
            Timestamp.from(from),
            until?.let(Timestamp::from),
        ) == true

    /** Existing F02 settlement rule for this ended row. The caller already holds its canonical grant fence. */
    fun settledAssignment(assignmentId: UUID): Boolean =
        jdbc.queryForObject(
            "SELECT ${settled("NULL::uuid")} FROM business_auth.assignments a WHERE a.id = ?",
            Boolean::class.javaObjectType,
            assignmentId,
        ) == true

    /** Release only a complete pair with no outstanding or unverified close and no remaining active overlap. */
    fun releaseIfSettled(
        principalId: UUID,
        tenantId: UUID,
        settling: UUID,
    ): List<UUID>? {
        if (!releasable(principalId, tenantId, settling)) return null
        return releasePair(principalId, tenantId)
    }

    /** Restore settlement is checked by the Business consumer under the full fence set before this inventory check. */
    fun releaseVerified(pair: BusinessAssignmentHeldPair): List<UUID>? {
        if (!releasable(pair.principalId, pair.tenantId, settling = null)) return null
        return releasePair(pair.principalId, pair.tenantId)
    }

    private fun releasePair(
        principalId: UUID,
        tenantId: UUID,
    ): List<UUID> {
        jdbc.execute("SET CONSTRAINTS business_auth.ex_business_assignments_tenant_hold DEFERRED")
        val surviving =
            jdbc
                .query(
                    """
                UPDATE business_auth.assignments a
                   SET hold_assignment_id = NULL, hold_reduction_request_id = NULL, hold_reduction_transition_id = NULL
                 WHERE ${pair("a", "?", "?")} AND a.hold_assignment_id IS NOT NULL
                RETURNING a.id, a.status
                """,
                    { rs, _ -> rs.getObject("id", UUID::class.java).takeIf { rs.getString("status") == "ACTIVE" } },
                    principalId,
                    tenantId,
                ).filterNotNull()
                .sorted()
        jdbc.update(
            "DELETE FROM business_auth.assignment_hold_members WHERE principal_id = ? AND tenant_id = ?",
            principalId,
            tenantId,
        )
        jdbc.execute("SET CONSTRAINTS business_auth.ex_business_assignments_tenant_hold IMMEDIATE")
        return surviving
    }

    fun recordRelease(
        receiptId: UUID,
        auditId: UUID,
    ) {
        check(
            jdbc.update(
                """
                UPDATE business_auth.command_receipts SET hold_release_audit_id = ?
                 WHERE id = ? AND state = 'APPLIED' AND hold_release_audit_id IS NULL
                """,
                auditId,
                receiptId,
            ) == 1,
        ) { "The settled assignment receipt cannot record the hold release" }
    }

    private fun releasable(
        principalId: UUID,
        tenantId: UUID,
        settling: UUID?,
    ): Boolean =
        jdbc.queryForObject(
            """
            WITH req AS (SELECT ?::uuid AS principal_id, ?::uuid AS tenant_id, ?::uuid AS settling)
            SELECT EXISTS (
                SELECT 1 FROM business_auth.assignments a
                 WHERE ${pair("a", "req.principal_id", "req.tenant_id")} AND a.hold_assignment_id IS NOT NULL
            ) AND NOT ${overlapping("req.principal_id", "req.tenant_id")}
              AND NOT EXISTS (
                SELECT 1 FROM business_auth.assignment_hold_members h
                LEFT JOIN business_auth.assignments a ON a.hold_assignment_id = h.assignment_id
                  AND a.principal_id = h.principal_id AND a.tenant_id = h.tenant_id
                WHERE h.principal_id = req.principal_id AND h.tenant_id = req.tenant_id
                  AND (a.id IS NULL OR (a.status <> 'ACTIVE' AND h.phase = 'active'))
            )
              AND NOT EXISTS (
                SELECT 1 FROM business_auth.assignments a
                 WHERE ${pair("a", "req.principal_id", "req.tenant_id")} AND a.hold_assignment_id IS NOT NULL
                   AND ((SELECT count(*) FROM business_auth.assignment_hold_members h
                          WHERE h.assignment_id = a.id AND h.principal_id = a.principal_id AND h.tenant_id = a.tenant_id)
                        <> CASE WHEN a.status = 'ACTIVE' THEN 2 ELSE 1 END
                     OR (req.settling IS NOT NULL AND a.status <> 'ACTIVE'
                         AND (a.hold_reduction_request_id IS NULL OR NOT ${settled("req.settling")})))
            ) FROM req
            """,
            Boolean::class.javaObjectType,
            principalId,
            tenantId,
            settling,
        ) == true

    private companion object {
        /**
         * The current pin must be accounted for, and every close of the old grant must have an applied receipt with
         * its linked fence still closed at the recorded epoch. The current finalizer has already locked and checked
         * its fences before applying its receipt, so it can count its own transition in this transaction.
         */
        fun settled(finalizing: String): String =
            """
            COALESCE((
                SELECT bool_and(
                    COALESCE(r.state = 'APPLIED' AND r.command_kind IN ('assignment.disable', 'assignment.revoke')
                        AND t.target_ref = 'business:' || r.command_kind || ':' || r.command_identity_key
                        AND r.result_revision = t.pending_revision
                        AND r.result_ref ~ ('^assignment:' || a.id::text || ':' ||
                            CASE r.command_kind WHEN 'assignment.disable' THEN 'DISABLED' ELSE 'REVOKED' END || ':[1-9][0-9]*$')
                        AND (t.state = 'completed' OR t.transition_id = $finalizing)
                        AND (
                            SELECT count(*) = 1 AND bool_and(
                                f.closed AND f.epoch = l.advanced_epoch AND owner.authority_namespace = 'business'
                                AND owner.authority_kind = 'grant' AND owner.authority_id = a.id::text
                            )
                              FROM public.write_transition_fences l
                              LEFT JOIN public.write_fences f ON f.fence_key = l.fence_key
                              LEFT JOIN public.write_transitions owner ON owner.transition_id = f.transition_id
                             WHERE l.transition_id = t.transition_id
                        ), FALSE)
                ) AND bool_or(
                    r.result_ref = 'assignment:' || a.id::text || ':' || a.status || ':' || a.grant_revision::text
                    AND (a.hold_assignment_id IS NULL
                      OR (a.hold_reduction_request_id = r.id AND a.hold_reduction_transition_id = t.transition_id))
                )
                  FROM public.write_transitions t
                  LEFT JOIN business_auth.command_receipts r ON r.transition_id = t.transition_id
                 WHERE t.namespace = 'business' AND t.action = 'grant.remove'
                   AND t.authority_namespace = 'business' AND t.authority_kind = 'grant' AND t.authority_id = a.id::text
            ), FALSE)
            """
    }
}
