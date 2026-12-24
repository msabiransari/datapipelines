package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.util.UUID

/** Local provenance committed by the Business writer. None of these rows attest independent recovery currency. */
class BusinessAssignmentRestoreRepository internal constructor(
    private val jdbc: JdbcTemplate,
) {
    /**
     * Returns the restore boundary that governs now. Any boundary written since the V6 upgrade is later than every
     * boundary the upgrade found, so the latest of those governs. Until one exists, a legacy boundary whose order is
     * unknown takes precedence over the ordered legacy ones.
     */
    fun latest(installationId: UUID): BusinessAssignmentRestoreBoundary? =
        jdbc
            .query(
                """
                SELECT receipt_id, authorization_revision
                  FROM business_auth.assignment_restore_boundaries
                 WHERE installation_id = ?
                 ORDER BY backfilled, authorization_revision DESC NULLS FIRST, receipt_id
                 LIMIT 1
                """,
                { rs, _ ->
                    BusinessAssignmentRestoreBoundary(rs.getObject(1, UUID::class.java), rs.getObject(2, Long::class.javaObjectType))
                },
                installationId,
            ).singleOrNull()

    /** A missing or unorderable birth cannot prove that a row was granted after the latest restore. */
    fun bornAfter(
        installationId: UUID,
        assignmentId: UUID,
        boundary: BusinessAssignmentRestoreBoundary,
    ): Boolean {
        val boundaryRevision = boundary.authorizationRevision ?: return false
        return jdbc.queryForObject(
            """
            SELECT EXISTS (SELECT 1 FROM business_auth.assignment_births
                           WHERE installation_id = ? AND assignment_id = ? AND authorization_revision > ?)
            """,
            Boolean::class.javaObjectType,
            installationId,
            assignmentId,
            boundaryRevision,
        ) == true
    }

    /** Called once from a newly committed grant, alongside the assignment and its creation receipt. */
    fun recordBirth(
        installation: BusinessInstallationRow,
        assignmentId: UUID,
        receiptId: UUID,
    ) {
        jdbc.update(
            """
            INSERT INTO business_auth.assignment_births (assignment_id, installation_id, receipt_id, authorization_revision)
            SELECT a.id, ?, ?, ? FROM business_auth.assignments a
             WHERE a.id = ? AND a.principal_kind = 'human' AND a.scope = 'tenant'
            """,
            installation.installationId,
            receiptId,
            installation.authorizationRevision,
            assignmentId,
        )
    }

    /** A boundary exists for every applied quarantine, including link-only and empty requests. */
    fun recordBoundary(
        installation: BusinessInstallationRow,
        receiptId: UUID,
    ) {
        jdbc.update(
            """
            INSERT INTO business_auth.assignment_restore_boundaries (installation_id, receipt_id, authorization_revision, restore_epoch)
            VALUES (?, ?, ?, ?)
            """,
            installation.installationId,
            receiptId,
            installation.authorizationRevision,
            installation.restoreEpoch,
        )
    }

    /** Links the locked earlier row to the result actually written by the quarantine transaction. */
    fun recordObservation(
        installationId: UUID,
        receiptId: UUID,
        before: BusinessAssignmentRow,
    ) {
        jdbc.update(
            """
            INSERT INTO business_auth.assignment_restore_observations (
                installation_id, receipt_id, assignment_id, principal_id, tenant_id, previous_status,
                valid_from, valid_until, provenance, previous_source_revision, previous_grant_revision,
                resulting_source_revision, resulting_grant_revision,
                hold_assignment_id, hold_reduction_request_id, hold_reduction_transition_id
            )
            SELECT ?, ?, a.id, a.principal_id, a.tenant_id, ?, ?, ?, ?, ?, ?,
                   a.source_revision, a.grant_revision, a.hold_assignment_id, a.hold_reduction_request_id, a.hold_reduction_transition_id
              FROM business_auth.assignments a
             WHERE a.id = ? AND a.principal_kind = 'human' AND a.scope = 'tenant' AND a.status = 'REVOKED'
            """,
            installationId,
            receiptId,
            before.status,
            Timestamp.from(before.validFrom),
            before.validUntil?.let(Timestamp::from),
            before.provenance,
            before.sourceRevision,
            before.grantRevision,
            before.id,
        )
    }

    /** A named local observation, when present, must agree with the reconstructed predecessor's immutable fields. */
    fun observationMatches(
        installationId: UUID,
        receiptId: UUID,
        row: BusinessAssignmentRow,
    ): Boolean =
        jdbc.queryForObject(
            """
            SELECT NOT EXISTS (SELECT 1 FROM business_auth.assignment_restore_observations
             WHERE installation_id = ? AND receipt_id = ? AND assignment_id = ?
               AND (principal_id <> ? OR tenant_id <> ? OR valid_from <> ? OR valid_until IS DISTINCT FROM ?::timestamptz
                    OR provenance <> ? OR resulting_source_revision > ? OR resulting_grant_revision > ?))
            """,
            Boolean::class.javaObjectType,
            installationId,
            receiptId,
            row.id,
            row.principalId,
            row.tenantId,
            Timestamp.from(row.validFrom),
            row.validUntil?.let(Timestamp::from),
            row.provenance,
            row.sourceRevision,
            row.grantRevision,
        ) == true
}

/** Receipt-ordered restore boundary, or an observed legacy restore with no provable order. */
data class BusinessAssignmentRestoreBoundary(
    val receiptId: UUID,
    val authorizationRevision: Long?,
)
