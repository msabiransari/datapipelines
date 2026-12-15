package co.datapipelines.application.transition

import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind

/**
 * Who may ask for a transition, decided from the verified caller before any lookup or write (#1286 §A.1, D4).
 *
 * A browser closes only its own session. Administrators are people, and they close an authority only in their own
 * namespace: a Business administrator never reaches System, another Business or shared trust, and a System one never
 * reaches a Business. Only an instance-scoped System caller closes the shared upstream trust. The same rule is a CHECK
 * on `write_transitions` (`chk_write_transitions_authority`).
 */
internal object TransitionAuthorityRules {
    const val SYSTEM_NAMESPACE = "system"
    const val SHARED_NAMESPACE = "shared"
    private val BROWSER_CALLERS = setOf(WriteCallerKind.HUMAN, WriteCallerKind.DELEGATED)
    private val BUSINESS_SCOPES = setOf(WriteScopeKind.BUSINESS, WriteScopeKind.TENANT)
    private val SYSTEM_SCOPES = setOf(WriteScopeKind.SYSTEM, WriteScopeKind.WORKSPACE)

    fun permits(
        command: TransitionCommand,
        context: VerifiedTransitionContext,
    ): Boolean =
        audienceMatches(context) &&
            when (command.action.proofKind) {
                TransitionProofKind.BROWSER -> ownsSession(command, context)
                TransitionProofKind.ADMIN -> context.callerKind == WriteCallerKind.HUMAN && reaches(command.closure, context)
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

    /** An authority names its own namespace, so it is checked here; sessions and reductions use the caller's. */
    private fun reaches(
        closure: ClosureScope,
        context: VerifiedTransitionContext,
    ): Boolean =
        closure !is ClosureScope.Authority ||
            closure.namespace == context.namespace ||
            (context.scope == WriteScopeKind.SYSTEM && closure.namespace == SHARED_NAMESPACE)
}
