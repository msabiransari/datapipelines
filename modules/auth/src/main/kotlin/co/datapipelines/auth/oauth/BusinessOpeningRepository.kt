package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID

/** The credential one code exchange released: it opens one session for one client at one origin, within a minute. */
data class OpeningGrantRow(
    val id: UUID,
    val codeId: UUID,
    val familyId: UUID,
    val clientId: UUID,
    val origin: String,
    val audience: String,
    /** Null for a verified identity without a link. */
    val principalId: UUID?,
    val restoreEpoch: Long,
    val createdAt: Instant,
    val expiresAt: Instant,
)

/** A stored opening grant; [usable] is on the primary's clock. */
class StoredOpeningGrant(
    val row: OpeningGrantRow,
    val browserDigest: ByteArray,
    val usable: Boolean,
) {
    override fun toString(): String = "StoredOpeningGrant(id=${row.id}, client=${row.clientId}, usable=$usable)"
}

/** The one-use opening grants on primary (#1239 §A.2, Business V7), found only by the digest of the presented bearer. */
class BusinessOpeningRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun insert(
        row: OpeningGrantRow,
        grantDigest: ByteArray,
        browserDigest: ByteArray,
    ) {
        jdbc.update(
            """
            INSERT INTO business_auth.opening_grants (
                id, grant_digest, code_id, family_id, browser_digest, client_id, origin, audience, principal_id,
                restore_epoch, created_at, expires_at)
            VALUES (
                :id, :digest, :code, :family, :browser, :client, :origin, :audience, :principal,
                :restoreEpoch, :createdAt, :expiresAt)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", row.id)
                .addValue("digest", grantDigest)
                .addValue("code", row.codeId)
                .addValue("family", row.familyId)
                .addValue("browser", browserDigest)
                .addValue("client", row.clientId)
                .addValue("origin", row.origin)
                .addValue("audience", row.audience)
                .addValue("principal", row.principalId, Types.OTHER)
                .addValue("restoreEpoch", row.restoreEpoch)
                .addValue("createdAt", Timestamp.from(row.createdAt))
                .addValue("expiresAt", Timestamp.from(row.expiresAt)),
        )
    }

    fun findByDigest(grantDigest: ByteArray): StoredOpeningGrant? =
        jdbc
            .query(
                "SELECT $COLUMNS FROM business_auth.opening_grants WHERE grant_digest = :digest",
                mapOf("digest" to grantDigest),
                MAPPER,
            ).singleOrNull()

    /**
     * Spends the grant once and never after its expiry, on [sessionId] or, when an earlier session blocks the opening, on
     * nothing. The loser of a race sees false.
     */
    fun consume(
        id: UUID,
        sessionId: UUID?,
    ): Boolean =
        jdbc.update(
            "UPDATE business_auth.opening_grants SET state = 'CONSUMED', session_id = :sid, " +
                "consumed_at = pg_catalog.clock_timestamp() WHERE id = :id AND $USABLE",
            MapSqlParameterSource().addValue("id", id).addValue("sid", sessionId, Types.OTHER),
        ) == 1

    private companion object {
        const val USABLE = "state = 'ISSUED' AND expires_at > pg_catalog.clock_timestamp()"
        const val COLUMNS =
            "id, code_id, family_id, browser_digest, client_id, origin, audience, principal_id, restore_epoch, created_at, " +
                "expires_at, ($USABLE) AS usable"

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                StoredOpeningGrant(
                    row =
                        OpeningGrantRow(
                            id = rs.getObject("id", UUID::class.java),
                            codeId = rs.getObject("code_id", UUID::class.java),
                            familyId = rs.getObject("family_id", UUID::class.java),
                            clientId = rs.getObject("client_id", UUID::class.java),
                            origin = rs.getString("origin"),
                            audience = rs.getString("audience"),
                            principalId = rs.getObject("principal_id", UUID::class.java),
                            restoreEpoch = rs.getLong("restore_epoch"),
                            createdAt = rs.getTimestamp("created_at").toInstant(),
                            expiresAt = rs.getTimestamp("expires_at").toInstant(),
                        ),
                    browserDigest = rs.getBytes("browser_digest"),
                    usable = rs.getBoolean("usable"),
                )
            }
    }
}
