package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** The two ways a System resource grant is minted without a delegated backend; [wire] is `oauth_grants.grant_type`. */
enum class SystemGrantType(
    val wire: String,
    val familyKind: OauthTargetKind,
) {
    AUTHORIZATION_CODE("authorization_code", OauthTargetKind.CODE_CHILD),
    CLIENT_CREDENTIALS("client_credentials", OauthTargetKind.SERVICE),
    ;

    companion object {
        fun fromWireOrNull(value: String): SystemGrantType? = entries.singleOrNull { it.wire == value }
    }
}

/** The interactive half of a grant: the sign-in and the approved entry it came through. */
data class GrantEntryPin(
    val signIn: SignInPin,
    val entryId: UUID,
    val providerId: UUID,
)

/** One resource grant with its whole lineage. The token itself is never stored; [id] is its `jti`. */
data class SystemGrantRow(
    val id: UUID,
    val type: SystemGrantType,
    val familyId: UUID,
    val codeId: UUID?,
    val clientId: UUID,
    val clientIncarnation: Long,
    val ownerUserId: UUID,
    val ownerEpoch: Long,
    val subjectUserId: UUID,
    val audience: String,
    val scope: String,
    val workspaceId: UUID?,
    val role: String?,
    val admissionId: UUID,
    val admissionRevision: Long,
    val entry: GrantEntryPin?,
    val clientKid: String?,
    val signingKeyId: UUID,
    val pinsJson: String,
    val authorizationEpoch: Long,
    val issuedAt: Instant,
    val expiresAt: Instant,
)

/**
 * A stored grant as a verifier finds it. [usable] and [familyOpen] are read on the primary's clock in one statement; a grant
 * that is [active] but not usable only reached the end of its token.
 */
data class StoredSystemGrant(
    val row: SystemGrantRow,
    val revision: Long,
    val active: Boolean,
    val usable: Boolean,
    val familyOpen: Boolean,
    val familyRevision: Long,
)

/** One minted family. Its revision moves only when it closes. */
data class SystemFamilyRow(
    val id: UUID,
    val kind: OauthTargetKind,
    val clientId: UUID,
    val subjectUserId: UUID,
    val open: Boolean,
    val revision: Long,
)

/** One originating action authority of a sign-in (#1239 D13). [live] is false once it ended or expired. */
data class OriginAuthorityRow(
    val id: UUID,
    val action: String,
    val actionGrantId: UUID,
    val revision: Long,
    val live: Boolean,
)

/** The exact tuple an originating authority is unique for. */
class OriginAuthorityKey(
    val signIn: SignInPin,
    val clientId: UUID,
    val entryId: UUID,
    val workspaceId: UUID,
    val action: String,
    val actionGrantId: UUID,
    val pinsJson: String,
    val pinsDigest: ByteArray,
)

/** Families, grants and originating authorities of System OAuth on primary (#1239 §A.1/§A.4, V81). */
class SystemGrantRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun insertFamily(
        id: UUID,
        type: SystemGrantType,
        clientId: UUID,
        subjectUserId: UUID,
        signIn: SignInPin?,
        createdAt: Instant,
        expiresAt: Instant,
    ) {
        jdbc.update(
            "INSERT INTO public.oauth_families (id, kind, client_id, subject_user_id, ceremony_id, factor_epoch, created_at, expires_at) " +
                "VALUES (:id, :kind, :client, :subject, :ceremony, :epoch, :createdAt, :expiresAt)",
            MapSqlParameterSource()
                .addValue("id", id)
                .addValue("kind", type.familyKind.wire)
                .addValue("client", clientId)
                .addValue("subject", subjectUserId)
                .addValue("ceremony", signIn?.ceremonyId, Types.OTHER)
                .addValue("epoch", signIn?.factorEpoch, Types.INTEGER)
                .addValue("createdAt", Timestamp.from(createdAt))
                .addValue("expiresAt", Timestamp.from(expiresAt)),
        )
    }

    fun insertGrant(
        grant: SystemGrantRow,
        authorities: List<OriginAuthorityRow>,
    ) {
        jdbc.update(INSERT_GRANT, grantParameters(grant))
        if (authorities.isEmpty()) return
        jdbc.batchUpdate(
            "INSERT INTO public.oauth_grant_authorities (grant_id, authority_id, authority_revision) " +
                "VALUES (:grant, :authority, :revision)",
            authorities
                .map { mapOf("grant" to grant.id, "authority" to it.id, "revision" to it.revision) }
                .toTypedArray(),
        )
    }

    fun find(id: UUID): StoredSystemGrant? = query(id, "")

    /** The grant with its family held in share mode: a closure of the family commits before or after the caller. */
    fun findForShare(id: UUID): StoredSystemGrant? = query(id, " FOR SHARE OF g, f")

    fun findFamily(id: UUID): SystemFamilyRow? =
        jdbc
            .query(
                "SELECT id, kind, client_id, subject_user_id, (state = 'OPEN') AS open, revision FROM public.oauth_families WHERE id = :id",
                mapOf("id" to id),
            ) { rs, _ ->
                SystemFamilyRow(
                    id = rs.getObject("id", UUID::class.java),
                    kind = OauthTargetKind.fromWire(rs.getString("kind")),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    subjectUserId = rs.getObject("subject_user_id", UUID::class.java),
                    open = rs.getBoolean("open"),
                    revision = rs.getLong("revision"),
                )
            }.singleOrNull()

    /** Whether a closure of family [familyId] still waits for writes that were admitted under it. */
    fun hasUnsettledClosure(familyId: UUID): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM public.oauth_revocation_targets t JOIN public.oauth_families f ON f.id::text = t.target_id " +
                "AND f.kind = t.target_kind WHERE f.id = :id AND t.settled_at IS NULL)",
            mapOf("id" to familyId),
            Boolean::class.java,
        ) == true

    /**
     * The originating authorities grant [id] pinned, held in share mode and each judged now against the revision it was
     * pinned at.
     */
    fun authoritiesOf(id: UUID): List<OriginAuthorityRow> =
        jdbc.query(
            "SELECT a.id, a.action, a.action_grant_id, ga.authority_revision AS revision, " +
                "(a.state = 'LIVE' AND a.revision = ga.authority_revision AND a.expires_at > pg_catalog.clock_timestamp()) AS live " +
                "FROM public.oauth_grant_authorities ga JOIN public.oauth_system_origin_authorities a ON a.id = ga.authority_id " +
                "WHERE ga.grant_id = :id ORDER BY a.id FOR SHARE OF a",
            mapOf("id" to id),
            AUTHORITY_MAPPER,
        )

    /**
     * The one originating authority of [key] inside its sign-in: created by the first successful exchange, reused by every
     * later one of the same live tuple. An ended one is returned as it is and is never recreated. The unique tuple makes
     * two concurrent exchanges wait for each other, on any replica.
     */
    fun authorityFor(
        key: OriginAuthorityKey,
        createdAt: Instant,
        expiresAt: Instant,
    ): OriginAuthorityRow {
        jdbc.update(
            """
            INSERT INTO public.oauth_system_origin_authorities (
                id, ceremony_id, member_id, client_id, entry_id, workspace_id, action, action_grant_id, pins_json, pins_digest,
                created_at, expires_at)
            VALUES (:id, :ceremony, :member, :client, :entry, :workspace, :action, :actionGrant, CAST(:pins AS jsonb), :digest,
                :createdAt, :expiresAt)
            ON CONFLICT ON CONSTRAINT uq_oauth_system_origin_authorities_tuple DO NOTHING
            """.trimIndent(),
            authorityParameters(key)
                .addValue("id", UUID.randomUUID())
                .addValue("member", key.signIn.memberId)
                .addValue("actionGrant", key.actionGrantId)
                .addValue("pins", key.pinsJson)
                .addValue("createdAt", Timestamp.from(createdAt))
                .addValue("expiresAt", Timestamp.from(expiresAt)),
        )
        return requireNotNull(
            jdbc
                .query(
                    "SELECT id, action, action_grant_id, revision, " +
                        "(state = 'LIVE' AND expires_at > pg_catalog.clock_timestamp()) AS live " +
                        "FROM public.oauth_system_origin_authorities WHERE ceremony_id = :ceremony AND client_id = :client " +
                        "AND entry_id = :entry AND workspace_id = :workspace AND action = :action AND pins_digest = :digest FOR UPDATE",
                    authorityParameters(key),
                    AUTHORITY_MAPPER,
                ).singleOrNull(),
        ) { "an originating authority exists after its insert" }
    }

    private fun authorityParameters(key: OriginAuthorityKey) =
        MapSqlParameterSource()
            .addValue("ceremony", key.signIn.ceremonyId)
            .addValue("client", key.clientId)
            .addValue("entry", key.entryId)
            .addValue("workspace", key.workspaceId)
            .addValue("action", key.action)
            .addValue("digest", key.pinsDigest)

    private fun query(
        id: UUID,
        lock: String,
    ): StoredSystemGrant? = jdbc.query("$SELECT_GRANT WHERE g.id = :id$lock", mapOf("id" to id), GRANT_MAPPER).firstOrNull()

    private fun grantParameters(grant: SystemGrantRow) =
        MapSqlParameterSource()
            .addValue("id", grant.id)
            .addValue("type", grant.type.wire)
            .addValue("family", grant.familyId)
            .addValue("code", grant.codeId, Types.OTHER)
            .addValue("client", grant.clientId)
            .addValue("incarnation", grant.clientIncarnation)
            .addValue("owner", grant.ownerUserId)
            .addValue("ownerEpoch", grant.ownerEpoch)
            .addValue("subject", grant.subjectUserId)
            .addValue("principal", if (grant.type == SystemGrantType.CLIENT_CREDENTIALS) "service" else "human")
            .addValue("audience", grant.audience)
            .addValue("scope", grant.scope)
            .addValue("workspace", grant.workspaceId, Types.OTHER)
            .addValue("role", grant.role)
            .addValue("admission", grant.admissionId)
            .addValue("admissionRevision", grant.admissionRevision)
            .addValue("ceremony", grant.entry?.signIn?.ceremonyId, Types.OTHER)
            .addValue("epoch", grant.entry?.signIn?.factorEpoch, Types.INTEGER)
            .addValue("entry", grant.entry?.entryId, Types.OTHER)
            .addValue("provider", grant.entry?.providerId, Types.OTHER)
            .addValue("kid", grant.clientKid)
            .addValue("signingKey", grant.signingKeyId)
            .addValue("pins", grant.pinsJson)
            .addValue("authorizationEpoch", grant.authorizationEpoch)
            .addValue("issuedAt", Timestamp.from(grant.issuedAt))
            .addValue("expiresAt", Timestamp.from(grant.expiresAt))

    private companion object {
        val INSERT_GRANT =
            """
            INSERT INTO public.oauth_grants (
                id, grant_type, family_id, code_id, client_id, client_incarnation, owner_user_id, owner_epoch, subject_user_id,
                principal_type, audience, scope, workspace_id, role, admission_id, admission_revision, ceremony_id, factor_epoch,
                entry_id, provider_id, client_kid, signing_key_id, pins_json, authorization_epoch, issued_at, expires_at)
            VALUES (
                :id, :type, :family, :code, :client, :incarnation, :owner, :ownerEpoch, :subject,
                :principal, :audience, :scope, :workspace, :role, :admission, :admissionRevision, :ceremony, :epoch,
                :entry, :provider, :kid, :signingKey, CAST(:pins AS jsonb), :authorizationEpoch, :issuedAt, :expiresAt)
            """.trimIndent()

        val SELECT_GRANT =
            """
            SELECT g.id, g.grant_type, g.family_id, g.code_id, g.client_id, g.client_incarnation, g.owner_user_id, g.owner_epoch,
                   g.subject_user_id, g.audience, g.scope, g.workspace_id, g.role, g.admission_id, g.admission_revision,
                   g.ceremony_id, g.factor_epoch, g.entry_id, g.provider_id, g.client_kid, g.signing_key_id,
                   g.pins_json::text AS pins, g.authorization_epoch, g.issued_at, g.expires_at, g.revision,
                   (g.state = 'ACTIVE') AS active, (g.state = 'ACTIVE' AND g.expires_at > pg_catalog.clock_timestamp()) AS usable,
                   (f.state = 'OPEN') AS family_open, f.revision AS family_revision
              FROM public.oauth_grants g JOIN public.oauth_families f ON f.id = g.family_id
            """.trimIndent()

        val AUTHORITY_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                OriginAuthorityRow(
                    id = rs.getObject("id", UUID::class.java),
                    action = rs.getString("action"),
                    actionGrantId = rs.getObject("action_grant_id", UUID::class.java),
                    revision = rs.getLong("revision"),
                    live = rs.getBoolean("live"),
                )
            }

        /** A grant of a type this repository does not mint maps to null and so reads as absent. */
        val GRANT_MAPPER =
            RowMapper<StoredSystemGrant?> { rs: ResultSet, _: Int ->
                SystemGrantType.fromWireOrNull(rs.getString("grant_type"))?.let { type ->
                    StoredSystemGrant(
                        row = grantOf(rs, type),
                        revision = rs.getLong("revision"),
                        active = rs.getBoolean("active"),
                        usable = rs.getBoolean("usable"),
                        familyOpen = rs.getBoolean("family_open"),
                        familyRevision = rs.getLong("family_revision"),
                    )
                }
            }

        private fun grantOf(
            rs: ResultSet,
            type: SystemGrantType,
        ) = SystemGrantRow(
            id = rs.getObject("id", UUID::class.java),
            type = type,
            familyId = rs.getObject("family_id", UUID::class.java),
            codeId = rs.getObject("code_id", UUID::class.java),
            clientId = rs.getObject("client_id", UUID::class.java),
            clientIncarnation = rs.getLong("client_incarnation"),
            ownerUserId = rs.getObject("owner_user_id", UUID::class.java),
            ownerEpoch = rs.getLong("owner_epoch"),
            subjectUserId = rs.getObject("subject_user_id", UUID::class.java),
            audience = rs.getString("audience"),
            scope = rs.getString("scope"),
            workspaceId = rs.getObject("workspace_id", UUID::class.java),
            role = rs.getString("role"),
            admissionId = rs.getObject("admission_id", UUID::class.java),
            admissionRevision = rs.getLong("admission_revision"),
            entry = entryOf(rs),
            clientKid = rs.getString("client_kid"),
            signingKeyId = rs.getObject("signing_key_id", UUID::class.java),
            pinsJson = rs.getString("pins"),
            authorizationEpoch = rs.getLong("authorization_epoch"),
            issuedAt = rs.getObject("issued_at", OffsetDateTime::class.java).toInstant(),
            expiresAt = rs.getObject("expires_at", OffsetDateTime::class.java).toInstant(),
        )

        private fun entryOf(rs: ResultSet): GrantEntryPin? {
            val ceremony = rs.getObject("ceremony_id", UUID::class.java) ?: return null
            return GrantEntryPin(
                signIn = SignInPin(rs.getObject("subject_user_id", UUID::class.java), ceremony, rs.getInt("factor_epoch")),
                entryId = rs.getObject("entry_id", UUID::class.java),
                providerId = rs.getObject("provider_id", UUID::class.java),
            )
        }
    }
}
