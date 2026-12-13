package co.datapipelines.web.ratelimit

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.auth.AuthAdmissionLimiter
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.dao.QueryTimeoutException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import java.time.Instant

/**
 * Unit tests for [RedisAuthAdmissionLimiter] (#1237, dp-auth-spec §4): atomic Lua admission,
 * Retry-After calculation, fail-closed 503 on Redis outage, single WARN per episode, and recovery INFO.
 */
class RedisAuthAdmissionLimiterTest {
    @Test
    fun `allows up to limit and returns Exhausted with bounded Retry-After above limit`() {
        val redis = mockk<StringRedisTemplate>()
        every { redis.execute(any<RedisScript<List<*>>>(), any(), any()) } returnsMany
            listOf(listOf(1L, 60L), listOf(5L, 42L), listOf(6L, 41L))

        val limiter = RedisAuthAdmissionLimiter(redis, clock = { Instant.ofEpochSecond(1_700_000_000L) })

        limiter.tryAcquire("mfa", "member-1", limitPerMinute = 5) shouldBe AuthAdmissionLimiter.Decision.Allowed
        limiter.tryAcquire("mfa", "member-1", limitPerMinute = 5) shouldBe AuthAdmissionLimiter.Decision.Allowed
        limiter.tryAcquire("mfa", "member-1", limitPerMinute = 5) shouldBe
            AuthAdmissionLimiter.Decision.Exhausted(retryAfterSeconds = 41L)
    }

    @Test
    fun `fails closed on Redis outage, logs WARN once per episode, and logs INFO on recovery`() {
        val redis = mockk<StringRedisTemplate>()
        every { redis.execute(any<RedisScript<List<*>>>(), any(), any()) } throws QueryTimeoutException("timeout")

        val logger = LoggerFactory.getLogger(RedisAuthAdmissionLimiter::class.java) as Logger
        // raw-list-appender: synchronous — tryAcquire logs on the calling test thread over a mocked Redis template
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            val limiter = RedisAuthAdmissionLimiter(redis, clock = { Instant.ofEpochSecond(1_700_000_000L) })

            limiter
                .tryAcquire("mfa", "member-1", limitPerMinute = 5)
                .shouldBeInstanceOf<AuthAdmissionLimiter.Decision.Unavailable>()
            limiter
                .tryAcquire("mfa", "member-1", limitPerMinute = 5)
                .shouldBeInstanceOf<AuthAdmissionLimiter.Decision.Unavailable>()

            appender.list.count { it.level == Level.WARN } shouldBe 1

            every { redis.execute(any<RedisScript<List<*>>>(), any(), any()) } returns listOf(1L, 60L)
            limiter.tryAcquire("mfa", "member-1", limitPerMinute = 5) shouldBe AuthAdmissionLimiter.Decision.Allowed

            appender.list.count { it.level == Level.INFO && it.formattedMessage.contains("recovered") } shouldBe 1
        } finally {
            logger.detachAppender(appender)
        }
    }
}
