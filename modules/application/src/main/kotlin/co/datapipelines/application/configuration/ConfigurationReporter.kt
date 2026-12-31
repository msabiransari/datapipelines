package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.READBACK_MISMATCH
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/**
 * The reports of one server process. It asks the live consumers again for every report, and [ConfigurationCoordinator] calls it
 * under its lock. A registration that was pruned is replaced by one under a new boot, never revived.
 */
class ConfigurationReporter(
    private val observations: ConfigurationObservations,
    private val adapters: SettingsAdapterRegistry,
    startup: () -> Map<String, StartupInput>,
    private val newBoot: () -> UUID,
    private val unrecorded: (RuntimeException) -> Unit = {},
) {
    /** Read once, for the first registration, and kept for every later one of this start. */
    private val startup by lazy(startup)

    @Volatile
    private var registered: ConfigurationBoot? = null
    private var sequence = FIRST_SEQUENCE
    private val inactive = mutableSetOf<String>()

    /** The registration the status answer calls the serving one, or null before the first and after the retirement. */
    val boot: ConfigurationBoot? get() = registered

    /** Samples the consumers of [applied] and records what they gave, or says why this process may not count as current. */
    fun report(applied: ConfigurationSnapshot): ConfigurationReason? {
        var failure: ConfigurationReason? = null
        val refused =
            recorded(applied.target.id.generation) { boot, next ->
                observations.report(boot, next, applied.target.id) {
                    sample(applied)?.also { readings ->
                        failure = READBACK_MISMATCH.takeIf { readings.values.any { it.result == SettingReading.Result.MISMATCH } }
                    }
                }
            }
        return when (refused) {
            null -> failure
            READBACK_MISMATCH -> attempt(applied.target.id, refused) ?: refused
            else -> refused
        }
    }

    fun attempt(
        attempted: ConfigurationHead,
        reason: ConfigurationReason,
    ): ConfigurationReason? =
        recorded(attempted.generation) { boot, next -> observations.attempt(boot, next, attempted, ConfigurationFailure.of(reason)) }

    /** The registration ends with the process. A failure here leaves it to expire as a crash does. */
    fun retire() {
        val boot = registered ?: return
        registered = null
        guarded { observations.retire(boot, ++sequence) }
    }

    fun prune(head: ConfigurationHead) {
        guarded { observations.prune(head.generation) }
    }

    /** What every managed key of [applied] gave, or null when a consumer could not be asked at all. */
    private fun sample(applied: ConfigurationSnapshot): Map<String, SettingReading>? {
        val readings = linkedMapOf<String, SettingReading>()
        for ((key, target) in applied.target.values) {
            readings[key] = reading(applied, key, target) ?: return null
        }
        return readings
    }

    private fun reading(
        applied: ConfigurationSnapshot,
        key: String,
        target: JsonNode?,
    ): SettingReading? =
        when {
            key in applied.unsupportedKeys -> {
                SettingReading(SettingReading.Result.UNSUPPORTED)
            }

            applied.bound(key) == null -> {
                SettingReading(SettingReading.Result.NO_SAMPLE)
            }

            else -> {
                try {
                    live(applied, key, target)
                } catch (_: RuntimeException) {
                    null
                }
            }
        }

    /** A consumer that served nothing is given the latest target before its first reading counts. */
    private fun live(
        applied: ConfigurationSnapshot,
        key: String,
        target: JsonNode?,
    ): SettingReading {
        if (adapters.readBack(key) != null && inactive.remove(key)) adapters.activate(applied, key)
        val found = adapters.readBack(key)
        if (found == null) {
            inactive += key
            return SettingReading(SettingReading.Result.INACTIVE)
        }
        val same = SettingValues.same(found.value, target)
        return SettingReading(if (same) SettingReading.Result.READ else SettingReading.Result.MISMATCH, found.value)
    }

    private fun recorded(
        generation: UUID,
        record: (ConfigurationBoot, Long) -> ObservationOutcome,
    ): ConfigurationReason? {
        val known = registered?.takeIf { it.generation == generation }
        val first = if (known == null) register(generation) else ObservationOutcome.RECORDED
        val outcome = if (first == ObservationOutcome.RECORDED) next(record) else first
        val last = if (outcome == ObservationOutcome.NOT_REGISTERED && known != null) again(generation, record) else outcome
        return when (last) {
            ObservationOutcome.RECORDED -> null
            ObservationOutcome.GENERATION_CHANGED -> ConfigurationReason.GENERATION_CHANGED
            ObservationOutcome.NOT_REGISTERED, null -> ConfigurationReason.STORE_UNAVAILABLE
            ObservationOutcome.UNREADABLE -> READBACK_MISMATCH
        }
    }

    private fun again(
        generation: UUID,
        record: (ConfigurationBoot, Long) -> ObservationOutcome,
    ): ObservationOutcome? {
        val renewed = register(generation)
        return if (renewed == ObservationOutcome.RECORDED) next(record) else renewed
    }

    private fun next(record: (ConfigurationBoot, Long) -> ObservationOutcome): ObservationOutcome? {
        val boot = registered ?: return null
        return guarded { record(boot, ++sequence) }
    }

    private fun register(generation: UUID): ObservationOutcome? {
        val boot = ConfigurationBoot(generation, newBoot())
        registered = null
        sequence = FIRST_SEQUENCE
        val outcome = guarded { observations.register(boot, startup) }
        if (outcome == ObservationOutcome.RECORDED) registered = boot
        return outcome
    }

    private fun <T> guarded(work: () -> T): T? =
        try {
            work()
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            unrecorded(failure)
            null
        }

    private companion object {
        /** The registration itself holds the first one, so every report has a higher one. */
        const val FIRST_SEQUENCE = 1L
    }
}
