package co.datapipelines.web.configuration

import co.datapipelines.persistence.FailureShape
import org.slf4j.LoggerFactory

/** One line for a failed statement of the managed settings. Never its message, which can quote a stored value. */
internal object ConfigurationStorageLog {
    private val LOG = LoggerFactory.getLogger(ConfigurationStorageLog::class.java)

    fun reportFailed(failure: RuntimeException) = failed("report", failure)

    fun commandFailed(failure: RuntimeException) = failed("command", failure)

    fun statusFailed(failure: RuntimeException) = failed("status", failure)

    private fun failed(
        work: String,
        failure: RuntimeException,
    ) = LOG.warn(
        "event=configuration.storage_failed work={} error={} sql_state={}",
        work,
        failure.javaClass.simpleName,
        FailureShape.sqlState(failure),
    )
}
