package co.datapipelines.lake

import software.amazon.awssdk.services.s3.model.S3Exception
import java.time.Duration

/**
 * Waits for a MinIO that passed its health check to take signed requests (#1391): for a moment after the check it still
 * answers them with 503. The SDK's own few retries are over within a second or so, so a slow start can outlast them.
 */
internal object StartingStore {
    val BOUND: Duration = Duration.ofSeconds(30)
    private val PAUSE: Duration = Duration.ofMillis(100)
    private const val STARTING = 503

    /** Repeats [request] while it fails with 503, no longer than [bound]; any other failure is thrown at once. */
    fun awaitAccepting(
        bound: Duration = BOUND,
        pause: Duration = PAUSE,
        request: () -> Unit,
    ) {
        val started = System.nanoTime()
        while (true) {
            val refused = refusalOf(request) ?: return
            check(System.nanoTime() - started < bound.toNanos()) {
                "the store still answered 503 after ${bound.toMillis()} ms: it did not finish starting (${refused.message})"
            }
            Thread.sleep(pause)
        }
    }

    private fun refusalOf(request: () -> Unit): S3Exception? =
        try {
            request()
            null
        } catch (e: S3Exception) {
            if (e.statusCode() != STARTING) throw e
            e
        }
}
