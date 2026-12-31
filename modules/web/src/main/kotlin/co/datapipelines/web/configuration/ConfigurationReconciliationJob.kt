package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationCoordinator
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import java.util.concurrent.TimeUnit

/**
 * The periodic read of the installed settings, with the sample of the live consumers and the cleanup of old reports. It finds
 * every change whose hint was lost. Every wait of its transactions is bounded, because the other scheduled jobs share its thread.
 */
class ConfigurationReconciliationJob(
    private val coordinator: ConfigurationCoordinator,
) {
    @Scheduled(
        fixedDelayString = PERIOD,
        initialDelayString = PERIOD,
        timeUnit = TimeUnit.SECONDS,
    )
    fun reconcile() {
        LOG.debug("event=configuration.read_requested cause={}", ConfigurationWakeCause.TICK)
        coordinator.reconcile()
        coordinator.prune()
    }

    private companion object {
        const val PERIOD =
            "\${datapipelines.configuration.reconcile-seconds:${ConfigurationRefreshProperties.DEFAULT_RECONCILE_SECONDS}}"
        val LOG = LoggerFactory.getLogger(ConfigurationReconciliationJob::class.java)
    }
}
