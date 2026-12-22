package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.DUPLICATE_KEY
import co.datapipelines.application.configuration.ConfigurationReason.EMPTY_BATCH
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.KEY_ABSENT_AT_REVISION
import co.datapipelines.application.configuration.ConfigurationReason.NO_CHANGE
import co.datapipelines.application.configuration.ConfigurationReason.READ_ONLY
import co.datapipelines.application.configuration.ConfigurationReason.REVISION_MISSING
import co.datapipelines.application.configuration.ConfigurationReason.UNKNOWN_KEY
import com.fasterxml.jackson.databind.JsonNode
import java.time.Instant

internal class ConfigurationCandidate(
    private val now: () -> Instant,
) {
    fun evaluate(
        head: ConfigurationRevision,
        edits: List<ConfigurationEdit>,
        readRevision: (ConfigurationHead) -> ConfigurationRevision?,
        eligible: (SettingDefinition) -> Boolean = EDITABLE,
    ): ConfigurationOutcome {
        val catalog = head.installedCatalog
        batchProblem(edits)?.let { return it }
        val before = head.values
        val values = before.toMutableMap()
        val origins = head.origins
        for (edit in edits) {
            eligibility(catalog.find(edit.key)?.definition, eligible)?.let { return it }
            when (val resolved = resolve(edit, head.id, origins, readRevision)) {
                is ProposedValue.Value -> values[edit.key] = resolved.value
                is ProposedValue.Refused -> return ConfigurationOutcome.Refused(resolved.reason, edit.key)
            }
        }
        return changed(head, before, values)
    }

    private fun batchProblem(edits: List<ConfigurationEdit>): ConfigurationOutcome.Refused? =
        when {
            edits.isEmpty() -> ConfigurationOutcome.Refused(EMPTY_BATCH)
            edits.map { it.key }.toSet().size != edits.size -> ConfigurationOutcome.Refused(DUPLICATE_KEY)
            else -> null
        }

    private fun eligibility(
        definition: SettingDefinition?,
        eligible: (SettingDefinition) -> Boolean,
    ): ConfigurationOutcome.Refused? =
        when {
            definition == null -> ConfigurationOutcome.Refused(UNKNOWN_KEY)
            !eligible(definition) -> ConfigurationOutcome.Refused(READ_ONLY, definition.key)
            else -> null
        }

    private fun resolve(
        edit: ConfigurationEdit,
        head: ConfigurationHead,
        origins: Map<String, ConfigurationOrigin>,
        readRevision: (ConfigurationHead) -> ConfigurationRevision?,
    ): ProposedValue =
        when (edit) {
            is ConfigurationEdit.Set -> ProposedValue.Value(edit.value)
            is ConfigurationEdit.Reset -> ProposedValue.Value(origins.getValue(edit.key).value)
            is ConfigurationEdit.Restore -> restore(head.copy(revision = edit.fromRevision), edit.key, readRevision)
        }

    private fun restore(
        id: ConfigurationHead,
        key: String,
        readRevision: (ConfigurationHead) -> ConfigurationRevision?,
    ): ProposedValue {
        if (id.revision <= 0) return ProposedValue.Refused(INVALID_VALUE)
        val past = readRevision(id) ?: return ProposedValue.Refused(REVISION_MISSING)
        if (past.id != id) return ProposedValue.Refused(INVALID_STATE)
        val values = past.values
        return if (key !in values) ProposedValue.Refused(KEY_ABSENT_AT_REVISION) else ProposedValue.Value(values[key])
    }

    private fun changed(
        head: ConfigurationRevision,
        before: Map<String, JsonNode?>,
        after: Map<String, JsonNode?>,
    ): ConfigurationOutcome =
        when {
            before == after -> {
                ConfigurationOutcome.Refused(NO_CHANGE)
            }

            head.id.revision == Long.MAX_VALUE -> {
                ConfigurationOutcome.Refused(INVALID_STATE)
            }

            else -> {
                ConfigurationOutcome.Preview(
                    ConfigurationRevision(
                        id = head.id.copy(revision = head.id.revision + 1),
                        savedAt = now(),
                        catalog = head.installedCatalog,
                        values = after,
                        origins = head.origins,
                        minimumReaderVersion = head.minimumReaderVersion,
                    ),
                )
            }
        }

    companion object {
        /** What a session may change. */
        val EDITABLE: (SettingDefinition) -> Boolean = { it.managed && it.uiEditable }

        /** What the host may repair, which includes a managed setting whose control is suspended. */
        val REPAIRABLE: (SettingDefinition) -> Boolean = { it.managed && !it.secret }
    }

    private sealed interface ProposedValue {
        class Value(
            val value: JsonNode?,
        ) : ProposedValue

        class Refused(
            val reason: ConfigurationReason,
        ) : ProposedValue
    }
}
