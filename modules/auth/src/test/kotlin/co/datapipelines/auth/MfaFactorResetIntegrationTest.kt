package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * Real PostgreSQL proof of the shared [MfaFactorReset.executeInTransaction] step for both
 * `admin_recovery` and `host_bootstrap` issuers (#1237 r9 C10a):
 * - a recording hook runs once with the target member and new epoch inside the transaction;
 * - a throwing hook rolls back the epoch bump, prior authorization revocation, new authorization
 *   insert, `auth.factor.reset` audit row, and open-challenge invalidation.
 */
class MfaFactorResetIntegrationTest {
    private val dataSource = SharedPostgres.dataSource()
    private val jdbc = NamedParameterJdbcTemplate(dataSource)
    private val txManager = DataSourceTransactionManager(dataSource)
    private val tx = TransactionTemplate(txManager)
    private val users = UserRepository(jdbc)
    private val repository = MfaRepository(jdbc)
    private val auditLogger = AuditLogger(jdbc, ObjectMapper())
    private val sealer = MfaSealer(TestMfaSupport.sealer)

    @ParameterizedTest
    @ValueSource(strings = [MfaService.ISSUED_VIA_ADMIN_RECOVERY, MfaService.ISSUED_VIA_HOST_BOOTSTRAP])
    fun `shared reset invokes hooks inside the transaction and rolls everything back when a hook throws`(issuedVia: String) {
        val suffix = UUID.randomUUID().toString().take(8)
        val member = users.insert("reset-hook-$suffix@example.test", "Member", null, "local", "reset-$suffix", isAdmin = false)
        val actor =
            if (issuedVia == MfaService.ISSUED_VIA_ADMIN_RECOVERY) {
                users.insert("reset-admin-$suffix@example.test", "Admin", null, "local", "reset-admin-$suffix", isAdmin = true)
            } else {
                null
            }
        try {
            val now = Instant.parse("2026-12-12T12:00:00Z")
            val sealed = sealer.seal(member.id, TotpEngine.generateBase32Seed())
            repository.activateNewAuthenticator(member.id, sealed.ciphertext, sealed.keyVersion, 10L, now) shouldBe 1
            val priorAuthId = UUID.randomUUID()
            repository.insertEnrollmentAuthorization(
                id = priorAuthId,
                tokenDigest = MfaTokens.sha256Hex("prior-$priorAuthId"),
                memberId = member.id,
                issuedBy = null,
                issuedVia = issuedVia,
                createdAt = now.minusSeconds(60),
                expiresAt = now.plusSeconds(840),
            )
            val openChallengeId =
                TestMfaSupport.insertSeededChallenge(
                    repository,
                    member.id,
                    MfaChallengePurpose.LOGIN_CHALLENGE,
                    null,
                    null,
                    now,
                    now.plusSeconds(300),
                )

            assertThrowingHookRollsBack(member.id, actor?.id, issuedVia, now, openChallengeId, suffix)
            assertRecordingHookCommits(member.id, actor?.id, issuedVia, now, openChallengeId, suffix)
        } finally {
            cleanupMember(member.id)
            actor?.let { cleanupMember(it.id) }
        }
    }

    @Suppress("LongParameterList")
    private fun assertThrowingHookRollsBack(
        memberId: UUID,
        actorId: UUID?,
        issuedVia: String,
        now: Instant,
        openChallengeId: UUID,
        suffix: String,
    ) {
        val throwingHook = MfaFactorResetHook { _, _ -> throw IllegalStateException("synthetic hook failure") }
        val failedDigest = MfaTokens.sha256Hex("rolled-back-$suffix")
        shouldThrow<IllegalStateException> {
            tx.execute {
                MfaFactorReset.executeInTransaction(
                    repository = repository,
                    auditLogger = auditLogger,
                    resetHooks = listOf(throwingHook),
                    targetMemberId = memberId,
                    actorUserId = actorId,
                    issuedVia = issuedVia,
                    tokenDigest = failedDigest,
                    now = now,
                    expiresAt = now.plusSeconds(900),
                )
            }
        }
        val afterRollback = repository.findAuthenticator(memberId).shouldNotBeNull()
        afterRollback.epoch shouldBe 1
        afterRollback.status shouldBe MfaFactorStatus.ACTIVE
        openAuthCount(memberId) shouldBe 1
        authExistsByDigest(failedDigest) shouldBe false
        resetAuditCount(memberId) shouldBe 0
        isChallengeOpen(openChallengeId) shouldBe true
    }

    @Suppress("LongParameterList")
    private fun assertRecordingHookCommits(
        memberId: UUID,
        actorId: UUID?,
        issuedVia: String,
        now: Instant,
        openChallengeId: UUID,
        suffix: String,
    ) {
        val recorded = mutableListOf<Pair<UUID, Int>>()
        val recordingHook = MfaFactorResetHook { id, epoch -> recorded += id to epoch }
        val okDigest = MfaTokens.sha256Hex("committed-$suffix")
        val newEpoch =
            tx.execute {
                MfaFactorReset.executeInTransaction(
                    repository = repository,
                    auditLogger = auditLogger,
                    resetHooks = listOf(recordingHook),
                    targetMemberId = memberId,
                    actorUserId = actorId,
                    issuedVia = issuedVia,
                    tokenDigest = okDigest,
                    now = now,
                    expiresAt = now.plusSeconds(900),
                )
            }
        newEpoch shouldBe 2
        recorded shouldBe listOf(memberId to 2)
        repository.findAuthenticator(memberId).shouldNotBeNull().epoch shouldBe 2
        authExistsByDigest(okDigest) shouldBe true
        openAuthCount(memberId) shouldBe 1
        resetAuditCount(memberId) shouldBe 1
        isChallengeOpen(openChallengeId) shouldBe false
    }

    private fun openAuthCount(memberId: UUID): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM public.member_mfa_enrollment_authorizations " +
                    "WHERE member_id = :id AND consumed_at IS NULL AND revoked_at IS NULL",
                mapOf("id" to memberId),
                Int::class.javaObjectType,
            ),
        )

    private fun authExistsByDigest(digest: String): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM public.member_mfa_enrollment_authorizations WHERE token_digest = :d)",
            mapOf("d" to digest),
            Boolean::class.javaObjectType,
        ) == true

    private fun resetAuditCount(memberId: UUID): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM public.audit_log WHERE user_id = :id AND event = 'auth.factor.reset'",
                mapOf("id" to memberId),
                Int::class.javaObjectType,
            ),
        )

    private fun isChallengeOpen(id: UUID): Boolean =
        jdbc.queryForObject(
            "SELECT consumed_at IS NULL FROM public.member_mfa_challenges WHERE id = :id",
            mapOf("id" to id),
            Boolean::class.javaObjectType,
        ) == true

    private fun cleanupMember(memberId: UUID) {
        tx.executeWithoutResult {
            listOf("member_mfa_challenges", "member_mfa_enrollment_authorizations", "member_authenticators").forEach {
                jdbc.jdbcTemplate.update("DELETE FROM public.$it WHERE member_id = ?", memberId)
            }
            jdbc.jdbcTemplate.update("DELETE FROM public.audit_log WHERE user_id = ?", memberId)
            jdbc.jdbcTemplate.update("DELETE FROM public.users WHERE id = ?", memberId)
        }
    }
}
