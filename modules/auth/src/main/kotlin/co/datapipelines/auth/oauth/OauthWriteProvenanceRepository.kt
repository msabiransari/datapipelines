package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/** The grant one admitted write came from, and what that grant was pinned to when the write was admitted. */
class OauthWriteProvenance(
    val decisionId: UUID,
    val grantId: UUID,
    val pinsDigest: ByteArray,
)

/**
 * Which OAuth grant admitted a write (#1239 §A.4; V81, Business V7), one row per decision on its own side. A row is written
 * in the admission's transaction and never changes; a write without one was not admitted through OAuth.
 */
class OauthWriteProvenanceRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    val side: OauthSide,
) {
    private val table = side.table("oauth_write_provenance")

    fun insert(provenance: OauthWriteProvenance) {
        jdbc.update(
            "INSERT INTO $table (decision_id, grant_id, pins_digest) VALUES (:decision, :grant, :digest)",
            mapOf("decision" to provenance.decisionId, "grant" to provenance.grantId, "digest" to provenance.pinsDigest),
        )
    }

    fun find(decisionId: UUID): OauthWriteProvenance? =
        jdbc
            .query(
                "SELECT decision_id, grant_id, pins_digest FROM $table WHERE decision_id = :decision",
                mapOf("decision" to decisionId),
            ) { rs, _ ->
                OauthWriteProvenance(
                    decisionId = rs.getObject("decision_id", UUID::class.java),
                    grantId = rs.getObject("grant_id", UUID::class.java),
                    pinsDigest = rs.getBytes("pins_digest"),
                )
            }.singleOrNull()
}
