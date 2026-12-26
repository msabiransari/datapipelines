package co.datapipelines.auth

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

/**
 * [MfaRepository.closeExpiredOldKeySetups] alone, on real PostgreSQL (#1237 r8 D2): one row of each
 * kind, one call with a given `now`. The count it feeds is pinned beside the other repository
 * cases in `AuthRepositoriesIntegrationTest`; the lock it waits on is proved in
 * `MfaKeyRetirementIntegrationTest`.
 */
class MfaCloseExpiredSetupsIntegrationTest {
    private val jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
    private val users = UserRepository(jdbc)

    @BeforeEach
    fun clearMfaRows() {
        listOf("member_mfa_challenges", "member_mfa_enrollment_authorizations", "member_authenticators").forEach {
            jdbc.jdbcTemplate.execute("DELETE FROM public.$it")
        }
    }

    @Test
    fun `closeExpiredOldKeySetups closes only older-key setups more than a minute past expiry`() {
        val mfa = MfaRepository(jdbc)
        val now = Instant.parse("2026-12-12T12:00:00Z")
        val keyV1 = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val keyV2 = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val sealerV1 = MfaSealer(TestMfaSupport.versionedSealer(mapOf(1 to keyV1), currentVersion = 1))
        val sealerV2 = MfaSealer(TestMfaSupport.versionedSealer(mapOf(1 to keyV1, 2 to keyV2), currentVersion = 2))
        val subject = "close-${UUID.randomUUID()}"
        val member = users.insertHumanFixture("$subject@example.test", "Close", null, "test", subject, isAdmin = false)
        val v1 = sealerV1.seal(member.id, TotpEngine.generateBase32Seed())
        val v2 = sealerV2.seal(member.id, TotpEngine.generateBase32Seed())
        val consumedAt = now.minusSeconds(900)

        val closed = mutableListOf<UUID>()
        val open = mutableListOf<UUID>()
        val untouched = mutableListOf<UUID>()
        for ((purpose, epoch) in listOf(MfaChallengePurpose.LOGIN_ENROLL to null, MfaChallengePurpose.REPLACE to 1)) {
            closed += TestMfaSupport.insertSeededChallenge(mfa, member.id, purpose, v1, epoch, now.minusSeconds(361), now.minusSeconds(61))
            open += TestMfaSupport.insertSeededChallenge(mfa, member.id, purpose, v1, epoch, now.minusSeconds(330), now.minusSeconds(30))
            open += TestMfaSupport.insertSeededChallenge(mfa, member.id, purpose, v1, epoch, now, now.plusSeconds(300))
            untouched +=
                TestMfaSupport.insertSeededChallenge(mfa, member.id, purpose, v2, epoch, now.minusSeconds(3600), now.minusSeconds(3300))
            untouched +=
                TestMfaSupport
                    .insertSeededChallenge(mfa, member.id, purpose, v1, epoch, now.minusSeconds(3600), now.minusSeconds(3300))
                    .also { mfa.consumeChallenge(it, consumedAt) shouldBe true }
        }
        untouched +=
            TestMfaSupport.insertSeededChallenge(
                mfa,
                member.id,
                MfaChallengePurpose.LOGIN_CHALLENGE,
                null,
                null,
                now.minusSeconds(3600),
                now.minusSeconds(3300),
            )
        val before = untouched.associateWith { challengeState(it) }

        mfa.closeExpiredOldKeySetups(currentVersion = 2, now = now) shouldBe 2

        closed.forEachIndexed { i, id ->
            withClue("closed row $i") {
                challengeState(id) shouldBe ChallengeState(consumedAt = now, sealedPresent = false, keyVersion = null)
            }
        }
        open.forEachIndexed { i, id ->
            withClue("open row $i") { challengeState(id) shouldBe ChallengeState(consumedAt = null, sealedPresent = true, keyVersion = 1) }
        }
        untouched.forEachIndexed { i, id -> withClue("untouched row $i") { challengeState(id) shouldBe before.getValue(id) } }
        mfa.countSeedsNeedingRewrap(currentVersion = 2) shouldBe MfaRepository.RewrapCounts(activeRemaining = 0, pendingSetups = 4)
        mfa.closeExpiredOldKeySetups(currentVersion = 2, now = now) shouldBe 0
    }

    private data class ChallengeState(
        val consumedAt: Instant?,
        val sealedPresent: Boolean,
        val keyVersion: Int?,
    )

    private fun challengeState(id: UUID): ChallengeState =
        checkNotNull(
            jdbc.queryForObject(
                """
                SELECT consumed_at, pending_secret_sealed IS NOT NULL AS sealed_present, pending_encryption_key_version
                  FROM public.member_mfa_challenges
                 WHERE id = :id
                """.trimIndent(),
                mapOf("id" to id),
            ) { rs, _ ->
                ChallengeState(
                    consumedAt = rs.getTimestamp("consumed_at")?.toInstant(),
                    sealedPresent = rs.getBoolean("sealed_present"),
                    keyVersion = rs.getObject("pending_encryption_key_version")?.let { (it as Number).toInt() },
                )
            },
        )
}
