package co.datapipelines.pages.store

import java.time.Duration

/**
 * Strict ASCII decimal duration parsing (`1..2147483647` seconds, no fallback) for operator processes:
 * `DP_PAGES_STORE_JOB_TIMEOUT_SECONDS` (only `backup` & `recovery-evidence`) and
 * `DP_PAGES_STORE_UPLOAD_CYCLE_SECONDS` (only `pages-wal-custodian`).
 */
internal object TimeoutEnv {
    const val JOB_TIMEOUT_ENV = "DP_PAGES_STORE_JOB_TIMEOUT_SECONDS"
    const val UPLOAD_CYCLE_ENV = "DP_PAGES_STORE_UPLOAD_CYCLE_SECONDS"
    private val ASCII_DIGITS = Regex("[0-9]+")

    fun parseJobTimeout(environment: Map<String, String>): Duration = parseSeconds(environment[JOB_TIMEOUT_ENV])

    fun parseUploadCycle(environment: Map<String, String>): Duration = parseSeconds(environment[UPLOAD_CYCLE_ENV])

    fun parseSeconds(raw: String?): Duration {
        if (raw.isNullOrEmpty() || !ASCII_DIGITS.matches(raw)) throw StoreRefusal(StoreFailure.UNAVAILABLE)
        if (raw.length > 1 && raw[0] == '0') throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val seconds = raw.toLongOrNull() ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        if (seconds !in 1L..Int.MAX_VALUE.toLong()) throw StoreRefusal(StoreFailure.UNAVAILABLE)
        return Duration.ofSeconds(seconds)
    }
}

/** Monotonic deadline clipped across bounded S3/network/native-child operations. */
internal class OperationDeadline(
    totalBudget: Duration,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    private val endNanos: Long = clockNanos() + totalBudget.toNanos()

    fun remaining(): Duration {
        val left = endNanos - clockNanos()
        if (left <= 0L) throw StoreRefusal(StoreFailure.UNAVAILABLE)
        return Duration.ofNanos(left)
    }

    fun clip(ceiling: Duration): Duration {
        val left = remaining()
        return if (left < ceiling) left else ceiling
    }

    fun expired(): Boolean = endNanos - clockNanos() <= 0L
}
