package co.datapipelines.integration

import co.datapipelines.application.admission.AdmittedWriteResult
import co.datapipelines.application.admission.DomainWriteStep
import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteCloseOutcome
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** What happens around the one dispatch: retries, authority at the claim and at disclosure, and failures after the commit. */
internal class WriteRecoveryScenarios(
    contractHarness: WriteAdmissionContractHarness,
) {
    private val harness = contractHarness

    /** A retry that finds no receipt waits while the first attempt may run, and cancels once its fence is closed. */
    fun verifyRetryWaitsThenCancelsOnClose() {
        harness.withScenario {
            val command = command("retry-closed")
            val fresh = spring.store.admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val again = spring.store.admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            again.replayed.shouldBeTrue()
            again.record.decisionId shouldBe fresh.record.decisionId
            write(again) shouldBe SettledWriteExecutionOutcome.OutcomeUnknown(fresh.record.decisionId, "settlement_pending")
            assertNothingWritten(fresh)

            val session = harness.defaultFences().first { it.dimension == FenceDimension.SESSION }
            spring.store
                .close(UUID.randomUUID(), mapOf(harness.digests.fenceKey(session) to 1L))
                .shouldBeInstanceOf<WriteCloseOutcome.Closed>()
            assertRetryCancels(fresh, fresh.record.deadlineAt)
        }
    }

    /** The same, once the admission's own deadline has passed and no fence was closed. */
    fun verifyRetryCancelsPastDeadline() {
        harness.withScenario {
            val command = command("retry-expired").copy(deadline = Instant.now().plusMillis(1_500))
            val fresh = spring.store.admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val later = Instant.now().plusSeconds(20)
            retry(fresh, later) shouldBe SettledWriteExecutionOutcome.OutcomeUnknown(fresh.record.decisionId, "settlement_pending")
            while (Instant.now().isBefore(fresh.record.deadlineAt)) Thread.onSpinWait()
            assertRetryCancels(fresh, later)
        }
    }

    /** A terminal replay shows a caller without access nothing, and never reaches the writer. */
    fun verifyTerminalReplayChecksAccess() {
        harness.withScenario {
            val written = admit("replay-committed")
            write(written).shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
            val cancelled = admit("replay-cancelled")
            spring.store.recordTerminalOutcome(cancelled.record.decisionId, cancelled.record.commandDigest, settle(cancelled))

            harness.leaseCounter.set(0)
            retry(cancelled) shouldBe SettledWriteExecutionOutcome.Cancelled(cancelled.record.decisionId)
            harness.updateGrantState("grant-1", active = false)
            for (admitted in listOf(written, cancelled)) {
                retry(admitted).shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
            }
            harness.leaseCounter.get() shouldBe 0
            callbacks.get() shouldBe 1
        }
    }

    /** One call admits and writes; its duplicate discloses the same receipt; a closed fence runs nothing. */
    fun verifyAdmitAndExecute() {
        harness.withScenario {
            val command = command("admit-and-execute")
            val first = admitAndWrite(command).shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
            val second = admitAndWrite(command).shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
            second shouldBe first.copy(replayed = true)
            callbacks.get() shouldBe 1

            harness.updateGrantState("grant-1", active = false)
            writer
                .admitAndExecuteBlocking(command("admit-denied")) { _, _ -> error("must not run") }
                .shouldBeInstanceOf<AdmittedWriteResult.NotAdmitted>()
                .outcome
                .shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
        }
    }

    /** Access lost, or unverifiable, after the connection was verified and leased but before the claim. */
    fun verifyAuthorityAtDispatch() {
        val lost: List<Pair<() -> Unit, String>> =
            listOf(
                { harness.updateGrantState("grant-1", active = false) } to "application.not_allowed",
                { harness.updateGrantState("grant-1", contextRevision = 2L) } to "application.context_changed",
            )
        for ((change, code) in lost) {
            val barrier = SwitchableBarrier()
            harness.withScenario(barrier = barrier) {
                val admitted = admit("dispatch-lost")
                barrier.onClaim = change
                val denied = write(admitted).shouldBeInstanceOf<SettledWriteExecutionOutcome.Denied>()
                denied.code shouldBe code
                denied.lateCompletionRecorded shouldBe false
                callbacks.get() shouldBe 0
                assertNothingWritten(admitted)
            }
        }
        val barrier = SwitchableBarrier()
        val impaired = AtomicReference(false)
        harness.withScenario(barrier = barrier, authorityUnavailable = impaired) {
            val admitted = admit("dispatch-impaired")
            barrier.onClaim = { impaired.set(true) }
            write(admitted).shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
            callbacks.get() shouldBe 0
            assertNothingWritten(admitted)
        }
    }

    /** Metadata is locked when the confirmed commit is recorded; the caller is told unavailable and a retry finishes it. */
    fun verifyMetadataFailureAfterCommit() {
        harness.withScenario {
            val admitted = admit("post-commit-metadata")
            val holder = AtomicReference<Connection>()
            val outcome =
                write(admitted) {
                    val conn = harness.metadataAdminConnection().also(holder::set)
                    conn.autoCommit = false
                    conn.createStatement().use {
                        it.execute("SELECT 1 FROM write_admissions WHERE decision_id = '${admitted.record.decisionId}' FOR UPDATE")
                    }
                }
            outcome shouldBe SettledWriteExecutionOutcome.Unavailable(admitted.record.decisionId, reason = "post_commit_lock_timeout")
            val receipt = assertWrittenOnce(admitted)
            metadataState(admitted) shouldBe WriteAdmissionState.ADMITTED
            lateAudits shouldContainExactly listOf(admitted.record.decisionId)
            holder.get().use { it.rollback() }

            retry(admitted) shouldBe SettledWriteExecutionOutcome.Committed(admitted.record.decisionId, receipt, replayed = true)
            assertWrittenOnce(admitted) shouldBe receipt
            metadataState(admitted) shouldBe WriteAdmissionState.COMMITTED
            callbacks.get() shouldBe 1
        }
    }

    /** The authority read breaks after the confirmed commit: no rollback is claimed and no receipt is shown. */
    fun verifyDisclosureFailureAfterCommit() {
        harness.withScenario {
            val admitted = admit("post-commit-disclosure")
            val outcome =
                try {
                    write(admitted) { metadata("ALTER TABLE test_live_grants RENAME TO test_live_grants_broken") }
                } finally {
                    metadata("ALTER TABLE test_live_grants_broken RENAME TO test_live_grants")
                }
            outcome shouldBe
                SettledWriteExecutionOutcome.Unavailable(admitted.record.decisionId, reason = "post_commit_disclosure_failed")
            val receipt = assertWrittenOnce(admitted)
            metadataState(admitted) shouldBe WriteAdmissionState.COMMITTED
            retry(admitted) shouldBe SettledWriteExecutionOutcome.Committed(admitted.record.decisionId, receipt, replayed = true)
        }
    }

    /** Metadata already says cancelled when the commit is recorded: the two databases disagree, so nothing is disclosed. */
    fun verifyMetadataConflictAfterCommit() {
        harness.withScenario {
            val admitted = admit("post-commit-conflict")
            val id = admitted.record.decisionId
            val outcome =
                write(admitted) {
                    metadata("UPDATE write_admissions SET state = 'cancelled', settled_at = clock_timestamp() WHERE decision_id = '$id'")
                }
            outcome shouldBe SettledWriteExecutionOutcome.Quarantined(id, "terminal_outcome_conflict")
            assertWrittenOnce(admitted)
            metadataState(admitted) shouldBe WriteAdmissionState.CANCELLED
        }
    }

    private fun WriteAdmissionScenario.assertRetryCancels(
        fresh: WriteAdmissionOutcome.Admitted,
        deadline: Instant,
    ) {
        val id = fresh.record.decisionId
        retry(fresh, deadline) shouldBe SettledWriteExecutionOutcome.Cancelled(id)
        harness.readWriterReceipt(id) shouldBe ("cancelled" to null)
        metadataState(fresh) shouldBe WriteAdmissionState.CANCELLED
        callbacks.get() shouldBe 0
        harness.countMetadataTable("write_admissions") shouldBe 1L
        harness.countWriterTable("app_settings") shouldBe 0L
    }

    private fun WriteAdmissionScenario.admitAndWrite(
        command: co.datapipelines.authorization.WriteAdmissionCommand,
    ): SettledWriteExecutionOutcome {
        val result =
            writer.admitAndExecuteBlocking(command) { conn, record ->
                callbacks.incrementAndGet()
                val step: DomainWriteStep = harness.applySettingsChange(conn, record, "admit-and-execute", "once")
                step
            }
        return result.shouldBeInstanceOf<AdmittedWriteResult.Executed>().outcome
    }

    private fun metadata(sql: String) {
        harness.metadataAdminConnection().use { conn -> conn.createStatement().use { it.execute(sql) } }
    }
}
