package co.datapipelines.auth.oauth

import co.datapipelines.auth.business.BusinessSessionClosing
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The initial facts of a session opened through this issuer; [state] is the wire name of a Business session state. */
data class ProtocolSessionRow(
    val sid: UUID,
    val clientId: UUID,
    val state: String,
    val subjectPrincipalId: UUID?,
    val actorPrincipalId: UUID?,
    val selectedAssignmentId: UUID?,
    /** Null for a native session, which has no browser. */
    val origin: String?,
    val entryId: UUID,
    val identityLinkId: UUID?,
    val evidenceProofId: UUID?,
    val pinsJson: String,
    val sessionRevision: Long,
    val contextRevision: Long,
    val restoreEpoch: Long,
    val createdAt: Instant,
    val expiresAt: Instant,
)

/** A stored session; [live] is on the primary's clock and covers its state, its idle time and its absolute end. */
data class StoredProtocolSession(
    val row: ProtocolSessionRow,
    val live: Boolean,
    val lastActivityAt: Instant,
    /** The tenant of the selected assignment; null at the Business scope and while nothing is selected. */
    val selectedTenantId: UUID?,
)

/** A live bearer of one session, at the revisions it was issued for. */
data class SessionBearerRow(
    val sid: UUID,
    val clientId: UUID,
    val sessionRevision: Long,
    val contextRevision: Long,
    val restoreEpoch: Long,
)

/** The current page proof of a session, still sealed. */
class SealedPageProof(
    val id: UUID,
    val contextRevision: Long,
    val sealed: ByteArray,
)

/** The clock limits of a session. */
object SessionLimits {
    val IDLE: Duration = Duration.ofMinutes(30)
    val ABSOLUTE: Duration = Duration.ofHours(8)
    val BEARER: Duration = Duration.ofMinutes(15)
    const val MAX_BEARERS = 32
}

/**
 * The Business sessions this issuer opens, with their bearers and page proofs (#1239 §A.2, Business V7). A session that
 * was made by an administrative command is never found here: it carries no resource authority.
 */
class BusinessProtocolSessionRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun insert(
        row: ProtocolSessionRow,
        locatorDigest: ByteArray?,
    ) {
        jdbc.update(
            """
            INSERT INTO business_auth.sessions (
                sid, client_id, subject_principal_id, subject_kind, actor_principal_id, actor_kind, selected_assignment_id,
                session_revision, context_revision, restore_epoch, state, expires_at, created_at, updated_at, protocol,
                origin, entry_id, identity_link_id, evidence_proof_id, pins_json, last_activity_at, locator_digest)
            VALUES (
                :sid, :client, :subject, 'human', :actor, :actorKind, :assignment,
                :sessionRevision, :contextRevision, :restoreEpoch, :state, :expiresAt, :createdAt, :createdAt, TRUE,
                :origin, :entry, :link, :evidence, CAST(:pins AS jsonb), :createdAt, :locator)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("sid", row.sid)
                .addValue("client", row.clientId)
                .addValue("subject", row.subjectPrincipalId, Types.OTHER)
                .addValue("actor", row.actorPrincipalId, Types.OTHER)
                .addValue("actorKind", "human".takeIf { row.actorPrincipalId != null }, Types.VARCHAR)
                .addValue("assignment", row.selectedAssignmentId, Types.OTHER)
                .addValue("sessionRevision", row.sessionRevision)
                .addValue("contextRevision", row.contextRevision)
                .addValue("restoreEpoch", row.restoreEpoch)
                .addValue("state", row.state)
                .addValue("expiresAt", Timestamp.from(row.expiresAt))
                .addValue("createdAt", Timestamp.from(row.createdAt))
                .addValue("origin", row.origin, Types.VARCHAR)
                .addValue("entry", row.entryId)
                .addValue("link", row.identityLinkId, Types.OTHER)
                .addValue("evidence", row.evidenceProofId, Types.OTHER)
                .addValue("pins", row.pinsJson)
                .addValue("locator", locatorDigest, Types.BINARY),
        )
    }

    fun findByLocator(locatorDigest: ByteArray): StoredProtocolSession? = query("locator_digest = :key", "", locatorDigest)

    fun find(sid: UUID): StoredProtocolSession? = query("sid = :key", "", sid)

    fun findForShare(sid: UUID): StoredProtocolSession? = query("sid = :key", " FOR SHARE", sid)

    fun findForUpdate(sid: UUID): StoredProtocolSession? = query("sid = :key", " FOR UPDATE", sid)

    private fun query(
        predicate: String,
        lock: String,
        key: Any,
    ): StoredProtocolSession? =
        jdbc
            .query(
                "SELECT $COLUMNS FROM business_auth.sessions WHERE protocol AND $predicate$lock",
                mapOf("key" to key, "idle" to SessionLimits.IDLE.toSeconds()),
                MAPPER,
            ).singleOrNull()

    /**
     * Ends the session with its bearers, page proof, family and grants in one statement. Its fence is not closed here: the
     * caller has already ended every write the session admitted. False when it was over before.
     */
    fun end(sid: UUID): Boolean = jdbc.jdbcTemplate.queryForObject(BusinessSessionClosing.closing("s.sid = ?"), Int::class.java, sid) == 1

    /** Withholds a session whose end waits for its admitted writes. Its revisions stay, so the same end can be asked for again. */
    fun markPending(sid: UUID): Boolean =
        jdbc.update(
            "UPDATE business_auth.sessions SET state = 'PENDING_TRANSITION', updated_at = pg_catalog.clock_timestamp() " +
                "WHERE sid = :sid AND protocol AND state IN ('NO_ACCESS', 'CHOOSING', 'ACTIVE', 'ACTING')",
            mapOf("sid" to sid),
        ) == 1

    /**
     * The one unsettled transition of [sid] that [initiator] asked for, or null when there is none or more than one. With
     * [transitionId] only that very transition counts.
     */
    fun blockingTransition(
        sid: UUID,
        initiator: UUID,
        transitionId: UUID?,
    ): UUID? =
        jdbc
            .query(
                "SELECT transition_id FROM public.write_transitions WHERE sid = :sid AND namespace = 'business' AND state = 'pending' " +
                    "AND caller_kind = 'human' AND caller_id = :initiator " +
                    "AND (CAST(:id AS uuid) IS NULL OR transition_id = CAST(:id AS uuid)) LIMIT 2",
                MapSqlParameterSource()
                    .addValue("sid", sid)
                    .addValue("initiator", initiator.toString())
                    .addValue("id", transitionId?.toString(), Types.VARCHAR),
            ) { rs, _ -> rs.getObject("transition_id", UUID::class.java) }
            .singleOrNull()

    /** The session a Business transition is about, over or not. */
    fun findByTransition(transitionId: UUID): StoredProtocolSession? =
        query(
            "sid = (SELECT t.sid FROM public.write_transitions t WHERE t.transition_id = :key AND t.namespace = 'business')",
            "",
            transitionId,
        )

    /** The open family every credential of [sid] belongs to; without one the session gives nothing. */
    fun openFamily(sid: UUID): UUID? =
        jdbc
            .query(
                "SELECT id FROM business_auth.oauth_families WHERE session_id = :sid AND kind = 'code_child' AND state = 'OPEN'",
                mapOf("sid" to sid),
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }
            .singleOrNull()

    /**
     * Adds a bearer for the current revisions of a session whose row the caller holds, and closes the oldest beyond
     * [SessionLimits.MAX_BEARERS]. Other tabs keep theirs.
     */
    fun addBearer(
        bearer: SessionBearerRow,
        bearerDigest: ByteArray,
        createdAt: Instant,
        expiresAt: Instant,
    ) {
        jdbc.update(
            """
            INSERT INTO business_auth.session_bearers (
                id, session_id, client_id, bearer_digest, session_revision, context_revision, restore_epoch, created_at, expires_at)
            VALUES (:id, :sid, :client, :digest, :sessionRevision, :contextRevision, :restoreEpoch, :createdAt, :expiresAt)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", UUID.randomUUID())
                .addValue("sid", bearer.sid)
                .addValue("client", bearer.clientId)
                .addValue("digest", bearerDigest)
                .addValue("sessionRevision", bearer.sessionRevision)
                .addValue("contextRevision", bearer.contextRevision)
                .addValue("restoreEpoch", bearer.restoreEpoch)
                .addValue("createdAt", Timestamp.from(createdAt))
                .addValue("expiresAt", Timestamp.from(expiresAt)),
        )
        jdbc.update(
            """
            UPDATE business_auth.session_bearers SET state = 'CLOSED', closed_at = pg_catalog.clock_timestamp()
             WHERE id IN (
                   SELECT id FROM business_auth.session_bearers
                    WHERE session_id = :sid AND state = 'LIVE' AND expires_at > pg_catalog.clock_timestamp()
                    ORDER BY created_at DESC, id DESC OFFSET :kept)
            """.trimIndent(),
            mapOf("sid" to bearer.sid, "kept" to SessionLimits.MAX_BEARERS),
        )
    }

    /** The live, unexpired bearer behind [bearerDigest]; whether its revisions are still current is the caller's check. */
    fun findBearer(bearerDigest: ByteArray): SessionBearerRow? =
        jdbc
            .query(
                "SELECT session_id, client_id, session_revision, context_revision, restore_epoch FROM business_auth.session_bearers " +
                    "WHERE bearer_digest = :digest AND state = 'LIVE' AND expires_at > pg_catalog.clock_timestamp()",
                mapOf("digest" to bearerDigest),
            ) { rs, _ ->
                SessionBearerRow(
                    sid = rs.getObject("session_id", UUID::class.java),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    sessionRevision = rs.getLong("session_revision"),
                    contextRevision = rs.getLong("context_revision"),
                    restoreEpoch = rs.getLong("restore_epoch"),
                )
            }.singleOrNull()

    /** Makes [proof] the only live page proof of the session at its context revision; the earlier one ends here. */
    fun replacePageProof(
        session: ProtocolSessionRow,
        proof: SealedPageProof,
        proofDigest: ByteArray,
        encryptionKeyVersion: Int,
        createdAt: Instant,
    ) {
        jdbc.update(
            "UPDATE business_auth.page_proofs SET state = 'CLOSED', closed_at = pg_catalog.clock_timestamp() " +
                "WHERE session_id = :sid AND state = 'LIVE'",
            mapOf("sid" to session.sid),
        )
        jdbc.update(
            """
            INSERT INTO business_auth.page_proofs (
                id, session_id, client_id, context_revision, proof_digest, proof_sealed, encryption_key_version, created_at)
            VALUES (:id, :sid, :client, :contextRevision, :digest, :sealed, :keyVersion, :createdAt)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", proof.id)
                .addValue("sid", session.sid)
                .addValue("client", session.clientId)
                .addValue("contextRevision", proof.contextRevision)
                .addValue("digest", proofDigest)
                .addValue("sealed", proof.sealed)
                .addValue("keyVersion", encryptionKeyVersion)
                .addValue("createdAt", Timestamp.from(createdAt)),
        )
    }

    fun livePageProof(sid: UUID): SealedPageProof? =
        jdbc
            .query(
                "SELECT id, context_revision, proof_sealed FROM business_auth.page_proofs WHERE session_id = :sid AND state = 'LIVE'",
                mapOf("sid" to sid),
            ) { rs, _ ->
                SealedPageProof(rs.getObject("id", UUID::class.java), rs.getLong("context_revision"), rs.getBytes("proof_sealed"))
            }.singleOrNull()

    private companion object {
        const val COLUMNS =
            "sid, client_id, state, subject_principal_id, actor_principal_id, selected_assignment_id, origin, entry_id, " +
                "identity_link_id, evidence_proof_id, pins_json::text AS pins, session_revision, context_revision, restore_epoch, " +
                "created_at, expires_at, last_activity_at, (state NOT IN ('ENDED', 'EXPIRED', 'REVOKED') " +
                "AND expires_at > pg_catalog.clock_timestamp() " +
                "AND last_activity_at + make_interval(secs => :idle) > pg_catalog.clock_timestamp()) AS live, " +
                "(SELECT a.tenant_id FROM business_auth.assignments a WHERE a.id = sessions.selected_assignment_id) AS selected_tenant_id"

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                StoredProtocolSession(
                    row =
                        ProtocolSessionRow(
                            sid = rs.getObject("sid", UUID::class.java),
                            clientId = rs.getObject("client_id", UUID::class.java),
                            state = rs.getString("state"),
                            subjectPrincipalId = rs.getObject("subject_principal_id", UUID::class.java),
                            actorPrincipalId = rs.getObject("actor_principal_id", UUID::class.java),
                            selectedAssignmentId = rs.getObject("selected_assignment_id", UUID::class.java),
                            origin = rs.getString("origin"),
                            entryId = rs.getObject("entry_id", UUID::class.java),
                            identityLinkId = rs.getObject("identity_link_id", UUID::class.java),
                            evidenceProofId = rs.getObject("evidence_proof_id", UUID::class.java),
                            pinsJson = rs.getString("pins"),
                            sessionRevision = rs.getLong("session_revision"),
                            contextRevision = rs.getLong("context_revision"),
                            restoreEpoch = rs.getLong("restore_epoch"),
                            createdAt = rs.getTimestamp("created_at").toInstant(),
                            expiresAt = rs.getTimestamp("expires_at").toInstant(),
                        ),
                    live = rs.getBoolean("live"),
                    lastActivityAt = rs.getTimestamp("last_activity_at").toInstant(),
                    selectedTenantId = rs.getObject("selected_tenant_id", UUID::class.java),
                )
            }
    }
}
