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

/** Families and grants of Business OAuth on primary (#1239 §A.2 to §A.4, Business V7). */
class BusinessOauthGrantRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** The primary's clock: the only source of an issuance or expiry instant. */
    fun primaryNow(): Instant =
        requireNotNull(
            jdbc.queryForObject("SELECT pg_catalog.clock_timestamp()", emptyMap<String, Any>(), OffsetDateTime::class.java),
        ) { "the primary has a clock" }.toInstant()

    fun insertServiceFamily(
        id: UUID,
        clientId: UUID,
        subjectId: UUID,
        createdAt: Instant,
        expiresAt: Instant,
    ) = insertFamily(OauthTargetKind.SERVICE, NewCodeFamily(id, clientId, subjectId, null, createdAt, expiresAt))

    fun insertCodeFamily(family: NewCodeFamily) = insertFamily(OauthTargetKind.CODE_CHILD, family)

    private fun insertFamily(
        kind: OauthTargetKind,
        family: NewCodeFamily,
    ) {
        jdbc.update(
            "INSERT INTO business_auth.oauth_families (id, kind, client_id, subject_principal_id, session_id, created_at, expires_at) " +
                "VALUES (:id, :kind, :client, :subject, :sid, :createdAt, :expiresAt)",
            MapSqlParameterSource()
                .addValue("id", family.id)
                .addValue("kind", kind.wire)
                .addValue("client", family.clientId)
                .addValue("subject", family.subjectId, Types.OTHER)
                .addValue("sid", family.sid, Types.OTHER)
                .addValue("createdAt", Timestamp.from(family.createdAt))
                .addValue("expiresAt", Timestamp.from(family.expiresAt)),
        )
    }

    /** Joins the open family of a redeemed code to the session it opened; false when the family has ended meanwhile. */
    fun bindSession(
        familyId: UUID,
        sid: UUID,
        subjectId: UUID?,
        expiresAt: Instant,
    ): Boolean =
        jdbc.update(
            "UPDATE business_auth.oauth_families SET session_id = :sid, subject_principal_id = :subject, expires_at = :expiresAt " +
                "WHERE id = :id AND kind = 'code_child' AND state = 'OPEN' AND session_id IS NULL",
            MapSqlParameterSource()
                .addValue("id", familyId)
                .addValue("sid", sid)
                .addValue("subject", subjectId, Types.OTHER)
                .addValue("expiresAt", Timestamp.from(expiresAt)),
        ) == 1

    fun insertGrant(grant: BusinessOauthGrantRow) {
        jdbc.update(INSERT_GRANT, grantParameters(grant))
    }

    fun find(id: UUID): StoredBusinessGrant? = query(id, "")

    /** The grant with its family held in share mode: a closure of the family commits before or after the caller. */
    fun findForShare(id: UUID): StoredBusinessGrant? = query(id, " FOR SHARE OF g, f")

    private fun query(
        id: UUID,
        lock: String,
    ): StoredBusinessGrant? = jdbc.query("$SELECT_GRANT WHERE g.id = :id$lock", mapOf("id" to id), GRANT_MAPPER).singleOrNull()

    private fun grantParameters(grant: BusinessOauthGrantRow) =
        MapSqlParameterSource()
            .addValue("id", grant.id)
            .addValue("type", grant.type.wire)
            .addValue("family", grant.familyId)
            .addValue("code", grant.codeId, Types.OTHER)
            .addValue("parent", grant.delegation?.parentGrantId, Types.OTHER)
            .addValue("client", grant.clientId)
            .addValue("clientRevision", grant.clientRevision)
            .addValue("delegationClient", grant.delegation?.delegationClientId, Types.OTHER)
            .addValue("ownerEpoch", grant.delegation?.ownerEpoch, Types.BIGINT)
            .addValue("operation", grant.delegation?.operationGrantId, Types.OTHER)
            .addValue("subject", grant.subjectPrincipalId)
            .addValue("principal", if (grant.service) "service" else "human")
            .addValue("actor", grant.actorPrincipalId, Types.OTHER)
            .addValue("actorKind", grant.actorPrincipalId?.let { "human" })
            .addValue("audience", grant.audience)
            .addValue("scope", if (grant.tenantId == null) "business" else "tenant")
            .addValue("tenant", grant.tenantId, Types.OTHER)
            .addValue("role", grant.roleCode)
            .addValue("assignment", grant.assignmentId)
            .addValue("assignmentRevision", grant.assignmentRevision)
            .addValue("sid", grant.signIn?.sid, Types.OTHER)
            .addValue("sessionRevision", grant.signIn?.sessionRevision, Types.BIGINT)
            .addValue("contextRevision", grant.signIn?.contextRevision, Types.BIGINT)
            .addValue("entry", grant.signIn?.entryId, Types.OTHER)
            .addValue("binding", grant.signIn?.providerBindingId, Types.OTHER)
            .addValue("link", grant.signIn?.identityLinkId, Types.OTHER)
            .addValue("kid", grant.clientKid)
            .addValue("signingKey", grant.signingKeyId)
            .addValue("generation", grant.delegation?.generation, Types.BIGINT)
            .addValue("pins", grant.pinsJson)
            .addValue("authorizationEpoch", grant.authorizationEpoch)
            .addValue("restoreEpoch", grant.restoreEpoch)
            .addValue("issuedAt", Timestamp.from(grant.issuedAt))
            .addValue("expiresAt", Timestamp.from(grant.expiresAt))

    private companion object {
        val INSERT_GRANT =
            """
            INSERT INTO business_auth.oauth_grants (
                id, grant_type, family_id, code_id, parent_grant_id, client_id, client_revision, delegation_client_id,
                delegation_owner_epoch, operation_grant_id, subject_principal_id, principal_type, actor_principal_id, actor_kind,
                audience, scope, tenant_id, role_code, assignment_id, assignment_revision, session_id, session_revision,
                context_revision, entry_id, provider_binding_id, identity_link_id, client_kid, signing_key_id, generation, pins_json,
                authorization_epoch, restore_epoch, issued_at, expires_at)
            VALUES (
                :id, :type, :family, :code, :parent, :client, :clientRevision, :delegationClient,
                :ownerEpoch, :operation, :subject, :principal, :actor, :actorKind,
                :audience, :scope, :tenant, :role, :assignment, :assignmentRevision, :sid, :sessionRevision,
                :contextRevision, :entry, :binding, :link, :kid, :signingKey, :generation, CAST(:pins AS jsonb),
                :authorizationEpoch, :restoreEpoch, :issuedAt, :expiresAt)
            """.trimIndent()

        val SELECT_GRANT =
            """
            SELECT g.id, g.grant_type, g.family_id, g.code_id, g.parent_grant_id, g.client_id, g.client_revision, g.delegation_client_id,
                   g.delegation_owner_epoch, g.operation_grant_id, g.subject_principal_id, g.actor_principal_id, g.audience,
                   g.tenant_id, g.role_code, g.assignment_id, g.assignment_revision, g.session_id, g.session_revision,
                   g.context_revision, g.entry_id, g.provider_binding_id, g.identity_link_id, g.client_kid, g.signing_key_id,
                   g.generation, g.pins_json::text AS pins, g.authorization_epoch, g.restore_epoch, g.issued_at, g.expires_at,
                   g.revision, (g.state = 'ACTIVE') AS active,
                   (g.state = 'ACTIVE' AND g.expires_at > pg_catalog.clock_timestamp()) AS usable,
                   (f.state = 'OPEN') AS family_open, f.revision AS family_revision, f.generation AS family_generation,
                   f.subject_token_id AS family_subject_token
              FROM business_auth.oauth_grants g JOIN business_auth.oauth_families f ON f.id = g.family_id
            """.trimIndent()

        val GRANT_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                StoredBusinessGrant(
                    row = grantOf(rs),
                    revision = rs.getLong("revision"),
                    active = rs.getBoolean("active"),
                    usable = rs.getBoolean("usable"),
                    familyOpen = rs.getBoolean("family_open"),
                    familyRevision = rs.getLong("family_revision"),
                    familyGeneration = rs.getLong("family_generation"),
                    familySubjectTokenId = rs.uuid("family_subject_token"),
                )
            }

        private fun grantOf(rs: ResultSet) =
            BusinessOauthGrantRow(
                id = rs.getObject("id", UUID::class.java),
                type = BusinessGrantType.fromWire(rs.getString("grant_type")),
                familyId = rs.getObject("family_id", UUID::class.java),
                codeId = rs.uuid("code_id"),
                clientId = rs.getObject("client_id", UUID::class.java),
                clientRevision = rs.getLong("client_revision"),
                subjectPrincipalId = rs.getObject("subject_principal_id", UUID::class.java),
                actorPrincipalId = rs.uuid("actor_principal_id"),
                audience = rs.getString("audience"),
                tenantId = rs.uuid("tenant_id"),
                roleCode = rs.getString("role_code"),
                assignmentId = rs.getObject("assignment_id", UUID::class.java),
                assignmentRevision = rs.getLong("assignment_revision"),
                signIn = signInOf(rs),
                delegation = delegationOf(rs),
                clientKid = rs.getString("client_kid"),
                signingKeyId = rs.getObject("signing_key_id", UUID::class.java),
                pinsJson = rs.getString("pins"),
                authorizationEpoch = rs.getLong("authorization_epoch"),
                restoreEpoch = rs.getLong("restore_epoch"),
                issuedAt = rs.getObject("issued_at", OffsetDateTime::class.java).toInstant(),
                expiresAt = rs.getObject("expires_at", OffsetDateTime::class.java).toInstant(),
            )

        private fun signInOf(rs: ResultSet): BusinessGrantSignInPin? =
            rs.uuid("session_id")?.let { sid ->
                BusinessGrantSignInPin(
                    sid = sid,
                    sessionRevision = rs.getLong("session_revision"),
                    contextRevision = rs.getLong("context_revision"),
                    entryId = rs.getObject("entry_id", UUID::class.java),
                    providerBindingId = rs.getObject("provider_binding_id", UUID::class.java),
                    identityLinkId = rs.getObject("identity_link_id", UUID::class.java),
                )
            }

        private fun delegationOf(rs: ResultSet): BusinessGrantDelegationPin? =
            rs.uuid("delegation_client_id")?.let { client ->
                BusinessGrantDelegationPin(
                    delegationClientId = client,
                    ownerEpoch = rs.getLong("delegation_owner_epoch"),
                    operationGrantId = rs.getObject("operation_grant_id", UUID::class.java),
                    generation = rs.getLong("generation"),
                    parentGrantId = rs.uuid("parent_grant_id"),
                )
            }

        private fun ResultSet.uuid(column: String): UUID? = getObject(column, UUID::class.java)
    }
}
