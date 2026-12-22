package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationRevision
import co.datapipelines.application.configuration.ConfigurationState
import co.datapipelines.application.configuration.ConfigurationStore
import co.datapipelines.application.configuration.ConfigurationUpgrade
import co.datapipelines.application.configuration.InstalledStep
import co.datapipelines.application.configuration.LockedConfiguration
import co.datapipelines.application.configuration.SettingDefinition
import co.datapipelines.application.configuration.SettingOwner
import co.datapipelines.application.configuration.SettingPolicy
import co.datapipelines.application.configuration.SettingRelease
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configuration.canonicalReleaseEntry
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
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
    private val reader = ConfigurationStateReader(jdbc, lock = true)

    override fun readState(): ConfigurationState? = reader.readState()

    override fun readRevision(id: ConfigurationHead): ConfigurationRevision? = reader.readRevision(id)

    override fun append(target: ConfigurationRevision) {
        check(reader.marker?.firstRun == true && target.id.revision == FIRST_REVISION) { "startup_store_requires_first_import" }
        requireCompleteValues(target)
        appendReleases(target.catalog) { true }
        appendRevision(target, SYSTEM_IMPORT, IMPORT)
        appendAudit(target.id, SYSTEM_IMPORT, IMPORT, importChanges(target), target.id.generation)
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

    override fun install(upgrade: ConfigurationUpgrade) {
        val target = upgrade.target
        val head = target.id.copy(revision = target.id.revision - 1)
        check(reader.marker?.let { !it.firstRun && it.generation == head.generation && it.headRevision == head.revision } == true) {
            "upgrade_requires_the_current_head"
        }
        requireCompleteValues(target)
        val pending = upgrade.steps.mapTo(mutableSetOf()) { it.key to it.version }
        appendReleases(target.catalog) { (it.key to it.version) in pending }
        appendRevision(target, SYSTEM_UPGRADE, UPGRADE, parent = head)
        appendAudit(target.id, SYSTEM_UPGRADE, UPGRADE, ConfigurationJson.write(upgradeChanges(upgrade)), UUID.randomUUID())
        check(
            jdbc.update(
                """
                UPDATE public.system_config_state SET head_revision = ?
                WHERE singleton_key = 1 AND NOT first_run AND generation = ? AND head_revision = ?
                """.trimIndent(),
                target.id.revision,
                head.generation,
                head.revision,
            ) == 1,
        ) { "configuration_head_changed" }
    }

    private fun requireCompleteValues(target: ConfigurationRevision) {
        val keys =
            target.catalog.settings
                .filter { it.definition.change.owner == SettingOwner.DATABASE }
                .mapTo(mutableSetOf()) { it.definition.key }
        require(target.values.keys == keys && target.origins.keys == keys) { "incomplete_managed_values" }
    }

    private fun appendAudit(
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

    /** One element for each installed step, so a release that changed one key several times keeps every version and policy. */
    private fun upgradeChanges(upgrade: ConfigurationUpgrade): List<Map<String, Any?>> =
        upgrade.steps.map { step ->
            mapOf(
                "key" to step.key,
                "action" to
                    when (step.policy) {
                        SettingPolicy.DEFINITION_ONLY -> "define"
                        SettingPolicy.VALUE_ONLY -> "set"
                        SettingPolicy.BOTH -> "both"
                    },
                "before" to step.before?.let(::side),
                "after" to side(requireNotNull(step.after) { "refused_upgrade_step" }),
                "policy" to step.policy.wire,
                "release_identity" to upgrade.releaseIdentity,
            )
        }

    private fun side(step: InstalledStep): Map<String, Any?> =
        if (step.managed) mapOf("version" to step.version, "value" to step.value) else mapOf("version" to step.version)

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

    /** Stores what each release wrote beside the descriptor it resolves to. Both writers use this one form. */
    private fun appendReleases(
        catalog: SettingsCatalog,
        include: (SettingRelease) -> Boolean,
    ) {
        val definitions = mutableMapOf<String, SettingDefinition>()
        val args =
            catalog.releases.sortedWith(compareBy({ it.key }, { it.version })).mapNotNull { release ->
                release.definition?.let { definitions[release.key] = it }
                val descriptor = ConfigurationReleaseJson.definition(definitions.getValue(release.key))
                val exactNumbers = ConfigurationJson.exactNumbers("release" to release.authored, "descriptor" to descriptor)
                arrayOf<Any>(
                    release.key,
                    release.version,
                    release.policy.wire,
                    canonicalReleaseEntry(release.authored),
                    ConfigurationJson.write(descriptor),
                    ConfigurationJson.write(exactNumbers),
                ).takeIf { include(release) }
            }
        jdbc.batchUpdate(
            """
            INSERT INTO public.system_config_settings (key, version, policy, release_json, descriptor_json, exact_numbers_json)
            VALUES (?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb))
            """.trimIndent(),
            args,
        )
    }

    private fun appendRevision(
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

    private companion object {
        const val FIRST_REVISION = 1L
        const val SYSTEM_IMPORT = "system:import"
        const val SYSTEM_UPGRADE = "system:upgrade"
        const val IMPORT = "import"
        const val UPGRADE = "upgrade"
    }
}
