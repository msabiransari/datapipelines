package co.datapipelines.scripting

import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The JavaScript engine's wall-clock bound (#8 A.2b/A.3): a daemon scheduler that dispatches a
 * Context's `close(true)` onto a dedicated daemon closer thread when its evaluation's wall clock
 * is up, so a blocked native close in one isolate never stalls deadlines for other runtimes or
 * sandboxes. `sandbox.MaxCPUTime` beside it counts CPU only (a blocked or descheduled guest spends
 * wall clock without CPU), so the watchdog is the wall-clock bound and the pool's abandonment is
 * the backstop.
 */
internal object JavaScriptWatchdog {
    private val closeSequence = AtomicLong(0L)
    private val scheduler: ScheduledThreadPoolExecutor =
        (
            Executors.newScheduledThreadPool(1) { task ->
                Thread(task, "dp-js-watchdog").apply { isDaemon = true }
            } as ScheduledThreadPoolExecutor
        ).apply { removeOnCancelPolicy = true }

    /** Runs [stop] after [wallClock] unless the returned handle is closed first. */
    fun arm(
        wallClock: Duration,
        stop: Runnable,
    ): AutoCloseable {
        val dispatch =
            Runnable {
                // A context that already hit a limit can rethrow from close. Keep this secondary
                // failure on the task, as the scheduler did, while the evaluation reports the limit.
                Thread(FutureTask(stop, Unit), "dp-js-watchdog-close-${closeSequence.incrementAndGet()}")
                    .apply { isDaemon = true }
                    .start()
            }
        val future: ScheduledFuture<*> = scheduler.schedule(dispatch, wallClock.toNanos(), TimeUnit.NANOSECONDS)
        return AutoCloseable { future.cancel(false) }
    }
}
