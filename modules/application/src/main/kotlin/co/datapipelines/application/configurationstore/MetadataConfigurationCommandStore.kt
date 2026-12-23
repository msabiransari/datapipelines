package co.datapipelines.application.configurationstore

import co.datapipelines.application.configuration.CommandEntry
import co.datapipelines.application.configuration.CommandFailure
import co.datapipelines.application.configuration.ConfigurationAuditException
import co.datapipelines.application.configuration.ConfigurationCommandStore
import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationProposal
import co.datapipelines.application.configuration.ConfigurationReading
import co.datapipelines.application.configuration.ConfigurationRevision
import co.datapipelines.application.configuration.ConfigurationState
import co.datapipelines.application.configuration.LockedCommands
import co.datapipelines.application.configuration.StoredCommand
import co.datapipelines.application.configuration.StoredHistoryEntry
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/** The command store over the restricted metadata login. Building it reads nothing. */
class MetadataConfigurationCommandStore(
    dataSource: DataSource,
    transactionManager: PlatformTransactionManager,
) : ConfigurationCommandStore {
    private val jdbc = JdbcTemplate(dataSource)
    private val writes =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
            isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
        }
    private val snapshot =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
            isReadOnly = true
        }

    override fun <T> withLockedCommands(block: (LockedCommands) -> T): T =
        requireNotNull(writes.execute { Completed(block(MetadataCommands(jdbc))) }).result

    override fun <T> read(block: (ConfigurationReading) -> T): T =
        requireNotNull(snapshot.execute { Completed(block(MetadataReading(jdbc, lock = false))) }).result

    override fun recordFailure(failure: CommandFailure) {
        writes.executeWithoutResult {
            if (failure.uncertain == null || !hasReceipt(failure)) insertFailure(failure)
        }
    }

    /**
     * Only a transaction that is over can say whether an uncertain commit stands. While it still holds the singleton this
     * throws at once, and no failure is recorded for a command that may yet turn out to be committed.
     */
    private fun hasReceipt(failure: CommandFailure): Boolean {
        val command = failure.uncertain ?: return false
        jdbc.queryForList("SELECT singleton_key FROM public.system_config_state WHERE singleton_key = 1 FOR UPDATE NOWAIT")
        return jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM public.system_config_commands WHERE request_generation = ? AND operation_id = ?)",
            Boolean::class.java,
            command.requestGeneration,
            command.operationId,
        ) == true
    }

    /**
     * Nothing on an installation that never started: the first start imports only into a store that holds no event at all. A
     * completed marker says the first import is behind it, and so does a stored release entry or revision on a copy whose
     * marker is missing or was reset. The database is classified at the insert, so a first import that has not committed is
     * invisible here and still gets its clean store.
     */
    private fun insertFailure(failure: CommandFailure) {
        jdbc.update(
            """
            INSERT INTO public.system_config_audit
                (actor, action, generation, revision, changes_json, outcome, reason_code, correlation_id)
            SELECT ?, ?, CAST(? AS uuid), CAST(? AS bigint), '[]', 'failure', ?, CAST(? AS uuid)
            WHERE EXISTS (SELECT 1 FROM public.system_config_state WHERE NOT first_run)
                OR EXISTS (SELECT 1 FROM public.system_config_revisions)
                OR EXISTS (SELECT 1 FROM public.system_config_settings)
            """.trimIndent(),
            failure.actor,
            failure.kind.wire,
            failure.target?.generation,
            failure.target?.revision,
            failure.reason,
            failure.correlationId,
        )
    }

    private data class Completed<T>(
        val result: T,
    )
}

private open class MetadataReading(
    protected val jdbc: JdbcTemplate,
    lock: Boolean,
) : ConfigurationReading {
    private val reader = ConfigurationStateReader(jdbc, lock)

    override fun readState(): ConfigurationState? = reader.readState()

    override fun readRevision(id: ConfigurationHead): ConfigurationRevision? = reader.readRevision(id)

    override fun history(
        through: ConfigurationHead,
        before: Long?,
        limit: Int,
    ): List<StoredHistoryEntry> =
        jdbc.query(
            """
            SELECT revision.revision, revision.saved_at, revision.actor, revision.action, audit.changes_json
            FROM public.system_config_revisions revision
            LEFT JOIN public.system_config_audit audit
                ON audit.generation = revision.generation AND audit.revision = revision.revision AND audit.outcome = 'success'
            WHERE revision.generation = ? AND revision.revision <= ? AND revision.revision < ?
            ORDER BY revision.revision DESC LIMIT ?
            """.trimIndent(),
            { row, _ ->
                StoredHistoryEntry(
                    ConfigurationHead(through.generation, row.getLong("revision")),
                    row.getObject("saved_at", OffsetDateTime::class.java).toInstant(),
                    row.getString("actor"),
                    row.getString("action"),
                    row.getString("changes_json")?.let(ConfigurationJson::read),
                )
            },
            through.generation,
            through.revision,
            before ?: Long.MAX_VALUE,
            limit,
        )
}

private class MetadataCommands(
    jdbc: JdbcTemplate,
) : MetadataReading(jdbc, lock = true),
    LockedCommands {
    private val writer = ConfigurationRevisionWriter(jdbc)

    /**
     * The receipt with the accepted number kinds. JSONB respelled them in the stored request; the immutable result revision
     * kept them, whatever the head has become since.
     */
    override fun findCommand(
        requestGeneration: UUID,
        operationId: UUID,
    ): StoredCommand? =
        jdbc
            .query(
                """
                SELECT command.actor, command.action, command.command_json, command.result_generation, command.result_revision,
                       command.receipt_json, revision.values_json, revision.exact_numbers_json
                FROM public.system_config_commands command
                JOIN public.system_config_revisions revision
                    ON revision.generation = command.result_generation AND revision.revision = command.result_revision
                WHERE command.request_generation = ? AND command.operation_id = ?
                """.trimIndent(),
                { row, _ -> command(row) },
                requestGeneration,
                operationId,
            ).singleOrNull()

    private fun command(row: ResultSet): StoredCommand {
        val exactNumbers = ConfigurationJson.read(row.getString("exact_numbers_json")).path("values")
        val accepted = ConfigurationJson.values(ConfigurationJson.readDocument(row.getString("values_json"), exactNumbers))
        return StoredCommand(
            row.getString("actor"),
            row.getString("action"),
            ConfigurationProposal.withAcceptedKinds(ConfigurationJson.read(row.getString("command_json")), accepted),
            ConfigurationHead(row.getObject("result_generation", UUID::class.java), row.getLong("result_revision")),
            ConfigurationJson.read(row.getString("receipt_json")),
        )
    }

    override fun commit(
        target: ConfigurationRevision,
        entry: CommandEntry,
    ) {
        writer.requireCompleteValues(target)
        writer.appendRevision(target, entry.actor, entry.kind.wire, parent = entry.base)
        appendCommand(target.id, entry)
        audited { writer.appendAudit(target.id, entry.actor, entry.kind.wire, json(entry.changes), entry.correlationId) }
        moveHead(target.id, entry.base)
    }

    private fun appendCommand(
        result: ConfigurationHead,
        entry: CommandEntry,
    ) {
        jdbc.update(
            """
            INSERT INTO public.system_config_commands
                (request_generation, operation_id, base_revision, actor, action, command_json,
                 result_generation, result_revision, receipt_json)
            VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, CAST(? AS jsonb))
            """.trimIndent(),
            entry.base.generation,
            entry.operationId,
            entry.base.revision,
            entry.actor,
            entry.kind.wire,
            json(entry.command),
            result.generation,
            result.revision,
            json(entry.receipt),
        )
    }

    private fun moveHead(
        target: ConfigurationHead,
        base: ConfigurationHead,
    ) {
        check(
            jdbc.update(
                """
                UPDATE public.system_config_state SET generation = ?, head_revision = ?
                WHERE singleton_key = 1 AND NOT first_run AND generation = ? AND head_revision = ?
                """.trimIndent(),
                target.generation,
                target.revision,
                base.generation,
                base.revision,
            ) == 1,
        ) { "configuration_head_changed" }
    }

    private inline fun audited(insert: () -> Unit) =
        try {
            insert()
        } catch (failure: DataAccessException) {
            throw ConfigurationAuditException(failure)
        }

    private fun json(document: JsonNode): String = ConfigurationJson.write(document)
}
