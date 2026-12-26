package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.ConfigurationHistoryException
import co.datapipelines.application.configuration.ConfigurationState
import co.datapipelines.application.configuration.ReleasePreview
import co.datapipelines.application.configuration.ReleaseReport
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource

/** The configuration state cannot be read as one installation. The message is one of a fixed set and has no cause. */
class ConfigurationPreflightException(
    reason: String,
) : RuntimeException("The configuration state cannot be previewed ($reason). Nothing was changed.")

/**
 * Previews the shipped releases over the metadata database. It reads in one read-only transaction with one snapshot and does
 * not take the singleton lock, so it neither changes an installation nor delays one that is starting.
 */
class ConfigurationPreflight(
    dataSource: DataSource,
    private val preview: ReleasePreview,
) {
    private val jdbc = JdbcTemplate(dataSource)
    private val snapshot =
        TransactionTemplate(DataSourceTransactionManager(dataSource).apply { isEnforceReadOnly = true }).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
            isReadOnly = true
        }

    /** Throws [ConfigurationPreflightException] for a state without a report, and storage exceptions as they are. */
    fun report(): ReleaseReport =
        try {
            preview.report(requireNotNull(snapshot.execute { readState() })) ?: throw ConfigurationPreflightException("invalid_state")
        } catch (broken: ConfigurationHistoryException) {
            preview.report(broken)
        }

    private fun readState(): ConfigurationState {
        val tables = requireNotNull(jdbc.queryForObject(TABLES, Int::class.java))
        return when (tables) {
            0 -> ConfigurationState(firstRun = true)
            TABLE_COUNT -> readInstalled()
            else -> throw ConfigurationPreflightException("partial_schema")
        }
    }

    private fun readInstalled(): ConfigurationState {
        val state =
            try {
                ConfigurationStateReader(jdbc, lock = false).readState()
            } catch (
                // Whatever a decoder throws may quote the stored document.
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                throw failure.withoutStoredText()
            }
        return state ?: throw ConfigurationPreflightException("missing_singleton")
    }

    /** What the decoder says about a stored document may quote it. A storage failure is reported by class and state alone. */
    private fun RuntimeException.withoutStoredText(): RuntimeException =
        when (this) {
            is DataAccessException, is ConfigurationHistoryException -> this
            else -> ConfigurationPreflightException("unreadable_state")
        }

    private companion object {
        const val TABLE_COUNT = 6
        const val TABLES = """
            SELECT count(*) FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = 'public' AND c.relkind = 'r' AND c.relname IN (
                'system_config_settings', 'system_config_revisions', 'system_config_state',
                'system_config_commands', 'system_config_audit', 'system_config_instances')
        """
    }
}
