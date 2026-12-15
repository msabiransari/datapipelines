package co.datapipelines.executor

import co.datapipelines.executor.RedisResultBudgetScripts.COMMIT_SCRIPT
import co.datapipelines.executor.RedisResultBudgetScripts.DIR_REGISTER_SCRIPT
import co.datapipelines.executor.RedisResultBudgetScripts.DIR_UNREGISTER_SCRIPT
import co.datapipelines.executor.RedisResultBudgetScripts.HOLD_ABANDONED_SCRIPT
import co.datapipelines.executor.RedisResultBudgetScripts.MARK_DISCARD_SCRIPT
import co.datapipelines.executor.RedisResultBudgetScripts.PRUNE_SCRIPT
import co.datapipelines.executor.RedisResultBudgetScripts.RECORD_FILL_SCRIPT
import co.datapipelines.executor.RedisResultBudgetScripts.RELEASE_SCRIPT
import co.datapipelines.executor.RedisResultBudgetScripts.RESERVE_SCRIPT
import co.datapipelines.executor.RedisResultBudgetScripts.RETAINED_AFTER_SCRIPT
import co.datapipelines.executor.RedisResultBudgetScripts.UPDATE_EXPIRY_SCRIPT
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Multi-replica atomic Redis implementation of [ResultBudgetTracker] (#1287).
 *
 * Uses hash-tagged keys per workspace (`dp:result:budget:{<workspaceId>}:*`) so each Lua script
 * executes atomically in a single Redis slot, with bounded expiring keys and automatic expiry
 * pruning on every admission and cleanup pass. The workspace directory the cleanup walks is a separate
 * key, kept consistent with the workspaces by epochs ([RedisResultBudgetScripts]).
 *
 * A pending discard that cannot even be recorded, because Redis itself is down, is remembered here (at most
 * [MAX_BUFFERED_DISCARDS]) and recorded by the first directory or discard read once Redis answers again.
 */
class RedisResultBudgetTracker(
    private val redis: StringRedisTemplate,
    private val clock: Clock = Clock.systemUTC(),
) : ResultBudgetTracker {
    private val bufferedDiscards: MutableSet<Pair<UUID, UUID>> = ConcurrentHashMap.newKeySet()

    override fun reserve(
        workspaceId: UUID,
        executionId: UUID,
        reservedBytes: Long,
        budget: WorkspaceResultBudget,
        leaseExpiresAt: Instant,
    ): BudgetReservationOutcome {
        val nowMs = clock.instant().toEpochMilli()
        val leaseMs = leaseExpiresAt.toEpochMilli()
        val result =
            redis.execute(
                RESERVE_SCRIPT,
                workspaceKeys(workspaceId),
                executionId.toString(),
                reservedBytes.toString(),
                budget.maxBytes.toString(),
                budget.maxConcurrentFills.toString(),
                budget.maxResults.toString(),
                leaseMs.toString(),
                nowMs.toString(),
                keyTtlMs(leaseMs, nowMs).toString(),
            )
        if (result > 0L) {
            registerWorkspace(workspaceId, result)
            return BudgetReservationOutcome.Admitted
        }
        val limit =
            when (result) {
                0L -> "max_concurrent_fills"
                -1L -> "max_results"
                else -> "max_bytes"
            }
        return BudgetReservationOutcome.Exhausted(limit)
    }

    override fun commit(
        workspaceId: UUID,
        executionId: UUID,
        actualBytes: Long,
        expiresAt: Instant,
    ) {
        val nowMs = clock.instant().toEpochMilli()
        val expiresAtMs = expiresAt.toEpochMilli()
        val epoch =
            redis.execute(
                COMMIT_SCRIPT,
                workspaceKeys(workspaceId),
                executionId.toString(),
                actualBytes.toString(),
                expiresAtMs.toString(),
                keyTtlMs(expiresAtMs, nowMs).toString(),
                nowMs.toString(),
            )
        registerWorkspace(workspaceId, epoch)
    }

    override fun updateExpiry(
        workspaceId: UUID,
        executionId: UUID,
        newExpiresAt: Instant,
    ) {
        redis.execute(
            UPDATE_EXPIRY_SCRIPT,
            listOf(retainedKey(workspaceId)),
            executionId.toString(),
            newExpiresAt.toEpochMilli().toString(),
        )
    }

    override fun release(
        workspaceId: UUID,
        executionId: UUID,
    ) {
        val emptied =
            redis.execute(
                RELEASE_SCRIPT,
                workspaceKeys(workspaceId),
                executionId.toString(),
                clock.instant().toEpochMilli().toString(),
                MIN_KEY_TTL_MS.toString(),
            )
        bufferedDiscards.remove(workspaceId to executionId)
        unregisterWorkspaceIfEpoch(workspaceId, emptied)
    }

    override fun markPendingDiscard(
        workspaceId: UUID,
        executionId: UUID,
    ) {
        try {
            recordDiscard(workspaceId, executionId)
            bufferedDiscards.remove(workspaceId to executionId)
        } catch (e: DataAccessException) {
            synchronized(bufferedDiscards) {
                if (bufferedDiscards.size < MAX_BUFFERED_DISCARDS) bufferedDiscards.add(workspaceId to executionId)
            }
            throw e
        }
    }

    override fun pendingDiscards(
        workspaceId: UUID,
        maxEntries: Int,
    ): List<UUID> {
        flushBufferedDiscards(workspaceId)
        if (maxEntries <= 0) return emptyList()
        return redis
            .opsForSet()
            .distinctRandomMembers(discardKey(workspaceId), maxEntries.toLong())
            .orEmpty()
            .mapNotNull(::uuidOrNull)
    }

    override fun isPendingDiscard(
        workspaceId: UUID,
        executionId: UUID,
    ): Boolean {
        flushBufferedDiscards(workspaceId)
        return redis.opsForSet().isMember(discardKey(workspaceId), executionId.toString()) == true
    }

    override fun holdAbandoned(
        workspaceId: UUID,
        executionId: UUID,
        leaseExpiresAt: Instant,
    ) {
        val nowMs = clock.instant().toEpochMilli()
        val leaseMs = leaseExpiresAt.toEpochMilli()
        val epoch =
            redis.execute(
                HOLD_ABANDONED_SCRIPT,
                workspaceKeys(workspaceId),
                executionId.toString(),
                leaseMs.toString(),
                nowMs.toString(),
                keyTtlMs(leaseMs, nowMs).toString(),
            )
        registerWorkspace(workspaceId, epoch)
    }

    override fun recordFill(
        workspaceId: UUID,
        fill: ResultReference.Reusable,
        lifetime: Duration,
    ) {
        redis.execute(
            RECORD_FILL_SCRIPT,
            listOf(fillsKey(workspaceId)),
            fill.fillId.toString(),
            fill.locator,
            (lifetime.toMillis() + KEY_TTL_BUFFER_MS).toString(),
        )
    }

    /** A record that cannot be read back is a failure, never "an execution's own content": that would free the wrong charge. */
    override fun referenceOf(
        workspaceId: UUID,
        contentId: UUID,
    ): ResultReference =
        redis
            .opsForHash<String, String>()
            .get(fillsKey(workspaceId), contentId.toString())
            ?.let(ResultReference::parse)
            ?: ResultReference.ExecutionSpecific(contentId)

    override fun forgetFill(
        workspaceId: UUID,
        contentId: UUID,
    ) {
        redis.opsForHash<String, String>().delete(fillsKey(workspaceId), contentId.toString())
    }

    override fun trackedWorkspaces(maxWorkspaces: Int): List<UUID> = directory().take(maxWorkspaces)

    override fun trackedWorkspacesAfter(
        afterWorkspace: UUID?,
        maxWorkspaces: Int,
    ): List<UUID> {
        flushBufferedDiscards(null)
        val ordered = directory().sortedBy(UUID::toString)
        // By value, not by position: the previous pass may have emptied and removed workspaces.
        val (inspected, following) = ordered.partition { afterWorkspace != null && it.toString() <= afterWorkspace.toString() }
        return (following + inspected).take(maxWorkspaces)
    }

    override fun pruneExpired(
        workspaceId: UUID,
        maxEntries: Int,
    ): List<UUID> {
        val reply =
            redis
                .execute(
                    PRUNE_SCRIPT,
                    workspaceKeys(workspaceId),
                    clock.instant().toEpochMilli().toString(),
                    maxEntries.toString(),
                    MIN_KEY_TTL_MS.toString(),
                ).orEmpty()
                .map { it.toString() }
        unregisterWorkspaceIfEpoch(workspaceId, reply.firstOrNull()?.toLongOrNull())
        return reply.drop(1).mapNotNull(::uuidOrNull)
    }

    override fun retainedExecutions(
        workspaceId: UUID,
        maxEntries: Int,
    ): List<UUID> {
        if (maxEntries <= 0) return emptyList()
        val members = redis.opsForZSet().range(retainedKey(workspaceId), 0, (maxEntries - 1).toLong()).orEmpty()
        return members.mapNotNull(::uuidOrNull)
    }

    override fun retainedExecutionsAfter(
        workspaceId: UUID,
        cursor: RetainedCursor?,
        maxEntries: Int,
    ): RetainedBatch {
        if (maxEntries <= 0) return RetainedBatch(emptyList(), cursor)
        val reply =
            redis
                .execute(
                    RETAINED_AFTER_SCRIPT,
                    listOf(retainedKey(workspaceId)),
                    maxEntries.toString(),
                    (cursor?.expiresAtMs ?: 0L).toString(),
                    cursor?.member.orEmpty(),
                ).orEmpty()
                .map { it.toString() }
        val entries = reply.drop(1).chunked(2) { (member, score) -> RetainedCursor(score.toDouble().toLong(), member) }
        return RetainedBatch(
            executionIds = entries.mapNotNull { uuidOrNull(it.member) },
            nextCursor = if (reply.firstOrNull() == MORE) entries.lastOrNull() else null,
        )
    }

    private fun recordDiscard(
        workspaceId: UUID,
        executionId: UUID,
    ) {
        val epoch =
            redis.execute(
                MARK_DISCARD_SCRIPT,
                workspaceKeys(workspaceId),
                executionId.toString(),
                clock.instant().toEpochMilli().toString(),
                (MIN_KEY_TTL_MS + KEY_TTL_BUFFER_MS).toString(),
            )
        registerWorkspace(workspaceId, epoch)
    }

    /** Records the marks Redis could not take earlier ([workspaceId]'s only, when given); stops at the first failure. */
    private fun flushBufferedDiscards(workspaceId: UUID?) {
        if (bufferedDiscards.isEmpty()) return
        bufferedDiscards
            .filter { workspaceId == null || it.first == workspaceId }
            .forEach { pair ->
                recordDiscard(pair.first, pair.second)
                bufferedDiscards.remove(pair)
            }
    }

    private fun registerWorkspace(
        workspaceId: UUID,
        epoch: Long?,
    ) {
        if (epoch == null || epoch <= 0L) return
        redis.execute(DIR_REGISTER_SCRIPT, listOf(WORKSPACES_KEY), workspaceId.toString(), epoch.toString())
    }

    private fun unregisterWorkspaceIfEpoch(
        workspaceId: UUID,
        emptyEpoch: Long?,
    ) {
        if (emptyEpoch == null || emptyEpoch <= 0L) return
        redis.execute(DIR_UNREGISTER_SCRIPT, listOf(WORKSPACES_KEY), workspaceId.toString(), emptyEpoch.toString())
    }

    private fun directory(): List<UUID> =
        redis
            .opsForHash<String, String>()
            .keys(WORKSPACES_KEY)
            .mapNotNull(::uuidOrNull)

    private fun workspaceKeys(workspaceId: UUID): List<String> =
        listOf(
            inflightKey(workspaceId),
            retainedKey(workspaceId),
            bytesKey(workspaceId),
            discardKey(workspaceId),
            abandonedKey(workspaceId),
            epochKey(workspaceId),
        )

    internal companion object {
        /** The workspace directory: a hash of workspace ID to the epoch of its latest registration. */
        const val WORKSPACES_KEY = "dp:result:budget:workspaces"
        private const val MIN_KEY_TTL_MS = 60_000L
        private const val KEY_TTL_BUFFER_MS = 60_000L
        private const val MAX_BUFFERED_DISCARDS = 10_000
        private const val MORE = "1"

        fun inflightKey(workspaceId: UUID): String = "dp:result:budget:{$workspaceId}:inflight"

        fun retainedKey(workspaceId: UUID): String = "dp:result:budget:{$workspaceId}:retained"

        fun bytesKey(workspaceId: UUID): String = "dp:result:budget:{$workspaceId}:bytes"

        fun discardKey(workspaceId: UUID): String = "dp:result:budget:{$workspaceId}:discard"

        fun abandonedKey(workspaceId: UUID): String = "dp:result:budget:{$workspaceId}:abandoned"

        fun epochKey(workspaceId: UUID): String = "dp:result:budget:{$workspaceId}:epoch"

        /** Fill id to locator, for the charges that are fills (#1288); the cleanup removes each with its bytes. */
        fun fillsKey(workspaceId: UUID): String = "dp:result:budget:{$workspaceId}:fills"

        private fun keyTtlMs(
            untilMs: Long,
            nowMs: Long,
        ): Long = (untilMs - nowMs).coerceAtLeast(MIN_KEY_TTL_MS) + KEY_TTL_BUFFER_MS

        private fun uuidOrNull(value: String): UUID? = runCatching { UUID.fromString(value) }.getOrNull()
    }
}
