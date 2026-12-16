package co.datapipelines.executor

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * The current-fill pointer of each digest (#1288): `dp:cache:{<digest>}:current`, in the same cluster slot as its fills.
 *
 * [publish] is one script over that slot. It refuses to move the pointer unless the pointer still reads what the caller
 * saw, the fill's header and every one of its rows are there, the header was written under the expected generations, and
 * at least a second of life is left. The pointer expires with the content or before it, and a fill it no longer names
 * keeps its own expiry: an execution already bound to that fill goes on reading it.
 */
class RedisReusableResultIndex(
    private val redis: StringRedisTemplate,
    private val clock: Clock = Clock.systemUTC(),
) : ReusableResultIndex {
    @Suppress("ReturnCount") // each early return is one reason a pointer is not a hit
    override fun current(
        digest: ResultDigest,
        generations: Map<String, Long>,
    ): SlotSnapshot {
        val raw = redis.opsForValue().get(ResultReference.currentPointer(digest)) ?: return SlotSnapshot(null, null)
        val none = SlotSnapshot(raw, fill = null)
        val pointer = pointerOf(raw) ?: return none
        if (pointer.generations != generations) return none
        if (pointer.expiresAt.wholeSecondsFrom(clock.instant()) < 1) return none
        val reference = ResultReference.Reusable(digest, pointer.fillId)
        if (!isComplete(reference, pointer.totalRows)) return none
        return SlotSnapshot(raw, ReusableFill(reference, pointer.expiresAt))
    }

    private fun isComplete(
        reference: ResultReference.Reusable,
        totalRows: Long,
    ): Boolean =
        redis.hasKey("${reference.locator}:meta") == true &&
            (redis.opsForList().size("${reference.locator}:rows") ?: 0L) == totalRows

    override fun stage(
        fill: ResultReference.Reusable,
        generations: Map<String, Long>,
        totalRows: Long,
    ): Boolean =
        redis.execute(
            STAGE_SCRIPT,
            listOf("${fill.locator}:meta", "${fill.locator}:rows"),
            fill.fillId.toString(),
            totalRows.toString(),
            ExecutorJson.write(generations),
        ) == 1L

    override fun publish(
        fill: ResultReference.Reusable,
        expected: SlotSnapshot,
        generations: Map<String, Long>,
        totalRows: Long,
    ): PublishOutcome {
        val outcome =
            redis.execute(
                PUBLISH_SCRIPT,
                listOf(ResultReference.currentPointer(fill.digest), "${fill.locator}:meta", "${fill.locator}:rows"),
                expected.pointer.orEmpty(),
                fill.fillId.toString(),
                totalRows.toString(),
                ExecutorJson.write(generations),
                clock.instant().toEpochMilli().toString(),
            )
        return when (outcome) {
            1L -> PublishOutcome.PUBLISHED
            0L -> PublishOutcome.POINTER_MOVED
            else -> PublishOutcome.NOT_PUBLISHABLE
        }
    }

    private data class Pointer(
        val fillId: UUID,
        val totalRows: Long,
        val expiresAt: Instant,
        val generations: Map<String, Long>,
    )

    /** A pointer this build cannot read is no pointer: the run computes its own result. */
    private fun pointerOf(raw: String): Pointer? =
        try {
            val node: JsonNode = ExecutorJson.mapper.readTree(raw)
            Pointer(
                fillId = UUID.fromString(node.path("fill_id").asText()),
                totalRows = node.path("total_rows").asLong(),
                expiresAt = Instant.ofEpochMilli(node.path("expires_at_ms").asLong()),
                generations = node.path("generations").properties().associate { (name, value) -> name to value.asLong() },
            )
        } catch (_: JacksonException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    private companion object {
        /** Read-only completeness, generation and TTL validation over the fill's own keys; never touches `:current`. */
        val STAGE_SCRIPT =
            DefaultRedisScript(
                """
                local raw = redis.call('GET', KEYS[1])
                if not raw then return -1 end
                local parsed, header = pcall(cjson.decode, raw)
                if not parsed or type(header) ~= 'table' then return -1 end
                local total = tonumber(ARGV[2])
                if header.fillId ~= ARGV[1] or header.totalRows ~= total then return -1 end
                if redis.call('LLEN', KEYS[2]) ~= total then return -1 end
                local wanted = cjson.decode(ARGV[3])
                local stored = header.generations
                if type(stored) ~= 'table' then return -1 end
                for name, value in pairs(wanted) do if stored[name] ~= value then return -1 end end
                for name, _ in pairs(stored) do if wanted[name] == nil then return -1 end end
                local ttl = redis.call('PTTL', KEYS[1])
                if total > 0 then
                    local rowsTtl = redis.call('PTTL', KEYS[2])
                    if rowsTtl < ttl then ttl = rowsTtl end
                end
                if ttl < 1000 then return -1 end
                return 1
                """.trimIndent(),
                Long::class.java,
            )

        /** 1 published, 0 the pointer moved, -1 the content is incomplete, of other generations, or about to expire. */
        val PUBLISH_SCRIPT =
            DefaultRedisScript(
                """
                local current = redis.call('GET', KEYS[1])
                local raw = redis.call('GET', KEYS[2])
                if not raw then return -1 end
                local parsed, header = pcall(cjson.decode, raw)
                if not parsed or type(header) ~= 'table' then return -1 end
                local total = tonumber(ARGV[3])
                if header.fillId ~= ARGV[2] or header.totalRows ~= total then return -1 end
                if redis.call('LLEN', KEYS[3]) ~= total then return -1 end
                local wanted = cjson.decode(ARGV[4])
                local stored = header.generations
                if type(stored) ~= 'table' then return -1 end
                for name, value in pairs(wanted) do if stored[name] ~= value then return -1 end end
                for name, _ in pairs(stored) do if wanted[name] == nil then return -1 end end
                local ttl = redis.call('PTTL', KEYS[2])
                if total > 0 then
                    local rowsTtl = redis.call('PTTL', KEYS[3])
                    if rowsTtl < ttl then ttl = rowsTtl end
                end
                if ttl < 1000 then return -1 end
                if current and current ~= ARGV[1] then return 0 end
                local pointer = '{"fill_id":"' .. ARGV[2] .. '","total_rows":' .. ARGV[3]
                    .. ',"expires_at_ms":' .. string.format('%.0f', tonumber(ARGV[5]) + ttl)
                    .. ',"generations":' .. ARGV[4] .. '}'
                redis.call('SET', KEYS[1], pointer, 'PX', ttl)
                return 1
                """.trimIndent(),
                Long::class.java,
            )
    }
}
