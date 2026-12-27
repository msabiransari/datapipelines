package co.datapipelines.application.oauth

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.authorization.VerifiedUpstreamIdentity
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import org.postgresql.util.PSQLException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** An attempt as primary holds it. */
internal class AttemptRead(
    val id: UUID,
    val state: String,
    val challenge: String?,
    /** Whether the row still holds what its callback verified, and under which key version. */
    val holdsRecord: Boolean,
    val keyVersion: Int?,
    val expiresAt: Instant,
)

/** A proof as primary holds it. */
internal data class ProofRead(
    val state: String,
    val holdsEvidence: Boolean,
    val expiresAt: Instant,
)

/** Reads and moves the stored rows of sign-ins on primary, past every port (#1239). */
internal class SignInRows(
    private val rig: RegistryRig,
) {
    private val owner = rig.bed.migrator
    private val mapper = ObjectMapper()
    private val sealer = ContextSealer()

    fun attempt(browser: Browser): AttemptRead =
        requireNotNull(
            owner.queryForObject(
                "SELECT * FROM business_auth.oauth_attempts WHERE browser_digest = ?",
                { rs, _ ->
                    AttemptRead(
                        id = rs.getObject("id", UUID::class.java),
                        state = rs.getString("state"),
                        challenge = rs.getString("code_challenge"),
                        holdsRecord = rs.getBytes("verified_sealed") != null,
                        keyVersion = rs.getInt("verified_key_version").takeUnless { rs.wasNull() },
                        expiresAt = rs.getTimestamp("expires_at").toInstant(),
                    )
                },
                OpaqueSecrets.locatorDigest(browser.attempt),
            ),
        )

    /** The proofs made of [browser]'s sign-in. */
    fun proofsOf(browser: Browser): List<UUID> =
        owner
            .queryForList("SELECT id FROM business_auth.oauth_sign_in_proofs WHERE attempt_id = ?", UUID::class.java, attempt(browser).id)
            .filterNotNull()

    fun proof(id: UUID): ProofRead =
        requireNotNull(
            owner.queryForObject("SELECT * FROM business_auth.oauth_sign_in_proofs WHERE id = ?", { rs, _ -> proof(rs) }, id),
        )

    private fun proof(rs: ResultSet) =
        ProofRead(rs.getString("state"), rs.getBytes("evidence_sealed") != null, rs.getTimestamp("expires_at").toInstant())

    /** Moves the attempt back in time so that it ends [seconds] from now, under its normal constraints. */
    fun endAttemptIn(
        browser: Browser,
        seconds: Long,
    ) {
        owner.update(
            "UPDATE business_auth.oauth_attempts SET created_at = clock_timestamp() + make_interval(secs => ?) " +
                "- (expires_at - created_at), " +
                "expires_at = clock_timestamp() + make_interval(secs => ?) WHERE id = ?",
            seconds,
            seconds,
            attempt(browser).id,
        ) shouldBe 1
    }

    /** Lets the stored ends of a proof and of its attempt pass, and nothing else. */
    fun passStoredEnds(
        browser: Browser,
        proofId: UUID,
    ) {
        endAttemptIn(browser, PAST_SECONDS)
        owner.update(
            "UPDATE business_auth.oauth_sign_in_proofs SET created_at = clock_timestamp() - INTERVAL '2 minutes', " +
                "expires_at = clock_timestamp() - INTERVAL '1 second' WHERE id = ?",
            proofId,
        ) shouldBe 1
    }

    /** Seals other evidence into an unspent proof the way the issuer would, and leaves its stored end ahead. */
    fun reseal(
        proofId: UUID,
        change: (VerifiedUpstreamIdentity) -> VerifiedUpstreamIdentity,
    ) {
        val sealed =
            owner.queryForObject(
                "SELECT evidence_sealed FROM business_auth.oauth_sign_in_proofs WHERE id = ?",
                ByteArray::class.java,
                proofId,
            )
        val held = SealedIdentity.decode(sealer.open(requireNotNull(sealed), SealedIdentity.proofContext(proofId)))
        val changed = VerifiedCallback(change(held.identity), held.providerId, held.providerRevision)
        owner.update(
            "UPDATE business_auth.oauth_sign_in_proofs SET evidence_sealed = ? WHERE id = ?",
            sealer.seal(SealedIdentity.encode(changed), SealedIdentity.proofContext(proofId)),
            proofId,
        ) shouldBe 1
    }

    /** Inserts a copy of a real row with [changes]; answers the constraint that refused it, or null when it was taken. */
    fun refusedCopy(
        table: String,
        id: UUID,
        changes: Map<String, Any?>,
    ): String? {
        val fresh = mapOf("id" to UUID.randomUUID().toString()) + DIGESTS.getValue(table).associateWith { "\\x" + randomDigest() }
        val sql =
            "INSERT INTO business_auth.$table SELECT (jsonb_populate_record(NULL::business_auth.$table, " +
                "to_jsonb(t) || CAST(? AS jsonb))).* FROM business_auth.$table t WHERE t.id = ?"
        return try {
            owner.update(sql, mapper.writeValueAsString(fresh + changes), id) shouldBe 1
            null
        } catch (refused: DataIntegrityViolationException) {
            requireNotNull((refused.mostSpecificCause as PSQLException).serverErrorMessage?.constraint)
        }
    }

    private fun randomDigest(): String = (1..2).joinToString("") { UUID.randomUUID().toString().replace("-", "") }

    private companion object {
        const val PAST_SECONDS = -1L
        val DIGESTS =
            mapOf(
                "oauth_attempts" to listOf("browser_digest", "upstream_state_digest"),
                "oauth_sign_in_proofs" to listOf("proof_digest"),
            )
    }
}

/** Everything logged while [block] runs. */
internal fun loggedDuring(block: () -> Unit): List<String> {
    val root = LoggerFactory.getLogger("co.datapipelines") as Logger
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    root.addAppender(appender)
    try {
        block()
    } finally {
        root.detachAppender(appender)
        appender.stop()
    }
    return appender.list.map { it.formattedMessage }
}

/** The reasons of the refusals the issuer noted while [block] ran, in their order. */
internal fun reasonsDuring(block: () -> Unit): List<String> =
    loggedDuring(block).filter { it.startsWith("event=oauth.refused") }.map { it.substringAfter("reason=") }
