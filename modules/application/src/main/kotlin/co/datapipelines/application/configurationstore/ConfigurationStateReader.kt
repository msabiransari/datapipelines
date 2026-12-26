package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationHistoryException
import co.datapipelines.application.configuration.ConfigurationRevision
import co.datapipelines.application.configuration.ConfigurationState
import co.datapipelines.application.configuration.ConfigurationStructureException
import co.datapipelines.application.configuration.SettingOwner
import co.datapipelines.application.configuration.SettingRelease
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID

/**
 * One coherent view of the configuration tables inside the caller's transaction. With [lock] it holds the singleton for the
 * writers. Without it the transaction's own snapshot must keep the view coherent.
 */
internal class ConfigurationStateReader(
    private val jdbc: JdbcTemplate,
    lock: Boolean,
) {
    val marker: ConfigurationState? =
        jdbc
            .query(
                """
                SELECT first_run, generation, head_revision, initialized_at
                FROM public.system_config_state WHERE singleton_key = 1 ${if (lock) "FOR UPDATE" else ""}
                """.trimIndent(),
            ) { row, _ ->
                ConfigurationState(
                    firstRun = row.getBoolean("first_run"),
                    generation = row.getObject("generation", UUID::class.java),
                    headRevision = row.getObject("head_revision", Long::class.javaObjectType),
                    initializedAt = row.getObject("initialized_at", OffsetDateTime::class.java)?.toInstant(),
                )
            }.singleOrNull()

    fun readState(): ConfigurationState? {
        val state = marker ?: return null
        val head =
            if (state.generation != null && state.headRevision != null) {
                readRevision(ConfigurationHead(state.generation, state.headRevision))
            } else {
                null
            }
        return state.copy(hasHistory = head != null || hasHistory(), head = head)
    }

    fun readRevision(id: ConfigurationHead): ConfigurationRevision? =
        jdbc
            .query(
                """
                SELECT saved_at, minimum_reader_version, versions_json, values_json, origins_json, exact_numbers_json
                FROM public.system_config_revisions WHERE generation = ? AND revision = ?
                """.trimIndent(),
                { row, _ -> structural { revision(row, id) } },
                id.generation,
                id.revision,
            ).singleOrNull()

    /**
     * A complete row that does not decode proves damage, which a failed query does not. The refusal keeps a typed history fault
     * and otherwise carries nothing of the row.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun <T> structural(decode: () -> T): T =
        try {
            decode()
        } catch (failure: DataAccessException) {
            throw failure
        } catch (failure: ConfigurationHistoryException) {
            throw failure
        } catch (failure: RuntimeException) {
            throw ConfigurationStructureException()
        }

    private fun revision(
        row: ResultSet,
        id: ConfigurationHead,
    ): ConfigurationRevision {
        val versionsJson = row.getString("versions_json")
        // Decoded before the query below hands the same text to PostgreSQL, where a bad version would look like a failed query.
        val versions = ConfigurationJson.versions(versionsJson)
        val catalog = ConfigurationReleaseJson.decode(releases(versionsJson), versions)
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
}
