package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.SettledWriteTestFixture
import co.datapipelines.application.transition.PairedCheckpointEvidence
import co.datapipelines.application.transition.ReactivationOutcome
import co.datapipelines.application.transition.RestoreHoldListener
import co.datapipelines.application.transition.WriteRestoreHolds
import co.datapipelines.authorization.ReductionBinding
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/** Round-2 scenarios of [WriteRecoveryContractTest] (#1286 D5 and D9), on the same two live databases. */
internal object WriteRecoveryLiveScenarios {
    private const val DS = WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID

    /** #1285's hand-written admission fences and the production definition are one set. */
    fun admissionFencesComeFromTheProductionDefinition(harness: TransitionRecoveryHarness) {
        val authority = harness.base.buildCommand(retryKey = "x").authority
        WriteFenceTargets.forAdmission(TransitionRecoveryHarness.NAMESPACE, authority) shouldBe harness.base.defaultFences()
    }

    fun reductionMeetsTheAdmittedWrite(harness: TransitionRecoveryHarness) {
        harness.seedDefaultGrant()
        val unrelated = harness.base.defaultFences(grantId = "grant-2")
        harness.base.seedLiveGrant(
            grantId = "grant-2",
            subjectId = "user-1",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = unrelated,
        )
        harness.instance().use { instance ->
            val store = instance.spring.store
            store.provisionFences((harness.base.defaultFences() + unrelated).map(harness.base.digests::fenceKey))
            val admitted =
                store.admit(harness.base.buildCommand(retryKey = "before")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val decision = admitted.record.decisionId

            val pending =
                instance.transitions
                    .begin(
                        harness.reduction("reduce-1", ReductionBinding("grant-1", "settings.update", "settings:general", 1)),
                        harness.admin(),
                    ).shouldBeInstanceOf<TransitionOutcome.Pending>()
            harness.metadataCount("write_transition_decisions", "transition_id = '${pending.transitionId}'") shouldBe 1L
            harness.metadataCount("write_transition_decisions", "decision_id = '$decision'") shouldBe 1L

            store
                .admit(harness.base.buildCommand(retryKey = "after"))
                .shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
                .reason shouldBe "fence_closed"
            store
                .admit(harness.base.buildCommand(retryKey = "elsewhere", grantId = "grant-2"))
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

            instance.writer
                .executeBlocking(admitted) { conn, rec -> harness.base.applySettingsChange(conn, rec, "theme", "dark") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
            harness.expediteAll()
            instance.runtime.tick().transitionsCompleted shouldBe 1
            instance.record(decision)?.state shouldBe WriteAdmissionState.COMMITTED
            harness.metadataCount("write_transitions", "transition_id = '${pending.transitionId}' AND state = 'completed'") shouldBe 1L
        }
    }

    /** Both stores drop every connection between the replicas: only the row on the primary can carry the hold over. */
    fun restoreHoldSurvivesARestart(harness: TransitionRecoveryHarness) {
        harness.seedDefaultGrant()
        harness.instance(holdListener = ::registrationOf).use { it.assembly.holds.hold(DS, "restore") }
        harness.dropAllConnections()

        harness.instance(holdListener = ::registrationOf).use { second ->
            second.assembly.holds.isHeld(DS) shouldBe true
            second.spring.store.provisionFences(harness.base.defaultFences().map(harness.base.digests::fenceKey))
            val admitted =
                second.spring.store
                    .admit(harness.base.buildCommand(retryKey = "held"))
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val decision = admitted.record.decisionId
            second.transitions.begin(harness.logout("logout-held"), harness.browser()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            second.runtime.tick().let {
                it.cancelled shouldBe 0
                it.deferred shouldBe 1
            }
            harness.base.readWriterReceipt(decision) shouldBe null
            // The second replica never placed the hold, and its own writer registration is closed all the same.
            second.writer
                .executeBlocking(admitted) { conn, rec -> harness.base.applySettingsChange(conn, rec, "theme", "held") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()

            reactivateOnlyWithPairedEvidence(second, decision)
            harness.metadataCount("write_restore_holds", "NOT active AND reactivated_at >= held_at") shouldBe 1L
            harness.expediteAll()
            second.runtime.tick().cancelled shouldBe 1
            harness.base.readWriterReceipt(decision) shouldBe ("cancelled" to null)
        }
    }

    private fun reactivateOnlyWithPairedEvidence(
        instance: TransitionInstance,
        decision: UUID,
    ) {
        val holds = instance.assembly.holds
        val now = java.time.Instant.now()
        val known = setOf(decision)
        val valid =
            PairedCheckpointEvidence(now, now, known, emptySet(), instance.spring.runtimeFactory.keyPinHex(), reconciledAbsent = known)
        mapOf(
            valid.copy(keyPinHex = "0".repeat(64)) to WriteRestoreHolds.REASON_KEY_DISCONTINUITY,
            valid.copy(writerCheckpointAt = now.minusSeconds(5)) to WriteRestoreHolds.REASON_WRITER_EARLIER,
            valid.copy(metadataDecisionIds = emptySet()) to WriteRestoreHolds.REASON_UNRECONCILED,
        ).forEach { (evidence, reason) ->
            // The caller reports nothing outstanding: the primary's own list is what refuses the last case.
            holds.reactivate(DS, evidence, emptySet()).shouldBeInstanceOf<ReactivationOutcome.Refused>().reason shouldBe reason
            holds.isHeld(DS) shouldBe true
        }
        holds.reactivate(DS, valid, known) shouldBe ReactivationOutcome.Reactivated
        holds.isHeld(DS) shouldBe false
    }

    /** A real writer registration: closed on hold, verified read-only while closed, and opened only after primary release. */
    fun registrationOf(writer: SettledWriteTestFixture): RestoreHoldListener =
        object : RestoreHoldListener {
            override fun onHold(datasourceId: String) = writer.settlement.markRestoreHeld(datasourceId)

            override fun verifyWriter(datasourceId: String): Boolean = writer.settlement.verifyForHoldRelease(datasourceId).isCompatible

            override fun onReleased(
                datasourceId: String,
                holdEpoch: Long,
            ) = writer.settlement.releaseRestoreHold(datasourceId, holdEpoch)
        }
}
