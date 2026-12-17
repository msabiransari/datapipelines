package co.datapipelines.application.business

import co.datapipelines.application.business.BusinessAdminPolicy.storedScope
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.ReductionScopeResolution
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionTargetResolver
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import java.time.Instant
import java.util.UUID

/** What the Business metadata gives to the write admission store and to the transition service (#1292 §A.3). */
class BusinessTransitionAdapters internal constructor(
    val liveAuthority: LiveWriteAuthority,
    val targetResolver: TransitionTargetResolver,
    val eligibility: TransitionEligibility,
    val applier: TransitionTargetApplier,
)

/**
 * Verifies the real target of an authority closure on the primary. The first call reads; the second one, under the fence
 * locks, locks the installation row and the command's rows and decides the whole command. An authority is closed only for
 * an administration command that asked for it: an unknown id, a stale revision and a close without such a command are
 * all unverified.
 */
internal class BusinessTransitionTargetResolver(
    private val repos: BusinessRepositories,
    private val join: BusinessReductionJoin,
) : TransitionTargetResolver {
    override fun resolveAuthority(
        authority: ClosureScope.Authority,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): AuthorityScopeResolution {
        val installation =
            if (underFenceLocks) repos.installation.lockInstallationForUpdate() else repos.installation.findInstallation()
        val pending = join.pendingFor(authority)
        val storedScope = if (isBusiness(authority)) storedScopeOf(authority) else null
        val refusal =
            when {
                !isBusiness(authority) -> "non_business_authority_namespace"
                installation == null -> "business_not_installed"
                installation.serviceState != "ENABLED" -> BusinessAdminCore.BUSINESS_DISABLED
                storedScope == null -> "authority_not_found"
                pending == null -> unaskedReason(installation, context)
                underFenceLocks && !join.prepareLocked(pending) -> "business_command_refused"
                else -> null
            }
        return if (refusal != null || storedScope == null) {
            AuthorityScopeResolution.Unverified(refusal ?: "authority_not_found")
        } else {
            AuthorityScopeResolution.Resolved(resolvedScope(pending?.attempt?.command, storedScope))
        }
    }

    /** No Business command removes single operation bindings yet, so nobody may close one here. */
    override fun resolveReduction(
        reduction: ClosureScope.Reduction,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): ReductionScopeResolution = ReductionScopeResolution.Unverified(COMMAND_REQUIRED)

    private fun isBusiness(authority: ClosureScope.Authority): Boolean = authority.namespace == BusinessReductions.BUSINESS_NAMESPACE

    private fun unaskedReason(
        installation: BusinessInstallationRow,
        context: VerifiedTransitionContext,
    ): String = if (installation.authorizationRevision == context.activeRevision) COMMAND_REQUIRED else "authority_revision_stale"

    /** Where the stored target lives; null when no row of the named kind has this id. */
    private fun storedScopeOf(authority: ClosureScope.Authority): BusinessScope? {
        val id = uuidOrNull(authority.ids.first()) ?: return null
        return when (authority.kind) {
            AuthorityKind.GRANT -> repos.grants.findAssignment(id)?.storedScope()
            AuthorityKind.PRINCIPAL -> repos.identity.findPrincipal(id)?.let { BusinessScope.BUSINESS }
            AuthorityKind.CLIENT -> repos.identity.findClient(id)?.let { BusinessScope.BUSINESS }
            AuthorityKind.BINDING, AuthorityKind.UPSTREAM -> null
        }
    }

    /** Ending a membership concerns the principal in one tenant, so that tenant is the scope the caller must cover. */
    private fun resolvedScope(
        command: BusinessAdminCommand?,
        storedScope: BusinessScope,
    ): ResolvedTargetScope {
        val scope = (command as? BusinessAdminCommand.UpsertMembership)?.scope ?: storedScope
        return when (scope.kind) {
            BusinessScopeKind.TENANT -> ResolvedTargetScope.Tenant(BusinessReductions.BUSINESS_NAMESPACE, scope.tenantId.toString())
            BusinessScopeKind.BUSINESS -> ResolvedTargetScope.BusinessWide(BusinessReductions.BUSINESS_NAMESPACE)
        }
    }

    private companion object {
        const val COMMAND_REQUIRED = "business_command_required"
    }
}

/**
 * Says, when a transition is about to complete, whether the stored target still carries the reduction the transition
 * was recorded with. It writes nothing.
 */
internal class BusinessTransitionEligibility(
    private val repos: BusinessRepositories,
) : TransitionEligibility {
    override fun gather(
        transition: TransitionView,
        deadline: Instant,
    ): EligibilityEvidence {
        val installation = repos.installation.findInstallation()
        return when {
            installation == null -> {
                EligibilityEvidence.Unavailable("business_not_installed")
            }

            installation.serviceState != "ENABLED" -> {
                EligibilityEvidence.Unavailable(BusinessAdminCore.BUSINESS_DISABLED)
            }

            else -> {
                EligibilityEvidence.Observed(
                    observedAt = repos.installation.currentDbTime(),
                    eligible = carriesReduction(transition),
                    reason = REDUCTION_CHANGED,
                )
            }
        }
    }

    override fun recheck(
        transition: TransitionView,
        evidence: EligibilityEvidence,
        lockedEpochs: Map<Digest32, Long>,
        now: Instant,
    ): EligibilityVerdict {
        val installation = repos.installation.lockInstallationForShare()
        return when {
            installation == null -> EligibilityVerdict.Unavailable("business_not_installed")
            installation.serviceState != "ENABLED" -> EligibilityVerdict.Unavailable(BusinessAdminCore.BUSINESS_DISABLED)
            evidence !is EligibilityEvidence.Observed -> EligibilityVerdict.Unavailable("evidence_not_ready")
            !carriesReduction(transition) -> EligibilityVerdict.Changed(REDUCTION_CHANGED)
            else -> EligibilityVerdict.Eligible
        }
    }

    /** A session's own transition ends no stored authority; every other one must have its receipt and its ended row. */
    private fun carriesReduction(transition: TransitionView): Boolean {
        if (transition.closedAuthority == null) return true
        val receipt = repos.installation.findCommandReceiptByTransition(transition.transitionId)
        val reference = receipt?.resultRef.orEmpty().split(":")
        val target = reference.firstOrNull()?.let(BusinessReductionTarget::fromWireOrNull)
        val id: UUID? = reference.getOrNull(1)?.let(::uuidOrNull)
        return target != null && id != null && repos.identity.isReduced(target, id)
    }

    private companion object {
        const val REDUCTION_CHANGED = "business_reduction_changed"
    }
}

/** Settles the receipt of a completed reduction in the transition's final transaction. It changes nothing else. */
internal class BusinessTransitionApplier(
    private val repos: BusinessRepositories,
) : TransitionTargetApplier {
    override fun apply(
        transition: TransitionView,
        lockedEpochs: Map<Digest32, Long>,
    ): TargetApplyOutcome {
        val receipt = repos.installation.findCommandReceiptByTransitionForUpdate(transition.transitionId)
        if (receipt != null) {
            repos.installation.settleCommandReceipt(receipt.id, BusinessReceipts.APPLIED, receipt.resultRef, receipt.resultRevision)
        }
        return TargetApplyOutcome.Applied()
    }
}
