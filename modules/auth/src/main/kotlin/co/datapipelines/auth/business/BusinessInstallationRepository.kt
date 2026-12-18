package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * JDBC repository for `business_auth` installation singleton, tenants, approvals, setup proofs,
 * command receipts, and append-only audit events (#1292).
 */
@Suppress("TooManyFunctions")
class BusinessInstallationRepository(
    private val jdbc: JdbcTemplate,
) {
    fun currentDbTime(): Instant = requireNotNull(jdbc.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)).toInstant()

    fun lockInstallationForUpdate(): BusinessInstallationRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    SELECT singleton_key, installation_id, restore_epoch, authorization_revision,
                           multi_tenant_enabled, default_tenant_id, setup_completed, setup_completed_at,
                           service_state, updated_at
                      FROM business_auth.installation
                     WHERE singleton_key = 1
                       FOR UPDATE
                    """,
                    INSTALLATION_MAPPER,
                ).singleOrNull(),
        ) { "Missing business_auth.installation singleton row" }

    /**
     * Holds the installation row in share mode until the transaction ends, so no administration command commits between
     * this read and the decision made on it. Null when the installation row is missing.
     */
    fun lockInstallationForShare(): BusinessInstallationRow? =
        jdbc
            .query(
                """
                SELECT singleton_key, installation_id, restore_epoch, authorization_revision,
                       multi_tenant_enabled, default_tenant_id, setup_completed, setup_completed_at,
                       service_state, updated_at
                  FROM business_auth.installation
                 WHERE singleton_key = 1
                   FOR SHARE
                """,
                INSTALLATION_MAPPER,
            ).singleOrNull()

    fun findInstallation(): BusinessInstallationRow? =
        jdbc
            .query(
                """
                SELECT singleton_key, installation_id, restore_epoch, authorization_revision,
                       multi_tenant_enabled, default_tenant_id, setup_completed, setup_completed_at,
                       service_state, updated_at
                  FROM business_auth.installation
                 WHERE singleton_key = 1
                """,
                INSTALLATION_MAPPER,
            ).singleOrNull()

    fun advanceRevision(
        markSetupCompleted: Boolean = false,
        multiTenantEnabled: Boolean? = null,
        rotateRestoreEpoch: Boolean = false,
        serviceState: String? = null,
    ): BusinessInstallationRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    UPDATE business_auth.installation
                       SET authorization_revision = authorization_revision + 1,
                           restore_epoch = CASE WHEN ? THEN restore_epoch + 1 ELSE restore_epoch END,
                           multi_tenant_enabled = COALESCE(?, multi_tenant_enabled),
                           setup_completed = CASE WHEN ? THEN TRUE ELSE setup_completed END,
                           setup_completed_at = CASE
                               WHEN ? AND setup_completed_at IS NULL THEN clock_timestamp()
                               ELSE setup_completed_at
                           END,
                           service_state = COALESCE(?, service_state),
                           updated_at = clock_timestamp()
                     WHERE singleton_key = 1
                    RETURNING singleton_key, installation_id, restore_epoch, authorization_revision,
                              multi_tenant_enabled, default_tenant_id, setup_completed, setup_completed_at,
                              service_state, updated_at
                    """,
                    INSTALLATION_MAPPER,
                    rotateRestoreEpoch,
                    multiTenantEnabled,
                    markSetupCompleted,
                    markSetupCompleted,
                    serviceState,
                ).singleOrNull(),
        )

    fun countUnsettledBusinessWork(): Long =
        requireNotNull(
            jdbc.queryForObject(
                """
                SELECT (
                    (SELECT count(*) FROM public.write_admissions
                      WHERE state = 'admitted' AND scope IN ('business', 'tenant'))
                    + (SELECT count(*) FROM public.write_transitions
                        WHERE state = 'pending' AND (namespace = 'business' OR scope IN ('business', 'tenant')))
                    + (SELECT count(*) FROM business_auth.command_receipts
                        WHERE state = 'PENDING')
                )
                """,
                Long::class.java,
            ),
        )

    fun findTenant(tenantId: UUID): BusinessTenantRow? =
        jdbc
            .query(
                "SELECT id, code, display_name, is_default, status, revision FROM business_auth.tenants WHERE id = ?",
                TENANT_MAPPER,
                tenantId,
            ).singleOrNull()

    fun listNonDefaultTenants(): List<BusinessTenantRow> =
        jdbc.query(
            """
            SELECT id, code, display_name, is_default, status, revision
              FROM business_auth.tenants
             WHERE NOT is_default
             ORDER BY id
            """,
            TENANT_MAPPER,
        )

    fun insertTenant(
        id: UUID,
        code: String,
        displayName: String,
    ): BusinessTenantRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.tenants (id, code, display_name, is_default, status, revision)
                    VALUES (?, ?, ?, FALSE, 'ACTIVE', 1)
                    RETURNING id, code, display_name, is_default, status, revision
                    """,
                    TENANT_MAPPER,
                    id,
                    code,
                    displayName,
                ).singleOrNull(),
        )

    fun updateTenantStatus(
        tenantId: UUID,
        status: String,
    ): BusinessTenantRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.tenants
                   SET status = ?, revision = revision + 1, updated_at = clock_timestamp()
                 WHERE id = ?
                RETURNING id, code, display_name, is_default, status, revision
                """,
                TENANT_MAPPER,
                status,
                tenantId,
            ).singleOrNull()

    /** Reads an approval without locking it, to learn which principals must be locked before the approval row is. */
    fun findApproval(approvalId: UUID): BusinessApprovalRow? =
        jdbc
            .query(
                """
                SELECT id, initiator_principal_id, approver_principal_id, scope, tenant_id,
                       change_digest, expected_revisions_json::text, status, expires_at, consumed_at
                  FROM business_auth.approvals
                 WHERE id = ?
                """,
                APPROVAL_MAPPER,
                approvalId,
            ).singleOrNull()

    fun findApprovalForUpdate(approvalId: UUID): BusinessApprovalRow? =
        jdbc
            .query(
                """
                SELECT id, initiator_principal_id, approver_principal_id, scope, tenant_id,
                       change_digest, expected_revisions_json::text, status, expires_at, consumed_at
                  FROM business_auth.approvals
                 WHERE id = ?
                   FOR UPDATE
                """,
                APPROVAL_MAPPER,
                approvalId,
            ).singleOrNull()

    @Suppress("LongParameterList")
    fun insertApproval(
        id: UUID,
        initiatorPrincipalId: UUID,
        approverPrincipalId: UUID,
        scope: String,
        tenantId: UUID?,
        changeDigest: String,
        expectedRevisionsJson: String,
        expiresAt: Instant,
    ): BusinessApprovalRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.approvals
                        (id, initiator_principal_id, approver_principal_id, scope, tenant_id,
                         change_digest, expected_revisions_json, status, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, 'APPROVED', ?)
                    RETURNING id, initiator_principal_id, approver_principal_id, scope, tenant_id,
                              change_digest, expected_revisions_json::text, status, expires_at, consumed_at
                    """,
                    APPROVAL_MAPPER,
                    id,
                    initiatorPrincipalId,
                    approverPrincipalId,
                    scope,
                    tenantId,
                    changeDigest,
                    expectedRevisionsJson,
                    Timestamp.from(expiresAt),
                ).singleOrNull(),
        )

    fun consumeApproval(approvalId: UUID): Int =
        jdbc.update(
            """
            UPDATE business_auth.approvals
               SET status = 'CONSUMED', consumed_at = clock_timestamp()
             WHERE id = ? AND status = 'APPROVED' AND consumed_at IS NULL
            """,
            approvalId,
        )

    fun supersedePendingSetupProofs(purpose: String): Int =
        jdbc.update(
            """
            UPDATE business_auth.setup_proofs
               SET status = 'SUPERSEDED'
             WHERE purpose = ? AND status = 'PENDING'
            """,
            purpose,
        )

    @Suppress("LongParameterList")
    fun insertSetupProof(
        id: UUID,
        proofDigest: String,
        purpose: String,
        targetPrincipalId: UUID,
        operatorId: String,
        reviewerId: String?,
        evidenceRef: String,
        reasonCode: String,
        expectedRevision: Long,
        restoreEpoch: Long,
        expiresAt: Instant,
    ): BusinessSetupProofRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.setup_proofs
                        (id, proof_digest, purpose, target_principal_id, operator_id, reviewer_id,
                         evidence_ref, reason_code, expected_revision, restore_epoch, status, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?)
                    RETURNING id, proof_digest, purpose, target_principal_id, operator_id, reviewer_id,
                              evidence_ref, reason_code, expected_revision, restore_epoch, status,
                              expires_at, consumed_at
                    """,
                    SETUP_PROOF_MAPPER,
                    id,
                    proofDigest,
                    purpose,
                    targetPrincipalId,
                    operatorId,
                    reviewerId,
                    evidenceRef,
                    reasonCode,
                    expectedRevision,
                    restoreEpoch,
                    Timestamp.from(expiresAt),
                ).singleOrNull(),
        )

    fun findSetupProofByDigestForUpdate(proofDigest: String): BusinessSetupProofRow? =
        jdbc
            .query(
                """
                SELECT id, proof_digest, purpose, target_principal_id, operator_id, reviewer_id,
                       evidence_ref, reason_code, expected_revision, restore_epoch, status,
                       expires_at, consumed_at
                  FROM business_auth.setup_proofs
                 WHERE proof_digest = ?
                   FOR UPDATE
                """,
                SETUP_PROOF_MAPPER,
                proofDigest,
            ).singleOrNull()

    /** The operator who issued the latest setup proof for [targetPrincipalId]; null when none was ever issued for it. */
    fun findLatestSetupOperator(targetPrincipalId: UUID): String? =
        jdbc
            .queryForList(
                """
                SELECT operator_id FROM business_auth.setup_proofs
                 WHERE target_principal_id = ?
                 ORDER BY created_at DESC, id
                 LIMIT 1
                """,
                String::class.java,
                targetPrincipalId,
            ).firstOrNull()

    fun consumeSetupProof(proofId: UUID): Int =
        jdbc.update(
            """
            UPDATE business_auth.setup_proofs
               SET status = 'CONSUMED', consumed_at = clock_timestamp()
             WHERE id = ? AND status = 'PENDING' AND consumed_at IS NULL
            """,
            proofId,
        )

    fun findCommandReceipt(commandIdentityKey: String): BusinessCommandReceiptRow? =
        jdbc.query("$RECEIPT_SELECT WHERE command_identity_key = ?", COMMAND_RECEIPT_MAPPER, commandIdentityKey).singleOrNull()

    fun findCommandReceiptForUpdate(commandIdentityKey: String): BusinessCommandReceiptRow? =
        jdbc
            .query("$RECEIPT_SELECT WHERE command_identity_key = ? FOR UPDATE", COMMAND_RECEIPT_MAPPER, commandIdentityKey)
            .singleOrNull()

    fun findCommandReceiptByTransition(transitionId: UUID): BusinessCommandReceiptRow? =
        jdbc.query("$RECEIPT_SELECT WHERE transition_id = ?", COMMAND_RECEIPT_MAPPER, transitionId).singleOrNull()

    fun findCommandReceiptByTransitionForUpdate(transitionId: UUID): BusinessCommandReceiptRow? =
        jdbc.query("$RECEIPT_SELECT WHERE transition_id = ? FOR UPDATE", COMMAND_RECEIPT_MAPPER, transitionId).singleOrNull()

    /** The Business transition recorded under [targetRef], which names exactly one administration command. */
    fun findTransitionId(targetRef: String): UUID? =
        jdbc
            .queryForList(
                "SELECT transition_id FROM public.write_transitions WHERE namespace = 'business' AND target_ref = ?",
                UUID::class.java,
                targetRef,
            ).singleOrNull()

    /** Whether the transition has admitted writes it must wait for. */
    fun transitionHasPendingWrites(transitionId: UUID): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM public.write_transition_decisions WHERE transition_id = ?)",
            Boolean::class.java,
            transitionId,
        ) == true

    @Suppress("LongParameterList")
    fun insertCommandReceipt(
        id: UUID,
        commandIdentityKey: String,
        callerPrincipalId: UUID,
        clientId: UUID?,
        actorPrincipalId: UUID?,
        scope: String,
        tenantId: UUID?,
        commandKind: String,
        requestDigest: String,
        state: String,
        transitionId: UUID?,
        resultRef: String?,
        resultRevision: Long?,
        correlationId: UUID,
    ): BusinessCommandReceiptRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.command_receipts
                        (id, command_identity_key, caller_principal_id, client_id, actor_principal_id,
                         scope, tenant_id, command_kind, request_digest, state, transition_id,
                         result_ref, result_revision, correlation_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING id, command_identity_key, caller_principal_id, client_id, actor_principal_id,
                              scope, tenant_id, command_kind, request_digest, state, transition_id,
                              result_ref, result_revision, correlation_id
                    """,
                    COMMAND_RECEIPT_MAPPER,
                    id,
                    commandIdentityKey,
                    callerPrincipalId,
                    clientId,
                    actorPrincipalId,
                    scope,
                    tenantId,
                    commandKind,
                    requestDigest,
                    state,
                    transitionId,
                    resultRef,
                    resultRevision,
                    correlationId,
                ).singleOrNull(),
        )

    /** Settles a pending receipt once; zero when it is already terminal, which no later answer changes. */
    fun settleCommandReceipt(
        receiptId: UUID,
        state: String,
        resultRef: String?,
        resultRevision: Long?,
    ): Int =
        jdbc.update(
            """
            UPDATE business_auth.command_receipts
               SET state = ?, result_ref = COALESCE(?, result_ref),
                   result_revision = COALESCE(?, result_revision), updated_at = clock_timestamp()
             WHERE id = ? AND state = 'PENDING'
            """,
            state,
            resultRef,
            resultRevision,
            receiptId,
        )

    /** Append-only audit writer: `business_auth.audit_events` is never updated or deleted by application code. */
    @Suppress("LongParameterList")
    fun appendAuditEvent(
        correlationId: UUID,
        action: String,
        scope: String,
        outcome: String,
        reasonCode: String,
        callerId: String? = null,
        subjectPrincipalId: UUID? = null,
        actorPrincipalId: UUID? = null,
        operatorId: String? = null,
        reviewerId: String? = null,
        tenantId: UUID? = null,
        beforeRevision: Long? = null,
        afterRevision: Long? = null,
        evidenceRef: String? = null,
        detailsJson: String = "{}",
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO business_auth.audit_events
                (id, correlation_id, caller_id, subject_principal_id, actor_principal_id,
                 operator_id, reviewer_id, action, scope, tenant_id, before_revision, after_revision,
                 outcome, reason_code, evidence_ref, details_json)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
            """,
            id,
            correlationId,
            callerId,
            subjectPrincipalId,
            actorPrincipalId,
            operatorId,
            reviewerId,
            action,
            scope,
            tenantId,
            beforeRevision,
            afterRevision,
            outcome,
            reasonCode,
            evidenceRef,
            detailsJson,
        )
        return id
    }

    private companion object {
        const val RECEIPT_SELECT =
            "SELECT id, command_identity_key, caller_principal_id, client_id, actor_principal_id, scope, tenant_id, command_kind, " +
                "request_digest, state, transition_id, result_ref, result_revision, correlation_id FROM business_auth.command_receipts"

        val INSTALLATION_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessInstallationRow(
                    singletonKey = rs.getShort("singleton_key"),
                    installationId = rs.getObject("installation_id", UUID::class.java),
                    restoreEpoch = rs.getLong("restore_epoch"),
                    authorizationRevision = rs.getLong("authorization_revision"),
                    multiTenantEnabled = rs.getBoolean("multi_tenant_enabled"),
                    defaultTenantId = rs.getObject("default_tenant_id", UUID::class.java),
                    setupCompleted = rs.getBoolean("setup_completed"),
                    setupCompletedAt = rs.getTimestamp("setup_completed_at")?.toInstant(),
                    serviceState = rs.getString("service_state"),
                    updatedAt = rs.getTimestamp("updated_at").toInstant(),
                )
            }

        val TENANT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessTenantRow(
                    id = rs.getObject("id", UUID::class.java),
                    code = rs.getString("code"),
                    displayName = rs.getString("display_name"),
                    isDefault = rs.getBoolean("is_default"),
                    status = rs.getString("status"),
                    revision = rs.getLong("revision"),
                )
            }

        val APPROVAL_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessApprovalRow(
                    id = rs.getObject("id", UUID::class.java),
                    initiatorPrincipalId = rs.getObject("initiator_principal_id", UUID::class.java),
                    approverPrincipalId = rs.getObject("approver_principal_id", UUID::class.java),
                    scope = rs.getString("scope"),
                    tenantId = rs.getObject("tenant_id", UUID::class.java),
                    changeDigest = rs.getString("change_digest"),
                    expectedRevisionsJson = rs.getString("expected_revisions_json"),
                    status = rs.getString("status"),
                    expiresAt = rs.getTimestamp("expires_at").toInstant(),
                    consumedAt = rs.getTimestamp("consumed_at")?.toInstant(),
                )
            }

        val SETUP_PROOF_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessSetupProofRow(
                    id = rs.getObject("id", UUID::class.java),
                    proofDigest = rs.getString("proof_digest"),
                    purpose = rs.getString("purpose"),
                    targetPrincipalId = rs.getObject("target_principal_id", UUID::class.java),
                    operatorId = rs.getString("operator_id"),
                    reviewerId = rs.getString("reviewer_id"),
                    evidenceRef = rs.getString("evidence_ref"),
                    reasonCode = rs.getString("reason_code"),
                    expectedRevision = rs.getLong("expected_revision"),
                    restoreEpoch = rs.getLong("restore_epoch"),
                    status = rs.getString("status"),
                    expiresAt = rs.getTimestamp("expires_at").toInstant(),
                    consumedAt = rs.getTimestamp("consumed_at")?.toInstant(),
                )
            }

        val COMMAND_RECEIPT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessCommandReceiptRow(
                    id = rs.getObject("id", UUID::class.java),
                    commandIdentityKey = rs.getString("command_identity_key"),
                    callerPrincipalId = rs.getObject("caller_principal_id", UUID::class.java),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    actorPrincipalId = rs.getObject("actor_principal_id", UUID::class.java),
                    scope = rs.getString("scope"),
                    tenantId = rs.getObject("tenant_id", UUID::class.java),
                    commandKind = rs.getString("command_kind"),
                    requestDigest = rs.getString("request_digest"),
                    state = rs.getString("state"),
                    transitionId = rs.getObject("transition_id", UUID::class.java),
                    resultRef = rs.getString("result_ref"),
                    resultRevision = rs.getObject("result_revision")?.let { (it as Number).toLong() },
                    correlationId = rs.getObject("correlation_id", UUID::class.java),
                )
            }
    }
}
