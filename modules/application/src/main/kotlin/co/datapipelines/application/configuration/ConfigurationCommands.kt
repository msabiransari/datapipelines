package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.DENIED
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.LIMIT_OUT_OF_RANGE
import co.datapipelines.application.configuration.ConfigurationReason.MALFORMED_CURSOR
import co.datapipelines.application.configuration.ConfigurationReason.MALFORMED_PROPOSAL
import co.datapipelines.application.configuration.ConfigurationReason.REVISION_MISSING
import co.datapipelines.application.configuration.ConfigurationReason.STALE
import co.datapipelines.application.configuration.ConfigurationReason.STORE_UNAVAILABLE
import com.fasterxml.jackson.databind.JsonNode

/**
 * Every configuration operation of the server and of the host (#1362). Each call asks its `access` itself, and a process without
 * one denies every call. Reads and previews write nothing. The `storageFailure` hook hears what storage threw, which may quote stored
 * text and must not reach a caller.
 */
class ConfigurationCommands(
    engine: ConfigurationEngine,
    private val store: ConfigurationCommandStore,
    access: ConfigurationAccess?,
    /** What a server may serve now. A preview or a write waits for it, and the host has none to wait for. */
    serving: ConfigurationAdmissionDecision? = null,
    storageFailure: (RuntimeException) -> Unit = {},
) {
    private val commands = engine.commands
    private val gate = CommandGate(access, serving, engine.shippedCatalog, storageFailure)
    private val writer = ConfigurationWriter(engine, store, gate)

    /** The installed definitions, by category and then key. */
    fun catalog(request: ConfigurationRequest): ConfigurationAnswer =
        read(request, ConfigurationOperation.CATALOG) { _, head -> Reading.Given(ConfigurationPayloads.catalog(head), head.id) }

    fun values(request: ConfigurationRequest): ConfigurationAnswer =
        read(request, ConfigurationOperation.VALUES) { _, head -> targets(head) }

    /** The same payload as [values], for the host. An installation this build cannot give out whole gives nothing. */
    fun export(request: ConfigurationRequest): ConfigurationAnswer =
        read(request, ConfigurationOperation.EXPORT) { _, head -> targets(head) }

    /** [ifMatch] holds the raw field values of every `If-Match` line of the request, as [save] takes them. */
    fun preview(
        request: ConfigurationRequest,
        ifMatch: List<String>,
        proposal: ByteArray,
    ): ConfigurationAnswer {
        val tag = ConfigurationTag.parse(ifMatch)
        val edits = ConfigurationProposal.read(proposal)
        val malformed = (tag as? TagReading.Refused)?.reason ?: MALFORMED_PROPOSAL.takeIf { edits == null }
        return read(request, ConfigurationOperation.PREVIEW, HistoryUse.WRITE, malformed) { reading, head ->
            if (tag !is TagReading.Exact || tag.base != head.id) {
                refused(STALE)
            } else {
                preview(reading, head, edits.orEmpty())
            }
        }
    }

    private fun preview(
        reading: ConfigurationReading,
        head: ConfigurationRevision,
        edits: List<ConfigurationEdit>,
    ): Reading {
        commands.wholeProblem(head)?.let { return Reading.Refused(CommandProblem(it, stored = true)) }
        return when (val outcome = commands.change(head, edits, reading::readRevision)) {
            is ConfigurationOutcome.Prepared -> {
                val changes =
                    ConfigurationChange.between(head, outcome.snapshot.target, edits) { commands.isRepresentable(head, it) }
                Reading.Given(ConfigurationPayloads.preview(head.id, changes, head.installedCatalog), head.id)
            }

            is ConfigurationOutcome.Refused -> {
                Reading.Refused(CommandProblem(outcome))
            }

            else -> {
                refused(INVALID_STATE)
            }
        }
    }

    /** [operationId] is the client's idempotency key. The same one with the same request gives the first receipt again. */
    fun save(
        request: ConfigurationRequest,
        ifMatch: List<String>,
        operationId: String?,
        proposal: ByteArray,
    ): ConfigurationAnswer = writer.execute(request, CommandKind.SAVE, WriteCommand.save(ifMatch, operationId, proposal))

    /** The host's repair. It also accepts a head whose targets are missing or invalid, which no other operation does. */
    fun reset(
        request: ConfigurationRequest,
        command: HostCommand,
        proposal: ByteArray,
    ): ConfigurationAnswer = writer.execute(request, CommandKind.REPAIR, WriteCommand.repair(command, proposal))

    /** Carries the approved head into a new generation, so that no tag, event or process of the old one can act on it. */
    fun rotate(
        request: ConfigurationRequest,
        command: HostCommand,
        backupReference: String,
    ): ConfigurationAnswer {
        require(HostText.accepts(backupReference, HostText.MAX_BACKUP_REFERENCE)) { "invalid_backup_reference" }
        val ready =
            WriteCommand.Ready(command.base, command.operationId, reason = command.reason, backupReference = backupReference)
        return writer.execute(request, CommandKind.ROTATE, ready)
    }

    /** One page of the current generation, newest first. [cursor] keeps the series at the head its first page saw. */
    fun history(
        request: ConfigurationRequest,
        limit: Int? = null,
        cursor: String? = null,
    ): ConfigurationAnswer {
        val size = limit ?: DEFAULT_PAGE
        val from = cursor?.let(HistoryCursor::decode)
        val malformed =
            when {
                size !in 1..MAX_PAGE -> LIMIT_OUT_OF_RANGE
                cursor != null && from == null -> MALFORMED_CURSOR
                else -> null
            }
        return read(request, ConfigurationOperation.HISTORY, malformed = malformed) { reading, head -> page(reading, head, from, size) }
    }

    private fun page(
        reading: ConfigurationReading,
        head: ConfigurationRevision,
        from: HistoryCursor?,
        size: Int,
    ): Reading {
        val pinned = from?.pinned ?: head.id
        if (pinned.generation != head.id.generation) return refused(STALE)
        if (pinned.revision > head.id.revision) return refused(MALFORMED_CURSOR)
        val entries = reading.history(pinned, from?.last, size)
        if (entries.isEmpty() || entries.any { it.changes == null }) return refused(INVALID_STATE)
        val next =
            entries
                .last()
                .id.revision
                .takeIf { it > FIRST_REVISION }
                ?.let { HistoryCursor(pinned, it).encode() }
        return Reading.Given(ConfigurationPayloads.history(pinned, entries, head.secretKeys(), next), pinned)
    }

    /** One revision of the current generation with its complete targets, baselines and installed versions. */
    fun historyDetail(
        request: ConfigurationRequest,
        revision: Long,
    ): ConfigurationAnswer =
        read(request, ConfigurationOperation.HISTORY_DETAIL) { reading, head ->
            val id = head.id.copy(revision = revision)
            val stored = if (revision < FIRST_REVISION) null else reading.readRevision(id)
            if (stored == null) refused(REVISION_MISSING) else detail(reading, stored)
        }

    private fun detail(
        reading: ConfigurationReading,
        stored: ConfigurationRevision,
    ): Reading {
        val entry = reading.history(stored.id, before = null, limit = 1).singleOrNull()
        val problem = commands.revisionProblem(stored)
        return when {
            problem != null -> Reading.Refused(CommandProblem(problem, stored = true))
            entry?.changes == null -> refused(INVALID_STATE)
            else -> Reading.Given(ConfigurationPayloads.historyDetail(stored, entry), stored.id)
        }
    }

    private fun targets(head: ConfigurationRevision): Reading =
        commands.targetProblem(head)?.let { Reading.Refused(CommandProblem(it, stored = true)) }
            ?: Reading.Given(ConfigurationPayloads.values(head), head.id)

    /** Checks authority before it says anything about the request or the installation. */
    private fun read(
        request: ConfigurationRequest,
        operation: ConfigurationOperation,
        use: HistoryUse = HistoryUse.READ,
        malformed: ConfigurationReason? = null,
        block: (ConfigurationReading, ConfigurationRevision) -> Reading,
    ): ConfigurationAnswer {
        val prior = commands.applied()
        val suspended = if (use == HistoryUse.WRITE) gate.suspension() else null
        var seen: ConfigurationHead? = null
        val result =
            try {
                store.read { reading ->
                    when {
                        !gate.admits(request, operation) -> {
                            refused(DENIED)
                        }

                        malformed != null -> {
                            refused(malformed)
                        }

                        suspended != null -> {
                            Reading.Refused(suspended)
                        }

                        else -> {
                            val state = reading.readState()
                            seen = state?.completedHead()?.id
                            onHead(commands.head(state, prior, use)) { head -> block(reading, head) }
                        }
                    }
                }
            } catch (
                // The gate names the few it knows. Whatever else storage throws is one unavailable store.
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                Reading.Refused(gate.problem(failure, STORE_UNAVAILABLE))
            }
        return when (result) {
            is Reading.Given -> {
                ConfigurationAnswer.Given(result.payload, result.head)
            }

            is Reading.Refused -> {
                val answer = result.problem.answer(request, seen)
                if (operation == ConfigurationOperation.PREVIEW && result.problem.degraded) {
                    val failure =
                        CommandFailure(request.caller.actor, FailureAction.Preview, seen, "unavailable", request.correlationId)
                    store.auditFailure(failure, gate)
                }
                answer
            }
        }
    }

    private fun onHead(
        found: CommandHead,
        block: (ConfigurationRevision) -> Reading,
    ): Reading =
        when (found) {
            is CommandHead.Refused -> Reading.Refused(CommandProblem(found.problem))
            is CommandHead.Usable -> block(found.revision)
        }

    private fun refused(reason: ConfigurationReason): Reading = Reading.Refused(CommandProblem(reason))

    private sealed interface Reading {
        class Given(
            val payload: JsonNode,
            val head: ConfigurationHead,
        ) : Reading

        class Refused(
            val problem: CommandProblem,
        ) : Reading
    }

    companion object {
        const val DEFAULT_PAGE = 25
        const val MAX_PAGE = 100
        private const val FIRST_REVISION = 1L
    }
}
