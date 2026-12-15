package co.datapipelines.application.transition

import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** #1286 D1/D9: a restore hold is a row on the metadata primary, not a fact of one process. */
internal object RestoreHoldScenarios {
    private const val DS = TransitionFixture.DATASOURCE

    /** One process's writer registration: hold closures, read-only verifications, and post-release openings. */
    private class Registration : RestoreHoldListener {
        val closed = CopyOnWriteArrayList<String>()
        val released = CopyOnWriteArrayList<Pair<String, Long>>()
        var onVerify: () -> Boolean = { true }

        override fun onHold(datasourceId: String) {
            closed += datasourceId
        }

        override fun verifyWriter(datasourceId: String): Boolean = onVerify()

        override fun onReleased(
            datasourceId: String,
            holdEpoch: Long,
        ) {
            released += datasourceId to holdEpoch
        }
    }

    fun secondReplicaHonoursTheHold() {
        TransitionFixture.truncateAll()
        TransitionFixture(holdListener = Registration()).use {
            it.assembly.holds.hold(DS, "restore") shouldBe RestoreHoldOutcome.Drained(DS, 1L)
        }
        val registration = Registration()
        TransitionFixture(holdListener = registration).use { f ->
            val holds = f.assembly.holds
            holds.isHeld(DS) shouldBe true
            registration.closed.toList() shouldBe listOf(DS)
            val decision = f.admit("w-1").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            f.transitions.begin(f.sessionCommand(TransitionAction.LOGOUT, "logout-1"), f.browser())
            f.runtime.tick().cancelled shouldBe 0
            f.writer.settles.get() shouldBe 0

            // The caller claims nothing is outstanding; the primary knows better.
            val now = Instant.now()
            val blank = PairedCheckpointEvidence(now, now, emptySet(), emptySet(), f.runtimeFactory.keyPinHex())
            holds.reactivate(DS, blank, emptySet()) shouldBe ReactivationOutcome.Refused(WriteRestoreHolds.REASON_UNRECONCILED, 1)
            holds.isHeld(DS) shouldBe true
            registration.released.isEmpty() shouldBe true
            val known = setOf(decision.decisionId)
            holds.reactivate(DS, blank.copy(metadataDecisionIds = known, reconciledAbsent = known), emptySet()) shouldBe
                ReactivationOutcome.Reactivated
            registration.released.toList() shouldBe listOf(DS to 1L)
            holds.isHeld(DS) shouldBe false
            f.expediteAll()
            f.runtime.tick().cancelled shouldBe 1

            // A datasource may be held again after it was released, advancing hold_epoch to 2.
            holds.hold(DS, "second restore") shouldBe RestoreHoldOutcome.Drained(DS, 2L)
            f.count("write_restore_holds", "active AND hold_epoch = 2 AND reason = 'second restore' AND reactivated_at IS NULL") shouldBe 1
        }
    }

    /** A replica that owes this datasource nothing still closes its registration, so it cannot write to a held writer. */
    fun anIdleReplicaClosesItsRegistration() {
        TransitionFixture.truncateAll()
        TransitionFixture(holdListener = Registration()).use {
            it.assembly.holds.hold(DS, "restore") shouldBe RestoreHoldOutcome.Drained(DS, 1L)
        }
        val registration = Registration()
        TransitionFixture(holdListener = registration).use { f ->
            f.runtime.tick().claimed shouldBe 0
            registration.closed.toList() shouldBe listOf(DS)
        }
    }

    /** The writer is verified outside any transaction while remaining closed, so a hold that arrives meanwhile wins. */
    fun aHoldPlacedDuringVerificationWins() {
        TransitionFixture.truncateAll()
        val registration = Registration()
        TransitionFixture(holdListener = registration).use { f ->
            val holds = f.assembly.holds
            holds.hold(DS, "restore") shouldBe RestoreHoldOutcome.Drained(DS, 1L)
            registration.onVerify = {
                TransitionFixture().use { other ->
                    other.assembly.holds.hold(DS, "restored again") shouldBe RestoreHoldOutcome.Drained(DS, 2L)
                }
                true
            }
            val now = Instant.now()
            val evidence = PairedCheckpointEvidence(now, now, emptySet(), emptySet(), f.runtimeFactory.keyPinHex())
            holds.reactivate(DS, evidence, emptySet()) shouldBe ReactivationOutcome.Refused(WriteRestoreHolds.REASON_HOLD_CHANGED)
            // Writer registration stayed closed throughout: onReleased was never invoked.
            registration.released.isEmpty() shouldBe true
            registration.closed.size shouldBe 2
            f.count("write_restore_holds", "active AND hold_epoch = 2 AND reason = 'restored again'") shouldBe 1
        }
    }
}
