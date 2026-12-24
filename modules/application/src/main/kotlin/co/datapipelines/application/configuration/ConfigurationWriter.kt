package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.COMMAND_CONFLICT
import co.datapipelines.application.configuration.ConfigurationReason.COMMIT_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.DENIED
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.STALE
import co.datapipelines.application.configuration.ConfigurationReason.STORE_UNAVAILABLE
import com.fasterxml.jackson.databind.JsonNode

/**
 * Runs a save, a repair or a rotation in one locked transaction. A receipt is looked up before the base is compared with the
 * head, so a caller that lost the answer gets it again however far the head has moved since.
 */
internal class ConfigurationWriter(
    private val engine: ConfigurationEngine,
    private val store: ConfigurationCommandStore,
    private val gate: CommandGate,
) {
    private val commands = engine.commands

    fun execute(
        request: ConfigurationRequest,
        kind: CommandKind,
        command: WriteCommand,
    ): ConfigurationAnswer {
        val attempt = Attempt(request, kind, command, commands.applied())
        val result =
            try {
                store.withLockedCommands(attempt::run)
            } catch (
                // The gate names the few it knows. Whatever else storage throws is one unavailable store.
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                Result.Refused(gate.problem(failure, if (attempt.committing) COMMIT_FAILED else STORE_UNAVAILABLE))
            }
        return when (result) {
            is Result.Refused -> refuse(attempt, result.problem)
            is Result.Replayed -> ConfigurationAnswer.Given(result.receipt, result.head)
            is Result.Committed -> committed(result)
        }
    }

    private fun committed(result: Result.Committed): ConfigurationAnswer {
        engine.committed(result.snapshot)
        return ConfigurationAnswer.Given(result.receipt, result.snapshot.target.id)
    }

    /** The refusal stands whether or not its failure row could be written. */
    private fun refuse(
        attempt: Attempt,
        problem: CommandProblem,
    ): ConfigurationAnswer {
        val answer = problem.answer(attempt.request, attempt.head.takeUnless { problem.reason == DENIED })
        val uncertain = (attempt.command as? WriteCommand.Ready)?.identity?.takeIf { problem.reason == COMMIT_FAILED }
        val failure =
            CommandFailure(
                attempt.request.caller.actor,
                attempt.kind,
                attempt.head,
                answer.refusal.auditReason,
                attempt.request.correlationId,
                uncertain,
            )
        try {
            store.recordFailure(failure)
        } catch (
            // A best-effort row. The caller already has the reason of the command itself.
            @Suppress("TooGenericExceptionCaught") unrecorded: RuntimeException,
        ) {
            gate.report(unrecorded)
        }
        return answer
    }

    /** One command under the lock, and how far it came when something threw. */
    private inner class Attempt(
        val request: ConfigurationRequest,
        val kind: CommandKind,
        val command: WriteCommand,
        private val prior: ConfigurationHead?,
    ) {
        var head: ConfigurationHead? = null
            private set
        var committing = false
            private set

        private val operation =
            when (kind) {
                CommandKind.SAVE -> ConfigurationOperation.SAVE
                CommandKind.REPAIR -> ConfigurationOperation.RESET
                CommandKind.ROTATE -> ConfigurationOperation.ROTATE
            }

        fun run(tx: LockedCommands): Result {
            if (!gate.admits(request, operation)) return refused(DENIED)
            return when (command) {
                is WriteCommand.Malformed -> refused(command.reason)
                is WriteCommand.Ready -> gate.suspension()?.let(Result::Refused) ?: onHead(tx, command)
            }
        }

        private fun onHead(
            tx: LockedCommands,
            ready: WriteCommand.Ready,
        ): Result {
            val state = tx.readState()
            head = state?.completedHead()?.id
            return when (val found = commands.head(state, prior, HistoryUse.WRITE)) {
                is CommandHead.Refused -> Result.Refused(CommandProblem(found.problem))
                is CommandHead.Usable -> decide(tx, ready, state, found.revision)
            }
        }

        /** Only a rotation may be found under a generation that is no longer active. Any other old command is stale at once. */
        private fun decide(
            tx: LockedCommands,
            ready: WriteCommand.Ready,
            state: ConfigurationState?,
            current: ConfigurationRevision,
        ): Result {
            if (kind != CommandKind.ROTATE && ready.base.generation != current.id.generation) return refused(STALE)
            val stored = tx.findCommand(ready.identity.requestGeneration, ready.identity.operationId)
            return when {
                stored != null -> replay(ready, stored, current)
                ready.base != current.id -> refused(STALE)
                else -> fresh(tx, ready, state, current)
            }
        }

        private fun replay(
            ready: WriteCommand.Ready,
            stored: StoredCommand,
            current: ConfigurationRevision,
        ): Result {
            val same =
                stored.actor == request.caller.actor && stored.kind == kind.wire &&
                    WriteCommand.isSame(stored.command, ready.document(kind))
            return when {
                !gate.admits(request, operation) -> refused(DENIED)
                !same -> refused(COMMAND_CONFLICT)
                stored.result.generation != current.id.generation -> refused(STALE)
                else -> Result.Replayed(CommandReceipt.of(ready.identity, stored).payload(replayed = true), stored.result)
            }
        }

        private fun fresh(
            tx: LockedCommands,
            ready: WriteCommand.Ready,
            state: ConfigurationState?,
            current: ConfigurationRevision,
        ): Result {
            val outcome =
                when (kind) {
                    CommandKind.SAVE -> {
                        commands.wholeProblem(current)?.let { return Result.Refused(CommandProblem(it, stored = true)) }
                        commands.change(current, ready.edits, tx::readRevision)
                    }

                    CommandKind.REPAIR -> {
                        commands.repair(state, ready.base, ready.edits, prior)
                    }

                    CommandKind.ROTATE -> {
                        commands.rotation(current)
                    }
                }
            return when {
                outcome is ConfigurationOutcome.Refused -> Result.Refused(CommandProblem(outcome, stored = kind == CommandKind.ROTATE))
                outcome !is ConfigurationOutcome.Prepared -> refused(INVALID_STATE)
                !gate.admits(request, operation) -> refused(DENIED)
                else -> commit(tx, ready, current, outcome.snapshot)
            }
        }

        private fun commit(
            tx: LockedCommands,
            ready: WriteCommand.Ready,
            current: ConfigurationRevision,
            snapshot: ConfigurationSnapshot,
        ): Result {
            val target = snapshot.target
            val changes = ConfigurationChange.between(current, target, ready.edits) { commands.isRepresentable(current, it) }
            val savedAt = ConfigurationPayloads.time(target.savedAt)
            val receipt = CommandReceipt(ready.identity, target.id, changes.map { it.key }, savedAt)
            val entry =
                CommandEntry(
                    actor = request.caller.actor,
                    kind = kind,
                    base = current.id,
                    operationId = ready.operationId,
                    command = ready.document(kind),
                    receipt = receipt.stored(),
                    changes = ConfigurationPayloads.changes(changes),
                    correlationId = request.correlationId,
                )
            committing = true
            tx.commit(target, entry)
            return Result.Committed(snapshot, receipt.payload(replayed = false))
        }

        private fun refused(reason: ConfigurationReason): Result = Result.Refused(CommandProblem(reason))
    }

    private sealed interface Result {
        class Refused(
            val problem: CommandProblem,
        ) : Result

        class Replayed(
            val receipt: JsonNode,
            val head: ConfigurationHead,
        ) : Result

        class Committed(
            val snapshot: ConfigurationSnapshot,
            val receipt: JsonNode,
        ) : Result
    }
}
