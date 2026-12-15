package co.datapipelines.application.transition

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.admission.AdmissionSamples
import co.datapipelines.application.admission.ScriptedWriter
import co.datapipelines.application.admission.WriteCommitPermit
import co.datapipelines.application.admission.WriterHoldGate
import co.datapipelines.application.admission.WriterHoldScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriterLookupOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #1286 D1 (round 6): the primary-backed restore-hold gate over the shared PostgreSQL metadata database — commit-window
 * permits, their monotonic transitions, paired release under row locks, and worker-pool routing.
 */
internal object RestoreHoldPermitScenarios {
    private const val DS = TransitionFixture.DATASOURCE
    private const val TX_MESSAGE = "Metadata transaction must not span writer hold gate or writer I/O"
    private val DIGEST = Digest32.of(ByteArray(32) { 7 })
    private val WINDOW: Duration = Duration.ofSeconds(2)

    /** One process's writer registration, observed. */
    private class Registration : RestoreHoldListener {
        val closed = CopyOnWriteArrayList<String>()
        val released = CopyOnWriteArrayList<Pair<String, Long>>()

        override fun onHold(datasourceId: String) {
            closed += datasourceId
        }

        override fun verifyWriter(datasourceId: String): Boolean = true

        override fun onReleased(
            datasourceId: String,
            holdEpoch: Long,
        ) {
            released += datasourceId to holdEpoch
        }
    }

    /** The four permits the paired-release walk resolves, with the decisions they are linked to. */
    private class Permits(
        val write: WriteCommitPermit,
        val cancel: WriteCommitPermit,
        val admittedCancel: WriteCommitPermit,
        val unadmittedWrite: WriteCommitPermit,
    ) {
        val all = listOf(write, cancel, admittedCancel, unadmittedWrite)
        val ids = all.map { it.permitId }.toSet()
    }

    /** The hold gate and every hold read refuse to run inside a metadata transaction (security invariant 1). */
    fun aMetadataTransactionNeverSpansTheHoldGate() {
        TransitionFixture.truncateAll()
        TransitionFixture().use { f ->
            val holds = f.assembly.holds
            TransactionTemplate(f.txManager).executeWithoutResult {
                shouldThrow<IllegalStateException> { holds.holdGate.currentEpochIfOpen(DS) }.message shouldContain TX_MESSAGE
                shouldThrow<IllegalStateException> { holds.reconcilePermits(DS) }.message shouldContain TX_MESSAGE
                shouldThrow<IllegalStateException> { holds.awaitDrain(DS, Duration.ZERO) }.message shouldContain TX_MESSAGE
                shouldThrow<IllegalStateException> {
                    holds.holdGate.enterCommitWindow(DS, 0L, UUID.randomUUID(), DIGEST, WriterHoldGate.OP_WRITE, WINDOW)
                }.message shouldContain TX_MESSAGE
            }
            f.count("write_hold_permits") shouldBe 0L
            f.count("write_restore_holds") shouldBe 0L
        }
    }

    /** Stage-1 epochs, Stage-2 permits, an immediate hold, and the monotonic in_flight -> uncertain -> quiesced walk. */
    fun permitsSurviveTheHoldAndOnlyQuiescedPermitsAreReleased() {
        TransitionFixture.truncateAll()
        val registration = Registration()
        TransitionFixture(holdListener = registration).use { f ->
            val holds = f.assembly.holds
            val gate = holds.holdGate
            gate.currentEpochIfOpen(DS) shouldBe 0L
            holds.drainStatus(DS) shouldBe HoldDrainStatus.NotHeld
            val d1 =
                f
                    .admit("w-1")
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                    .record.decisionId
            val d3 =
                f
                    .admit("w-3", grantId = "grant-3")
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                    .record.decisionId
            val permits =
                Permits(
                    write = gate.enter(d1, WriterHoldGate.OP_WRITE),
                    cancel = gate.enter(UUID.randomUUID(), WriterHoldGate.OP_CANCEL, Duration.ofSeconds(30)),
                    admittedCancel = gate.enter(d3, WriterHoldGate.OP_CANCEL),
                    unadmittedWrite = gate.enter(UUID.randomUUID(), WriterHoldGate.OP_WRITE),
                )
            // A window longer than the bound is clamped to MAX_COMMIT_PERMIT_WINDOW; every permit holds epoch 0.
            val clamped = "permit_id = '${permits.cancel.permitId}' AND deadline_at = acquired_at + INTERVAL '5 seconds'"
            f.count("write_hold_permits", clamped) shouldBe 1L
            permits.all.map { it.holdEpoch }.toSet() shouldBe setOf(0L)
            completedPermitIsDeletedOnlyAtItsEpoch(f, gate)

            val outcome = holds.hold(DS, "restore", drainTimeout = Duration.ZERO).shouldBeInstanceOf<RestoreHoldOutcome.Draining>()
            outcome.datasourceId shouldBe DS
            outcome.holdEpoch shouldBe 1L
            outcome.unresolvedPermits.map { it.permitId }.toSet() shouldBe permits.ids
            outcome.unresolvedPermits.forEach {
                it.state shouldBe RestoreHoldRepository.STATE_IN_FLIGHT
                it.quiescedAt shouldBe null
                it.holdEpoch shouldBe 0L
            }
            val closedBefore = registration.closed.size
            gate.currentEpochIfOpen(DS) shouldBe null
            gate.enterCommitWindow(DS, 0L, UUID.randomUUID(), DIGEST, WriterHoldGate.OP_WRITE, WINDOW) shouldBe null
            gate.enterCommitWindow(DS, 1L, UUID.randomUUID(), DIGEST, WriterHoldGate.OP_WRITE, WINDOW) shouldBe null
            registration.closed.size shouldBe closedBefore + 3
            f.count("write_hold_permits") shouldBe 4L

            quiesceMonotonically(f, permits, setOf(d1, d3))
            pairedReleaseRefusesUncoveredPermits(f, permits, d1, d3)
            registration.released.toList() shouldContainExactly listOf(DS to 1L)
        }
    }

    private fun completedPermitIsDeletedOnlyAtItsEpoch(
        f: TransitionFixture,
        gate: WriterHoldGate,
    ) {
        val transient = gate.enter(UUID.randomUUID(), WriterHoldGate.OP_WRITE)
        gate.completeCommitWindow(transient.copy(holdEpoch = 7L))
        gate.completeCommitWindow(transient.copy(datasourceId = "ds-other"))
        f.count("write_hold_permits", "permit_id = '${transient.permitId}'") shouldBe 1L
        gate.completeCommitWindow(transient)
        f.count("write_hold_permits", "permit_id = '${transient.permitId}'") shouldBe 0L
    }

    private fun quiesceMonotonically(
        f: TransitionFixture,
        permits: Permits,
        admitted: Set<UUID>,
    ) {
        val holds = f.assembly.holds
        val gate = holds.holdGate
        gate.markCommitWindowUncertain(permits.write)
        gate.markCommitWindowUncertain(permits.write.copy(holdEpoch = 3L))
        f.count("write_hold_permits", "state = 'uncertain' AND quiesced_at IS NULL") shouldBe 1L
        // Neither in_flight nor uncertain satisfies reconciliation, even when every permit is named.
        val named = evidence(f, Instant.now(), admitted).copy(reconciledPermits = permits.ids)
        holds.reactivate(DS, named, emptySet()) shouldBe ReactivationOutcome.Refused(WriteRestoreHolds.REASON_DRAIN_PENDING, 4)

        permits.all.forEach(gate::markCommitWindowQuiesced)
        val draining = holds.drainStatus(DS).shouldBeInstanceOf<HoldDrainStatus.Draining>()
        draining.holdEpoch shouldBe 1L
        draining.unresolvedPermits.forEach {
            it.state shouldBe RestoreHoldRepository.STATE_QUIESCED
            val quiescedAt = it.quiescedAt.shouldNotBeNull()
            quiescedAt.isBefore(it.acquiredAt) shouldBe false
        }
        val stamped = draining.unresolvedPermits.associate { it.permitId to it.quiescedAt }
        // The monotonic guard keeps a quiesced permit quiesced, with its first stamp.
        gate.markCommitWindowUncertain(permits.write)
        gate.markCommitWindowQuiesced(permits.write)
        val after = holds.drainStatus(DS).shouldBeInstanceOf<HoldDrainStatus.Draining>().unresolvedPermits
        after.associate { it.permitId to it.quiescedAt } shouldBe stamped
        after.map { it.state }.toSet() shouldBe setOf(RestoreHoldRepository.STATE_QUIESCED)
    }

    private fun pairedReleaseRefusesUncoveredPermits(
        f: TransitionFixture,
        permits: Permits,
        d1: UUID,
        d3: UUID,
    ) {
        val holds = f.assembly.holds
        val quiesced = holds.drainStatus(DS).shouldBeInstanceOf<HoldDrainStatus.Draining>().unresolvedPermits
        val checkpoint = quiesced.maxOf { requireNotNull(it.quiescedAt) }
        TransitionFixture.awaitDatabasePast(checkpoint)
        val d4 = permits.unadmittedWrite.decisionId
        val complete =
            evidence(f, checkpoint, setOf(d1, d3, d4)).copy(
                writerReceiptDecisionIds = setOf(d4),
                reconciledAbsent = setOf(d1, d3),
                reconciledPermits = permits.ids,
            )
        val refusals =
            listOf(
                complete.copy(reconciledPermits = permits.ids - permits.write.permitId) to WriteRestoreHolds.REASON_DRAIN_PENDING,
                complete.copy(writerCheckpointAt = checkpoint.minusMillis(1)) to WriteRestoreHolds.REASON_DRAIN_PENDING,
                complete.copy(metadataDecisionIds = setOf(d1, d3), writerReceiptDecisionIds = emptySet()) to
                    WriteRestoreHolds.REASON_DRAIN_PENDING,
                complete.copy(reconciledAbsent = setOf(d3)) to WriteRestoreHolds.REASON_UNRECONCILED,
                complete.copy(reconciledAbsent = setOf(d1)) to WriteRestoreHolds.REASON_UNRECONCILED,
            )
        for ((evidence, reason) in refusals) {
            val refused = holds.reactivate(DS, evidence, emptySet()).shouldBeInstanceOf<ReactivationOutcome.Refused>()
            refused.reason shouldBe reason
            refused.unreconciled shouldBeGreaterThan 0
            f.count("write_restore_holds", "active AND hold_epoch = 1") shouldBe 1L
            f.count("write_hold_permits", "state = 'quiesced'") shouldBe 4L
        }

        holds.reactivate(DS, complete, emptySet()) shouldBe ReactivationOutcome.Reactivated
        f.count("write_hold_permits") shouldBe 0L
        f.count("write_restore_holds", "NOT active AND hold_epoch = 1 AND writer_checkpoint_at >= metadata_checkpoint_at") shouldBe 1L
        val gate = holds.holdGate
        gate.currentEpochIfOpen(DS) shouldBe 1L
        gate.enterCommitWindow(DS, 0L, UUID.randomUUID(), DIGEST, WriterHoldGate.OP_WRITE, WINDOW) shouldBe null
        val reopened = gate.enterCommitWindow(DS, 1L, UUID.randomUUID(), DIGEST, WriterHoldGate.OP_WRITE, WINDOW).shouldNotBeNull()
        reopened.holdEpoch shouldBe 1L
        gate.completeCommitWindow(reopened)
        f.count("write_hold_permits") shouldBe 0L
        holds.drainStatus(DS) shouldBe HoldDrainStatus.NotHeld
    }

    /**
     * An assembly whose worker has its own pool routes every hold-gate statement of a worker thread there and none to
     * the request pool (security invariant 3), and governs the PostgreSQL settlement it was given.
     */
    fun workerThreadsUseOnlyTheWorkerPool() {
        TransitionFixture.truncateAll()
        val workerPool = CountingDataSource(SharedPostgres.dataSource())
        TransitionFixture().use { f ->
            ScriptedWriter().activated().use { scripted ->
                f.assemblyOver(scripted, workerPool).use { assembly ->
                    val gate = assembly.holds.holdGate
                    f.dataSource.leases.set(0)
                    workerPool.leases.set(0)
                    WriterHoldScope.withWorkerScope(true) {
                        gate.currentEpochIfOpen(DS) shouldBe 0L
                        val permit = gate.enter(UUID.randomUUID(), WriterHoldGate.OP_CANCEL)
                        gate.markCommitWindowUncertain(permit)
                        gate.markCommitWindowQuiesced(permit)
                        f.count("write_hold_permits", "state = 'quiesced' AND quiesced_at IS NOT NULL") shouldBe 1L
                        gate.completeCommitWindow(permit)
                    }
                    f.dataSource.leases.get() shouldBe 0
                    workerPool.leases.get() shouldBeGreaterThan 0
                    f.count("write_hold_permits") shouldBe 0L

                    // The request thread uses the request pool, and the governed settlement honours the durable hold.
                    val ds = AdmissionSamples.DATASOURCE_ID
                    val workerLeases = workerPool.leases.get()
                    assembly.holds.hold(ds, "restore") shouldBe RestoreHoldOutcome.Drained(ds, 1L)
                    scripted.settlement.lookup(UUID.randomUUID(), DIGEST, ds, Instant.now().plusSeconds(5)) shouldBe
                        WriterLookupOutcome.WriterUnavailable(WriterHoldGate.REASON_RESTORE_HOLD)
                    scripted.leases.get() shouldBe 0
                    f.dataSource.leases.get() shouldBeGreaterThan 0
                    workerPool.leases.get() shouldBe workerLeases
                }
            }
        }
    }

    private fun TransitionFixture.assemblyOver(
        scripted: ScriptedWriter,
        workerPool: CountingDataSource,
    ): WriteRecoveryAssembly =
        WriteRecoveryAssembly.create(
            WriteRecoverySpec(
                runtimeFactory = runtimeFactory,
                admissionStore = store,
                metadataTransactionManager = txManager,
                settlement = scripted.settlement,
                eligibility = eligibility,
                targetResolver = targetResolver,
                applier = applier,
                issuance = issuance,
                workerDataSource = workerPool,
            ),
        )

    private fun WriterHoldGate.enter(
        decisionId: UUID,
        kind: String,
        window: Duration = WINDOW,
    ): WriteCommitPermit = enterCommitWindow(DS, 0L, decisionId, DIGEST, kind, window).shouldNotBeNull()

    private fun evidence(
        f: TransitionFixture,
        writerCheckpointAt: Instant,
        metadataDecisions: Set<UUID>,
    ) = PairedCheckpointEvidence(
        metadataCheckpointAt = writerCheckpointAt.minusSeconds(1),
        writerCheckpointAt = writerCheckpointAt,
        metadataDecisionIds = metadataDecisions,
        writerReceiptDecisionIds = emptySet(),
        keyPinHex = f.runtimeFactory.keyPinHex(),
        reconciledAbsent = metadataDecisions,
    )
}
