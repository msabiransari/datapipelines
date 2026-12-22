package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

/** The three commands that write a revision of their own, as the revision, receipt and audit tables spell them. */
enum class CommandKind(
    override val wire: String,
) : CatalogToken {
    SAVE("save"),
    REPAIR("repair"),
    ROTATE("rotate"),
}

/**
 * The store of the configuration commands (#1362). One locked transaction finds a receipt and commits a revision with its
 * receipt, success audit and head move. Reads take a consistent snapshot without the lock. A refused or failed command leaves
 * one failure row in a transaction of its own.
 */
interface ConfigurationCommandStore : ConfigurationStore {
    /** Invoke the block once under the singleton lock, commit only when it returns and roll back when it throws. */
    fun <T> withLockedCommands(block: (LockedCommands) -> T): T

    /** One consistent read without the lock, in a read-only transaction. */
    fun <T> read(block: (ConfigurationReading) -> T): T

    /** One best-effort insert in a transaction of its own. False when it was not written. Never throws. */
    fun recordFailure(failure: CommandFailure): Boolean
}

/** The locked state and the receipt table of one command transaction. */
interface LockedCommands : LockedConfiguration {
    fun findCommand(
        requestGeneration: UUID,
        operationId: UUID,
    ): StoredCommand?

    /** Append [target], its receipt and success audit, and move the head from [CommandEntry.replaces] to it. */
    fun commit(
        target: ConfigurationRevision,
        entry: CommandEntry,
    )
}

/** What a read sees. Each call answers from the same snapshot. */
interface ConfigurationReading {
    /** Whether every configuration table exists. False for a database migrated by a release without the module. */
    fun installed(): Boolean

    fun readState(): ConfigurationState?

    fun readRevision(id: ConfigurationHead): ConfigurationRevision?

    /** Revisions of [generation] at or below [through] and below [before], newest first, at most [limit]. */
    fun history(
        generation: UUID,
        through: Long,
        before: Long?,
        limit: Int,
    ): List<StoredHistoryEntry>
}

/** One revision row and the changes its success audit row recorded, as stored. A projection reads only the documented names. */
class StoredHistoryEntry(
    val id: ConfigurationHead,
    val savedAt: Instant,
    val actor: String,
    val action: String,
    changes: JsonNode?,
) {
    private val stored = changes?.deepCopy<JsonNode>()
    val changes: JsonNode? get() = stored?.deepCopy()
}

/** A receipt row. [command] is the normalized request that was accepted and [receipt] what it returned. */
class StoredCommand(
    val actor: String,
    val action: String,
    command: JsonNode,
    val result: ConfigurationHead,
    receipt: JsonNode,
) {
    private val request = command.deepCopy<JsonNode>()
    private val answer = receipt.deepCopy<JsonNode>()
    val command: JsonNode get() = request.deepCopy()
    val receipt: JsonNode get() = answer.deepCopy()
}

/** Everything one accepted command commits beside its revision. */
class CommandEntry(
    val actor: String,
    val kind: CommandKind,
    val request: ConfigurationHead,
    val operationId: UUID,
    command: JsonNode,
    receipt: JsonNode,
    changes: JsonNode,
    val correlationId: UUID,
    /** The head the pointer must still name. The revision's parent. */
    val replaces: ConfigurationHead,
) {
    private val normalized = command.deepCopy<JsonNode>()
    private val answer = receipt.deepCopy<JsonNode>()
    private val diff = changes.deepCopy<JsonNode>()
    val command: JsonNode get() = normalized.deepCopy()
    val receipt: JsonNode get() = answer.deepCopy()
    val changes: JsonNode get() = diff.deepCopy()
}

/**
 * One failure row: the safe actor, the action, a stored target identity or none, one closed reason and the correlation ID.
 * No changes, payload, receipt or diagnostic text. [operation] names a receipt whose existence means the command committed.
 */
class CommandFailure(
    val actor: String,
    val kind: CommandKind,
    val target: ConfigurationHead?,
    val reason: String,
    val correlationId: UUID,
    val operation: Pair<UUID, UUID>? = null,
)

/** Thrown by a store whose success audit insert failed. The transaction rolls back, and the failure row says `audit_failed`. */
class ConfigurationAuditException : RuntimeException("configuration_audit_failed")
