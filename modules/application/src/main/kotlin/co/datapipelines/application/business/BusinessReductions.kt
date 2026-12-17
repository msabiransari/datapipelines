package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessCommandReceiptRow
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionService
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import java.util.UUID

/** An outcome and the audit row it still owes; null when its transaction wrote the row. */
internal data class Answer(
    val outcome: BusinessAdminOutcome,
    val audit: AuditEntry?,
)

/**
 * Runs the commands that end one authority (#1292 §A.3). It opens no transaction: what it reads before the transition
 * begins only says who asks and about what, and every rule is decided again under the fence locks, in the transaction of
 * [TransitionService.begin]. Without a transition service such a command is refused as impaired; nothing else applies it.
 */
internal class BusinessReductions(
    private val repos: BusinessRepositories,
    private val core: BusinessAdminCore,
    private val join: BusinessReductionJoin,
    private val transactions: BusinessTransactions,
    private val transitions: TransitionService?,
) {
    fun apply(attempt: CommandAttempt): Answer =
        when (val seen = core.inspect(attempt)) {
            is Inspected.New -> applyNew(seen.facts)
            is Inspected.Settled -> settled(attempt, seen.prepared)
        }

    private fun settled(
        attempt: CommandAttempt,
        prepared: Prepared,
    ): Answer =
        when (prepared) {
            is Prepared.Refused -> refused(attempt, prepared.failure, prepared.revision)
            is Prepared.Repeated -> repeated(attempt, prepared)
            is Prepared.Ready -> error("An unlocked look never prepares a change")
        }

    private fun applyNew(facts: CommandFacts): Answer {
        val attempt = facts.attempt
        val target = ReductionTarget.of(facts)
        val refusal = BusinessAdminPolicy.inputRefusal(attempt.command) ?: requestRefusal(facts) ?: missingTarget(facts)
        return when {
            refusal != null -> refused(attempt, refusal, facts.installation.authorizationRevision)
            target == null -> refused(attempt, unknown("reduction_target_not_found"), facts.installation.authorizationRevision)
            else -> begin(PendingReduction(attempt, target), requireNotNull(transitions), facts)
        }
    }

    private fun requestRefusal(facts: CommandFacts): OpResult.Fail? {
        val proof = facts.attempt.proof
        return when {
            proof.clientId == null || proof.verifiedProofDigest == null -> {
                OpResult.Fail(BusinessError.INVALID_INPUT, PROOF_REQUIRED)
            }

            !facts.isActiveHuman(proof.actorPrincipalId ?: proof.callerPrincipalId) -> {
                OpResult.Fail(BusinessError.DENIED, HUMAN_REQUIRED)
            }

            facts.attempt.expectedRevision < 1L -> {
                OpResult.Fail(BusinessError.CONFLICT, BusinessAdminCore.REVISION_MISMATCH)
            }

            transitions == null -> {
                OpResult.Fail(BusinessError.IMPAIRED, RUNTIME_UNAVAILABLE)
            }

            else -> {
                null
            }
        }
    }

    /** An assignment that is unknown was answered already, when its stored scope was compared with the caller's. */
    private fun missingTarget(facts: CommandFacts): OpResult.Fail? {
        val command = facts.attempt.command
        val principalId =
            when (command) {
                is BusinessAdminCommand.SetPrincipalStatus -> command.principalId
                is BusinessAdminCommand.UpsertMembership -> command.principalId
                is BusinessAdminCommand.UpsertClientAdmission -> command.principalId
                else -> null
            }
        val unknownClient = command is BusinessAdminCommand.SetClientEnabled && repos.identity.findClient(command.clientId) == null
        return when {
            command is BusinessAdminCommand.RevokeIdentityLink && facts.link == null -> unknown("identity_link_not_found")
            principalId != null && facts.principals[principalId] == null -> unknown(BusinessAdminIdentityOps.PRINCIPAL_NOT_FOUND)
            unknownClient -> unknown("client_not_found")
            else -> null
        }
    }

    private fun begin(
        pending: PendingReduction,
        service: TransitionService,
        facts: CommandFacts,
    ): Answer {
        val attempt = pending.attempt
        val began = join.during(pending) { service.begin(commandOf(pending), contextOf(attempt)) }
        val receipt = repos.installation.findCommandReceipt(attempt.identityKey)
        val revision = facts.installation.authorizationRevision
        return when {
            pending.committed -> {
                Answer(BusinessReceipts.answer(requireNotNull(receipt), replayed = false, attempt.proof.correlationId), audit = null)
            }

            began is TransitionOutcome.Rejected -> {
                val refusal = pending.refusal
                refused(attempt, refusal?.failure ?: failureOf(began), refusal?.revision ?: revision)
            }

            // Somebody sent the identical command at the same moment, and theirs was the one recorded.
            receipt != null -> {
                replayed(attempt, receipt, revision)
            }

            else -> {
                refused(attempt, OpResult.Fail(BusinessError.IMPAIRED, "metadata_unavailable"), revision)
            }
        }
    }

    /**
     * A repeat asks the transition service again only while the receipt is pending. A completed transition settled the
     * receipt itself; a failed one did not, so its receipt is settled here from the answer the service replays.
     */
    private fun repeated(
        attempt: CommandAttempt,
        repeated: Prepared.Repeated,
    ): Answer {
        val receipt = repeated.receipt
        if (receipt.state != BusinessReceipts.PENDING) return replayed(attempt, receipt, repeated.revision)
        val failure = requestFailure(attempt)
        if (failure != null) return Answer(rejected(attempt, failure), BusinessAuditTrail.repeated(repeated.revision))
        val target = receiptTarget(receipt, attempt)
        val began = requireNotNull(transitions).begin(commandOf(PendingReduction(attempt, target)), contextOf(attempt))
        if (began is TransitionOutcome.Rejected) {
            if (began.reason == TRANSITION_FAILED) settleRejected(receipt, failureOf(began))
            return Answer(rejected(attempt, failureOf(began)), BusinessAuditTrail.repeated(repeated.revision))
        }
        return replayed(attempt, requireNotNull(repos.installation.findCommandReceipt(attempt.identityKey)), repeated.revision)
    }

    private fun requestFailure(attempt: CommandAttempt): OpResult.Fail? =
        when {
            attempt.proof.clientId == null || attempt.proof.verifiedProofDigest == null -> {
                OpResult.Fail(BusinessError.INVALID_INPUT, PROOF_REQUIRED)
            }

            transitions == null -> {
                OpResult.Fail(BusinessError.IMPAIRED, RUNTIME_UNAVAILABLE)
            }

            else -> {
                null
            }
        }

    private fun receiptTarget(
        receipt: BusinessCommandReceiptRow,
        attempt: CommandAttempt,
    ): ReductionTarget {
        val link = (attempt.command as? BusinessAdminCommand.RevokeIdentityLink)?.let { repos.identity.findIdentityLink(it.linkId) }
        val facts =
            CommandFacts(
                attempt = attempt,
                installation = requireNotNull(repos.installation.findInstallation()) { "The installation row disappeared" },
                now = repos.installation.currentDbTime(),
                principals = emptyMap(),
                link = link,
            )
        return requireNotNull(ReductionTarget.of(facts)) { "Receipt ${receipt.id} has no reduction target" }
    }

    private fun settleRejected(
        receipt: BusinessCommandReceiptRow,
        failure: OpResult.Fail,
    ) {
        transactions.run {
            repos.installation.settleCommandReceipt(
                receipt.id,
                BusinessReceipts.REJECTED,
                BusinessReceipts.rejectionRef(failure),
                receipt.resultRevision,
            )
        }
    }

    private fun commandOf(pending: PendingReduction): TransitionCommand {
        val attempt = pending.attempt
        val id = pending.target.id.toString()
        val isGrant = pending.target.kind == AuthorityKind.GRANT
        return TransitionCommand(
            action = pending.target.action,
            retryId = attempt.identityKey,
            closure = ClosureScope.Authority(BUSINESS_NAMESPACE, pending.target.kind, id),
            expectedRevision = attempt.expectedRevision,
            targetRef = pending.targetRef,
            pins =
                TransitionPins(
                    sourceId = id,
                    sourceRevision = BusinessAdminPolicy.sourceRevision(attempt.command) ?: attempt.expectedRevision,
                    targetId = if (isGrant) null else id,
                    grantPins = if (isGrant) listOf(id) else emptyList(),
                ),
        )
    }

    private fun contextOf(attempt: CommandAttempt): VerifiedTransitionContext {
        val proof = attempt.proof
        val scope = attempt.command.scope
        return VerifiedTransitionContext(
            audience = TransitionAudience.BUSINESS,
            callerKind = WriteCallerKind.HUMAN,
            callerId = (proof.actorPrincipalId ?: proof.callerPrincipalId).toString(),
            clientId = requireNotNull<UUID>(proof.clientId).toString(),
            subjectId = proof.callerPrincipalId.toString(),
            actorId = proof.actorPrincipalId?.toString(),
            sid = null,
            namespace = BUSINESS_NAMESPACE,
            scope = if (scope.kind == BusinessScopeKind.TENANT) WriteScopeKind.TENANT else WriteScopeKind.BUSINESS,
            tenantId = scope.tenantId?.toString(),
            workspaceId = null,
            activeTargetRef = ACTIVE_TARGET_REF,
            activeRevision = attempt.expectedRevision,
            verifiedProofDigest = requireNotNull<Digest32>(proof.verifiedProofDigest),
        )
    }

    private fun replayed(
        attempt: CommandAttempt,
        receipt: BusinessCommandReceiptRow,
        revision: Long,
    ) = Answer(BusinessReceipts.answer(receipt, replayed = true, attempt.proof.correlationId), BusinessAuditTrail.repeated(revision))

    private fun refused(
        attempt: CommandAttempt,
        failure: OpResult.Fail,
        revision: Long?,
    ) = Answer(rejected(attempt, failure), BusinessAuditTrail.refusal(failure, revision))

    private fun rejected(
        attempt: CommandAttempt,
        failure: OpResult.Fail,
    ) = BusinessAdminOutcome.Rejected(failure.error, failure.reason, attempt.proof.correlationId)

    private fun unknown(reason: String) = OpResult.Fail(BusinessError.CONCEALED, reason)

    private fun failureOf(rejected: TransitionOutcome.Rejected): OpResult.Fail =
        OpResult.Fail(
            error =
                when (rejected.error) {
                    TransitionError.INVALID_INPUT -> BusinessError.INVALID_INPUT
                    TransitionError.INVALID_TOKEN -> BusinessError.UNAUTHENTICATED
                    TransitionError.NOT_ALLOWED -> BusinessError.DENIED
                    TransitionError.NOT_FOUND -> BusinessError.CONCEALED
                    TransitionError.CONFLICT -> BusinessError.CONFLICT
                    TransitionError.CONTEXT_CHANGED -> BusinessError.CONTEXT_CHANGED
                    TransitionError.UNAVAILABLE -> BusinessError.IMPAIRED
                },
            reason = rejected.reason,
        )

    companion object {
        const val BUSINESS_NAMESPACE = "business"
        private const val ACTIVE_TARGET_REF = "business:administration"
        private const val PROOF_REQUIRED = "transition_proof_required"
        private const val HUMAN_REQUIRED = "reduction_requires_human_caller"
        private const val RUNTIME_UNAVAILABLE = "transition_runtime_unavailable"

        /** The reason the transition service answers for a transition that ended failed. */
        private const val TRANSITION_FAILED = "transition_failed"
    }
}
