package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationBoot
import co.datapipelines.application.configuration.ConfigurationFailure
import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationObservations
import co.datapipelines.application.configuration.ObservationOutcome
import co.datapipelines.application.configuration.ObservationOutcome.GENERATION_CHANGED
import co.datapipelines.application.configuration.ObservationOutcome.NOT_REGISTERED
import co.datapipelines.application.configuration.ObservationOutcome.RECORDED
import co.datapipelines.application.configuration.SettingReading
import co.datapipelines.application.configuration.StartupInput
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/**
 * The reports of this process over the restricted metadata login. Every write first takes the lock of the singleton, so it is
 * serialized with each save, upgrade and rotation, and then takes its one time from the database.
 */
class MetadataConfigurationObservations internal constructor(
    dataSource: DataSource,
    transactions: PlatformTransactionManager,
    private val process: ConfigurationProcess,
    private val timings: ConfigurationTimings,
    private val clock: (JdbcTemplate) -> OffsetDateTime,
) : ConfigurationObservations {
    constructor(
        dataSource: DataSource,
        transactions: PlatformTransactionManager,
        process: ConfigurationProcess,
        timings: ConfigurationTimings,
    ) : this(dataSource, transactions, process, timings, ::databaseTime)

    private val budget = ConfigurationWorkBudget(dataSource, transactions)

    override fun register(
        boot: ConfigurationBoot,
        startup: Map<String, StartupInput>,
    ): ObservationOutcome =
        locked(boot.generation) { jdbc ->
            val now = clock(jdbc)
            jdbc.update(
                """
                INSERT INTO public.system_config_instances
                    (generation, boot_id, instance_id, build_id, report_sequence, observations_json, health, reason_code,
                     observed_at, expires_at, prune_at)
                VALUES (?, ?, ?, ?, 1, CAST(? AS jsonb), 'unknown', 'no_sample', ?, ?, ?)
                """.trimIndent(),
                boot.generation,
                boot.id,
                process.instance,
                process.build,
                ConfigurationObservationJson.registered(startup),
                now,
                now.plus(timings.expiry),
                now.plus(timings.expiry).plus(timings.retention),
            )
            RECORDED
        }

    override fun report(
        boot: ConfigurationBoot,
        sequence: Long,
        applied: ConfigurationHead,
        sample: () -> Map<String, SettingReading>?,
    ): ObservationOutcome =
        locked(boot.generation) { jdbc ->
            val readings = sample() ?: return@locked ObservationOutcome.UNREADABLE
            val stored = observations(jdbc, boot) ?: return@locked NOT_REGISTERED
            val now = clock(jdbc)
            if (readings.values.any { it.result == SettingReading.Result.MISMATCH }) {
                val document = ConfigurationObservationJson.attempted(stored, readings)
                return@locked failed(jdbc, boot, sequence, applied, ConfigurationFailure.READBACK_MISMATCH, document, now)
            }
            updated(
                jdbc.update(
                    """
                    UPDATE public.system_config_instances
                    SET report_sequence = ?, applied_revision = ?, attempted_revision = ?, observations_json = CAST(? AS jsonb),
                        health = 'applied', reason_code = NULL, observed_at = ?, sampled_at = ?, attempted_at = ?, expires_at = ?, prune_at = ?
                    WHERE $LIVE
                    """.trimIndent(),
                    sequence,
                    applied.revision,
                    applied.revision,
                    ConfigurationObservationJson.sampled(stored, readings),
                    now,
                    now,
                    now,
                    now.plus(timings.expiry),
                    now.plus(timings.expiry).plus(timings.retention),
                    boot.generation,
                    boot.id,
                    sequence,
                    now,
                ),
            )
        }

    override fun attempt(
        boot: ConfigurationBoot,
        sequence: Long,
        attempted: ConfigurationHead,
        failure: ConfigurationFailure,
    ): ObservationOutcome =
        locked(boot.generation) { jdbc ->
            val stored = observations(jdbc, boot) ?: return@locked NOT_REGISTERED
            failed(jdbc, boot, sequence, attempted, failure, ConfigurationObservationJson.attempted(stored), clock(jdbc))
        }

    /** The one write of every failed attempt. It leaves the applied revision, the time of the last good reading and both deadlines. */
    @Suppress("LongParameterList") // one parameter per part of the written row
    private fun failed(
        jdbc: JdbcTemplate,
        boot: ConfigurationBoot,
        sequence: Long,
        attempted: ConfigurationHead,
        failure: ConfigurationFailure,
        document: String,
        now: OffsetDateTime,
    ): ObservationOutcome =
        updated(
            jdbc.update(
                """
                UPDATE public.system_config_instances
                SET report_sequence = ?, attempted_revision = ?, observations_json = CAST(? AS jsonb), health = 'failed',
                    reason_code = ?, observed_at = ?, attempted_at = ?
                WHERE $LIVE
                """.trimIndent(),
                sequence,
                attempted.revision,
                document,
                failure.wire,
                now,
                now,
                boot.generation,
                boot.id,
                sequence,
                now,
            ),
        )

    override fun retire(
        boot: ConfigurationBoot,
        sequence: Long,
    ): ObservationOutcome =
        locked(boot.generation) { jdbc ->
            val now = clock(jdbc)
            updated(
                jdbc.update(
                    """
                    UPDATE public.system_config_instances
                    SET report_sequence = ?, observed_at = ?, retired_at = ?, prune_at = ?
                    WHERE $LIVE
                    """.trimIndent(),
                    sequence,
                    now,
                    now,
                    now.plus(timings.retention),
                    boot.generation,
                    boot.id,
                    sequence,
                    now,
                ),
            )
        }

    /** The predicate is judged again on each row once it is locked, so a row that was renewed in time stays. */
    override fun prune(generation: UUID): Int {
        var deleted = 0
        locked(generation) { jdbc ->
            deleted = jdbc.update("DELETE FROM public.system_config_instances WHERE prune_at <= ?", clock(jdbc))
            RECORDED
        }
        return deleted
    }

    private fun locked(
        generation: UUID,
        write: (JdbcTemplate) -> ObservationOutcome,
    ): ObservationOutcome =
        budget.run { jdbc ->
            val installed =
                jdbc
                    .query(
                        "SELECT generation FROM public.system_config_state WHERE singleton_key = 1 AND NOT first_run FOR UPDATE",
                    ) { row, _ -> row.getObject("generation", UUID::class.java) }
                    .singleOrNull()
            if (installed == generation) write(jdbc) else GENERATION_CHANGED
        }

    private fun observations(
        jdbc: JdbcTemplate,
        boot: ConfigurationBoot,
    ): String? =
        jdbc
            .query(
                """
                SELECT observations_json FROM public.system_config_instances
                WHERE generation = ? AND boot_id = ? AND retired_at IS NULL FOR UPDATE
                """.trimIndent(),
                { row, _ -> row.getString("observations_json") },
                boot.generation,
                boot.id,
            ).singleOrNull()

    private fun updated(rows: Int): ObservationOutcome = if (rows == 1) RECORDED else NOT_REGISTERED

    private companion object {
        /** Only a later report of the same live registration. One past its pruning time is gone, deleted or not. */
        const val LIVE = "generation = ? AND boot_id = ? AND retired_at IS NULL AND report_sequence < ? AND prune_at > ?"
    }
}

/** The time of this statement on the metadata primary, after every wait before it. */
internal fun databaseTime(jdbc: JdbcTemplate): OffsetDateTime =
    requireNotNull(jdbc.queryForObject("SELECT statement_timestamp()", OffsetDateTime::class.java))
