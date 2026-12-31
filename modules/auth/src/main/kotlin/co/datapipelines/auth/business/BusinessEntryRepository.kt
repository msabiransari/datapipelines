package co.datapipelines.auth.business

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.util.UUID

/**
 * Primary-PostgreSQL JDBC repository for Business applications and client entry bindings (#1338, Business V4).
 *
 * Registered only in Business mode. Every statement is parameterized and reads primary. No row is deleted: an entry
 * ends with a new revision, and an application outlives every client in it.
 */
class BusinessEntryRepository(
    private val jdbc: JdbcTemplate,
) {
    fun currentInstallationId(): UUID? =
        jdbc
            .queryForList("SELECT installation_id FROM business_auth.installation WHERE singleton_key = 1", UUID::class.java)
            .singleOrNull()

    fun findApplicationForUpdate(
        installationId: UUID,
        appKey: UUID,
    ): BusinessApplicationRow? =
        jdbc
            .query(
                "SELECT $APP_COLUMNS FROM business_auth.applications WHERE installation_id = ? AND app_key = ? FOR UPDATE",
                APP_MAPPER,
                installationId,
                appKey,
            ).singleOrNull()

    /** Creates the application its founding client seeds; the key is the client's UUID and never changes. */
    fun insertApplication(
        installationId: UUID,
        foundingClientId: UUID,
    ): BusinessApplicationRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.applications (installation_id, app_key, founding_client_id)
                    VALUES (?, ?, ?)
                    RETURNING $APP_COLUMNS
                    """,
                    APP_MAPPER,
                    installationId,
                    foundingClientId,
                    foundingClientId,
                ).singleOrNull(),
        )

    fun insertEntry(draft: BusinessClientEntryDraft): BusinessClientEntryRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO business_auth.client_entries (
                        entry_id, installation_id, app_key, client_id, client_kind, client_revision,
                        provider_binding_id, provider_binding_revision, approval_id, approval_revision,
                        provider_id, provider_revision, audience, fixed_tenant_id
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING $ENTRY_COLUMNS
                    """,
                    ENTRY_MAPPER,
                    draft.entryId,
                    draft.installationId,
                    draft.appKey,
                    draft.clientId,
                    draft.clientKind,
                    draft.clientRevision,
                    draft.providerBindingId,
                    draft.providerBindingRevision,
                    draft.approvalId,
                    draft.approvalRevision,
                    draft.providerId,
                    draft.providerRevision,
                    draft.audience,
                    draft.fixedTenantId,
                ).singleOrNull(),
        )

    fun findEntry(
        entryId: UUID,
        forUpdate: Boolean = false,
    ): BusinessClientEntryRow? =
        jdbc
            .query(
                "SELECT $ENTRY_COLUMNS FROM business_auth.client_entries WHERE entry_id = ?" + if (forUpdate) " FOR UPDATE" else "",
                ENTRY_MAPPER,
                entryId,
            ).singleOrNull()

    /** The client's live entries, locked: the bind writer checks overlap and duplicates under the client lock. */
    fun liveEntriesOfClientForUpdate(clientId: UUID): List<BusinessClientEntryRow> =
        jdbc.query(
            "SELECT $ENTRY_COLUMNS FROM business_auth.client_entries " +
                "WHERE client_id = ? AND status = 'ACTIVE' ORDER BY entry_id FOR UPDATE",
            ENTRY_MAPPER,
            clientId,
        )

    /** The exact returns the client's live entries were approved for; read under the client row lock that every bind takes. */
    fun liveReturnsOfClient(clientId: UUID): Set<String> =
        jdbc
            .queryForList(
                """
                SELECT a.redirect
                  FROM business_auth.client_entries e
                  JOIN public.auth_entry_approvals a ON a.approval_id = e.approval_id
                 WHERE e.client_id = ? AND e.status = 'ACTIVE'
                """,
                String::class.java,
                clientId,
            ).map { checkNotNull(it) { "auth_entry_approvals.redirect is NOT NULL" } }
            .toSet()

    /**
     * Whether nothing of the installation has ever used the client: no entry of any status, no principal admission of any
     * status, and no application under its key. Read under the client row lock, which every bind and admission waits for.
     */
    fun isClientUnused(clientId: UUID): Boolean =
        jdbc.queryForObject(
            """
            SELECT NOT EXISTS (SELECT 1 FROM business_auth.client_entries WHERE client_id = ?)
               AND NOT EXISTS (SELECT 1 FROM business_auth.client_admissions WHERE client_id = ?)
               AND NOT EXISTS (SELECT 1 FROM business_auth.applications WHERE app_key = ?)
            """,
            Boolean::class.java,
            clientId,
            clientId,
            clientId,
        ) == true

    /** Every client that has ever had an entry in the application, with any fixed tenant of its live entries. */
    fun registrationsOfApplication(
        installationId: UUID,
        appKey: UUID,
    ): List<BusinessClientEntryRow> =
        jdbc.query(
            "SELECT $ENTRY_COLUMNS FROM business_auth.client_entries WHERE installation_id = ? AND app_key = ? ORDER BY entry_id",
            ENTRY_MAPPER,
            installationId,
            appKey,
        )

    /**
     * One keyset page of one client's entries by immutable id, each with its effective state: an ended entry reads
     * `ENDED`, a live entry whose approval was withdrawn `WITHDRAWN`, one whose provider trust moved on or ended
     * `SUPERSEDED`, otherwise `ACTIVE`. Asks for one more row than [limit].
     */
    fun pageEntries(
        clientId: UUID,
        afterEntryId: UUID?,
        limit: Int,
    ): List<Pair<BusinessClientEntryRow, String>> =
        jdbc.query(
            """
            SELECT ${ENTRY_COLUMNS.split(", ").joinToString(", ") { "e.$it" }},
                   CASE WHEN e.status <> 'ACTIVE' THEN 'ENDED'
                        WHEN a.state <> 'ACTIVE' THEN 'WITHDRAWN'
                        WHEN a.provider_revision <> p.trust_revision OR p.state <> 'ACTIVE' THEN 'SUPERSEDED'
                        ELSE 'ACTIVE' END AS effective_state
              FROM business_auth.client_entries e
              JOIN public.auth_entry_approvals a ON a.approval_id = e.approval_id
              JOIN public.auth_providers p ON p.id = e.provider_id
             WHERE e.client_id = ? AND (?::uuid IS NULL OR e.entry_id > ?::uuid)
             ORDER BY e.entry_id
             LIMIT ?
            """,
            { rs, _ -> mapEntry(rs) to rs.getString("effective_state") },
            clientId,
            afterEntryId,
            afterEntryId,
            limit + 1,
        )

    /** Whether the installation has never had an entry: the only state in which first use may bind (#1298). */
    fun isPristine(installationId: UUID): Boolean =
        jdbc.queryForObject(
            "SELECT NOT EXISTS (SELECT 1 FROM business_auth.client_entries WHERE installation_id = ?)",
            Boolean::class.java,
            installationId,
        ) == true

    /**
     * What is recorded for one entry end (#1338 for #1298): the receipt that stores exactly [BusinessEntryEndKey.resultRef]
     * with the transition it names, how many receipts store that result, and the fence epochs and admitted decisions of the
     * transition. Read under share locks; null when no receipt with a transition stores the result. This reads evidence and
     * compares it with [key]; the caller decides what it proves.
     */
    fun findEndClosure(key: BusinessEntryEndKey): BusinessEntryClosureRow? {
        val head = jdbc.query(END_RECEIPT_SELECT, endReceiptArguments(key), END_RECEIPT_MAPPER).singleOrNull() ?: return null
        val epochs =
            jdbc.query(
                "SELECT encode(fence_key, 'hex') AS k, advanced_epoch FROM public.write_transition_fences " +
                    "WHERE transition_id = ? ORDER BY 1",
                { rs, _ -> rs.getString("k") to rs.getLong("advanced_epoch") },
                head.transitionId,
            )
        val decisions =
            jdbc
                .queryForList(
                    "SELECT decision_id FROM public.write_transition_decisions WHERE transition_id = ? ORDER BY decision_id",
                    UUID::class.java,
                    head.transitionId,
                ).map { checkNotNull(it) { "write_transition_decisions.decision_id is NOT NULL" } }
        return head.copy(
            entryFenceClosed = closesFence(head.transitionId, key.fenceKey),
            closedFenceEpochs = epochs.toMap(),
            affectedDecisionIds = decisions,
        )
    }

    /** Whether the transition holds exactly this fence closed, at the epoch the transition recorded when it advanced it. */
    private fun closesFence(
        transitionId: UUID,
        fenceKey: ByteArray,
    ): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS (
                SELECT 1
                  FROM public.write_fences f
                  JOIN public.write_transition_fences link
                    ON link.fence_key = f.fence_key AND link.transition_id = f.transition_id AND link.advanced_epoch = f.epoch
                 WHERE f.fence_key = ? AND f.closed AND f.transition_id = ?
            )
            """,
            Boolean::class.java,
            fenceKey,
            transitionId,
        ) == true

    private fun endReceiptArguments(key: BusinessEntryEndKey) =
        PreparedStatementSetter { ps ->
            listOf(
                key.commandKind,
                key.resultRevision,
                key.authorityNamespace,
                key.authorityNamespace,
                key.authorityKind,
                key.authorityId,
                key.commandKind,
                key.resultRef,
            ).forEachIndexed { index, value -> ps.setObject(index + 1, value) }
        }

    /** Ends exactly the entry at [expectedRevision]; null when it moved on or already ended. */
    fun endEntry(
        entryId: UUID,
        expectedRevision: Long,
    ): BusinessClientEntryRow? =
        jdbc
            .query(
                """
                UPDATE business_auth.client_entries
                   SET status = 'ENDED', entry_revision = entry_revision + 1, ended_at = clock_timestamp()
                 WHERE entry_id = ? AND status = 'ACTIVE' AND entry_revision = ?
                RETURNING $ENTRY_COLUMNS
                """,
                ENTRY_MAPPER,
                entryId,
                expectedRevision,
            ).singleOrNull()

    /**
     * The live entries that the exact request names, with everything resolution checks, at most two rows (#1338): the
     * resolver denies an ambiguous request. Rows that would resolve sort first.
     */
    @Suppress("LongParameterList")
    fun matchEntries(
        clientId: UUID,
        providerId: UUID,
        audience: String,
        kind: String,
        origin: String?,
        redirect: String,
        fixedTenantId: UUID?,
    ): List<BusinessEntryMatchRow> =
        jdbc.query(
            """
            $MATCH_SELECT
             WHERE e.status = 'ACTIVE' AND e.client_id = ? AND e.provider_id = ? AND e.audience = ?
               AND a.kind = ? AND a.origin IS NOT DISTINCT FROM ? AND a.redirect = ?
               AND e.fixed_tenant_id IS NOT DISTINCT FROM ?
             ORDER BY (a.state = 'ACTIVE' AND a.provider_revision = p.trust_revision AND p.state = 'ACTIVE' AND b.state = 'ACTIVE') DESC,
                      e.entry_id
             LIMIT 2
            """,
            MATCH_MAPPER,
            clientId,
            providerId,
            audience,
            kind,
            origin,
            redirect,
            fixedTenantId,
        )

    /** The one entry an earlier resolution pinned, joined as [matchEntries] joins it. */
    fun findMatch(entryId: UUID): BusinessEntryMatchRow? =
        jdbc.query("$MATCH_SELECT WHERE e.entry_id = ?", MATCH_MAPPER, entryId).singleOrNull()

    private companion object {
        const val APP_COLUMNS = "installation_id, app_key, founding_client_id, created_at"
        const val ENTRY_COLUMNS =
            "entry_id, installation_id, app_key, client_id, client_kind, client_revision, provider_binding_id, " +
                "provider_binding_revision, approval_id, approval_revision, provider_id, provider_revision, audience, " +
                "fixed_tenant_id, status, entry_revision, created_at, ended_at"

        val MATCH_SELECT =
            """
            SELECT e.entry_id, e.installation_id, e.app_key, e.client_id, e.client_kind, e.client_revision,
                   e.provider_binding_id, e.provider_binding_revision, e.approval_id, e.approval_revision,
                   e.provider_id, e.provider_revision, e.audience, e.fixed_tenant_id, e.status, e.entry_revision,
                   e.created_at, e.ended_at,
                   a.state AS approval_state, a.approval_revision AS approval_current_revision, a.origin, a.redirect,
                   (p.state = 'ACTIVE' AND p.revoked_at IS NULL) AS provider_active, p.protocol AS provider_protocol,
                   p.trust_revision AS provider_current_trust_revision,
                   (p.metadata_expires_at IS NOT NULL AND p.metadata_expires_at <= clock_timestamp()) AS provider_expired,
                   (c.enabled AND c.state = 'ACTIVE') AS client_active, c.browser_origin,
                   (b.state = 'ACTIVE') AS binding_active,
                   EXISTS (SELECT 1 FROM business_auth.client_redirects r
                            WHERE r.client_id = e.client_id AND r.exact_uri = a.redirect AND r.state = 'ACTIVE') AS redirect_active,
                   EXISTS (SELECT 1 FROM business_auth.client_audiences ca
                            WHERE ca.client_id = e.client_id AND ca.audience = e.audience AND ca.state = 'ACTIVE') AS audience_active,
                   CASE WHEN e.fixed_tenant_id IS NULL THEN NULL ELSE (t.status = 'ACTIVE') END AS tenant_active,
                   i.service_state, (i.installation_id = e.installation_id) AS installation_current,
                   clock_timestamp() AS evaluated_at
              FROM business_auth.client_entries e
              JOIN public.auth_entry_approvals a ON a.approval_id = e.approval_id
              JOIN public.auth_providers p ON p.id = e.provider_id
              JOIN business_auth.clients c ON c.id = e.client_id
              JOIN business_auth.provider_bindings b ON b.id = e.provider_binding_id
              JOIN business_auth.installation i ON i.singleton_key = 1
              LEFT JOIN business_auth.tenants t ON t.id = e.fixed_tenant_id
            """.trimIndent()

        /** The receipt and transition of one end; `matches` says both are that end's own command, revision and authority. */
        val END_RECEIPT_SELECT =
            """
            SELECT r.state AS receipt_state, t.transition_id, t.state AS transition_state,
                   (SELECT count(*) FROM business_auth.command_receipts same WHERE same.result_ref = r.result_ref) AS receipts,
                   (r.command_kind = ? AND r.result_revision = ?
                    AND t.action = 'authority.invalidate' AND t.namespace = ?
                    AND t.authority_namespace = ? AND t.authority_kind = ? AND t.authority_id = ?
                    AND t.target_ref = 'registry:' || ? || ':' || r.command_identity_key) IS TRUE AS matches
              FROM business_auth.command_receipts r
              JOIN public.write_transitions t ON t.transition_id = r.transition_id
             WHERE r.result_ref = ?
             ORDER BY r.created_at, r.id
             LIMIT 1
               FOR SHARE OF r, t
            """.trimIndent()

        val END_RECEIPT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessEntryClosureRow(
                    receiptState = rs.getString("receipt_state"),
                    receiptCount = rs.getLong("receipts"),
                    matchesEnd = rs.getBoolean("matches"),
                    transitionId = rs.getObject("transition_id", UUID::class.java),
                    transitionState = rs.getString("transition_state"),
                    entryFenceClosed = false,
                    closedFenceEpochs = emptyMap(),
                    affectedDecisionIds = emptyList(),
                )
            }

        val APP_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessApplicationRow(
                    installationId = rs.getObject("installation_id", UUID::class.java),
                    appKey = rs.getObject("app_key", UUID::class.java),
                    foundingClientId = rs.getObject("founding_client_id", UUID::class.java),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                )
            }

        fun mapEntry(rs: ResultSet): BusinessClientEntryRow =
            BusinessClientEntryRow(
                entryId = rs.getObject("entry_id", UUID::class.java),
                installationId = rs.getObject("installation_id", UUID::class.java),
                appKey = rs.getObject("app_key", UUID::class.java),
                clientId = rs.getObject("client_id", UUID::class.java),
                clientKind = rs.getString("client_kind"),
                clientRevision = rs.getLong("client_revision"),
                providerBindingId = rs.getObject("provider_binding_id", UUID::class.java),
                providerBindingRevision = rs.getLong("provider_binding_revision"),
                approvalId = rs.getObject("approval_id", UUID::class.java),
                approvalRevision = rs.getLong("approval_revision"),
                providerId = rs.getObject("provider_id", UUID::class.java),
                providerRevision = rs.getLong("provider_revision"),
                audience = rs.getString("audience"),
                fixedTenantId = rs.getObject("fixed_tenant_id", UUID::class.java),
                status = rs.getString("status"),
                entryRevision = rs.getLong("entry_revision"),
                createdAt = rs.getTimestamp("created_at").toInstant(),
                endedAt = rs.getTimestamp("ended_at")?.toInstant(),
            )

        val ENTRY_MAPPER = RowMapper { rs: ResultSet, _: Int -> mapEntry(rs) }

        val MATCH_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                BusinessEntryMatchRow(
                    entry = mapEntry(rs),
                    approvalState = rs.getString("approval_state"),
                    approvalCurrentRevision = rs.getLong("approval_current_revision"),
                    origin = rs.getString("origin"),
                    redirect = rs.getString("redirect"),
                    providerActive = rs.getBoolean("provider_active"),
                    providerProtocol = rs.getString("provider_protocol"),
                    providerCurrentTrustRevision = rs.getLong("provider_current_trust_revision"),
                    providerMetadataExpired = rs.getBoolean("provider_expired"),
                    clientActive = rs.getBoolean("client_active"),
                    clientBrowserOrigin = rs.getString("browser_origin"),
                    bindingActive = rs.getBoolean("binding_active"),
                    redirectActive = rs.getBoolean("redirect_active"),
                    audienceActive = rs.getBoolean("audience_active"),
                    tenantActive = rs.getObject("tenant_active") as Boolean?,
                    serviceState = rs.getString("service_state"),
                    installationCurrent = rs.getBoolean("installation_current"),
                    evaluatedAt = rs.getTimestamp("evaluated_at").toInstant(),
                )
            }
    }
}
