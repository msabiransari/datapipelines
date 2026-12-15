package co.datapipelines.application.admission

import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.executor.CommitLedger
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Retry, dispatch-time authority and post-commit paths of [SettledLocalWriteExecutor] (#1285 §A.3). */
class SettledWriteRecoveryTest {
    private val receipt = UUID.randomUUID()
    private val current = LiveAuthorityVerdict.Current(setOf(AdmissionSamples.fence))

    @Test
    fun `a terminal replay of any state is refused to a caller whose access is gone, without a lease`() {
        ScriptedWriter().activated().use { writer ->
            val states =
                listOf(
                    AdmissionSamples.admitted(WriteAdmissionState.COMMITTED, receipt),
                    AdmissionSamples.admitted(WriteAdmissionState.REFUSED, receipt),
                    AdmissionSamples.admitted(WriteAdmissionState.CANCELLED),
                )
            for (admitted in states) {
                writer.allows(LiveAuthorityVerdict.Denied("revoked"))
                writer.execute(admitted).shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
                every { writer.authority.requireDisclosureAllowed(any(), any()) } throws IllegalStateException("outage")
                writer.execute(admitted) shouldBe
                    SettledWriteExecutionOutcome.Unavailable(admitted.record.decisionId, reason = "live_authority_failed")
            }
            writer.leases.get() shouldBe 0
        }
    }

    @Test
    fun `an uncertain retry discloses the receipt the writer already holds`() {
        ScriptedWriter().activated().use { writer ->
            writer.answers("found", "committed", receipt)
            val admitted = AdmissionSamples.admitted(replayed = true)
            writer.execute(admitted) shouldBe
                SettledWriteExecutionOutcome.Committed(admitted.record.decisionId, receipt, replayed = true)
        }
    }

    @Test
    fun `an uncertain retry without a receipt waits while the first attempt may run, then settles`() {
        ScriptedWriter().activated().use { writer ->
            writer.answers("not_found")
            val open = AdmissionSamples.admitted(replayed = true)
            writer.execute(open) shouldBe SettledWriteExecutionOutcome.OutcomeUnknown(open.record.decisionId, "settlement_pending")
            verify(exactly = 0) { writer.store.recordTerminalOutcome(any(), any(), any()) }

            every { writer.store.readProgress(any(), any()) } returns AdmissionProgress(open.record, anyFenceClosed = true)
            writer.execute(open).shouldBeInstanceOf<SettledWriteExecutionOutcome.Quarantined>() // the scripted row is no cancel answer
            every { writer.store.readProgress(any(), any()) } throws DataAccessResourceFailureException("down")
            writer.execute(open) shouldBe SettledWriteExecutionOutcome.OutcomeUnknown(open.record.decisionId, "metadata_unavailable")
        }
    }

    @Test
    fun `an uncertain retry reports an unreadable, changed or unreachable state without claiming an outcome`() {
        ScriptedWriter().activated().use { writer ->
            val admitted = AdmissionSamples.admitted(replayed = true)
            val id = admitted.record.decisionId

            fun holds(record: WriteAdmissionRecord) {
                every { writer.store.readProgress(any(), any()) } returns AdmissionProgress(record, anyFenceClosed = false)
            }
            every { writer.store.readProgress(any(), any()) } throws DataAccessResourceFailureException("down")
            writer.execute(admitted) shouldBe SettledWriteExecutionOutcome.OutcomeUnknown(id, "metadata_unavailable")
            every { writer.store.readProgress(any(), any()) } returns null
            writer.execute(admitted) shouldBe SettledWriteExecutionOutcome.Quarantined(id, "admission_mismatch")
            holds(admitted.record.copy(commandDigest = Digest32.of(ByteArray(32) { 9 })))
            writer.execute(admitted) shouldBe SettledWriteExecutionOutcome.Quarantined(id, "admission_mismatch")
            holds(admitted.record.copy(state = WriteAdmissionState.COMMITTED, receiptRef = receipt, settledAt = Instant.now()))
            writer.execute(admitted) shouldBe SettledWriteExecutionOutcome.Committed(id, receipt, replayed = true)
            writer.allows(LiveAuthorityVerdict.Stale("moved"))
            writer.execute(admitted).shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
            writer.leases.get() shouldBe 0

            writer.allows()
            holds(admitted.record)
            writer.answers("digest_mismatch")
            writer.execute(admitted) shouldBe SettledWriteExecutionOutcome.Quarantined(id, "command_digest_mismatch")
            writer.settlement.clearVerifiedCache(AdmissionSamples.DATASOURCE_ID)
            writer.execute(admitted) shouldBe SettledWriteExecutionOutcome.OutcomeUnknown(id, "writer_pin_missing")
        }
    }

    @Test
    fun `authority is read after the writer is verified and before the claim`() {
        ScriptedWriter().activated().use { writer ->
            writer.answers("claimed")
            val verdicts =
                mapOf(
                    LiveAuthorityVerdict.Denied("revoked") to "application.not_allowed",
                    LiveAuthorityVerdict.Stale("moved") to "application.context_changed",
                )
            for ((verdict, code) in verdicts) {
                writer.allows(verdict)
                val denied = writer.execute(AdmissionSamples.admitted()).shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
                denied.code shouldBe code
                denied.lateCompletionRecorded shouldBe false
            }
            every { writer.authority.requireDisclosureAllowed(any(), any()) } throws IllegalStateException("outage")
            writer.execute(AdmissionSamples.admitted()).shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
            verify(exactly = 0) { writer.connection.prepareStatement(match { "dp_settlement.claim" in it }) }
            writer.lateAudits.size shouldBe 0
        }
    }

    @Test
    fun `a confirmed commit whose metadata cannot be recorded is unavailable, never rolled back or disclosed`() {
        val ledger = RecordingLedger()
        ScriptedWriter(commitLedger = ledger).activated().use { writer ->
            writer.answers("claimed")
            val failures: List<Pair<() -> TerminalRecordOutcome, String>> =
                listOf(
                    { TerminalRecordOutcome.StillPending("lock_timeout") } to "post_commit_lock_timeout",
                    { throw IllegalStateException("proxy failure") } to "post_commit_metadata_failed",
                )
            for ((answer, reason) in failures) {
                every { writer.store.recordTerminalOutcome(any(), any(), any()) } answers { answer() }
                val admitted = AdmissionSamples.admitted()
                writer.execute(admitted) { _, _ -> DomainWriteStep.Applied(receipt) } shouldBe
                    SettledWriteExecutionOutcome.Unavailable(admitted.record.decisionId, reason = reason)
                ledger.resultUnavailable.last() shouldBe admitted.record.decisionId
                writer.lateAudits.last() shouldBe admitted.record.decisionId
            }
            verify(exactly = 2) { writer.connection.commit() }
        }
    }

    @Test
    fun `a metadata conflict after a confirmed commit withholds the receipt`() {
        ScriptedWriter().activated().use { writer ->
            writer.answers("claimed")
            val conflicts: List<(WriteAdmissionOutcome.Admitted) -> TerminalRecordOutcome> =
                listOf(
                    { TerminalRecordOutcome.Quarantined("terminal_outcome_conflict") },
                    { TerminalRecordOutcome.AlreadySettled(it.record.settledAs(WriteAdmissionState.COMMITTED, UUID.randomUUID())) },
                    { TerminalRecordOutcome.Settled(it.record.settledAs(WriteAdmissionState.CANCELLED, null)) },
                )
            for (conflict in conflicts) {
                val admitted = AdmissionSamples.admitted()
                every { writer.store.recordTerminalOutcome(any(), any(), any()) } returns conflict(admitted)
                writer.execute(admitted) { _, _ -> DomainWriteStep.Applied(receipt) } shouldBe
                    SettledWriteExecutionOutcome.Quarantined(admitted.record.decisionId, "terminal_outcome_conflict")
            }
        }
    }

    @Test
    fun `a disclosure failure after a confirmed commit is unavailable, whatever the auditor does`() {
        ScriptedWriter().activated().use { writer ->
            writer.answers("claimed")
            every { writer.authority.requireDisclosureAllowed(any(), any()) } returns current andThenThrows IllegalStateException("outage")
            val admitted = AdmissionSamples.admitted()
            writer.execute(admitted) { _, _ -> DomainWriteStep.Refused(receipt) } shouldBe
                SettledWriteExecutionOutcome.Unavailable(admitted.record.decisionId, reason = "post_commit_disclosure_failed")
            writer.lateAudits shouldContainExactly listOf(admitted.record.decisionId)
        }
    }

    @Test
    fun `a commit that was never attempted rolls back, and one the driver refused is unknown`() {
        val ledger = RecordingLedger(attemptDurable = false)
        ScriptedWriter(commitLedger = ledger).activated().use { writer ->
            writer.answers("claimed")
            writer.execute(AdmissionSamples.admitted()) { _, _ -> DomainWriteStep.Applied(receipt) } shouldBe
                SettledWriteExecutionOutcome.Unavailable(writer.current.decisionId, reason = "commit_evidence_unavailable")
            verify(exactly = 0) { writer.connection.commit() }
            verify(atLeast = 1) { writer.connection.rollback() }

            ledger.attemptDurable = true
            every { writer.connection.commit() } throws java.sql.SQLException("refused", "08006")
            writer.execute(AdmissionSamples.admitted()) { _, _ -> DomainWriteStep.Applied(receipt) } shouldBe
                SettledWriteExecutionOutcome.OutcomeUnknown(writer.current.decisionId, "commit_refused")
        }
    }

    @Test
    fun `a cancelled caller rolls the write back and sees the cancellation`() {
        ScriptedWriter().activated().use { writer ->
            writer.answers("claimed")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val admitted = AdmissionSamples.admitted()
            writer.current = admitted.record
            runBlocking {
                val running =
                    async(Dispatchers.IO + SupervisorJob()) {
                        writer.executor.dispatch(admitted) { _, _ ->
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            DomainWriteStep.Applied(receipt)
                        }
                    }
                check(entered.await(5, TimeUnit.SECONDS))
                running.cancel()
                release.countDown()
                running.join()
                running.isCancelled shouldBe true
            }
            verify(atLeast = 1) { writer.connection.rollback() }
            verify(exactly = 0) { writer.connection.commit() }
            verify(exactly = 0) { writer.store.recordTerminalOutcome(any(), any(), any()) }
        }
    }

    @Test
    fun `admitAndExecute runs the operation only for an admitted command`() {
        ScriptedWriter().activated().use { writer ->
            val command =
                WriteAdmissionCommand(
                    authority = AdmissionSamples.authority(),
                    retryKey = "k",
                    method = "PUT",
                    concreteTarget = "/settings",
                    payload = CanonicalValue.Null,
                    deadline = Instant.now().plusSeconds(30),
                    fenceTargets = setOf(AdmissionSamples.fence),
                )
            val denied = WriteAdmissionOutcome.Denied(reason = "fence_closed")
            every { writer.store.admit(command) } returns denied
            runBlocking { writer.executor.admitAndExecute(command) { _, _ -> error("must not run") } } shouldBe
                AdmittedWriteResult.NotAdmitted(denied)

            val admitted = AdmissionSamples.admitted()
            writer.current = admitted.record
            writer.answers("claimed")
            every { writer.store.admit(command) } returns admitted
            runBlocking { writer.executor.admitAndExecute(command) { _, _ -> DomainWriteStep.Applied(receipt) } } shouldBe
                AdmittedWriteResult.Executed(
                    SettledWriteExecutionOutcome.Committed(admitted.record.decisionId, receipt, replayed = false),
                )
        }
    }

    private fun WriteAdmissionRecord.settledAs(
        state: WriteAdmissionState,
        receiptRef: UUID?,
    ) = copy(state = state, receiptRef = receiptRef, settledAt = Instant.now())

    private class RecordingLedger(
        var attemptDurable: Boolean = true,
    ) : CommitLedger {
        val resultUnavailable = mutableListOf<UUID>()

        override fun recordAttempt(executionId: UUID): Boolean = attemptDurable

        override fun recordConfirmed(executionId: UUID): Boolean = true

        override fun recordResultUnavailable(executionId: UUID): Boolean = resultUnavailable.add(executionId)
    }
}
