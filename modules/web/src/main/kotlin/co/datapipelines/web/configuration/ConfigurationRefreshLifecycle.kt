package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationCoordinator
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Starts and ends the refresh of the managed settings. [start] reads the primary, asks every live consumer and records the
 * first report before the web server opens its port. [stop] retires this start, so the status answer drops it at once.
 */
class ConfigurationRefreshLifecycle(
    private val coordinator: ConfigurationCoordinator,
    private val wake: ConfigurationWake,
) : SmartLifecycle {
    private val running = AtomicBoolean(false)

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        wake.start(coordinator::reconcile)
        LOG.debug("event=configuration.read_requested cause={}", ConfigurationWakeCause.STARTUP)
        coordinator.reconcile()
        val latched = coordinator.admission as? ConfigurationAdmission.Latched
        check(latched == null) {
            "Configuration startup refused (${latched?.reason?.wire}). The installed configuration changed during this start."
        }
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        wake.stop(WAIT_MILLIS)
        coordinator.stop()
    }

    override fun isRunning(): Boolean = running.get()

    /** Before the broker's listener and the scheduler's gate, which count on the first report, and stopped after them. */
    override fun getPhase(): Int = PHASE

    companion object {
        /** Below the drains and the graceful stop of the web server, above the start of its port. */
        const val PHASE = Int.MAX_VALUE / 2 - 1
        private const val WAIT_MILLIS = 10_000L
        private val LOG = LoggerFactory.getLogger(ConfigurationRefreshLifecycle::class.java)
    }
}
