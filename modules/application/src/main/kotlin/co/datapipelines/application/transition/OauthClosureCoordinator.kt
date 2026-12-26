package co.datapipelines.application.transition

import co.datapipelines.auth.oauth.OauthTargetKind
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriteFence
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import org.springframework.transaction.TransactionStatus
import java.util.UUID

/**
 * Closes the OAuth facts of one command through #1286's fences (#1239 §A.4).
 *
 * It is a second entry to the transition store, not a second store: fences, recorded decisions, finalization and recovery
 * are the same ones. It differs in who may call it (only DP's own OAuth code, never a caller that presents a credential)
 * and in what it issues (nothing: its rows hold the stored-only `oauth_internal` proof).
 *
 * One metadata transaction locks the command keys, then every fence in byte order, then the OAuth rows; it closes all
 * targets of the command or none.
 */
internal class OauthClosureCoordinator(
    private val parts: TransitionParts,
    private val digests: OauthClosureDigests,
    private val ledger: OauthClosureLedger,
) {
    private val repository get() = parts.repository

    fun begin(command: OauthClosureCommand): OauthClosureOutcome {
        val planned = command.targets.map { plan(command, it) }
        val begun =
            guarded { parts.transactions.run { status -> beginLocked(status, command, planned) } }
                ?: return OauthClosureOutcome.Unavailable(TransitionCoordinator.REASON_METADATA_UNAVAILABLE)
        if (begun !is Begun.Committed) return (begun as Begun.Stopped).outcome
        // The close is committed. Whatever fails from here only delays the settlement, which the worker finishes.
        begun.ready.forEach { id -> guarded { parts.finalizer.finalize(id) } }
        val settled = guarded { parts.transactions.run { ledger.reconcile(command) } } ?: false
        return OauthClosureOutcome.Closed(command.receiptId, begun.transitionIds, settled)
    }

    private fun beginLocked(
        status: TransactionStatus,
        command: OauthClosureCommand,
        planned: List<Planned>,
    ): Begun {
        planned
            .map { parts.digests.advisoryKey(it.commandId) }
            .distinct()
            .sorted()
            .forEach(repository::lockCommand)
        val stored = planned.mapNotNull { plan -> repository.findByCommandId(plan.commandId)?.let { plan to it } }
        if (stored.any { (plan, row) -> !TransitionDigests.same(plan.commandDigest, row.commandDigest) }) {
            return stop(status, OauthClosureOutcome.Refused(TransitionCoordinator.REASON_DIGEST_MISMATCH))
        }
        val known = stored.map { (plan, _) -> plan.commandId }.toSet()
        val fresh = planned.filter { it.commandId !in known }
        val replayed = stored.map { (_, row) -> row.transitionId }
        val refusal = refusalOf(ledger.verify(command, fresh.map { it.target }))
        return when {
            refusal != null -> stop(status, refusal)
            fresh.isEmpty() -> Begun.Committed(replayed, emptyList()).also { if (command.finalBatch) ledger.seal(command) }
            else -> closeFresh(status, command, fresh, replayed)
        }
    }

    private fun closeFresh(
        status: TransactionStatus,
        command: OauthClosureCommand,
        fresh: List<Planned>,
        replayed: List<UUID>,
    ): Begun {
        val keys = fresh.flatMap { it.fenceKeys }.distinct().sorted()
        keys.forEach(parts.admissionRepository::insertFence)
        val locked = parts.admissionRepository.lockFencesForUpdate(keys).associateBy { it.fenceKey }
        if (locked.size != keys.size) {
            return stop(status, OauthClosureOutcome.Unavailable(TransitionCoordinator.REASON_FENCE_MISSING))
        }
        val targets = fresh.map { it.target }
        val refusal = refusalOf(ledger.verify(command, targets)) ?: refusalOf(ledger.open(command, targets))
        if (refusal != null) return stop(status, refusal)
        val recorded = fresh.map { plan -> closeOne(command, plan, locked) ?: return stop(status, COMPETING) }
        if (command.finalBatch) ledger.seal(command)
        return Begun.Committed(
            transitionIds = replayed + recorded.map { it.row.transitionId },
            ready = recorded.filter { it.unsettled.isEmpty() }.map { it.row.transitionId },
        )
    }

    /** Closes the open fences of one target and joins the closed ones; null when another close took a fence. */
    private fun closeOne(
        command: OauthClosureCommand,
        plan: Planned,
        locked: Map<Digest32, WriteFence>,
    ): RecordedTransition? {
        val transitionId = UUID.randomUUID()
        val (joined, open) = plan.fenceKeys.map(locked::getValue).partition(WriteFence::closed)
        val transition = newTransition(command, plan, transitionId)
        var recorded: RecordedTransition? = null
        if (open.isEmpty()) {
            recorded = parts.recorder.record(transition, emptyMap(), joined, emptySet())
        } else {
            val closed =
                OauthClosing.of(command.side) {
                    parts.admissionStore.closeJoining(transitionId, open.associate { it.fenceKey to it.epoch }) { done ->
                        recorded = parts.recorder.record(transition, done.advancedEpochs, joined, done.unsettledDecisionIds)
                    }
                }
            if (closed !is WriteCloseOutcome.Closed) return null
        }
        return recorded?.also { ledger.attach(command, plan.target, transitionId) }
    }

    private fun newTransition(
        command: OauthClosureCommand,
        plan: Planned,
        transitionId: UUID,
    ): NewTransition =
        NewTransition(
            view = viewOf(command, plan, transitionId),
            commandId = plan.commandId,
            commandDigest = plan.commandDigest,
            pinsJson = TransitionPinsCodec.encode(plan.target.action, OauthClosureIdentity.executor(command.side), plan.pins),
            originalProofDigest = parts.digests.originalProofDigest(command.originDigest),
            proof = null,
        )

    private fun viewOf(
        command: OauthClosureCommand,
        plan: Planned,
        transitionId: UUID,
    ): TransitionView {
        val executor = OauthClosureIdentity.executor(command.side)
        return TransitionView(
            transitionId = transitionId,
            action = plan.target.action,
            namespace = command.namespace,
            callerKind = WriteCallerKind.MAINTENANCE,
            callerId = executor,
            clientId = executor,
            subjectId = executor,
            actorId = null,
            sid = null,
            scope = OauthClosureIdentity.scope(command.side),
            tenantId = null,
            workspaceId = null,
            targetRef = "${OauthClosureIdentity.TARGET_PREFIX}${plan.target.kind.wire}:${plan.target.id}",
            pins = plan.pins,
            expectedRevision = plan.target.revision,
            pendingRevision = plan.target.revision + 1,
            createdAt = parts.clock.instant(),
            closedAuthority = plan.target.authority(command.namespace, command.side).closed(),
        )
    }

    private fun plan(
        command: OauthClosureCommand,
        target: OauthClosureTarget,
    ): Planned {
        val authority = target.authority(command.namespace, command.side)
        val keys =
            authority
                .fenceTargets(command.namespace)
                .map(parts.admissionDigests::fenceKey)
                .distinct()
                .sorted()
        val isKey = target.kind == OauthTargetKind.SIGNING_KEY
        val commandId = digests.transitionCommandId(command, target)
        return Planned(
            target = target,
            fenceKeys = keys,
            commandId = commandId,
            commandDigest = digests.transitionCommandDigest(commandId, command, target, keys),
            pins =
                TransitionPins(
                    sourceId = command.receiptId.toString(),
                    sourceRevision = target.revision,
                    targetId = if (isKey) target.id else null,
                    grantPins = if (isKey) emptyList() else listOf(authority.closed().id),
                ),
        )
    }

    private fun refusalOf(verdict: OauthLedgerVerdict): OauthClosureOutcome? =
        when (verdict) {
            OauthLedgerVerdict.Allowed -> null
            is OauthLedgerVerdict.Refused -> OauthClosureOutcome.Refused(verdict.reason)
        }

    private fun stop(
        status: TransactionStatus,
        outcome: OauthClosureOutcome,
    ): Begun {
        status.setRollbackOnly()
        return Begun.Stopped(outcome)
    }

    /** Metadata failures become null; a programming error is not hidden. */
    private fun <T : Any> guarded(block: () -> T?): T? =
        try {
            block()
        } catch (_: DataAccessException) {
            null
        } catch (_: TransactionException) {
            null
        }

    private class Planned(
        val target: OauthClosureTarget,
        val fenceKeys: List<Digest32>,
        val commandId: Digest32,
        val commandDigest: Digest32,
        val pins: TransitionPins,
    )

    private sealed interface Begun {
        /** [ready] are the recorded transitions with nothing to wait for. */
        class Committed(
            val transitionIds: List<UUID>,
            val ready: List<UUID>,
        ) : Begun

        class Stopped(
            val outcome: OauthClosureOutcome,
        ) : Begun
    }

    private companion object {
        val COMPETING = OauthClosureOutcome.Unavailable(TransitionCoordinator.REASON_COMPETING_CLOSE)
    }
}
