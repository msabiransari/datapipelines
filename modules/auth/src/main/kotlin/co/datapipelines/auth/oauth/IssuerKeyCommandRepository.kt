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

enum class IssuerKeyAction(
    val wire: String,
) {
    ROTATE("rotate"),
    REVOKE("revoke"),
    ;

    companion object {
        fun fromWire(wire: String): IssuerKeyAction = entries.first { it.wire == wire }
    }
}

enum class IssuerKeyProgress { ACCEPTED, REPLACEMENT_DUE, KEY_APPLIED }

enum class IssuerKeyCommandState { PENDING, APPLIED, CONFLICT }

/** An accepted host command to store. Both digests are 32 bytes; the evidence itself is never stored. */
@Suppress("LongParameterList") // one row, one field per column
class NewIssuerKeyCommand(
    val commandId: UUID,
    val commandDigest: ByteArray,
    val action: IssuerKeyAction,
    val deploymentId: UUID,
    val targetKid: String,
    val expectedKeyRevision: Long,
    val reasonCode: String,
    val operatorRef: String,
    val evidenceDigest: ByteArray,
    val evidenceValidFrom: Instant,
    val evidenceValidUntil: Instant,
    val acceptedAt: Instant,
    val correlationId: String,
)

@Suppress("LongParameterList") // one row, one field per column
class IssuerKeyCommandRow(
    val commandId: UUID,
    val commandDigest: ByteArray,
    val action: IssuerKeyAction,
    val deploymentId: UUID,
    val jwtType: String,
    val targetKid: String,
    val expectedKeyRevision: Long,
    val reasonCode: String,
    val operatorRef: String,
    val correlationId: String,
    val state: IssuerKeyCommandState,
    val progress: IssuerKeyProgress,
    val resultKeyRevision: Long?,
    val replacementKid: String?,
    val revocationId: UUID?,
    val outcomeReason: String?,
)

/** The accepted host commands of one [side] (#1239 §A.4). A command's acceptance is written once and never edited. */
class IssuerKeyCommandRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    val side: OauthSide,
) {
    private val commands = side.table("oauth_issuer_key_commands")

    /** The metadata primary's own time, which every validity is judged by. */
    fun primaryNow(): Instant =
        requireNotNull(
            jdbc.queryForObject("SELECT pg_catalog.clock_timestamp()", emptyMap<String, Any>(), OffsetDateTime::class.java),
        ).toInstant()

    /** Stores [command] unless its id exists; true when this call stored it. */
    fun accept(command: NewIssuerKeyCommand): Boolean =
        jdbc.update(
            """
            INSERT INTO $commands (command_id, command_digest, action, deployment_id, jwt_type, target_kid, expected_key_revision,
                reason_code, operator_ref, evidence_digest, evidence_valid_from, evidence_valid_until, accepted_at, correlation_id)
            VALUES (:id, :digest, :action, :deployment, :type, :kid, :revision, :reason, :operator, :evidence, :from, :until, :at,
                :correlation)
            ON CONFLICT (command_id) DO NOTHING
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", command.commandId)
                .addValue("digest", command.commandDigest, Types.BINARY)
                .addValue("action", command.action.wire)
                .addValue("deployment", command.deploymentId)
                .addValue("type", side.jwtType)
                .addValue("kid", command.targetKid)
                .addValue("revision", command.expectedKeyRevision)
                .addValue("reason", command.reasonCode)
                .addValue("operator", command.operatorRef)
                .addValue("evidence", command.evidenceDigest, Types.BINARY)
                .addValue("from", command.evidenceValidFrom.atOffset(ZoneOffset.UTC))
                .addValue("until", command.evidenceValidUntil.atOffset(ZoneOffset.UTC))
                .addValue("at", command.acceptedAt.atOffset(ZoneOffset.UTC))
                .addValue("correlation", command.correlationId),
        ) == 1

    fun find(commandId: UUID): IssuerKeyCommandRow? =
        jdbc.query("SELECT $COLUMNS FROM $commands WHERE command_id = :id", mapOf("id" to commandId), mapper).singleOrNull()

    /** The pending command [commandId], locked; null when it is finished or another replica is working on it. */
    fun takePending(commandId: UUID): IssuerKeyCommandRow? =
        jdbc
            .query(
                "SELECT $COLUMNS FROM $commands WHERE command_id = :id AND state = 'PENDING' FOR UPDATE SKIP LOCKED",
                mapOf("id" to commandId),
                mapper,
            ).singleOrNull()

    /** Pending commands, a revocation that has not denied its key yet before anything else, then in order of acceptance. */
    fun pending(limit: Int): List<UUID> =
        jdbc.query(
            "SELECT command_id FROM $commands WHERE state = 'PENDING' " +
                "ORDER BY (action = 'revoke' AND progress = 'ACCEPTED') DESC, accepted_at, command_id LIMIT :limit",
            mapOf("limit" to limit),
        ) { rs, _ -> rs.getObject("command_id", UUID::class.java) }

    fun keyApplied(
        commandId: UUID,
        progress: IssuerKeyProgress,
        keyRevision: Long,
        replacementKid: String?,
        revocationId: UUID?,
    ): Int =
        jdbc.update(
            "UPDATE $commands SET progress = :progress, result_key_revision = :revision, replacement_kid = :replacement, " +
                "revocation_id = :revocation WHERE command_id = :id AND state = 'PENDING'",
            MapSqlParameterSource()
                .addValue("id", commandId)
                .addValue("progress", progress.name)
                .addValue("revision", keyRevision)
                .addValue("replacement", replacementKid, Types.VARCHAR)
                .addValue("revocation", revocationId, Types.OTHER),
        )

    fun finish(
        commandId: UUID,
        state: IssuerKeyCommandState,
        reason: String?,
    ): Int =
        jdbc.update(
            "UPDATE $commands SET state = :state, outcome_reason = :reason, completed_at = pg_catalog.clock_timestamp() " +
                "WHERE command_id = :id AND state = 'PENDING'",
            MapSqlParameterSource()
                .addValue("id", commandId)
                .addValue("state", state.name)
                .addValue("reason", reason, Types.VARCHAR),
        )

    private val mapper =
        RowMapper { rs: ResultSet, _: Int ->
            IssuerKeyCommandRow(
                commandId = rs.getObject("command_id", UUID::class.java),
                commandDigest = rs.getBytes("command_digest"),
                action = IssuerKeyAction.fromWire(rs.getString("action")),
                deploymentId = rs.getObject("deployment_id", UUID::class.java),
                jwtType = rs.getString("jwt_type"),
                targetKid = rs.getString("target_kid"),
                expectedKeyRevision = rs.getLong("expected_key_revision"),
                reasonCode = rs.getString("reason_code"),
                operatorRef = rs.getString("operator_ref"),
                correlationId = rs.getString("correlation_id"),
                state = IssuerKeyCommandState.valueOf(rs.getString("state")),
                progress = IssuerKeyProgress.valueOf(rs.getString("progress")),
                resultKeyRevision = rs.getLong("result_key_revision").takeUnless { rs.wasNull() },
                replacementKid = rs.getString("replacement_kid"),
                revocationId = rs.getObject("revocation_id", UUID::class.java),
                outcomeReason = rs.getString("outcome_reason"),
            )
        }

    private companion object {
        const val COLUMNS =
            "command_id, command_digest, action, deployment_id, jwt_type, target_kid, expected_key_revision, reason_code, " +
                "operator_ref, correlation_id, state, progress, result_key_revision, replacement_kid, revocation_id, outcome_reason"
    }
}
