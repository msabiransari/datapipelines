package co.datapipelines.application.business

import co.datapipelines.application.business.BusinessAdminPolicy.storedScope
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessCommandReceiptRow
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.auth.business.BusinessReductionPin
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
import co.datapipelines.authorization.TransitionAction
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
    internal val holdRecovery: BusinessAssignmentHoldRecovery,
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
    private fun storedScopeOf(authority: ClosureScope.Authority): BusinessScope? =
        when (authority.kind) {
            AuthorityKind.GRANT -> {
                uuidOrNull(authority.ids.first())?.let { repos.grants.findAssignment(it)?.storedScope() }
            }

            AuthorityKind.PRINCIPAL -> {
                uuidOrNull(
                    authority.ids.first(),
                )?.let { repos.identity.findPrincipal(it)?.let { BusinessScope.BUSINESS } }
            }

            AuthorityKind.CLIENT -> {
                uuidOrNull(authority.ids.first())?.let { repos.identity.findClient(it)?.let { BusinessScope.BUSINESS } }
            }

            AuthorityKind.BINDING -> {
                storedBindingScope(authority.ids)
            }

            AuthorityKind.UPSTREAM, AuthorityKind.ENTRY_APPROVAL -> {
                null
            }
        }

    private fun storedBindingScope(ids: List<String>): BusinessScope? {
        val first = ids[0]
        return when {
            first == "membership" -> resolveMembershipBindingScope(ids[1], ids[2])
            first.startsWith("client_admission:") -> resolveAdmissionBindingScope(first.removePrefix("client_admission:"), ids[1])
            else -> null
        }
    }

    private fun resolveMembershipBindingScope(
        principalRaw: String,
        tenantRaw: String,
    ): BusinessScope? {
        val principalId = uuidOrNull(principalRaw)
        val tenantId = uuidOrNull(tenantRaw)
        return if (principalId != null && tenantId != null && repos.identity.findPrincipal(principalId) != null) {
            BusinessScope.tenant(tenantId)
        } else {
            null
        }
    }

    private fun resolveAdmissionBindingScope(
        clientRaw: String,
        principalRaw: String,
    ): BusinessScope? {
        val clientId = uuidOrNull(clientRaw)
        val principalId = uuidOrNull(principalRaw)
        val found =
            clientId != null &&
                principalId != null &&
                repos.identity.findClient(clientId) != null &&
                repos.identity.findPrincipal(principalId) != null
        return if (found) BusinessScope.BUSINESS else null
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
        val installation =
            if (transition.action == TransitionAction.GRANT_REMOVAL) {
                repos.installation.lockInstallationForUpdate()
            } else {
                repos.installation.lockInstallationForShare()
            }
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
        val pin = BusinessReductionPin.parse(receipt?.resultRef) ?: return false
        return repos.identity.matchesReductionPin(pin)
    }

    private companion object {
        const val REDUCTION_CHANGED = "business_reduction_changed"
    }
}

/** Settles the receipt and any now-reconciled tenant hold in the transition's final transaction. */
internal class BusinessTransitionApplier(
    private val repos: BusinessRepositories,
    private val holdRecovery: BusinessAssignmentHoldRecovery,
) : TransitionTargetApplier {
    override fun apply(
        transition: TransitionView,
        lockedEpochs: Map<Digest32, Long>,
    ): TargetApplyOutcome {
        val held = heldAssignment(transition)
        held?.let { repos.identity.lockPrincipalsForUpdate(listOf(it.principalId)) }
        val receipt = repos.installation.findCommandReceiptByTransitionForUpdate(transition.transitionId)
        if (receipt != null) {
            repos.installation.settleCommandReceipt(receipt.id, BusinessReceipts.APPLIED, receipt.resultRef, receipt.resultRevision)
            if (held != null && holdRecovery.releaseInFinalizer(held, receipt)) releaseTenantHold(transition, receipt, held)
        }
        return TargetApplyOutcome.Applied()
    }

    private fun heldAssignment(transition: TransitionView): BusinessAssignmentRow? =
        transition.closedAuthority
            ?.takeIf { transition.action == TransitionAction.GRANT_REMOVAL && it.kind == AuthorityKind.GRANT }
            ?.id
            ?.let(::uuidOrNull)
            ?.let(repos.grants::findAssignment)
            ?.takeIf { it.holdAssignmentId != null }

    private fun releaseTenantHold(
        transition: TransitionView,
        receipt: BusinessCommandReceiptRow,
        grant: BusinessAssignmentRow,
    ) {
        val pin = BusinessReductionPin.parse(receipt.resultRef) ?: return
        if (pin.target != BusinessReductionTarget.ASSIGNMENT || pin.id != grant.id) return
        val tenantId = checkNotNull(grant.tenantId)
        val tenantAssignments = repos.grants.tenantAssignments
        val surviving = tenantAssignments.releaseIfSettled(grant.principalId, tenantId, transition.transitionId) ?: return
        val updated = repos.installation.advanceRevision()
        val auditId =
            repos.installation.appendAuditEvent(
                correlationId = receipt.correlationId,
                action = "business.assignment_hold.released",
                scope = "tenant",
                outcome = AuditOutcome.ALLOWED.name,
                reasonCode = "assignment_intervals_reconciled",
                callerId = receipt.callerPrincipalId.toString(),
                subjectPrincipalId = grant.principalId,
                actorPrincipalId = receipt.actorPrincipalId,
                tenantId = tenantId,
                beforeRevision = updated.authorizationRevision - 1,
                afterRevision = updated.authorizationRevision,
                evidenceRef = receipt.id.toString(),
                detailsJson = surviving.joinToString(",", "{\"surviving_assignment_ids\":[", "]}") { "\"$it\"" },
            )
        tenantAssignments.recordRelease(receipt.id, auditId)
    }
}
