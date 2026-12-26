package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationRevision
import co.datapipelines.application.configuration.SettingOwner
import org.springframework.jdbc.core.JdbcTemplate
import java.time.ZoneOffset
import java.util.UUID

/** Appends the revision and success audit rows of every writer, inside the transaction that holds the singleton. */
internal class ConfigurationRevisionWriter(
    private val jdbc: JdbcTemplate,
) {
    fun requireCompleteValues(target: ConfigurationRevision) {
        val keys =
            target.catalog.settings
                .filter { it.definition.change.owner == SettingOwner.DATABASE }
                .mapTo(mutableSetOf()) { it.definition.key }
        require(target.values.keys == keys && target.origins.keys == keys) { "incomplete_managed_values" }
    }

    fun appendAudit(
        id: ConfigurationHead,
        actor: String,
        action: String,
        changes: String,
        correlation: UUID,
    ) {
        jdbc.update(
            """
            INSERT INTO public.system_config_audit (actor, action, generation, revision, changes_json, outcome, correlation_id)
            VALUES (?, ?, ?, ?, CAST(? AS jsonb), 'success', ?)
            """.trimIndent(),
            actor,
            action,
            id.generation,
            id.revision,
            changes,
            correlation,
        )
    }

    fun appendRevision(
        target: ConfigurationRevision,
        actor: String,
        action: String,
        parent: ConfigurationHead? = null,
    ) {
        val versions = target.catalog.settings.associate { it.definition.key to it.latest.version }
        val values = ConfigurationJson.valueDocument(target.values)
        val origins = ConfigurationJson.origins(target.origins)
        jdbc.update(
            """
            INSERT INTO public.system_config_revisions
                (generation, revision, versions_json, minimum_reader_version, values_json, origins_json, exact_numbers_json,
                 parent_generation, parent_revision, actor, action, saved_at)
            VALUES (?, ?, CAST(? AS jsonb), ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?, ?, ?)
            """.trimIndent(),
            target.id.generation,
            target.id.revision,
            ConfigurationJson.write(versions),
            target.minimumReaderVersion,
            ConfigurationJson.write(values),
            ConfigurationJson.write(origins),
            ConfigurationJson.write(ConfigurationJson.exactNumbers("values" to values, "origins" to origins)),
            parent?.generation,
            parent?.revision,
            actor,
            action,
            target.savedAt.atOffset(ZoneOffset.UTC),
        )
    }
}
