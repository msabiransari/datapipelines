package co.datapipelines.web.configuration

import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What asked for a read of the primary. Each one is enough by itself. */
enum class ConfigurationWakeCause {
    STARTUP,
    COMMIT,
    HINT,
    SUBSCRIBED,
    TICK,
}

/**
 * Runs the read that a wake-up asks for on a thread of its own, so no caller waits for the primary. Wake-ups that arrive during
 * a read are answered by one more read after it, never by the one that may already have passed their change.
 */
class ConfigurationWake {
    private val requested = AtomicInteger()
    private val thread =
        Executors.newSingleThreadExecutor { work -> Thread(work, THREAD_NAME).apply { isDaemon = true } }

    @Volatile
    private var read: (() -> Unit)? = null

    /** True while a read runs or waits to run. */
    internal val busy: Boolean get() = requested.get() > 0

    /** Before this a wake-up is dropped, because the first read of the start is still to come. */
    fun start(read: () -> Unit) {
        this.read = read
    }

    fun wake(cause: ConfigurationWakeCause) {
        if (read == null) return
        LOG.debug("event=configuration.read_requested cause={}", cause)
        if (requested.getAndIncrement() > 0) return
        try {
            thread.execute(::drain)
        } catch (_: RejectedExecutionException) {
            LOG.debug("event=configuration.read_dropped reason=stopped")
        }
    }

    /** Drops what is still waiting and gives the read in progress [waitMillis] to end. */
    fun stop(waitMillis: Long) {
        read = null
        thread.shutdown()
        thread.awaitTermination(waitMillis, TimeUnit.MILLISECONDS)
    }

    private fun drain() {
        do {
            val answered = requested.get()
            readOnce()
        } while (!requested.compareAndSet(answered, 0))
    }

    private fun readOnce() {
        try {
            read?.invoke()
        } catch (
            // The next wake-up needs this thread, whatever one read threw.
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            LOG.error("event=configuration.read_failed error={}", failure.javaClass.simpleName)
        }
    }

    private companion object {
        const val THREAD_NAME = "dp-configuration"
        val LOG = LoggerFactory.getLogger(ConfigurationWake::class.java)
    }
}
