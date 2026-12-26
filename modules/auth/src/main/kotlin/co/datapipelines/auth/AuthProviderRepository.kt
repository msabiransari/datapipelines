package co.datapipelines.auth

import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.auth.business.BusinessReductionTarget
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** The one log line of a refused attempt: the registration ID and nothing about why, who or what was presented. */
internal const val UNVERIFIED_SIGN_IN_REFUSED = "event=auth.provider.sign_in_refused registration_id={}"

/**
 * The one rule for "this registration may be signed in through" beyond its own state (#1337 r14 N2): its identity namespace
 * is verified at the revision [row] carries. A missing, disputed or quarantined namespace row answers false.
 */
internal fun AuthProviderRepository.hasVerifiedNamespace(row: AuthProviderRow): Boolean =
    findProviderNamespace(row.id, row.revision)?.isVerified == true

/**
 * Primary-PostgreSQL JDBC repository for the shared identity provider registry (#1293 A01b, V77).
 *
 * Bypasses [AuthCache] on every read and write so provider disablement, revocation, metadata
 * expiry, and revision changes take effect immediately across all replicas.
 * `public.auth_registry_audit` is strictly INSERT-ONLY (`AuthRegistryAuditAppendOnlyTest`).
 */
@Suppress("TooManyFunctions", "LargeClass") // one focused SQL statement per registry or namespace operation
class AuthProviderRepository(
    private val jdbc: JdbcTemplate,
    private val objectMapper: ObjectMapper,
) : ProviderNamespaceBackfillHistory {
    private val providerMapper = RowMapper { rs: ResultSet, _: Int -> mapProvider(rs) }

    fun readRegistryState(): AuthRegistryStateRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    SELECT singleton_key, initialized, initialized_at, config_import_digest,
                           config_drift_detected, config_drift_summary, registry_revision, updated_at
                      FROM public.auth_registry_state
                     WHERE singleton_key = 1
                    """,
                    STATE_MAPPER,
                ).singleOrNull(),
        ) { "public.auth_registry_state singleton row is missing" }

    /** Whether the one-time import committed; a registry not seeded yet has not. Unlocked, so recheck under the lock. */
    fun isRegistryInitialized(): Boolean =
        jdbc
            .queryForList("SELECT initialized FROM public.auth_registry_state WHERE singleton_key = 1", Boolean::class.java)
            .singleOrNull() == true

    fun lockRegistryStateForUpdate(): AuthRegistryStateRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    SELECT singleton_key, initialized, initialized_at, config_import_digest,
                           config_drift_detected, config_drift_summary, registry_revision, updated_at
                      FROM public.auth_registry_state
                     WHERE singleton_key = 1
                       FOR UPDATE
                    """,
                    STATE_MAPPER,
                ).singleOrNull(),
        ) { "public.auth_registry_state singleton row is missing" }

    fun ensureRegistryStateSeeded() {
        jdbc.update(
            """
            INSERT INTO public.auth_registry_state (singleton_key, initialized, registry_revision)
            VALUES (1, FALSE, 1)
            ON CONFLICT (singleton_key) DO NOTHING
            """,
        )
    }

    fun bumpRegistryRevision(): Long =
        requireNotNull(
            jdbc.queryForObject(
                """
                UPDATE public.auth_registry_state
                   SET registry_revision = registry_revision + 1,
                       updated_at = clock_timestamp()
                 WHERE singleton_key = 1
                RETURNING registry_revision
                """,
                Long::class.java,
            ),
        )

    fun markConfigImported(digest: String): AuthRegistryStateRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    UPDATE public.auth_registry_state
                       SET initialized = TRUE,
                           initialized_at = clock_timestamp(),
                           config_import_digest = ?,
                           config_drift_detected = FALSE,
                           config_drift_summary = NULL,
                           registry_revision = registry_revision + 1,
                           updated_at = clock_timestamp()
                     WHERE singleton_key = 1
                    RETURNING singleton_key, initialized, initialized_at, config_import_digest,
                              config_drift_detected, config_drift_summary, registry_revision, updated_at
                    """,
                    STATE_MAPPER,
                    digest,
                ).singleOrNull(),
        )

    fun recordConfigDrift(
        detected: Boolean,
        summary: String?,
    ): AuthRegistryStateRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    UPDATE public.auth_registry_state
                       SET config_drift_detected = ?,
                           config_drift_summary = ?,
                           updated_at = clock_timestamp()
                     WHERE singleton_key = 1
                    RETURNING singleton_key, initialized, initialized_at, config_import_digest,
                              config_drift_detected, config_drift_summary, registry_revision, updated_at
                    """,
                    STATE_MAPPER,
                    detected,
                    if (detected) summary else null,
                ).singleOrNull(),
        )

    fun findProviderById(id: UUID): AuthProviderRow? = jdbc.query("$SELECT_PROVIDER WHERE id = ?", providerMapper, id).singleOrNull()

    fun findProviderByIdForUpdate(id: UUID): AuthProviderRow? =
        jdbc.query("$SELECT_PROVIDER WHERE id = ? FOR UPDATE", providerMapper, id).singleOrNull()

    fun findProviderByIdForShare(id: UUID): AuthProviderRow? =
        jdbc.query("$SELECT_PROVIDER WHERE id = ? FOR SHARE", providerMapper, id).singleOrNull()

    fun findProviderByRegistrationId(registrationId: String): AuthProviderRow? =
        jdbc.query("$SELECT_PROVIDER WHERE registration_id = ?", providerMapper, registrationId).singleOrNull()

    fun findProviderByIssuerUri(issuerUri: String): AuthProviderRow? =
        jdbc.query("$SELECT_PROVIDER WHERE issuer_uri = ?", providerMapper, issuerUri).singleOrNull()

    fun listProviders(
        limit: Int = 100,
        offset: Int = 0,
    ): List<AuthProviderRow> =
        jdbc.query("$SELECT_PROVIDER ORDER BY created_at ASC, id ASC LIMIT ? OFFSET ?", providerMapper, limit, offset)

    fun listActiveSystemProviders(): List<AuthProviderRow> =
        jdbc.query(
            "$SELECT_PROVIDER WHERE state = 'ACTIVE' AND system_enabled = TRUE AND revoked_at IS NULL ORDER BY registration_id ASC",
            providerMapper,
        )

    fun listEligibleBusinessProviders(): List<AuthProviderRow> =
        jdbc.query(
            "$SELECT_PROVIDER WHERE state = 'ACTIVE' AND protocol = 'oidc' AND revoked_at IS NULL ORDER BY registration_id ASC",
            providerMapper,
        )

    /**
     * One bounded page of active, non-reserved OIDC providers whose metadata is due for renewal at or before [dueBy]
     * (#1411 D3, D12), ordered by database `id` starting after [afterId] and wrapping to the lowest `id`.
     */
    fun listDueOidcProviders(
        dueBy: Instant,
        afterId: UUID?,
        limit: Int = 10,
    ): List<AuthProviderRow> {
        val reserved = RESERVED_PROVIDER_NAMES_SORTED
        val reservedPlaceholders = reserved.joinToString(", ") { "?" }
        val baseWhere =
            """
            $SELECT_PROVIDER
             WHERE state = 'ACTIVE'
               AND revoked_at IS NULL
               AND protocol = 'oidc'
               AND metadata_expires_at IS NOT NULL
               AND metadata_expires_at <= ?
               AND registration_id NOT IN ($reservedPlaceholders)
            """.trimIndent()
        return if (afterId == null) {
            jdbc.query(
                "$baseWhere\n ORDER BY id ASC\n LIMIT ?",
                PreparedStatementSetter { ps ->
                    var idx = 1
                    ps.setTimestamp(idx++, Timestamp.from(dueBy))
                    reserved.forEach { ps.setString(idx++, it) }
                    ps.setInt(idx, limit)
                },
                providerMapper,
            )
        } else {
            jdbc.query(
                "$baseWhere\n ORDER BY (id > ?) DESC, id ASC\n LIMIT ?",
                PreparedStatementSetter { ps ->
                    var idx = 1
                    ps.setTimestamp(idx++, Timestamp.from(dueBy))
                    reserved.forEach { ps.setString(idx++, it) }
                    ps.setObject(idx++, afterId)
                    ps.setInt(idx, limit)
                },
                providerMapper,
            )
        }
    }

    /**
     * Guarded expiry-only renewal write (#1411 D5, D8): advances `metadata_expires_at` and `updated_at` only while
     * `revision`, `metadata_expires_at` and active state still match what was observed before the outbound fetch.
     * Leaves `revision`, `trust_revision`, `current_version`, credentials and version/namespace rows untouched.
     */
    fun renewProviderMetadataExpiry(
        providerId: UUID,
        expectedRevision: Long,
        expectedExpiresAt: Instant,
        newExpiresAt: Instant,
    ): Int =
        jdbc.update(
            """
            UPDATE public.auth_providers
               SET metadata_expires_at = ?,
                   updated_at = clock_timestamp()
             WHERE id = ?
               AND revision = ?
               AND metadata_expires_at = ?
               AND state = 'ACTIVE'
               AND revoked_at IS NULL
            """.trimIndent(),
            Timestamp.from(newExpiresAt),
            providerId,
            expectedRevision,
            Timestamp.from(expectedExpiresAt),
        )

    fun countActiveSystemProviders(): Long =
        requireNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM public.auth_providers WHERE state = 'ACTIVE' AND system_enabled = TRUE AND revoked_at IS NULL",
                Long::class.java,
            ),
        )

    /**
     * The OTHER providers a System sign-in could use at [now] (#1293 round 5, R5-D12): active, System-enabled, not revoked,
     * metadata not expired at [now] (a bound parameter), [excludedId] left out. One without a verified namespace at its
     * current revision completes no sign-in (#1337 r14 N2), so it is no remaining method.
     */
    fun countOtherUsableSystemProviders(
        excludedId: UUID,
        now: Instant,
    ): Long =
        requireNotNull(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM public.auth_providers p
                 WHERE p.state = 'ACTIVE' AND p.system_enabled = TRUE AND p.revoked_at IS NULL
                   AND (p.metadata_expires_at IS NULL OR p.metadata_expires_at > ?)
                   AND p.id <> ?
                   AND EXISTS (
                       SELECT 1 FROM public.auth_provider_namespaces ns
                        WHERE ns.provider_id = p.id AND ns.provider_revision = p.revision AND ns.state = 'VERIFIED'
                   )
                """.trimIndent(),
                Long::class.java,
                Timestamp.from(now),
                excludedId,
            ),
        )

    fun insertProvider(row: AuthProviderRow): AuthProviderRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO public.auth_providers (
                        id, registration_id, protocol, state, system_enabled, display_name,
                        issuer_uri, discovery_uri, jwks_uri, authorization_uri, token_uri, user_info_uri,
                        user_name_attribute, emails_uri, scopes_json, picture_hosts_json,
                        trust_email_without_verified_claim, approved_redirects_json, approved_origins_json,
                        callback_uri, client_id, credential_ref, credential_version, client_secret_sealed,
                        encryption_key_version, owner_id, current_version, revision, trust_revision, metadata_expires_at, revoked_at
                    ) VALUES (
                        ?, ?, ?, ?, ?, ?,
                        ?, ?, ?, ?, ?, ?,
                        ?, ?, ?::jsonb, ?::jsonb,
                        ?, ?::jsonb, ?::jsonb,
                        ?, ?, ?, ?, ?,
                        ?, ?, ?, ?, ?, ?, ?
                    )
                    RETURNING $PROVIDER_COLUMNS
                    """,
                    providerMapper,
                    row.id,
                    row.registrationId,
                    row.protocol,
                    row.state,
                    row.systemEnabled,
                    row.displayName,
                    row.issuerUri,
                    row.discoveryUri,
                    row.jwksUri,
                    row.authorizationUri,
                    row.tokenUri,
                    row.userInfoUri,
                    row.userNameAttribute,
                    row.emailsUri,
                    toJson(row.scopes),
                    toJson(row.pictureHosts),
                    row.trustEmailWithoutVerifiedClaim,
                    toJson(row.approvedRedirects),
                    toJson(row.approvedOrigins),
                    row.callbackUri,
                    row.clientId,
                    row.credentialRef,
                    row.credentialVersion,
                    row.clientSecretSealed,
                    row.encryptionKeyVersion?.toShort(),
                    row.ownerId,
                    row.currentVersion,
                    row.revision,
                    row.trustRevision,
                    row.metadataExpiresAt?.let(Timestamp::from),
                    row.revokedAt?.let(Timestamp::from),
                ).singleOrNull(),
        )

    fun updateProvider(row: AuthProviderRow): AuthProviderRow =
        requireNotNull(
            jdbc
                .query(
                    UPDATE_PROVIDER_SQL,
                    providerMapper,
                    row.state,
                    row.systemEnabled,
                    row.displayName,
                    row.issuerUri,
                    row.discoveryUri,
                    row.jwksUri,
                    row.authorizationUri,
                    row.tokenUri,
                    row.userInfoUri,
                    row.userNameAttribute,
                    row.emailsUri,
                    toJson(row.scopes),
                    toJson(row.pictureHosts),
                    row.trustEmailWithoutVerifiedClaim,
                    toJson(row.approvedRedirects),
                    toJson(row.approvedOrigins),
                    row.callbackUri,
                    row.clientId,
                    row.credentialRef,
                    row.credentialVersion,
                    row.clientSecretSealed,
                    row.encryptionKeyVersion?.toShort(),
                    row.ownerId,
                    row.currentVersion,
                    row.trustRevision,
                    row.metadataExpiresAt?.let(Timestamp::from),
                    row.revokedAt?.let(Timestamp::from),
                    row.id,
                ).singleOrNull(),
        )

    @Suppress("LongParameterList")
    fun insertProviderVersion(
        providerId: UUID,
        revision: Long,
        metadataDigest: String,
        metadataMap: Map<String, Any?>,
        jwksDigest: String?,
        validatedAt: Instant,
        expiresAt: Instant?,
    ): AuthProviderVersionRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO public.auth_provider_versions (
                        provider_id, revision, metadata_digest, metadata_json, jwks_digest, validated_at, expires_at
                    ) VALUES (?, ?, ?, ?::jsonb, ?, ?, ?)
                    RETURNING provider_id, revision, metadata_digest, metadata_json::text AS metadata_json,
                              jwks_digest, validated_at, expires_at
                    """,
                    VERSION_MAPPER,
                    providerId,
                    revision,
                    metadataDigest,
                    objectMapper.writeValueAsString(metadataMap),
                    jwksDigest,
                    Timestamp.from(validatedAt),
                    expiresAt?.let(Timestamp::from),
                ).singleOrNull(),
        )

    /**
     * The provider, the registry revision and the version row the provider names, in ONE statement (#1293 round 5, R5-D8),
     * so resolve never pairs a provider row with a version or registry state read at another moment. Null when the provider
     * (or the registry state row) is absent.
     */
    fun findProviderSnapshot(providerId: UUID): AuthProviderSnapshot? =
        jdbc
            .query(
                """
                SELECT p.*, s.registry_revision AS snapshot_registry_revision,
                       v.provider_id IS NOT NULL AS snapshot_version_present,
                       v.metadata_digest AS snapshot_metadata_digest, v.jwks_digest AS snapshot_jwks_digest
                  FROM ($SELECT_PROVIDER WHERE id = ?) p
                  JOIN public.auth_registry_state s ON s.singleton_key = 1
                  LEFT JOIN public.auth_provider_versions v ON v.provider_id = p.id AND v.revision = p.current_version
                """,
                RowMapper { rs: ResultSet, _: Int ->
                    AuthProviderSnapshot(
                        provider = mapProvider(rs),
                        registryRevision = rs.getLong("snapshot_registry_revision"),
                        versionPresent = rs.getBoolean("snapshot_version_present"),
                        metadataDigest = rs.getString("snapshot_metadata_digest"),
                        jwksDigest = rs.getString("snapshot_jwks_digest"),
                    )
                },
                providerId,
            ).singleOrNull()

    /** Persists a provider's resolved identity namespace for one trust revision (#1337, V78). */
    fun upsertProviderNamespace(row: AuthProviderNamespaceRow): AuthProviderNamespaceRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO public.auth_provider_namespaces (
                        provider_id, provider_revision, namespace_kind, namespace_value,
                        subject_rule_id, evidence_revision, state
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (provider_id, provider_revision) DO UPDATE
                       SET namespace_kind = EXCLUDED.namespace_kind,
                           namespace_value = EXCLUDED.namespace_value,
                           subject_rule_id = EXCLUDED.subject_rule_id,
                           evidence_revision = EXCLUDED.evidence_revision,
                           state = EXCLUDED.state,
                           updated_at = clock_timestamp()
                    RETURNING provider_id, provider_revision, namespace_kind, namespace_value,
                              subject_rule_id, evidence_revision, state, created_at, updated_at
                    """,
                    NAMESPACE_MAPPER,
                    row.providerId,
                    row.providerRevision,
                    row.namespaceKind.wire,
                    row.namespaceValue,
                    row.subjectRuleId,
                    row.evidenceRevision,
                    row.state,
                ).singleOrNull(),
        )

    fun findProviderNamespace(
        providerId: UUID,
        providerRevision: Long,
    ): AuthProviderNamespaceRow? =
        jdbc
            .query(
                """
                SELECT provider_id, provider_revision, namespace_kind, namespace_value,
                       subject_rule_id, evidence_revision, state, created_at, updated_at
                  FROM public.auth_provider_namespaces
                 WHERE provider_id = ? AND provider_revision = ?
                """,
                NAMESPACE_MAPPER,
                providerId,
                providerRevision,
            ).singleOrNull()

    /**
     * The validated metadata pin of [providerId] at [version] (#1293 version row): its digest and the issuer it names.
     * Null when no such version row exists.
     */
    fun findPinnedMetadata(
        providerId: UUID,
        version: Long,
    ): PinnedProviderMetadata? =
        jdbc
            .query(
                """
                SELECT revision, metadata_digest, metadata_json ->> 'issuer' AS issuer
                  FROM public.auth_provider_versions
                 WHERE provider_id = ? AND revision = ?
                """,
                { rs, _ -> PinnedProviderMetadata(rs.getLong("revision"), rs.getString("metadata_digest"), rs.getString("issuer")) },
                providerId,
                version,
            ).singleOrNull()

    /** Providers with no namespace row at their current management revision, oldest first (#1337 r3 D2, offline backfill). */
    override fun findProvidersWithoutNamespace(): List<AuthProviderRow> =
        jdbc.query(
            """
            $SELECT_PROVIDER p
             WHERE NOT EXISTS (
                   SELECT 1 FROM public.auth_provider_namespaces n
                    WHERE n.provider_id = p.id AND n.provider_revision = p.revision
             )
             ORDER BY created_at ASC, id ASC
            """,
            providerMapper,
        )

    /**
     * The credential spaces a trust change of [providerId] could split: those of its own bindings and, through its
     * [current] mapping, those an alias of the same space reserved. Inactive, quarantined and revoked bindings count.
     */
    fun findReservedNamespaces(
        providerId: UUID,
        current: AuthProviderNamespaceRow?,
    ): Set<ReservedNamespace> =
        jdbc
            .query(
                """
                SELECT DISTINCT namespace_kind, namespace_value
                  FROM public.auth_identity_bindings
                 WHERE provider_id = ?
                    OR (namespace_kind = ? AND namespace_value = ?)
                """,
                { rs, _ -> ReservedNamespace(NamespaceKind.fromWire(rs.getString(1)), rs.getString(2)) },
                providerId,
                current?.namespaceKind?.wire,
                current?.namespaceValue,
            ).toSet()

    fun findLatestProviderVersion(providerId: UUID): AuthProviderVersionRow? =
        jdbc
            .query(
                """
                SELECT provider_id, revision, metadata_digest, metadata_json::text AS metadata_json,
                       jwks_digest, validated_at, expires_at
                  FROM public.auth_provider_versions
                 WHERE provider_id = ?
                 ORDER BY revision DESC
                 LIMIT 1
                """,
                VERSION_MAPPER,
                providerId,
            ).singleOrNull()

    fun listProviderVersions(providerId: UUID): List<AuthProviderVersionRow> =
        jdbc.query(
            """
            SELECT provider_id, revision, metadata_digest, metadata_json::text AS metadata_json,
                   jwks_digest, validated_at, expires_at
              FROM public.auth_provider_versions
             WHERE provider_id = ?
             ORDER BY revision DESC
            """,
            VERSION_MAPPER,
            providerId,
        )

    fun findCommand(commandIdentityKey: String): AuthRegistryCommandRow? =
        jdbc
            .query(
                """
                SELECT id, command_identity_key, actor_user_id, command_kind, request_digest, state,
                       transition_id, result_ref, result_revision, correlation_id, created_at, updated_at
                  FROM public.auth_registry_commands
                 WHERE command_identity_key = ?
                """,
                COMMAND_MAPPER,
                commandIdentityKey,
            ).singleOrNull()

    @Suppress("LongParameterList")
    fun insertCommand(
        commandIdentityKey: String,
        actorUserId: UUID,
        commandKind: String,
        requestDigest: String,
        state: String,
        transitionId: UUID?,
        resultRef: String?,
        resultRevision: Long?,
        correlationId: UUID,
    ): AuthRegistryCommandRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO public.auth_registry_commands (
                        id, command_identity_key, actor_user_id, command_kind, request_digest, state,
                        transition_id, result_ref, result_revision, correlation_id
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING id, command_identity_key, actor_user_id, command_kind, request_digest, state,
                              transition_id, result_ref, result_revision, correlation_id, created_at, updated_at
                    """,
                    COMMAND_MAPPER,
                    UUID.randomUUID(),
                    commandIdentityKey,
                    actorUserId,
                    commandKind,
                    requestDigest,
                    state,
                    transitionId,
                    resultRef,
                    resultRevision,
                    correlationId,
                ).singleOrNull(),
        )

    fun completeCommand(
        commandIdentityKey: String,
        state: String,
        transitionId: UUID?,
        resultRef: String?,
        resultRevision: Long?,
    ): Int =
        jdbc.update(
            """
            UPDATE public.auth_registry_commands
               SET state = ?,
                   transition_id = COALESCE(?, transition_id),
                   result_ref = COALESCE(?, result_ref),
                   result_revision = COALESCE(?, result_revision),
                   updated_at = clock_timestamp()
             WHERE command_identity_key = ?
            """,
            state,
            transitionId,
            resultRef,
            resultRevision,
            commandIdentityKey,
        )

    /** The receipt of the registry command that recorded [transitionId] (#1293 round 2, R2-D5). */
    fun findCommandByTransition(
        transitionId: UUID,
        forUpdate: Boolean = false,
    ): AuthRegistryCommandRow? =
        jdbc
            .query(
                """
                SELECT id, command_identity_key, actor_user_id, command_kind, request_digest, state,
                       transition_id, result_ref, result_revision, correlation_id, created_at, updated_at
                  FROM public.auth_registry_commands
                 WHERE transition_id = ?
                """ + if (forUpdate) " FOR UPDATE" else "",
                COMMAND_MAPPER,
                transitionId,
            ).singleOrNull()

    /** Settles a pending receipt once; a settled one keeps its state. */
    fun settleCommand(
        id: UUID,
        state: String,
        resultRef: String?,
    ): Int =
        jdbc.update(
            """
            UPDATE public.auth_registry_commands
               SET state = ?, result_ref = COALESCE(?, result_ref), updated_at = clock_timestamp()
             WHERE id = ? AND state = 'PENDING'
            """,
            state,
            resultRef,
            id,
        )

    /** The System transition recorded under [targetRef], which names exactly one registry command. */
    fun findTransitionId(targetRef: String): UUID? =
        jdbc
            .queryForList(
                "SELECT transition_id FROM public.write_transitions WHERE namespace = 'system' AND target_ref = ?",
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

    fun currentDbTime(): Instant = requireNotNull(jdbc.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)).toInstant()

    /** Holds the registry singleton against a concurrent registry command while a transition completes. */
    fun lockRegistryStateForShare(): AuthRegistryStateRow? =
        jdbc
            .query(
                """
                SELECT singleton_key, initialized, initialized_at, config_import_digest,
                       config_drift_detected, config_drift_summary, registry_revision, updated_at
                  FROM public.auth_registry_state
                 WHERE singleton_key = 1
                   FOR SHARE
                """,
                STATE_MAPPER,
            ).singleOrNull()

    /** The provider row's current pin; only the System targets are readable here. */
    fun findProviderPin(
        target: BusinessReductionTarget,
        id: UUID,
    ): BusinessReductionPin? {
        require(target.isSystem) { "Only a System row is read by the System registry" }
        return jdbc
            .query(
                "SELECT ${target.stateExpression}, ${target.revisionColumn} FROM ${target.table} WHERE ${target.idColumn} = ?",
                { rs, _ -> BusinessReductionPin(target, id, rs.getString(1), rs.getLong(2)) },
                id,
            ).singleOrNull()
    }

    /** Whether the provider row still has the exact state and revision a registry command wrote. */
    fun matchesProviderPin(pin: BusinessReductionPin): Boolean = pin.target.isSystem && findProviderPin(pin.target, pin.id) == pin

    override fun recordNamespaceBackfill(row: AuthProviderNamespaceRow) {
        appendAudit(
            correlationId = UUID.randomUUID(),
            actorUserId = null,
            providerId = row.providerId,
            action = ProviderNamespaceBackfill.ACTION,
            outcome = "ALLOWED",
            reasonCode = "namespace_backfilled",
            beforeRevision = row.providerRevision,
            afterRevision = row.providerRevision,
            details = mapOf("namespace_kind" to row.namespaceKind.wire, "namespace_state" to row.state),
        )
    }

    /** Append-only insert into `public.auth_registry_audit`. Never UPDATE or DELETE audit rows. */
    @Suppress("LongParameterList")
    fun appendAudit(
        correlationId: UUID,
        actorUserId: UUID?,
        providerId: UUID?,
        action: String,
        outcome: String,
        reasonCode: String,
        beforeRevision: Long? = null,
        afterRevision: Long? = null,
        details: Map<String, Any?> = emptyMap(),
        approvalId: UUID? = null,
    ): AuthRegistryAuditRow =
        requireNotNull(
            jdbc
                .query(
                    """
                    INSERT INTO public.auth_registry_audit (
                        id, correlation_id, actor_user_id, provider_id, action, outcome,
                        reason_code, before_revision, after_revision, details_json, approval_id
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                    RETURNING id, correlation_id, actor_user_id, provider_id, action, outcome,
                              reason_code, before_revision, after_revision,
                              details_json::text AS details_json, created_at, approval_id
                    """,
                    AUDIT_MAPPER,
                    UUID.randomUUID(),
                    correlationId,
                    actorUserId,
                    providerId,
                    action,
                    outcome,
                    reasonCode,
                    beforeRevision,
                    afterRevision,
                    objectMapper.writeValueAsString(details),
                    approvalId,
                ).singleOrNull(),
        )

    fun listAudit(
        providerId: UUID? = null,
        limit: Int = 100,
    ): List<AuthRegistryAuditRow> =
        if (providerId == null) {
            jdbc.query(
                """
                SELECT id, correlation_id, actor_user_id, provider_id, action, outcome,
                       reason_code, before_revision, after_revision,
                       details_json::text AS details_json, created_at, approval_id
                  FROM public.auth_registry_audit
                 ORDER BY created_at DESC, id DESC
                 LIMIT ?
                """,
                AUDIT_MAPPER,
                limit,
            )
        } else {
            jdbc.query(
                """
                SELECT id, correlation_id, actor_user_id, provider_id, action, outcome,
                       reason_code, before_revision, after_revision,
                       details_json::text AS details_json, created_at, approval_id
                  FROM public.auth_registry_audit
                 WHERE provider_id = ?
                 ORDER BY created_at DESC, id DESC
                 LIMIT ?
                """,
                AUDIT_MAPPER,
                providerId,
                limit,
            )
        }

    private fun toJson(values: List<String>): String = objectMapper.writeValueAsString(values)

    private fun fromJsonList(raw: String?): List<String> =
        if (raw.isNullOrBlank()) emptyList() else objectMapper.readValue(raw, STRING_LIST_TYPE)

    private fun mapProvider(rs: ResultSet): AuthProviderRow =
        AuthProviderRow(
            id = rs.getObject("id", UUID::class.java),
            registrationId = rs.getString("registration_id"),
            protocol = rs.getString("protocol"),
            state = rs.getString("state"),
            systemEnabled = rs.getBoolean("system_enabled"),
            displayName = rs.getString("display_name"),
            issuerUri = rs.getString("issuer_uri"),
            discoveryUri = rs.getString("discovery_uri"),
            jwksUri = rs.getString("jwks_uri"),
            authorizationUri = rs.getString("authorization_uri"),
            tokenUri = rs.getString("token_uri"),
            userInfoUri = rs.getString("user_info_uri"),
            userNameAttribute = rs.getString("user_name_attribute"),
            emailsUri = rs.getString("emails_uri"),
            scopes = fromJsonList(rs.getString("scopes_json")),
            pictureHosts = fromJsonList(rs.getString("picture_hosts_json")),
            trustEmailWithoutVerifiedClaim = rs.getBoolean("trust_email_without_verified_claim"),
            approvedRedirects = fromJsonList(rs.getString("approved_redirects_json")),
            approvedOrigins = fromJsonList(rs.getString("approved_origins_json")),
            callbackUri = rs.getString("callback_uri"),
            clientId = rs.getString("client_id"),
            credentialRef = rs.getString("credential_ref"),
            credentialVersion = rs.getInt("credential_version"),
            clientSecretSealed = rs.getBytes("client_secret_sealed"),
            encryptionKeyVersion = rs.getObject("encryption_key_version")?.let { (it as Number).toInt() },
            ownerId = rs.getString("owner_id"),
            currentVersion = rs.getLong("current_version"),
            revision = rs.getLong("revision"),
            trustRevision = rs.getLong("trust_revision"),
            metadataExpiresAt = rs.getTimestamp("metadata_expires_at")?.toInstant(),
            revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
            createdAt = rs.getTimestamp("created_at").toInstant(),
            updatedAt = rs.getTimestamp("updated_at").toInstant(),
        )

    private companion object {
        val STRING_LIST_TYPE = object : TypeReference<List<String>>() {}
        val RESERVED_PROVIDER_NAMES_SORTED: List<String> = UserService.RESERVED_PROVIDER_NAMES.sorted()

        const val PROVIDER_COLUMNS =
            "id, registration_id, protocol, state, system_enabled, display_name, issuer_uri, " +
                "discovery_uri, jwks_uri, authorization_uri, token_uri, user_info_uri, " +
                "user_name_attribute, emails_uri, scopes_json::text AS scopes_json, " +
                "picture_hosts_json::text AS picture_hosts_json, trust_email_without_verified_claim, " +
                "approved_redirects_json::text AS approved_redirects_json, " +
                "approved_origins_json::text AS approved_origins_json, callback_uri, client_id, " +
                "credential_ref, credential_version, client_secret_sealed, encryption_key_version, " +
                "owner_id, current_version, revision, trust_revision, metadata_expires_at, revoked_at, created_at, updated_at"

        const val SELECT_PROVIDER = "SELECT $PROVIDER_COLUMNS FROM public.auth_providers"

        val STATE_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                AuthRegistryStateRow(
                    singletonKey = rs.getShort("singleton_key"),
                    initialized = rs.getBoolean("initialized"),
                    initializedAt = rs.getTimestamp("initialized_at")?.toInstant(),
                    configImportDigest = rs.getString("config_import_digest"),
                    configDriftDetected = rs.getBoolean("config_drift_detected"),
                    configDriftSummary = rs.getString("config_drift_summary"),
                    registryRevision = rs.getLong("registry_revision"),
                    updatedAt = rs.getTimestamp("updated_at").toInstant(),
                )
            }

        val NAMESPACE_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                AuthProviderNamespaceRow(
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    providerRevision = rs.getLong("provider_revision"),
                    namespaceKind = NamespaceKind.fromWire(rs.getString("namespace_kind")),
                    namespaceValue = rs.getString("namespace_value"),
                    subjectRuleId = rs.getString("subject_rule_id"),
                    evidenceRevision = rs.getString("evidence_revision"),
                    state = rs.getString("state"),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                    updatedAt = rs.getTimestamp("updated_at").toInstant(),
                )
            }

        val VERSION_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                AuthProviderVersionRow(
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    revision = rs.getLong("revision"),
                    metadataDigest = rs.getString("metadata_digest"),
                    metadataJson = rs.getString("metadata_json"),
                    jwksDigest = rs.getString("jwks_digest"),
                    validatedAt = rs.getTimestamp("validated_at").toInstant(),
                    expiresAt = rs.getTimestamp("expires_at")?.toInstant(),
                )
            }

        val COMMAND_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                AuthRegistryCommandRow(
                    id = rs.getObject("id", UUID::class.java),
                    commandIdentityKey = rs.getString("command_identity_key"),
                    actorUserId = rs.getObject("actor_user_id", UUID::class.java),
                    commandKind = rs.getString("command_kind"),
                    requestDigest = rs.getString("request_digest"),
                    state = rs.getString("state"),
                    transitionId = rs.getObject("transition_id", UUID::class.java),
                    resultRef = rs.getString("result_ref"),
                    resultRevision = rs.getObject("result_revision")?.let { (it as Number).toLong() },
                    correlationId = rs.getObject("correlation_id", UUID::class.java),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                    updatedAt = rs.getTimestamp("updated_at").toInstant(),
                )
            }

        val AUDIT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                AuthRegistryAuditRow(
                    id = rs.getObject("id", UUID::class.java),
                    correlationId = rs.getObject("correlation_id", UUID::class.java),
                    actorUserId = rs.getObject("actor_user_id", UUID::class.java),
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    action = rs.getString("action"),
                    outcome = rs.getString("outcome"),
                    reasonCode = rs.getString("reason_code"),
                    beforeRevision = rs.getObject("before_revision")?.let { (it as Number).toLong() },
                    afterRevision = rs.getObject("after_revision")?.let { (it as Number).toLong() },
                    detailsJson = rs.getString("details_json"),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                    approvalId = rs.getObject("approval_id", UUID::class.java),
                )
            }

        private val UPDATE_PROVIDER_SQL =
            """
            UPDATE public.auth_providers
               SET state = ?,
                   system_enabled = ?,
                   display_name = ?,
                   issuer_uri = ?,
                   discovery_uri = ?,
                   jwks_uri = ?,
                   authorization_uri = ?,
                   token_uri = ?,
                   user_info_uri = ?,
                   user_name_attribute = ?,
                   emails_uri = ?,
                   scopes_json = ?::jsonb,
                   picture_hosts_json = ?::jsonb,
                   trust_email_without_verified_claim = ?,
                   approved_redirects_json = ?::jsonb,
                   approved_origins_json = ?::jsonb,
                   callback_uri = ?,
                   client_id = ?,
                   credential_ref = ?,
                   credential_version = ?,
                   client_secret_sealed = ?,
                   encryption_key_version = ?,
                   owner_id = ?,
                   current_version = ?,
                   revision = revision + 1,
                   trust_revision = ?,
                   metadata_expires_at = ?,
                   revoked_at = ?,
                   updated_at = clock_timestamp()
             WHERE id = ?
            RETURNING $PROVIDER_COLUMNS
            """.trimIndent()
    }
}
