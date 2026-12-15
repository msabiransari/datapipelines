package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.IssuedTransitionProof
import co.datapipelines.authorization.ProofPresenter
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionLifecycle
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionProof
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.TransitionService
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriteFence
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import org.springframework.transaction.TransactionStatus
import java.time.Clock
import java.util.UUID

/** The pieces a [TransitionCoordinator] is assembled from (all application or authorization types). */
internal class TransitionParts(
    val transactions: MetadataTransactions,
    val repository: TransitionRepository,
    val work: RecoveryWorkRepository,
    val admissionFactory: WriteAdmissionRuntimeFactory,
    val admissionStore: WriteAdmissionStore,
    val digests: TransitionDigests,
    val finalizer: TransitionFinalizer,
    val eligibility: TransitionEligibility,
    val issuance: CredentialIssuance,
    val clock: Clock = Clock.systemUTC(),
) {
    val admissionRepository: WriteAdmissionRepository get() = admissionFactory.repository
    val admissionDigests: WriteAdmissionDigests get() = admissionFactory.digests
}

/**
 * The trusted [TransitionService] (#1286 §A.1, §A.3): close, wait, complete. It runs only inside DP or a test fixture;
 * no route, token or handler is registered for it here (#1294 binds HTTP, #1239 issues credentials).
 *
 * `begin` authenticates the caller's shape before any lookup, serializes the command under a keyed advisory lock, closes
 * the affected fences through #1285's joining close and records the advanced epochs and the exact unsettled set in that
 * same transaction, then releases every lock before it returns. An empty set completes synchronously after revalidation.
 */
internal class TransitionCoordinator(
    private val parts: TransitionParts,
) : TransitionService {
    private val repository get() = parts.repository

    override fun begin(
        command: TransitionCommand,
        verifiedContext: VerifiedTransitionContext,
    ): TransitionOutcome {
        callerRefusal(command, verifiedContext)?.let { return it }
        val targets = command.closure.fenceTargets(verifiedContext.namespace)
        val keys = targets.map(parts.admissionDigests::fenceKey).distinct().sorted()
        val pinsJson =
            try {
                TransitionPinsCodec.encode(command.action, verifiedContext.clientId, command.pins)
            } catch (_: IllegalArgumentException) {
                return rejected(TransitionError.INVALID_INPUT, REASON_PINS_INVALID)
            }
        val commandId = parts.digests.commandId(command, verifiedContext)
        val request =
            BeginRequest(
                command,
                verifiedContext,
                keys,
                commandId,
                parts.digests.commandDigest(commandId, command, verifiedContext, keys),
                pinsJson,
            )
        val begun = guarded { parts.transactions.run { status -> beginLocked(status, request) } } ?: return unavailable()
        return when (begun) {
            is Begun.Replayed -> progress(begun.row, proof = null)
            is Begun.Refused -> begun.outcome
            is Begun.Recorded -> afterRecord(begun)
        }
    }

    override fun status(
        transitionId: UUID,
        proof: TransitionProof,
    ): TransitionOutcome {
        val row =
            when (val read = read(transitionId)) {
                is RowRead.Found -> read.row
                is RowRead.Refused -> return read.outcome
            }
        proofRefusal(row, proof)?.let { return it }
        return progress(row, proof = null)
    }

    override fun complete(
        transitionId: UUID,
        proof: TransitionProof,
    ): TransitionOutcome =
        when (val read = read(transitionId)) {
            is RowRead.Refused -> read.outcome
            is RowRead.Found -> completeVerified(read.row, proof)
        }

    private fun completeVerified(
        initial: TransitionRow,
        proof: TransitionProof,
    ): TransitionOutcome {
        proofRefusal(initial, proof)?.let { return it }
        if (proof.kind != TransitionProofKind.BROWSER) return rejected(TransitionError.NOT_ALLOWED, REASON_ADMIN_CANNOT_EXCHANGE)
        val row = if (initial.state == TransitionLifecycle.PENDING) finalizedRow(initial) ?: return unavailable() else initial
        return if (row.state != TransitionLifecycle.COMPLETED || !row.view.action.exchangesCredential) {
            progress(row, proof = null)
        } else {
            guarded { exchange(row) } ?: unavailable()
        }
    }

    private fun afterRecord(begun: Begun.Recorded): TransitionOutcome {
        val issued = begun.proof
        if (begun.unsettled.isNotEmpty()) return progress(begun.row, issued)
        val row = finalizedRow(begun.row) ?: return progress(begun.row, issued)
        return progress(row, issued)
    }

    /** Attempts finalization; returns the row as it now stands, or null when metadata did not answer. */
    private fun finalizedRow(row: TransitionRow): TransitionRow? =
        when (val result = guarded { parts.finalizer.finalize(row.transitionId) }) {
            null -> null
            is FinalizeResult.Finished -> result.row
            is FinalizeResult.NotReady -> result.row
            is FinalizeResult.Deferred -> result.row
            FinalizeResult.Missing -> row
        }

    private fun beginLocked(
        status: TransactionStatus,
        request: BeginRequest,
    ): Begun {
        repository.lockCommand(parts.digests.advisoryKey(request.commandId))
        val existing = repository.findByCommandId(request.commandId)
        val context = request.context
        val command = request.command
        return when {
            existing != null -> {
                replay(status, existing, request)
            }

            command.expectedRevision != context.activeRevision -> {
                refuse(status, TransitionError.CONTEXT_CHANGED, REASON_STALE_REVISION)
            }

            command.action == TransitionAction.CONTEXT_SWITCH && command.targetRef == context.activeTargetRef -> {
                Begun.Refused(TransitionOutcome.Unchanged(context.activeRevision))
            }

            else -> {
                closeAndRecord(status, request)
            }
        }
    }

    private fun closeAndRecord(
        status: TransactionStatus,
        request: BeginRequest,
    ): Begun {
        request.fenceKeys.forEach(parts.admissionRepository::insertFence)
        val locked = parts.admissionRepository.lockFencesForUpdate(request.fenceKeys)
        if (locked.size != request.fenceKeys.size) return refuse(status, TransitionError.UNAVAILABLE, REASON_FENCE_MISSING)
        val (joined, open) = locked.partition(WriteFence::closed)
        if (joined.isNotEmpty() && request.command.action.proofKind == TransitionProofKind.BROWSER) {
            return refuse(status, TransitionError.CONFLICT, REASON_COMPETING_CLOSE)
        }
        val recording = Recording(request, UUID.randomUUID(), parts.digests.newSecret(), joined)
        if (open.isEmpty()) return record(recording, advanced = emptyMap(), closedUnsettled = emptySet())
        var recorded: Begun? = null
        val closed =
            parts.admissionStore.closeJoining(recording.transitionId, open.associate { it.fenceKey to it.epoch }) { done ->
                recorded = record(recording, done.advancedEpochs, done.unsettledDecisionIds)
            }
        return when (closed) {
            is WriteCloseOutcome.Closed -> recorded ?: refuse(status, TransitionError.UNAVAILABLE, REASON_CLOSE_REPLAYED)
            is WriteCloseOutcome.Conflict -> refuse(status, TransitionError.CONFLICT, REASON_COMPETING_CLOSE)
            is WriteCloseOutcome.Denied -> refuse(status, TransitionError.UNAVAILABLE, closed.reason)
            is WriteCloseOutcome.Unavailable -> refuse(status, TransitionError.UNAVAILABLE, closed.reason)
        }
    }

    /** Stores the transition, its fences and its exact unsettled set, and expedites their recovery work, in the close transaction. */
    private fun record(
        recording: Recording,
        advanced: Map<Digest32, Long>,
        closedUnsettled: Set<UUID>,
    ): Begun.Recorded {
        val request = recording.request
        val context = request.context
        val view = viewOf(recording.transitionId, request)
        val kind = request.command.action.proofKind
        val proofDigest = parts.digests.proofDigest(kind, recording.transitionId, context.namespace, presenterOf(context), recording.secret)
        parts.repository.insertTransition(
            NewTransition(
                view = view,
                commandId = request.commandId,
                commandDigest = request.commandDigest,
                pinsJson = request.pinsJson,
                originalProofDigest = parts.digests.originalProofDigest(context.verifiedProofDigest),
                proofKind = kind,
                proofDigest = proofDigest,
            ),
        )
        val fences =
            advanced.map { (key, epoch) -> TransitionFence(key, epoch) } +
                recording.joined.map { TransitionFence(it.fenceKey, it.epoch) }
        fences.sortedBy { it.fenceKey }.forEach { repository.insertFence(recording.transitionId, it) }
        val joinedUnsettled = parts.admissionRepository.findAdmittedDecisionIdsForFences(recording.joined.map { it.fenceKey })
        val unsettled = (closedUnsettled + joinedUnsettled).sorted()
        repository.lockAdmissionStates(unsettled)
        unsettled.forEach { repository.insertDecision(recording.transitionId, it) }
        parts.work.expedite(unsettled)
        val row = requireNotNull(repository.findById(recording.transitionId))
        return Begun.Recorded(row, unsettled.toSet(), IssuedTransitionProof(kind, recording.secret, row.proofExpiresAt))
    }

    private fun replay(
        status: TransactionStatus,
        row: TransitionRow,
        request: BeginRequest,
    ): Begun {
        val sameCommand = TransitionDigests.same(row.commandDigest, request.commandDigest)
        val sameBinding =
            TransitionDigests.same(
                row.originalProofDigest,
                parts.digests.originalProofDigest(request.context.verifiedProofDigest),
            )
        return when {
            !sameCommand -> refuse(status, TransitionError.CONFLICT, REASON_DIGEST_MISMATCH)
            !sameBinding -> refuse(status, TransitionError.CONFLICT, REASON_BINDING_MISMATCH)
            else -> Begun.Replayed(row)
        }
    }

    /** The single exchange: fresh eligibility, then CAS `exchanged_at` and authorize issuance in one transaction. */
    private fun exchange(row: TransitionRow): TransitionOutcome {
        val evidence =
            try {
                parts.eligibility.gather(row.view, parts.clock.instant().plus(TransitionFinalizer.EVIDENCE_BOUND))
            } catch (
                @Suppress("TooGenericExceptionCaught") _: RuntimeException,
            ) {
                EligibilityEvidence.Unavailable(TransitionFinalizer.REASON_EVIDENCE_FAILED)
            }
        return parts.transactions.run { status ->
            val locked = requireNotNull(repository.findById(row.transitionId, forUpdate = true))
            val epochs = parts.admissionRepository.lockFencesForShare(repository.fencesOf(row.transitionId).map { it.fenceKey }.sorted())
            val verdict = exchangeVerdict(locked, evidence, epochs)
            when {
                verdict is EligibilityVerdict.Unavailable -> {
                    status.setRollbackOnly()
                    rejected(TransitionError.UNAVAILABLE, verdict.reason)
                }

                verdict is EligibilityVerdict.Changed -> {
                    status.setRollbackOnly()
                    rejected(TransitionError.CONTEXT_CHANGED, verdict.reason)
                }

                repository.markExchanged(row.transitionId) != 1 -> {
                    status.setRollbackOnly()
                    rejected(TransitionError.CONFLICT, REASON_ALREADY_EXCHANGED)
                }

                else -> {
                    TransitionOutcome.Completed(
                        locked.transitionId,
                        locked.activeRevision,
                        issuance = parts.issuance.authorize(locked.view),
                    )
                }
            }
        }
    }

    private fun exchangeVerdict(
        locked: TransitionRow,
        evidence: EligibilityEvidence,
        epochs: List<WriteFence>,
    ): EligibilityVerdict =
        when (evidence) {
            is EligibilityEvidence.Unavailable -> {
                EligibilityVerdict.Unavailable(evidence.reason)
            }

            is EligibilityEvidence.Observed -> {
                if (evidence.eligible) {
                    parts.eligibility.recheck(
                        locked.view,
                        evidence,
                        epochs.associate { it.fenceKey to it.epoch },
                        parts.admissionRepository.currentDatabaseTime(),
                    )
                } else {
                    EligibilityVerdict.Changed(REASON_NOT_ELIGIBLE)
                }
            }
        }

    /** Returns only state and retry guidance for [row]; a failed transition is a typed context change. */
    private fun progress(
        row: TransitionRow,
        proof: IssuedTransitionProof?,
    ): TransitionOutcome =
        when (row.state) {
            TransitionLifecycle.PENDING -> {
                TransitionOutcome.Pending(
                    transitionId = row.transitionId,
                    expectedRevision = row.view.expectedRevision,
                    retryAfterSeconds = TransitionOutcome.RETRY_AFTER_SECONDS,
                    statusUrl = audienceOf(row).statusUrl(row.transitionId),
                    proof = proof,
                )
            }

            TransitionLifecycle.COMPLETED -> {
                TransitionOutcome.Completed(
                    row.transitionId,
                    row.activeRevision,
                    proof = proof?.takeIf { row.view.action.exchangesCredential },
                )
            }

            TransitionLifecycle.TERMINATED -> {
                TransitionOutcome.Terminated(row.transitionId)
            }

            TransitionLifecycle.FAILED -> {
                rejected(TransitionError.CONTEXT_CHANGED, REASON_TRANSITION_FAILED)
            }
        }

    /** Opaque 404 for an unknown transition or a proof that does not match; 401 only for a matching expired proof. */
    private fun proofRefusal(
        row: TransitionRow,
        proof: TransitionProof,
    ): TransitionOutcome? {
        val presented = parts.digests.proofDigest(proof.kind, row.transitionId, row.view.namespace, proof.presenter, proof.secret())
        val matches = proof.kind == row.proofKind && TransitionDigests.same(presented, row.proofDigest)
        return when {
            !matches -> rejected(TransitionError.NOT_FOUND, REASON_NOT_FOUND)
            !parts.clock.instant().isBefore(row.proofExpiresAt) -> rejected(TransitionError.INVALID_TOKEN, REASON_PROOF_EXPIRED)
            else -> null
        }
    }

    /** The caller's shape, checked before any lookup: a browser closes only its own session; administrators are people. */
    private fun callerRefusal(
        command: TransitionCommand,
        context: VerifiedTransitionContext,
    ): TransitionOutcome? {
        val action = command.action
        val closure = command.closure
        val allowed =
            when (action.proofKind) {
                TransitionProofKind.BROWSER -> {
                    context.sid != null &&
                        context.callerKind in BROWSER_CALLERS &&
                        closure is ClosureScope.Session &&
                        closure.sid == context.sid &&
                        actingRuleHolds(action, context)
                }

                TransitionProofKind.ADMIN -> {
                    context.callerKind == WriteCallerKind.HUMAN
                }
            }
        val audienceMatches = (context.audience == TransitionAudience.SYSTEM) == (context.namespace == SYSTEM_NAMESPACE)
        return if (allowed && audienceMatches) null else rejected(TransitionError.NOT_ALLOWED, REASON_CALLER_REFUSED)
    }

    private fun actingRuleHolds(
        action: TransitionAction,
        context: VerifiedTransitionContext,
    ): Boolean =
        when (action) {
            TransitionAction.ACTING_START -> context.actorId == null
            TransitionAction.ACTING_END -> context.actorId != null
            TransitionAction.CONTEXT_SWITCH -> context.actorId == null
            else -> true
        }

    private fun viewOf(
        transitionId: UUID,
        request: BeginRequest,
    ): TransitionView {
        val context = request.context
        return TransitionView(
            transitionId = transitionId,
            action = request.command.action,
            namespace = context.namespace,
            callerKind = context.callerKind,
            callerId = context.callerId,
            clientId = context.clientId,
            subjectId = context.subjectId,
            actorId = context.actorId,
            sid = context.sid,
            scope = context.scope,
            tenantId = context.tenantId,
            workspaceId = context.workspaceId,
            targetRef = request.command.targetRef,
            pins = request.command.pins,
            expectedRevision = request.command.expectedRevision,
            pendingRevision = request.command.expectedRevision + 1,
            createdAt = parts.clock.instant(),
        )
    }

    private fun refuse(
        status: TransactionStatus,
        error: TransitionError,
        reason: String,
    ): Begun.Refused {
        status.setRollbackOnly()
        return Begun.Refused(rejected(error, reason))
    }

    /** An unknown id and a foreign proof look alike (opaque 404); a metadata failure is 503. */
    private fun read(transitionId: UUID): RowRead {
        val found =
            guarded { parts.transactions.run { listOfNotNull(repository.findById(transitionId)) } } ?: return RowRead.Refused(unavailable())
        return found.firstOrNull()?.let(RowRead::Found) ?: RowRead.Refused(rejected(TransitionError.NOT_FOUND, REASON_NOT_FOUND))
    }

    private fun unavailable(): TransitionOutcome = rejected(TransitionError.UNAVAILABLE, REASON_METADATA_UNAVAILABLE)

    /** Metadata failures become null so the caller answers 503; nothing else is caught. */
    private fun <T : Any> guarded(block: () -> T?): T? =
        try {
            block()
        } catch (_: DataAccessException) {
            null
        } catch (_: TransactionException) {
            null
        }

    private sealed interface RowRead {
        data class Found(
            val row: TransitionRow,
        ) : RowRead

        data class Refused(
            val outcome: TransitionOutcome,
        ) : RowRead
    }

    private data class BeginRequest(
        val command: TransitionCommand,
        val context: VerifiedTransitionContext,
        val fenceKeys: List<Digest32>,
        val commandId: Digest32,
        val commandDigest: Digest32,
        val pinsJson: String,
    )

    private data class Recording(
        val request: BeginRequest,
        val transitionId: UUID,
        val secret: String,
        val joined: List<WriteFence>,
    )

    private sealed interface Begun {
        data class Replayed(
            val row: TransitionRow,
        ) : Begun

        data class Refused(
            val outcome: TransitionOutcome,
        ) : Begun

        data class Recorded(
            val row: TransitionRow,
            val unsettled: Set<UUID>,
            val proof: IssuedTransitionProof,
        ) : Begun
    }

    companion object {
        private val BROWSER_CALLERS = setOf(WriteCallerKind.HUMAN, WriteCallerKind.DELEGATED)
        const val REASON_PINS_INVALID = "pins_invalid"
        const val REASON_STALE_REVISION = "stale_revision"
        const val REASON_FENCE_MISSING = "fence_missing"
        const val REASON_COMPETING_CLOSE = "competing_close"
        const val REASON_CLOSE_REPLAYED = "close_replayed"
        const val REASON_DIGEST_MISMATCH = "command_digest_mismatch"
        const val REASON_BINDING_MISMATCH = "binding_mismatch"
        const val REASON_ALREADY_EXCHANGED = "already_exchanged"
        const val REASON_NOT_ELIGIBLE = "not_eligible"
        const val REASON_TRANSITION_FAILED = "transition_failed"
        const val REASON_NOT_FOUND = "not_found"
        const val REASON_PROOF_EXPIRED = "proof_expired"
        const val REASON_CALLER_REFUSED = "caller_refused"
        const val REASON_ADMIN_CANNOT_EXCHANGE = "admin_receipt_cannot_exchange"
        const val REASON_METADATA_UNAVAILABLE = "metadata_unavailable"

        private fun rejected(
            error: TransitionError,
            reason: String,
        ): TransitionOutcome = TransitionOutcome.Rejected(error, reason)

        private fun presenterOf(context: VerifiedTransitionContext): ProofPresenter =
            ProofPresenter(context.clientId, context.callerId, context.subjectId, context.actorId, context.sid, context.verifiedProofDigest)

        /** The status route group follows the namespace: a `system` namespace answers under the System group. */
        private fun audienceOf(row: TransitionRow): TransitionAudience =
            if (row.view.namespace == SYSTEM_NAMESPACE) TransitionAudience.SYSTEM else TransitionAudience.BUSINESS

        const val SYSTEM_NAMESPACE = "system"
    }
}
