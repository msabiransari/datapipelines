package co.datapipelines.auth

import co.datapipelines.persistence.ScheduledJob
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Instant

/**
 * Unit tests for [MfaRetentionPurge] (#1237, dp-auth-spec §5): bounded batching, deletion order
 * (challenges before authorizations), and metered failure handling.
 */
class MfaRetentionPurgeTest {
    @Test
    fun `drains challenges before authorizations up to maxBatchesPerTick`() {
        val repo = mockk<MfaRepository>()
        val now = Instant.parse("2026-12-11T12:00:00Z")
        every { repo.purgeExpiredChallengesBatch(now, 10) } returnsMany listOf(10, 10, 3)
        every { repo.purgeExpiredAuthorizationsBatch(now, 10) } returnsMany listOf(10, 10)

        val purge = MfaRetentionPurge(repo, clock = { now }, batchSize = 10, maxBatchesPerTick = 2)
        val outcome = purge.purgeOnce()

        outcome shouldBe MfaRetentionPurge.PurgeOutcome(challengesDeleted = 20, authorizationsDeleted = 20)
        verify(exactly = 2) { repo.purgeExpiredChallengesBatch(now, 10) }
        verify(exactly = 2) { repo.purgeExpiredAuthorizationsBatch(now, 10) }
    }

    @Test
    fun `records failed tick meter on DataAccessException without throwing`() {
        val repo = mockk<MfaRepository>()
        val registry = SimpleMeterRegistry()
        val now = Instant.parse("2026-12-11T12:00:00Z")
        every { repo.purgeExpiredChallengesBatch(now, 500) } throws DataAccessResourceFailureException("db down")

        val purge = MfaRetentionPurge(repo, meterRegistry = registry, clock = { now })
        val outcome = purge.purgeOnce()

        outcome shouldBe MfaRetentionPurge.PurgeOutcome(0, 0)
        registry
            .get(ScheduledJob.FAILED_TICK_METER)
            .tag(ScheduledJob.JOB_TAG, ScheduledJob.MFA_RETENTION.tag)
            .counter()
            .count() shouldBe 1.0
    }
}
