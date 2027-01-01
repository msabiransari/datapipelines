package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.Digest32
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
import co.datapipelines.authorization.TransitionTargetResolver
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriteFence
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import org.springframework.transaction.TransactionStatus
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** Domain adapters wired into [TransitionCoordinator] and [TransitionExchange]. */
internal class TransitionAdapters(
    val eligibility: TransitionEligibility,
    val targetResolver: TransitionTargetResolver,
    val issuance: CredentialIssuance,
)

/** The pieces a [TransitionCoordinator] is assembled from (all application or authorization types). */
internal class TransitionParts(
    val transactions: MetadataTransactions,
    val repository: TransitionRepository,
    val work: RecoveryWorkRepository,
    val admissionFactory: WriteAdmissionRuntimeFactory,
    val admissionStore: WriteAdmissionStore,
    val digests: TransitionDigests,
    val finalizer: TransitionFinalizer,
    val adapters: TransitionAdapters,
    val clock: Clock = Clock.systemUTC(),
    val proofTtl: Duration = WriteRecoveryLimits.MAX_PROOF_TTL,
) {
    val eligibility: TransitionEligibility get() = adapters.eligibility
    val targetResolver: TransitionTargetResolver get() = adapters.targetResolver
    val issuance: CredentialIssuance get() = adapters.issuance
    val admissionRepository: WriteAdmissionRepository get() = admissionFactory.repository
    val admissionDigests: WriteAdmissionDigests get() = admissionFactory.digests
    val recorder: TransitionRecorder = TransitionRecorder(repository, admissionFactory.repository, work)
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
) : ConditionalTransitions {
    private val repository get() = parts.repository
    private val exchange = TransitionExchange(parts)

    override fun begin(
        command: TransitionCommand,
        verifiedContext: VerifiedTransitionContext,
    ): TransitionOutcome = beginWith(command, verifiedContext, null)

    override fun beginIf(
        command: TransitionCommand,
        verifiedContext: VerifiedTransitionContext,
        condition: RecordingCondition,
    ): TransitionOutcome = beginWith(command, verifiedContext, condition)

    private fun beginWith(
        command: TransitionCommand,
        verifiedContext: VerifiedTransitionContext,
        condition: RecordingCondition?,
    ): TransitionOutcome {
        if (!TransitionAuthorityRules.permits(command, verifiedContext)) return rejected(TransitionError.NOT_ALLOWED, REASON_CALLER_REFUSED)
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
                condition,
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
        val read =
            when (val read = read(transitionId)) {
                is RowRead.Found -> read.timed
                is RowRead.Refused -> return read.outcome
            }
        return proofRefusal(read, proof) ?: progress(read.row, proof = null)
    }

    override fun complete(
        transitionId: UUID,
        proof: TransitionProof,
    ): TransitionOutcome =
        when (val read = read(transitionId)) {
            is RowRead.Refused -> read.outcome
            is RowRead.Found -> completeVerified(read.timed, proof)
        }

    private fun completeVerified(
        initial: TimedTransition,
        proof: TransitionProof,
    ): TransitionOutcome {
        proofRefusal(initial, proof)?.let { return it }
        if (proof.kind != TransitionProofKind.BROWSER) return rejected(TransitionError.NOT_ALLOWED, REASON_ADMIN_CANNOT_EXCHANGE)
        val row = initial.row
        if (row.state != TransitionLifecycle.PENDING) return exchangeOrProgress(row)
        return when (val result = guarded { parts.finalizer.finalize(row.transitionId) }) {
            null -> unavailable()
            is FinalizeResult.Finished -> exchangeOrProgress(result.row)
            is FinalizeResult.NotReady -> progress(result.row, proof = null)
            is FinalizeResult.Deferred -> rejected(TransitionError.UNAVAILABLE, result.reason)
            FinalizeResult.Missing -> rejected(TransitionError.NOT_FOUND, REASON_NOT_FOUND)
        }
    }

    private fun exchangeOrProgress(row: TransitionRow): TransitionOutcome =
        if (row.state == TransitionLifecycle.COMPLETED && row.view.action.exchangesCredential) {
            guarded { exchange.exchange(row) } ?: unavailable()
        } else {
            progress(row, proof = null)
        }

    /**
     * Tries the synchronous completion of a transition with nothing to wait for. Whatever keeps it pending, the caller
     * gets the proof: it is returned only here and cannot be read again.
     */
    private fun afterRecord(begun: Begun.Recorded): TransitionOutcome {
        val result = if (begun.unsettled.isEmpty()) guarded { parts.finalizer.finalize(begun.row.transitionId) } else null
        val row = if (result is FinalizeResult.Finished) result.row else begun.row
        return progress(row, begun.proof)
    }

    private fun beginLocked(
        status: TransactionStatus,
        request: BeginRequest,
    ): Begun {
        repository.lockCommand(parts.digests.advisoryKey(request.commandId))
        repository.findByCommandId(request.commandId)?.let { return replay(status, it, request) }
        return when (val initial = verifyTargetScope(request, underFenceLocks = false)) {
            is TargetScopeCheck.Refused -> refuse(status, TransitionError.NOT_ALLOWED, initial.reason)
            is TargetScopeCheck.Unavailable -> refuse(status, TransitionError.UNAVAILABLE, initial.reason)
            is TargetScopeCheck.Allowed -> beginWithVerifiedScope(status, request, initial.snapshot)
        }
    }

    private fun beginWithVerifiedScope(
        status: TransactionStatus,
        request: BeginRequest,
        initialSnapshot: VerifiedTargetScopeSnapshot,
    ): Begun {
        val context = request.context
        val command = request.command
        return when {
            command.expectedRevision != context.activeRevision -> {
                refuse(status, TransitionError.CONTEXT_CHANGED, REASON_STALE_REVISION)
            }

            command.action == TransitionAction.CONTEXT_SWITCH && command.targetRef == context.activeTargetRef -> {
                Begun.Refused(TransitionOutcome.Unchanged(context.activeRevision))
            }

            else -> {
                closeAndRecord(status, request, initialSnapshot)
            }
        }
    }

    private fun verifyTargetScope(
        request: BeginRequest,
        underFenceLocks: Boolean,
    ): TargetScopeCheck =
        TransitionAuthorityRules.verifyTargetScope(
            parts.targetResolver,
            request.command.closure,
            request.context,
            underFenceLocks,
        )

    private fun closeAndRecord(
        status: TransactionStatus,
        request: BeginRequest,
        initialSnapshot: VerifiedTargetScopeSnapshot,
    ): Begun {
        request.fenceKeys.forEach(parts.admissionRepository::insertFence)
        val locked = parts.admissionRepository.lockFencesForUpdate(request.fenceKeys)
        if (locked.size != request.fenceKeys.size) return refuse(status, TransitionError.UNAVAILABLE, REASON_FENCE_MISSING)
        lockedRefusal(status, request, initialSnapshot)?.let { return it }
        val (shut, open) = locked.partition(WriteFence::closed)
        val found = ClosedFences.classify(request.command.action, shut, repository.claimsOn(shut.map { it.fenceKey }))
        val browserOnShut = shut.isNotEmpty() && request.command.action.proofKind == TransitionProofKind.BROWSER
        return when {
            browserOnShut || found.contested -> {
                refuse(status, TransitionError.CONFLICT, REASON_COMPETING_CLOSE)
            }

            open.isEmpty() && found.takeover.isEmpty() -> {
                record(Recording(request, UUID.randomUUID(), parts.digests.newSecret(), found.joined), emptyMap(), emptySet())
            }

            else -> {
                closeOpenFencesAndRecord(
                    status,
                    Recording(request, UUID.randomUUID(), parts.digests.newSecret(), found.joined),
                    open,
                    found,
                )
            }
        }
    }

    /** The last word on scope and condition, under the fence locks. */
    private fun lockedRefusal(
        status: TransactionStatus,
        request: BeginRequest,
        initialSnapshot: VerifiedTargetScopeSnapshot,
    ): Begun.Refused? {
        val check = verifyTargetScope(request, underFenceLocks = true)
        if (check is TargetScopeCheck.Unavailable) return refuse(status, TransitionError.UNAVAILABLE, check.reason)
        if (check !is TargetScopeCheck.Allowed || check.snapshot != initialSnapshot) {
            return refuse(status, TransitionError.NOT_ALLOWED, REASON_TARGET_SCOPE_DRIFT)
        }
        return request.condition?.let { conditionRefusal(status, request.fenceKeys, it) }
    }

    /**
     * Asks the caller's condition in the store's lock order: the fences are locked, so the unsettled admissions under them can
     * only settle, and they are locked before whatever row the condition holds.
     */
    private fun conditionRefusal(
        status: TransactionStatus,
        fenceKeys: List<Digest32>,
        condition: RecordingCondition,
    ): Begun.Refused? {
        repository.lockAdmissionStates(parts.admissionRepository.findAdmittedDecisionIdsForFences(fenceKeys).sorted())
        return when (condition.decide()) {
            RecordingDecision.ALLOWED -> null
            RecordingDecision.REFUSED -> refuse(status, TransitionError.NOT_ALLOWED, REASON_CONDITION_REFUSED)
            RecordingDecision.UNAVAILABLE -> refuse(status, TransitionError.UNAVAILABLE, REASON_METADATA_UNAVAILABLE)
        }
    }

    private fun closeOpenFencesAndRecord(
        status: TransactionStatus,
        recording: Recording,
        open: List<WriteFence>,
        found: ClosedFences,
    ): Begun {
        var recorded: Begun? = null
        val closed =
            parts.admissionStore.closeJoining(
                recording.transitionId,
                open.associate { it.fenceKey to it.epoch },
                takeoverFailedFences = found.takeover,
            ) { done ->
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
        val kind = request.command.action.proofKind
        val proofDigest = parts.digests.proofDigest(kind, recording.transitionId, context.namespace, presenterOf(context), recording.secret)
        val recorded =
            parts.recorder.record(
                NewTransition(
                    view = viewOf(recording.transitionId, request),
                    commandId = request.commandId,
                    commandDigest = request.commandDigest,
                    pinsJson = request.pinsJson,
                    originalProofDigest = parts.digests.originalProofDigest(context.verifiedProofDigest),
                    proof = NewProof(kind, proofDigest, parts.proofTtl),
                ),
                advanced,
                recording.joined,
                closedUnsettled,
            )
        val stored = requireNotNull(recorded.row.proof) { "a public transition stores its proof" }
        return Begun.Recorded(recorded.row, recorded.unsettled, IssuedTransitionProof(kind, recording.secret, stored.expiresAt))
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

    /**
     * Opaque 404 for a proof that does not match; 401 only for a matching one expired on the primary's clock. A private
     * OAuth closure has no proof, so it answers 404 before any credential is compared.
     */
    private fun proofRefusal(
        read: TimedTransition,
        proof: TransitionProof,
    ): TransitionOutcome? {
        val row = read.row
        val stored = row.proof ?: return rejected(TransitionError.NOT_FOUND, REASON_NOT_FOUND)
        val presented = parts.digests.proofDigest(proof.kind, row.transitionId, row.view.namespace, proof.presenter, proof.secret())
        val matches = proof.kind == stored.kind && TransitionDigests.same(presented, stored.digest)
        return when {
            !matches -> rejected(TransitionError.NOT_FOUND, REASON_NOT_FOUND)
            !read.databaseNow.isBefore(stored.expiresAt) -> rejected(TransitionError.INVALID_TOKEN, REASON_PROOF_EXPIRED)
            else -> null
        }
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
            closedAuthority = (request.command.closure as? ClosureScope.Authority)?.closed(),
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
            guarded { parts.transactions.run { listOfNotNull(repository.findTimed(transitionId)) } }
                ?: return RowRead.Refused(unavailable())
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
            val timed: TimedTransition,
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
        val condition: RecordingCondition?,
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
        const val REASON_TARGET_OUT_OF_SCOPE = "target_out_of_scope"
        const val REASON_TARGET_SCOPE_DRIFT = "target_scope_changed"
        const val REASON_CONDITION_REFUSED = "condition_refused"
        const val REASON_TARGET_UNAVAILABLE = "target_scope_unavailable"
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
            if (row.view.namespace == TransitionAuthorityRules.SYSTEM_NAMESPACE) TransitionAudience.SYSTEM else TransitionAudience.BUSINESS
    }
}
