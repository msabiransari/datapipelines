package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationChangeNotifier
import co.datapipelines.application.configuration.ConfigurationHead
import org.slf4j.LoggerFactory
import java.util.UUID

/** Tells the other servers that the primary holds a new target. It may be lost, and they find the target without it. */
fun interface ConfigurationHintPublisher {
    fun publish(head: ConfigurationHead)
}

/** After a commit: this server reads the primary at once, and the others are told. Neither depends on the other. */
class ServerConfigurationNotifier(
    private val wake: ConfigurationWake,
    private val hints: () -> ConfigurationHintPublisher?,
) : ConfigurationChangeNotifier {
    override fun committed(
        generation: UUID,
        revision: Long,
    ) {
        wake.wake(ConfigurationWakeCause.COMMIT)
        try {
            hints()?.publish(ConfigurationHead(generation, revision))
        } catch (
            // The commit stands and its receipt must reach the caller, whatever the transport threw.
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            LOG.warn(
                "event=configuration.hint_not_sent error={} message=\"the other servers read the change at their next tick\"",
                failure.javaClass.simpleName,
            )
        }
    }

    private companion object {
        val LOG = LoggerFactory.getLogger(ServerConfigurationNotifier::class.java)
    }
}
