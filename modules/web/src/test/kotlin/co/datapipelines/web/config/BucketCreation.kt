package co.datapipelines.web.config

import java.time.Duration

/**
 * Creates a bucket in a MinIO that may still be starting (#1391): the store passes its health check a moment before it
 * takes signed requests, and answers 503 until then.
 */
internal object BucketCreation {
    val BOUND: Duration = Duration.ofSeconds(30)
    private val PAUSE: Duration = Duration.ofMillis(100)
    private const val CREATED = 200
    private const val STARTING = 503

    /**
     * Calls [send] (the creation request; answers its HTTP status) until it answers 200. Only a 503 is tried again, and
     * no longer than [bound]; any other status fails at once.
     */
    fun create(
        bound: Duration = BOUND,
        pause: Duration = PAUSE,
        send: () -> Int,
    ) {
        val started = System.nanoTime()
        var status = send()
        while (status == STARTING) {
            check(System.nanoTime() - started < bound.toNanos()) {
                "bucket creation still answered 503 after ${bound.toMillis()} ms: the store did not finish starting"
            }
            Thread.sleep(pause)
            status = send()
        }
        check(status == CREATED) { "bucket creation answered $status" }
    }
}
