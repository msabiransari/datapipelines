package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationInstance
import co.datapipelines.application.configuration.ConfigurationInstances
import co.datapipelines.application.configuration.ConfigurationState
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

    override fun read(): ConfigurationInstances.Reading =
        budget.run { jdbc ->
            val state = ConfigurationStateReader(jdbc, lock = false).readState()
            ConfigurationInstances.Reading(state, state?.let { instances(jdbc, it) }.orEmpty())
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
                   sampled_at, attempted_at, expires_at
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
        val attempted = row.getObject("attempted_at", OffsetDateTime::class.java)
        val failed = row.getString("health") == "failed" && attempted != null && (sampled == null || attempted > sampled)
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
            readings =
                entries
                    .properties()
                    .mapNotNull { (key, entry) -> ConfigurationObservationJson.reading(entry)?.let { key to it } }
                    .toMap(),
        )
    }
}
