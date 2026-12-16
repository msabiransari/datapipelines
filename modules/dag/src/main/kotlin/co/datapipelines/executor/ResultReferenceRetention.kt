package co.datapipelines.executor

import java.time.Clock
import java.time.Duration

/**
 * Deletes result bindings long after their content expired (#1288, metadata-db §8.1).
 *
 * A binding carries the access pins every read of its execution is judged by, the durable event record included, so it
 * outlives that record: the cutoff is the event retention plus one day after the content's own expiry. An execution
 * whose binding is gone answers `410 result.expired`, exactly as it did the moment its content expired.
 *
 * Bounded: at most [maxBatches] batches of [batchSize] rows a tick, oldest first; the next tick goes on. A failure is
 * the caller's to count (the retention tick isolates every step).
 */
class ResultReferenceRetention(
    private val bindings: ResultBindings,
    eventRetentionDays: Long,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val maxBatches: Int = DEFAULT_MAX_BATCHES,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val keptAfterExpiry: Duration = Duration.ofDays(eventRetentionDays + 1)

    fun purgeOnce(): Int {
        val cutoff = clock.instant().minus(keptAfterExpiry)
        var total = 0
        repeat(maxBatches) {
            val deleted = bindings.deleteExpiredBefore(cutoff, batchSize)
            total += deleted
            if (deleted < batchSize) return total
        }
        return total
    }

    private companion object {
        const val DEFAULT_BATCH_SIZE = 5_000
        const val DEFAULT_MAX_BATCHES = 20
    }
}
