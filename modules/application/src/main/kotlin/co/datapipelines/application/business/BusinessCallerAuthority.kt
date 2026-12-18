package co.datapipelines.application.business

import co.datapipelines.application.business.BusinessAdminPolicy.storedScope
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessControlledAuthority
import co.datapipelines.authorization.BusinessControlledAuthorityAnswer
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessScope
import java.util.UUID

/** Whether the caller may run the command; [Authorized.conferring] holds each stored assignment that alone confers it. */
internal sealed interface CallerVerdict {
    data class Authorized(
        val conferring: List<BusinessAssignmentRow> = emptyList(),
    ) : CallerVerdict

    data class Refused(
        val failure: OpResult.Fail,
    ) : CallerVerdict
}

/**
 * Derives what a caller may do from stored rows at database time (#1292 §A.3). Nothing the caller says about itself is
 * read: the proof names who asks, and the primary answers. An unknown caller, a disabled one, an expired grant and a
 * missing permission are refused with one and the same answer.
 */
internal class BusinessCallerAuthority(
    private val grants: BusinessGrantRepository,
    private val controlled: BusinessControlledAuthority,
) {
    fun verify(facts: CommandFacts): CallerVerdict {
        val command = facts.attempt.command
        val verdict =
            when (val required = BusinessAdminPolicy.requiredAuthority(command)) {
                is RequiredAuthority.Stored -> verifyStored(facts, required.permissionCode)
                RequiredAuthority.BuiltInRole -> verifyBuiltInRole(facts)
                is RequiredAuthority.Controlled -> verifyControlled(facts, required.kind)
            }
        if (verdict is CallerVerdict.Refused) return verdict
        val actorRefusal = actorRefusal(facts) ?: return verdict
        return CallerVerdict.Refused(actorRefusal)
    }

    /** What the controlled authority's answer means for this one [kind]; null when the principal holds it. */
    fun controlledRefusal(
        kind: BusinessControlledAuthorityKind,
        principalId: UUID,
        scope: BusinessScope,
        notHeld: String = CALLER_NOT_AUTHORIZED,
    ): OpResult.Fail? =
        when (controlled.check(kind, principalId, scope)) {
            BusinessControlledAuthorityAnswer.Held -> null
            BusinessControlledAuthorityAnswer.NotHeld -> OpResult.Fail(BusinessError.DENIED, notHeld)
            is BusinessControlledAuthorityAnswer.Unavailable -> OpResult.Fail(BusinessError.IMPAIRED, kind.unconfiguredReason)
        }

    private fun verifyStored(
        facts: CommandFacts,
        permissionCode: String,
    ): CallerVerdict {
        val command = facts.attempt.command
        val conferring = grants.findConferringAssignments(facts.attempt.proof.callerPrincipalId, permissionCode)
        if (conferring.isEmpty()) return notAuthorized()
        return when (command) {
            // The granted scope and interval are refused with reasons of their own, against these same assignments.
            is BusinessAdminCommand.GrantAssignment -> CallerVerdict.Authorized(conferring)

            is BusinessAdminCommand.RevokeAssignment -> verifyStoredTarget(facts, command.targetScope, conferring)

            is BusinessAdminCommand.DisableAssignment -> verifyStoredTarget(facts, command.targetScope, conferring)

            else -> covering(conferring, command.scope).let { if (it.isEmpty()) notAuthorized() else CallerVerdict.Authorized(it) }
        }
    }

    /** The target's own row decides: one that is unknown, elsewhere or mislabelled is the same unknown assignment. */
    private fun verifyStoredTarget(
        facts: CommandFacts,
        typedScope: BusinessScope,
        conferring: List<BusinessAssignmentRow>,
    ): CallerVerdict {
        val storedScope = facts.assignment?.storedScope()
        val covering = storedScope?.let { covering(conferring, it) }.orEmpty()
        return if (covering.isEmpty() || storedScope != typedScope) {
            CallerVerdict.Refused(OpResult.Fail(BusinessError.CONCEALED, ASSIGNMENT_NOT_FOUND))
        } else {
            CallerVerdict.Authorized(covering)
        }
    }

    private fun covering(
        conferring: List<BusinessAssignmentRow>,
        scope: BusinessScope,
    ): List<BusinessAssignmentRow> = conferring.filter { it.storedScope().covers(scope) }

    private fun verifyBuiltInRole(facts: CommandFacts): CallerVerdict {
        val caller = facts.attempt.proof.callerPrincipalId
        val held = grants.listUsableAdministrators().filter { it.principalId == caller }
        return if (held.isEmpty()) notAuthorized() else CallerVerdict.Authorized(held)
    }

    private fun verifyControlled(
        facts: CommandFacts,
        kind: BusinessControlledAuthorityKind,
    ): CallerVerdict {
        val caller = facts.attempt.proof.callerPrincipalId
        if (!facts.isActivePrincipal(caller)) return notAuthorized()
        val refusal = controlledRefusal(kind, caller, facts.attempt.command.scope) ?: return CallerVerdict.Authorized()
        return CallerVerdict.Refused(refusal)
    }

    /** Checks the proof actor first and also checks the requested session actor when the proof actor passes or is absent. */
    private fun actorRefusal(facts: CommandFacts): OpResult.Fail? {
        val command = facts.attempt.command
        val sessionActor = (command as? BusinessAdminCommand.CreateSession)?.actorPrincipalId
        facts.attempt.proof.actorPrincipalId
            ?.let { actingRefusal(facts, it) }
            ?.let { return it }
        return sessionActor?.let { controlledRefusal(BusinessControlledAuthorityKind.ACTING, it, command.scope) }
    }

    private fun actingRefusal(
        facts: CommandFacts,
        actorId: UUID,
    ): OpResult.Fail? =
        if (facts.isActiveHuman(actorId)) {
            controlledRefusal(BusinessControlledAuthorityKind.ACTING, actorId, facts.attempt.command.scope)
        } else {
            OpResult.Fail(BusinessError.DENIED, CALLER_NOT_AUTHORIZED)
        }

    private fun notAuthorized(): CallerVerdict = CallerVerdict.Refused(OpResult.Fail(BusinessError.DENIED, CALLER_NOT_AUTHORIZED))

    companion object {
        const val CALLER_NOT_AUTHORIZED = "caller_not_authorized"
        const val ASSIGNMENT_NOT_FOUND = "assignment_not_found"
    }
}
