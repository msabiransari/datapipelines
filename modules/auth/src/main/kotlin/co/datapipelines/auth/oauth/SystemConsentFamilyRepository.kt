package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** The family of one confirmation, as the registry that recorded the confirmation opens it. */
class NewSystemConsentFamily(
    val id: UUID,
    val authorizationId: UUID,
    val authorizationRevision: Long,
    val authorityId: UUID,
    val authorityRevision: Long,
    val originClientId: UUID,
    val backendClientId: UUID,
    val signIn: SignInPin,
    val expiresAt: Instant,
)

/** One confirmation's family. [live] is open and not expired on the primary's clock. */
data class SystemConsentFamily(
    val id: UUID,
    val authorizationId: UUID,
    val authorizationRevision: Long,
    val authorityId: UUID,
    val originClientId: UUID,
    val backendClientId: UUID,
    val signIn: SignInPin,
    /** Zero before the first pickup. */
    val generation: Long,
    val subjectTokenId: UUID?,
    val live: Boolean,
    val expiresAt: Instant,
)

/**
 * The dedicated families of members' confirmations on primary (#1239 §A.2, V81). A family names the generation whose subject
 * token still counts; every pickup replaces it, and nothing moves the family's own end.
 */
class SystemConsentFamilyRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /**
     * Opens [family] under its originating authority, which is held exclusively and must still be live at the revision the
     * member reviewed; false changes nothing. The member's displayed list of confirmations changes with it.
     */
    fun open(family: NewSystemConsentFamily): Boolean {
        val linked =
            jdbc.update(
                "UPDATE public.oauth_system_origin_authorities SET withdrawal_view_revision = withdrawal_view_revision + 1 " +
                    "WHERE id = :authority AND state = 'LIVE' AND revision = :authorityRevision AND client_id = :client " +
                    "AND member_id = :member AND ceremony_id = :ceremony AND expires_at >= :expiresAt " +
                    "AND expires_at > pg_catalog.clock_timestamp()",
                parameters(family),
            )
        if (linked != 1) return false
        jdbc.update(
            "INSERT INTO public.oauth_families (id, kind, client_id, subject_user_id, ceremony_id, factor_epoch, authority_id, " +
                "authorization_id, authorization_revision, backend_client_id, created_at, expires_at) VALUES (:id, 'consent', :client, " +
                ":member, :ceremony, :epoch, :authority, :authorization, :authorizationRevision, :backend, " +
                "pg_catalog.clock_timestamp(), :expiresAt)",
            parameters(family),
        )
        return true
    }

    /** The family held exclusively: pickup, exchange and withdrawal of one confirmation happen one after another. */
    fun findForUpdate(id: UUID): SystemConsentFamily? = query("id = :id AND kind = 'consent' FOR UPDATE", id)

    fun findByAuthorization(authorizationId: UUID): SystemConsentFamily? =
        query("authorization_id = :id AND kind = 'consent'", authorizationId)

    private fun query(
        where: String,
        id: UUID,
    ): SystemConsentFamily? =
        jdbc
            .query(
                "SELECT id, authorization_id, authorization_revision, authority_id, client_id, backend_client_id, subject_user_id, " +
                    "ceremony_id, factor_epoch, generation, subject_token_id, expires_at, " +
                    "(state = 'OPEN' AND expires_at > pg_catalog.clock_timestamp()) AS live FROM public.oauth_families WHERE $where",
                mapOf("id" to id),
                MAPPER,
            ).singleOrNull()

    /** Replaces generation [from] by the next one, whose only subject token is [subjectTokenId]. */
    fun advance(
        id: UUID,
        from: Long,
        subjectTokenId: UUID,
    ): Boolean =
        jdbc.update(
            "UPDATE public.oauth_families SET generation = generation + 1, subject_token_id = :token " +
                "WHERE id = :id AND kind = 'consent' AND state = 'OPEN' AND generation = :from",
            mapOf("id" to id, "from" to from, "token" to subjectTokenId),
        ) == 1

    /** Whether originating authority [id] is still live at [revision], held in share mode. */
    fun originForShare(
        id: UUID,
        revision: Long,
    ): OriginAuthorityRow? =
        jdbc
            .query(
                "SELECT id, action, action_grant_id, revision, (state = 'LIVE' AND expires_at > pg_catalog.clock_timestamp()) AS live " +
                    "FROM public.oauth_system_origin_authorities WHERE id = :id AND revision = :revision FOR SHARE",
                mapOf("id" to id, "revision" to revision),
            ) { rs, _ ->
                OriginAuthorityRow(
                    id = rs.getObject("id", UUID::class.java),
                    action = rs.getString("action"),
                    actionGrantId = rs.getObject("action_grant_id", UUID::class.java),
                    revision = rs.getLong("revision"),
                    live = rs.getBoolean("live"),
                )
            }.singleOrNull()

    /** The entry an originating authority was created through: a pickup enters by exactly that one. */
    fun entryOfOrigin(id: UUID): UUID? =
        jdbc
            .query("SELECT entry_id FROM public.oauth_system_origin_authorities WHERE id = :id", mapOf("id" to id)) { rs, _ ->
                rs.getObject("entry_id", UUID::class.java)
            }.singleOrNull()

    private fun parameters(family: NewSystemConsentFamily) =
        MapSqlParameterSource()
            .addValue("id", family.id)
            .addValue("authorization", family.authorizationId)
            .addValue("authorizationRevision", family.authorizationRevision)
            .addValue("authority", family.authorityId)
            .addValue("authorityRevision", family.authorityRevision)
            .addValue("client", family.originClientId)
            .addValue("backend", family.backendClientId)
            .addValue("member", family.signIn.memberId)
            .addValue("ceremony", family.signIn.ceremonyId)
            .addValue("epoch", family.signIn.factorEpoch)
            .addValue("expiresAt", Timestamp.from(family.expiresAt))

    private companion object {
        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                SystemConsentFamily(
                    id = rs.getObject("id", UUID::class.java),
                    authorizationId = rs.getObject("authorization_id", UUID::class.java),
                    authorizationRevision = rs.getLong("authorization_revision"),
                    authorityId = rs.getObject("authority_id", UUID::class.java),
                    originClientId = rs.getObject("client_id", UUID::class.java),
                    backendClientId = rs.getObject("backend_client_id", UUID::class.java),
                    signIn =
                        SignInPin(
                            memberId = rs.getObject("subject_user_id", UUID::class.java),
                            ceremonyId = rs.getObject("ceremony_id", UUID::class.java),
                            factorEpoch = rs.getInt("factor_epoch"),
                        ),
                    generation = rs.getLong("generation"),
                    subjectTokenId = rs.getObject("subject_token_id", UUID::class.java),
                    live = rs.getBoolean("live"),
                    expiresAt = rs.getObject("expires_at", OffsetDateTime::class.java).toInstant(),
                )
            }
    }
}
