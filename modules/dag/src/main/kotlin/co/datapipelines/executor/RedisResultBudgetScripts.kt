package co.datapipelines.executor

import org.springframework.data.redis.core.script.DefaultRedisScript

/**
 * The Lua scripts behind [RedisResultBudgetTracker] (#1287).
 *
 * Every per-workspace script runs on the six keys of one `{<workspaceId>}` hash slot, in this order: `inflight`
 * (reservations by lease expiry), `retained` (stored results by expiry), `bytes` (charge per execution), `discard`
 * (undelivered results whose delete failed), `abandoned` (executions whose caller body can still write) and `epoch`.
 *
 * ## The workspace epoch
 *
 * Each script that adds to a workspace, and each that empties it, moves the workspace's epoch strictly forward and
 * returns it. The workspace directory is a hash of workspace to the epoch of its latest registration, written only by
 * [DIR_REGISTER_SCRIPT] (never backwards) and [DIR_UNREGISTER_SCRIPT] (only for an emptying at or after that epoch).
 * A removal that loses a race with fresh work therefore removes nothing, whichever directory write lands first. The
 * epoch is `max(nowMs * 1000, previous + 1)`: strictly increasing under a fixed clock, and still above every earlier
 * value after an idle workspace's epoch key expired. Epochs and scores are written with `%.0f`: Redis turns a Lua
 * number into text with 14 significant digits, too few for an epoch.
 */
internal object RedisResultBudgetScripts {
    private const val HELPERS = """
local function fmt(n)
    return string.format('%.0f', n)
end

local function bumpEpoch(epochKey, nowMs, ttlMs)
    local nextEpoch = math.max(nowMs * 1000, (tonumber(redis.call('GET', epochKey)) or 0) + 1)
    local ttl = math.max(ttlMs, redis.call('PTTL', epochKey))
    redis.call('SET', epochKey, fmt(nextEpoch), 'PX', ttl)
    return nextEpoch
end

local function extend(keys, ttlMs)
    for _, k in ipairs(keys) do
        local pttl = redis.call('PTTL', k)
        if pttl ~= -2 and pttl < ttlMs then
            redis.call('PEXPIRE', k, ttlMs)
        end
    end
end

local function forget(execId)
    redis.call('ZREM', KEYS[1], execId)
    redis.call('ZREM', KEYS[2], execId)
    redis.call('HDEL', KEYS[3], execId)
    redis.call('SREM', KEYS[4], execId)
    redis.call('SREM', KEYS[5], execId)
end

local function emptyEpoch(nowMs, minTtlMs)
    if redis.call('ZCARD', KEYS[1]) + redis.call('ZCARD', KEYS[2]) > 0 then
        return 0
    end
    redis.call('DEL', KEYS[1], KEYS[2], KEYS[3], KEYS[4], KEYS[5])
    return bumpEpoch(KEYS[6], nowMs, minTtlMs)
end

local function pruneIndex(index, nowMs, limit, removed)
    local args = {'ZRANGEBYSCORE', index, '-inf', nowMs}
    if limit then
        table.insert(args, 'LIMIT')
        table.insert(args, 0)
        table.insert(args, limit)
    end
    for _, id in ipairs(redis.call(unpack(args))) do
        forget(id)
        if removed then
            table.insert(removed, id)
        end
    end
end
"""

    /** Admits within all three limits; returns the new epoch (> 0), or 0, -1, -2 for the exhausted limit. */
    val RESERVE_SCRIPT =
        DefaultRedisScript(
            HELPERS +
                """
                local execId = ARGV[1]
                local reservedBytes = tonumber(ARGV[2])
                local maxBytes = tonumber(ARGV[3])
                local maxConcurrent = tonumber(ARGV[4])
                local maxResults = tonumber(ARGV[5])
                local leaseMs = tonumber(ARGV[6])
                local nowMs = tonumber(ARGV[7])
                local keyTtlMs = tonumber(ARGV[8])

                pruneIndex(KEYS[1], nowMs, nil, nil)
                pruneIndex(KEYS[2], nowMs, nil, nil)

                local alreadyInflight = redis.call('ZSCORE', KEYS[1], execId) ~= false
                local alreadyRetained = redis.call('ZSCORE', KEYS[2], execId) ~= false
                local existingBytes = tonumber(redis.call('HGET', KEYS[3], execId) or '0')
                local inflightCount = redis.call('ZCARD', KEYS[1]) - (alreadyInflight and 1 or 0)
                local retainedCount = redis.call('ZCARD', KEYS[2]) - (alreadyRetained and 1 or 0)
                if inflightCount + 1 > maxConcurrent then
                    return 0
                end
                if inflightCount + retainedCount + 1 > maxResults then
                    return -1
                end
                local totalBytes = 0
                for _, v in ipairs(redis.call('HVALS', KEYS[3])) do
                    totalBytes = totalBytes + (tonumber(v) or 0)
                end
                if totalBytes - existingBytes + reservedBytes > maxBytes then
                    return -2
                end

                redis.call('ZADD', KEYS[1], fmt(leaseMs), execId)
                redis.call('HSET', KEYS[3], execId, fmt(reservedBytes))
                extend({KEYS[1], KEYS[2], KEYS[3], KEYS[4], KEYS[5]}, keyTtlMs)
                return bumpEpoch(KEYS[6], nowMs, keyTtlMs)
                """.trimIndent(),
            Long::class.java,
        )

    /**
     * Charges the stored result and indexes it by expiry. An abandoned execution keeps its reservation instead: its
     * caller body is still running, so it stays in flight and its charge never shrinks until it is released.
     */
    val COMMIT_SCRIPT =
        DefaultRedisScript(
            HELPERS +
                """
                local execId = ARGV[1]
                local actualBytes = tonumber(ARGV[2])
                local expiresAtMs = tonumber(ARGV[3])
                local keyTtlMs = tonumber(ARGV[4])
                local nowMs = tonumber(ARGV[5])

                if redis.call('SISMEMBER', KEYS[5], execId) == 1 then
                    local score = math.max(tonumber(redis.call('ZSCORE', KEYS[1], execId) or '0'), expiresAtMs)
                    local held = math.max(tonumber(redis.call('HGET', KEYS[3], execId) or '0'), actualBytes)
                    redis.call('ZREM', KEYS[2], execId)
                    redis.call('ZADD', KEYS[1], fmt(score), execId)
                    redis.call('HSET', KEYS[3], execId, fmt(held))
                else
                    redis.call('ZREM', KEYS[1], execId)
                    redis.call('ZADD', KEYS[2], fmt(expiresAtMs), execId)
                    redis.call('HSET', KEYS[3], execId, fmt(actualBytes))
                end
                extend({KEYS[1], KEYS[2], KEYS[3], KEYS[4], KEYS[5]}, keyTtlMs)
                return bumpEpoch(KEYS[6], nowMs, keyTtlMs)
                """.trimIndent(),
            Long::class.java,
        )

    /**
     * Holds a tracked execution in flight until at least its lease, marked abandoned, with its charge kept; one that
     * was committed a moment earlier moves back in flight. Returns the new epoch, or 0 when nothing is tracked.
     */
    val HOLD_ABANDONED_SCRIPT =
        DefaultRedisScript(
            HELPERS +
                """
                local execId = ARGV[1]
                local leaseMs = tonumber(ARGV[2])
                local nowMs = tonumber(ARGV[3])
                local keyTtlMs = tonumber(ARGV[4])
                local inflight = redis.call('ZSCORE', KEYS[1], execId)
                local retained = redis.call('ZSCORE', KEYS[2], execId)
                if not inflight and not retained then
                    return 0
                end
                local score = math.max(tonumber(inflight or '0'), tonumber(retained or '0'), leaseMs)
                redis.call('ZREM', KEYS[2], execId)
                redis.call('ZADD', KEYS[1], fmt(score), execId)
                redis.call('SADD', KEYS[5], execId)
                extend({KEYS[1], KEYS[2], KEYS[3], KEYS[4], KEYS[5]}, keyTtlMs)
                return bumpEpoch(KEYS[6], nowMs, keyTtlMs)
                """.trimIndent(),
            Long::class.java,
        )

    /**
     * Marks an undelivered result whose delete failed. Its writer has stopped, so a reservation still in flight moves
     * to the expiry index under its own score, keeping its charge. Returns the new epoch, or 0 when nothing is tracked.
     */
    val MARK_DISCARD_SCRIPT =
        DefaultRedisScript(
            HELPERS +
                """
                local execId = ARGV[1]
                local nowMs = tonumber(ARGV[2])
                local minTtlMs = tonumber(ARGV[3])
                redis.call('SREM', KEYS[5], execId)
                local inflight = redis.call('ZSCORE', KEYS[1], execId)
                local retained = redis.call('ZSCORE', KEYS[2], execId)
                if inflight and not retained then
                    redis.call('ZREM', KEYS[1], execId)
                    redis.call('ZADD', KEYS[2], inflight, execId)
                    retained = inflight
                end
                if not retained then
                    return 0
                end
                redis.call('SADD', KEYS[4], execId)
                local ttl = math.max(minTtlMs, redis.call('PTTL', KEYS[2]), redis.call('PTTL', KEYS[3]))
                extend({KEYS[2], KEYS[3], KEYS[4]}, ttl)
                return bumpEpoch(KEYS[6], nowMs, ttl)
                """.trimIndent(),
            Long::class.java,
        )

    /** Forgets one execution everywhere; returns the emptying epoch when the workspace is now empty, else 0. */
    val RELEASE_SCRIPT =
        DefaultRedisScript(
            HELPERS +
                """
                forget(ARGV[1])
                return emptyEpoch(tonumber(ARGV[2]), tonumber(ARGV[3]))
                """.trimIndent(),
            Long::class.java,
        )

    /** Removes up to `maxEntries` expired entries of each index; returns the emptying epoch (or `0`), then their IDs. */
    val PRUNE_SCRIPT =
        DefaultRedisScript(
            HELPERS +
                """
                local nowMs = tonumber(ARGV[1])
                local maxEntries = tonumber(ARGV[2])
                local removed = {}
                pruneIndex(KEYS[1], nowMs, maxEntries, removed)
                pruneIndex(KEYS[2], nowMs, maxEntries, removed)
                table.insert(removed, 1, fmt(emptyEpoch(nowMs, tonumber(ARGV[3]))))
                return removed
                """.trimIndent(),
            List::class.java,
        )

    /** Tightens a retained entry's expiry; never extends it. */
    val UPDATE_EXPIRY_SCRIPT =
        DefaultRedisScript(
            """
            local retained = KEYS[1]
            local execId = ARGV[1]
            local newExpiresAtMs = tonumber(ARGV[2])
            local current = redis.call('ZSCORE', retained, execId)
            if current ~= false and newExpiresAtMs < tonumber(current) then
                redis.call('ZADD', retained, ARGV[2], execId)
                return 1
            end
            return 0
            """.trimIndent(),
            Long::class.java,
        )

    /**
     * Up to `maxEntries` (member, score) pairs strictly after the cursor, never wrapping to the start, after a flag
     * `'1'` when entries remain beyond them (else `'0'`). Entries often share one expiry, so the position is (score,
     * member), never the score alone; when the cursor's entry is gone or moved, its place among the members of that
     * score is found by bisection.
     */
    val RETAINED_AFTER_SCRIPT =
        DefaultRedisScript(
            """
            local retained = KEYS[1]
            local maxEntries = tonumber(ARGV[1])
            local score = ARGV[2]
            local member = ARGV[3]
            local card = redis.call('ZCARD', retained)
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
            if card == 0 or start >= card then
                return {'0'}
            end
            local stopIndex = math.min(start + maxEntries - 1, card - 1)
            local out = {(stopIndex + 1 < card) and '1' or '0'}
            for _, v in ipairs(redis.call('ZRANGE', retained, start, stopIndex, 'WITHSCORES')) do
                table.insert(out, v)
            end
            return out
            """.trimIndent(),
            List::class.java,
        )

    /** Records a registration in the directory, never moving a workspace's epoch backwards. */
    val DIR_REGISTER_SCRIPT =
        DefaultRedisScript(
            """
            local cur = tonumber(redis.call('HGET', KEYS[1], ARGV[1]) or '0')
            if tonumber(ARGV[2]) > cur then
                redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            end
            return 1
            """.trimIndent(),
            Long::class.java,
        )

    /** Removes a workspace from the directory only when no registration is newer than the emptying epoch. */
    val DIR_UNREGISTER_SCRIPT =
        DefaultRedisScript(
            """
            local cur = tonumber(redis.call('HGET', KEYS[1], ARGV[1]) or '0')
            if cur > 0 and cur <= tonumber(ARGV[2]) then
                redis.call('HDEL', KEYS[1], ARGV[1])
                return 1
            end
            return 0
            """.trimIndent(),
            Long::class.java,
        )

    /** One field, and the hash kept at least as long as its longest-lived fill: never shortened, never left unbounded. */
    val RECORD_FILL_SCRIPT =
        DefaultRedisScript(
            """
            redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            if redis.call('PTTL', KEYS[1]) < tonumber(ARGV[3]) then redis.call('PEXPIRE', KEYS[1], ARGV[3]) end
            return 1
            """.trimIndent(),
            Long::class.java,
        )
}
