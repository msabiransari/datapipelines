package co.datapipelines.application.business

import co.datapipelines.application.business.BusinessAdminPolicy.storedScope
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessCommandReceiptRow
import co.datapipelines.auth.business.BusinessDomainReceiptVerifier
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessControlledAuthority
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessError
import java.util.UUID

/**
 * The one sequence every administration command goes through inside a metadata transaction (#1292 §A.3): lock the
 * installation and the command's rows, verify the caller, answer a repeat, check the change, and only then write it.
 *
 * Lock order: the installation row, the command's directory keys (#1337 r3 D4), the principals by id, the role codes,
 * then the grant rows.
 */
@Suppress("LongParameterList")
internal class BusinessAdminCore(
    private val repos: BusinessRepositories,
    domainOccupancy: BusinessDomainOccupancy,
    controlledAuthority: BusinessControlledAuthority,
    sharedLoginDirectory: SharedLoginDirectoryPort?,
    providerRepository: AuthProviderRepository?,
    receiptVerifier: BusinessDomainReceiptVerifier,
) {
    private val facts = BusinessCommandFactsReader(repos)
    private val directoryKeys = BusinessDirectoryKeys(repos, sharedLoginDirectory)
    private val callers = BusinessCallerAuthority(repos.grants, controlledAuthority)
    private val rolePins = BusinessRolePins(repos)
    private val approvals = BusinessApprovalGate(repos, rolePins, callers)
    private val identityOps =
        BusinessAdminIdentityOps(
            repos,
            domainOccupancy,
            BusinessDirectoryCommands(sharedLoginDirectory),
            providerRepository,
            receiptVerifier,
        )
    private val grantOps = BusinessAdminGrantOps(repos, rolePins, identityOps)
    private val definitionOps = BusinessAdminDefinitionOps(repos, rolePins)

    /** Checks [attempt] under its locks, in the calling transaction. Nothing is written. */
    fun prepare(
        attempt: CommandAttempt,
        expectReceipt: Boolean = false,
    ): Prepared {
        val installation = repos.installation.lockInstallationForUpdate()
        if (!isEnabled(installation)) return refused(BusinessError.IMPAIRED, BUSINESS_DISABLED, installation)
        // r3 D4: the command's directory keys, read unlocked and locked now, come before its principals and links.
        val keys = directoryKeys.lock(attempt.command)
        val locked = facts.lock(attempt, installation)
        return when {
            locked == null || !directoryKeys.unchanged(keys, locked) -> refused(BusinessError.CONFLICT, LOCK_SET_DRIFT, installation)
            else -> verified(locked, expectReceipt)
        }
    }

    /** Looks at [attempt] without a lock: who asks, what about, and whether it was asked before. */
    fun inspect(attempt: CommandAttempt): Inspected {
        val installation = repos.installation.findInstallation()
        return when {
            installation == null -> Inspected.Refused(refused(BusinessError.IMPAIRED, "business_not_installed", null))
            !isEnabled(installation) -> Inspected.Refused(refused(BusinessError.IMPAIRED, BUSINESS_DISABLED, installation))
            else -> inspectVerified(facts.read(attempt, installation))
        }
    }

    /** Writes a prepared change with its receipt. A [transitionId] leaves the receipt pending until that transition ends. */
    fun commit(
        ready: Prepared.Ready,
        transitionId: UUID?,
    ): BusinessCommandReceiptRow {
        val attempt = ready.facts.attempt
        val change = ready.change
        change.write()
        val resultRef =
            if (transitionId == null) {
                change.resultRef
            } else {
                val (target, id) = checkNotNull(change.reductionRow) { "A reduction must name its target row" }
                checkNotNull(repos.identity.findReductionPin(target, id)) { "The reduced row disappeared" }.resultRef
            }
        attempt.proof.approvalId?.let { check(repos.installation.consumeApproval(it) == 1) { "A locked approval was not consumable" } }
        val updated =
            repos.installation.advanceRevision(
                multiTenantEnabled = change.multiTenantEnabled,
                rotateRestoreEpoch = change.rotateRestoreEpoch,
                serviceState = change.serviceState,
            )
        val receipt =
            repos.installation.insertCommandReceipt(
                id = UUID.randomUUID(),
                commandIdentityKey = attempt.identityKey,
                callerPrincipalId = attempt.proof.callerPrincipalId,
                clientId = attempt.proof.clientId,
                actorPrincipalId = attempt.proof.actorPrincipalId,
                scope = attempt.command.scope.kind.wire,
                tenantId = attempt.command.scope.tenantId,
                commandKind = attempt.command.commandKind,
                requestDigest = attempt.digest,
                state = if (transitionId == null) BusinessReceipts.APPLIED else BusinessReceipts.PENDING,
                transitionId = transitionId,
                resultRef = resultRef,
                resultRevision = updated.authorizationRevision,
                correlationId = attempt.proof.correlationId,
            )
        if (transitionId != null && ready.facts.assignment?.holdAssignmentId != null) {
            repos.grants.tenantAssignments.recordHeldReduction(ready.facts.assignment.id, receipt.id, transitionId)
        }
        return receipt
    }

    private fun verified(
        locked: CommandFacts,
        expectReceipt: Boolean,
    ): Prepared =
        when (val verdict = callers.verify(locked)) {
            is CallerVerdict.Refused -> {
                Prepared.Refused(verdict.failure, locked.installation.authorizationRevision)
            }

            is CallerVerdict.Authorized -> {
                val earlier = earlierAnswer(locked, verdict.conferring)
                when {
                    earlier != null -> earlier
                    expectReceipt -> refused(BusinessError.IMPAIRED, "metadata_unavailable", locked.installation)
                    else -> checked(locked, verdict.conferring)
                }
            }
        }

    private fun inspectVerified(read: CommandFacts): Inspected =
        when (val verdict = callers.verify(read)) {
            is CallerVerdict.Refused -> {
                Inspected.Refused(Prepared.Refused(verdict.failure, read.installation.authorizationRevision))
            }

            is CallerVerdict.Authorized -> {
                if (repos.installation.findCommandReceipt(read.attempt.identityKey) == null) Inspected.New(read) else Inspected.Repeat
            }
        }

    /** The stored receipt of an identical command, or the conflict of another command under the same retry id. */
    private fun earlierAnswer(
        facts: CommandFacts,
        conferring: List<BusinessAssignmentRow>,
    ): Prepared? {
        val receipt = repos.installation.findCommandReceipt(facts.attempt.identityKey) ?: return null
        return when {
            !holdsAtReceiptScope(facts.attempt.command, conferring) -> {
                refused(BusinessError.DENIED, BusinessCallerAuthority.CALLER_NOT_AUTHORIZED, facts.installation)
            }

            receipt.requestDigest != facts.attempt.digest -> {
                refused(BusinessError.CONFLICT, DIGEST_MISMATCH, facts.installation)
            }

            else -> {
                Prepared.Repeated(receipt, facts.installation.authorizationRevision)
            }
        }
    }

    /** Only a grant is verified against its scope later than its caller; its receipt is shown to a holder at that scope. */
    private fun holdsAtReceiptScope(
        command: BusinessAdminCommand,
        conferring: List<BusinessAssignmentRow>,
    ): Boolean = command !is BusinessAdminCommand.GrantAssignment || conferring.any { it.storedScope().covers(command.targetScope) }

    private fun checked(
        locked: CommandFacts,
        conferring: List<BusinessAssignmentRow>,
    ): Prepared {
        val command = locked.attempt.command
        val result =
            BusinessAdminPolicy.inputRefusal(command)
                ?: staleRevision(locked)
                ?: BusinessAdminPolicy.builtInRefusal(command)
                ?: approvals.check(locked, conferring)
                ?: operate(locked)
        return when (result) {
            is OpResult.Fail -> Prepared.Refused(result, locked.installation.authorizationRevision)
            is OpResult.Ok -> Prepared.Ready(locked, result)
        }
    }

    private fun staleRevision(locked: CommandFacts): OpResult.Fail? =
        if (locked.installation.authorizationRevision == locked.attempt.expectedRevision) {
            null
        } else {
            OpResult.Fail(BusinessError.CONFLICT, REVISION_MISMATCH)
        }

    private fun operate(locked: CommandFacts): OpResult =
        requireNotNull(identityOps.handle(locked) ?: grantOps.handle(locked) ?: definitionOps.handle(locked)) {
            "No operation handles ${locked.attempt.command.commandKind}"
        }

    private fun isEnabled(installation: BusinessInstallationRow): Boolean = installation.serviceState == "ENABLED"

    private fun refused(
        error: BusinessError,
        reason: String,
        installation: BusinessInstallationRow?,
    ) = Prepared.Refused(OpResult.Fail(error, reason), installation?.authorizationRevision)

    companion object {
        const val BUSINESS_DISABLED = "business_disabled"
        const val LOCK_SET_DRIFT = "lock_set_drift"
        const val DIGEST_MISMATCH = "idempotency_digest_mismatch"
        const val REVISION_MISMATCH = "authorization_revision_mismatch"
    }
}

/** What an unlocked look at a command found. */
internal sealed interface Inspected {
    data class Refused(
        val prepared: Prepared.Refused,
    ) : Inspected

    /** An earlier command used this identity. A locked check decides what the caller may learn. */
    data object Repeat : Inspected

    data class New(
        val facts: CommandFacts,
    ) : Inspected
}
