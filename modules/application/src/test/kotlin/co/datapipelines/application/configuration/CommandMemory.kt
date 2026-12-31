package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import java.util.UUID

/**
 * The rules of the two store ports without a database: one writer at a time, all or nothing, and no failure event before the
 * first start. What only PostgreSQL can show is in [ConfigurationStoreIntegrationTest].
 */
internal class CommandMemory :
    CommandRows,
    ConfigurationStore,
    ConfigurationCommandStore {
    private var stored = Stored()

    override fun startupStore(): ConfigurationStore = this

    override fun commandStore(): ConfigurationCommandStore = this

    override fun <T> withLockedState(block: (LockedConfiguration) -> T): T = changing { block(Startup()) }

    override fun <T> withLockedCommands(block: (LockedCommands) -> T): T = changing { block(Commands()) }

    override fun <T> read(block: (ConfigurationReading) -> T): T {
        val before = stored
        return block(Reading()).also { check(stored === before) { "a read changed the store" } }
    }

    private fun <T> changing(block: () -> T): T {
        val before = stored
        var done = false
        try {
            return block().also { done = true }
        } finally {
            if (!done) stored = before
        }
    }

    override fun recordFailure(failure: CommandFailure) {
        if (stored.head == null || failure.uncertain in stored.commands) return
        val target = failure.target?.revision?.toString()
        val event = listOf(failure.actor, failure.reason, target, "[]", failure.correlationId.toString())
        stored = stored.copy(failures = stored.failures + listOf(listOf(failure.kind.wire) + event))
    }

    override fun head(): ConfigurationHead = checkNotNull(stored.head)

    override fun durable(): List<String> =
        listOf("${stored.singleton} ${stored.head}") + stored.revisions.values.map(Row::text) +
            stored.commands.map { (id, row) -> "$id ${row.actor} ${row.kind} ${row.command} ${row.result} ${row.receipt}" }

    override fun failures(): List<List<String?>> = stored.failures

    override fun counts(): List<Int> = listOf(stored.revisions.size, stored.commands.size, stored.revisions.size)

    /** Replaces a stored revision, as only a damaged database would. */
    fun damage(
        revision: Long = head().revision,
        change: (ConfigurationRevision) -> ConfigurationRevision,
    ) {
        val row = stored.revisions.getValue(head().copy(revision = revision))
        stored = stored.with(row.copy(target = change(row.target)))
    }

    fun loseSingleton() {
        stored = stored.copy(singleton = false)
    }

    private fun write(
        target: ConfigurationRevision,
        actor: String,
        action: String,
        changes: JsonNode = JsonNodeFactory.instance.arrayNode(),
    ) {
        check(target.id !in stored.revisions)
        stored = stored.with(Row(target, actor, action, changes)).copy(head = target.id)
    }

    /** A revision row with its success event. */
    private data class Row(
        val target: ConfigurationRevision,
        val actor: String,
        val action: String,
        val changes: JsonNode,
    ) {
        fun text(): String {
            val origins = target.origins.mapValues { (_, it) -> listOf(it.value, it.inputKind, it.alias, it.initialAbsent) }
            val versions = target.installedCatalog.releases.map { it.key to it.version }
            return listOf(target.id, target.savedAt, target.minimumReaderVersion, versions, target.values, origins, actor, action, changes)
                .joinToString(" ")
        }
    }

    private data class Stored(
        val singleton: Boolean = true,
        val head: ConfigurationHead? = null,
        val revisions: Map<ConfigurationHead, Row> = emptyMap(),
        val commands: Map<CommandIdentity, StoredCommand> = emptyMap(),
        val failures: List<List<String?>> = emptyList(),
    ) {
        fun with(row: Row) = copy(revisions = revisions + (row.target.id to row))
    }

    private open inner class Reading : ConfigurationReading {
        override fun readState(): ConfigurationState? {
            val target = stored.head?.let { stored.revisions.getValue(it).target }
            val state =
                if (target == null) {
                    ConfigurationState(firstRun = true)
                } else {
                    ConfigurationState(false, target.id.generation, target.id.revision, NOW, true, target)
                }
            return state.takeIf { stored.singleton }
        }

        override fun readRevision(id: ConfigurationHead): ConfigurationRevision? = stored.revisions[id]?.target

        override fun history(
            through: ConfigurationHead,
            before: Long?,
            limit: Int,
        ): List<StoredHistoryEntry> =
            stored.revisions.values
                .filter { it.target.id.generation == through.generation && it.target.id.revision <= through.revision }
                .filter { before == null || it.target.id.revision < before }
                .sortedByDescending { it.target.id.revision }
                .take(limit)
                .map { StoredHistoryEntry(it.target.id, it.target.savedAt, it.actor, it.action, it.changes) }
    }

    private inner class Startup :
        Reading(),
        LockedConfiguration {
        override fun append(target: ConfigurationRevision) = write(target, "system:import", "import")

        override fun install(upgrade: ConfigurationUpgrade) = write(upgrade.target, "system:upgrade", "upgrade")
    }

    private inner class Commands :
        Reading(),
        LockedCommands {
        override fun findCommand(
            requestGeneration: UUID,
            operationId: UUID,
        ): StoredCommand? = stored.commands[CommandIdentity(requestGeneration, operationId)]

        override fun commit(
            target: ConfigurationRevision,
            entry: CommandEntry,
        ) {
            check(stored.head == entry.base)
            val id = CommandIdentity(entry.base.generation, entry.operationId)
            check(id !in stored.commands)
            write(target, entry.actor, entry.kind.wire, entry.changes)
            val command = StoredCommand(entry.actor, entry.kind.wire, entry.command, target.id, entry.receipt)
            stored = stored.copy(commands = stored.commands + (id to command))
        }
    }
}
