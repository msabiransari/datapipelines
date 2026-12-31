package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationInstance
import co.datapipelines.application.configuration.ConfigurationInstances
import co.datapipelines.application.configuration.ConfigurationState
import co.datapipelines.application.configuration.ManagedValueProvenance
import co.datapipelines.application.configuration.SettingReading
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/** Reads the committed head, the registrations of its generation and the database time as one consistent view. */
class MetadataConfigurationStatus internal constructor(
    dataSource: DataSource,
    transactions: PlatformTransactionManager,
    private val clock: (JdbcTemplate) -> OffsetDateTime,
) : ConfigurationInstances {
    constructor(dataSource: DataSource, transactions: PlatformTransactionManager) : this(dataSource, transactions, ::databaseTime)

    private val budget = ConfigurationWorkBudget(dataSource, transactions, TransactionDefinition.ISOLATION_REPEATABLE_READ, readOnly = true)

    override fun read(): ConfigurationInstances.Reading = read(servingBoot = null, provenanceKeys = emptySet())

    override fun read(
        servingBoot: UUID?,
        provenanceKeys: Set<String>,
    ): ConfigurationInstances.Reading =
        budget.run { jdbc ->
            val state = ConfigurationStateReader(jdbc, lock = false).readState()
            val list = state?.let { instances(jdbc, it) }.orEmpty()
            val provenance = provenance(jdbc, state, list, servingBoot, provenanceKeys)
            ConfigurationInstances.Reading(state, list, provenance)
        }

    private fun provenance(
        jdbc: JdbcTemplate,
        state: ConfigurationState?,
        instances: List<ConfigurationInstance>,
        servingBoot: UUID?,
        provenanceKeys: Set<String>,
    ): Map<String, ManagedValueProvenance> {
        val head =
            state
                ?.takeIf { !it.firstRun && it.generation != null && it.headRevision != null }
                ?.head
                ?.takeIf { it.id.generation == state.generation && it.id.revision == state.headRevision }
        val serving =
            if (head != null && servingBoot != null && provenanceKeys.isNotEmpty()) {
                instances
                    .filter { it.generation == head.id.generation && it.boot == servingBoot }
                    .singleOrNull()
                    ?.takeIf { !it.expired && it.sampledAt != null }
            } else {
                null
            }
        val applied = serving?.applied?.takeIf { head != null && it in 1..head.id.revision } ?: return emptyMap()
        val generation = checkNotNull(head).id.generation
        val reader = ManagedProvenanceReader(jdbc)
        return provenanceKeys
            .filter { it in head.values }
            .mapNotNull { key -> reader.read(generation, key, applied)?.let { key to it } }
            .toMap()
    }

    /** A retired row is out at once, and any other at its pruning time even while it still waits to be deleted. */
    private fun instances(
        jdbc: JdbcTemplate,
        state: ConfigurationState,
    ): List<ConfigurationInstance> {
        val now = clock(jdbc)
        return jdbc.query(
            """
            SELECT generation, boot_id, instance_id, applied_revision, attempted_revision, observations_json, health, reason_code,
                   sampled_at, expires_at
            FROM public.system_config_instances
            WHERE generation = ? AND retired_at IS NULL AND prune_at > ?
            ORDER BY instance_id, boot_id
            """.trimIndent(),
            { row, _ -> instance(row, now) },
            state.generation,
            now,
        )
    }

    private fun instance(
        row: ResultSet,
        now: OffsetDateTime,
    ): ConfigurationInstance {
        val entries: JsonNode = ConfigurationJson.read(row.getString("observations_json"))
        val sampled = row.getObject("sampled_at", OffsetDateTime::class.java)
        val failed = row.getString("health") == "failed"
        return ConfigurationInstance(
            generation = row.getObject("generation", UUID::class.java),
            boot = row.getObject("boot_id", UUID::class.java),
            label = row.getString("instance_id"),
            sampledAt = sampled?.toInstant(),
            applied = row.getObject("applied_revision", Long::class.javaObjectType),
            attempted = row.getObject("attempted_revision", Long::class.javaObjectType),
            failure = row.getString("reason_code").takeIf { failed },
            expired = now >= row.getObject("expires_at", OffsetDateTime::class.java),
            startup = entries.properties().associate { it.key to ConfigurationObservationJson.startup(it.value) },
            readings = readings(entries, ConfigurationObservationJson::reading),
            disagreement = if (failed) readings(entries, ConfigurationObservationJson::attempt) else emptyMap(),
        )
    }

    private fun readings(
        entries: JsonNode,
        of: (JsonNode) -> SettingReading?,
    ): Map<String, SettingReading> =
        entries
            .properties()
            .mapNotNull { (key, entry) -> of(entry)?.let { key to it } }
            .toMap()
}
