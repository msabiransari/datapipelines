package co.datapipelines.application.business

import co.datapipelines.application.business.BusinessAssignmentRecoveryConsumer.Companion.predecessor
import co.datapipelines.application.transition.WriteRecoveryAssembly
import co.datapipelines.auth.business.BusinessAssignmentHeldPair
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminReceipt
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/** Exercises Business settlement against real F02 receipts, both with and without an earlier failed close. */
internal class BusinessAssignmentRecoveryScenario(
    private val bed: BusinessTestBed,
    private val biz: BusinessScenario,
) {
    fun proveReplacementAndRelease(
        held: Boolean,
        admin: UUID,
    ) {
        biz.multiTenant(admin)
        val tenant = biz.tenant(admin)
        val principal = biz.human(admin)
        biz.member(admin, tenant, principal)
        val scope = BusinessScope.tenant(tenant)
        val oldRole = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val replacementRole = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val start = biz.now()
        val boundary = start.plusSeconds(60)
        val old = biz.grant(principal, oldRole, scope, validity = ValidityInterval(start, boundary))
        biz.granted(admin, old, approved = false)
        val fresh = biz.grant(principal, replacementRole, scope, validity = ValidityInterval(if (held) boundary else start, null))
        val earlier =
            if (held) {
                biz.granted(admin, fresh, approved = false)
                startFailedClose(admin, old, fresh.assignmentId)
            } else {
                null
            }
        val quarantine =
            biz.applied(BusinessAdminCommand.RestoreQuarantine(revokedAssignmentIds = setOf(old.assignmentId), reason = "restore"), admin)
        earlier?.let(::finishFailedClose)
        val installation = checkNotNull(bed.repositories.installation.findInstallation())
        val activation =
            BusinessAssignmentRecoveryActivation(
                UUID.randomUUID(),
                UUID.randomUUID(),
                installation.restoreEpoch,
                quarantine.receiptId,
                1L,
                UUID.randomUUID(),
                "verified-empty-tail",
            )
        val row = checkNotNull(bed.repositories.grants.findAssignment(old.assignmentId)).predecessor(tenant)
        val proof = RecoveryProof(activation, row)

        bed.withAssignmentRecovery(proof, proof) { runtime, recovery ->
            val sender = Sender(admin)
            supplySettlement(runtime, sender, scope, proof, earlier)
            proveReplacement(held, runtime, recovery, proof, fresh, sender)
            if (earlier != null) assertDischarged(earlier.receipt)
        }
    }

    private data class FailedClose(
        val receipt: BusinessAdminReceipt,
        val row: BusinessAssignmentPredecessor,
        val decision: BusinessAssignmentDecisionPin,
    )

    private fun startFailedClose(
        admin: UUID,
        old: BusinessAdminCommand.GrantAssignment,
        survivor: UUID,
    ): FailedClose {
        val client = biz.client(admin)
        biz.admitted(admin, client, old.principalId)
        val sid = biz.opened(admin, biz.session(client, old.principalId, old.assignmentId))
        val sample = SampleWrite(old.principalId, client, old.assignmentId, old.roleId, sid, scope = old.scope)
        val write = bed.admit(sample.command(bed, biz.now())).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
        bed.markLegacyAssignments(old.assignmentId, survivor)
        val command = BusinessAdminCommand.DisableAssignment(old.assignmentId, old.scope, 2L, "disable before restore")
        val receipt = biz.send(command, Sender(admin)).shouldBeInstanceOf<BusinessAdminOutcome.Pending>().receipt
        val row = checkNotNull(bed.repositories.grants.findAssignment(old.assignmentId)).predecessor(checkNotNull(old.scope.tenantId))
        return FailedClose(receipt, row, BusinessAssignmentDecisionPin(write.decisionId, write.authority.datasourceId, write.commandDigest))
    }

    private fun finishFailedClose(earlier: FailedClose) {
        bed.migrator.update("UPDATE public.write_recovery_work SET next_attempt_at = clock_timestamp()")
        bed.recovery.runtime.tick()
        bed.migrator.queryForObject(
            "SELECT state FROM public.write_transitions WHERE transition_id = ?",
            String::class.java,
            earlier.receipt.transitionId,
        ) shouldBe "failed"
    }

    private fun supplySettlement(
        runtime: BusinessMetadataRuntime,
        sender: Sender,
        scope: BusinessScope,
        proof: RecoveryProof,
        earlier: FailedClose?,
    ) {
        val row = proof.row
        val revoke = BusinessAdminCommand.RevokeAssignment(row.assignmentId, scope, row.sourceRevision, "protective")
        val closed = biz.send(revoke, sender, runtime.administration).shouldBeInstanceOf<BusinessAdminOutcome.Applied>().receipt
        val fence = bed.digests.fenceKey(WriteFenceTargets.grant("business", row.assignmentId.toString()))
        val transition = checkNotNull(closed.transitionId)
        val close = closeEvidence(closed, row)
        val owner =
            checkNotNull(
                bed.repositories.grants.assignmentCloses
                    .fence(fence.bytes())
                    ?.owner,
            )
        owner shouldBe (earlier?.receipt?.transitionId ?: transition)
        val priorEvidence = earlier?.let { closeEvidence(it.receipt, it.row, it.decision) }
        proof.settlements =
            listOf(
                BusinessAssignmentSettlementEvidence(proof.activation, row, fence, close, listOfNotNull(priorEvidence), owner),
            )
    }

    private fun closeEvidence(
        receipt: BusinessAdminReceipt,
        row: BusinessAssignmentPredecessor,
        pin: BusinessAssignmentDecisionPin? = null,
    ): BusinessAssignmentCloseEvidence {
        val transition = checkNotNull(receipt.transitionId)
        val binding = checkNotNull(bed.repositories.installation.findCommandReceiptByTransition(transition))
        val closes = bed.repositories.grants.assignmentCloses
        val epoch = checkNotNull(closes.closesOf(row.assignmentId).single { it.transitionId == transition }.epoch)
        val terminal =
            pin?.let {
                closes.decisionsOf(transition).single().state shouldBe "cancelled"
                BusinessAssignmentTerminalWrite(
                    it.decisionId,
                    it.writerId,
                    it.commandDigest,
                    it.decisionId.toString(),
                    BusinessAssignmentWriteOutcome.CANCELLED,
                )
            }
        return BusinessAssignmentCloseEvidence(
            receipt.receiptId,
            binding.commandIdentityKey,
            binding.requestDigest,
            receipt.resultingRevision,
            transition,
            row,
            epoch,
            setOfNotNull(pin),
            setOfNotNull(terminal),
        )
    }

    private fun assertDischarged(receipt: BusinessAdminReceipt) {
        val original = checkNotNull(bed.repositories.installation.findCommandReceiptByTransition(checkNotNull(receipt.transitionId)))
        original.id shouldBe receipt.receiptId
        original.resultRevision shouldBe receipt.resultingRevision
        original.state shouldBe "REJECTED"
        original.resultRef shouldBe "CONTEXT_CHANGED:transition_failed"
        biz.count("business_auth.assignment_restore_discharges") shouldBe 1L
    }

    private fun proveReplacement(
        held: Boolean,
        runtime: BusinessMetadataRuntime,
        recovery: WriteRecoveryAssembly,
        proof: RecoveryProof,
        fresh: BusinessAdminCommand.GrantAssignment,
        sender: Sender,
    ) {
        val activation = proof.activation
        val installation = checkNotNull(bed.repositories.installation.findInstallation())
        val tenant = checkNotNull(fresh.scope.tenantId)
        val interval = fresh.validity.takeUnless { held }
        val scope = BusinessAssignmentRecoveryScope(installation.installationId, fresh.principalId, tenant, interval)
        if (held) {
            val survivor = checkNotNull(bed.repositories.grants.findAssignment(fresh.assignmentId)).predecessor(tenant)
            val pair = BusinessAssignmentHeldPair(fresh.principalId, tenant)
            TransactionTemplate(bed.transactionManager).executeWithoutResult {
                runtime.assignmentHoldRecovery.stageActivation(installation.installationId, activation, setOf(pair))
            }
            val heldCount = biz.count("business_auth.assignment_hold_members")
            recovery.runtime.tick()
            biz.count("business_auth.assignment_hold_members") shouldBe heldCount
            proof.admission = BusinessAssignmentScopeAdmission.Reconciled(scope, activation, emptySet(), setOf(survivor))
            bed.migrator.update("UPDATE business_auth.assignment_hold_recovery SET due_at = clock_timestamp() WHERE audit_id IS NULL")
            recovery.runtime.tick()
            biz.count("business_auth.assignment_hold_members") shouldBe 0L
        } else {
            biz.refused(fresh, sender, runtime.administration) shouldBe Refusal(BusinessError.CONFLICT, "idempotency_digest_mismatch")
            val freshSender = Sender(sender.caller)
            biz.refused(fresh, freshSender, runtime.administration) shouldBe Refusal(BusinessError.CONFLICT, "settlement_pending")
            proof.admission = BusinessAssignmentScopeAdmission.Reconciled(scope, activation, emptySet())
            biz.send(fresh, freshSender, runtime.administration).shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
        }
    }

    private class RecoveryProof(
        val activation: BusinessAssignmentRecoveryActivation,
        val row: BusinessAssignmentPredecessor,
    ) : BusinessAssignmentScopeObserver,
        BusinessAssignmentEvidenceProvider {
        var admission: BusinessAssignmentScopeAdmission = BusinessAssignmentScopeAdmission.Unknown
        var settlements: List<BusinessAssignmentSettlementEvidence> = emptyList()
        private val continuation =
            BusinessAssignmentContinuationEvidence(
                activation.allocationId,
                activation.boundaryReceiptId,
                activation.epochId,
                activation.restoreEpoch,
                row,
                activation.historyEnd,
            )

        override fun observe(scope: BusinessAssignmentRecoveryScope): BusinessAssignmentScopeObservation =
            object : BusinessAssignmentScopeObservation {
                override val admission = this@RecoveryProof.admission

                override fun isCurrent() = this@RecoveryProof.admission == admission

                override fun close() = Unit
            }

        override fun observe(
            scope: BusinessAssignmentRecoveryScope,
            deadline: Instant,
        ): BusinessAssignmentEvidenceObservation =
            object : BusinessAssignmentEvidenceObservation {
                override val continuations = listOf(continuation)
                override val settlements = this@RecoveryProof.settlements

                override fun isCurrent() = this@RecoveryProof.settlements == settlements

                override fun close() = Unit
            }
    }
}
