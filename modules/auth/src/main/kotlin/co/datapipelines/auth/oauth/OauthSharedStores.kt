package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** One minted family of either side. Its revision moves only when it closes. */
data class OauthFamilyRow(
    val id: UUID,
    val kind: OauthTargetKind,
    val clientId: UUID,
    /** Null only for the code family of a Business sign-in that has no person yet. */
    val subjectId: UUID?,
    val open: Boolean,
    val revision: Long,
)

/** Reads the minted families of one [side] and whether their closure is over (#1239 §A.4). */
class OauthFamilyRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    val side: OauthSide,
) {
    fun findFamily(id: UUID): OauthFamilyRow? =
        jdbc
            .query(
                "SELECT id, kind, client_id, ${side.subjectColumn} AS subject, (state = 'OPEN') AS open, revision " +
                    "FROM ${side.table(FAMILIES)} WHERE id = :id",
                mapOf("id" to id),
            ) { rs, _ ->
                OauthFamilyRow(
                    id = rs.getObject("id", UUID::class.java),
                    kind = OauthTargetKind.fromWire(rs.getString("kind")),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    subjectId = rs.getObject("subject", UUID::class.java),
                    open = rs.getBoolean("open"),
                    revision = rs.getLong("revision"),
                )
            }.singleOrNull()

    /** Whether a closure of family [familyId] still waits for writes that were admitted under it. */
    fun hasUnsettledClosure(familyId: UUID): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM ${side.table("oauth_revocation_targets")} t " +
                "JOIN ${side.table(FAMILIES)} f ON f.id::text = t.target_id AND f.kind = t.target_kind " +
                "WHERE f.id = :id AND t.settled_at IS NULL)",
            mapOf("id" to familyId),
            Boolean::class.java,
        ) == true

    private companion object {
        const val FAMILIES = "oauth_families"
    }
}

/** The spent client-assertion ids of one [side]. */
class OauthAssertionRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    private val side: OauthSide,
) {
    /** Records an assertion id until the assertion expires; false means it was already used on some replica. */
    fun consumeAssertion(
        clientId: UUID,
        jtiDigest: ByteArray,
        expiresAt: Instant,
    ): Boolean =
        jdbc.update(
            "INSERT INTO ${side.table("oauth_assertion_ids")} (client_id, jti_digest, consumed_at, expires_at) " +
                "SELECT :client, :digest, pg_catalog.clock_timestamp(), :expiresAt " +
                "WHERE CAST(:expiresAt AS timestamptz) > pg_catalog.clock_timestamp() ON CONFLICT DO NOTHING",
            mapOf("client" to clientId, "digest" to jtiDigest, "expiresAt" to Timestamp.from(expiresAt)),
        ) == 1
}
