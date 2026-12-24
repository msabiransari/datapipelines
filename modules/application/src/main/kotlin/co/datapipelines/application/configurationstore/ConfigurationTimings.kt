package co.datapipelines.application.configurationstore

import java.time.Duration

/** How long a sample of this process counts, and how long its row is shown after that. */
data class ConfigurationTimings(
    val expiry: Duration,
    val retention: Duration,
)

/** The safe names a report carries beside its boot. Neither may hold a host name, a path or any deployment text. */
data class ConfigurationProcess(
    val instance: String,
    val build: String,
) {
    init {
        require(LABEL.matches(instance) && LABEL.matches(build)) { "unsafe_configuration_process_label" }
    }

    companion object {
        private val LABEL = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")
        const val UNKNOWN_BUILD = "unknown"

        /** A build identity that does not fit the safe form is not reported at all. */
        fun of(
            instance: String,
            build: String?,
        ): ConfigurationProcess = ConfigurationProcess(instance, build?.takeIf(LABEL::matches) ?: UNKNOWN_BUILD)
    }
}
