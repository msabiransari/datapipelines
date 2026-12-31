package co.datapipelines.integration

import co.datapipelines.application.business.BusinessAssignmentCloseEvidence
import co.datapipelines.application.business.BusinessAssignmentPredecessor
import co.datapipelines.application.business.BusinessAssignmentRecoveryActivation
import co.datapipelines.application.business.BusinessAssignmentRecoveryScope
import co.datapipelines.application.business.BusinessAssignmentScopeAdmission
import co.datapipelines.application.business.BusinessAssignmentSettlementEvidence
import co.datapipelines.application.business.BusinessAssignmentTerminalWrite
import co.datapipelines.application.transition.WriteRecoveryLimits
import co.datapipelines.auth.business.BusinessAssignmentHeldPair
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminReceipt
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.web.config.WriteRecoveryScheduler
import co.datapipelines.web.config.WriteRecoverySchedulingConfiguration
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Recovery over independent PostgreSQL writer receipts and the scheduled completion entry point. */
internal class AssignmentRecoveryContractScenario(
    private val harness: BusinessMetadataContractHarness,
) {
    private fun revoke(
        assignmentId: UUID,
        sourceRevision: Long,
        scope: BusinessScope,
    ) = BusinessAdminCommand.RevokeAssignment(assignmentId, scope, sourceRevision, "left")

    private fun conflict(reason: String) = ContractRefusal(BusinessError.CONFLICT, reason)

    fun dischargeWithoutOriginalRequester(held: Boolean) {
        WriteAdmissionContractHarness().use { writer ->
            val proof = BusinessRestoreEvidence()
            val inputs = ContractBusinessRecovery(proof, proof, writer.businessWriter(), WriteRecoveryLimits(maxCompletions = 1))
            val staged =
                harness.openReplica(restore = inputs).use { requester ->
                    prepareFailedClose(requester, proof, held)
                }
            val followup =
                harness.openReplica(restore = inputs).use { closer ->
                    continueFailedClose(closer, proof, staged)
                }
            harness.openReplica(restore = inputs).use { peer ->
                verifyFailedClose(peer, proof, followup, writer, inputs)
            }
        }
    }

    fun completeBothQueues() {
        WriteAdmissionContractHarness().use { writer ->
            val verifier = BusinessRestoreEvidence()
            val inputs = ContractBusinessRecovery(verifier, verifier, writer.businessWriter(), WriteRecoveryLimits(maxCompletions = 1))
            val staged =
                harness
                    .openReplica(
                        restore = inputs,
                    ).use { prepareFailedClose(it, verifier, held = true, activateBeforeClose = false) }
            val followup = harness.openReplica(restore = inputs).use { continueFailedClose(it, verifier, staged) }
            harness.openReplica(restore = inputs).use { peer ->
                val biz = BusinessContractScenario(harness, peer)
                val completed = followup.settlement.withTerminal(peer.writerEvidence(followup.decision))
                verifier.history = verifier.history.copy(settlements = listOf(completed))
                tickScheduled(peer)
                biz.receiptState(followup.failed.receiptId) shouldBe "PENDING"
                biz.number("SELECT count(*) FROM business_auth.assignment_hold_members") shouldBe 3L
                val original = BusinessAssignmentHeldPair(completed.predecessor.principalId, completed.predecessor.tenantId)
                stageActivationWithRedelivery(peer, biz, completed.activation, original)
                val blocked = makeBlockedPair(peer, biz, verifier, followup, staged.old.roleId)
                val background = beginBackgroundClose(biz, followup)
                harness.migrator.update(
                    """
                    UPDATE business_auth.assignment_hold_recovery
                       SET due_at = clock_timestamp() - INTERVAL '1 minute' WHERE principal_id = ?
                    """.trimIndent(),
                    blocked.principalId,
                )
                harness.migrator.update("UPDATE public.write_recovery_work SET next_attempt_at = clock_timestamp()")
                repeat(6) { tickScheduled(peer) }
                biz.receiptState(background.receiptId) shouldBe "APPLIED"
                biz.receiptState(followup.failed.receiptId) shouldBe "REJECTED"
                biz.number("SELECT count(*) FROM business_auth.assignment_hold_recovery WHERE audit_id IS NOT NULL") shouldBe 1L
                biz.text(
                    """
                    SELECT count(*)::text FROM business_auth.assignment_hold_recovery
                     WHERE principal_id = ? AND audit_id IS NULL AND attempts > 0
                    """.trimIndent(),
                    blocked.principalId,
                ) shouldBe "1"
                biz.text(
                    "SELECT count(*)::text FROM business_auth.assignment_hold_members WHERE principal_id = ?",
                    blocked.principalId,
                ) shouldBe "4"
            }
        }
    }

    private fun makeBlockedPair(
        peer: BusinessContractReplica,
        biz: BusinessContractScenario,
        verifier: BusinessRestoreEvidence,
        followup: RecoveryFollowup,
        otherRole: UUID,
    ): BusinessAssignmentHeldPair {
        val survivor = checkNotNull(followup.survivor)
        val principal = biz.human(followup.admin)
        val tenant = checkNotNull(survivor.scope.tenantId)
        biz.applied(biz.membership(tenant, principal), followup.admin)
        val previous = verifier.admission as BusinessAssignmentScopeAdmission.Reconciled
        val boundary = biz.now().plusSeconds(60)
        val first = biz.grant(principal, survivor.roleId, survivor.scope, validity = ValidityInterval(biz.now(), boundary))
        val second = biz.grant(principal, otherRole, survivor.scope, validity = ValidityInterval(boundary, null))
        try {
            for (grant in listOf(first, second)) {
                verifier.admission =
                    previous.copy(
                        scope = previous.scope.copy(principalId = principal, interval = grant.validity),
                        eligibleHeldSurvivors = emptySet(),
                    )
                biz.applied(grant, followup.admin)
            }
        } finally {
            verifier.admission = previous
        }
        harness.stageLegacyOverlap(first.assignmentId, second.assignmentId)
        val pair = BusinessAssignmentHeldPair(principal, tenant)
        TransactionTemplate(peer.transactionManager).executeWithoutResult {
            peer.runtime.assignmentHoldRecovery.stageActivation(previous.scope.installationId, previous.activation, setOf(pair))
        }
        return pair
    }

    private fun beginBackgroundClose(
        biz: BusinessContractScenario,
        followup: RecoveryFollowup,
    ): BusinessAdminReceipt {
        val survivor = checkNotNull(followup.survivor)
        val holder = biz.holder(followup.admin, survivor.clientId, survivor.roleId)
        biz.admit(holder).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        val disable = BusinessAdminCommand.DisableAssignment(holder.assignmentId, holder.scope, 2L, "another completion")
        return biz.send(disable, ContractSender(followup.admin)).shouldBeInstanceOf<BusinessAdminOutcome.Pending>().receipt
    }

    private fun BusinessAssignmentSettlementEvidence.withTerminal(terminal: BusinessAssignmentTerminalWrite) =
        copy(priorCloses = listOf(priorCloses.single().copy(outcomes = setOf(terminal))))

    private data class RecoveryFollowup(
        val admin: UUID,
        val replacement: BusinessAdminCommand.GrantAssignment,
        val failed: BusinessAdminReceipt,
        val decision: WriteAdmissionRecord,
        val settlement: BusinessAssignmentSettlementEvidence,
        val survivor: ContractHolder?,
    )

    private data class OriginalRequest(
        val command: BusinessAdminCommand.DisableAssignment,
        val sender: ContractSender,
    )

    private data class FailedRequester(
        val admin: UUID,
        val old: ContractHolder,
        val replacement: BusinessAdminCommand.GrantAssignment,
        val failed: BusinessAdminReceipt,
        val decision: WriteAdmissionRecord,
        val previous: BusinessAssignmentCloseEvidence,
        val activation: BusinessAssignmentRecoveryActivation,
        val survivor: ContractHolder?,
        val original: OriginalRequest,
    )

    private fun prepareFailedClose(
        first: BusinessContractReplica,
        verifier: BusinessRestoreEvidence,
        held: Boolean,
        activateBeforeClose: Boolean = true,
        retireRequester: Boolean = true,
    ): FailedRequester {
        val biz = BusinessContractScenario(harness, first)
        val originalAdmin = biz.administrator()
        val admin = biz.secondAdministrator(originalAdmin).first
        biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), originalAdmin)
        val scope = BusinessScope.tenant(biz.tenant(originalAdmin))
        val old = biz.holder(originalAdmin, biz.client(originalAdmin), biz.ordinaryRole(originalAdmin), scope)
        val replacement = biz.grant(old.id, biz.ordinaryRole(originalAdmin), scope)
        val (decision, survivor) = admitBeforeDispute(biz, originalAdmin, old, replacement, held)
        val disable = BusinessAdminCommand.DisableAssignment(old.assignmentId, scope, 2, "reduce before quarantine")
        val request = ContractSender(originalAdmin, revision = biz.revision())
        val failed = biz.send(disable, request).shouldBeInstanceOf<BusinessAdminOutcome.Pending>().receipt
        val disabled = checkNotNull(first.repositories.grants.findAssignment(old.assignmentId)).restorePin()
        val quarantine = BusinessAdminCommand.RestoreQuarantine(revokedAssignmentIds = setOf(old.assignmentId), reason = "restore")
        val quarantined = biz.applied(quarantine, originalAdmin)
        val installation = checkNotNull(first.repositories.installation.findInstallation())
        val predecessor = checkNotNull(first.repositories.grants.findAssignment(old.assignmentId)).restorePin()
        val activation =
            BusinessAssignmentRecoveryActivation(
                UUID.randomUUID(),
                UUID.randomUUID(),
                installation.restoreEpoch,
                quarantined.receiptId,
                1,
                UUID.randomUUID(),
                "history-through:${decision.decisionId}",
            )
        verifier.stageIdentity(activation, predecessor)
        val original = OriginalRequest(disable, request)
        val oldEvidence = settleSupersededRequest(first, biz, admin, failed, disabled, decision, predecessor, old.scope)
        if (retireRequester) {
            biz.applied(BusinessAdminCommand.SetPrincipalStatus(originalAdmin, BusinessPrincipalStatus.DISABLED, "retired"), admin)
            biz.refused(disable, request).error shouldBe BusinessError.DENIED
        }

        val interval = if (held) null else replacement.validity
        val eligibleSurvivors =
            survivor?.let {
                checkNotNull(first.repositories.grants.findAssignment(it.assignmentId)).restorePin()
            }
        verifier.admission =
            BusinessAssignmentScopeAdmission.Reconciled(
                BusinessAssignmentRecoveryScope(installation.installationId, old.id, predecessor.tenantId, interval),
                activation,
                missingEndedAssignments = emptySet(),
                eligibleHeldSurvivors = setOfNotNull(eligibleSurvivors),
            )
        if (survivor != null && activateBeforeClose) {
            stageActivationWithRedelivery(first, biz, activation, BusinessAssignmentHeldPair(old.id, predecessor.tenantId))
        }
        return FailedRequester(admin, old, replacement, failed, decision, oldEvidence, activation, survivor, original)
    }

    @Suppress("LongParameterList")
    private fun settleSupersededRequest(
        replica: BusinessContractReplica,
        biz: BusinessContractScenario,
        admin: UUID,
        failed: BusinessAdminReceipt,
        disabled: BusinessAssignmentPredecessor,
        decision: WriteAdmissionRecord,
        predecessor: BusinessAssignmentPredecessor,
        scope: BusinessScope,
    ): BusinessAssignmentCloseEvidence {
        val writer = checkNotNull(replica.originalWriter)
        writer.settlement.settle(decision.decisionId, decision.commandDigest, decision.authority.datasourceId) shouldBe
            WriterSettlementOutcome.Cancelled
        val revision = biz.revision()
        val protective = revoke(predecessor.assignmentId, predecessor.sourceRevision, scope)
        biz.refused(protective, ContractSender(admin)) shouldBe conflict("settlement_pending")
        biz.revision() shouldBe revision
        biz.sweep()
        biz.receiptState(failed.receiptId) shouldBe "PENDING"
        biz.text("SELECT state FROM public.write_transitions WHERE transition_id = ?", checkNotNull(failed.transitionId)) shouldBe "failed"
        return replica.closeEvidence(failed, disabled, setOf(decision.originalDecisionPin()), emptySet())
    }

    fun raceOriginalReplay(replayFirst: Boolean) {
        WriteAdmissionContractHarness().use { writer ->
            val verifier = BusinessRestoreEvidence()
            val inputs = ContractBusinessRecovery(verifier, verifier, writer.businessWriter())
            val staged =
                harness.openReplica(restore = inputs).use {
                    prepareFailedClose(it, verifier, held = false, retireRequester = false)
                }
            val followup = harness.openReplica(restore = inputs).use { continueFailedClose(it, verifier, staged) }
            harness.onTwoReplicas(inputs) { first, second ->
                val proof = followup.settlement.withTerminal(first.writerEvidence(followup.decision))
                verifier.history = verifier.history.copy(settlements = listOf(proof))
                val biz = BusinessContractScenario(harness, first)
                val peer = BusinessContractScenario(harness, second)
                val revision = biz.revision()
                val request = staged.original
                val replay = { biz.send(request.command, request.sender) }
                val grant = { peer.send(followup.replacement, ContractSender(followup.admin, revision = revision)) }
                val receipt = followup.failed.receiptId
                val (original, successor) =
                    if (replayFirst) {
                        harness.raceBeforeCommit(first.statements, receipt, replay, grant)
                    } else {
                        val (new, rejected) = harness.raceBeforeCommit(second.statements, receipt, grant, replay)
                        rejected to new
                    }
                val rejection = original.shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
                rejection.error shouldBe BusinessError.CONTEXT_CHANGED
                rejection.reason shouldBe "transition_failed"
                successor.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
                biz.revision() shouldBe revision + 1
                biz.receiptState(receipt) shouldBe "REJECTED"
                biz.number("SELECT count(*) FROM business_auth.assignment_restore_discharges") shouldBe 1L
            }
        }
    }

    fun replaceFailedContinuation() {
        WriteAdmissionContractHarness().use { writer ->
            val verifier = BusinessRestoreEvidence()
            val inputs = ContractBusinessRecovery(verifier, verifier, writer.businessWriter())
            harness.onTwoReplicas(inputs) { first, second ->
                val biz = BusinessContractScenario(harness, first)
                val peer = BusinessContractScenario(harness, second)
                val admin = biz.administrator()
                val successor = biz.secondAdministrator(admin).first
                biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
                val scope = BusinessScope.tenant(biz.tenant(admin))
                val old = biz.holder(admin, biz.client(admin), biz.ordinaryRole(admin), scope)
                val replacement = biz.grant(old.id, biz.ordinaryRole(admin), scope)
                val admitted = biz.admit(old).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
                val prior = startProtectiveClose(first, biz, peer, verifier, admin, old, admitted)
                val marker =
                    biz.applied(
                        BusinessAdminCommand.RestoreQuarantine(revokedAssignmentIds = setOf(old.assignmentId), reason = "later restore"),
                        admin,
                    )
                biz.sweep()
                biz.receiptState(prior.receiptId) shouldBe "PENDING"
                biz.text("SELECT state FROM public.write_transitions WHERE transition_id = ?", prior.transitionId) shouldBe "failed"
                val (activation, row) = currentPins(second, old, marker.receiptId, admitted.decisionId)
                verifier.stageIdentity(activation, row)
                val receipt = peer.applied(revoke(old.assignmentId, row.sourceRevision, old.scope), successor)
                (receipt.transitionId != prior.transitionId) shouldBe true
                verifyDistinctAttempt(first, second, verifier, replacement, activation, row, prior, receipt, successor)
                biz.assignmentState(old.assignmentId) shouldBe "REVOKED"
                biz.assignmentState(replacement.assignmentId) shouldBe "ACTIVE"
                biz.receiptState(prior.receiptId) shouldBe "REJECTED"
                biz.number("SELECT count(*) FROM business_auth.assignment_restore_discharges") shouldBe 1L
                biz.number("SELECT count(*) FROM business_auth.assignment_restore_continuations") shouldBe 2L
                writer.countWriterTable("app_settings") shouldBe 0L
            }
        }
    }

    @Suppress("LongParameterList")
    private fun startProtectiveClose(
        first: BusinessContractReplica,
        biz: BusinessContractScenario,
        peer: BusinessContractScenario,
        verifier: BusinessRestoreEvidence,
        admin: UUID,
        old: ContractHolder,
        decision: WriteAdmissionRecord,
    ): BusinessAssignmentCloseEvidence {
        val quarantine = biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "legacy boundary"), admin)
        // Model an ended row in an earlier image. F02 receipts and writer outcomes below are produced by the real ports.
        harness.migrator.update(
            "UPDATE business_auth.assignments SET status = 'DISABLED', source_revision = 2, grant_revision = 2 WHERE id = ?",
            old.assignmentId,
        )
        val (activation, row) = currentPins(first, old, quarantine.receiptId, decision.decisionId)
        verifier.stageIdentity(activation, row)
        val command = revoke(old.assignmentId, row.sourceRevision, old.scope)
        val sender = ContractSender(admin, revision = biz.revision())
        val firstAnswer = biz.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>().receipt
        val replay = peer.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>().receipt
        replay.receiptId shouldBe firstAnswer.receiptId
        peer.refused(command, ContractSender(admin)) shouldBe conflict("settlement_pending")
        val writer = checkNotNull(first.originalWriter)
        writer.settlement.settle(decision.decisionId, decision.commandDigest, decision.authority.datasourceId) shouldBe
            WriterSettlementOutcome.Cancelled
        return first.closeEvidence(firstAnswer, row, setOf(decision.originalDecisionPin()), setOf(first.writerEvidence(decision)))
    }

    private fun currentPins(
        replica: BusinessContractReplica,
        old: ContractHolder,
        marker: UUID,
        decisionId: UUID,
    ): Pair<BusinessAssignmentRecoveryActivation, BusinessAssignmentPredecessor> {
        val installation = checkNotNull(replica.repositories.installation.findInstallation())
        val row = checkNotNull(replica.repositories.grants.findAssignment(old.assignmentId)).restorePin()
        val activation =
            BusinessAssignmentRecoveryActivation(
                UUID.randomUUID(),
                UUID.randomUUID(),
                installation.restoreEpoch,
                marker,
                1L,
                UUID.randomUUID(),
                "verified-history-through:$decisionId",
            )
        return activation to row
    }

    @Suppress("LongParameterList")
    private fun verifyDistinctAttempt(
        first: BusinessContractReplica,
        second: BusinessContractReplica,
        verifier: BusinessRestoreEvidence,
        replacement: BusinessAdminCommand.GrantAssignment,
        activation: BusinessAssignmentRecoveryActivation,
        row: BusinessAssignmentPredecessor,
        prior: BusinessAssignmentCloseEvidence,
        receipt: BusinessAdminReceipt,
        admin: UUID,
    ) {
        val installation = checkNotNull(first.repositories.installation.findInstallation())
        val scope = BusinessAssignmentRecoveryScope(installation.installationId, row.principalId, row.tenantId, replacement.validity)
        val close = second.closeEvidence(receipt, row, emptySet(), emptySet())
        val fence = harness.digests.fenceKey(WriteFenceTargets.grant("business", row.assignmentId.toString()))
        val owner =
            checkNotNull(
                first.repositories.grants.assignmentCloses
                    .fence(fence.bytes())
                    ?.owner,
            )
        val settlement = BusinessAssignmentSettlementEvidence(activation, row, fence, close, listOf(prior), owner)
        verifier.admission = BusinessAssignmentScopeAdmission.Reconciled(scope, activation, emptySet())
        verifier.history = verifier.history.copy(settlements = listOf(settlement))
        BusinessContractScenario(harness, first).applied(replacement, admin)
    }

    private fun stageActivationWithRedelivery(
        replica: BusinessContractReplica,
        biz: BusinessContractScenario,
        activation: BusinessAssignmentRecoveryActivation,
        pair: BusinessAssignmentHeldPair,
    ) {
        val installationId = checkNotNull(replica.repositories.installation.findInstallation()).installationId
        val transactions = TransactionTemplate(replica.transactionManager)
        val stage = { replica.runtime.assignmentHoldRecovery.stageActivation(installationId, activation, setOf(pair)) }
        val select = "SELECT episode_id::text FROM business_auth.assignment_hold_recovery WHERE audit_id IS NULL"
        val episode = biz.text(select)
        transactions.executeWithoutResult {
            stage()
            it.setRollbackOnly()
        }
        biz.number("SELECT count(*) FROM business_auth.assignment_hold_recovery WHERE activation_receipt_id IS NOT NULL") shouldBe 0L
        repeat(2) { transactions.executeWithoutResult { stage() } }
        biz.text(select) shouldBe episode
        biz.text(
            "SELECT count(*)::text FROM business_auth.assignment_hold_recovery WHERE activation_receipt_id = ?",
            activation.releaseReceiptId,
        ) shouldBe "1"
    }

    private fun continueFailedClose(
        first: BusinessContractReplica,
        verifier: BusinessRestoreEvidence,
        staged: FailedRequester,
    ): RecoveryFollowup {
        val (admin, old, replacement) = staged
        val biz = BusinessContractScenario(harness, first)
        val predecessor =
            verifier.history.continuations
                .single()
                .predecessor
        val completed = biz.applied(revoke(old.assignmentId, predecessor.sourceRevision, old.scope), admin)
        biz.receiptState(completed.receiptId) shouldBe "APPLIED"
        if (staged.survivor != null) {
            biz.number("SELECT count(*) FROM business_auth.assignment_hold_recovery WHERE audit_id IS NULL") shouldBe 1L
            biz.number("SELECT count(*) FROM business_auth.assignment_hold_members") shouldBe 3L
        }
        val close = first.closeEvidence(completed, predecessor, emptySet(), emptySet())
        val fence = harness.digests.fenceKey(WriteFenceTargets.grant("business", old.assignmentId.toString()))
        val owner =
            checkNotNull(
                first.repositories.grants.assignmentCloses
                    .fence(fence.bytes())
                    ?.owner,
            )
        owner shouldBe staged.failed.transitionId
        val settlement =
            BusinessAssignmentSettlementEvidence(staged.activation, predecessor, fence, close, listOf(staged.previous), owner)
        verifier.history = verifier.history.copy(settlements = listOf(settlement))
        return RecoveryFollowup(admin, replacement, staged.failed, staged.decision, settlement, staged.survivor)
    }

    private fun admitBeforeDispute(
        biz: BusinessContractScenario,
        admin: UUID,
        old: ContractHolder,
        replacement: BusinessAdminCommand.GrantAssignment,
        held: Boolean,
    ): Pair<WriteAdmissionRecord, ContractHolder?> {
        val decision = biz.admit(old).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
        val survivor =
            if (held) {
                val boundary = biz.now()
                harness.migrator.update(
                    "UPDATE business_auth.assignments SET valid_until = ? WHERE id = ?",
                    Timestamp.from(boundary),
                    old.assignmentId,
                )
                val adjacent = replacement.copy(validity = ValidityInterval(boundary, null))
                biz.applied(adjacent, admin)
                old.copy(assignmentId = adjacent.assignmentId, roleId = adjacent.roleId)
            } else {
                null
            }
        survivor?.let { harness.stageLegacyOverlap(old.assignmentId, it.assignmentId) }
        return decision to survivor
    }

    private fun verifyFailedClose(
        peer: BusinessContractReplica,
        verifier: BusinessRestoreEvidence,
        followup: RecoveryFollowup,
        writer: WriteAdmissionContractHarness,
        inputs: ContractBusinessRecovery,
    ) {
        val biz = BusinessContractScenario(harness, peer)
        val (admin, replacement, failed) = followup
        val survivor = followup.survivor
        val settlement = followup.settlement
        val revision = biz.revision()
        if (survivor == null) {
            biz.refused(replacement, ContractSender(admin)) shouldBe conflict("settlement_pending")
        } else {
            tickScheduled(peer)
            biz.number("SELECT count(*) FROM business_auth.assignment_hold_members") shouldBe 3L
        }
        biz.receiptState(failed.receiptId) shouldBe "PENDING"
        biz.revision() shouldBe revision
        biz.number("SELECT count(*) FROM business_auth.assignment_restore_discharges") shouldBe 0L
        val terminal = peer.writerEvidence(followup.decision)
        verifier.history = verifier.history.copy(settlements = listOf(settlement.withTerminal(terminal)))
        if (survivor != null) rejectUnavailableAdmission(peer, biz, verifier)
        interruptDischarge(peer, biz, followup)
        if (survivor == null) {
            harness.openReplica(restore = inputs).use { other ->
                BusinessContractScenario(harness, other).applied(replacement, admin)
            }
            biz.assignmentState(replacement.assignmentId) shouldBe "ACTIVE"
        } else {
            harness.openReplica(restore = inputs).use { other ->
                val a = CompletableFuture.runAsync { tickScheduled(peer) }
                val b = CompletableFuture.runAsync { tickScheduled(other) }
                CompletableFuture.allOf(a, b).join()
                tickScheduled(other)
            }
            biz.number("SELECT count(*) FROM business_auth.assignment_hold_members") shouldBe 0L
            biz.number("SELECT count(*) FROM business_auth.assignment_hold_recovery WHERE audit_id IS NOT NULL") shouldBe 1L
            peer.runtime.grants
                .resolve(
                    BusinessGrantResolveRequest(survivor.id, survivor.clientId, BusinessContractScenario.AUDIENCE, survivor.assignmentId),
                ).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
                .assignment.id shouldBe survivor.assignmentId
        }
        biz.revision() shouldBe revision + 1
        biz.receiptState(failed.receiptId) shouldBe "REJECTED"
        biz.text("SELECT result_ref FROM business_auth.command_receipts WHERE id = ?", failed.receiptId) shouldBe
            "CONTEXT_CHANGED:transition_failed"
        biz.text("SELECT state FROM public.write_transitions WHERE transition_id = ?", checkNotNull(failed.transitionId)) shouldBe "failed"
        biz.number("SELECT count(*) FROM business_auth.assignment_restore_discharges") shouldBe 1L
        writer.countWriterTable("app_settings") shouldBe 0L
    }

    private fun rejectUnavailableAdmission(
        peer: BusinessContractReplica,
        biz: BusinessContractScenario,
        verifier: BusinessRestoreEvidence,
    ) {
        val original = verifier.admission
        val revision = biz.revision()
        val attempts = biz.number(PENDING_ATTEMPTS)
        try {
            verifier.admission = BusinessAssignmentScopeAdmission.Unknown
            forceDue()
            tickScheduled(peer)
            verifier.admission = original
            verifier.unavailable = true
            forceDue()
            tickScheduled(peer)
        } finally {
            verifier.unavailable = false
            verifier.admission = original
        }
        biz.number(PENDING_ATTEMPTS) shouldBe attempts + 2
        biz.number("SELECT count(*) FROM business_auth.assignment_hold_members") shouldBe 3L
        biz.number("SELECT count(*) FROM business_auth.assignment_restore_discharges") shouldBe 0L
        biz.revision() shouldBe revision
    }

    private fun forceDue() {
        harness.migrator.update("UPDATE business_auth.assignment_hold_recovery SET due_at = clock_timestamp() WHERE audit_id IS NULL")
    }

    private fun interruptDischarge(
        peer: BusinessContractReplica,
        biz: BusinessContractScenario,
        followup: RecoveryFollowup,
    ) {
        peer.statements.interruptCommitWhen { connection ->
            connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM business_auth.assignment_restore_discharges)").use { statement ->
                statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }
        }
        val before = biz.revision()
        if (followup.survivor == null) {
            biz.refused(followup.replacement, ContractSender(followup.admin)) shouldBe
                ContractRefusal(BusinessError.IMPAIRED, "metadata_unavailable")
        } else {
            val attempts = biz.number(PENDING_ATTEMPTS)
            forceDue()
            tickScheduled(peer)
            biz.number(PENDING_ATTEMPTS) shouldBe attempts + 1
            forceDue()
        }
        biz.revision() shouldBe before
        biz.receiptState(followup.failed.receiptId) shouldBe "PENDING"
        biz.number("SELECT count(*) FROM business_auth.assignment_restore_discharges") shouldBe 0L
    }

    private fun tickScheduled(replica: BusinessContractReplica) {
        // The packaged web runtime supplies Micrometer. Keep this contract test on its existing compile classpath.
        val registryType = Class.forName("io.micrometer.core.instrument.simple.SimpleMeterRegistry")
        val meters = registryType.getConstructor().newInstance()
        try {
            AnnotationConfigApplicationContext().use { context ->
                context.beanFactory.registerSingleton("meterRegistry", meters)
                context.beanFactory.registerSingleton("writeRecoveryRuntime", replica.recovery.runtime)
                context.register(WriteRecoverySchedulingConfiguration::class.java)
                context.refresh()
                context.getBean(WriteRecoveryScheduler::class.java).sweep()
            }
        } finally {
            registryType.getMethod("close").invoke(meters)
        }
    }

    private companion object {
        const val PENDING_ATTEMPTS = "SELECT attempts::bigint FROM business_auth.assignment_hold_recovery WHERE audit_id IS NULL"
    }
}
