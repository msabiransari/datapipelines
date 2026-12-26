package co.datapipelines.web.configuration

import org.slf4j.LoggerFactory
import org.springframework.data.redis.connection.Message
import org.springframework.data.redis.connection.MessageListener
import org.springframework.data.redis.connection.SubscriptionListener

/**
 * Turns every valid hint, and every subscription, into one read of the primary. The container subscribes again after each
 * reconnect, so a hint sent while this server was not listening is made up for there.
 */
class ConfigurationHintListener(
    private val wake: ConfigurationWake,
) : MessageListener,
    SubscriptionListener {
    override fun onMessage(
        message: Message,
        pattern: ByteArray?,
    ) {
        if (ConfigurationHint.decode(message.body) == null) {
            LOG.warn("event=configuration.hint_refused bytes={}", message.body.size)
        } else {
            wake.wake(ConfigurationWakeCause.HINT)
        }
    }

    override fun onChannelSubscribed(
        channel: ByteArray,
        count: Long,
    ) = wake.wake(ConfigurationWakeCause.SUBSCRIBED)

    private companion object {
        val LOG = LoggerFactory.getLogger(ConfigurationHintListener::class.java)
    }
}
