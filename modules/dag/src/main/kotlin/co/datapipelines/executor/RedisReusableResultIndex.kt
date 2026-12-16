package co.datapipelines.executor

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.time.Clock

/** What a conditional publication did. */
enum class PublishOutcome {
    /** The manifest is marked published and the pointer names the fill; also when this attempt had published already. */
    PUBLISHED,

    /** Another attempt holds the slot, or this one's lease ran out. */
    LEASE_LOST,

    /** The content is not complete, not of the expected generations, or about to expire: nothing was published. */
    NOT_PUBLISHABLE,
}

/** The Redis half of one shared result's slot: the lease of its producer and the pointer to its published fill. */
interface ReusableResultIndex {
    /** Mirrors [attempt]'s lease for as long as the primary granted it. False while a later attempt holds the slot. */
    fun lease(attempt: FillAttempt): Boolean

    /** Marks [attempt]'s manifest published and points the slot at its fill, in one step, only while it holds the lease. */
    fun publish(
        attempt: FillAttempt,
        generations: Map<String, Long>,
        totalRows: Long,
    ): PublishOutcome

    /** Removes the pointer only if it names [attempt]'s fill, and the lease only if it is [attempt]'s. */
    fun withdraw(attempt: FillAttempt)
}

/**
 * The keys beside a slot's fills (#1288, #1289): `dp:cache:{<digest>}:current` and `dp:cache:{<digest>}:lease`, in the
 * same cluster slot as the fills, so every check and its effect are one script.
 *
 * None of it is proof of anything. The metadata primary decides who computes and what may be served; these scripts
 * only stop a producer the primary has already replaced from changing what a later one wrote.
 */
class RedisReusableResultIndex(
    private val redis: StringRedisTemplate,
    private val clock: Clock = Clock.systemUTC(),
) : ReusableResultIndex {
    override fun lease(attempt: FillAttempt): Boolean =
        attempt.leased &&
            redis.execute(
                LEASE_SCRIPT,
                listOf(ResultReference.leaseKey(attempt.digest)),
                attempt.leaseToken,
                attempt.fence.toString(),
                attempt.leaseLeftMs.toString(),
            ) == 1L

    override fun publish(
        attempt: FillAttempt,
        generations: Map<String, Long>,
        totalRows: Long,
    ): PublishOutcome {
        val fill = attempt.reference
        val outcome =
            redis.execute(
                PUBLISH_SCRIPT,
                listOf(
                    ResultReference.currentPointer(attempt.digest),
                    "${fill.locator}:meta",
                    "${fill.locator}:rows",
                    ResultReference.leaseKey(attempt.digest),
                ),
                attempt.leaseToken,
                attempt.fillId.toString(),
                totalRows.toString(),
                ExecutorJson.write(generations),
                clock.instant().toEpochMilli().toString(),
                attempt.attemptId.toString(),
                attempt.namespaceId.toString(),
            )
        return when (outcome) {
            1L -> PublishOutcome.PUBLISHED
            0L -> PublishOutcome.LEASE_LOST
            else -> PublishOutcome.NOT_PUBLISHABLE
        }
    }

    override fun withdraw(attempt: FillAttempt) {
        redis.execute(
            WITHDRAW_SCRIPT,
            listOf(ResultReference.currentPointer(attempt.digest), ResultReference.leaseKey(attempt.digest)),
            attempt.fillId.toString(),
            attempt.leaseToken,
        )
    }

    private companion object {
        /** 1 set or renewed, 0 a later fence is there. */
        val LEASE_SCRIPT =
            DefaultRedisScript(
                """
                local held = redis.call('GET', KEYS[1])
                if held and held ~= ARGV[1] then
                    local fence = tonumber(string.match(held, '^(%d+)|'))
                    if fence and fence >= tonumber(ARGV[2]) then return 0 end
                end
                redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[3])
                return 1
                """.trimIndent(),
                Long::class.java,
            )

        /**
         * 1 published, 0 the lease is not this attempt's, -1 the content is incomplete, another attempt's, of other
         * generations, or about to expire. The header's one `"published":false` is rewritten in place: an escaped quote
         * keeps any stored text from holding that byte sequence, and nothing else in the manifest changes.
         */
        val PUBLISH_SCRIPT =
            DefaultRedisScript(
                """
                local raw = redis.call('GET', KEYS[2])
                if not raw then return -1 end
                local parsed, header = pcall(cjson.decode, raw)
                if not parsed or type(header) ~= 'table' then return -1 end
                local total = tonumber(ARGV[3])
                if header.fillId ~= ARGV[2] or header.totalRows ~= total then return -1 end
                if header.attemptId ~= ARGV[6] or header.namespaceId ~= ARGV[7] then return -1 end
                if redis.call('LLEN', KEYS[3]) ~= total then return -1 end
                local wanted = cjson.decode(ARGV[4])
                local stored = header.generations
                if type(stored) ~= 'table' then return -1 end
                for name, value in pairs(wanted) do if stored[name] ~= value then return -1 end end
                for name, _ in pairs(stored) do if wanted[name] == nil then return -1 end end
                if header.published == true then return 1 end
                if redis.call('GET', KEYS[4]) ~= ARGV[1] then return 0 end
                local ttl = redis.call('PTTL', KEYS[2])
                if total > 0 then
                    local rowsTtl = redis.call('PTTL', KEYS[3])
                    if rowsTtl < ttl then ttl = rowsTtl end
                end
                if ttl < 1000 then return -1 end
                local from, to = string.find(raw, '"published":false', 1, true)
                if not from then return -1 end
                local marked = string.sub(raw, 1, from - 1) .. '"published":true' .. string.sub(raw, to + 1)
                local pointer = '{"fill_id":"' .. ARGV[2] .. '","total_rows":' .. ARGV[3]
                    .. ',"expires_at_ms":' .. string.format('%.0f', tonumber(ARGV[5]) + ttl)
                    .. ',"generations":' .. ARGV[4] .. '}'
                redis.call('SET', KEYS[2], marked, 'PX', redis.call('PTTL', KEYS[2]))
                redis.call('SET', KEYS[1], pointer, 'PX', ttl)
                return 1
                """.trimIndent(),
                Long::class.java,
            )

        val WITHDRAW_SCRIPT =
            DefaultRedisScript(
                """
                local pointer = redis.call('GET', KEYS[1])
                if pointer then
                    local parsed, current = pcall(cjson.decode, pointer)
                    if parsed and type(current) == 'table' and current.fill_id == ARGV[1] then redis.call('DEL', KEYS[1]) end
                end
                if redis.call('GET', KEYS[2]) == ARGV[2] then redis.call('DEL', KEYS[2]) end
                return 1
                """.trimIndent(),
                Long::class.java,
            )
    }
}
