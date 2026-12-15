package co.datapipelines.application.transition

import co.datapipelines.application.admission.AdmissionSamples
import co.datapipelines.application.admission.DomainWriteStep
import co.datapipelines.application.admission.ScriptedWriter
import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.WriteCommitPermit
import co.datapipelines.application.admission.WriterHandoffBarrier
import co.datapipelines.application.admission.WriterHoldGate
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The restore-hold writer boundary without a metadata database (#1286 D1, round 6): the in-memory hold store, the
 * drain budget and its probes, and the Stage-1 / Stage-2 hold, drift and commit-barrier branches of
 * [co.datapipelines.application.admission.PostgresWriterSettlement] and
 * [co.datapipelines.application.admission.SettledLocalWriteExecutor] over a scripted writer.
 */
class RestoreHoldWriterBoundaryTest {
    private val receipt = UUID.randomUUID()

    @Test
    fun `the no-op gate and the no-registration holds answer as a process with nothing to hold`() {
        val none = WriterHoldGate.NONE
        none.currentEpochIfOpen(DS) shouldBe 0L
        val decision = UUID.randomUUID()
        val permit = none.enterCommitWindow(DS, 4L, decision, DIGEST, WriterHoldGate.OP_CANCEL, Duration.ofSeconds(1)).shouldNotBeNull()
        listOf(permit.datasourceId, permit.decisionId, permit.holdEpoch, permit.operationKind) shouldBe
            listOf(DS, decision, 4L, WriterHoldGate.OP_CANCEL)
        none.markCommitWindowUncertain(permit)
        none.markCommitWindowQuiesced(permit)
        none.completeCommitWindow(permit)
        none.currentEpochIfOpen(DS) shouldBe 0L

        val holds = WriteRestoreHolds.none(PIN)
        holds.drainStatus(DS) shouldBe HoldDrainStatus.NotHeld
        holds.isHeld(DS) shouldBe false
        holds.hold(DS, "restore") shouldBe RestoreHoldOutcome.Drained(DS, 1L)
        holds.isHeld(DS) shouldBe true
        holds.observe()
        holds.drainStatus(DS) shouldBe HoldDrainStatus.Drained(1L)
        holds.awaitDrain(DS) shouldBe HoldDrainStatus.Drained(1L)
        holds.reactivate(DS, evidence().copy(keyPinHex = "00"), emptySet()) shouldBe
            ReactivationOutcome.Refused(WriteRestoreHolds.REASON_KEY_DISCONTINUITY)
        holds.reactivate(DS, evidence(), emptySet()) shouldBe ReactivationOutcome.Reactivated
        holds.isHeld(DS) shouldBe false
        holds.reactivate(DS, evidence(), emptySet()) shouldBe ReactivationOutcome.Refused(WriteRestoreHolds.REASON_NOT_HELD)
        holds.hold(DS, "restored again") shouldBe RestoreHoldOutcome.Drained(DS, 2L)

        // A hold released by another replica before its drain was read still reports the epoch it placed.
        val releasedMeanwhile =
            object : RestoreHoldStore by InMemoryRestoreHoldStore() {
                override fun readDrainSnapshot(datasourceId: String) = DrainSnapshot(null, emptyList(), Instant.now())
            }
        WriteRestoreHolds(PIN, WriteRestoreHolds.NO_REGISTRATION, releasedMeanwhile).hold(DS, "restore") shouldBe
            RestoreHoldOutcome.Drained(DS, 1L)
    }

    @Test
    fun `the in-memory store gates commit windows by epoch and walks permits monotonically`() {
        val store = InMemoryRestoreHoldStore()
        store.currentEpochIfOpen(DS) shouldBe 0L
        store.inspect(DS) { hold, _ -> hold } shouldBe null
        store.readDrainSnapshot(DS).let {
            it.activeHold shouldBe null
            it.permits.shouldBeEmpty()
        }
        val permit = store.enterCommitWindow(DS, 0L, UUID.randomUUID(), DIGEST, WriterHoldGate.OP_WRITE, WINDOW).shouldNotBeNull()
        store.enterCommitWindow(DS, 1L, UUID.randomUUID(), DIGEST, WriterHoldGate.OP_WRITE, WINDOW) shouldBe null
        store.markPermitUncertain(permit.permitId, "ds-other", 0L)
        store.markPermitUncertain(permit.permitId, DS, 9L)
        store.markPermitQuiesced(permit.permitId, DS, 9L)

        val held = store.hold(DS, "restore")
        store.hold("ds-0", "other restore")
        held.holdEpoch shouldBe 1L
        store.heldDatasources() shouldBe listOf("ds-0", DS)
        store.isHeld(DS) shouldBe true
        store.currentEpochIfOpen(DS) shouldBe null
        store.enterCommitWindow(DS, 1L, UUID.randomUUID(), DIGEST, WriterHoldGate.OP_WRITE, WINDOW) shouldBe null
        store.inspect(DS) { hold, admitted -> hold to admitted } shouldBe (held to emptySet())
        store.onlyPermit(DS).let {
            it.permitId shouldBe permit.permitId
            it.state shouldBe RestoreHoldRepository.STATE_IN_FLIGHT
            it.quiescedAt shouldBe null
        }

        store.markPermitUncertain(permit.permitId, DS, 0L)
        store.onlyPermit(DS).state shouldBe RestoreHoldRepository.STATE_UNCERTAIN
        store.markPermitQuiesced(permit.permitId, "ds-other", 0L)
        store.onlyPermit(DS).state shouldBe RestoreHoldRepository.STATE_UNCERTAIN
        store.markPermitQuiesced(permit.permitId, DS, 0L)
        val quiesced = store.onlyPermit(DS)
        quiesced.state shouldBe RestoreHoldRepository.STATE_QUIESCED
        quiesced.quiescedAt.shouldNotBeNull()
        store.markPermitUncertain(permit.permitId, DS, 0L)
        store.markPermitQuiesced(permit.permitId, DS, 0L)
        store.onlyPermit(DS) shouldBe quiesced
    }

    @Test
    fun `the in-memory store releases only a matching hold whose own permits are all reconciled`() {
        val store = InMemoryRestoreHoldStore()
        val decision = UUID.randomUUID()
        val permit = store.enterCommitWindow(DS, 0L, decision, DIGEST, WriterHoldGate.OP_WRITE, WINDOW).shouldNotBeNull()
        val foreign = store.enterCommitWindow("ds-0", 0L, UUID.randomUUID(), DIGEST, WriterHoldGate.OP_CANCEL, WINDOW).shouldNotBeNull()
        val held = store.hold(DS, "restore")
        val named = evidence().copy(metadataDecisionIds = setOf(decision), reconciledAbsent = setOf(decision))
        val ev = named.copy(reconciledPermits = setOf(permit.permitId))
        store.release(DS, held, ev) { ReactivationOutcome.Refused("vetoed") } shouldBe ReactivationOutcome.Refused("vetoed")
        store.release(DS, held, ev) { null } shouldBe ReactivationOutcome.Refused(WriteRestoreHolds.REASON_DRAIN_PENDING, 1)

        store.markPermitQuiesced(permit.permitId, DS, 0L)
        val covering = ev.copy(writerCheckpointAt = requireNotNull(store.onlyPermit(DS).quiescedAt))
        store.release(DS, held, covering.copy(reconciledPermits = emptySet())) { null } shouldBe
            ReactivationOutcome.Refused(WriteRestoreHolds.REASON_DRAIN_PENDING, 1)
        store.release(DS, held, covering.copy(reconciledAbsent = emptySet())) { null } shouldBe
            ReactivationOutcome.Refused(WriteRestoreHolds.REASON_DRAIN_PENDING, 1)
        store.release(DS, held.copy(holdEpoch = 9L), covering) { null } shouldBe
            ReactivationOutcome.Refused(WriteRestoreHolds.REASON_HOLD_CHANGED)
        store.isHeld(DS) shouldBe true
        store.release(DS, held, covering) { null } shouldBe ReactivationOutcome.Reactivated
        store.isHeld(DS) shouldBe false
        store.currentEpochIfOpen(DS) shouldBe 1L

        // Release removed only the released datasource's permits.
        store.hold(DS, "again")
        store.readDrainSnapshot(DS).permits.shouldBeEmpty()
        store.hold("ds-0", "other restore")
        store.onlyPermit("ds-0").permitId shouldBe foreign.permitId
        store.deletePermit(foreign.permitId, "ds-0", 0L)
        store.readDrainSnapshot("ds-0").permits.shouldBeEmpty()
    }

    @Test
    fun `a drain probes only eligible permits on bound writers and keeps every permit an answer does not resolve`() {
        ScriptedWriter().use { unbound ->
            ScriptedWriter().activated().use { bound ->
                unbound.binding = null
                val holds = WriteRestoreHolds(PIN, WriteRestoreHolds.NO_REGISTRATION, InMemoryRestoreHoldStore())
                holds.govern(unbound.settlement)
                holds.govern(unbound.settlement)
                holds.govern(bound.settlement)
                val inFlight = holds.holdGate.enter(WriterHoldGate.OP_WRITE)
                val uncertain = holds.holdGate.enter(WriterHoldGate.OP_CANCEL)
                holds.holdGate.markCommitWindowUncertain(uncertain)
                val placed = holds.hold(DS, "restore", drainTimeout = Duration.ZERO).shouldBeInstanceOf<RestoreHoldOutcome.Draining>()
                placed.unresolvedPermits.map { it.permitId }.toSet() shouldBe setOf(inFlight.permitId, uncertain.permitId)

                bound.answers("not_found")
                bound.leases.set(0)
                holds
                    .reconcilePermits(DS)
                    .shouldBeInstanceOf<HoldDrainStatus.Draining>()
                    .unresolvedPermits.size shouldBe 2
                // Only the uncertain permit is probed (the in-flight one is inside its window), and only by the bound writer.
                bound.leases.get() shouldBe 1
                unbound.leases.get() shouldBe 0

                val started = System.nanoTime()
                holds.awaitDrain(DS, Duration.ofMillis(BUDGET_MS)).shouldBeInstanceOf<HoldDrainStatus.Draining>().holdEpoch shouldBe 1L
                (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= BUDGET_MS) shouldBe true
                bound.leases.get() shouldBeGreaterThan 1
                holds
                    .drainStatus(DS)
                    .shouldBeInstanceOf<HoldDrainStatus.Draining>()
                    .unresolvedPermits.size shouldBe 2
            }
        }
    }

    @Test
    fun `an interrupted drain wait returns at once and keeps the interrupt`() {
        val holds = WriteRestoreHolds(PIN, WriteRestoreHolds.NO_REGISTRATION, InMemoryRestoreHoldStore())
        holds.holdGate.markCommitWindowUncertain(holds.holdGate.enter(WriterHoldGate.OP_WRITE))
        holds.hold(DS, "restore", drainTimeout = Duration.ZERO).shouldBeInstanceOf<RestoreHoldOutcome.Draining>()
        val status = AtomicReference<HoldDrainStatus>()
        val interrupted = AtomicBoolean()
        val elapsed = AtomicLong()
        val worker =
            Thread {
                Thread.currentThread().interrupt()
                val started = System.nanoTime()
                status.set(holds.awaitDrain(DS, Duration.ofSeconds(5)))
                elapsed.set(System.nanoTime() - started)
                interrupted.set(Thread.interrupted())
            }
        worker.start()
        worker.join(TimeUnit.SECONDS.toMillis(10))
        status
            .get()
            .shouldBeInstanceOf<HoldDrainStatus.Draining>()
            .unresolvedPermits.size shouldBe 1
        interrupted.get() shouldBe true
        (TimeUnit.NANOSECONDS.toMillis(elapsed.get()) < 1_000) shouldBe true
    }

    @Test
    fun `an unavailable writer ends the probe pass at its first permit, and a terminal receipt drains the hold`() {
        ScriptedWriter().activated().use { bound ->
            val holds = WriteRestoreHolds(PIN, WriteRestoreHolds.NO_REGISTRATION, InMemoryRestoreHoldStore())
            holds.govern(bound.settlement)
            val expiring = holds.holdGate.enter(WriterHoldGate.OP_WRITE, Duration.ofMillis(1))
            holds.holdGate.markCommitWindowUncertain(holds.holdGate.enter(WriterHoldGate.OP_CANCEL))
            val draining = holds.hold(DS, "restore", drainTimeout = Duration.ZERO).shouldBeInstanceOf<RestoreHoldOutcome.Draining>()
            val deadline = draining.unresolvedPermits.single { it.permitId == expiring.permitId }.deadlineAt
            while (!Instant.now().isAfter(deadline)) Thread.onSpinWait()

            val attempts = AtomicInteger()
            every { bound.pool.leaseConnection() } answers {
                attempts.incrementAndGet()
                throw SQLException("down")
            }
            val afterOutage = holds.reconcilePermits(DS, Duration.ofMillis(PROBE_MS))
            afterOutage.shouldBeInstanceOf<HoldDrainStatus.Draining>().unresolvedPermits.size shouldBe 2
            attempts.get() shouldBe 1

            every { bound.pool.leaseConnection() } answers { bound.connection }
            bound.answers("found", "committed", receipt)
            holds.awaitDrain(DS, Duration.ofMillis(PROBE_MS)) shouldBe HoldDrainStatus.Drained(1L)
            holds.drainStatus(DS) shouldBe HoldDrainStatus.Drained(1L)
        }
    }

    @Test
    fun `a durable hold refuses every protected call at Stage 1 before any writer lease`() {
        ScriptedWriter().activated().use { writer ->
            val store = InMemoryRestoreHoldStore()
            WriteRestoreHolds(PIN, WriteRestoreHolds.NO_REGISTRATION, store).govern(writer.settlement)
            writer.answers("not_found")
            writer.lookup() shouldBe WriterLookupOutcome.NotFound
            writer.leases.set(0)

            // Placed by another replica: this process was never notified, the durable gate still answers.
            store.hold(DS, "restore")
            writer.settlement
                .verifyForActivation(DS)
                .compatibility.reason shouldBe WriterHoldGate.REASON_RESTORE_HOLD
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)
            writer.settle() shouldBe WriterSettlementOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)
            writer.execute(AdmissionSamples.admitted()).unavailableReason() shouldBe WriterHoldGate.REASON_RESTORE_HOLD
            writer.leases.get() shouldBe 0
            verify(exactly = 0) { writer.connection.commit() }
        }
    }

    @Test
    fun `expired budgets and failing pools fail closed`() {
        ScriptedWriter().activated().use { writer ->
            WriteRestoreHolds(PIN, WriteRestoreHolds.NO_REGISTRATION, InMemoryRestoreHoldStore()).govern(writer.settlement)
            writer.settlement
                .verifyForHoldRelease(DS, Duration.ZERO)
                .compatibility.reason shouldBe "deadline_exceeded"
            writer.settlement
                .verifyForHoldRelease(DS, Duration.ofSeconds(-1))
                .compatibility.reason shouldBe "deadline_exceeded"
            every { writer.pool.leaseConnection() } throws IllegalStateException("boom")
            writer.settlement
                .verifyForHoldRelease(DS)
                .compatibility.reason shouldBe "writer_pool_unavailable"
            writer.execute(AdmissionSamples.admitted()).unavailableReason() shouldBe "writer_unavailable"
            writer.settlement
                .verifyForActivation(DS, Duration.ZERO)
                .compatibility.reason shouldBe "deadline_exceeded"
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable("writer_activation_closed")
        }
    }

    @Test
    fun `a held writer verified for release opens only after the primary releases the epoch it was verified under`() {
        ScriptedWriter().use { writer ->
            val store = InMemoryRestoreHoldStore()
            val holds = WriteRestoreHolds(PIN, WriteRestoreHolds.NO_REGISTRATION, store)
            holds.govern(writer.settlement)
            writer.answers("not_found")
            holds.hold(DS, "restore") shouldBe RestoreHoldOutcome.Drained(DS, 1L)
            writer.settlement.verifyForHoldRelease(DS).isCompatible shouldBe true
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)
            // Releasing before the primary did keeps the writer held and discards the verified candidate.
            writer.settlement.releaseRestoreHold(DS, 1L)
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)

            val held = requireNotNull(store.inspect(DS) { hold, _ -> hold })
            store.release(DS, held, evidence()) { null } shouldBe ReactivationOutcome.Reactivated
            writer.settlement.releaseRestoreHold(DS, 1L)
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable("writer_pin_missing")
            writer.settlement.verifyForHoldRelease(DS).isCompatible shouldBe true
            writer.settlement.releaseRestoreHold(DS, 99L)
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable("writer_pin_missing")
            writer.settlement.verifyForHoldRelease(DS).isCompatible shouldBe true
            writer.settlement.releaseRestoreHold(DS, 1L)
            writer.lookup() shouldBe WriterLookupOutcome.NotFound
        }
    }

    @Test
    fun `a verified release candidate of another database is refused, and local hold state follows the no-op gate`() {
        ScriptedWriter().activated().use { writer ->
            writer.verifies(ScriptedWriter.report(WriterCompatibilityStatus.OK, identity = writer.identity.copy(databaseOid = 99L)))
            writer.settlement
                .verifyForHoldRelease(DS)
                .compatibility.reason shouldBe "writer_identity_pin_conflict"
            writer.verifies(ScriptedWriter.report(WriterCompatibilityStatus.OK, identity = writer.identity))
            writer.answers("not_found")

            writer.settlement.markRestoreHeld(DS)
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)
            writer.settlement.verifyForHoldRelease(DS).isCompatible shouldBe true
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)
            writer.settlement.releaseRestoreHold(DS, 5L)
            writer.lookup() shouldBe WriterLookupOutcome.NotFound
            writer.settlement.closeActivation(DS, "operator_quarantine")
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable("writer_activation_closed")
        }
    }

    @Test
    fun `registration or contract drift after verification rolls a lookup or a cancellation back`() {
        val barrier = HookedBarrier()
        ScriptedWriter(barrier).activated().use { writer ->
            val original = writer.datasource
            barrier.afterVerify = { writer.registered = original.copy(jdbcUrl = "jdbc:postgresql://other/d") }
            writer.answers("not_found")
            writer.lookup() shouldBe WriterLookupOutcome.WriterUnavailable("writer_registration_changed")
            writer.registered = original
            writer.answers("cancelled", "cancelled")
            writer.settle() shouldBe WriterSettlementOutcome.WriterUnavailable("writer_registration_changed")
            verify(atLeast = 1) { writer.connection.rollback() }

            barrier.afterVerify = {}
            writer.registered = original
            every { writer.verifier.readVersionAndIdentity(any(), any()) } returns (2 to writer.identity)
            writer.answers("cancelled", "cancelled")
            writer.settle() shouldBe WriterSettlementOutcome.Quarantined("contract_version_mismatch")
            verify(atLeast = 1) { writer.connection.rollback() }
            verify(exactly = 0) { writer.connection.commit() }
        }
    }

    @Test
    fun `a cancellation whose commit window closes, or whose barrier fails before commit, rolls back and leaves no permit`() {
        val barrier = HookedBarrier()
        ScriptedWriter(barrier).activated().use { writer ->
            val store = InMemoryRestoreHoldStore()
            val holds = WriteRestoreHolds(PIN, WriteRestoreHolds.NO_REGISTRATION, store)
            holds.govern(writer.settlement)
            val gate = RecordingGate(holds.holdGate)
            writer.settlement.attachHoldGate(gate)

            // A hold placed after Stage 1 closes the commit window: rollback, nothing persisted.
            writer.answers("cancelled", "cancelled")
            barrier.afterVerify = { store.hold(DS, "late restore") }
            writer.settle() shouldBe WriterSettlementOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)
            gate.calls shouldContainExactly listOf("enter:cancel")
            store.readDrainSnapshot(DS).permits.shouldBeEmpty()
            verify(atLeast = 1) { writer.connection.rollback() }
            verify(exactly = 0) { writer.connection.commit() }

            // A barrier failure after the permit and before commit deletes the permit.
            barrier.afterVerify = {}
            store.release(DS, requireNotNull(store.inspect(DS) { hold, _ -> hold }), evidence()) { null }
            gate.calls.clear()
            barrier.afterPermit = { kind -> check(kind != WriterHoldGate.OP_CANCEL) { "barrier_boom" } }
            writer.answers("cancelled", "cancelled")
            writer.settle() shouldBe WriterSettlementOutcome.WriterUnavailable("writer_unavailable")
            gate.calls shouldContainExactly listOf("enter:cancel", "complete")
            verify(atLeast = 1) { writer.connection.rollback() }
            verify(exactly = 0) { writer.connection.commit() }
            store.hold(DS, "audit")
            store.readDrainSnapshot(DS).permits.shouldBeEmpty()
        }
    }

    @Test
    fun `a write whose commit window cannot be entered rolls back before commit`() {
        ScriptedWriter().activated().use { writer ->
            val gate = RecordingGate(WriterHoldGate.NONE)
            writer.settlement.attachHoldGate(gate)
            writer.answers("claimed")
            gate.enterOverride = { error("db_down") }
            writer.execute(AdmissionSamples.admitted()) { _, _ -> DomainWriteStep.Applied(receipt) }.unavailableReason() shouldBe
                "hold_gate_unavailable"
            gate.enterOverride = { null }
            writer.execute(AdmissionSamples.admitted()) { _, _ -> DomainWriteStep.Applied(receipt) }.unavailableReason() shouldBe
                WriterHoldGate.REASON_RESTORE_HOLD
            gate.calls shouldContainExactly listOf("enter:write", "enter:write")
            verify(atLeast = 2) { writer.connection.rollback() }
            verify(exactly = 0) { writer.connection.commit() }
        }
    }

    @Test
    fun `a failed or cancelled commit barrier discards the unsubmitted write permit`() {
        val barrier = HookedBarrier()
        ScriptedWriter(barrier).activated().use { writer ->
            val gate = RecordingGate(WriterHoldGate.NONE)
            writer.settlement.attachHoldGate(gate)
            writer.answers("claimed")
            barrier.afterPermit = { kind -> check(kind != WriterHoldGate.OP_WRITE) { "barrier_failed" } }
            writer.execute(AdmissionSamples.admitted()) { _, _ -> DomainWriteStep.Applied(receipt) }.unavailableReason() shouldBe
                "commit_barrier_failed"
            gate.calls shouldContainExactly listOf("enter:write", "complete")

            gate.calls.clear()
            barrier.afterPermit = { kind -> if (kind == WriterHoldGate.OP_WRITE) throw CancellationException("caller gone") }
            shouldThrow<CancellationException> {
                writer.execute(AdmissionSamples.admitted()) { _, _ -> DomainWriteStep.Applied(receipt) }
            }
            gate.calls shouldContainExactly listOf("enter:write", "complete")
            verify(atLeast = 2) { writer.connection.rollback() }
            verify(exactly = 0) { writer.connection.commit() }
        }
    }

    @Test
    fun `drift, lock timeouts and catalogued failures inside the writer span are unavailable and roll back`() {
        val barrier = HookedBarrier()
        ScriptedWriter(barrier).activated().use { writer ->
            writer.answers("claimed")
            barrier.beforeClaimHook = { writer.registered = writer.datasource.copy(username = "someone_else") }
            writer.execute(AdmissionSamples.admitted()).unavailableReason() shouldBe "writer_registration_changed"
            barrier.beforeClaimHook = {}
            writer.registered = writer.datasource

            val failures =
                listOf(
                    SQLException("lock", "55P03") to "lock_timeout",
                    DatapipelinesException("application.unavailable", "busy", mapOf("reason" to "domain_busy")) to "domain_busy",
                    DatapipelinesException("application.conflict", "conflict") to "application.conflict",
                )
            for ((failure, reason) in failures) {
                writer.execute(AdmissionSamples.admitted()) { _, _ -> throw failure }.unavailableReason() shouldBe reason
            }
            verify(atLeast = 4) { writer.connection.rollback() }
            verify(exactly = 0) { writer.connection.commit() }
        }
    }

    /** A handoff barrier whose hooks a test sets after the writer that reads them exists. */
    private class HookedBarrier : WriterHandoffBarrier {
        @Volatile var afterVerify: (String) -> Unit = {}

        @Volatile var beforeClaimHook: () -> Unit = {}

        @Volatile var afterPermit: (String) -> Unit = {}

        override fun afterVerification(datasourceId: String) = afterVerify(datasourceId)

        override fun beforeClaim(decisionId: UUID) = beforeClaimHook()

        override fun afterCommitPermitAcquired(
            datasourceId: String,
            decisionId: UUID,
            operationKind: String,
        ) = afterPermit(operationKind)
    }

    /** A hold gate that records what the writer boundary asked of it, and may answer the commit window itself. */
    private class RecordingGate(
        private val delegate: WriterHoldGate,
    ) : WriterHoldGate {
        val calls = CopyOnWriteArrayList<String>()

        @Volatile var enterOverride: (() -> WriteCommitPermit?)? = null

        override fun currentEpochIfOpen(datasourceId: String): Long? = delegate.currentEpochIfOpen(datasourceId)

        override fun enterCommitWindow(
            datasourceId: String,
            expectedEpoch: Long,
            decisionId: UUID,
            commandDigest: Digest32,
            operationKind: String,
            remainingWindow: Duration,
        ): WriteCommitPermit? {
            calls += "enter:$operationKind"
            val scripted = enterOverride
            return if (scripted != null) {
                scripted()
            } else {
                delegate.enterCommitWindow(datasourceId, expectedEpoch, decisionId, commandDigest, operationKind, remainingWindow)
            }
        }

        override fun completeCommitWindow(permit: WriteCommitPermit) {
            calls += "complete"
            delegate.completeCommitWindow(permit)
        }

        override fun markCommitWindowUncertain(permit: WriteCommitPermit) {
            calls += "uncertain"
            delegate.markCommitWindowUncertain(permit)
        }

        override fun markCommitWindowQuiesced(permit: WriteCommitPermit) {
            calls += "quiesced"
            delegate.markCommitWindowQuiesced(permit)
        }
    }

    private companion object {
        const val BUDGET_MS = 35L
        const val PROBE_MS = 500L
    }
}

private const val DS = AdmissionSamples.DATASOURCE_ID
private val PIN = "a".repeat(64)
private val DIGEST: Digest32 = Digest32.of(ByteArray(32) { 2 })
private val WINDOW: Duration = Duration.ofSeconds(5)

private fun evidence(): PairedCheckpointEvidence {
    val now = Instant.now()
    return PairedCheckpointEvidence(now, now, emptySet(), emptySet(), PIN)
}

private fun WriterHoldGate.enter(
    kind: String,
    window: Duration = WINDOW,
): WriteCommitPermit = enterCommitWindow(DS, 0L, UUID.randomUUID(), DIGEST, kind, window).shouldNotBeNull()

private fun InMemoryRestoreHoldStore.onlyPermit(datasourceId: String): UnresolvedHoldPermit =
    readDrainSnapshot(datasourceId).permits.single().permit

private fun ScriptedWriter.lookup(): WriterLookupOutcome = settlement.lookup(UUID.randomUUID(), DIGEST, DS, Instant.now().plusSeconds(10))

private fun ScriptedWriter.settle(): WriterSettlementOutcome =
    settlement.settle(UUID.randomUUID(), DIGEST, DS, Instant.now().plusSeconds(10))

private fun SettledWriteExecutionOutcome.unavailableReason(): String = shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>().reason
