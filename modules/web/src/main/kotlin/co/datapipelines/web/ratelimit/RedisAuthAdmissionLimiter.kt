package co.datapipelines.web.ratelimit

import co.datapipelines.auth.AuthAdmissionLimiter
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared Redis-backed admission limiter for MFA and OAuth protocol surfaces (#1237, dp-auth-spec §4).
 *
 * Uses a single atomic Lua script (`INCR` + `EXPIRE` + self-healing `TTL < 0` check) so a crash
 * between increment and expiry can never leave a permanent lockout key, and counters hold across
 * all replicas. Fails closed with [AuthAdmissionLimiter.Decision.Unavailable] on any Redis error,
 * logging one WARN per outage episode and one INFO on recovery.
 */
class RedisAuthAdmissionLimiter(
    private val redis: StringRedisTemplate,
    private val clock: () -> Instant = Instant::now,
) : AuthAdmissionLimiter {
    private val log = LoggerFactory.getLogger(RedisAuthAdmissionLimiter::class.java)
    private val unavailable = AtomicBoolean(false)

    override fun tryAcquire(
        bucket: String,
        key: String,
        limitPerMinute: Int,
    ): AuthAdmissionLimiter.Decision {
        require(limitPerMinute >= 1) { "limitPerMinute must be >= 1 (got $limitPerMinute)" }
        val slot = clock().epochSecond / WINDOW_SECONDS
        val redisKey = "$KEY_PREFIX$bucket:$key:$slot"
        val reply: List<*>? =
            try {
                redis.execute(SCRIPT, listOf(redisKey), WINDOW_SECONDS.toString())
            } catch (e: DataAccessException) {
                return failClosed(e.javaClass.simpleName, e)
            }
        val count = (reply?.getOrNull(0) as? Number)?.toLong()
        val ttl = (reply?.getOrNull(1) as? Number)?.toLong()
        if (count == null || ttl == null) {
            return failClosed(NO_REPLY, null)
        }
        recovered()
        return if (count <= limitPerMinute.toLong()) {
            AuthAdmissionLimiter.Decision.Allowed
        } else {
            AuthAdmissionLimiter.Decision.Exhausted(
                retryAfterSeconds = ttl.coerceIn(1L, WINDOW_SECONDS.toLong()),
            )
        }
    }

    private fun failClosed(
        reason: String,
        cause: Throwable?,
    ): AuthAdmissionLimiter.Decision.Unavailable {
        if (unavailable.compareAndSet(false, true)) {
            log.warn(
                "Auth admission limiter unavailable (Redis: {}); failing CLOSED with 503 auth.authorization_unavailable until recovery.",
                reason,
                cause,
            )
        }
        return AuthAdmissionLimiter.Decision.Unavailable(reason)
    }

    private fun recovered() {
        if (unavailable.compareAndSet(true, false)) {
            log.info("Auth admission limiter recovered; Redis is answering again.")
        }
    }

    companion object {
        const val KEY_PREFIX = "dp:auth:rl:"
        private const val WINDOW_SECONDS = 60
        private const val NO_REPLY = "no reply"

        private val SCRIPT: DefaultRedisScript<List<*>> =
            DefaultRedisScript<List<*>>().apply {
                setScriptText(
                    """
                    local key = KEYS[1]
                    local window = tonumber(ARGV[1])
                    local count = redis.call('INCR', key)
                    local ttl = redis.call('TTL', key)
                    if count == 1 or ttl < 0 then
                      redis.call('EXPIRE', key, window)
                      ttl = window
                    end
                    return {count, ttl}
                    """.trimIndent(),
                )
                resultType = List::class.java
            }
    }
}
