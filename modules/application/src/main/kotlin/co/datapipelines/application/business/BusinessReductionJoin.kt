package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.TransitionAction
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/** The one authority a reduction ends, as the transition service closes it (#1292, #1293, #1325). */
internal data class ReductionTarget(
    val action: TransitionAction,
    val closure: ClosureScope.Authority,
    val sourceId: String,
) {
    val kind: AuthorityKind get() = closure.kind

    fun matches(authority: ClosureScope.Authority): Boolean = authority == closure

    companion object {
        private const val NS = BusinessReductions.BUSINESS_NAMESPACE

        /** Null when the command's own row, which names the target, does not exist. */
        fun of(facts: CommandFacts): ReductionTarget? =
            when (val command = facts.attempt.command) {
                is BusinessAdminCommand.RevokeAssignment -> {
                    grant(command.assignmentId)
                }

                is BusinessAdminCommand.DisableAssignment -> {
                    grant(command.assignmentId)
                }

                is BusinessAdminCommand.SetPrincipalStatus -> {
                    principal(command.principalId)
                }

                is BusinessAdminCommand.RevokeIdentityLink -> {
                    (facts.link?.principalId ?: facts.intent?.principalId)?.let(::principal)
                }

                is BusinessAdminCommand.UpsertMembership -> {
                    ReductionTarget(
                        action = TransitionAction.AUTHORITY_INVALIDATION,
                        closure = ClosureScope.Authority.membership(NS, command.principalId, command.tenantId),
                        sourceId = command.principalId.toString(),
                    )
                }

                is BusinessAdminCommand.UpsertClientAdmission -> {
                    ReductionTarget(
                        action = TransitionAction.AUTHORITY_INVALIDATION,
                        closure =
                            ClosureScope.Authority.clientAdmission(
                                NS,
                                command.clientId,
                                command.principalId,
                                command.audience.trim(),
                            ),
                        sourceId = command.principalId.toString(),
                    )
                }

                is BusinessAdminCommand.SetClientEnabled -> {
                    invalidation(AuthorityKind.CLIENT, command.clientId)
                }

                else -> {
                    null
                }
            }

        private fun grant(id: UUID) =
            ReductionTarget(TransitionAction.GRANT_REMOVAL, ClosureScope.Authority(NS, AuthorityKind.GRANT, id.toString()), id.toString())

        private fun principal(id: UUID) = invalidation(AuthorityKind.PRINCIPAL, id)

        private fun invalidation(
            kind: AuthorityKind,
            id: UUID,
        ) = ReductionTarget(TransitionAction.AUTHORITY_INVALIDATION, ClosureScope.Authority(NS, kind, id.toString()), id.toString())
    }
}

/** One reduction on its way through `TransitionService.begin`, and how far it came. */
internal class PendingReduction(
    val attempt: CommandAttempt,
    val target: ReductionTarget,
) {
    /** Names exactly this command among the recorded transitions. */
    val targetRef: String = "business:${attempt.command.commandKind}:${attempt.identityKey}"

    /** Why Business refused; the transition service itself only says that the target was refused. */
    var refusal: Prepared.Refused? = null

    var ready: Prepared.Ready? = null

    /** The transition the reduction was written with; null while nothing is written. */
    var writtenWith: UUID? = null

    /** The transition's own transaction committed, and with it the stored reduction and the closed fence. */
    var committed: Boolean = false
}

/**
 * Puts a stored reduction inside the transaction that closes its fence (#1292 §A.3). The transition service knows
 * nothing of Business rows, but it calls two Business adapters in that transaction: the target resolver, which checks the
 * command under the fence locks, and the live authority, which is told that the fences were closed. Both find the command
 * here, on the calling thread. When every fence was closed before, only the first call happens, and the reduction is
 * written just before the commit instead.
 */
internal class BusinessReductionJoin(
    private val core: BusinessAdminCore,
    private val audit: BusinessAuditTrail,
    private val installationRepo: BusinessInstallationRepository,
) {
    private val current = ThreadLocal<PendingReduction>()

    fun <T> during(
        pending: PendingReduction,
        block: () -> T,
    ): T {
        check(current.get() == null) { "A reduction is already in progress on this thread" }
        current.set(pending)
        return try {
            block()
        } finally {
            current.remove()
        }
    }

    /** The command that asked for this closure; null when somebody closes an authority without a Business command. */
    fun pendingFor(authority: ClosureScope.Authority): PendingReduction? = current.get()?.takeIf { it.target.matches(authority) }

    /** Checks the command under the fence locks; false keeps the fences as they are. */
    fun prepareLocked(pending: PendingReduction): Boolean {
        val prepared = core.prepare(pending.attempt)
        val ready = (prepared as? Prepared.Ready)?.takeIf { ReductionTarget.of(it.facts) == pending.target }
        if (ready == null) {
            pending.refusal = prepared as? Prepared.Refused ?: drift()
            return false
        }
        pending.ready = ready
        TransactionSynchronizationManager.registerSynchronization(completionOf(pending, ready))
        return true
    }

    /** Writes the checked reduction next to the closed fences; false when no Business command is behind the close. */
    fun writeOnClose(transitionId: UUID): Boolean {
        val pending = current.get()
        val ready = pending?.ready ?: return false
        write(pending, ready, transitionId)
        return true
    }

    private fun write(
        pending: PendingReduction,
        ready: Prepared.Ready,
        transitionId: UUID,
    ) {
        check(pending.writtenWith == null) { "A reduction is written once" }
        core.commit(ready, transitionId)
        pending.writtenWith = transitionId
    }

    /** Every fence was closed already, so nobody announced a close: the recorded transition is looked up instead. */
    private fun writeLate(
        pending: PendingReduction,
        ready: Prepared.Ready,
    ): UUID {
        val transitionId = checkNotNull(installationRepo.findTransitionId(pending.targetRef)) { "The transition was not recorded" }
        write(pending, ready, transitionId)
        return transitionId
    }

    private fun completionOf(
        pending: PendingReduction,
        ready: Prepared.Ready,
    ): TransactionSynchronization =
        object : TransactionSynchronization {
            override fun beforeCommit(readOnly: Boolean) {
                appendAudit(pending, ready, pending.writtenWith ?: writeLate(pending, ready))
            }

            override fun afterCommit() {
                pending.committed = true
            }
        }

    private fun appendAudit(
        pending: PendingReduction,
        ready: Prepared.Ready,
        transitionId: UUID,
    ) {
        val waits = installationRepo.transitionHasPendingWrites(transitionId)
        val before = ready.facts.installation.authorizationRevision
        audit.append(
            pending.attempt,
            AuditEntry(
                outcome = if (waits) AuditOutcome.PENDING else AuditOutcome.ALLOWED,
                reason = pending.attempt.command.commandKind,
                beforeRevision = before,
                afterRevision = before + 1,
                subjectPrincipalId = ready.change.subjectPrincipalId,
            ),
        )
    }

    private fun drift() = Prepared.Refused(OpResult.Fail(BusinessError.CONFLICT, BusinessAdminCore.LOCK_SET_DRIFT), null)
}
