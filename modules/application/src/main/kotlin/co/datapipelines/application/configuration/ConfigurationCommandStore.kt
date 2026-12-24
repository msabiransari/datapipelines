package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

/** A preview may fail admission but can never own a revision or a receipt. */
sealed interface FailureAction : CatalogToken {
    data object Preview : FailureAction {
        override val wire = "preview"
    }
}

/** The three commands that write a revision of their own, as the revision, receipt and audit tables spell them. */
enum class CommandKind(
    override val wire: String,
) : FailureAction {
    SAVE("save"),
    REPAIR("repair"),
    ROTATE("rotate"),
}

/**
 * The store of the configuration commands (#1362). One locked transaction finds a receipt and commits a revision with its
 * receipt, success audit and head move. Reads take a consistent snapshot without the lock. A refused or failed command leaves
 * one failure row in a transaction of its own.
 */
interface ConfigurationCommandStore {
    /** Invoke the block once under the singleton lock, commit only when it returns and roll back when it throws. */
    fun <T> withLockedCommands(block: (LockedCommands) -> T): T

    /** One consistent read without the lock, in a read-only transaction. */
    fun <T> read(block: (ConfigurationReading) -> T): T

    /**
     * One best-effort insert in a transaction of its own, with no retry. It throws what the storage threw. An installation that
     * never started and holds no history gets no row, because its first start requires a store without any event.
     */
    fun recordFailure(failure: CommandFailure)
}

/** The state and the revisions one transaction sees. Each call answers from the same snapshot. */
interface ConfigurationReading {
    fun readState(): ConfigurationState?

    fun readRevision(id: ConfigurationHead): ConfigurationRevision?

    /** Revisions of the generation of [through], from it down and below [before], newest first, at most [limit]. */
    fun history(
        through: ConfigurationHead,
        before: Long?,
        limit: Int,
    ): List<StoredHistoryEntry>
}

/** The locked state and the receipt table of one command transaction. */
interface LockedCommands : ConfigurationReading {
    fun findCommand(
        requestGeneration: UUID,
        operationId: UUID,
    ): StoredCommand?

    /**
     * Append [target], its receipt and its success audit, and move the head from [CommandEntry.base] to it. Throws
     * [ConfigurationAuditException] when the audit row is what failed.
     */
    fun commit(
        target: ConfigurationRevision,
        entry: CommandEntry,
    )
}

/** One revision row and the changes its success audit row recorded, as stored. A projection reads only the documented names. */
class StoredHistoryEntry(
    val id: ConfigurationHead,
    val savedAt: Instant,
    val actor: String,
    val action: String,
    /** Null when the revision has no success audit row, which no supported writer leaves behind. */
    val changes: JsonNode?,
)

/**
 * A receipt row. [command] is the normalized request that was accepted, each `set` value carrying the number kind its result
 * revision stored, and [receipt] what it returned.
 */
class StoredCommand(
    val actor: String,
    val kind: String,
    val command: JsonNode,
    val result: ConfigurationHead,
    val receipt: JsonNode,
)

/** Everything one accepted command commits beside its revision. */
class CommandEntry(
    val actor: String,
    val kind: CommandKind,
    /** The head the pointer must still name, and the parent of the new revision. */
    val base: ConfigurationHead,
    val operationId: UUID,
    val command: JsonNode,
    val receipt: JsonNode,
    val changes: JsonNode,
    val correlationId: UUID,
)

/**
 * One failure row: the safe actor, the action, a stored target identity or none, one closed reason and the correlation ID.
 * It carries no changes, payload, receipt or diagnostic text.
 */
class CommandFailure(
    val actor: String,
    val kind: FailureAction,
    val target: ConfigurationHead?,
    val reason: String,
    val correlationId: UUID,
    /** Set after an uncertain commit. A receipt under this identity means the command stands, and no failure is recorded. */
    val uncertain: CommandIdentity? = null,
)

/** The key of one receipt. */
data class CommandIdentity(
    val requestGeneration: UUID,
    val operationId: UUID,
)

/** Run once after the deciding transaction ends. A failed insert preserves the original refusal. */
internal fun ConfigurationCommandStore.auditFailure(
    failure: CommandFailure,
    gate: CommandGate,
) {
    try {
        recordFailure(failure)
    } catch (
        @Suppress("TooGenericExceptionCaught") unrecorded: RuntimeException,
    ) {
        gate.report(unrecorded)
    }
}

/** The success audit row could not be written. The whole transaction rolls back. */
class ConfigurationAuditException(
    cause: Throwable,
) : RuntimeException("configuration_audit_failed", cause)
