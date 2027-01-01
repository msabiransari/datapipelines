package co.datapipelines.auth

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.util.UUID

/**
 * Primary-PostgreSQL JDBC repository for System entry approvals and System entry bindings (#1338, V79).
 *
 * Every statement is parameterized and reads primary; nothing is cached. Approval rows are never deleted: a withdrawal
 * moves the row to `WITHDRAWN` with a new revision. The System entry table has no writer here (#1333 owns it); this
 * repository only reads it, in one joined statement.
 */
class AuthEntryRepository(
    private val jdbc: JdbcTemplate,
) {
    fun insertApproval(draft: AuthEntryApprovalDraft): AuthEntryApprovalRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO public.auth_entry_approvals (
                        approval_id, side, provider_id, provider_revision, kind, origin, redirect, actor_user_id
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING $APPROVAL_COLUMNS
                    """,
                    APPROVAL_MAPPER,
                    draft.approvalId,
                    draft.side,
                    draft.providerId,
                    draft.providerRevision,
                    draft.kind,
                    draft.origin,
                    draft.redirect,
                    draft.actorUserId,
                ).singleOrNull(),
        )

    fun findApproval(
        approvalId: UUID,
        forUpdate: Boolean = false,
    ): AuthEntryApprovalRow? =
        jdbc
            .query(
                "SELECT $APPROVAL_COLUMNS FROM public.auth_entry_approvals WHERE approval_id = ?" + if (forUpdate) " FOR UPDATE" else "",
                APPROVAL_MAPPER,
                approvalId,
            ).singleOrNull()

    /** The approval held in share mode: a Business bind reads it so a concurrent withdrawal commits before or after it. */
    fun findApprovalForShare(approvalId: UUID): AuthEntryApprovalRow? =
        jdbc
            .query(
                "SELECT $APPROVAL_COLUMNS FROM public.auth_entry_approvals WHERE approval_id = ? FOR SHARE",
                APPROVAL_MAPPER,
                approvalId,
            ).singleOrNull()

    /** The live approval of exactly this pair under this trust revision, if any (the partial unique indexes allow one). */
    @Suppress("LongParameterList")
    fun findLiveApproval(
        side: String,
        providerId: UUID,
        providerRevision: Long,
        kind: String,
        origin: String?,
        redirect: String,
    ): AuthEntryApprovalRow? =
        jdbc
            .query(
                """
                SELECT $APPROVAL_COLUMNS
                  FROM public.auth_entry_approvals
                 WHERE side = ? AND provider_id = ? AND provider_revision = ? AND kind = ?
                   AND origin IS NOT DISTINCT FROM ? AND redirect = ? AND state = 'ACTIVE'
                """,
                APPROVAL_MAPPER,
                side,
                providerId,
                providerRevision,
                kind,
                origin,
                redirect,
            ).singleOrNull()

    /** One keyset page of one provider's approvals, ordered by immutable id; asks for one more row than [limit]. */
    fun pageApprovals(
        providerId: UUID,
        afterApprovalId: UUID?,
        limit: Int,
    ): List<AuthEntryApprovalRow> =
        jdbc.query(
            """
            SELECT $APPROVAL_COLUMNS
              FROM public.auth_entry_approvals
             WHERE provider_id = ? AND (?::uuid IS NULL OR approval_id > ?::uuid)
             ORDER BY approval_id
             LIMIT ?
            """,
            APPROVAL_MAPPER,
            providerId,
            afterApprovalId,
            afterApprovalId,
            limit + 1,
        )

    /** All approvals of a provider, including approvals of older trust revisions and approvals without bindings. */
    fun providerApprovals(providerId: UUID): List<AuthEntryApprovalRow> =
        jdbc.query(
            "SELECT $APPROVAL_COLUMNS FROM public.auth_entry_approvals WHERE provider_id = ?",
            APPROVAL_MAPPER,
            providerId,
        )

    /** Positive, persisted evidence of settlement for the exact approval revision and its permanent fence. */
    fun hasSettledWithdrawal(
        approvalId: UUID,
        approvalRevision: Long,
        resultRef: String,
        fenceKey: ByteArray,
    ): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS (
                SELECT 1
                  FROM public.write_fences f
                  JOIN public.write_transition_fences link
                    ON link.fence_key = f.fence_key AND link.transition_id = f.transition_id AND link.advanced_epoch = f.epoch
                  JOIN public.write_transitions t ON t.transition_id = link.transition_id
                  JOIN public.auth_registry_commands r ON r.transition_id = t.transition_id
                 WHERE f.fence_key = ? AND f.closed
                   AND t.state = 'completed' AND t.action = 'authority.invalidate' AND t.namespace = 'system'
                   AND t.authority_namespace = 'shared' AND t.authority_kind = 'entry_approval' AND t.authority_id = ?
                   AND r.command_kind = 'entry.withdraw' AND r.state = 'APPLIED'
                   AND r.result_revision = ? AND r.result_ref = ?
                   AND t.target_ref = 'registry:entry.withdraw:' || r.command_identity_key
            )
            """,
            Boolean::class.java,
            fenceKey,
            approvalId.toString(),
            approvalRevision,
            resultRef,
        ) == true

    /** Withdraws exactly the approval at [expectedRevision]; null when the row moved on or was already withdrawn. */
    fun withdrawApproval(
        approvalId: UUID,
        expectedRevision: Long,
    ): AuthEntryApprovalRow? =
        jdbc
            .query(
                """
                UPDATE public.auth_entry_approvals
                   SET state = 'WITHDRAWN', approval_revision = approval_revision + 1, ended_at = clock_timestamp()
                 WHERE approval_id = ? AND state = 'ACTIVE' AND approval_revision = ?
                RETURNING $APPROVAL_COLUMNS
                """,
                APPROVAL_MAPPER,
                approvalId,
                expectedRevision,
            ).singleOrNull()

    /**
     * The live System entries that the exact request names, joined with their approval and provider, at most two rows
     * (#1338): the resolver denies an ambiguous request. Rows that would resolve sort first.
     */
    @Suppress("LongParameterList")
    fun matchSystemEntries(
        clientId: UUID,
        providerId: UUID,
        audience: String,
        kind: String,
        origin: String?,
        redirect: String,
    ): List<SystemEntryMatchRow> =
        jdbc.query(
            """
            $SYSTEM_MATCH_SELECT
             WHERE e.status = 'ACTIVE' AND e.client_id = ? AND e.provider_id = ? AND e.audience = ?
               AND a.kind = ? AND a.origin IS NOT DISTINCT FROM ? AND a.redirect = ?
             ORDER BY (a.state = 'ACTIVE' AND a.provider_revision = p.trust_revision AND p.state = 'ACTIVE') DESC, e.entry_id
             LIMIT 2
            """,
            SYSTEM_MATCH_MAPPER,
            clientId,
            providerId,
            audience,
            kind,
            origin,
            redirect,
        )

    /**
     * The providers through which exactly this client, audience and return may be entered now, at most two: a sign-in that
     * has no provider yet needs exactly one, and a second match is an ambiguity its caller refuses (#1239).
     */
    fun findSystemEntryProviders(
        clientId: UUID,
        audience: String,
        kind: String,
        origin: String?,
        redirect: String,
    ): List<UUID> =
        jdbc.query(
            """
            SELECT DISTINCT e.provider_id
              FROM public.auth_system_entries e
              JOIN public.auth_entry_approvals a ON a.approval_id = e.approval_id
              JOIN public.auth_providers p ON p.id = e.provider_id
             WHERE e.status = 'ACTIVE' AND e.client_id = ? AND e.audience = ?
               AND a.kind = ? AND a.origin IS NOT DISTINCT FROM ? AND a.redirect = ? AND a.state = 'ACTIVE'
               AND p.state = 'ACTIVE' AND p.revoked_at IS NULL AND p.system_enabled
             ORDER BY e.provider_id
             LIMIT 2
            """,
            { rs, _ -> rs.getObject("provider_id", UUID::class.java) },
            clientId,
            audience,
            kind,
            origin,
            redirect,
        )

    /**
     * Holds the System registry in share mode until the caller's transaction ends. Every registry change takes the same row
     * exclusively before it writes, so entries, approvals and providers read afterwards cannot change under the caller.
     */
    fun holdSystemRegistry() {
        val held =
            jdbc.queryForList(
                "SELECT singleton_key FROM public.auth_registry_state WHERE singleton_key = 1 FOR SHARE",
                Int::class.java,
            )
        check(held.size == 1) { "public.auth_registry_state singleton row is missing" }
    }

    /** The one System entry an earlier resolution pinned, joined as [matchSystemEntries] joins it. */
    fun findSystemEntry(entryId: UUID): SystemEntryMatchRow? =
        jdbc.query("$SYSTEM_MATCH_SELECT WHERE e.entry_id = ?", SYSTEM_MATCH_MAPPER, entryId).singleOrNull()

    private companion object {
        const val APPROVAL_COLUMNS =
            "approval_id, side, provider_id, provider_revision, kind, origin, redirect, state, approval_revision, " +
                "actor_user_id, created_at, ended_at"

        val SYSTEM_MATCH_SELECT =
            """
            SELECT e.entry_id, e.status, e.entry_revision, e.client_id, e.client_revision, e.audience,
                   e.approval_id, e.approval_revision, a.state AS approval_state, a.approval_revision AS approval_current_revision,
                   a.kind, a.origin, a.redirect,
                   e.provider_id, e.provider_revision, p.trust_revision AS provider_current_trust_revision,
                   (p.state = 'ACTIVE' AND p.revoked_at IS NULL) AS provider_active, p.system_enabled,
                   (p.metadata_expires_at IS NOT NULL AND p.metadata_expires_at <= clock_timestamp()) AS provider_expired,
                   clock_timestamp() AS evaluated_at
              FROM public.auth_system_entries e
              JOIN public.auth_entry_approvals a ON a.approval_id = e.approval_id
              JOIN public.auth_providers p ON p.id = e.provider_id
            """.trimIndent()

        val APPROVAL_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                AuthEntryApprovalRow(
                    approvalId = rs.getObject("approval_id", UUID::class.java),
                    side = rs.getString("side"),
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    providerRevision = rs.getLong("provider_revision"),
                    kind = rs.getString("kind"),
                    origin = rs.getString("origin"),
                    redirect = rs.getString("redirect"),
                    state = rs.getString("state"),
                    approvalRevision = rs.getLong("approval_revision"),
                    actorUserId = rs.getObject("actor_user_id", UUID::class.java),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                    endedAt = rs.getTimestamp("ended_at")?.toInstant(),
                )
            }

        val SYSTEM_MATCH_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                SystemEntryMatchRow(
                    entryId = rs.getObject("entry_id", UUID::class.java),
                    entryStatus = rs.getString("status"),
                    entryRevision = rs.getLong("entry_revision"),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    clientRevision = rs.getLong("client_revision"),
                    audience = rs.getString("audience"),
                    approvalId = rs.getObject("approval_id", UUID::class.java),
                    approvalRevision = rs.getLong("approval_revision"),
                    approvalState = rs.getString("approval_state"),
                    approvalCurrentRevision = rs.getLong("approval_current_revision"),
                    kind = rs.getString("kind"),
                    origin = rs.getString("origin"),
                    redirect = rs.getString("redirect"),
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    providerRevision = rs.getLong("provider_revision"),
                    providerCurrentTrustRevision = rs.getLong("provider_current_trust_revision"),
                    providerActive = rs.getBoolean("provider_active"),
                    providerSystemEnabled = rs.getBoolean("system_enabled"),
                    providerMetadataExpired = rs.getBoolean("provider_expired"),
                    evaluatedAt = rs.getTimestamp("evaluated_at").toInstant(),
                )
            }
    }
}
