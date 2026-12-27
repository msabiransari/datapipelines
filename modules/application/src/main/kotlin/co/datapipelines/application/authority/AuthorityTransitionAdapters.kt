package co.datapipelines.application.authority

import co.datapipelines.application.business.BusinessAssignmentHoldRecovery
import co.datapipelines.application.business.BusinessTransitionAdapters
import co.datapipelines.application.registry.RegistryTransitionApplier
import co.datapipelines.application.registry.RegistryTransitionEligibility
import co.datapipelines.application.registry.RegistryTransitionTargetResolver
import co.datapipelines.application.transition.OauthClosing
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.ReductionScopeResolution
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionTargetResolver
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteScopeKind
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * The adapters of the ONE transition service that serves `#1292`'s reductions and the registry's closures (#1293 round 2,
 * R2-D2). Each call is routed to the side that owns it: a closure a registry command asked for, and a transition recorded
 * under a `registry:` target, are the registry's; everything else is Business's when Business is bound, and refused when
 * it is not. No Business table is read with Business off.
 */
class AuthorityTransitionAdapters internal constructor(
    private val registryResolver: RegistryTransitionTargetResolver,
    private val registryEligibility: RegistryTransitionEligibility,
    private val registryApplier: RegistryTransitionApplier,
) {
    private val business = AtomicReference<BusinessTransitionAdapters?>(null)
    private val systemWrites = AtomicReference<LiveWriteAuthority?>(null)
    private val businessOauthWrites = AtomicReference<LiveWriteAuthority?>(null)

    /** Binds `#1292`'s adapters once, during assembly, before the first command. */
    internal fun bindBusiness(adapters: BusinessTransitionAdapters) {
        check(business.compareAndSet(null, adapters)) { "The Business adapters are bound once" }
    }

    /** Binds the authority of writes under System OAuth grants once, during assembly (#1239 §A.4); it needs no Business. */
    fun bindSystemWrites(authority: LiveWriteAuthority) {
        check(systemWrites.compareAndSet(null, authority)) { "The System write authority is bound once" }
    }

    /**
     * Binds the authority of Business writes under OAuth grants once, during assembly and after Business itself (#1239 §A.4).
     * [over] gets the authority #1292 delivered, which keeps every write without such a grant.
     */
    fun bindBusinessWrites(over: (LiveWriteAuthority) -> LiveWriteAuthority) {
        val ordinary = checkNotNull(business.get()) { "Business is bound before its OAuth writes" }.liveAuthority
        check(businessOauthWrites.compareAndSet(null, over(ordinary))) { "The Business OAuth write authority is bound once" }
    }

    /** Dynamically resolves the Business work source after Business binds to the shared transition service. */
    fun businessHoldRecovery(): BusinessAssignmentHoldRecovery? = business.get()?.holdRecovery

    val targetResolver: TransitionTargetResolver =
        object : TransitionTargetResolver {
            override fun resolveAuthority(
                authority: ClosureScope.Authority,
                context: VerifiedTransitionContext,
                underFenceLocks: Boolean,
            ): AuthorityScopeResolution =
                when {
                    registryResolver.owns(authority) -> registryResolver.resolveAuthority(authority, context, underFenceLocks)
                    else -> business.get()?.targetResolver?.resolveAuthority(authority, context, underFenceLocks) ?: notOwned()
                }

            override fun resolveReduction(
                reduction: ClosureScope.Reduction,
                context: VerifiedTransitionContext,
                underFenceLocks: Boolean,
            ): ReductionScopeResolution =
                business.get()?.targetResolver?.resolveReduction(reduction, context, underFenceLocks)
                    ?: ReductionScopeResolution.Unverified(NOT_OWNED)
        }

    val eligibility: TransitionEligibility =
        object : TransitionEligibility {
            override fun gather(
                transition: TransitionView,
                deadline: Instant,
            ): EligibilityEvidence =
                when {
                    isRegistry(transition) -> registryEligibility.gather(transition, deadline)
                    else -> business.get()?.eligibility?.gather(transition, deadline) ?: EligibilityEvidence.Unavailable(NOT_OWNED)
                }

            override fun recheck(
                transition: TransitionView,
                evidence: EligibilityEvidence,
                lockedEpochs: Map<Digest32, Long>,
                now: Instant,
            ): EligibilityVerdict =
                when {
                    isRegistry(transition) -> {
                        registryEligibility.recheck(transition, evidence, lockedEpochs, now)
                    }

                    else -> {
                        business.get()?.eligibility?.recheck(transition, evidence, lockedEpochs, now)
                            ?: EligibilityVerdict.Unavailable(NOT_OWNED)
                    }
                }
        }

    val applier: TransitionTargetApplier =
        TransitionTargetApplier { transition, lockedEpochs ->
            when {
                isRegistry(transition) -> registryApplier.apply(transition, lockedEpochs)
                else -> business.get()?.applier?.apply(transition, lockedEpochs) ?: TargetApplyOutcome.Unavailable(NOT_OWNED)
            }
        }

    /**
     * The live authority of a write, asked of the side its scope belongs to: a workspace or System write of the System
     * adapter, a tenant or Business write of Business. A side that is not bound admits nothing.
     */
    val liveAuthority: LiveWriteAuthority =
        object : LiveWriteAuthority {
            override fun requireCurrent(
                command: WriteAdmissionCommand,
                lockedEpochs: Map<Digest32, Long>,
            ): LiveAuthorityVerdict =
                ownerOf(command.authority)?.requireCurrent(command, lockedEpochs) ?: LiveAuthorityVerdict.Unavailable(NOT_OWNED)

            override fun requireDisclosureAllowed(
                authority: WriteAuthorityContext,
                decisionId: UUID,
            ): LiveAuthorityVerdict =
                ownerOf(authority)?.requireDisclosureAllowed(authority, decisionId) ?: LiveAuthorityVerdict.Unavailable(NOT_OWNED)

            override fun invalidateOnClose(
                transitionId: UUID,
                advancedEpochs: Map<Digest32, Long>,
            ) {
                // A registry command and a System OAuth closure record their own close; Business records what nobody else did.
                if (registryResolver.isBusy() || OauthClosing.side() == OauthSide.SYSTEM) return
                business.get()?.liveAuthority?.invalidateOnClose(transitionId, advancedEpochs)
            }
        }

    private fun ownerOf(authority: WriteAuthorityContext): LiveWriteAuthority? =
        when (authority.scope) {
            WriteScopeKind.SYSTEM, WriteScopeKind.WORKSPACE -> systemWrites.get()
            WriteScopeKind.BUSINESS, WriteScopeKind.TENANT -> businessOauthWrites.get() ?: business.get()?.liveAuthority
        }

    private fun isRegistry(transition: TransitionView): Boolean = transition.targetRef.startsWith(REGISTRY_TARGET_PREFIX)

    private fun notOwned() = AuthorityScopeResolution.Unverified(NOT_OWNED)

    companion object {
        /** Every transition a registry command records names itself with this prefix. */
        const val REGISTRY_TARGET_PREFIX = "registry:"
        const val NOT_OWNED = "authority_not_owned"
    }
}
