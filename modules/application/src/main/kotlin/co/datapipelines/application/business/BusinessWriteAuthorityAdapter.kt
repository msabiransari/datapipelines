package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessGrantStore
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.ReductionScopeResolution
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionTargetResolver
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import java.time.Instant
import java.util.UUID

/**
 * Primary-DB F02 [LiveWriteAuthority] adapter for Business identities, sessions, and assignments (#1292).
 *
 * Runs on the active metadata transaction's connection inside `WriteAdmissionStore.admit` and `close`.
 */
class BusinessLiveWriteAuthority(
    private val grantStore: BusinessGrantStore,
    private val identityRepo: BusinessIdentityRepository,
    private val installationRepo: BusinessInstallationRepository,
    private val assignmentResolver: (WriteAuthorityContext) -> Pair<UUID, UUID?>?,
) : LiveWriteAuthority {
    override fun requireCurrent(
        command: WriteAdmissionCommand,
        lockedEpochs: Map<Digest32, Long>,
    ): LiveAuthorityVerdict {
        val refusal = evaluateAuthority(command.authority)
        if (refusal != null) return refusal
        val expectedTargets = WriteFenceTargets.forAdmission(NAMESPACE_BUSINESS, command.authority)
        return LiveAuthorityVerdict.Current(expectedTargets)
    }

    override fun requireDisclosureAllowed(
        authority: WriteAuthorityContext,
        decisionId: UUID,
    ): LiveAuthorityVerdict {
        val refusal = evaluateAuthority(authority)
        return refusal ?: LiveAuthorityVerdict.Current(WriteFenceTargets.forAdmission(NAMESPACE_BUSINESS, authority))
    }

    override fun invalidateOnClose(
        transitionId: UUID,
        advancedEpochs: Map<Digest32, Long>,
    ) {
        val installation = installationRepo.findInstallation() ?: return
        installationRepo.appendAuditEvent(
            correlationId = transitionId,
            action = "business.fences.closed",
            scope = "installation",
            outcome = "ALLOWED",
            reasonCode = "f02_close",
            beforeRevision = installation.authorizationRevision,
            afterRevision = installation.authorizationRevision,
            detailsJson = """{"closedFenceCount":${advancedEpochs.size}}""",
        )
    }

    private fun evaluateAuthority(authority: WriteAuthorityContext): LiveAuthorityVerdict.Denied? {
        val principalId = parseUuid(authority.subjectId)
        val clientId = parseUuid(authority.clientId)
        val actorId = authority.actorId?.let(::parseUuid)
        val assignmentPair = assignmentResolver(authority)
        val preRefusal =
            when {
                authority.scope != WriteScopeKind.BUSINESS && authority.scope != WriteScopeKind.TENANT -> {
                    LiveAuthorityVerdict.Denied("unsupported_scope_for_business_authority")
                }

                principalId == null -> {
                    LiveAuthorityVerdict.Denied("invalid_subject_id")
                }

                clientId == null -> {
                    LiveAuthorityVerdict.Denied("invalid_client_id")
                }

                authority.actorId != null && actorId == null -> {
                    LiveAuthorityVerdict.Denied("invalid_actor_id")
                }

                assignmentPair == null -> {
                    LiveAuthorityVerdict.Denied("assignment_unresolved")
                }

                else -> {
                    verifyActiveSessionIfPresent(authority)
                }
            }
        if (preRefusal != null) return preRefusal
        val (assignmentId, actorAssignmentId) = requireNotNull(assignmentPair)
        val resolved =
            grantStore.resolve(
                BusinessGrantResolveRequest(
                    principalId = requireNotNull(principalId),
                    clientId = requireNotNull(clientId),
                    audience = authority.audience,
                    assignmentId = assignmentId,
                    actorPrincipalId = actorId,
                    actorAssignmentId = actorAssignmentId,
                ),
            )
        return when (resolved) {
            is BusinessGrantResolution.Rejected -> {
                LiveAuthorityVerdict.Denied(resolved.reason)
            }

            is BusinessGrantResolution.Resolved -> {
                if (resolved.grantRevision != authority.grantRevision) {
                    LiveAuthorityVerdict.Denied("grant_revision_stale")
                } else {
                    null
                }
            }
        }
    }

    private fun verifyActiveSessionIfPresent(authority: WriteAuthorityContext): LiveAuthorityVerdict.Denied? {
        val sid = authority.sid ?: return null
        val session = identityRepo.findSession(sid) ?: return LiveAuthorityVerdict.Denied("session_not_found")
        val installation = installationRepo.findInstallation() ?: return LiveAuthorityVerdict.Denied("business_not_installed")
        val now = installationRepo.currentDbTime()
        return when {
            session.state != "ACTIVE" -> LiveAuthorityVerdict.Denied("session_not_active")
            !session.expiresAt.isAfter(now) -> LiveAuthorityVerdict.Denied("session_expired")
            session.restoreEpoch != installation.restoreEpoch -> LiveAuthorityVerdict.Denied("session_restore_epoch_stale")
            session.sessionRevision != authority.sessionRevision -> LiveAuthorityVerdict.Denied("session_revision_stale")
            session.contextRevision != authority.contextRevision -> LiveAuthorityVerdict.Denied("context_revision_stale")
            else -> null
        }
    }

    private fun parseUuid(raw: String): UUID? = runCatching { UUID.fromString(raw) }.getOrNull()

    private companion object {
        const val NAMESPACE_BUSINESS = "business"
    }
}

/**
 * Primary-DB F02 [TransitionTargetResolver], [TransitionEligibility], and [TransitionTargetApplier] for
 * Business authority removals and reductions (#1292).
 */
class BusinessTransitionTargetResolver(
    private val identityRepo: BusinessIdentityRepository,
    private val installationRepo: BusinessInstallationRepository,
) : TransitionTargetResolver {
    override fun resolveAuthority(
        authority: ClosureScope.Authority,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): AuthorityScopeResolution {
        val installation = installationRepo.findInstallation()
        val targetId = runCatching { UUID.fromString(authority.ids.first()) }.getOrNull()
        val refusal =
            when {
                authority.namespace != NAMESPACE_BUSINESS -> "non_business_authority_namespace"
                installation == null -> "business_not_installed"
                installation.serviceState != "ENABLED" -> "business_disabled"
                targetId == null -> "invalid_authority_id"
                else -> null
            }
        if (refusal != null) return AuthorityScopeResolution.Unverified(refusal)
        if (underFenceLocks && authority.kind == AuthorityKind.PRINCIPAL) {
            identityRepo.lockPrincipalsForUpdate(listOf(requireNotNull(targetId)))
        }
        val resolvedScope =
            context.tenantId?.let { ResolvedTargetScope.Tenant(NAMESPACE_BUSINESS, it) }
                ?: ResolvedTargetScope.BusinessWide(NAMESPACE_BUSINESS)
        return AuthorityScopeResolution.Resolved(resolvedScope)
    }

    override fun resolveReduction(
        reduction: ClosureScope.Reduction,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): ReductionScopeResolution {
        val installation = installationRepo.findInstallation() ?: return ReductionScopeResolution.Unverified("business_not_installed")
        if (installation.serviceState != "ENABLED") {
            return ReductionScopeResolution.Unverified("business_disabled")
        }
        val resolvedScope =
            context.tenantId?.let { ResolvedTargetScope.Tenant(NAMESPACE_BUSINESS, it) }
                ?: ResolvedTargetScope.BusinessWide(NAMESPACE_BUSINESS)
        return ReductionScopeResolution.Resolved(reduction.bindings.associateWith { resolvedScope })
    }

    companion object {
        const val NAMESPACE_BUSINESS = "business"
    }
}

/** Re-verifies Business installation state and commits Business transition settlement inside F02 finalization (#1292). */
class BusinessTransitionEligibility(
    private val installationRepo: BusinessInstallationRepository,
) : TransitionEligibility {
    override fun gather(
        transition: TransitionView,
        deadline: Instant,
    ): EligibilityEvidence {
        val installation =
            installationRepo.findInstallation()
                ?: return EligibilityEvidence.Unavailable("business_not_installed")
        return if (installation.serviceState == "ENABLED") {
            EligibilityEvidence.Observed(
                observedAt = installationRepo.currentDbTime(),
                eligible = true,
                reason = "business_enabled",
            )
        } else {
            EligibilityEvidence.Unavailable("business_disabled")
        }
    }

    override fun recheck(
        transition: TransitionView,
        evidence: EligibilityEvidence,
        lockedEpochs: Map<Digest32, Long>,
        now: Instant,
    ): EligibilityVerdict {
        val installation = installationRepo.findInstallation() ?: return EligibilityVerdict.Unavailable("business_not_installed")
        return when {
            installation.serviceState != "ENABLED" -> EligibilityVerdict.Unavailable("business_disabled")
            evidence !is EligibilityEvidence.Observed || !evidence.eligible -> EligibilityVerdict.Unavailable("evidence_not_ready")
            else -> EligibilityVerdict.Eligible
        }
    }
}

/** Finalizes Business target changes and settles linked `command_receipts` inside F02's final transaction (#1292). */
class BusinessTransitionApplier(
    private val adminExecutor: BusinessAdminExecutor,
    private val onTransitionApplied: (TransitionView, Map<Digest32, Long>) -> Set<FenceTarget> = { _, _ -> emptySet() },
) : TransitionTargetApplier {
    override fun apply(
        transition: TransitionView,
        lockedEpochs: Map<Digest32, Long>,
    ): TargetApplyOutcome {
        val reopen = onTransitionApplied(transition, lockedEpochs)
        adminExecutor.settleTransitionReceipt(
            transitionId = transition.transitionId,
            state = "APPLIED",
            resultRef = "transition:${transition.transitionId}:completed",
            resultRevision = transition.pendingRevision,
        )
        return TargetApplyOutcome.Applied(reopen = reopen)
    }
}
