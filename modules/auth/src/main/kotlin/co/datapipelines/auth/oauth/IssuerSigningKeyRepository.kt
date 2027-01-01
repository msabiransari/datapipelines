package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Where an issuer key stands. Only [SIGNING] holds private material; [VERIFYING] still proves what it signed. */
enum class IssuerKeyState { SIGNING, VERIFYING, RETIRED, QUARANTINED }

/** Why a key left use; the database accepts exactly these. */
enum class IssuerKeyRetirement(
    val wire: String,
) {
    ROTATED("rotated"),
    REVOKED("revoked"),
}

/** One stored issuer key without its private material. */
data class IssuerKeyRow(
    val id: UUID,
    val kid: String,
    val state: IssuerKeyState,
    val revision: Long,
    val publicJwkJson: String,
    val lastIssuedExpiresAt: Instant?,
    /** False when the key belongs to a state of the installation that a restore replaced. */
    val currentRestore: Boolean,
    /** Whether the key may still prove a token now, on the primary's clock and whether or not a purge has run. */
    val provesTokens: Boolean,
)

/** The key a stored grant names. Unless it [stands], it proves nothing any more, whatever it signed. */
data class IssuerKeyPin(
    val kid: String,
    val stands: Boolean,
)

/** The signer with its sealed material. Not a data class: nothing may print or compare the ciphertext by accident. */
class IssuerSignerRow(
    val key: IssuerKeyRow,
    val sealed: ByteArray,
)

/** A generated key ready to store; [sealed] is already bound to its side and kid. */
class PreparedIssuerKey(
    val id: UUID,
    val kid: String,
    val publicJwkJson: String,
    val sealed: ByteArray,
    val encryptionKeyVersion: Int,
)

/**
 * The issuer signing keys of one [side] (#1239 §A.4; V81, Business V7). Every method runs on the metadata primary in the
 * caller's transaction, and every change is made under [lockIssuer], so at most one replica changes the current signer.
 */
class IssuerSigningKeyRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    val side: OauthSide,
) {
    private val keys = side.table("oauth_signing_keys")
    private val proves =
        "(k.state = 'SIGNING' OR (k.state = 'VERIFYING' AND k.last_issued_expires_at > pg_catalog.clock_timestamp()))"
    private val issuer = if (side == OauthSide.SYSTEM) "public.auth_registry_state" else "business_auth.installation"
    private val currentRestore =
        if (side == OauthSide.SYSTEM) {
            "TRUE"
        } else {
            "k.restore_epoch = (SELECT i.restore_epoch FROM business_auth.installation i WHERE i.singleton_key = 1)"
        }

    /** Locks the side's issuer row: exclusively to change a key, shared to issue under the current one. */
    fun lockIssuer(exclusive: Boolean) {
        val mode = if (exclusive) "FOR UPDATE" else "FOR SHARE"
        val found = jdbc.query("SELECT 1 FROM $issuer WHERE singleton_key = 1 $mode", emptyMap<String, Any>()) { _, _ -> true }
        check(found.size == 1) { "$issuer has no singleton row" }
    }

    /** Whether this side ever had a key, in any state. One that did never creates another implicitly. */
    fun hasHistory(): Boolean =
        jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM $keys)", emptyMap<String, Any>(), Boolean::class.java) == true

    fun currentSigner(forUpdate: Boolean = false): IssuerSignerRow? =
        jdbc
            .query(
                "SELECT ${columns()}, k.private_key_sealed FROM $keys k WHERE k.jwt_type = :type AND k.state = 'SIGNING'" +
                    if (forUpdate) " FOR UPDATE OF k" else "",
                mapOf("type" to side.jwtType),
            ) { rs, n -> IssuerSignerRow(requireNotNull(mapper.mapRow(rs, n)), rs.getBytes("private_key_sealed")) }
            .singleOrNull()

    fun find(
        kid: String,
        forUpdate: Boolean = false,
    ): IssuerKeyRow? =
        jdbc
            .query(
                "SELECT ${columns()} FROM $keys k WHERE k.kid = :kid" + if (forUpdate) " FOR UPDATE OF k" else "",
                mapOf("kid" to kid),
                mapper,
            ).singleOrNull()

    /**
     * Which key a stored grant was signed with, and whether what it signed still stands: it signs, it verifies, or it was
     * rotated out in the normal way. Any other state, a revoked or a quarantined key among them, does not stand.
     */
    fun pinOf(id: UUID): IssuerKeyPin? =
        jdbc
            .query(
                "SELECT k.kid, (k.state IN ('SIGNING', 'VERIFYING') " +
                    "OR (k.state = 'RETIRED' AND k.retire_cause = '${IssuerKeyRetirement.ROTATED.wire}')) AS stands " +
                    "FROM $keys k WHERE k.id = :id AND $currentRestore",
                mapOf("id" to id),
            ) { rs, _ -> IssuerKeyPin(rs.getString("kid"), rs.getBoolean("stands")) }
            .singleOrNull()

    /** The public keys a client may still need: the signer, and each verifier until its last token expired. */
    fun published(): List<IssuerKeyRow> =
        jdbc.query(
            "SELECT ${columns()} FROM $keys k WHERE $currentRestore AND $proves " +
                "ORDER BY k.created_at DESC, k.kid LIMIT $MAX_PUBLISHED",
            emptyMap<String, Any>(),
            mapper,
        )

    fun insertSigner(key: PreparedIssuerKey) {
        val restoreColumn = if (side == OauthSide.SYSTEM) "" else ", restore_epoch"
        val restoreValue = if (side == OauthSide.SYSTEM) "" else ", i.restore_epoch"
        val epoch = if (side == OauthSide.SYSTEM) "i.registry_revision" else "i.authorization_revision"
        val inserted =
            jdbc.update(
                "INSERT INTO $keys (id, kid, jwt_type, state, public_jwk_json, private_key_sealed, encryption_key_version, " +
                    "authorization_epoch, created_at$restoreColumn) SELECT :id, :kid, :type, 'SIGNING', CAST(:jwk AS jsonb), " +
                    ":sealed, :version, $epoch, pg_catalog.clock_timestamp()$restoreValue FROM $issuer i WHERE i.singleton_key = 1",
                MapSqlParameterSource()
                    .addValue("id", key.id)
                    .addValue("kid", key.kid)
                    .addValue("type", side.jwtType)
                    .addValue("jwk", key.publicJwkJson)
                    .addValue("sealed", key.sealed, Types.BINARY)
                    .addValue("version", key.encryptionKeyVersion),
            )
        check(inserted == 1) { "an issuer key is stored under its issuer row" }
    }

    /** Records that a token signed with [kid] lives until [expiresAt]; the verifier stays usable at least that long. */
    fun noteIssued(
        kid: String,
        expiresAt: Instant,
    ): Int =
        jdbc.update(
            "UPDATE $keys SET last_issued_expires_at = GREATEST(last_issued_expires_at, :expires) WHERE kid = :kid AND state = 'SIGNING'",
            mapOf("kid" to kid, "expires" to expiresAt.atOffset(ZoneOffset.UTC)),
        )

    /** Ends signing with [kid] and erases its private material; what it signed stays verifiable until it expires. */
    fun rotateOut(kid: String): Int =
        jdbc.update(
            "UPDATE $keys SET state = 'VERIFYING', private_key_sealed = NULL, encryption_key_version = NULL, revision = revision + 1, " +
                "rotated_at = pg_catalog.clock_timestamp(), " +
                "last_issued_expires_at = COALESCE(last_issued_expires_at, pg_catalog.clock_timestamp()) " +
                "WHERE kid = :kid AND state = 'SIGNING'",
            mapOf("kid" to kid),
        )

    /** Refuses [kid] from this commit on, for signing and for verifying, and erases its private material. */
    fun revoke(kid: String): Int =
        jdbc.update(
            "UPDATE $keys SET state = 'RETIRED', private_key_sealed = NULL, encryption_key_version = NULL, revision = revision + 1, " +
                "retired_at = pg_catalog.clock_timestamp(), retire_cause = '${IssuerKeyRetirement.REVOKED.wire}' " +
                "WHERE kid = :kid AND state IN ('SIGNING', 'VERIFYING')",
            mapOf("kid" to kid),
        )

    /** Retires the rotated keys whose last token has expired; their rows stay, so no kid is ever reused. */
    fun retireSpentVerifiers(limit: Int): Int =
        jdbc.update(
            "UPDATE $keys SET state = 'RETIRED', revision = revision + 1, retired_at = pg_catalog.clock_timestamp(), " +
                "retire_cause = '${IssuerKeyRetirement.ROTATED.wire}' WHERE id IN (SELECT id FROM $keys WHERE state = 'VERIFYING' " +
                "AND last_issued_expires_at <= pg_catalog.clock_timestamp() ORDER BY id LIMIT :limit FOR UPDATE SKIP LOCKED)",
            mapOf("limit" to limit),
        )

    private fun columns(): String =
        "k.id, k.kid, k.state, k.revision, k.public_jwk_json::text AS public_jwk, k.last_issued_expires_at, " +
            "$currentRestore AS current_restore, ($currentRestore AND $proves) AS proves_tokens"

    private val mapper =
        RowMapper { rs: ResultSet, _: Int ->
            IssuerKeyRow(
                id = rs.getObject("id", UUID::class.java),
                kid = rs.getString("kid"),
                state = IssuerKeyState.valueOf(rs.getString("state")),
                revision = rs.getLong("revision"),
                publicJwkJson = rs.getString("public_jwk"),
                lastIssuedExpiresAt = rs.getObject("last_issued_expires_at", OffsetDateTime::class.java)?.toInstant(),
                currentRestore = rs.getBoolean("current_restore"),
                provesTokens = rs.getBoolean("proves_tokens"),
            )
        }

    private companion object {
        /** A bound on one JWKS document; rotations within one token lifetime never come near it. */
        const val MAX_PUBLISHED = 20
    }
}
