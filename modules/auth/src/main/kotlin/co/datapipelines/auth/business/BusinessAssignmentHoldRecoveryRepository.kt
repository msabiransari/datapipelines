package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/** Durable, peer-discoverable completion work for one generation of a held Business pair. */
class BusinessAssignmentHoldRecoveryRepository internal constructor(
    private val jdbc: JdbcTemplate,
) {
    /** The activation callback must join the Business primary transaction that published its projection. */
    fun requirePrimaryTransaction() {
        check(
            TransactionSynchronizationManager.isActualTransactionActive() &&
                TransactionSynchronizationManager.hasResource(checkNotNull(jdbc.dataSource)),
        ) { "Expected a Business primary transaction" }
    }

    /** Caller holds the installation and pair locks. A completed episode cannot be rearmed. */
    fun stage(
        installation: BusinessInstallationRow,
        pair: BusinessAssignmentHeldPair,
        boundaryReceiptId: UUID?,
        activation: BusinessAssignmentHoldActivation? = null,
    ): UUID? =
        jdbc
            .query(
                """
            INSERT INTO business_auth.assignment_hold_recovery AS w (
                episode_id, installation_id, principal_id, tenant_id, restore_epoch, boundary_receipt_id,
                activation_revision, activation_receipt_id, allocation_id, recovery_epoch_id, history_end
            ) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                WHERE EXISTS (SELECT 1 FROM business_auth.assignment_hold_members WHERE principal_id = ? AND tenant_id = ?)
            ON CONFLICT (installation_id, principal_id, tenant_id) WHERE audit_id IS NULL DO UPDATE
               SET restore_epoch = EXCLUDED.restore_epoch, boundary_receipt_id = EXCLUDED.boundary_receipt_id,
                   activation_revision = CASE WHEN w.restore_epoch = EXCLUDED.restore_epoch
                      THEN COALESCE(EXCLUDED.activation_revision, w.activation_revision) ELSE EXCLUDED.activation_revision END,
                   activation_receipt_id = CASE WHEN w.restore_epoch = EXCLUDED.restore_epoch
                      THEN COALESCE(EXCLUDED.activation_receipt_id, w.activation_receipt_id) ELSE EXCLUDED.activation_receipt_id END,
                   allocation_id = CASE WHEN w.restore_epoch = EXCLUDED.restore_epoch
                      THEN COALESCE(EXCLUDED.allocation_id, w.allocation_id) ELSE EXCLUDED.allocation_id END,
                   recovery_epoch_id = CASE WHEN w.restore_epoch = EXCLUDED.restore_epoch
                      THEN COALESCE(EXCLUDED.recovery_epoch_id, w.recovery_epoch_id) ELSE EXCLUDED.recovery_epoch_id END,
                   history_end = CASE WHEN w.restore_epoch = EXCLUDED.restore_epoch
                      THEN COALESCE(EXCLUDED.history_end, w.history_end) ELSE EXCLUDED.history_end END,
                   due_at = clock_timestamp(), attempts = 0
             WHERE w.restore_epoch <= EXCLUDED.restore_epoch AND (EXCLUDED.activation_revision IS NULL OR
                   w.restore_epoch < EXCLUDED.restore_epoch OR w.activation_revision IS NULL OR
                   w.activation_revision < EXCLUDED.activation_revision)
            RETURNING episode_id
            """,
                { rs, _ -> rs.getObject(1, UUID::class.java) },
                UUID.randomUUID(),
                installation.installationId,
                pair.principalId,
                pair.tenantId,
                installation.restoreEpoch,
                boundaryReceiptId,
                activation?.revision,
                activation?.receiptId,
                activation?.allocationId,
                activation?.epochId,
                activation?.historyEnd,
                pair.principalId,
                pair.tenantId,
            ).singleOrNull()

    /**
     * Discovers due episodes for [installationId] in a short transaction, skipping rows locked by another transaction so
     * contention on one episode cannot keep younger pairs out of the page. Competing peers recheck this identical
     * generation under their own lock before mutating state.
     */
    fun due(
        installationId: UUID,
        limit: Int,
    ): List<BusinessAssignmentHoldWork> =
        jdbc.query(
            """
            SELECT $COLUMNS FROM business_auth.assignment_hold_recovery
             WHERE installation_id = ? AND audit_id IS NULL AND due_at <= clock_timestamp()
             ORDER BY due_at, episode_id
             LIMIT ?
               FOR UPDATE SKIP LOCKED
            """,
            WORK_MAPPER,
            installationId,
            limit,
        )

    fun lock(episodeId: UUID): BusinessAssignmentHoldWork? =
        jdbc
            .query(
                "SELECT $COLUMNS FROM business_auth.assignment_hold_recovery WHERE episode_id = ? AND audit_id IS NULL FOR UPDATE",
                WORK_MAPPER,
                episodeId,
            ).singleOrNull()

    /** A prior restore-dependent finalization keeps the pair with the recovery worker until it releases. */
    fun hasPending(
        installationId: UUID,
        pair: BusinessAssignmentHeldPair,
    ): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS (SELECT 1 FROM business_auth.assignment_hold_recovery
                           WHERE installation_id = ? AND principal_id = ? AND tenant_id = ? AND audit_id IS NULL)
            """,
            Boolean::class.javaObjectType,
            installationId,
            pair.principalId,
            pair.tenantId,
        ) == true

    /** Put a blocked row behind other due work. Retry is allowed on any peer after the finite delay. */
    fun defer(
        episodeId: UUID,
        attempts: Int,
        delaySeconds: Long,
    ) {
        jdbc.update(
            """
            UPDATE business_auth.assignment_hold_recovery
               SET due_at = clock_timestamp() + ? * INTERVAL '1 second', attempts = ? WHERE episode_id = ?
            """,
            delaySeconds,
            attempts,
            episodeId,
        )
    }

    fun recordLink(
        episodeId: UUID,
        receiptId: UUID,
    ) {
        jdbc.update(
            "INSERT INTO business_auth.assignment_hold_recovery_links (episode_id, receipt_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
            episodeId,
            receiptId,
        )
    }

    fun finish(
        episodeId: UUID,
        auditId: UUID,
    ) {
        check(
            jdbc.update(
                "UPDATE business_auth.assignment_hold_recovery SET audit_id = ? WHERE episode_id = ? AND audit_id IS NULL",
                auditId,
                episodeId,
            ) == 1,
        ) { "Recorded hold generation changed during completion" }
    }

    private companion object {
        const val COLUMNS =
            "episode_id, installation_id, principal_id, tenant_id, restore_epoch, boundary_receipt_id, " +
                "activation_revision, activation_receipt_id, allocation_id, recovery_epoch_id, history_end, attempts, " +
                "due_at <= clock_timestamp() AS due"
        val WORK_MAPPER =
            RowMapper { rs, _ ->
                BusinessAssignmentHoldWork(
                    episodeId = rs.getObject("episode_id", UUID::class.java),
                    installationId = rs.getObject("installation_id", UUID::class.java),
                    pair =
                        BusinessAssignmentHeldPair(
                            rs.getObject("principal_id", UUID::class.java),
                            rs.getObject("tenant_id", UUID::class.java),
                        ),
                    restoreEpoch = rs.getLong("restore_epoch"),
                    boundaryReceiptId = rs.getObject("boundary_receipt_id", UUID::class.java),
                    activation =
                        rs.getObject("activation_receipt_id", UUID::class.java)?.let {
                            BusinessAssignmentHoldActivation(
                                rs.getLong("activation_revision"),
                                it,
                                rs.getObject("allocation_id", UUID::class.java),
                                rs.getObject("recovery_epoch_id", UUID::class.java),
                                rs.getString("history_end"),
                            )
                        },
                    attempts = rs.getInt("attempts"),
                    due = rs.getBoolean("due"),
                )
            }
    }
}

/** The pair whose unfiltered assignment hold inventory is under reconciliation. */
data class BusinessAssignmentHeldPair(
    val principalId: UUID,
    val tenantId: UUID,
)

/** Current primary activation pins recorded in the callback transaction. */
data class BusinessAssignmentHoldActivation(
    val revision: Long,
    val receiptId: UUID,
    val allocationId: UUID,
    val epochId: UUID,
    val historyEnd: String,
)

/** An observed episode and the exact recovery generation a peer must recheck before release. */
data class BusinessAssignmentHoldWork(
    val episodeId: UUID,
    val installationId: UUID,
    val pair: BusinessAssignmentHeldPair,
    val restoreEpoch: Long,
    val boundaryReceiptId: UUID?,
    val activation: BusinessAssignmentHoldActivation?,
    val attempts: Int,
    val due: Boolean,
)
