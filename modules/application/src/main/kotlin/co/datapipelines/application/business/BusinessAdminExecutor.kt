package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessAdminReceipt
import co.datapipelines.authorization.BusinessAdministration
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessError
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.interceptor.TransactionAspectSupport
import java.time.Instant
import java.util.UUID

/**
 * Transactional executor for [BusinessAdministration] (#1292 §A.3).
 *
 * Acquires locks in exact §A.3 order (`installation` singleton -> `principals` sorted -> `role_codes` -> grants/sessions),
 * enforces idempotency receipts, expected revision, separate capabilities, optional dual-control approvals, and
 * append-only audit logging on `metadataTransactionManager`.
 */
open class BusinessAdminExecutor(
    private val installationRepo: BusinessInstallationRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val definitionRepo: BusinessDefinitionRepository,
    private val customRoleRepo: BusinessCustomRoleRepository,
    private val grantRepo: BusinessGrantRepository,
    domainOccupancy: BusinessDomainOccupancy = BusinessDomainOccupancy.FAIL_CLOSED,
) : BusinessAdministration {
    private val identityOps = BusinessAdminIdentityOps(installationRepo, identityRepo, grantRepo, domainOccupancy)
    private val grantOps = BusinessAdminGrantOps(installationRepo, identityRepo, definitionRepo, customRoleRepo, grantRepo)

    @Transactional("metadataTransactionManager")
    override fun apply(
        command: BusinessAdminCommand,
        expectedRevision: Long,
        proof: BusinessAdminProof,
    ): BusinessAdminOutcome = applyLocked(command, expectedRevision, proof, transitionId = null)

    @Transactional("metadataTransactionManager")
    open fun applyLocked(
        command: BusinessAdminCommand,
        expectedRevision: Long,
        proof: BusinessAdminProof,
        transitionId: UUID?,
    ): BusinessAdminOutcome {
        val identityKey = BusinessAdminPolicy.commandIdentityKey(command, proof)
        val digest = BusinessAdminPolicy.requestDigest(command)
        val installation = installationRepo.lockInstallationForUpdate()
        val now = installationRepo.currentDbTime()

        checkExistingReceipt(identityKey, digest, proof.correlationId)?.let { return it }
        checkPreconditions(command, expectedRevision, proof, installation, digest, now)?.let { refusal ->
            recordAudit(command, proof, installation.authorizationRevision, null, "DENIED", refusal.reason, null)
            return refusal
        }
        return executeAndCommit(command, proof, installation, identityKey, digest, transitionId, now)
    }

    @Transactional("metadataTransactionManager")
    open fun recordPendingTransition(
        command: BusinessAdminCommand,
        proof: BusinessAdminProof,
        transitionId: UUID,
    ): BusinessAdminOutcome.Pending {
        val identityKey = BusinessAdminPolicy.commandIdentityKey(command, proof)
        val digest = BusinessAdminPolicy.requestDigest(command)
        val installation = installationRepo.lockInstallationForUpdate()
        val existing = installationRepo.findCommandReceiptForUpdate(identityKey)
        val row =
            existing ?: installationRepo.insertCommandReceipt(
                id = UUID.randomUUID(),
                commandIdentityKey = identityKey,
                callerPrincipalId = proof.callerPrincipalId,
                clientId = proof.clientId,
                actorPrincipalId = proof.actorPrincipalId,
                scope = command.scope.kind.wire,
                tenantId = command.scope.tenantId,
                commandKind = command.commandKind,
                requestDigest = digest,
                state = "PENDING",
                transitionId = transitionId,
                resultRef = "transition:$transitionId",
                resultRevision = installation.authorizationRevision,
                correlationId = proof.correlationId,
            )
        recordAudit(command, proof, installation.authorizationRevision, null, "PENDING", "transition_pending", null)
        val receipt =
            BusinessAdminReceipt(
                receiptId = row.id,
                commandKind = row.commandKind,
                resultRef = row.resultRef.orEmpty(),
                resultingRevision = row.resultRevision ?: installation.authorizationRevision,
                correlationId = row.correlationId,
                replayed = existing != null,
                transitionId = transitionId,
            )
        return BusinessAdminOutcome.Pending(receipt, transitionId, "/internal/business/transitions/$transitionId")
    }

    @Transactional("metadataTransactionManager")
    open fun settleTransitionReceipt(
        transitionId: UUID,
        state: String,
        resultRef: String?,
        resultRevision: Long?,
    ): Int {
        val row = installationRepo.findCommandReceiptByTransitionForUpdate(transitionId) ?: return 0
        return installationRepo.settleCommandReceipt(row.id, state, resultRef, resultRevision)
    }

    private fun checkExistingReceipt(
        identityKey: String,
        digest: String,
        correlationId: UUID,
    ): BusinessAdminOutcome? {
        val existing = installationRepo.findCommandReceiptForUpdate(identityKey) ?: return null
        if (existing.requestDigest != digest) {
            return BusinessAdminOutcome.Rejected(BusinessError.CONFLICT, "idempotency_digest_mismatch", correlationId)
        }
        val receipt =
            BusinessAdminReceipt(
                receiptId = existing.id,
                commandKind = existing.commandKind,
                resultRef = existing.resultRef.orEmpty(),
                resultingRevision = existing.resultRevision ?: 1L,
                correlationId = existing.correlationId,
                replayed = true,
                transitionId = existing.transitionId,
            )
        val pendingTransitionId = existing.transitionId
        return if (existing.state == "PENDING" && pendingTransitionId != null) {
            BusinessAdminOutcome.Pending(receipt, pendingTransitionId, "/internal/business/transitions/$pendingTransitionId")
        } else {
            BusinessAdminOutcome.Applied(receipt)
        }
    }

    @Suppress("LongParameterList")
    private fun checkPreconditions(
        command: BusinessAdminCommand,
        expectedRevision: Long,
        proof: BusinessAdminProof,
        installation: BusinessInstallationRow,
        digest: String,
        now: Instant,
    ): BusinessAdminOutcome.Rejected? {
        val requiredCap = BusinessAdminPolicy.requiredCapability(command)
        val approvalFailure =
            proof.approvalId?.let { approvalId ->
                val approval = installationRepo.findApprovalForUpdate(approvalId)
                BusinessAdminPolicy.validateApproval(approval, proof, command.scope, digest, expectedRevision, now)
            }
        return when {
            installation.serviceState != "ENABLED" -> {
                BusinessAdminOutcome.Rejected(BusinessError.IMPAIRED, "business_disabled", proof.correlationId)
            }

            installation.authorizationRevision != expectedRevision -> {
                BusinessAdminOutcome.Rejected(BusinessError.CONFLICT, "authorization_revision_mismatch", proof.correlationId)
            }

            !BusinessAdminPolicy.scopeContains(proof.callerScope, command.scope) -> {
                BusinessAdminOutcome.Rejected(BusinessError.DENIED, "scope_not_allowed", proof.correlationId)
            }

            requiredCap !in proof.capabilities && command !is BusinessAdminCommand.GrantAssignment -> {
                BusinessAdminOutcome.Rejected(BusinessError.DENIED, "missing_capability:$requiredCap", proof.correlationId)
            }

            approvalFailure != null -> {
                BusinessAdminOutcome.Rejected(approvalFailure.first, approvalFailure.second, proof.correlationId)
            }

            else -> {
                null
            }
        }
    }

    @Suppress("LongParameterList")
    private fun executeAndCommit(
        command: BusinessAdminCommand,
        proof: BusinessAdminProof,
        installation: BusinessInstallationRow,
        identityKey: String,
        digest: String,
        transitionId: UUID?,
        now: Instant,
    ): BusinessAdminOutcome {
        val nextRev = installation.authorizationRevision + 1L
        val result =
            try {
                dispatchCommand(command, proof, installation, nextRev, now)
            } catch (ex: DataIntegrityViolationException) {
                markRollbackOnly()
                return BusinessAdminOutcome.Rejected(
                    BusinessError.CONFLICT,
                    "constraint_conflict:${ex.javaClass.simpleName}",
                    proof.correlationId,
                )
            }
        return when (result) {
            is OpResult.Fail -> {
                markRollbackOnly()
                BusinessAdminOutcome.Rejected(result.error, result.reason, proof.correlationId)
            }

            is OpResult.Ok -> {
                finalizeSuccess(command, proof, installation, identityKey, digest, transitionId, result)
            }
        }
    }

    private fun dispatchCommand(
        command: BusinessAdminCommand,
        proof: BusinessAdminProof,
        installation: BusinessInstallationRow,
        nextRev: Long,
        now: Instant,
    ): OpResult =
        when (command) {
            is BusinessAdminCommand.CreateTenant,
            is BusinessAdminCommand.SetTenantStatus,
            is BusinessAdminCommand.SetMultiTenantMode,
            is BusinessAdminCommand.CreatePrincipal,
            is BusinessAdminCommand.SetPrincipalStatus,
            is BusinessAdminCommand.CreatePendingIdentityLink,
            is BusinessAdminCommand.ActivateIdentityLink,
            is BusinessAdminCommand.RevokeIdentityLink,
            is BusinessAdminCommand.UpsertMembership,
            is BusinessAdminCommand.RegisterClient,
            is BusinessAdminCommand.SetClientEnabled,
            is BusinessAdminCommand.UpsertClientAdmission,
            is BusinessAdminCommand.BindServiceClient,
            is BusinessAdminCommand.UpsertDatasourceBinding,
            is BusinessAdminCommand.CreateSession,
            -> identityOps.handle(command, installation, now)

            else -> grantOps.handle(command, proof, nextRev, now)
        }

    @Suppress("LongParameterList")
    private fun finalizeSuccess(
        command: BusinessAdminCommand,
        proof: BusinessAdminProof,
        installation: BusinessInstallationRow,
        identityKey: String,
        digest: String,
        transitionId: UUID?,
        ok: OpResult.Ok,
    ): BusinessAdminOutcome.Applied {
        proof.approvalId?.let { approvalId ->
            check(installationRepo.consumeApproval(approvalId) == 1) { "Failed to consume locked approval $approvalId" }
        }
        val updated =
            installationRepo.advanceRevision(
                multiTenantEnabled = ok.multiTenantEnabled,
                rotateRestoreEpoch = ok.rotateRestoreEpoch,
                serviceState = ok.serviceState,
            )
        val receiptRow =
            installationRepo.insertCommandReceipt(
                id = UUID.randomUUID(),
                commandIdentityKey = identityKey,
                callerPrincipalId = proof.callerPrincipalId,
                clientId = proof.clientId,
                actorPrincipalId = proof.actorPrincipalId,
                scope = command.scope.kind.wire,
                tenantId = command.scope.tenantId,
                commandKind = command.commandKind,
                requestDigest = digest,
                state = "APPLIED",
                transitionId = transitionId,
                resultRef = ok.resultRef,
                resultRevision = updated.authorizationRevision,
                correlationId = proof.correlationId,
            )
        recordAudit(
            command = command,
            proof = proof,
            beforeRevision = installation.authorizationRevision,
            afterRevision = updated.authorizationRevision,
            outcome = "ALLOWED",
            reasonCode = command.commandKind,
            subjectPrincipalId = ok.subjectPrincipalId,
            detailsJson = ok.detailsJson,
        )
        return BusinessAdminOutcome.Applied(
            BusinessAdminReceipt(
                receiptId = receiptRow.id,
                commandKind = command.commandKind,
                resultRef = ok.resultRef,
                resultingRevision = updated.authorizationRevision,
                correlationId = proof.correlationId,
                replayed = false,
                transitionId = transitionId,
            ),
        )
    }

    @Suppress("LongParameterList")
    private fun recordAudit(
        command: BusinessAdminCommand,
        proof: BusinessAdminProof,
        beforeRevision: Long,
        afterRevision: Long?,
        outcome: String,
        reasonCode: String,
        subjectPrincipalId: UUID?,
        detailsJson: String = "{}",
    ) {
        installationRepo.appendAuditEvent(
            correlationId = proof.correlationId,
            action = command.commandKind,
            scope = command.scope.kind.wire,
            outcome = outcome,
            reasonCode = reasonCode,
            callerId = proof.callerPrincipalId.toString(),
            subjectPrincipalId = subjectPrincipalId,
            actorPrincipalId = proof.actorPrincipalId,
            tenantId = command.scope.tenantId,
            beforeRevision = beforeRevision,
            afterRevision = afterRevision,
            detailsJson = detailsJson,
        )
    }

    private fun markRollbackOnly() {
        runCatching { TransactionAspectSupport.currentTransactionStatus().setRollbackOnly() }
    }
}
