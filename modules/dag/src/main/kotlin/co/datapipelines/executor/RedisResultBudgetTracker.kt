package co.datapipelines.executor

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Multi-replica atomic Redis implementation of [ResultBudgetTracker] (#1287).
 *
 * Uses hash-tagged keys per workspace (`dp:result:budget:{<workspaceId>}:*`) so each Lua script
 * executes atomically in a single Redis slot, with bounded expiring keys and automatic expiry
 * pruning on every admission and cleanup pass.
 */
class RedisResultBudgetTracker(
    private val redis: StringRedisTemplate,
    private val clock: Clock = Clock.systemUTC(),
) : ResultBudgetTracker {
    override fun reserve(
        workspaceId: UUID,
        executionId: UUID,
        reservedBytes: Long,
        budget: WorkspaceResultBudget,
        leaseExpiresAt: Instant,
    ): BudgetReservationOutcome {
        val nowMs = clock.instant().toEpochMilli()
        val leaseMs = leaseExpiresAt.toEpochMilli()
        val keyTtlMs = (leaseMs - nowMs).coerceAtLeast(MIN_KEY_TTL_MS) + KEY_TTL_BUFFER_MS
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
                keyTtlMs.toString(),
            )
        if (result == 1L) {
            redis.opsForSet().add(WORKSPACES_KEY, workspaceId.toString())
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
        val keyTtlMs = (expiresAtMs - nowMs).coerceAtLeast(MIN_KEY_TTL_MS) + KEY_TTL_BUFFER_MS
        redis.execute(
            COMMIT_SCRIPT,
            workspaceKeys(workspaceId),
            executionId.toString(),
            actualBytes.toString(),
            expiresAtMs.toString(),
            keyTtlMs.toString(),
        )
        redis.opsForSet().add(WORKSPACES_KEY, workspaceId.toString())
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
        val remaining =
            redis.execute(
                RELEASE_SCRIPT,
                workspaceKeys(workspaceId),
                executionId.toString(),
            )
        if (remaining == 0L) {
            redis.opsForSet().remove(WORKSPACES_KEY, workspaceId.toString())
        }
    }

    override fun trackedWorkspaces(maxWorkspaces: Int): List<UUID> {
        val members = redis.opsForSet().members(WORKSPACES_KEY).orEmpty()
        return members
            .asSequence()
            .take(maxWorkspaces)
            .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
            .toList()
    }

    override fun trackedWorkspacesAfter(
        afterWorkspace: UUID?,
        maxWorkspaces: Int,
    ): List<UUID> {
        val ordered =
            redis
                .opsForSet()
                .members(WORKSPACES_KEY)
                .orEmpty()
                .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
                .sortedBy(UUID::toString)
        // By value, not by position: the previous pass may have emptied and removed workspaces.
        val (inspected, following) = ordered.partition { afterWorkspace != null && it.toString() <= afterWorkspace.toString() }
        return (following + inspected).take(maxWorkspaces)
    }

    override fun pruneExpired(
        workspaceId: UUID,
        maxEntries: Int,
    ): List<UUID> {
        val nowMs = clock.instant().toEpochMilli()
        val removed =
            redis
                .execute(
                    PRUNE_SCRIPT,
                    workspaceKeys(workspaceId),
                    nowMs.toString(),
                    maxEntries.toString(),
                ).orEmpty()
        val remainingInflight = redis.opsForZSet().zCard(inflightKey(workspaceId)) ?: 0L
        val remainingRetained = redis.opsForZSet().zCard(retainedKey(workspaceId)) ?: 0L
        if (remainingInflight == 0L && remainingRetained == 0L) {
            redis.opsForSet().remove(WORKSPACES_KEY, workspaceId.toString())
        }
        return removed.mapNotNull { it?.toString()?.let { id -> runCatching { UUID.fromString(id) }.getOrNull() } }
    }

    override fun retainedExecutions(
        workspaceId: UUID,
        maxEntries: Int,
    ): List<UUID> {
        if (maxEntries <= 0) return emptyList()
        val members = redis.opsForZSet().range(retainedKey(workspaceId), 0, (maxEntries - 1).toLong()).orEmpty()
        return members.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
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
        val indexed = reply.firstOrNull()?.toLong() ?: 0L
        val entries = reply.drop(1).chunked(2) { (member, score) -> RetainedCursor(score.toDouble().toLong(), member) }
        return RetainedBatch(
            executionIds = entries.mapNotNull { runCatching { UUID.fromString(it.member) }.getOrNull() },
            nextCursor = if (indexed <= maxEntries) null else entries.lastOrNull(),
        )
    }

    private fun workspaceKeys(workspaceId: UUID): List<String> =
        listOf(inflightKey(workspaceId), retainedKey(workspaceId), bytesKey(workspaceId))

    internal companion object {
        const val WORKSPACES_KEY = "dp:result:budget:workspaces"
        private const val MIN_KEY_TTL_MS = 60_000L
        private const val KEY_TTL_BUFFER_MS = 60_000L

        fun inflightKey(workspaceId: UUID): String = "dp:result:budget:{$workspaceId}:inflight"

        fun retainedKey(workspaceId: UUID): String = "dp:result:budget:{$workspaceId}:retained"

        fun bytesKey(workspaceId: UUID): String = "dp:result:budget:{$workspaceId}:bytes"

        private val RESERVE_SCRIPT =
            DefaultRedisScript(
                """
                local inflight = KEYS[1]
                local retained = KEYS[2]
                local bytesHash = KEYS[3]
                local execId = ARGV[1]
                local reservedBytes = tonumber(ARGV[2])
                local maxBytes = tonumber(ARGV[3])
                local maxConcurrent = tonumber(ARGV[4])
                local maxResults = tonumber(ARGV[5])
                local leaseMs = tonumber(ARGV[6])
                local nowMs = tonumber(ARGV[7])
                local keyTtlMs = tonumber(ARGV[8])

                local expInflight = redis.call('ZRANGEBYSCORE', inflight, '-inf', nowMs)
                for _, id in ipairs(expInflight) do
                    redis.call('ZREM', inflight, id)
                    redis.call('HDEL', bytesHash, id)
                end
                local expRetained = redis.call('ZRANGEBYSCORE', retained, '-inf', nowMs)
                for _, id in ipairs(expRetained) do
                    redis.call('ZREM', retained, id)
                    redis.call('HDEL', bytesHash, id)
                end

                local alreadyInflight = redis.call('ZSCORE', inflight, execId) ~= false
                local alreadyRetained = redis.call('ZSCORE', retained, execId) ~= false
                local existingBytes = tonumber(redis.call('HGET', bytesHash, execId) or '0')

                local inflightCount = redis.call('ZCARD', inflight) - (alreadyInflight and 1 or 0)
                local retainedCount = redis.call('ZCARD', retained) - (alreadyRetained and 1 or 0)
                if inflightCount + 1 > maxConcurrent then
                    return 0
                end
                if inflightCount + retainedCount + 1 > maxResults then
                    return -1
                end

                local totalBytes = 0
                local vals = redis.call('HVALS', bytesHash)
                for _, v in ipairs(vals) do
                    totalBytes = totalBytes + (tonumber(v) or 0)
                end
                totalBytes = totalBytes - existingBytes
                if totalBytes + reservedBytes > maxBytes then
                    return -2
                end

                redis.call('ZADD', inflight, leaseMs, execId)
                redis.call('HSET', bytesHash, execId, tostring(reservedBytes))
                for _, k in ipairs(KEYS) do
                    local pttl = redis.call('PTTL', k)
                    if pttl < keyTtlMs then
                        redis.call('PEXPIRE', k, keyTtlMs)
                    end
                end
                return 1
                """.trimIndent(),
                Long::class.java,
            )

        private val COMMIT_SCRIPT =
            DefaultRedisScript(
                """
                local inflight = KEYS[1]
                local retained = KEYS[2]
                local bytesHash = KEYS[3]
                local execId = ARGV[1]
                local actualBytes = ARGV[2]
                local expiresAtMs = tonumber(ARGV[3])
                local keyTtlMs = tonumber(ARGV[4])

                redis.call('ZREM', inflight, execId)
                redis.call('ZADD', retained, expiresAtMs, execId)
                redis.call('HSET', bytesHash, execId, actualBytes)
                for _, k in ipairs({retained, bytesHash}) do
                    local pttl = redis.call('PTTL', k)
                    if pttl < keyTtlMs then
                        redis.call('PEXPIRE', k, keyTtlMs)
                    end
                end
                return 1
                """.trimIndent(),
                Long::class.java,
            )

        private val UPDATE_EXPIRY_SCRIPT =
            DefaultRedisScript(
                """
                local retained = KEYS[1]
                local execId = ARGV[1]
                local newExpiresAtMs = tonumber(ARGV[2])
                local current = redis.call('ZSCORE', retained, execId)
                if current ~= false and newExpiresAtMs < tonumber(current) then
                    redis.call('ZADD', retained, newExpiresAtMs, execId)
                    return 1
                end
                return 0
                """.trimIndent(),
                Long::class.java,
            )

        private val RELEASE_SCRIPT =
            DefaultRedisScript(
                """
                local inflight = KEYS[1]
                local retained = KEYS[2]
                local bytesHash = KEYS[3]
                local execId = ARGV[1]
                redis.call('ZREM', inflight, execId)
                redis.call('ZREM', retained, execId)
                redis.call('HDEL', bytesHash, execId)
                local count = redis.call('ZCARD', inflight) + redis.call('ZCARD', retained)
                if count == 0 then
                    redis.call('DEL', inflight, retained, bytesHash)
                end
                return count
                """.trimIndent(),
                Long::class.java,
            )

        /**
         * Reads the index size, then up to `maxEntries` (member, score) pairs after the cursor, wrapping to the
         * start. Entries often share one expiry, so the position is (score, member), never the score alone. When
         * the cursor's entry is gone or moved, its place among the members of that score is found by bisection.
         */
        private val RETAINED_AFTER_SCRIPT =
            DefaultRedisScript(
                """
                local retained = KEYS[1]
                local maxEntries = tonumber(ARGV[1])
                local score = ARGV[2]
                local member = ARGV[3]
                local card = redis.call('ZCARD', retained)
                local out = {tostring(card)}
                if card == 0 then
                    return out
                end

                local start = 0
                if member ~= '' then
                    local current = redis.call('ZSCORE', retained, member)
                    if current and tonumber(current) == tonumber(score) then
                        start = redis.call('ZRANK', retained, member) + 1
                    else
                        local low = redis.call('ZCOUNT', retained, '-inf', '(' .. score)
                        local high = low + redis.call('ZCOUNT', retained, score, score)
                        while low < high do
                            local mid = math.floor((low + high) / 2)
                            if redis.call('ZRANGE', retained, mid, mid)[1] <= member then
                                low = mid + 1
                            else
                                high = mid
                            end
                        end
                        start = low
                    end
                end

                local take = math.min(maxEntries, card)
                for _, v in ipairs(redis.call('ZRANGE', retained, start, start + take - 1, 'WITHSCORES')) do
                    table.insert(out, v)
                end
                local missing = take - (#out - 1) / 2
                if missing > 0 then
                    for _, v in ipairs(redis.call('ZRANGE', retained, 0, missing - 1, 'WITHSCORES')) do
                        table.insert(out, v)
                    end
                end
                return out
                """.trimIndent(),
                List::class.java,
            )

        private val PRUNE_SCRIPT =
            DefaultRedisScript(
                """
                local inflight = KEYS[1]
                local retained = KEYS[2]
                local bytesHash = KEYS[3]
                local nowMs = tonumber(ARGV[1])
                local maxEntries = tonumber(ARGV[2])
                local removed = {}

                local expInflight = redis.call('ZRANGEBYSCORE', inflight, '-inf', nowMs, 'LIMIT', 0, maxEntries)
                for _, id in ipairs(expInflight) do
                    redis.call('ZREM', inflight, id)
                    redis.call('HDEL', bytesHash, id)
                    table.insert(removed, id)
                end
                local expRetained = redis.call('ZRANGEBYSCORE', retained, '-inf', nowMs, 'LIMIT', 0, maxEntries)
                for _, id in ipairs(expRetained) do
                    redis.call('ZREM', retained, id)
                    redis.call('HDEL', bytesHash, id)
                    table.insert(removed, id)
                end
                if redis.call('ZCARD', inflight) + redis.call('ZCARD', retained) == 0 then
                    redis.call('DEL', inflight, retained, bytesHash)
                end
                return removed
                """.trimIndent(),
                List::class.java,
            )
    }
}
