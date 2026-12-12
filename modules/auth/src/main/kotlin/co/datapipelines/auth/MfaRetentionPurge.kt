package co.datapipelines.auth

import co.datapipelines.persistence.FailureShape
import co.datapipelines.persistence.ScheduledJob
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import java.time.Instant

/**
 * Bounded, repeatable purge of expired MFA challenges and enrollment authorizations
 * (#1237, dp-auth-spec §5).
 *
 * Deletes ONLY rows whose `expires_at <= now`, retaining consumed/revoked replay state through
 * their full validity window. Challenges are deleted before authorizations so FK references
 * clear cleanly. Failures log a bounded WARN (class + SQLState) and count under
 * [ScheduledJob.MFA_RETENTION].
 */
class MfaRetentionPurge(
    private val repository: MfaRepository,
    meterRegistry: MeterRegistry? = null,
    private val clock: () -> Instant = Instant::now,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val maxBatchesPerTick: Int = DEFAULT_MAX_BATCHES,
) {
    private val failedTicks: Counter? =
        meterRegistry?.let { registry ->
            Counter
                .builder(ScheduledJob.FAILED_TICK_METER)
                .description(ScheduledJob.FAILED_TICK_DESCRIPTION)
                .tag(ScheduledJob.JOB_TAG, ScheduledJob.MFA_RETENTION.tag)
                .register(registry)
        }

    data class PurgeOutcome(
        val challengesDeleted: Int,
        val authorizationsDeleted: Int,
    )

    fun purgeOnce(): PurgeOutcome {
        val cutoff = clock()
        var challenges = 0
        var authorizations = 0
        try {
            challenges = drainBatches { repository.purgeExpiredChallengesBatch(cutoff, batchSize) }
            authorizations = drainBatches { repository.purgeExpiredAuthorizationsBatch(cutoff, batchSize) }
        } catch (e: DataAccessException) {
            LOG.warn(
                "event=auth.mfa_retention_failed error={} sql_state={}",
                FailureShape.cause(e),
                FailureShape.sqlState(e),
            )
            failedTicks?.increment()
        }
        if (challenges > 0 || authorizations > 0) {
            LOG.info(
                "event=auth.mfa_purged challenges={} authorizations={}",
                challenges,
                authorizations,
            )
        }
        return PurgeOutcome(challenges, authorizations)
    }

    private fun drainBatches(deleteOneBatch: () -> Int): Int {
        var total = 0
        repeat(maxBatchesPerTick) {
            val removed = deleteOneBatch()
            total += removed
            if (removed < batchSize) return total
        }
        return total
    }

    companion object {
        const val DEFAULT_BATCH_SIZE = 500
        const val DEFAULT_MAX_BATCHES = 20
        private val LOG = LoggerFactory.getLogger(MfaRetentionPurge::class.java)
    }
}
