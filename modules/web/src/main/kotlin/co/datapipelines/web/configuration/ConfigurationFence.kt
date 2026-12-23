package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.scheduler.SchedulerAdmission
import co.datapipelines.web.config.ExecutionDrainLifecycle
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import java.util.concurrent.atomic.AtomicBoolean

/** Published for every change of the admission, under the lock of the coordinator. A listener must return at once. */
data class ConfigurationAdmissionChanged(
    val admission: ConfigurationAdmission,
)

/**
 * Quiesces this process once the primary has proved that it holds a history it must not go on with: the scheduler's polling
 * pauses, launches in progress get their bounded wait, and then the executions of this process are cancelled as a shutdown
 * cancels them. The work runs once, on its own thread, because it waits. It does not have to be quick: the scheduler's gate
 * refuses every new launch from the latch itself ([ManagedLaunches.closed]).
 */
class ConfigurationFence(
    private val scheduler: () -> SchedulerAdmission?,
    private val executions: () -> ExecutionDrainLifecycle?,
) {
    private val raised = AtomicBoolean(false)

    @EventListener
    fun onChange(change: ConfigurationAdmissionChanged) {
        when (val admission = change.admission) {
            ConfigurationAdmission.Starting -> {
                return
            }

            ConfigurationAdmission.Normal -> {
                LOG.info("event=configuration.admitted")
            }

            is ConfigurationAdmission.Degraded -> {
                LOG.warn(
                    "event=configuration.degraded reason={} message=\"/ready reports 503 until a read, a readback and a report succeed\"",
                    admission.reason.wire,
                )
            }

            is ConfigurationAdmission.Latched -> {
                LOG.error(
                    "event=configuration.latched reason={} message=\"only a restart of a compatible build can serve again\"",
                    admission.reason.wire,
                )
                raise()
            }
        }
    }

    private fun raise() {
        if (raised.compareAndSet(false, true)) Thread(::quiesce, THREAD_NAME).apply { isDaemon = true }.start()
    }

    private fun quiesce() {
        scheduler()?.fence()
        val live = executions()?.drain() ?: 0
        LOG.info("event=configuration.fence_complete live={}", live)
    }

    private companion object {
        const val THREAD_NAME = "dp-configuration-fence"
        val LOG = LoggerFactory.getLogger(ConfigurationFence::class.java)
    }
}
