package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.util.UUID

/**
 * Primary-PostgreSQL JDBC repository for the shared human login directory tables created by V78 (#1337).
 * Bypasses [AuthCache] on every read and write. Runtime only reads `auth_directory_readiness`,
 * `auth_directory_inventory` and `auth_directory_legacy_registrations`, and only appends to and reads
 * `auth_directory_audit`.
 */
@Suppress("TooManyFunctions")
class SharedLoginDirectoryRepository(
    private val jdbc: JdbcTemplate,
    private val objectMapper: ObjectMapper,
) {
    fun readReadiness(): AuthDirectoryReadinessRow? =
        jdbc
            .query("SELECT $READINESS_COLUMNS FROM public.auth_directory_readiness WHERE singleton_key = 1", READINESS_MAPPER)
            .singleOrNull()

    /**
     * Locks the primary readiness row `FOR SHARE`, so a hold and a claim never interleave. PostgreSQL asks for UPDATE on
     * one column to take that lock; runtime holds it on `singleton_key` alone, which a CHECK pins to its only value.
     */
    fun lockReadinessForShare(): AuthDirectoryReadinessRow? =
        jdbc
            .query(
                "SELECT $READINESS_COLUMNS FROM public.auth_directory_readiness WHERE singleton_key = 1 FOR SHARE",
                READINESS_MAPPER,
            ).singleOrNull()

    fun nextGeneration(): Long =
        requireNotNull(jdbc.queryForObject("SELECT nextval('public.auth_directory_generation_seq')", Long::class.java))

    fun findIdentityByEmailForUpdate(normalizedEmail: String): AuthIdentityRow? =
        jdbc
            .query(
                "SELECT $IDENTITY_COLUMNS FROM public.auth_identities WHERE normalized_email = ? FOR UPDATE",
                IDENTITY_MAPPER,
                normalizedEmail,
            ).singleOrNull()

    fun findIdentityByIdForUpdate(id: UUID): AuthIdentityRow? =
        jdbc
            .query("SELECT $IDENTITY_COLUMNS FROM public.auth_identities WHERE id = ? FOR UPDATE", IDENTITY_MAPPER, id)
            .singleOrNull()

    fun findIdentityByEmailAndSide(
        normalizedEmail: String,
        side: LoginSide,
    ): AuthIdentityRow? =
        jdbc
            .query(
                "SELECT $IDENTITY_COLUMNS FROM public.auth_identities WHERE normalized_email = ? AND side = ?",
                IDENTITY_MAPPER,
                normalizedEmail,
                side.wire,
            ).singleOrNull()

    fun findIdentitiesByAccountForUpdate(
        side: LoginSide,
        localAccountId: UUID,
    ): List<AuthIdentityRow> =
        jdbc.query(
            "SELECT $IDENTITY_COLUMNS FROM public.auth_identities WHERE side = ? AND local_account_id = ? ORDER BY id FOR UPDATE",
            IDENTITY_MAPPER,
            side.wire,
            localAccountId,
        )

    fun findIdentitiesByAccount(
        side: LoginSide,
        localAccountId: UUID,
    ): List<AuthIdentityRow> =
        jdbc.query(
            "SELECT $IDENTITY_COLUMNS FROM public.auth_identities WHERE side = ? AND local_account_id = ? ORDER BY created_at, id",
            IDENTITY_MAPPER,
            side.wire,
            localAccountId,
        )

    /**
     * Serializes an absent-key race on `normalized_email` via unique insert (`ON CONFLICT DO NOTHING`):
     * returns the newly inserted row if this transaction won, or null if another transaction owns the key.
     */
    @Suppress("LongParameterList")
    fun insertIdentityIfAbsent(
        id: UUID,
        normalizedEmail: String,
        side: LoginSide,
        localAccountId: UUID,
        state: DirectoryReservationState,
        everActive: Boolean,
        generation: Long,
        intentId: UUID?,
    ): AuthIdentityRow? =
        jdbc
            .query(
                """
                INSERT INTO public.auth_identities (
                    id, normalized_email, side, local_account_id, state, ever_active, generation, revision, intent_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?)
                ON CONFLICT (normalized_email) DO NOTHING
                RETURNING $IDENTITY_COLUMNS
                """,
                IDENTITY_MAPPER,
                id,
                normalizedEmail,
                side.wire,
                localAccountId,
                state.wire,
                everActive,
                generation,
                intentId,
            ).singleOrNull()

    fun updateIdentityState(
        id: UUID,
        state: DirectoryReservationState,
        everActive: Boolean,
        intentId: UUID? = null,
    ): AuthIdentityRow? =
        jdbc
            .query(
                """
                UPDATE public.auth_identities
                   SET state = ?,
                       ever_active = ever_active OR ?,
                       intent_id = COALESCE(?, intent_id),
                       revoked_at = CASE WHEN ? = 'REVOKED' THEN COALESCE(revoked_at, clock_timestamp()) ELSE NULL END,
                       revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ?
                RETURNING $IDENTITY_COLUMNS
                """,
                IDENTITY_MAPPER,
                state.wire,
                everActive,
                intentId,
                state.wire,
                id,
            ).singleOrNull()

    fun bumpIdentityRevision(id: UUID): AuthIdentityRow? =
        jdbc
            .query(
                """
                UPDATE public.auth_identities
                   SET revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ?
                RETURNING $IDENTITY_COLUMNS
                """,
                IDENTITY_MAPPER,
                id,
            ).singleOrNull()

    /** Deletes ONLY a proven never-active PENDING identity row with no remaining bindings (#1337 §A.2). */
    fun deleteNeverActiveIdentity(id: UUID): Boolean =
        jdbc.update(
            """
            DELETE FROM public.auth_identities
             WHERE id = ?
               AND state = 'PENDING'
               AND ever_active = FALSE
               AND NOT EXISTS (SELECT 1 FROM public.auth_identity_bindings b WHERE b.identity_id = ?)
            """,
            id,
            id,
        ) == 1

    /** Hands a waiting email whose reserving attempt ended over to another attempt still bound to it. */
    fun handOverIdentityIntent(id: UUID): Boolean =
        jdbc.update(
            """
            UPDATE public.auth_identities ai
               SET intent_id = b.intent_id,
                   revision = ai.revision + 1,
                   updated_at = clock_timestamp()
              FROM (
                  SELECT intent_id
                    FROM public.auth_identity_bindings
                   WHERE identity_id = ? AND intent_id IS NOT NULL
                   ORDER BY generation
                   LIMIT 1
              ) b
             WHERE ai.id = ? AND ai.state = 'PENDING'
            """,
            id,
            id,
        ) == 1

    fun findBindingByCredentialForUpdate(
        namespaceKind: NamespaceKind,
        namespaceValue: String,
        subject: String,
    ): AuthIdentityBindingRow? =
        jdbc
            .query(
                """
                SELECT $BINDING_COLUMNS
                  FROM public.auth_identity_bindings
                 WHERE namespace_kind = ? AND namespace_value = ? AND subject = ?
                   FOR UPDATE
                """,
                BINDING_MAPPER,
                namespaceKind.wire,
                namespaceValue,
                subject,
            ).singleOrNull()

    fun findBindingByCredentialAndSide(
        namespaceKind: NamespaceKind,
        namespaceValue: String,
        subject: String,
        side: LoginSide,
    ): AuthIdentityBindingRow? =
        jdbc
            .query(
                """
                SELECT $BINDING_COLUMNS
                  FROM public.auth_identity_bindings
                 WHERE namespace_kind = ? AND namespace_value = ? AND subject = ? AND side = ?
                """,
                BINDING_MAPPER,
                namespaceKind.wire,
                namespaceValue,
                subject,
                side.wire,
            ).singleOrNull()

    fun findBindingByIdForUpdate(id: UUID): AuthIdentityBindingRow? =
        jdbc
            .query("SELECT $BINDING_COLUMNS FROM public.auth_identity_bindings WHERE id = ? FOR UPDATE", BINDING_MAPPER, id)
            .singleOrNull()

    fun findBindingByIdAndSide(
        id: UUID,
        side: LoginSide,
    ): AuthIdentityBindingRow? =
        jdbc
            .query(
                "SELECT $BINDING_COLUMNS FROM public.auth_identity_bindings WHERE id = ? AND side = ?",
                BINDING_MAPPER,
                id,
                side.wire,
            ).singleOrNull()

    fun findActiveBindingForAccount(
        side: LoginSide,
        localAccountId: UUID,
    ): AuthIdentityBindingRow? =
        jdbc
            .query(
                """
                SELECT $BINDING_COLUMNS
                  FROM public.auth_identity_bindings
                 WHERE side = ? AND local_account_id = ? AND state = 'ACTIVE'
                 ORDER BY created_at DESC, id DESC
                 LIMIT 1
                """,
                BINDING_MAPPER,
                side.wire,
                localAccountId,
            ).singleOrNull()

    fun findBindingsByAccountForUpdate(
        side: LoginSide,
        localAccountId: UUID,
    ): List<AuthIdentityBindingRow> =
        jdbc.query(
            "SELECT $BINDING_COLUMNS FROM public.auth_identity_bindings WHERE side = ? AND local_account_id = ? ORDER BY id FOR UPDATE",
            BINDING_MAPPER,
            side.wire,
            localAccountId,
        )

    fun findBindingsByAccount(
        side: LoginSide,
        localAccountId: UUID,
    ): List<AuthIdentityBindingRow> =
        jdbc.query(
            "SELECT $BINDING_COLUMNS FROM public.auth_identity_bindings WHERE side = ? AND local_account_id = ? ORDER BY created_at, id",
            BINDING_MAPPER,
            side.wire,
            localAccountId,
        )

    /**
     * Whether no binding holds this credential although the V78 upgrade witnessed it on a person or a Business link that is
     * not recorded as gone for good (#1337 r14 N1, r15 U1, r16 W2/W3). The reconciliation writes a tombstone for every
     * keyed witness; this covers a keyed witness whose tombstone has not been written yet and any unknown person witness.
     *
     * A person's external witness is in one of two states, decided solely through `public.auth_directory_legacy_registrations`.
     * A witness is external unless `public.auth_directory_placeholder_login` calls it a placeholder: the name is `bootstrap` or
     * `local`, the subject is the row's own address, and no provider carries the name (#1337 r17 X3 rule 2); every other
     * `bootstrap` or `local` witness reserves like any other:
     * - **Keyed by the record**: a row exists for the witnessed registration ID — refuses a claim of the same subject
     *   under the recorded `(namespace_kind, namespace_value)` while no binding holds that key.
     * - **Unknown**: no row exists for the witnessed registration ID (shared definition
     *   `public.auth_directory_subject_reserved_by_unknown_witness`) — refuses a claim of the same subject under any
     *   namespace, of any kind, while no binding holds the claim's own key.
     *
     * A Business link's witness names its issuer itself and refuses under `oidc_issuer` matching that issuer.
     */
    fun isWitnessedCredentialUnbound(credential: VerifiedCredentialInput): Boolean =
        jdbc.queryForObject(
            """
            SELECT (
                       public.auth_directory_subject_reserved_by_unknown_witness(?)
                       OR EXISTS (
                           SELECT 1
                             FROM public.auth_directory_inventory inv
                            WHERE inv.witnessed_subject = ?
                              AND inv.decision_outcome IS DISTINCT FROM 'source_removed'
                              AND CASE inv.side
                                      WHEN 'business' THEN ? = 'oidc_issuer' AND inv.witnessed_issuer = ?
                                      ELSE NOT public.auth_directory_placeholder_login(
                                                   inv.witnessed_issuer, inv.witnessed_subject, inv.normalized_email)
                                          AND EXISTS (
                                              SELECT 1
                                                FROM public.auth_directory_legacy_registrations lr
                                               WHERE lr.registration_id = inv.witnessed_issuer
                                                 AND lr.namespace_kind = ?
                                                 AND lr.namespace_value = ?
                                          )
                                  END
                       )
                   )
                   AND NOT EXISTS (
                       SELECT 1
                         FROM public.auth_identity_bindings b
                        WHERE b.namespace_kind = ? AND b.namespace_value = ? AND b.subject = ?
                   )
            """,
            Boolean::class.java,
            credential.subject,
            credential.subject,
            credential.namespaceKind.wire,
            credential.namespaceValue,
            credential.namespaceKind.wire,
            credential.namespaceValue,
            credential.namespaceKind.wire,
            credential.namespaceValue,
            credential.subject,
        ) == true

    /** Serializes an absent-key race on `(namespace_kind, namespace_value, subject)` via unique insert. */
    @Suppress("LongParameterList")
    fun insertBindingIfAbsent(
        id: UUID,
        identityId: UUID?,
        side: LoginSide,
        localAccountId: UUID,
        credential: VerifiedCredentialInput,
        state: DirectoryReservationState,
        everActive: Boolean,
        generation: Long,
        intentId: UUID?,
    ): AuthIdentityBindingRow? =
        jdbc
            .query(
                """
                INSERT INTO public.auth_identity_bindings (
                    id, identity_id, side, local_account_id,
                    provider_id, provider_revision, namespace_kind, namespace_value, subject,
                    state, ever_active, generation, revision, intent_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                ON CONFLICT (namespace_kind, namespace_value, subject) DO NOTHING
                RETURNING $BINDING_COLUMNS
                """,
                BINDING_MAPPER,
                id,
                identityId,
                side.wire,
                localAccountId,
                credential.providerId,
                credential.providerRevision,
                credential.namespaceKind.wire,
                credential.namespaceValue,
                credential.subject,
                state.wire,
                everActive,
                generation,
                intentId,
            ).singleOrNull()

    fun updateBindingState(
        id: UUID,
        state: DirectoryReservationState,
        everActive: Boolean,
        providerRevision: Long? = null,
    ): AuthIdentityBindingRow? =
        jdbc
            .query(
                """
                UPDATE public.auth_identity_bindings
                   SET state = ?,
                       ever_active = ever_active OR ?,
                       provider_revision = COALESCE(?, provider_revision),
                       revoked_at = CASE WHEN ? = 'REVOKED' THEN COALESCE(revoked_at, clock_timestamp()) ELSE NULL END,
                       revision = revision + 1,
                       updated_at = clock_timestamp()
                 WHERE id = ?
                RETURNING $BINDING_COLUMNS
                """,
                BINDING_MAPPER,
                state.wire,
                everActive,
                providerRevision,
                state.wire,
                id,
            ).singleOrNull()

    /** Deletes ONLY a proven never-active binding row that still waits, quarantined or not (#1337 §A.2). */
    fun deleteNeverActiveBinding(id: UUID): Boolean =
        jdbc.update(
            "DELETE FROM public.auth_identity_bindings WHERE id = ? AND state IN ('PENDING', 'QUARANTINED') AND ever_active = FALSE",
            id,
        ) == 1

    /** Share-locks a provider row, whatever its revision, so its trust cannot change under the caller (#1337 r3 D4). */
    fun lockProviderForShare(providerId: UUID): Boolean =
        jdbc.queryForList("SELECT id FROM public.auth_providers WHERE id = ? FOR SHARE", UUID::class.java, providerId).isNotEmpty()

    /**
     * The verified namespace of a provider that is still at [providerRevision]. The provider row stays share-locked until
     * the caller's transaction ends, so a change of its trust waits for the claim that relied on it.
     */
    fun lockVerifiedNamespace(
        providerId: UUID,
        providerRevision: Long,
    ): AuthProviderNamespaceRow? =
        jdbc
            .query(
                """
                SELECT ns.provider_id, ns.provider_revision, ns.namespace_kind, ns.namespace_value,
                       ns.subject_rule_id, ns.evidence_revision, ns.state, ns.created_at, ns.updated_at
                  FROM public.auth_providers p
                  JOIN public.auth_provider_namespaces ns
                    ON ns.provider_id = p.id AND ns.provider_revision = p.revision
                 WHERE p.id = ? AND p.revision = ? AND ns.state = 'VERIFIED'
                   FOR SHARE OF p
                """,
                NAMESPACE_MAPPER,
                providerId,
                providerRevision,
            ).singleOrNull()

    /** Append-only audit row in `public.auth_directory_audit`. Never logs raw emails or credentials. */
    @Suppress("LongParameterList")
    fun appendAudit(
        correlationId: UUID,
        actorSide: String,
        actorId: String,
        action: String,
        targetSide: LoginSide?,
        targetAccountId: UUID?,
        identityId: UUID?,
        bindingId: UUID?,
        generation: Long?,
        beforeRevision: Long?,
        afterRevision: Long?,
        outcome: String,
        reasonCode: String,
        details: Map<String, Any?> = emptyMap(),
    ) {
        jdbc.update(
            """
            INSERT INTO public.auth_directory_audit (
                id, correlation_id, actor_side, actor_id, action,
                target_side, target_account_id, identity_id, binding_id,
                generation, before_revision, after_revision, outcome, reason_code, details_json
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
            """,
            UUID.randomUUID(),
            correlationId,
            actorSide,
            actorId,
            action,
            targetSide?.wire,
            targetAccountId,
            identityId,
            bindingId,
            generation,
            beforeRevision,
            afterRevision,
            outcome,
            reasonCode,
            objectMapper.writeValueAsString(details),
        )
    }

    private companion object {
        const val IDENTITY_COLUMNS =
            "id, normalized_email, side, local_account_id, state, ever_active, generation, revision, " +
                "intent_id, created_at, updated_at, revoked_at"

        const val BINDING_COLUMNS =
            "id, identity_id, side, local_account_id, provider_id, provider_revision, namespace_kind, " +
                "namespace_value, subject, state, ever_active, generation, revision, intent_id, " +
                "created_at, updated_at, revoked_at"

        const val READINESS_COLUMNS =
            "schema_version, phase, inventory_generation, checkpoint, expected_system_count, " +
                "observed_system_count, expected_business_count, observed_business_count, " +
                "outstanding_conflicts, quarantined_count, business_schema_detected, hold_reason, " +
                "revision, updated_at"

        val IDENTITY_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                AuthIdentityRow(
                    id = rs.getObject("id", UUID::class.java),
                    normalizedEmail = rs.getString("normalized_email"),
                    side = LoginSide.fromWire(rs.getString("side")),
                    localAccountId = rs.getObject("local_account_id", UUID::class.java),
                    state = DirectoryReservationState.fromWire(rs.getString("state")),
                    everActive = rs.getBoolean("ever_active"),
                    generation = rs.getLong("generation"),
                    revision = rs.getLong("revision"),
                    intentId = rs.getObject("intent_id", UUID::class.java),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                    updatedAt = rs.getTimestamp("updated_at").toInstant(),
                    revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                )
            }

        val BINDING_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                AuthIdentityBindingRow(
                    id = rs.getObject("id", UUID::class.java),
                    identityId = rs.getObject("identity_id", UUID::class.java),
                    side = LoginSide.fromWire(rs.getString("side")),
                    localAccountId = rs.getObject("local_account_id", UUID::class.java),
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    providerRevision = rs.getLong("provider_revision"),
                    namespaceKind = NamespaceKind.fromWire(rs.getString("namespace_kind")),
                    namespaceValue = rs.getString("namespace_value"),
                    subject = rs.getString("subject"),
                    state = DirectoryReservationState.fromWire(rs.getString("state")),
                    everActive = rs.getBoolean("ever_active"),
                    generation = rs.getLong("generation"),
                    revision = rs.getLong("revision"),
                    intentId = rs.getObject("intent_id", UUID::class.java),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                    updatedAt = rs.getTimestamp("updated_at").toInstant(),
                    revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                )
            }

        val READINESS_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                AuthDirectoryReadinessRow(
                    schemaVersion = rs.getInt("schema_version"),
                    phase = rs.getString("phase"),
                    inventoryGeneration = rs.getLong("inventory_generation"),
                    checkpoint = rs.getString("checkpoint"),
                    expectedSystemCount = rs.getLong("expected_system_count"),
                    observedSystemCount = rs.getLong("observed_system_count"),
                    expectedBusinessCount = rs.getLong("expected_business_count"),
                    observedBusinessCount = rs.getLong("observed_business_count"),
                    outstandingConflicts = rs.getLong("outstanding_conflicts"),
                    quarantinedCount = rs.getLong("quarantined_count"),
                    businessSchemaDetected = rs.getBoolean("business_schema_detected"),
                    holdReason = rs.getString("hold_reason"),
                    revision = rs.getLong("revision"),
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
    }
}
