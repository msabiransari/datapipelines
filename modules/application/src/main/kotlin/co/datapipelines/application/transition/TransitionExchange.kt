package co.datapipelines.application.transition

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.WriteFence
import java.time.Instant

/**
 * The single credential exchange of a completed switch or acting start (#1286 §A.3). Fresh eligibility is gathered
 * outside any transaction; everything else is decided in one transaction that locks in the global order: the command,
 * the fences in byte order, the transition row.
 *
 * Under those locks the session the credential is for must still be open at the epoch this transition gave it: the
 * continuing session of a switch at its advanced epoch, or the acting session an acting start provisioned at epoch 1.
 * The proof, the pins and the evidence are judged by the metadata primary's clock. Any refusal and any adapter failure
 * rolls the transaction back, so `exchanged_at` is consumed only together with an issued authorization.
 */
internal class TransitionExchange(
    private val parts: TransitionParts,
) {
    private val repository get() = parts.repository

    fun exchange(row: TransitionRow): TransitionOutcome {
        val evidence = gather(row)
        return parts.transactions.run { status ->
            exchangeLocked(row, evidence).also { if (it !is TransitionOutcome.Completed) status.setRollbackOnly() }
        }
    }

    @Suppress("TooGenericExceptionCaught") // An adapter failure is uncertainty, never eligibility.
    private fun gather(row: TransitionRow): EligibilityEvidence =
        try {
            parts.eligibility.gather(row.view, parts.clock.instant().plus(TransitionFinalizer.EVIDENCE_BOUND))
        } catch (_: RuntimeException) {
            EligibilityEvidence.Unavailable(TransitionFinalizer.REASON_EVIDENCE_FAILED)
        }

    private fun exchangeLocked(
        row: TransitionRow,
        evidence: EligibilityEvidence,
    ): TransitionOutcome {
        repository.lockCommand(parts.digests.advisoryKey(row.commandId))
        val recorded = repository.fencesOf(row.transitionId)
        val keys = (recorded.map { it.fenceKey } + listOfNotNull(row.provisionedFenceKey)).distinct().sorted()
        val fences = parts.admissionRepository.lockFencesForShare(keys).associateBy { it.fenceKey }
        val locked = requireNotNull(repository.findById(row.transitionId, forUpdate = true))
        val now = parts.admissionRepository.currentDatabaseTime()
        return when {
            locked.proof == null || !now.isBefore(locked.proof.expiresAt) -> {
                rejected(TransitionError.INVALID_TOKEN, TransitionCoordinator.REASON_PROOF_EXPIRED)
            }

            !sessionOpen(locked, recorded, fences) -> {
                rejected(TransitionError.CONTEXT_CHANGED, REASON_SESSION_CLOSED)
            }

            else -> {
                timeOrEligibilityRefusal(locked, evidence, fences, now) ?: redeem(locked)
            }
        }
    }

    /** The session the credential serves is open at exactly the epoch this transition left it at. */
    private fun sessionOpen(
        locked: TransitionRow,
        recorded: List<TransitionFence>,
        fences: Map<Digest32, WriteFence>,
    ): Boolean {
        val own = recorded.singleOrNull() ?: return false
        val initiating = fences[own.fenceKey] ?: return false
        return when (locked.view.action) {
            TransitionAction.CONTEXT_SWITCH -> {
                !initiating.closed && initiating.epoch == own.advancedEpoch
            }

            TransitionAction.ACTING_START -> {
                val acting = locked.provisionedFenceKey?.let(fences::get)
                initiating.closed && acting != null && !acting.closed && acting.epoch == PROVISIONED_EPOCH
            }

            else -> {
                false
            }
        }
    }

    private fun timeOrEligibilityRefusal(
        locked: TransitionRow,
        evidence: EligibilityEvidence,
        fences: Map<Digest32, WriteFence>,
        now: Instant,
    ): TransitionOutcome? =
        when (val timed = TransitionTimeRules.refusal(locked.view.pins, evidence, now)) {
            is Revalidation.Fail -> {
                rejected(TransitionError.CONTEXT_CHANGED, timed.reason)
            }

            is Revalidation.Retry -> {
                rejected(TransitionError.UNAVAILABLE, timed.reason)
            }

            else -> {
                if (evidence is EligibilityEvidence.Observed && !evidence.eligible) {
                    rejected(TransitionError.CONTEXT_CHANGED, TransitionCoordinator.REASON_NOT_ELIGIBLE)
                } else {
                    recheckRefusal(locked, evidence, fences.mapValues { it.value.epoch }, now)
                }
            }
        }

    @Suppress("TooGenericExceptionCaught") // An adapter failure is uncertainty: nothing is consumed and the caller retries.
    private fun recheckRefusal(
        locked: TransitionRow,
        evidence: EligibilityEvidence,
        epochs: Map<Digest32, Long>,
        now: Instant,
    ): TransitionOutcome? =
        try {
            when (val verdict = parts.eligibility.recheck(locked.view, evidence, epochs, now)) {
                is EligibilityVerdict.Unavailable -> rejected(TransitionError.UNAVAILABLE, verdict.reason)
                is EligibilityVerdict.Changed -> rejected(TransitionError.CONTEXT_CHANGED, verdict.reason)
                EligibilityVerdict.Eligible -> null
            }
        } catch (_: RuntimeException) {
            rejected(TransitionError.UNAVAILABLE, TransitionRevalidator.REASON_ADAPTER_FAILED)
        }

    /** Consumes `exchanged_at` and authorizes the one issuance; the compare-and-set rechecks the proof's expiry itself. */
    @Suppress("TooGenericExceptionCaught") // As above: a throwing issuance rolls the consumed exchange back.
    private fun redeem(locked: TransitionRow): TransitionOutcome {
        if (repository.markExchanged(locked.transitionId) != 1) {
            val expired = locked.proof?.expiresAt?.let { !parts.admissionRepository.currentDatabaseTime().isBefore(it) } ?: true
            return if (expired) {
                rejected(TransitionError.INVALID_TOKEN, TransitionCoordinator.REASON_PROOF_EXPIRED)
            } else {
                rejected(TransitionError.CONFLICT, TransitionCoordinator.REASON_ALREADY_EXCHANGED)
            }
        }
        return try {
            TransitionOutcome.Completed(locked.transitionId, locked.activeRevision, issuance = parts.issuance.authorize(locked.view))
        } catch (_: RuntimeException) {
            rejected(TransitionError.UNAVAILABLE, TransitionRevalidator.REASON_ADAPTER_FAILED)
        }
    }

    private fun rejected(
        error: TransitionError,
        reason: String,
    ): TransitionOutcome = TransitionOutcome.Rejected(error, reason)

    companion object {
        const val REASON_SESSION_CLOSED = "session_closed"

        /** The epoch a provisioned fence starts at; any later close moves it on. */
        const val PROVISIONED_EPOCH = 1L
    }
}
