package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionView
import java.time.Instant

/** A pending transition at its final metadata transaction: its fences as locked, and the evidence read just before. */
internal data class FinalizingTransition(
    val view: TransitionView,
    val evidence: EligibilityEvidence,
    val ownFences: List<TransitionFence>,
    val databaseNow: Instant,
)

/** What the final recheck decided. */
internal sealed interface Revalidation {
    /** The target is active; reopen exactly [reopen] and create the acting session's [provision] in this transaction. */
    data class Apply(
        val reopen: List<TransitionFence>,
        val provision: Digest32?,
    ) : Revalidation

    /** Eligibility or approval changed: commit failed, keep every fence closed and the prior context selected. */
    data class Fail(
        val reason: String,
    ) : Revalidation

    /** Transient uncertainty: roll back, stay pending, retry with fresh checks. */
    data class Retry(
        val reason: String,
    ) : Revalidation
}

/**
 * The final revalidation of a transition, joined to its final metadata transaction (#1286 §A.3). It rechecks the
 * domain eligibility against fresh evidence and the locked epochs, then lets the target applier commit the new context
 * or graph, and only accepts a reopen the action allows: the continuing session of a switch, surviving bindings of a
 * reduction. An acting start provisions exactly one distinct new session fence in its own namespace, and no other
 * action provisions any. Everything else stays closed.
 *
 * Pins and evidence are judged by the primary's clock first. An adapter that throws is uncertain, not ineligible: the
 * transition stays pending and the caller rolls back whatever the adapter wrote.
 */
internal class TransitionRevalidator(
    private val eligibility: TransitionEligibility,
    private val applier: TransitionTargetApplier,
    private val digests: WriteAdmissionDigests,
) {
    fun checkAndApply(
        transition: FinalizingTransition,
        lockedEpochs: Map<Digest32, Long>,
    ): Revalidation {
        val view = transition.view
        val evidence = transition.evidence
        val timed = TransitionTimeRules.refusal(view.pins, evidence, transition.databaseNow)
        return when {
            timed != null -> timed
            evidence is EligibilityEvidence.Observed && !evidence.eligible -> Revalidation.Fail(evidence.reason)
            else -> recheckAndApply(transition, view, lockedEpochs)
        }
    }

    @Suppress("TooGenericExceptionCaught") // An adapter failure is uncertainty, never a verdict.
    private fun recheckAndApply(
        transition: FinalizingTransition,
        view: TransitionView,
        lockedEpochs: Map<Digest32, Long>,
    ): Revalidation =
        try {
            when (val verdict = eligibility.recheck(view, transition.evidence, lockedEpochs, transition.databaseNow)) {
                is EligibilityVerdict.Changed -> Revalidation.Fail(verdict.reason)
                is EligibilityVerdict.Unavailable -> Revalidation.Retry(verdict.reason)
                EligibilityVerdict.Eligible -> applyTarget(transition, view, lockedEpochs)
            }
        } catch (_: RuntimeException) {
            Revalidation.Retry(REASON_ADAPTER_FAILED)
        }

    private fun applyTarget(
        transition: FinalizingTransition,
        view: TransitionView,
        lockedEpochs: Map<Digest32, Long>,
    ): Revalidation =
        when (val applied = applier.apply(view, lockedEpochs)) {
            is TargetApplyOutcome.Changed -> Revalidation.Fail(applied.reason)
            is TargetApplyOutcome.Unavailable -> Revalidation.Retry(applied.reason)
            is TargetApplyOutcome.Applied -> admit(transition, applied)
        }

    private fun admit(
        transition: FinalizingTransition,
        applied: TargetApplyOutcome.Applied,
    ): Revalidation {
        val view = transition.view
        val own = transition.ownFences.associateBy { it.fenceKey }
        val reopenKeys = applied.reopen.map { it to digests.fenceKey(it) }
        val reopenAllowed = reopenKeys.all { (target, key) -> key in own && reopenPermitted(view, target) }
        return when {
            !reopenAllowed -> Revalidation.Fail(REASON_REOPEN_REFUSED)
            !provisionPermitted(view, own.keys, applied.provision) -> Revalidation.Fail(REASON_PROVISION_REFUSED)
            else -> Revalidation.Apply(reopenKeys.map { own.getValue(it.second) }, applied.provision.singleOrNull()?.let(digests::fenceKey))
        }
    }

    private fun provisionPermitted(
        view: TransitionView,
        own: Set<Digest32>,
        provision: Set<FenceTarget>,
    ): Boolean {
        if (view.action != TransitionAction.ACTING_START) return provision.isEmpty()
        val target = provision.singleOrNull() ?: return false
        return target.authorityNamespace == view.namespace &&
            target.dimension == FenceDimension.SESSION &&
            target.stableIds.size == 1 &&
            digests.fenceKey(target) !in own
    }

    private fun reopenPermitted(
        view: TransitionView,
        target: FenceTarget,
    ): Boolean =
        when (view.action) {
            TransitionAction.CONTEXT_SWITCH -> {
                target.dimension == FenceDimension.SESSION && target.stableIds == listOf(view.sid.toString())
            }

            TransitionAction.ACCESS_REDUCTION -> {
                target.dimension == FenceDimension.OPERATION_BINDING
            }

            else -> {
                false
            }
        }

    companion object {
        const val REASON_REOPEN_REFUSED = "reopen_not_permitted"
        const val REASON_PROVISION_REFUSED = "provision_not_permitted"
        const val REASON_ADAPTER_FAILED = "adapter_failed"
    }
}
