package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/** What this start found in its deployment input for one managed key. It is a diagnosis and never changes a target. */
class StartupInput(
    val state: State,
    val inputKind: ConfigurationInputKind = ConfigurationInputKind.UNKNOWN,
    val alias: String? = null,
    value: JsonNode? = null,
) {
    private val observed = value.copyValue()

    /** The safe typed value, and only for [State.OBSERVED]. */
    val value: JsonNode? get() = observed.copyValue()

    init {
        require(value == null || state == State.OBSERVED) { "startup_input_value_without_observation" }
    }

    enum class State(
        override val wire: String,
    ) : CatalogToken {
        OBSERVED("observed"),
        ABSENT("absent"),
        INVALID_IGNORED("invalid_ignored"),
        UNKNOWN("unknown"),
    }

    companion object {
        /**
         * What may be kept of [reading]: a value only when it fits the type and limits of [definition], and an alias only when
         * the definition declares it. Unreadable or unfit text leaves nothing behind but its state.
         */
        fun of(
            definition: SettingDefinition,
            reading: ConfigurationInputReading,
        ): StartupInput =
            when (reading) {
                ConfigurationInputReading.Absent -> StartupInput(State.ABSENT)
                is ConfigurationInputReading.Failed -> StartupInput(State.INVALID_IGNORED)
                is ConfigurationInputReading.Resolved -> of(definition, reading.input)
            }

        private fun of(
            definition: SettingDefinition,
            input: ResolvedConfigurationInput,
        ): StartupInput {
            val alias = input.alias?.takeIf { it in definition.aliases }
            val value = input.value
            val fits = value != null && !definition.secret && SettingValues.problem(value, definition.shape) == null
            return StartupInput(if (fits) State.OBSERVED else State.INVALID_IGNORED, input.inputKind, alias, value.takeIf { fits })
        }
    }
}

/** What reading one managed key back from its live consumer gave. */
class SettingReading(
    val result: Result,
    actual: JsonNode? = null,
) {
    private val reading = actual.copyValue()
    val actual: JsonNode? get() = reading.copyValue()

    enum class Result(
        override val wire: String,
    ) : CatalogToken {
        /** The consumer uses the value of the target this process acknowledges. */
        READ("read"),

        /** The consumer answered with another value. */
        MISMATCH("mismatch"),

        /** The consumer is registered and serves nothing. */
        INACTIVE("inactive"),

        /** This build knows the key and has no consumer to ask. */
        NO_SAMPLE("no_sample"),

        /** This build does not know the key. */
        UNSUPPORTED("unsupported_key"),
    }
}

/** One start of this process as the reports name it. A process that lost its registration goes on under a new [id]. */
data class ConfigurationBoot(
    val generation: UUID,
    val id: UUID,
)

/** Whether the locked primary still accepted a report. */
enum class ObservationOutcome {
    RECORDED,

    /** The installation is not the one the report belongs to. */
    GENERATION_CHANGED,

    /** The registration was retired or pruned, or already holds a later report. */
    NOT_REGISTERED,

    /** The sample could not be taken, so nothing was written. */
    UNREADABLE,
}

/**
 * Where a running server records what it uses. Each call is one bounded transaction under the lock of the singleton and takes
 * its times from the database.
 */
interface ConfigurationObservations {
    /** Adds [boot] with its [startup] inputs and no sample. */
    fun register(
        boot: ConfigurationBoot,
        startup: Map<String, StartupInput>,
    ): ObservationOutcome

    /**
     * Records [sample], taken under the lock so that its time is the time of the report. Without one it writes nothing. A sample
     * with a [SettingReading.Result.MISMATCH] is a failed [attempt] that also keeps what it read, apart from the last good one.
     */
    fun report(
        boot: ConfigurationBoot,
        sequence: Long,
        applied: ConfigurationHead,
        sample: () -> Map<String, SettingReading>?,
    ): ObservationOutcome

    /** Records a failure to reach [attempted], and leaves the last good sample, its time and both deadlines as they are. */
    fun attempt(
        boot: ConfigurationBoot,
        sequence: Long,
        attempted: ConfigurationHead,
        failure: ConfigurationFailure,
    ): ObservationOutcome

    fun retire(
        boot: ConfigurationBoot,
        sequence: Long,
    ): ObservationOutcome

    /** Deletes the registrations past their pruning time, of any boot, while [generation] is still the installed one. */
    fun prune(generation: UUID): Int
}

/** Why a process did not reach a target, in the words of the status answer. */
enum class ConfigurationFailure(
    override val wire: String,
) : CatalogToken {
    VALIDATION_FAILED("validation_failed"),
    BIND_FAILED("bind_failed"),
    READBACK_MISMATCH("readback_mismatch"),
    ;

    companion object {
        internal fun of(reason: ConfigurationReason): ConfigurationFailure =
            when (reason) {
                ConfigurationReason.BIND_FAILED -> BIND_FAILED
                ConfigurationReason.READBACK_MISMATCH -> READBACK_MISMATCH
                else -> VALIDATION_FAILED
            }
    }
}
