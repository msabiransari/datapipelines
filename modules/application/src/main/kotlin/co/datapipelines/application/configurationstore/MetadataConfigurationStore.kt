package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationRevision
import co.datapipelines.application.configuration.ConfigurationState
import co.datapipelines.application.configuration.ConfigurationStore
import co.datapipelines.application.configuration.LockedConfiguration
import co.datapipelines.application.configuration.SettingDefinition
import co.datapipelines.application.configuration.SettingOwner
import co.datapipelines.application.configuration.SettingRelease
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/** The server startup store over the restricted metadata login. */
class MetadataConfigurationStore(
    dataSource: DataSource,
    transactionManager: PlatformTransactionManager,
) : ConfigurationStore {
    private val jdbc = JdbcTemplate(dataSource)
    private val transactions =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
            isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
        }

    override fun <T> withLockedState(block: (LockedConfiguration) -> T): T =
        requireNotNull(transactions.execute { CompletedTransaction(block(LockedMetadataConfiguration(jdbc))) }).result

    private data class CompletedTransaction<T>(
        val result: T,
    )
}

/** Transaction-scoped time from the metadata primary. */
fun metadataConfigurationTime(dataSource: DataSource): Instant =
    requireNotNull(JdbcTemplate(dataSource).queryForObject("SELECT CURRENT_TIMESTAMP", OffsetDateTime::class.java)).toInstant()

private class LockedMetadataConfiguration(
    private val jdbc: JdbcTemplate,
) : LockedConfiguration {
    private val marker =
        jdbc
            .query(
                """
                SELECT first_run, generation, head_revision, initialized_at
                FROM public.system_config_state WHERE singleton_key = 1 FOR UPDATE
                """.trimIndent(),
            ) { row, _ ->
                ConfigurationState(
                    firstRun = row.getBoolean("first_run"),
                    generation = row.getObject("generation", UUID::class.java),
                    headRevision = row.getObject("head_revision", Long::class.javaObjectType),
                    initializedAt = row.getObject("initialized_at", OffsetDateTime::class.java)?.toInstant(),
                )
            }.singleOrNull()

    override fun readState(): ConfigurationState? {
        val state = marker ?: return null
        val head =
            if (state.generation != null && state.headRevision != null) {
                readRevision(ConfigurationHead(state.generation, state.headRevision))
            } else {
                null
            }
        return state.copy(hasHistory = head != null || hasHistory(), head = head)
    }

    override fun readRevision(id: ConfigurationHead): ConfigurationRevision? =
        jdbc
            .query(
                """
                SELECT saved_at, minimum_reader_version, versions_json, values_json, origins_json, exact_numbers_json
                FROM public.system_config_revisions WHERE generation = ? AND revision = ?
                """.trimIndent(),
                { row, _ -> revision(row, id) },
                id.generation,
                id.revision,
            ).singleOrNull()

    private fun revision(
        row: ResultSet,
        id: ConfigurationHead,
    ): ConfigurationRevision {
        val versionsJson = row.getString("versions_json")
        val catalog = ConfigurationReleaseJson.decode(releases(versionsJson), ConfigurationJson.versions(versionsJson))
        val exactNumbers = ConfigurationJson.read(row.getString("exact_numbers_json"))
        val values = ConfigurationJson.values(ConfigurationJson.readDocument(row.getString("values_json"), exactNumbers.path("values")))
        val origins =
            ConfigurationJson.origins(ConfigurationJson.readDocument(row.getString("origins_json"), exactNumbers.path("origins")))
        val managed = catalog.settings.map { it.definition }.filter { it.change.owner == SettingOwner.DATABASE }
        val keys = managed.mapTo(mutableSetOf()) { it.key }
        require(values.keys.all { it in keys } && origins.keys.all { it in keys }) { "unknown_managed_value" }
        val historicalAliases =
            catalog.releases.groupBy(SettingRelease::key).mapValues { (_, steps) ->
                steps.flatMap { it.definition?.aliases.orEmpty() }.toSet()
            }
        require(origins.all { (key, origin) -> origin.alias?.let { it in historicalAliases.getValue(key) } != false })
        return ConfigurationRevision(
            id,
            row.getObject("saved_at", OffsetDateTime::class.java).toInstant(),
            catalog,
            values,
            origins,
            row.getInt("minimum_reader_version"),
        )
    }

    private fun releases(versionsJson: String): List<StoredSettingRelease> =
        jdbc.query(
            """
            SELECT history.key, history.version, history.policy, history.release_json, history.descriptor_json, history.exact_numbers_json
            FROM public.system_config_settings history
            JOIN jsonb_each_text(CAST(? AS jsonb)) version ON history.key = version.key AND history.version <= CAST(version.value AS int)
            ORDER BY history.key, history.version
            """.trimIndent(),
            { row, _ ->
                StoredSettingRelease(
                    row.getString("key"),
                    row.getInt("version"),
                    row.getString("policy"),
                    row.getString("release_json"),
                    row.getString("descriptor_json"),
                    ConfigurationJson.read(row.getString("exact_numbers_json")),
                )
            },
            versionsJson,
        )

    private fun hasHistory(): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS (SELECT 1 FROM public.system_config_settings)
                OR EXISTS (SELECT 1 FROM public.system_config_revisions)
                OR EXISTS (SELECT 1 FROM public.system_config_audit)
            """.trimIndent(),
            Boolean::class.java,
        ) == true

    override fun append(target: ConfigurationRevision) {
        check(marker?.firstRun == true && target.id.revision == FIRST_REVISION) { "startup_store_requires_first_import" }
        val catalog = target.catalog
        val values = target.values
        val origins = target.origins
        val keys =
            catalog.settings
                .filter { it.definition.change.owner == SettingOwner.DATABASE }
                .map { it.definition.key }
                .toSet()
        require(values.keys == keys && origins.keys == keys) { "incomplete_managed_import" }
        appendReleases(target)
        appendRevision(target)
        jdbc.update(
            """
            INSERT INTO public.system_config_audit (actor, action, generation, revision, changes_json, outcome, correlation_id)
            VALUES ('system:import', 'import', ?, ?, CAST(? AS jsonb), 'success', ?)
            """.trimIndent(),
            target.id.generation,
            target.id.revision,
            importChanges(target),
            target.id.generation,
        )
        check(
            jdbc.update(
                """
                UPDATE public.system_config_state SET first_run = FALSE, generation = ?, head_revision = ?, initialized_at = ?
                WHERE singleton_key = 1 AND first_run
                """.trimIndent(),
                target.id.generation,
                target.id.revision,
                target.savedAt.atOffset(ZoneOffset.UTC),
            ) == 1,
        ) { "initialization_marker_changed" }
    }

    private fun importChanges(target: ConfigurationRevision): String {
        val values = target.values
        val changes =
            target.catalog.settings.sortedBy { it.definition.key }.map { installed ->
                val key = installed.definition.key
                val managed = key in values
                val after = linkedMapOf<String, Any?>("version" to installed.latest.version)
                if (managed) after["value"] = values[key]
                mapOf("key" to key, "action" to if (managed) "both" else "define", "before" to null, "after" to after)
            }
        return ConfigurationJson.write(changes)
    }

    private fun appendReleases(target: ConfigurationRevision) {
        val definitions = mutableMapOf<String, SettingDefinition>()
        val releases = target.catalog.releases.sortedWith(compareBy({ it.key }, { it.version }))
        val args =
            releases.map { release ->
                release.definition?.let { definitions[release.key] = it }
                val entry = ConfigurationReleaseJson.encode(release)
                val descriptor = ConfigurationReleaseJson.definition(definitions.getValue(release.key))
                arrayOf<Any>(
                    release.key,
                    release.version,
                    release.policy.wire,
                    ConfigurationJson.write(entry),
                    ConfigurationJson.write(descriptor),
                    ConfigurationJson.write(ConfigurationJson.exactNumbers("release" to entry, "descriptor" to descriptor)),
                )
            }
        jdbc.batchUpdate(
            """
            INSERT INTO public.system_config_settings (key, version, policy, release_json, descriptor_json, exact_numbers_json)
            VALUES (?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb))
            """.trimIndent(),
            args,
        )
    }

    private fun appendRevision(target: ConfigurationRevision) {
        val versions = target.catalog.settings.associate { it.definition.key to it.latest.version }
        val values = ConfigurationJson.valueDocument(target.values)
        val origins = ConfigurationJson.origins(target.origins)
        jdbc.update(
            """
            INSERT INTO public.system_config_revisions
                (generation, revision, versions_json, minimum_reader_version, values_json, origins_json, exact_numbers_json,
                 actor, action, saved_at)
            VALUES (?, ?, CAST(? AS jsonb), ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), 'system:import', 'import', ?)
            """.trimIndent(),
            target.id.generation,
            target.id.revision,
            ConfigurationJson.write(versions),
            target.minimumReaderVersion,
            ConfigurationJson.write(values),
            ConfigurationJson.write(origins),
            ConfigurationJson.write(ConfigurationJson.exactNumbers("values" to values, "origins" to origins)),
            target.savedAt.atOffset(ZoneOffset.UTC),
        )
    }

    private companion object {
        const val FIRST_REVISION = 1L
    }
}
