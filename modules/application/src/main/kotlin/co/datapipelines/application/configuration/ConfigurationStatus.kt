package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/** One registered start as the primary holds it at one moment of the database clock. */
@Suppress("LongParameterList") // one field per column the status answer needs
class ConfigurationInstance(
    val generation: UUID,
    val boot: UUID,
    val label: String,
    /** When the last good reading was taken, however often the process failed since. */
    val sampledAt: Instant?,
    val applied: Long?,
    val attempted: Long?,
    /** Why the attempt after the last good reading failed, if there was one. */
    val failure: String?,
    val expired: Boolean,
    val startup: Map<String, StartupInput>,
    /** The last good readings. */
    val readings: Map<String, SettingReading>,
    /** What the failed attempt read, when it failed because a consumer disagreed with the target. */
    val disagreement: Map<String, SettingReading> = emptyMap(),
)

/** One consistent read of the head and of every start that reports on it. */
fun interface ConfigurationInstances {
    fun read(): Reading

    fun read(
        servingBoot: UUID?,
        provenanceKeys: Set<String>,
    ): Reading = read()

    class Reading(
        val state: ConfigurationState?,
        val instances: List<ConfigurationInstance>,
        val managedProvenance: Map<String, ManagedValueProvenance> = emptyMap(),
    )
}

/** What each reporting start uses for each managed key of the head. Record S4 gives the order of the decisions. */
class ConfigurationStatus(
    private val instances: ConfigurationInstances,
    private val pollSeconds: Int,
    private val runningValues: RunningValueRegistry,
    private val servingBoot: () -> UUID?,
) {
    constructor(
        instances: ConfigurationInstances,
        pollSeconds: Int,
        servingBoot: () -> UUID?,
    ) : this(instances, pollSeconds, RunningValueRegistry.EMPTY, servingBoot)

    /**
     * The payload of the status answer. A storage failure is thrown on, and an installation without a whole head throws
     * [ConfigurationUnavailableException]: neither may look like an installation where nobody reports.
     */
    fun read(): JsonNode {
        val boot = servingBoot()
        val found = instances.read(boot, runningValues.managedProvenanceKeys())
        val head = found.state?.completedHead() ?: throw ConfigurationUnavailableException(ConfigurationReason.INVALID_STATE)
        val payload = json.objectNode()
        payload.put("generation", head.id.generation.toString()).put("revision", head.id.revision)
        payload.put("poll_seconds", pollSeconds).put("serving_boot_id", boot?.toString())
        val rows = payload.putArray("instances")
        found.instances.forEach { rows.add(row(head, it)) }
        val serving = matchedServing(head, boot, found.instances)
        val evaluated = runningValues.evaluate(head, serving, found.managedProvenance)
        val running = payload.putObject("running_values")
        evaluated.forEach { (key, value) -> running.set<JsonNode>(key, runningRow(value)) }
        return payload
    }

    private fun matchedServing(
        head: ConfigurationRevision,
        boot: UUID?,
        instances: List<ConfigurationInstance>,
    ): ConfigurationInstance? {
        if (boot == null) return null
        val matches = instances.filter { it.generation == head.id.generation && it.boot == boot }
        return matches.singleOrNull()?.takeIf { !it.expired && it.sampledAt != null }
    }

    private fun runningRow(value: EvaluatedRunningValue): ObjectNode =
        json.objectNode().apply {
            put("state", value.state)
            if (value is EvaluatedRunningValue.Value) {
                set<JsonNode>("value", value.value)
                put("origin", value.origin.wire)
            }
        }

    private fun row(
        head: ConfigurationRevision,
        instance: ConfigurationInstance,
    ): ObjectNode {
        val row = json.objectNode()
        row.put("generation", instance.generation.toString())
        row.put("instance_id", instance.label)
        row.put("boot_id", instance.boot.toString())
        row.put("observed_at", instance.sampledAt?.let(ConfigurationPayloads::time))
        row.put("applied_revision", instance.applied)
        row.put("attempted_revision", instance.attempted)
        val settings = row.putObject("settings")
        val targets = head.values
        head.installedCatalog.managedSettings().map { it.definition.key }.sorted().forEach { key ->
            settings.set<JsonNode>(key, setting(head.id, instance, key, targets[key]))
        }
        return row
    }

    private fun setting(
        head: ConfigurationHead,
        instance: ConfigurationInstance,
        key: String,
        target: JsonNode?,
    ): ObjectNode {
        val disputed = instance.disagreement[key]?.takeIf { !instance.expired && instance.attempted == head.revision }
        val reading = disputed ?: instance.readings[key]
        val (status, reason) = if (disputed != null) disagreed(disputed) else decide(head, instance, reading, target)
        val setting = json.objectNode()
        setting.put("status", status).put("reason_code", reason)
        setting.set<JsonNode>("actual", reading?.actual)
        setting.put("source", if (reading?.result == SettingReading.Result.READ) "database" else "unknown")
        setting.set<JsonNode>("startup_input", startup(instance.startup[key] ?: StartupInput(StartupInput.State.UNKNOWN)))
        return setting
    }

    /** One disagreement fails the attempt as a whole. A key without a value still says why it has none. */
    private fun disagreed(read: SettingReading): Pair<String, String?> =
        if (read.result in WITHOUT_VALUE) UNKNOWN to read.result.wire else FAILED to ConfigurationFailure.READBACK_MISMATCH.wire

    private fun decide(
        head: ConfigurationHead,
        instance: ConfigurationInstance,
        reading: SettingReading?,
        target: JsonNode?,
    ): Pair<String, String?> {
        val sample = reading?.takeIf { instance.sampledAt != null } ?: return UNKNOWN to SettingReading.Result.NO_SAMPLE.wire
        val read = sample.result == SettingReading.Result.READ
        return when {
            instance.expired -> UNKNOWN to "expired"
            sample.result in WITHOUT_VALUE -> UNKNOWN to sample.result.wire
            instance.failure != null && instance.attempted == head.revision -> FAILED to instance.failure
            instance.applied != head.revision -> "pending" to "awaiting_revision"
            !read || !SettingValues.same(sample.actual, target) -> FAILED to ConfigurationFailure.READBACK_MISMATCH.wire
            else -> "applied" to null
        }
    }

    private fun startup(input: StartupInput): ObjectNode =
        json.objectNode().apply {
            put("state", input.state.wire).put("input_kind", input.inputKind.wire).put("alias", input.alias)
            set<JsonNode>("value", input.value)
        }

    private companion object {
        const val UNKNOWN = "unknown"
        const val FAILED = "failed"
        val json: JsonNodeFactory = JsonNodeFactory.instance
        val WITHOUT_VALUE =
            setOf(SettingReading.Result.INACTIVE, SettingReading.Result.NO_SAMPLE, SettingReading.Result.UNSUPPORTED)
    }
}
