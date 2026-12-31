package co.datapipelines.application.transition

import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.ReductionBinding
import co.datapipelines.authorization.ReductionScopeResolution
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.TransitionTargetResolver
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind

/** The authoritative scope of a target at one resolution phase. */
internal sealed interface VerifiedTargetScopeSnapshot {
    data object Session : VerifiedTargetScopeSnapshot

    data class Authority(
        val scopes: Set<ResolvedTargetScope>,
    ) : VerifiedTargetScopeSnapshot

    data class Reduction(
        val byBinding: Map<ReductionBinding, ResolvedTargetScope>,
    ) : VerifiedTargetScopeSnapshot
}

/** Outcome of verifying authoritative target scope coverage before closing fences (#1286 D3). */
internal sealed interface TargetScopeCheck {
    data class Allowed(
        val snapshot: VerifiedTargetScopeSnapshot,
    ) : TargetScopeCheck

    data class Refused(
        val reason: String,
    ) : TargetScopeCheck

    data class Unavailable(
        val reason: String,
    ) : TargetScopeCheck
}

/**
 * Who may ask for a transition, decided from the verified caller before any lookup or fence write (#1286 §A.1, D2).
 *
 * A browser closes only its own session. Administrators are people, and they close an authority or reduction only
 * within their own namespace and owning scope:
 * - `"shared"` namespace is restricted solely to `WriteScopeKind.SYSTEM` callers with [AuthorityKind.UPSTREAM] or
 *   [AuthorityKind.ENTRY_APPROVAL] (#1338); an entry approval lives nowhere else, so no Business, tenant or workspace
 *   caller can close one, whichever side it serves.
 * - [AuthorityKind.UPSTREAM] is forbidden for [WriteScopeKind.TENANT] and [WriteScopeKind.WORKSPACE] callers.
 * - `TENANT(T)` in Business namespace `B` covers only `Tenant(B, T)`; `WORKSPACE(W)` in `"system"` covers only
 *   `Workspace(W)`; `BUSINESS` in `B` covers `BusinessWide(B)` and `Tenant(B, *)`; `SYSTEM` in `"system"` covers
 *   `SystemInstance`, `Workspace(*)`, `SharedUpstream(*)` and `SharedEntryApproval(*)`.
 */
internal object TransitionAuthorityRules {
    const val SYSTEM_NAMESPACE = "system"
    const val SHARED_NAMESPACE = "shared"
    private val BROWSER_CALLERS = setOf(WriteCallerKind.HUMAN, WriteCallerKind.DELEGATED)
    private val BUSINESS_SCOPES = setOf(WriteScopeKind.BUSINESS, WriteScopeKind.TENANT)
    private val SYSTEM_SCOPES = setOf(WriteScopeKind.SYSTEM, WriteScopeKind.WORKSPACE)
    private val RESTRICTED_SCOPES = setOf(WriteScopeKind.TENANT, WriteScopeKind.WORKSPACE)

    /** The authorities the `"shared"` namespace holds: upstream trust and its exact entry approvals (#1338). */
    private val SHARED_KINDS = setOf(AuthorityKind.UPSTREAM, AuthorityKind.ENTRY_APPROVAL)

    fun permits(
        command: TransitionCommand,
        context: VerifiedTransitionContext,
    ): Boolean =
        audienceMatches(context) &&
            when (command.action.proofKind) {
                TransitionProofKind.BROWSER -> ownsSession(command, context)
                TransitionProofKind.ADMIN -> context.callerKind == WriteCallerKind.HUMAN && reaches(command.closure, context)
            }

    fun verifyTargetScope(
        resolver: TransitionTargetResolver,
        closure: ClosureScope,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): TargetScopeCheck =
        when (closure) {
            is ClosureScope.Session -> TargetScopeCheck.Allowed(VerifiedTargetScopeSnapshot.Session)
            is ClosureScope.Authority -> verifyAuthority(resolver, closure, context, underFenceLocks)
            is ClosureScope.Reduction -> verifyReduction(resolver, closure, context, underFenceLocks)
        }

    fun coversAuthority(
        authority: ClosureScope.Authority,
        scopes: Set<ResolvedTargetScope>,
        context: VerifiedTransitionContext,
    ): Boolean = scopes.isNotEmpty() && scopes.all { belongsToAuthority(it, authority) && coversTarget(context, it) }

    fun coversReduction(
        reduction: ClosureScope.Reduction,
        byBinding: Map<ReductionBinding, ResolvedTargetScope>,
        context: VerifiedTransitionContext,
    ): Boolean =
        byBinding.keys == reduction.bindings &&
            byBinding.entries.all { (binding, target) ->
                belongsToReductionNamespace(target, context.namespace) &&
                    matchesBindingPin(binding, target) &&
                    coversTarget(context, target)
            }

    private fun verifyAuthority(
        resolver: TransitionTargetResolver,
        authority: ClosureScope.Authority,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): TargetScopeCheck {
        val resolution =
            try {
                resolver.resolveAuthority(authority, context, underFenceLocks)
            } catch (
                @Suppress("TooGenericExceptionCaught") _: RuntimeException,
            ) {
                return TargetScopeCheck.Unavailable(TransitionCoordinator.REASON_TARGET_UNAVAILABLE)
            }
        return when (resolution) {
            is AuthorityScopeResolution.Unavailable -> {
                TargetScopeCheck.Unavailable(TransitionCoordinator.REASON_TARGET_UNAVAILABLE)
            }

            is AuthorityScopeResolution.Unverified -> {
                TargetScopeCheck.Refused(TransitionCoordinator.REASON_TARGET_OUT_OF_SCOPE)
            }

            is AuthorityScopeResolution.Resolved -> {
                val scopes = resolution.scopes.toSet()
                if (coversAuthority(authority, scopes, context)) {
                    TargetScopeCheck.Allowed(VerifiedTargetScopeSnapshot.Authority(scopes))
                } else {
                    TargetScopeCheck.Refused(TransitionCoordinator.REASON_TARGET_OUT_OF_SCOPE)
                }
            }
        }
    }

    private fun verifyReduction(
        resolver: TransitionTargetResolver,
        reduction: ClosureScope.Reduction,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): TargetScopeCheck {
        val resolution =
            try {
                resolver.resolveReduction(reduction, context, underFenceLocks)
            } catch (
                @Suppress("TooGenericExceptionCaught") _: RuntimeException,
            ) {
                return TargetScopeCheck.Unavailable(TransitionCoordinator.REASON_TARGET_UNAVAILABLE)
            }
        return when (resolution) {
            is ReductionScopeResolution.Unavailable -> {
                TargetScopeCheck.Unavailable(TransitionCoordinator.REASON_TARGET_UNAVAILABLE)
            }

            is ReductionScopeResolution.Unverified -> {
                TargetScopeCheck.Refused(TransitionCoordinator.REASON_TARGET_OUT_OF_SCOPE)
            }

            is ReductionScopeResolution.Resolved -> {
                val byBinding = resolution.byBinding.toMap()
                if (coversReduction(reduction, byBinding, context)) {
                    TargetScopeCheck.Allowed(VerifiedTargetScopeSnapshot.Reduction(byBinding))
                } else {
                    TargetScopeCheck.Refused(TransitionCoordinator.REASON_TARGET_OUT_OF_SCOPE)
                }
            }
        }
    }

    private fun audienceMatches(context: VerifiedTransitionContext): Boolean =
        when (context.audience) {
            TransitionAudience.BUSINESS -> {
                context.namespace != SYSTEM_NAMESPACE && context.namespace != SHARED_NAMESPACE && context.scope in BUSINESS_SCOPES
            }

            TransitionAudience.SYSTEM -> {
                context.namespace == SYSTEM_NAMESPACE && context.scope in SYSTEM_SCOPES
            }
        }

    private fun ownsSession(
        command: TransitionCommand,
        context: VerifiedTransitionContext,
    ): Boolean {
        val closure = command.closure
        return context.sid != null &&
            context.callerKind in BROWSER_CALLERS &&
            closure is ClosureScope.Session &&
            closure.sid == context.sid &&
            actingRuleHolds(command.action, context)
    }

    private fun actingRuleHolds(
        action: TransitionAction,
        context: VerifiedTransitionContext,
    ): Boolean =
        when (action) {
            TransitionAction.ACTING_START, TransitionAction.CONTEXT_SWITCH -> context.actorId == null
            TransitionAction.ACTING_END -> context.actorId != null
            else -> true
        }

    private fun reaches(
        closure: ClosureScope,
        context: VerifiedTransitionContext,
    ): Boolean =
        when (closure) {
            is ClosureScope.Session -> {
                false
            }

            is ClosureScope.Authority -> {
                reachesAuthority(closure, context)
            }

            is ClosureScope.Reduction -> {
                closure.bindings.all { binding -> coversDeclaredPin(context, binding) }
            }
        }

    private fun reachesAuthority(
        closure: ClosureScope.Authority,
        context: VerifiedTransitionContext,
    ): Boolean =
        when {
            closure.namespace == SHARED_NAMESPACE -> {
                context.audience == TransitionAudience.SYSTEM &&
                    context.scope == WriteScopeKind.SYSTEM &&
                    closure.kind in SHARED_KINDS
            }

            closure.kind == AuthorityKind.ENTRY_APPROVAL -> {
                false
            }

            closure.kind == AuthorityKind.UPSTREAM && context.scope in RESTRICTED_SCOPES -> {
                false
            }

            else -> {
                closure.namespace == context.namespace
            }
        }

    private fun coversDeclaredPin(
        context: VerifiedTransitionContext,
        binding: ReductionBinding,
    ): Boolean {
        val pinScope = binding.scope ?: return true
        return when (context.scope) {
            WriteScopeKind.TENANT -> pinScope == WriteScopeKind.TENANT && binding.tenantId == context.tenantId
            WriteScopeKind.WORKSPACE -> pinScope == WriteScopeKind.WORKSPACE && binding.workspaceId == context.workspaceId
            WriteScopeKind.BUSINESS -> pinScope == WriteScopeKind.BUSINESS || pinScope == WriteScopeKind.TENANT
            WriteScopeKind.SYSTEM -> pinScope == WriteScopeKind.SYSTEM || pinScope == WriteScopeKind.WORKSPACE
        }
    }

    private fun belongsToAuthority(
        target: ResolvedTargetScope,
        authority: ClosureScope.Authority,
    ): Boolean =
        when (target) {
            is ResolvedTargetScope.SharedUpstream -> {
                authority.namespace == SHARED_NAMESPACE &&
                    authority.kind == AuthorityKind.UPSTREAM &&
                    authority.ids.size == 1 &&
                    target.providerId == authority.ids.single()
            }

            is ResolvedTargetScope.SharedEntryApproval -> {
                authority.namespace == SHARED_NAMESPACE &&
                    authority.kind == AuthorityKind.ENTRY_APPROVAL &&
                    authority.ids.size == 1 &&
                    target.approvalId == authority.ids.single()
            }

            ResolvedTargetScope.SystemInstance, is ResolvedTargetScope.Workspace -> {
                authority.namespace == SYSTEM_NAMESPACE
            }

            is ResolvedTargetScope.BusinessWide -> {
                authority.namespace == target.namespace
            }

            is ResolvedTargetScope.Tenant -> {
                authority.namespace == target.namespace
            }
        }

    private fun belongsToReductionNamespace(
        target: ResolvedTargetScope,
        namespace: String,
    ): Boolean =
        when (target) {
            is ResolvedTargetScope.SharedUpstream, is ResolvedTargetScope.SharedEntryApproval -> false
            ResolvedTargetScope.SystemInstance, is ResolvedTargetScope.Workspace -> namespace == SYSTEM_NAMESPACE
            is ResolvedTargetScope.BusinessWide -> namespace == target.namespace
            is ResolvedTargetScope.Tenant -> namespace == target.namespace
        }

    private fun matchesBindingPin(
        binding: ReductionBinding,
        target: ResolvedTargetScope,
    ): Boolean =
        when (binding.scope) {
            null -> true
            WriteScopeKind.BUSINESS -> target is ResolvedTargetScope.BusinessWide
            WriteScopeKind.TENANT -> target is ResolvedTargetScope.Tenant && target.tenantId == binding.tenantId
            WriteScopeKind.SYSTEM -> target === ResolvedTargetScope.SystemInstance
            WriteScopeKind.WORKSPACE -> target is ResolvedTargetScope.Workspace && target.workspaceId == binding.workspaceId
        }

    private fun coversTarget(
        context: VerifiedTransitionContext,
        target: ResolvedTargetScope,
    ): Boolean =
        when (context.scope) {
            WriteScopeKind.TENANT -> coversTenantTarget(context, target)
            WriteScopeKind.WORKSPACE -> coversWorkspaceTarget(context, target)
            WriteScopeKind.BUSINESS -> coversBusinessTarget(context, target)
            WriteScopeKind.SYSTEM -> coversSystemTarget(context, target)
        }

    private fun coversTenantTarget(
        context: VerifiedTransitionContext,
        target: ResolvedTargetScope,
    ): Boolean = target is ResolvedTargetScope.Tenant && target.namespace == context.namespace && target.tenantId == context.tenantId

    private fun coversWorkspaceTarget(
        context: VerifiedTransitionContext,
        target: ResolvedTargetScope,
    ): Boolean =
        target is ResolvedTargetScope.Workspace && context.namespace == SYSTEM_NAMESPACE && target.workspaceId == context.workspaceId

    private fun coversBusinessTarget(
        context: VerifiedTransitionContext,
        target: ResolvedTargetScope,
    ): Boolean =
        when (target) {
            is ResolvedTargetScope.BusinessWide -> target.namespace == context.namespace
            is ResolvedTargetScope.Tenant -> target.namespace == context.namespace
            else -> false
        }

    private fun coversSystemTarget(
        context: VerifiedTransitionContext,
        target: ResolvedTargetScope,
    ): Boolean =
        context.namespace == SYSTEM_NAMESPACE &&
            (
                target is ResolvedTargetScope.SystemInstance ||
                    target is ResolvedTargetScope.Workspace ||
                    target is ResolvedTargetScope.SharedUpstream ||
                    target is ResolvedTargetScope.SharedEntryApproval
            )
}
