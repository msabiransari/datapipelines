package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode

/** Server-side disclosure decision for one reviewed setting key. */
enum class RunningValueDecision(
    override val wire: String,
) : CatalogToken {
    VALUE("value"),
    PRESENCE("presence"),
    MASKED("masked"),
}

/** Provenance of a known active running value on the answering server. */
enum class RunningValueOrigin(
    override val wire: String,
) : CatalogToken {
    DEFAULT("default"),
    EXPLICIT("explicit"),
    UNKNOWN("unknown"),
}

/** How provenance is established for an approved running value. */
enum class OriginProof(
    override val wire: String,
) : CatalogToken {
    MANAGED_PROVENANCE("managed_provenance"),
    STARTUP_BINDING("startup_binding"),
    NONE("none"),
}

/** Exact catalog definition identity pinned by a reviewed running-value entry. */
data class ReviewedSettingIdentity(
    val version: Int,
    val type: SettingType,
    val unit: String?,
    val owner: SettingOwner,
    val changeVia: ChangeVia,
) {
    init {
        require(version > 0) { "reviewed setting version must be positive" }
    }

    fun matches(setting: InstalledSetting): Boolean {
        val definition = setting.definition
        return setting.latest.version == version &&
            definition.shape.type == type &&
            definition.shape.unit == unit &&
            definition.change.owner == owner &&
            definition.change.via == changeVia
    }
}

/** Minimal metadata of the latest effective value action for a managed key through an applied revision. */
data class ManagedValueProvenance(
    val revisionAction: String,
    val changeAction: String?,
    val importInputKind: ConfigurationInputKind?,
    val hasAudit: Boolean,
) {
    fun origin(): RunningValueOrigin {
        if (!hasAudit) return RunningValueOrigin.UNKNOWN
        return when (revisionAction) {
            "import" -> importOrigin(importInputKind)
            "save", "repair" -> if (changeAction in VALUE_ACTIONS) RunningValueOrigin.EXPLICIT else RunningValueOrigin.UNKNOWN
            else -> RunningValueOrigin.UNKNOWN
        }
    }

    private fun importOrigin(kind: ConfigurationInputKind?): RunningValueOrigin =
        when (kind) {
            ConfigurationInputKind.PACKAGED_DEFAULT -> RunningValueOrigin.DEFAULT
            ConfigurationInputKind.ENVIRONMENT -> RunningValueOrigin.EXPLICIT
            else -> RunningValueOrigin.UNKNOWN
        }

    private companion object {
        val VALUE_ACTIONS = setOf("set", "reset", "restore")
    }
}

/** Result returned by an approved running-value reader on the answering process. */
sealed interface RunningValueReading {
    class Value(
        value: JsonNode,
        val origin: RunningValueOrigin,
    ) : RunningValueReading {
        private val scalar: JsonNode = value.deepCopy()

        init {
            require(scalar.isValueNode && !scalar.isNull && !scalar.isBinary) { "running value must be a JSON scalar" }
        }

        val node: JsonNode get() = scalar.deepCopy()
    }

    data object Set : RunningValueReading

    data object NotSet : RunningValueReading

    data object Unknown : RunningValueReading
}

/** Context passed to an approved running-value reader only when serving evidence is uniquely fresh and sampled. */
class RunningValueReadContext(
    val head: ConfigurationRevision,
    val setting: InstalledSetting,
    val serving: ConfigurationInstance,
    val managedProvenance: ManagedValueProvenance?,
)

/** Spring-free port for reading one approved running setting on the serving process. */
fun interface RunningValueReader {
    fun read(context: RunningValueReadContext): RunningValueReading
}

/** One reviewed entry in the closed server-side running-values policy. */
class RunningValueApproval(
    val key: String,
    val identity: ReviewedSettingIdentity,
    val decision: RunningValueDecision,
    val reason: String,
    val originProof: OriginProof,
    val reader: RunningValueReader? = null,
) {
    init {
        require(key.isNotBlank()) { "running value key must not be blank" }
        require(reason.isNotBlank()) { "running value reason must not be blank" }
    }
}

/** Evaluated wire state for one installed setting key. */
internal sealed interface EvaluatedRunningValue {
    val state: String

    class Value(
        val value: JsonNode,
        val origin: RunningValueOrigin,
    ) : EvaluatedRunningValue {
        override val state: String = "value"
    }

    data object Masked : EvaluatedRunningValue {
        override val state: String = "masked"
    }

    data object Set : EvaluatedRunningValue {
        override val state: String = "set"
    }

    data object NotSet : EvaluatedRunningValue {
        override val state: String = "not_set"
    }

    data object Unknown : EvaluatedRunningValue {
        override val state: String = "unknown"
    }
}

/**
 * Closed, exact-key disclosure registry. Rejects duplicate registrations at construction time and fails closed to
 * `masked` for any unreviewed key, alias, version/type/owner/path mismatch, pattern, rotation or credential-named key
 * before any reader is invoked.
 */
class RunningValueRegistry(
    registrations: List<RunningValueApproval>,
) {
    private val byKey: Map<String, RunningValueApproval>

    init {
        val duplicates = registrations.groupingBy { it.key }.eachCount().filterValues { it > 1 }
        require(duplicates.isEmpty()) {
            "duplicate running value registrations: ${duplicates.keys.sorted().joinToString()}"
        }
        byKey = registrations.associateBy { it.key }
    }

    val entries: List<RunningValueApproval> get() = byKey.values.toList()

    val keys: Set<String> get() = byKey.keys

    fun find(key: String): RunningValueApproval? = byKey[key]

    /** Approved managed keys that need database provenance when serving evidence is uniquely fresh and sampled. */
    fun managedProvenanceKeys(): Set<String> =
        byKey.values
            .filter {
                it.decision == RunningValueDecision.VALUE &&
                    it.identity.owner == SettingOwner.DATABASE &&
                    it.reader == null &&
                    !isVetoedIdentity(it.key, it.identity)
            }.mapTo(mutableSetOf()) { it.key }

    internal fun evaluate(
        head: ConfigurationRevision,
        serving: ConfigurationInstance?,
        managedProvenance: Map<String, ManagedValueProvenance>,
    ): Map<String, EvaluatedRunningValue> {
        val result = linkedMapOf<String, EvaluatedRunningValue>()
        head.installedCatalog.settings
            .sortedBy { it.definition.key }
            .forEach { setting ->
                result[setting.definition.key] = evaluateOne(head, setting, serving, managedProvenance)
            }
        return result
    }

    private fun evaluateOne(
        head: ConfigurationRevision,
        setting: InstalledSetting,
        serving: ConfigurationInstance?,
        managedProvenance: Map<String, ManagedValueProvenance>,
    ): EvaluatedRunningValue {
        val approval = admittedApproval(setting) ?: return EvaluatedRunningValue.Masked
        if (serving == null) return EvaluatedRunningValue.Unknown
        val reading = readSafely(approval, head, setting, serving, managedProvenance[setting.definition.key])
        return toWireState(approval.decision, setting.definition.shape.type, reading)
    }

    private fun admittedApproval(setting: InstalledSetting): RunningValueApproval? {
        val approval = byKey[setting.definition.key] ?: return null
        val allowed = approval.decision != RunningValueDecision.MASKED && !isVetoed(setting) && approval.identity.matches(setting)
        val hasPresenceReader = approval.decision != RunningValueDecision.PRESENCE || approval.reader != null
        return approval.takeIf { allowed && hasPresenceReader }
    }

    private fun readSafely(
        approval: RunningValueApproval,
        head: ConfigurationRevision,
        setting: InstalledSetting,
        serving: ConfigurationInstance,
        provenance: ManagedValueProvenance?,
    ): RunningValueReading =
        try {
            val reader = approval.reader
            when {
                reader != null -> reader.read(RunningValueReadContext(head, setting, serving, provenance))
                approval.identity.owner == SettingOwner.DATABASE -> readManaged(head, setting, serving, provenance)
                else -> RunningValueReading.Unknown
            }
        } catch (
            // Isolate local reader failures to this row without logging inputs or exception text.
            @Suppress("TooGenericExceptionCaught") _: RuntimeException,
        ) {
            RunningValueReading.Unknown
        }

    private fun readManaged(
        head: ConfigurationRevision,
        setting: InstalledSetting,
        serving: ConfigurationInstance,
        provenance: ManagedValueProvenance?,
    ): RunningValueReading {
        val key = setting.definition.key
        val applied = serving.applied?.takeIf { it in 1..head.id.revision } ?: return RunningValueReading.Unknown
        val disputed = serving.disagreement[key]?.takeIf { !serving.expired && serving.attempted == head.id.revision }
        val reading = if (disputed != null) null else serving.readings[key]
        val actual = reading?.takeIf { it.result == SettingReading.Result.READ }?.actual ?: return RunningValueReading.Unknown
        val consistent = applied != head.id.revision || SettingValues.same(actual, head.values[key])
        if (!consistent) return RunningValueReading.Unknown
        return RunningValueReading.Value(actual, provenance?.origin() ?: RunningValueOrigin.UNKNOWN)
    }

    private fun toWireState(
        decision: RunningValueDecision,
        type: SettingType,
        reading: RunningValueReading,
    ): EvaluatedRunningValue =
        when (decision) {
            RunningValueDecision.PRESENCE -> {
                when (reading) {
                    RunningValueReading.Set -> EvaluatedRunningValue.Set
                    RunningValueReading.NotSet -> EvaluatedRunningValue.NotSet
                    else -> EvaluatedRunningValue.Unknown
                }
            }

            RunningValueDecision.VALUE -> {
                if (reading is RunningValueReading.Value && matchesDeclaredScalarType(reading.node, type)) {
                    EvaluatedRunningValue.Value(reading.node, reading.origin)
                } else {
                    EvaluatedRunningValue.Unknown
                }
            }

            RunningValueDecision.MASKED -> {
                EvaluatedRunningValue.Masked
            }
        }

    companion object {
        val EMPTY = RunningValueRegistry(emptyList())

        internal fun isVetoed(setting: InstalledSetting): Boolean {
            val definition = setting.definition
            return definition.secret ||
                CredentialNames.matches(definition.key) ||
                definition.change.via == ChangeVia.ROTATION ||
                definition.shape.type.pattern
        }

        private fun isVetoedIdentity(
            key: String,
            identity: ReviewedSettingIdentity,
        ): Boolean =
            CredentialNames.matches(key) ||
                identity.changeVia == ChangeVia.ROTATION ||
                identity.type.pattern

        internal fun matchesDeclaredScalarType(
            value: JsonNode,
            type: SettingType,
        ): Boolean =
            when (type) {
                SettingType.INTEGER, SettingType.DURATION -> value.isIntegralNumber
                SettingType.NUMBER -> value.isNumber
                SettingType.BOOLEAN -> value.isBoolean
                SettingType.ENUM, SettingType.STRING -> value.isTextual
                SettingType.LIST_PATTERN, SettingType.MAP_PATTERN -> false
            }
    }
}
