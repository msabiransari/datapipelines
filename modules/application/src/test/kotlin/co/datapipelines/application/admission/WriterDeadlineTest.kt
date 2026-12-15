package co.datapipelines.application.admission

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One deadline covers the pool wait, verification, statements and commit; nothing dirty returns to the pool. */
class WriterDeadlineTest {
    private val digest = Digest32.of(ByteArray(32) { 2 })

    @Test
    fun `the budget shrinks with elapsed time even when the wall clock stands still`() {
        val frozen = Clock.fixed(Instant.now(), ZoneOffset.UTC)
        val budget = OperationBudget.ofDuration(frozen, Duration.ofMillis(40))
        budget.expired shouldBe false
        awaitTrue { budget.expired }
        OperationBudget.ofDuration(frozen, Duration.ZERO).expired shouldBe true
        OperationBudget.lockTimeoutMs(60_000) shouldBe 2_000L
        OperationBudget.statementTimeoutMs(60_000) shouldBe 5_000L
        OperationBudget.queryTimeoutSeconds(1) shouldBe 1
        OperationBudget.queryTimeoutSeconds(1_001) shouldBe 2
    }

    @Test
    fun `a lease that arrives after the deadline is discarded, not used`() {
        ScriptedWriter().activated().use { writer ->
            val release = CountDownLatch(1)
            val late = writer.connection
            every { writer.pool.leaseConnection() } answers {
                awaitIgnoringInterrupts(release)
                late
            }
            bounded { writer.settle(Duration.ofMillis(200)) } shouldBe WriterSettlementOutcome.WriterUnavailable("deadline_exceeded")
            verify(exactly = 0) { writer.pool.discard(any()) }
            release.countDown()
            verify(timeout = 5_000) { writer.pool.discard(late) }
            verify(exactly = 0) { late.commit() }
        }
    }

    @Test
    fun `a verification that outlives the deadline is cut, and its connection aborted and discarded`() {
        ScriptedWriter().activated().use { writer ->
            val release = CountDownLatch(1)
            every { writer.verifier.verifyReadOnly(any(), any(), any()) } answers {
                awaitIgnoringInterrupts(release)
                ScriptedWriter.report(WriterCompatibilityStatus.OK, identity = writer.identity)
            }
            every { writer.verifier.verifyInTransaction(any(), any(), any()) } answers {
                awaitIgnoringInterrupts(release)
                ScriptedWriter.report(WriterCompatibilityStatus.OK, identity = writer.identity)
            }
            bounded { writer.settle(Duration.ofMillis(200)) } shouldBe WriterSettlementOutcome.WriterUnavailable("deadline_exceeded")
            bounded { writer.lookup(Duration.ofMillis(200)) } shouldBe WriterLookupOutcome.WriterUnavailable("deadline_exceeded")
            bounded { writer.execute(AdmissionSamples.admitted(deadlineAt = Instant.now().plusMillis(200))) }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
                .reason shouldBe "deadline_exceeded"
            verify(timeout = 5_000, exactly = 3) { writer.pool.discard(writer.connection) }
            verify(timeout = 5_000, exactly = 3) { writer.connection.abort(any()) }
            release.countDown()
        }
    }

    @Test
    fun `a commit the driver does not answer in time is reported unknown and never rolled back`() {
        ScriptedWriter().activated().use { writer ->
            val release = CountDownLatch(1)
            writer.answers("cancelled", "cancelled")
            every { writer.connection.commit() } answers { awaitIgnoringInterrupts(release) }
            bounded { writer.settle(Duration.ofMillis(300)) } shouldBe
                WriterSettlementOutcome.WriterUnavailable("commit_timeout_outcome_unknown")
            verify(exactly = 0) { writer.connection.rollback() }
            release.countDown()

            writer.answers("cancelled", "cancelled")
            every { writer.connection.commit() } throws java.sql.SQLException("lost", "08006")
            writer.settle(Duration.ofSeconds(10)) shouldBe WriterSettlementOutcome.WriterUnavailable("commit_outcome_unknown")
        }
    }

    @Test
    fun `a domain operation that outlives the deadline loses its connection and commits nothing`() {
        ScriptedWriter().activated().use { writer ->
            writer.answers("claimed")
            val aborted = CountDownLatch(1)
            val conn: Connection = writer.connection
            every { conn.abort(any()) } answers { aborted.countDown() }
            val outcome =
                bounded {
                    writer.execute(AdmissionSamples.admitted(deadlineAt = Instant.now().plusMillis(400))) { _, _ ->
                        check(aborted.await(5, TimeUnit.SECONDS))
                        throw java.sql.SQLException("connection aborted", "08006")
                    }
                }
            outcome shouldBe SettledWriteExecutionOutcome.Unavailable(writer.current.decisionId, reason = "deadline_exceeded")
            verify(exactly = 0) { conn.commit() }
        }
    }

    @Test
    fun `an authority that does not answer by the deadline stops the write before its claim`() {
        ScriptedWriter().activated().use { writer ->
            val release = CountDownLatch(1)
            every { writer.authority.requireDisclosureAllowed(any(), any()) } answers {
                awaitIgnoringInterrupts(release)
                LiveAuthorityVerdict.Denied("late")
            }
            val deadline = Instant.now().plusMillis(300)
            val fresh = bounded { writer.execute(AdmissionSamples.admitted(deadlineAt = deadline)) }
            fresh shouldBe SettledWriteExecutionOutcome.Unavailable(writer.current.decisionId, reason = "deadline_exceeded")
            verify(exactly = 0) { writer.connection.prepareStatement(match { "dp_settlement.claim" in it }) }
            verify(exactly = 0) { writer.connection.commit() }

            val retried = AdmissionSamples.admitted(replayed = true, deadlineAt = Instant.now().plusMillis(300))
            bounded { writer.execute(retried) } shouldBe
                SettledWriteExecutionOutcome.Unavailable(retried.record.decisionId, reason = "deadline_exceeded")
            release.countDown()
        }
    }

    @Test
    fun `a healthy connection returns with the network timeout its pool gave it`() {
        ScriptedWriter().activated().use { writer ->
            writer.answers("not_found")
            every { writer.connection.networkTimeout } returns 7_000
            writer.lookup(Duration.ofSeconds(10)) shouldBe WriterLookupOutcome.NotFound
            verify(exactly = 1) { writer.connection.setNetworkTimeout(any(), 7_000) }
            verify(exactly = 1) { writer.connection.close() }
            verify(exactly = 0) { writer.pool.discard(any()) }
        }
    }

    private fun ScriptedWriter.settle(budget: Duration): WriterSettlementOutcome =
        settlement.settle(UUID.randomUUID(), digest, AdmissionSamples.DATASOURCE_ID, Instant.now().plus(budget))

    private fun ScriptedWriter.lookup(budget: Duration): WriterLookupOutcome =
        settlement.lookup(UUID.randomUUID(), digest, AdmissionSamples.DATASOURCE_ID, Instant.now().plus(budget))

    private fun <T> bounded(block: () -> T): T {
        val started = System.nanoTime()
        return block().also { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 2_000L }
    }

    /** Models a driver call: an interrupt does not end it. */
    private fun awaitIgnoringInterrupts(latch: CountDownLatch) {
        while (latch.count > 0) {
            try {
                latch.await()
            } catch (_: InterruptedException) {
                continue
            }
        }
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < limit) { "condition not reached" }
            Thread.onSpinWait()
        }
    }
}
