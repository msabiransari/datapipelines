package co.datapipelines.application.configuration

/** Whether this process may serve the settings it manages. Record §5 L4 and L6 name what each state stops. */
sealed interface ConfigurationAdmission {
    /** The first target is loaded, and no report of its consumers is recorded yet. They may be built, but nothing is served. */
    data object Starting : ConfigurationAdmission

    /** The last read, the last readback and the last report all succeeded. */
    data object Normal : ConfigurationAdmission

    /** The last read, switch, readback or report failed. The next one that succeeds as a whole ends it. */
    data class Degraded(
        val reason: ConfigurationReason,
    ) : ConfigurationAdmission

    /** The primary proved that this process holds a history it must not go on with. Only a restart ends it. */
    data class Latched(
        val reason: ConfigurationReason,
    ) : ConfigurationAdmission
}

/** The one place a consumer, the scheduler or a surface asks whether it may work on the managed settings. */
interface ConfigurationAdmissionDecision {
    val admission: ConfigurationAdmission

    /** The target and its prepared views for one new managed call. Keep it for the whole call. */
    @Throws(ConfigurationUnavailableException::class)
    fun capture(): ConfigurationSnapshot

    /** The last good target for the public reference, which a recoverable failure does not close. */
    @Throws(ConfigurationUnavailableException::class)
    fun reference(): ConfigurationSnapshot
}

/** This process cannot serve a managed setting now. A surface answers it as `configuration.unavailable`. */
class ConfigurationUnavailableException(
    val reason: ConfigurationReason,
) : RuntimeException("configuration.unavailable")

/** What a completed primary read proves about the history itself. Everything else may pass and is read again. */
internal val ConfigurationReason.latches: Boolean
    get() =
        when (this) {
            ConfigurationReason.MISSING_SINGLETON,
            ConfigurationReason.UNEXPECTED_FIRST_RUN,
            ConfigurationReason.INVALID_STATE,
            ConfigurationReason.GENERATION_CHANGED,
            ConfigurationReason.REVISION_REGRESSED,
            ConfigurationReason.READER_FLOOR_INCOMPATIBLE,
            ConfigurationReason.MISSING_MANAGED_VALUE,
            ConfigurationReason.ALTERED_ENTRY,
            ConfigurationReason.MIXED_HISTORY,
            ConfigurationReason.VERSION_GAP,
            -> true

            else -> false
        }
