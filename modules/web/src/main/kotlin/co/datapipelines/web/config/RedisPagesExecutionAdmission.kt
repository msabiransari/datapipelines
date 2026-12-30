package co.datapipelines.web.config

import co.datapipelines.application.pages.PagesAdmissionAcquireResult
import co.datapipelines.application.pages.PagesAdmissionScope
import co.datapipelines.application.pages.PagesExecutionAdmission
import co.datapipelines.application.pages.PagesExecutionAdmissionHandle
import co.datapipelines.pages.PreviewRedisScripts
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Outcome of customer fixed-window rate-limit check (`clientReadsPerMinute` / `siteReadsPerMinute`). */
enum class PagesRateLimitOutcome {
    ADMITTED,
    RATE_LIMITED,
    UNAVAILABLE,
}

/**
 * Shared Redis implementation of [PagesExecutionAdmission] and customer rate limits (#1353 A2/A3).
 *
 * Uses the single platform [StringRedisTemplate] and the single-source packaged `pages_admission.lua`
 * script for atomic fixed-window counters (`60`/min per client, `600`/min per site) and renewable
 * token leases (`8` per site, `32` per installation, capped at remaining monotonic deadline <= 3000 ms).
 * Fails closed (`Refused` -> 503 `page.unavailable`) on any Redis failure.
 */
@Suppress("LongParameterList")
class RedisPagesExecutionAdmission(
    private val redis: StringRedisTemplate,
    private val installationId: UUID,
    private val clientReadsPerMinute: Int,
    private val siteReadsPerMinute: Int,
    private val siteConcurrency: Int,
    private val installationConcurrency: Int,
    private val maxDeadlineMs: Long = DEFAULT_MAX_DEADLINE_MS,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val nanoClock: () -> Long = System::nanoTime,
) : PagesExecutionAdmission {
    private val script =
        DefaultRedisScript<List<*>>().apply {
            setScriptText(PreviewRedisScripts.script(PreviewRedisScripts.PAGES_ADMISSION).source)
            resultType = List::class.java
        }

    /** Enforces fixed-window per-client and per-site customer rate limits atomically. */
    @Suppress("TooGenericExceptionCaught")
    fun checkRateLimit(
        clientHash: String,
        siteKey: String,
    ): PagesRateLimitOutcome {
        val minuteBucket = nowEpochMs() / MILLIS_PER_MINUTE
        val tag = installationId.toString()
        val clientKey = "dp:pages:rl:{$tag}:c:$clientHash:$minuteBucket"
        val siteCounterKey = "dp:pages:rl:{$tag}:s:$siteKey:$minuteBucket"
        return try {
            val reply =
                redis.execute(
                    script,
                    listOf(clientKey, siteCounterKey),
                    "RATE_CHECK",
                    clientReadsPerMinute.toString(),
                    siteReadsPerMinute.toString(),
                    RATE_WINDOW_TTL_MS.toString(),
                )
            when (reply?.firstOrNull()?.toString()) {
                "OK" -> PagesRateLimitOutcome.ADMITTED
                "FULL" -> PagesRateLimitOutcome.RATE_LIMITED
                else -> PagesRateLimitOutcome.UNAVAILABLE
            }
        } catch (_: Exception) {
            PagesRateLimitOutcome.UNAVAILABLE
        }
    }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    override fun acquire(scope: PagesAdmissionScope): PagesAdmissionAcquireResult {
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(scope.deadlineNanos - nanoClock())
        if (remainingMs <= 0L) return PagesAdmissionAcquireResult.Refused
        val cappedLeaseMs = remainingMs.coerceAtMost(maxDeadlineMs)
        val nowMs = nowEpochMs()
        val expMs = nowMs + cappedLeaseMs
        val keyTtlMs = cappedLeaseMs + KEY_TTL_PAD_MS
        val token = UUID.randomUUID().toString()
        val tag = installationId.toString()
        val siteLeaseKey = "dp:pages:lease:{$tag}:s:${scope.site}"
        val instLeaseKey = "dp:pages:lease:{$tag}:inst"
        return try {
            val reply =
                redis.execute(
                    script,
                    listOf(siteLeaseKey, instLeaseKey),
                    "LEASE_ACQUIRE",
                    token,
                    nowMs.toString(),
                    expMs.toString(),
                    siteConcurrency.toString(),
                    installationConcurrency.toString(),
                    keyTtlMs.toString(),
                )
            when (reply?.firstOrNull()?.toString()) {
                "OK" -> {
                    PagesAdmissionAcquireResult.Admitted(
                        RedisLeaseHandle(
                            admissionId = token,
                            deadlineNanos = scope.deadlineNanos,
                            siteLeaseKey = siteLeaseKey,
                            instLeaseKey = instLeaseKey,
                        ),
                    )
                }

                "FULL" -> {
                    PagesAdmissionAcquireResult.ConfirmedFull
                }

                else -> {
                    PagesAdmissionAcquireResult.Refused
                }
            }
        } catch (_: Exception) {
            PagesAdmissionAcquireResult.Refused
        }
    }

    private inner class RedisLeaseHandle(
        override val admissionId: String,
        override val deadlineNanos: Long,
        private val siteLeaseKey: String,
        private val instLeaseKey: String,
    ) : PagesExecutionAdmissionHandle {
        private val closed = AtomicBoolean(false)

        @Suppress("TooGenericExceptionCaught")
        override fun isCurrent(): Boolean {
            if (closed.get() || deadlineNanos <= nanoClock()) return false
            return try {
                val reply =
                    redis.execute(
                        script,
                        listOf(siteLeaseKey, instLeaseKey),
                        "LEASE_CHECK",
                        admissionId,
                        nowEpochMs().toString(),
                    )
                reply?.firstOrNull()?.toString() == "OK"
            } catch (_: Exception) {
                false
            }
        }

        @Suppress("TooGenericExceptionCaught")
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching {
                redis.execute(
                    script,
                    listOf(siteLeaseKey, instLeaseKey),
                    "LEASE_RELEASE",
                    admissionId,
                )
            }
        }
    }

    private companion object {
        const val DEFAULT_MAX_DEADLINE_MS = 3_000L
        const val MILLIS_PER_MINUTE = 60_000L
        const val RATE_WINDOW_TTL_MS = 65_000L
        const val KEY_TTL_PAD_MS = 5_000L
    }
}
