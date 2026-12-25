package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.business.BusinessAssignmentPredecessor
import co.datapipelines.application.business.BusinessAssignmentRecoveryActivation
import co.datapipelines.application.business.BusinessAssignmentRecoveryScope
import co.datapipelines.application.business.BusinessAssignmentScopeAdmission
import co.datapipelines.application.business.BusinessAssignmentSettlementEvidence
import co.datapipelines.application.business.BusinessWriteAssignments
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/** What an operator does after the metadata database was restored from a backup (#1292 A10). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RestoreBusinessMetadataContractTest {
    private val database: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_restore_1292") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate()
    }

    @BeforeEach
    fun emptyDatabase() {
        harness.reset()
    }

    private fun BusinessContractScenario.epoch() = number("SELECT restore_epoch FROM business_auth.installation")

    private fun BusinessContractScenario.pendingLink(admin: UUID): UUID =
        stageVerifiedPendingLink(human(admin), email = "waiting-${UUID.randomUUID()}@example.test", subject = "waiting")

    private fun BusinessContractScenario.linkState(id: UUID) = text("SELECT status FROM business_auth.identity_links WHERE id = ?", id)

    @Test
    fun `restore quarantine rotates restore_epoch and revokes active sessions`() {
        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val admin = biz.administrator()
            val person = biz.holder(admin, biz.client(admin), biz.ordinaryRole(admin))
            val linkId = biz.pendingLink(admin)
            val before = biz.epoch()
            biz.sessionState(person.sid) shouldBe "ACTIVE"

            biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "restored"), admin)

            biz.epoch() shouldBe before + 1
            biz.sessionState(person.sid) shouldBe "REVOKED"
            biz.linkState(linkId) shouldBe "QUARANTINED"

            // Even a session that somehow still reads active is refused, because its epoch is over.
            harness.migrator.update("UPDATE business_auth.sessions SET state = 'ACTIVE' WHERE sid = ?", person.sid)
            replica.runtime.transitionAdapters.liveAuthority
                .requireCurrent(biz.write(person, replica), lockedEpochs = emptyMap())
                .shouldBeInstanceOf<LiveAuthorityVerdict.Denied>()
                .reason shouldBe "session_restore_epoch_stale"
        }
    }

    @Test
    fun `a restored backup does not bring a revoked grant or an old session back`() {
        val before = prepareAndRevoke()
        harness.restore(before.checkpoint)

        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            // The backup knows nothing of the revocation: without the quarantine the old access would be back.
            biz.assignmentState(before.revoked.assignmentId) shouldBe "ACTIVE"
            biz.sessionState(before.revoked.sid) shouldBe "ACTIVE"
            val epoch = biz.epoch()

            val quarantine =
                BusinessAdminCommand.RestoreQuarantine(
                    revokedAssignmentIds = setOf(before.revoked.assignmentId),
                    reason = "restored; revocations from the ticket system",
                )
            biz.applied(quarantine, before.admin)

            biz.epoch() shouldBe epoch + 1
            biz.assignmentState(before.revoked.assignmentId) shouldBe "REVOKED"
            biz.assignmentState(before.unaffected.assignmentId) shouldBe "ACTIVE"
            listOf(before.revoked, before.unaffected).forEach { person ->
                biz.sessionState(person.sid) shouldBe "REVOKED"
                biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            }
            val again = before.unaffected.copy(sid = biz.sessionOf(before.admin, before.unaffected))
            biz.admit(again).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }

    @Test
    fun `a fresh revoke of a quarantined tenant grant waits for predecessor proof on either peer`() {
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val admin = biz.administrator()
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val old = biz.holder(admin, biz.client(admin), biz.ordinaryRole(admin), scope)
            val replacement = biz.grant(old.id, biz.ordinaryRole(admin), scope)
            val quarantine = BusinessAdminCommand.RestoreQuarantine(revokedAssignmentIds = setOf(old.assignmentId), reason = "restored")
            val request = ContractSender(admin, revision = biz.revision())
            val quarantined = biz.applied(quarantine, request)
            biz.assignmentState(old.assignmentId) shouldBe "REVOKED"
            val replay = BusinessContractScenario(harness, second).applied(quarantine, request)
            replay.receiptId shouldBe quarantined.receiptId
            replay.replayed shouldBe true
            biz.number("SELECT count(*) FROM business_auth.assignment_restore_boundaries") shouldBe 1L
            biz.number("SELECT count(*) FROM business_auth.assignment_restore_observations") shouldBe 1L
            biz.text(
                "SELECT previous_status FROM business_auth.assignment_restore_observations WHERE assignment_id = ?",
                old.assignmentId,
            ) shouldBe "ACTIVE"
            biz.text("SELECT result_revision::text FROM business_auth.command_receipts WHERE id = ?", quarantined.receiptId) shouldBe
                biz.revision().toString()
            val revision = biz.revision()
            val receipts = biz.number("SELECT count(*) FROM business_auth.command_receipts")
            val revoke = BusinessAdminCommand.RevokeAssignment(old.assignmentId, scope, 2L, "close restored grant")

            for (replica in listOf(first, second)) {
                val peer = BusinessContractScenario(harness, replica)
                peer.refused(revoke, ContractSender(admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
                peer.refused(replacement, ContractSender(admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
                peer.revision() shouldBe revision
                peer.number("SELECT count(*) FROM business_auth.command_receipts") shouldBe receipts
                peer.assignmentState(old.assignmentId) shouldBe "REVOKED"
                replica.repositories.grants.findAssignment(replacement.assignmentId) shouldBe null
            }
        }
    }

    @Test
    fun `an empty quarantine blocks a peer when the affected assignment is missing from the restored image`() {
        WriteAdmissionContractHarness().use { writer ->
            val lost = prepareMissingHistory(writer)
            writer.readWriterReceipt(lost.decision.decisionId) shouldBe null
            harness.restore(lost.checkpoint)
            val marker =
                harness.onTwoReplicas { first, second ->
                    val biz = BusinessContractScenario(harness, first)
                    first.repositories.grants.findAssignment(lost.grant.assignmentId) shouldBe null
                    val quarantine = biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "empty restore selection"), lost.admin)
                    verifyMissingOnBoth(first, second, lost, markerCount = 1)
                    quarantine.receiptId
                }
            val verifier = BusinessRestoreEvidence()
            harness.onTwoReplicas(ContractBusinessRecovery(verifier, verifier, writer.businessWriter())) { first, second ->
                val admission = first.admittedScope(lost.grant, marker)
                verifier.admission = admission.copy(missingEndedAssignments = setOf(lost.predecessor))
                verifyMissingOnBoth(first, second, lost, markerCount = 1)
            }

            harness.restore(lost.checkpoint)
            harness.onTwoReplicas(ContractBusinessRecovery(verifier, verifier, writer.businessWriter())) { first, second ->
                for (denied in listOf(BusinessAssignmentScopeAdmission.Held, BusinessAssignmentScopeAdmission.Unknown)) {
                    verifier.admission = denied
                    verifyMissingOnBoth(first, second, lost, markerCount = 0)
                }
            }
            writer.readWriterReceipt(lost.decision.decisionId) shouldBe null
            writer.countWriterTable("app_settings") shouldBe 0L
        }
    }

    private data class MissingHistory(
        val admin: UUID,
        val grant: BusinessAdminCommand.GrantAssignment,
        val checkpoint: String,
        val decision: WriteAdmissionRecord,
        val predecessor: BusinessAssignmentPredecessor,
    )

    private fun prepareMissingHistory(writer: WriteAdmissionContractHarness): MissingHistory =
        harness.openReplica(restore = ContractBusinessRecovery(writer = writer.businessWriter())).use { first ->
            val biz = BusinessContractScenario(harness, first)
            val admin = biz.administrator()
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val principal = biz.human(admin)
            val client = biz.client(admin)
            biz.admitted(admin, client, principal)
            biz.applied(biz.membership(requireNotNull(scope.tenantId), principal), admin)
            val grant = biz.grant(principal, biz.ordinaryRole(admin), scope)
            val checkpoint = harness.checkpoint()
            biz.applied(grant, admin)
            val sid = biz.session(admin, client, principal, grant.assignmentId)
            val holder = ContractHolder(principal, grant.roleId, grant.assignmentId, client, sid, scope)
            val decision = biz.admit(holder).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val revoke = BusinessAdminCommand.RevokeAssignment(grant.assignmentId, scope, 2L, "revoke before lost tail")
            biz.send(revoke, ContractSender(admin)).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            val predecessor = checkNotNull(first.repositories.grants.findAssignment(grant.assignmentId)).restorePin()
            predecessor.status shouldBe "REVOKED"
            MissingHistory(admin, grant, checkpoint, decision, predecessor)
        }

    private fun verifyMissingOnBoth(
        first: BusinessContractReplica,
        second: BusinessContractReplica,
        lost: MissingHistory,
        markerCount: Long,
    ) {
        val biz = BusinessContractScenario(harness, first)
        val peer = BusinessContractScenario(harness, second)
        val revision = biz.revision()
        val receipts = biz.number("SELECT count(*) FROM business_auth.command_receipts")
        for (caller in listOf(biz, peer)) {
            caller.refused(lost.grant, ContractSender(lost.admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
            caller.revision() shouldBe revision
            caller.text("SELECT count(*)::text FROM business_auth.assignments WHERE id = ?", lost.grant.assignmentId) shouldBe "0"
            caller.number("SELECT count(*) FROM business_auth.command_receipts") shouldBe receipts
            caller.number("SELECT count(*) FROM business_auth.assignment_restore_boundaries") shouldBe markerCount
            caller.number("SELECT count(*) FROM business_auth.assignment_restore_observations") shouldBe 0L
        }
    }

    @Test
    fun `a settled ordinary tenant revoke replays and permits a peer replacement on continuous history`() {
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val peer = BusinessContractScenario(harness, second)
            val admin = biz.administrator()
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val old = biz.holder(admin, biz.client(admin), biz.ordinaryRole(admin), scope)
            val replacement = biz.grant(old.id, biz.ordinaryRole(admin), scope)
            val revoke = BusinessAdminCommand.RevokeAssignment(old.assignmentId, scope, 2L, "ordinary close")
            val sender = ContractSender(admin, revision = biz.revision())
            val receipt = biz.applied(revoke, sender)

            val replay = peer.send(revoke, sender).shouldBeInstanceOf<BusinessAdminOutcome.Applied>().receipt
            replay.receiptId shouldBe receipt.receiptId
            replay.replayed shouldBe true
            peer.refused(revoke, ContractSender(admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "already_applied")
            peer.applied(replacement, admin)
            biz.assignmentState(old.assignmentId) shouldBe "REVOKED"
            biz.assignmentState(replacement.assignmentId) shouldBe "ACTIVE"
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["empty", "link-only", "unrelated-assignment"])
    fun `the boundary covers a predecessor omitted from the quarantine selection`(selection: String) {
        val verifier = BusinessRestoreEvidence()
        harness.onTwoReplicas(ContractBusinessRecovery(verifier, verifier)) { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val peer = BusinessContractScenario(harness, second)
            val admin = biz.administrator()
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val old = biz.holder(admin, biz.client(admin), biz.ordinaryRole(admin), scope)
            val replacement = biz.grant(old.id, biz.ordinaryRole(admin), scope)
            val quarantine = selectionFor(biz, admin, old, selection)
            val sender = ContractSender(admin, revision = biz.revision())
            val boundary = biz.applied(quarantine, sender)
            peer.applied(quarantine, sender).receiptId shouldBe boundary.receiptId
            biz.assignmentState(old.assignmentId) shouldBe "ACTIVE"
            val revoke = BusinessAdminCommand.RevokeAssignment(old.assignmentId, scope, 2L, "ordinary close of unnamed predecessor")
            val closed = biz.applied(revoke, admin)
            val predecessor = checkNotNull(first.repositories.grants.findAssignment(old.assignmentId)).restorePin()
            val admission = second.admittedScope(replacement, boundary.receiptId)
            verifier.admission = admission
            val revision = biz.revision()
            peer.refused(replacement, ContractSender(admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
            peer.revision() shouldBe revision
            second.repositories.grants.findAssignment(replacement.assignmentId) shouldBe null

            val close = first.closeEvidence(closed, predecessor, emptySet(), emptySet())
            val fence = harness.digests.fenceKey(WriteFenceTargets.grant("business", old.assignmentId.toString()))
            val settlement =
                BusinessAssignmentSettlementEvidence(admission.activation, predecessor, fence, close, emptyList(), close.transitionId)
            verifier.history = verifier.history.copy(settlements = listOf(settlement))
            peer.applied(replacement, admin)
            biz.assignmentState(old.assignmentId) shouldBe "REVOKED"
            biz.assignmentState(replacement.assignmentId) shouldBe "ACTIVE"
            biz.number("SELECT count(*) FROM business_auth.assignment_restore_boundaries") shouldBe 1L
            biz.text(
                """
                SELECT (b.authorization_revision < m.authorization_revision)::text
                  FROM business_auth.assignment_births b CROSS JOIN business_auth.assignment_restore_boundaries m
                 WHERE b.assignment_id = ? AND m.receipt_id = ?
                """.trimIndent(),
                old.assignmentId,
                boundary.receiptId,
            ) shouldBe "true"
        }
    }

    private fun selectionFor(
        biz: BusinessContractScenario,
        admin: UUID,
        old: ContractHolder,
        selection: String,
    ): BusinessAdminCommand.RestoreQuarantine =
        when (selection) {
            "empty" -> {
                BusinessAdminCommand.RestoreQuarantine(reason = "empty")
            }

            "link-only" -> {
                BusinessAdminCommand.RestoreQuarantine(revokedLinkIds = setOf(biz.pendingLink(admin)), reason = "link-only")
            }

            else -> {
                val other = biz.holder(admin, old.clientId, old.roleId, old.scope)
                BusinessAdminCommand.RestoreQuarantine(revokedAssignmentIds = setOf(other.assignmentId), reason = "unrelated")
            }
        }

    @Test
    fun `a verified scope uses ordinary settlement for a post quarantine birth until a later quarantine`() {
        val observer = BusinessRestoreEvidence()
        harness.onTwoReplicas(ContractBusinessRecovery(scopeObserver = observer)) { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val peer = BusinessContractScenario(harness, second)
            val admin = biz.administrator()
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val id = biz.human(admin)
            biz.applied(biz.membership(checkNotNull(scope.tenantId), id), admin)
            val roles = List(3) { biz.ordinaryRole(admin) }
            val boundary = biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "first boundary"), admin)
            val firstGrant = biz.grant(id, roles[0], scope)
            peer.refused(firstGrant, ContractSender(admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
            observer.admission = second.admittedScope(firstGrant, boundary.receiptId)
            val born = biz.applied(firstGrant, admin)
            (born.resultingRevision > boundary.resultingRevision) shouldBe true
            biz.applied(BusinessAdminCommand.RevokeAssignment(firstGrant.assignmentId, scope, 2, "ordinary close"), admin)
            val next = biz.grant(id, roles[1], scope)
            observer.admission = second.admittedScope(next, boundary.receiptId)
            peer.applied(next, admin)
            val later = biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "second boundary"), admin)
            biz.applied(BusinessAdminCommand.RevokeAssignment(next.assignmentId, scope, 2, "ordinary close after restore"), admin)
            val last = biz.grant(id, roles[2], scope)
            observer.admission = second.admittedScope(last, later.receiptId)
            peer.refused(last, ContractSender(admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
            second.repositories.grants.findAssignment(last.assignmentId) shouldBe null
            biz.assignmentState(next.assignmentId) shouldBe "REVOKED"
            biz.number("SELECT count(*) FROM business_auth.assignment_restore_boundaries") shouldBe 2L
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an explicit hold and unknown scope currency refuse an otherwise eligible empty pair on both peers`(announced: Boolean) {
        val observer = BusinessRestoreEvidence()
        harness.onTwoReplicas(ContractBusinessRecovery(scopeObserver = observer)) { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val peer = BusinessContractScenario(harness, second)
            val admin = biz.administrator()
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val principal = biz.human(admin)
            biz.applied(biz.membership(checkNotNull(scope.tenantId), principal), admin)
            val grant = biz.grant(principal, biz.ordinaryRole(admin), scope)
            val marker = if (announced) biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "announced"), admin) else null
            val verified = first.admittedScope(grant, marker?.receiptId)
            val before = biz.revision()

            for (denied in listOf(BusinessAssignmentScopeAdmission.Held, BusinessAssignmentScopeAdmission.Unknown)) {
                observer.admission = denied
                for (caller in listOf(biz, peer)) {
                    caller.refused(grant, ContractSender(admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
                    caller.revision() shouldBe before
                }
                first.repositories.grants.findAssignment(grant.assignmentId) shouldBe null
            }

            observer.admission = verified
            peer.applied(grant, admin)
            biz.revision() shouldBe before + 1
            biz.assignmentState(grant.assignmentId) shouldBe "ACTIVE"
        }
    }

    private fun BusinessContractReplica.admittedScope(
        grant: BusinessAdminCommand.GrantAssignment,
        boundaryReceiptId: UUID?,
    ): BusinessAssignmentScopeAdmission.Reconciled {
        val installation = checkNotNull(repositories.installation.findInstallation())
        return BusinessAssignmentScopeAdmission.Reconciled(
            BusinessAssignmentRecoveryScope(
                installation.installationId,
                grant.principalId,
                checkNotNull(grant.targetScope.tenantId),
                grant.validity,
            ),
            BusinessAssignmentRecoveryActivation(
                UUID.randomUUID(),
                UUID.randomUUID(),
                installation.restoreEpoch,
                boundaryReceiptId,
                1,
                UUID.randomUUID(),
                "verified-end",
            ),
            missingEndedAssignments = emptySet(),
        )
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a restored predecessor needs its exact close and the original writer outcome before regrant`(committed: Boolean) {
        WriteAdmissionContractHarness().use { writer ->
            val verifier = BusinessRestoreEvidence()
            val inputs = ContractBusinessRecovery(verifier, verifier, writer.businessWriter())
            harness.openReplica(restore = inputs).use { second ->
                val prepared = checkpointBeforeDecision(writer, committed, second)
                second.reconnectAfterRestore()
                harness.restore(prepared.checkpoint)
                harness.openReplica(restore = inputs).use { first ->
                    verifyRestoredDecision(prepared, writer, verifier, first, second, committed)
                }
            }
        }
    }

    private data class LostDecision(
        val admin: UUID,
        val old: ContractHolder,
        val replacement: BusinessAdminCommand.GrantAssignment,
        val checkpoint: String,
        val admission: WriteAdmissionOutcome.Admitted,
        val sibling: ContractHolder,
    ) {
        val decision: WriteAdmissionRecord get() = admission.record
    }

    private fun checkpointBeforeDecision(
        writer: WriteAdmissionContractHarness,
        committed: Boolean,
        warmPeer: BusinessContractReplica,
    ): LostDecision =
        harness.openReplica(restore = ContractBusinessRecovery(writer = writer.businessWriter(loseCommitAck = true))).use { first ->
            val biz = BusinessContractScenario(harness, first)
            val admin = biz.administrator()
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val old = biz.holder(admin, biz.client(admin), biz.ordinaryRole(admin), scope)
            warmPeer.runtime.grants
                .resolve(
                    BusinessGrantResolveRequest(old.id, old.clientId, BusinessContractScenario.AUDIENCE, old.assignmentId),
                ).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
            val sibling = biz.holder(admin, old.clientId, old.roleId, scope)
            val replacement = biz.grant(old.id, biz.ordinaryRole(admin), scope)
            val checkpoint = harness.checkpoint()
            val admitted = biz.admit(old).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            if (committed) {
                checkNotNull(first.originalWriter)
                    .executeBlocking(admitted) { conn, record ->
                        writer.applySettingsChange(conn, record, "before-restore", "true")
                    }.shouldBeInstanceOf<SettledWriteExecutionOutcome.OutcomeUnknown>()
                writer.readWriterReceipt(admitted.record.decisionId)?.first shouldBe "committed"
            } else {
                writer.readWriterReceipt(admitted.record.decisionId) shouldBe null
            }
            LostDecision(admin, old, replacement, checkpoint, admitted, sibling)
        }

    @Suppress("LongParameterList")
    private fun verifyRestoredDecision(
        prepared: LostDecision,
        writer: WriteAdmissionContractHarness,
        verifier: BusinessRestoreEvidence,
        first: BusinessContractReplica,
        second: BusinessContractReplica,
        committed: Boolean,
    ) {
        val biz = BusinessContractScenario(harness, first)
        val peer = BusinessContractScenario(harness, second)
        val (admin, old, replacement) = prepared
        val decision = prepared.decision
        val quarantine =
            BusinessAdminCommand.RestoreQuarantine(
                revokedAssignmentIds = setOf(old.assignmentId, prepared.sibling.assignmentId),
                reason = "restore",
            )
        val quarantined = biz.applied(quarantine, admin)
        biz.number("SELECT count(*) FROM business_auth.assignment_restore_observations") shouldBe 2L
        first.admissionStore.findAdmission(decision.decisionId) shouldBe null
        peer.refused(replacement, ContractSender(admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
        val installation = checkNotNull(second.repositories.installation.findInstallation())
        val activation =
            BusinessAssignmentRecoveryActivation(
                UUID.randomUUID(),
                UUID.randomUUID(),
                installation.restoreEpoch,
                quarantined.receiptId,
                1,
                UUID.randomUUID(),
                "checkpoint-through:${decision.decisionId}",
            )
        val predecessor = checkNotNull(second.repositories.grants.findAssignment(old.assignmentId)).restorePin()
        verifier.admission = BusinessAssignmentScopeAdmission.Held
        val revoke = BusinessAdminCommand.RevokeAssignment(old.assignmentId, old.scope, predecessor.sourceRevision, "close after restore")
        peer.refused(revoke, ContractSender(admin)) shouldBe ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
        verifier.stageIdentity(activation, predecessor)
        val request = ContractSender(admin, revision = peer.revision())
        val closed = peer.applied(revoke, request)
        biz.applied(revoke, request).receiptId shouldBe closed.receiptId
        biz.grantFence(old.assignmentId)?.second shouldBe true
        val close = second.closeEvidence(closed, predecessor, setOf(decision.originalDecisionPin()), emptySet())
        val fence = harness.digests.fenceKey(WriteFenceTargets.grant("business", old.assignmentId.toString()))
        val settlement = BusinessAssignmentSettlementEvidence(activation, predecessor, fence, close, emptyList(), close.transitionId)
        verifier.admission =
            BusinessAssignmentScopeAdmission.Reconciled(
                BusinessAssignmentRecoveryScope(installation.installationId, old.id, predecessor.tenantId, replacement.validity),
                activation,
                missingEndedAssignments = emptySet(),
            )
        verifier.history = verifier.history.copy(settlements = listOf(settlement))
        verifyRecoveredScopeWhilePending(peer, verifier, prepared, quarantined.receiptId, writer, second)
        val revision = biz.revision()
        if (!committed) cancelAndRefuseDelayedWriter(prepared, writer, second)
        supplyTerminalEvidence(second, decision, settlement, verifier, peer, prepared, revision)
        val sender = ContractSender(admin, revision = revision)
        val receipt = peer.applied(replacement, sender)
        biz.applied(replacement, sender).receiptId shouldBe receipt.receiptId
        biz.revision() shouldBe revision + 1
        biz.assignmentState(old.assignmentId) shouldBe "REVOKED"
        biz.assignmentState(replacement.assignmentId) shouldBe "ACTIVE"
        writer.countWriterTable("app_settings") shouldBe if (committed) 1L else 0L
        writer.countWriterTable("domain_audit") shouldBe if (committed) 1L else 0L
    }

    private fun verifyRecoveredScopeWhilePending(
        peer: BusinessContractScenario,
        verifier: BusinessRestoreEvidence,
        prepared: LostDecision,
        marker: UUID,
        writer: WriteAdmissionContractHarness,
        second: BusinessContractReplica,
    ) {
        val revision = peer.revision()
        val pending = ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
        peer.refused(prepared.replacement, ContractSender(prepared.admin)) shouldBe pending
        harness.openReplica(restore = ContractBusinessRecovery(verifier, verifier, writer.businessWriter())).use { restarted ->
            val restartedPeer = BusinessContractScenario(harness, restarted)
            restartedPeer.refused(prepared.replacement, ContractSender(prepared.admin)) shouldBe pending
            restartedPeer.revision() shouldBe revision
        }
        second.repositories.grants.findAssignment(prepared.replacement.assignmentId) shouldBe null
        val previous = verifier.admission
        val other = peer.human(prepared.admin)
        val scope = prepared.replacement.scope
        peer.applied(peer.membership(checkNotNull(scope.tenantId), other), prepared.admin)
        val grant = peer.grant(other, prepared.replacement.roleId, scope)
        try {
            verifier.admission = second.admittedScope(grant, marker)
            peer.applied(grant, prepared.admin)
        } finally {
            verifier.admission = previous
        }
        peer.assignmentState(grant.assignmentId) shouldBe "ACTIVE"
        peer.refused(prepared.replacement, ContractSender(prepared.admin)) shouldBe pending
    }

    private fun cancelAndRefuseDelayedWriter(
        prepared: LostDecision,
        writer: WriteAdmissionContractHarness,
        second: BusinessContractReplica,
    ) {
        val decision = prepared.decision
        writer.readWriterReceipt(decision.decisionId) shouldBe null
        val original = checkNotNull(second.originalWriter)
        original.settlement.settle(decision.decisionId, decision.commandDigest, decision.authority.datasourceId) shouldBe
            WriterSettlementOutcome.Cancelled
        second.selectedAssignments[decision.authority.operationId] = BusinessWriteAssignments(prepared.old.assignmentId, null)
        original
            .executeBlocking(prepared.admission) { _, _ ->
                error("A delayed writer reached the domain effect")
            }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
        writer.readWriterReceipt(decision.decisionId) shouldBe ("cancelled" to null)
    }

    @Suppress("LongParameterList")
    private fun supplyTerminalEvidence(
        second: BusinessContractReplica,
        decision: WriteAdmissionRecord,
        settlement: BusinessAssignmentSettlementEvidence,
        verifier: BusinessRestoreEvidence,
        peer: BusinessContractScenario,
        prepared: LostDecision,
        revision: Long,
    ) {
        val terminal = second.writerEvidence(decision)
        val proof = settlement.copy(currentClose = settlement.currentClose.copy(outcomes = setOf(terminal)))
        val close = proof.currentClose
        val mismatches =
            listOf(
                proof.copy(currentClose = close.copy(outcomes = setOf(terminal.copy(writerId = "different-writer")))),
                proof.copy(currentClose = close.copy(outcomes = setOf(terminal.copy(decisionId = UUID.randomUUID())))),
                proof.copy(currentClose = close.copy(advancedEpoch = close.advancedEpoch + 1)),
                proof.copy(currentClose = close.copy(row = close.row.copy(assignmentId = UUID.randomUUID()))),
                proof.copy(currentClose = close.copy(row = close.row.copy(tenantId = UUID.randomUUID()))),
                proof.copy(currentClose = close.copy(row = close.row.copy(grantRevision = close.row.grantRevision + 1))),
            )
        for (mismatch in mismatches) {
            verifier.history = verifier.history.copy(settlements = listOf(mismatch))
            peer.refused(prepared.replacement, ContractSender(prepared.admin)) shouldBe
                ContractRefusal(BusinessError.CONFLICT, "settlement_pending")
            peer.revision() shouldBe revision
        }
        verifier.history = verifier.history.copy(settlements = listOf(proof))
    }

    @Test
    fun `a quarantine after the V6 upgrade governs instead of an unordered legacy marker`() {
        RestoreMarkerUpgradeScenario(harness, database).postUpgradeMarkerGoverns()
    }

    @Test
    fun `a protective close stores only identifiers its evidence and the reconciled observation agree on`() {
        RecoveryProviderContractScenario(harness).continuationAgreesWithObservation()
    }

    @Test
    fun `a protective close without a scope observer stores the identifiers of its evidence`() {
        RecoveryProviderContractScenario(harness).continuationWithoutObserver()
    }

    @ParameterizedTest
    @EnumSource(ProviderFault::class, names = ["NONE", "OBSERVER_SUPERSEDED", "CLOSE_THROWS"], mode = EnumSource.Mode.EXCLUDE)
    fun `a recovery provider that fails refuses the command as pending and keeps its audit row`(fault: ProviderFault) {
        RecoveryProviderContractScenario(harness).failingProvider(fault)
    }

    @Test
    fun `an evidence provider that fails refuses even a grant without predecessors`() {
        RecoveryProviderContractScenario(harness).unneededEvidenceFails()
    }

    @Test
    fun `an observation that fails to close leaves the committed answer and the refusal audit alone`() {
        RecoveryProviderContractScenario(harness).failingCloseKeepsTheAnswer()
    }

    @Test
    fun `an exact replay of a human tenant grant refuses as pending during a recovery provider outage`() {
        RecoveryProviderContractScenario(harness).grantReplayRefusedDuringProviderOutage()
    }

    @Test
    fun `a failing human recovery provider is never called for and never refuses a service or missing principal grant`() {
        RecoveryProviderContractScenario(harness).serviceAndMissingPrincipalBypassHumanRecovery()
    }

    private fun BusinessContractScenario.sessionOf(
        admin: UUID,
        person: ContractHolder,
    ) = session(admin, person.clientId, person.id, person.assignmentId)

    private data class BeforeRestore(
        val admin: UUID,
        val revoked: ContractHolder,
        val unaffected: ContractHolder,
        val checkpoint: String,
    )

    /** Two people with access, a backup, and then the revocation that the backup does not contain. */
    private fun prepareAndRevoke(): BeforeRestore =
        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val admin = biz.administrator()
            val clientId = biz.client(admin)
            val roleId = biz.ordinaryRole(admin)
            val revoked = biz.holder(admin, clientId, roleId)
            val unaffected = biz.holder(admin, clientId, roleId)
            val checkpoint = harness.checkpoint()
            biz.applied(BusinessAdminCommand.RevokeAssignment(revoked.assignmentId, BusinessScope.BUSINESS, 2L, "left"), admin)
            biz.assignmentState(revoked.assignmentId) shouldBe "REVOKED"
            BeforeRestore(admin, revoked, unaffected, checkpoint)
        }
}
