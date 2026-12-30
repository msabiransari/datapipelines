package co.datapipelines.application.pages

import co.datapipelines.pages.StaticSizeKey
import co.datapipelines.pages.StaticSizes
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Report of one bounded background static-size refresh & post-drain cleanup tick (P7 A2, P3 handoff). */
data class StaticSizeRefreshReport(
    val attempted: Int,
    val published: Int,
    val deferred: Int,
    val reclaimed: Int,
    val quiesced: Boolean,
)

/**
 * Bounded background coordinator over P3's [CanonicalSizeWorker] and [StaticSizes.reclaimObsolete].
 *
 * - Runs bounded batches on `dp-scheduled` under a per-tick monotonic deadline (`<= 3000 ms`).
 * - Applies exponential backoff on failing keys so persistently invalid/unavailable routes do not spin.
 * - Quiesces immediately once the installation is retired (`isRetired()` returns true).
 * - Reclaims obsolete static-size keys after rolling drain while preserving all active and staged keys.
 */
@Suppress("LongParameterList")
class CanonicalSizeRefreshService(
    private val worker: CanonicalSizeWorker,
    private val listPendingKeys: (maxBatch: Int) -> List<StaticSizeKey>,
    private val listActiveRetainedKeys: () -> Map<UUID, Set<StaticSizeKey>>,
    private val runCleanupTx: ((Connection) -> Int) -> Int,
    private val isRetired: () -> Boolean = { false },
    private val maxBatchPerTick: Int = DEFAULT_BATCH_SIZE,
    private val tickBudgetMs: Long = DEFAULT_TICK_BUDGET_MS,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    private data class BackoffState(
        val failures: Int,
        val retryAfterNanos: Long,
    )

    private val backoffs = ConcurrentHashMap<StaticSizeKey, BackoffState>()

    @Suppress("TooGenericExceptionCaught")
    fun tick(): StaticSizeRefreshReport {
        if (isRetired()) {
            return StaticSizeRefreshReport(attempted = 0, published = 0, deferred = 0, reclaimed = 0, quiesced = true)
        }
        val deadline = nanoClock() + TimeUnit.MILLISECONDS.toNanos(tickBudgetMs)
        val pending = listPendingKeys(maxBatchPerTick)
        var attempted = 0
        var published = 0
        var deferred = 0
        for (key in pending) {
            if (isRetired() || nanoClock() >= deadline) {
                deferred += (pending.size - attempted).coerceAtLeast(0)
                break
            }
            val now = nanoClock()
            val prior = backoffs[key]
            if (prior != null && now < prior.retryAfterNanos) {
                deferred++
            } else {
                attempted++
                val ok =
                    try {
                        worker.refresh(key)
                    } catch (_: Exception) {
                        false
                    }
                if (ok) {
                    published++
                    backoffs.remove(key)
                } else {
                    deferred++
                    recordFailure(key, now)
                }
            }
        }
        val reclaimed = if (!isRetired() && nanoClock() < deadline) reclaimObsoleteKeys() else 0
        return StaticSizeRefreshReport(attempted, published, deferred, reclaimed, quiesced = isRetired())
    }

    private fun recordFailure(
        key: StaticSizeKey,
        nowNanos: Long,
    ) {
        val nextFailures = (backoffs[key]?.failures ?: 0) + 1
        val shift = (nextFailures - 1).coerceAtMost(MAX_SHIFT)
        val delayMs = (initialBackoffMs shl shift).coerceAtMost(maxBackoffMs)
        backoffs[key] = BackoffState(nextFailures, nowNanos + TimeUnit.MILLISECONDS.toNanos(delayMs))
    }

    private fun reclaimObsoleteKeys(): Int {
        val retainedBySite = listActiveRetainedKeys()
        var total = 0
        for ((siteId, keepKeys) in retainedBySite) {
            if (isRetired()) break
            total += runCleanupTx { db -> StaticSizes(db).reclaimObsolete(siteId, keepKeys) }
        }
        return total
    }

    companion object {
        const val DEFAULT_BATCH_SIZE = 16
        const val DEFAULT_TICK_BUDGET_MS = 2_500L
        const val DEFAULT_INITIAL_BACKOFF_MS = 5_000L
        const val DEFAULT_MAX_BACKOFF_MS = 300_000L
        private const val MAX_SHIFT = 6
    }
}
