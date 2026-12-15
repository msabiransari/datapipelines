package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.WriterFixtureControls
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch

/** Real waits against real PostgreSQL locks and slow connections, each ended by the one remaining deadline. */
internal class WriterDeadlineScenarios(
    contractHarness: WriteAdmissionContractHarness,
) {
    private val harness = contractHarness

    /** A pool that does not hand out a connection in time; the late connection writes nothing. */
    fun verifyDelayedLease() {
        val controls = WriterFixtureControls()
        harness.withScenario(controls = controls) {
            val admitted = admit("deadline-lease")
            val release = CountDownLatch(1)
            controls.onLease = { conn -> conn.also { awaitIgnoringInterrupts(release) } }
            try {
                assertWriterCallsExpire(admitted)
            } finally {
                release.countDown()
                controls.onLease = { it }
            }
            assertNothingWritten(admitted)
            assertUsable("deadline-lease-after")
        }
    }

    /** Verification blocked on a catalog-locked contract table. */
    fun verifyDelayedVerification() {
        harness.withScenario {
            val admitted = admit("deadline-verification")
            holding(harness.writerAdminConnection(), "LOCK TABLE dp_settlement.contract IN ACCESS EXCLUSIVE MODE") {
                assertWriterCallsExpire(admitted)
            }
            assertNothingWritten(admitted)
            assertUsable("deadline-verification-after")
        }
    }

    /** Admission and closure waiting on a fence another transaction holds. */
    fun verifyFenceContention() {
        harness.withScenario {
            val session = harness.defaultFences().first { it.dimension == FenceDimension.SESSION }
            val fenceKey = harness.digests.fenceKey(session)
            holding(harness.metadataAdminConnection(), "SELECT 1 FROM write_fences FOR UPDATE") {
                returnsWithin(2_000) {
                    val command = command("deadline-fence").copy(deadline = Instant.now().plusMillis(700))
                    spring.store.admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Unavailable>()
                }.reason shouldBeIn WAIT_REASONS
                returnsWithin(2_000) {
                    spring.store
                        .close(UUID.randomUUID(), mapOf(fenceKey to 1L), Duration.ofMillis(700))
                        .shouldBeInstanceOf<WriteCloseOutcome.Unavailable>()
                }.reason shouldBeIn WAIT_REASONS
            }
            harness.countMetadataTable("write_admissions") shouldBe 0L
            harness.countMetadataTable("write_fences", "closed OR epoch <> 1") shouldBe 0L
            assertUsable("deadline-fence-after")
        }
    }

    /** A retry whose metadata read is blocked learns only that the outcome is unknown, in time. */
    fun verifyBlockedRetryRead() {
        harness.withScenario {
            val admitted = admit("deadline-retry")
            val retried = harness.retryOf(spring, admitted)
            harness.leaseCounter.set(0)
            holding(harness.metadataAdminConnection(), "LOCK TABLE write_admissions IN ACCESS EXCLUSIVE MODE") {
                returnsWithin(2_000) { write(retried, soon(700)) } shouldBe
                    SettledWriteExecutionOutcome.OutcomeUnknown(admitted.record.decisionId, "metadata_unavailable")
            }
            harness.leaseCounter.get() shouldBe 0
            callbacks.get() shouldBe 0
            assertNothingWritten(admitted)
        }
    }

    /** Claim and cancellation waiting on the receipt row of a transaction that is still open. */
    fun verifyReceiptContention() {
        harness.withScenario {
            val admitted = admit("deadline-receipt")
            val digest = admitted.record.commandDigest.hex()
            val claim = "SELECT * FROM dp_settlement.claim('${admitted.record.decisionId}', decode('$digest', 'hex'))"
            holding(harness.writerRuntimeConnection(), claim) {
                returnsWithin(2_000) { settle(admitted, soon(700)) }
                    .shouldBeInstanceOf<WriterSettlementOutcome.WriterUnavailable>()
                returnsWithin(2_000) { write(admitted, soon(700)) }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
                    .reason shouldBeIn WAIT_REASONS
                callbacks.get() shouldBe 0
            }
            assertNothingWritten(admitted)
            settle(admitted) shouldBe WriterSettlementOutcome.Cancelled
        }
    }

    /** The writer commits but its acknowledgement arrives after the deadline: unknown now, reconciled by a retry. */
    fun verifyDelayedCommitAcknowledgement() {
        val controls = WriterFixtureControls()
        harness.withScenario(controls = controls) {
            val written = admit("deadline-commit-write")
            val cancelled = admit("deadline-commit-cancel")
            val release = CountDownLatch(1)
            controls.onLease = { SlowCommitConnection(it, release) }
            try {
                returnsWithin(3_000) { write(written, soon(1_500)) }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.OutcomeUnknown>()
                returnsWithin(3_000) { settle(cancelled, soon(1_500)) } shouldBe
                    WriterSettlementOutcome.WriterUnavailable("commit_timeout_outcome_unknown")
                for (admitted in listOf(written, cancelled)) {
                    harness.countMetadataTable(
                        "write_admissions",
                        "decision_id = '${admitted.record.decisionId}' AND state = 'admitted'",
                    ) shouldBe 1L
                }
            } finally {
                release.countDown()
                controls.onLease = { it }
            }
            val receipt = assertWrittenOnce(written)
            retry(written) shouldBe SettledWriteExecutionOutcome.Committed(written.record.decisionId, receipt, replayed = true)
            retry(cancelled) shouldBe SettledWriteExecutionOutcome.Cancelled(cancelled.record.decisionId)
            callbacks.get() shouldBe 1
            metadataState(written) shouldBe WriteAdmissionState.COMMITTED
            metadataState(cancelled) shouldBe WriteAdmissionState.CANCELLED
        }
    }

    private fun WriteAdmissionScenario.assertWriterCallsExpire(admitted: WriteAdmissionOutcome.Admitted) {
        val settled = returnsWithin(2_000) { settle(admitted, soon(350)) }
        settled.shouldBeInstanceOf<WriterSettlementOutcome.WriterUnavailable>().reason shouldBeIn EXPIRY_REASONS
        val found = returnsWithin(2_000) { lookup(admitted, soon(350)) }
        found.shouldBeInstanceOf<WriterLookupOutcome.WriterUnavailable>().reason shouldBeIn EXPIRY_REASONS
        val written = returnsWithin(2_000) { write(admitted, soon(350)) }
        written.shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>().reason shouldBeIn EXPIRY_REASONS
        callbacks.get() shouldBe 0
    }

    /** Runs [block] while [sql]'s locks are held by an open transaction on its own connection, then rolls it back. */
    private fun holding(
        holder: Connection,
        sql: String,
        block: () -> Unit,
    ) {
        holder.use { conn ->
            conn.autoCommit = false
            conn.createStatement().use { it.execute(sql) }
            try {
                block()
            } finally {
                conn.rollback()
            }
        }
    }

    private fun soon(millis: Long): Instant = Instant.now().plusMillis(millis)

    private class SlowCommitConnection(
        private val delegate: Connection,
        private val release: CountDownLatch,
    ) : Connection by delegate {
        override fun commit() {
            delegate.commit()
            awaitIgnoringInterrupts(release)
        }
    }

    private companion object {
        val WAIT_REASONS = setOf("lock_timeout", "deadline_exceeded")

        // The server's own lock timeout and this process's deadline fall within a millisecond of each other.
        val EXPIRY_REASONS = setOf("deadline_exceeded", "writer_unavailable", "writer_query_unavailable")
    }
}
