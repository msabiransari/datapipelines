package co.datapipelines.integration

import co.datapipelines.application.business.BusinessAssignmentRecoveryActivation
import co.datapipelines.application.business.BusinessAssignmentRecoveryScope
import co.datapipelines.application.business.BusinessAssignmentScopeAdmission
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import java.util.UUID

/** What Business accepts from the two recovery providers, asked through `apply` on both replicas (#1339, C2-13, C2-15). */
internal class RecoveryProviderContractScenario(
    private val harness: BusinessMetadataContractHarness,
) {
    private val pending = ContractRefusal(BusinessError.CONFLICT, "settlement_pending")

    /** A grant that the quarantine ended, the evidence about it, and the two commands that depend on that evidence. */
    private data class Restored(
        val admin: UUID,
        val activation: BusinessAssignmentRecoveryActivation,
        val revoke: BusinessAdminCommand.RevokeAssignment,
        val replacement: BusinessAdminCommand.GrantAssignment,
    )

    private data class Authority(
        val revision: Long,
        val receipts: Long,
        val transitions: Long,
        val continuations: Long,
        val assignments: String?,
    )

    private fun BusinessContractScenario.authority() =
        Authority(
            revision(),
            number("SELECT count(*) FROM business_auth.command_receipts"),
            number("SELECT count(*) FROM public.write_transitions"),
            number("SELECT count(*) FROM business_auth.assignment_restore_continuations"),
            text("SELECT string_agg(id || status || source_revision || grant_revision, ',' ORDER BY id) FROM business_auth.assignments"),
        )

    private fun restored(
        replica: BusinessContractReplica,
        proof: BusinessRestoreEvidence,
    ): Restored {
        val biz = BusinessContractScenario(harness, replica)
        val admin = biz.administrator()
        biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
        val scope = BusinessScope.tenant(biz.tenant(admin))
        val old = biz.holder(admin, biz.client(admin), biz.ordinaryRole(admin), scope)
        val replacement = biz.grant(old.id, biz.ordinaryRole(admin), scope)
        val quarantine = BusinessAdminCommand.RestoreQuarantine(revokedAssignmentIds = setOf(old.assignmentId), reason = "restore")
        val activation = replica.let { biz.applied(quarantine, admin).receiptId.let(it::activationOf) }
        val row = checkNotNull(replica.repositories.grants.findAssignment(old.assignmentId)).restorePin()
        val installation = checkNotNull(replica.repositories.installation.findInstallation()).installationId
        proof.stageIdentity(activation, row)
        proof.admission =
            BusinessAssignmentScopeAdmission.Reconciled(
                BusinessAssignmentRecoveryScope(installation, old.id, row.tenantId, replacement.validity),
                activation,
                missingEndedAssignments = emptySet(),
            )
        val revoke = BusinessAdminCommand.RevokeAssignment(old.assignmentId, scope, row.sourceRevision, "protective close")
        return Restored(admin, activation, revoke, replacement)
    }

    /** Refused as pending with one stored audit row of its own and no change of authority. */
    private fun BusinessContractScenario.refusedAsPending(
        command: BusinessAdminCommand,
        admin: UUID,
    ) = refusedAsPending(command, ContractSender(admin))

    private fun BusinessContractScenario.refusedAsPending(
        command: BusinessAdminCommand,
        sender: ContractSender,
    ) {
        val before = authority()
        val correlation = UUID.randomUUID()
        refused(command, sender.copy(correlationId = correlation)) shouldBe pending
        authority() shouldBe before
        text(
            "SELECT string_agg(outcome || ':' || reason_code, ',') FROM business_auth.audit_events WHERE correlation_id = ?",
            correlation,
        ) shouldBe "DENIED:settlement_pending"
    }

    fun continuationAgreesWithObservation() {
        val proof = BusinessRestoreEvidence()
        val providers = FaultyRecovery(proof)
        harness.onTwoReplicas(ContractBusinessRecovery(providers, providers)) { first, second ->
            val state = restored(first, proof)
            val peers = listOf(first, second).map { BusinessContractScenario(harness, it) }
            val agreeing = proof.history.continuations.single()
            val disagreeing =
                listOf(
                    agreeing.copy(allocationId = UUID.randomUUID()),
                    agreeing.copy(recoveryEpochId = UUID.randomUUID()),
                    agreeing.copy(restoreEpoch = agreeing.restoreEpoch + 1),
                )
            for (evidence in disagreeing) {
                proof.history = proof.history.copy(continuations = listOf(evidence))
                peers.forEach { withClue(evidence) { it.refusedAsPending(state.revoke, state.admin) } }
            }
            proof.history = proof.history.copy(continuations = listOf(agreeing))
            providers.fault = ProviderFault.OBSERVER_SUPERSEDED
            peers.forEach { it.refusedAsPending(state.revoke, state.admin) }
            providers.fault = ProviderFault.NONE

            val receipt = peers.last().applied(state.revoke, state.admin)
            peers.first().storedContinuation(receipt.receiptId) shouldBe
                "${state.activation.allocationId}:${state.activation.epochId}:${state.activation.boundaryReceiptId}"
            providers.open.get() shouldBe 0
        }
    }

    /** Nobody observes scopes here, so the evidence alone names the allocation and the epoch. */
    fun continuationWithoutObserver() {
        val proof = BusinessRestoreEvidence()
        harness.onTwoReplicas(ContractBusinessRecovery(evidenceProvider = proof)) { first, second ->
            val state = restored(first, proof)
            val evidence =
                proof.history.continuations
                    .single()
                    .copy(allocationId = UUID.randomUUID(), recoveryEpochId = UUID.randomUUID())
            proof.history = proof.history.copy(continuations = listOf(evidence))
            val receipt = BusinessContractScenario(harness, second).applied(state.revoke, state.admin)
            BusinessContractScenario(harness, first).storedContinuation(receipt.receiptId) shouldBe
                "${evidence.allocationId}:${evidence.recoveryEpochId}:${evidence.boundaryReceiptId}"
        }
    }

    private fun BusinessContractScenario.storedContinuation(receipt: UUID): String? =
        text(
            """
            SELECT allocation_id || ':' || recovery_epoch_id || ':' || boundary_receipt_id
              FROM business_auth.assignment_restore_continuations WHERE receipt_id = ?
            """.trimIndent(),
            receipt,
        )

    /** A provider that answers "unknown" or "absent" and one that throws are the same to the caller and to the audit. */
    fun failingProvider(fault: ProviderFault) {
        val proof = BusinessRestoreEvidence()
        val providers = FaultyRecovery(proof)
        harness.onTwoReplicas(ContractBusinessRecovery(providers, providers)) { first, second ->
            val state = restored(first, proof)
            val peers = listOf(first, second).map { BusinessContractScenario(harness, it) }
            providers.fault = fault
            // An observer that answers "unknown" never kept a protective close from its own independent evidence.
            val dependent = listOfNotNull(state.revoke.takeIf { fault != ProviderFault.OBSERVER_UNKNOWN }, state.replacement)
            for (peer in peers) {
                for (command in dependent) {
                    withClue("$fault ${command.commandKind}") { peer.refusedAsPending(command, state.admin) }
                }
            }
            providers.fault = ProviderFault.NONE
            peers.last().applied(state.revoke, state.admin)
            providers.open.get() shouldBe 0
        }
    }

    /** Neither answer needs the evidence it asked for, but an attempt whose provider failed decides nothing. */
    fun unneededEvidenceFails() {
        val proof = BusinessRestoreEvidence()
        val providers = FaultyRecovery(proof)
        harness.onTwoReplicas(ContractBusinessRecovery(providers, providers)) { first, second ->
            val state = restored(first, proof)
            val biz = BusinessContractScenario(harness, first)
            val peer = BusinessContractScenario(harness, second)
            val person = biz.human(state.admin)
            biz.applied(biz.membership(checkNotNull(state.replacement.scope.tenantId), person), state.admin)
            val grant = biz.grant(person, state.replacement.roleId, state.replacement.scope)
            val admission = proof.admission as BusinessAssignmentScopeAdmission.Reconciled
            proof.admission = admission.copy(scope = admission.scope.copy(principalId = person, interval = grant.validity))

            providers.fault = ProviderFault.EVIDENCE_THROWS
            peer.refusedAsPending(grant, state.admin)
            providers.fault = ProviderFault.EVIDENCE_ABSENT
            peer.applied(grant, state.admin)
            biz.assignmentState(grant.assignmentId) shouldBe "ACTIVE"
        }
    }

    /** The command is committed when its observations are closed, so a failing close must not take its answer away. */
    fun failingCloseKeepsTheAnswer() {
        val proof = BusinessRestoreEvidence()
        val providers = FaultyRecovery(proof)
        harness.onTwoReplicas(ContractBusinessRecovery(providers, providers)) { first, second ->
            val state = restored(first, proof)
            val biz = BusinessContractScenario(harness, first)
            providers.fault = ProviderFault.CLOSE_THROWS
            biz.refusedAsPending(state.replacement, state.admin)
            val sender = ContractSender(state.admin, revision = biz.revision())
            val receipt = biz.applied(state.revoke, sender)
            BusinessContractScenario(harness, second).applied(state.revoke, sender).receiptId shouldBe receipt.receiptId
            providers.open.get() shouldBe 0
        }
    }

    /** Exact replay of a human tenant grant refuses as pending during a provider outage, keeping caller/digest order (#1339 F6). */
    fun grantReplayRefusedDuringProviderOutage() {
        val proof = BusinessRestoreEvidence()
        val providers = FaultyRecovery(proof)
        harness.onTwoReplicas(ContractBusinessRecovery(providers, providers)) { first, second ->
            val state = restored(first, proof)
            val peers = listOf(first, second).map { BusinessContractScenario(harness, it) }
            val biz = peers.first()
            val scope = state.replacement.scope
            val tenant = checkNotNull(scope.tenantId)
            val scopedAdmin = tenantScopedAdmin(biz, state.admin, scope, proof)
            val person = biz.human(state.admin)
            biz.applied(biz.membership(tenant, person), state.admin)
            val grant = biz.grant(person, state.replacement.roleId, scope)
            reconcileFor(proof, person, tenant, grant.validity)
            val grantSender = ContractSender(scopedAdmin.id, revision = biz.revision())
            val grantReceipt = biz.applied(grant, grantSender)
            val revokeSender = ContractSender(state.admin, revision = biz.revision())
            val revokeReceipt = biz.applied(state.revoke, revokeSender)

            val fresh = biz.grant(biz.human(state.admin).also { biz.applied(biz.membership(tenant, it), state.admin) }, grant.roleId, scope)
            for (fault in listOf(ProviderFault.EVIDENCE_THROWS, ProviderFault.OBSERVER_THROWS)) {
                providers.fault = fault
                verifyOutageReplay(peers, grant, grantSender, state.revoke, revokeSender, revokeReceipt.receiptId, fresh, state.admin)
            }

            providers.fault = ProviderFault.NONE
            peers.forEach { peer ->
                val replayed = peer.applied(grant, grantSender)
                replayed.receiptId shouldBe grantReceipt.receiptId
                replayed.replayed shouldBe true
            }

            biz.applied(BusinessAdminCommand.RevokeAssignment(scopedAdmin.tenantAssignmentId, scope, 2L, "drop scope"), state.admin)
            for (fault in listOf(ProviderFault.EVIDENCE_THROWS, ProviderFault.OBSERVER_THROWS)) {
                providers.fault = fault
                peers.forEach { peer ->
                    val before = peer.authority()
                    peer.refused(grant, grantSender) shouldBe ContractRefusal(BusinessError.DENIED, "caller_not_authorized")
                    peer.authority() shouldBe before
                }
            }
            providers.open.get() shouldBe 0
        }
    }

    private data class ScopedAdmin(
        val id: UUID,
        val tenantAssignmentId: UUID,
    )

    private fun tenantScopedAdmin(
        biz: BusinessContractScenario,
        admin: UUID,
        scope: BusinessScope,
        proof: BusinessRestoreEvidence,
    ): ScopedAdmin {
        val id = biz.human(admin)
        val tenant = checkNotNull(scope.tenantId)
        val otherTenant = biz.tenant(admin)
        biz.applied(biz.membership(tenant, id), admin)
        biz.applied(biz.membership(otherTenant, id), admin)
        val inScope = biz.grant(id, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID, scope)
        reconcileFor(proof, id, tenant, inScope.validity)
        biz.approved(inScope, admin)
        val elsewhere = biz.grant(id, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID, BusinessScope.tenant(otherTenant))
        reconcileFor(proof, id, otherTenant, elsewhere.validity)
        biz.approved(elsewhere, admin)
        return ScopedAdmin(id, inScope.assignmentId)
    }

    @Suppress("LongParameterList")
    private fun verifyOutageReplay(
        peers: List<BusinessContractScenario>,
        grant: BusinessAdminCommand.GrantAssignment,
        grantSender: ContractSender,
        revoke: BusinessAdminCommand.RevokeAssignment,
        revokeSender: ContractSender,
        revokeReceiptId: UUID,
        fresh: BusinessAdminCommand.GrantAssignment,
        admin: UUID,
    ) {
        val differentDigest = grant.copy(assignmentId = UUID.randomUUID())
        for (peer in peers) {
            peer.refusedAsPending(grant, grantSender)
            val before = peer.authority()
            peer.refused(differentDigest, grantSender) shouldBe ContractRefusal(BusinessError.CONFLICT, "idempotency_digest_mismatch")
            peer.authority() shouldBe before
            peer.refusedAsPending(fresh, admin)
            val replayedRevoke = peer.applied(revoke, revokeSender)
            replayedRevoke.receiptId shouldBe revokeReceiptId
            replayedRevoke.replayed shouldBe true
        }
    }

    /** A failing human recovery provider is never called for, and never refuses, a service or missing-principal grant (#1339 F7). */
    fun serviceAndMissingPrincipalBypassHumanRecovery() {
        val proof = BusinessRestoreEvidence()
        val providers = FaultyRecovery(proof)
        harness.onTwoReplicas(ContractBusinessRecovery(providers, providers)) { first, second ->
            val state = restored(first, proof)
            val biz = BusinessContractScenario(harness, first)
            val peer = BusinessContractScenario(harness, second)
            val scope = state.replacement.scope
            val tenant = checkNotNull(scope.tenantId)
            val owner = biz.human(state.admin)
            val service = UUID.randomUUID()
            biz.applied(BusinessAdminCommand.CreatePrincipal(service, BusinessPrincipalKind.SERVICE, ownerPrincipalId = owner), state.admin)
            biz.applied(biz.membership(tenant, service), state.admin)
            val roles = listOf(biz.ordinaryRole(state.admin), biz.ordinaryRole(state.admin))
            val human = biz.human(state.admin)
            biz.applied(biz.membership(tenant, human), state.admin)

            listOf(ProviderFault.OBSERVER_THROWS, ProviderFault.EVIDENCE_THROWS).forEachIndexed { idx, fault ->
                providers.fault = fault
                val scopeBefore = providers.scopeCalls.get()
                val evidenceBefore = providers.evidenceCalls.get()
                val serviceGrant = biz.grant(service, roles[idx], scope)
                val sender = ContractSender(state.admin, revision = biz.revision())
                val receipt = peer.applied(serviceGrant, sender)
                biz.assignmentState(serviceGrant.assignmentId) shouldBe "ACTIVE"
                biz.applied(serviceGrant, sender).receiptId shouldBe receipt.receiptId
                peer.refused(biz.grant(service, roles[idx], scope), ContractSender(state.admin)) shouldBe
                    ContractRefusal(BusinessError.CONFLICT, "overlapping_active_assignment")
                peer.refused(biz.grant(UUID.randomUUID(), roles[idx], scope), ContractSender(state.admin)) shouldBe
                    ContractRefusal(BusinessError.CONCEALED, "principal_not_found")
                providers.scopeCalls.get() shouldBe scopeBefore
                providers.evidenceCalls.get() shouldBe evidenceBefore

                val humanGrant = biz.grant(human, roles[idx], scope)
                reconcileFor(proof, human, tenant, humanGrant.validity)
                peer.refusedAsPending(humanGrant, state.admin)
                providers.scopeCalls.get() shouldBeGreaterThan scopeBefore
                if (fault == ProviderFault.EVIDENCE_THROWS) providers.evidenceCalls.get() shouldBeGreaterThan evidenceBefore
            }
            providers.open.get() shouldBe 0
        }
    }

    private fun reconcileFor(
        proof: BusinessRestoreEvidence,
        principalId: UUID,
        tenantId: UUID,
        validity: co.datapipelines.authorization.ValidityInterval,
    ) {
        val current = proof.admission as BusinessAssignmentScopeAdmission.Reconciled
        proof.admission = current.copy(scope = current.scope.copy(principalId = principalId, tenantId = tenantId, interval = validity))
    }
}
