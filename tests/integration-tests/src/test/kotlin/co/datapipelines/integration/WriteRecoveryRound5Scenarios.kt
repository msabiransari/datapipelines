package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.WriterFixtureControls
import co.datapipelines.application.admission.WriterHandoffBarrier
import co.datapipelines.application.admission.WriterHoldGate
import co.datapipelines.application.transition.HoldDrainStatus
import co.datapipelines.application.transition.PairedCheckpointEvidence
import co.datapipelines.application.transition.ReactivationOutcome
import co.datapipelines.application.transition.RestoreHoldOutcome
import co.datapipelines.application.transition.UnresolvedHoldPermit
import co.datapipelines.application.transition.WriteRecoveryLimits
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** Live primary and writer proofs for cross-replica quiescence and the overall drain deadline. */
internal object WriteRecoveryRound5Scenarios {
    private const val DS = WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID
    private const val PERMIT_COUNT = 4
    private const val WRITER_STALL_MS = 2_500L
    private const val MAX_RETURN_MS = 600L
    private val SHORT_DRAIN = Duration.ofMillis(120)
    private val LOG = Logger.getLogger(WriteRecoveryRound5Scenarios::class.java.name)

    fun beforeDriverCommit(
        harness: TransitionRecoveryHarness,
        write: Boolean,
    ) = heldAcrossReplicas(harness, write, PausePoint.BEFORE_DRIVER)

    fun unansweredDriverCommit(
        harness: TransitionRecoveryHarness,
        write: Boolean,
    ) {
        heldAcrossReplicas(harness, write, PausePoint.IN_DRIVER_SUCCESS)
        heldAcrossReplicas(harness, write, PausePoint.IN_DRIVER_FAILURE)
    }

    private enum class PausePoint {
        BEFORE_DRIVER,
        IN_DRIVER_SUCCESS,
        IN_DRIVER_FAILURE,
    }

    private fun heldAcrossReplicas(
        harness: TransitionRecoveryHarness,
        write: Boolean,
        point: PausePoint,
    ) {
        harness.reset()
        harness.seedDefaultGrant()
        val controls = WriterFixtureControls()
        val pause = CommitPause(point)
        val limits = WriteRecoveryLimits(commitPermitWindow = Duration.ofMillis(150))
        harness.instance(holdListener = WriteRecoveryLiveScenarios::registrationOf).use { replica ->
            harness
                .instance(
                    writerControls = controls,
                    holdListener = WriteRecoveryLiveScenarios::registrationOf,
                    limits = limits,
                    barrier = pause.barrier,
                ).use { owner ->
                    if (point != PausePoint.BEFORE_DRIVER) controls.onLease = pause::wrap
                    val admitted = admit(harness, owner, "held-permit")
                    runHeldCommit(harness, replica, owner, admitted, write, pause)
                    controls.onLease = { it }
                    checkCompletion(harness, replica, owner, admitted, write, point)
                }
        }
    }

    private fun checkCompletion(
        harness: TransitionRecoveryHarness,
        replica: TransitionInstance,
        owner: TransitionInstance,
        admitted: WriteAdmissionOutcome.Admitted,
        write: Boolean,
        point: PausePoint,
    ) {
        if (point == PausePoint.IN_DRIVER_FAILURE) {
            finishPairedRelease(harness, replica, owner, admitted)
        } else {
            awaitCondition { harness.metadataCount("write_hold_permits") == 0L }
            replica.assembly.holds.awaitDrain(DS) shouldBe HoldDrainStatus.Drained(1L)
            harness.base.readWriterReceipt(admitted.record.decisionId)?.first shouldBe if (write) "committed" else "cancelled"
        }
    }

    private fun runHeldCommit(
        harness: TransitionRecoveryHarness,
        replica: TransitionInstance,
        owner: TransitionInstance,
        admitted: WriteAdmissionOutcome.Admitted,
        write: Boolean,
        pause: CommitPause,
    ) {
        Executors.newSingleThreadExecutor().use { executor ->
            val inDriver = pause.point != PausePoint.BEFORE_DRIVER
            val deadline = Instant.now().plusSeconds(if (inDriver) 2 else 15)
            // Burn the entire DAG commit wait in the pre-submit hook for the failing fresh write.
            if (write && pause.point == PausePoint.IN_DRIVER_FAILURE) pause.exhaustCommitWaitAt = deadline
            val operation = executor.submit(Callable { perform(harness, owner, admitted, deadline, write) })
            try {
                check(pause.entered.await(8, TimeUnit.SECONDS))
                val hold =
                    replica.assembly.holds
                        .hold(DS, "hold-with-permit", SHORT_DRAIN)
                        .shouldBeInstanceOf<RestoreHoldOutcome.Draining>()
                val permit = hold.unresolvedPermits.single()
                permit.operationKind shouldBe if (write) WriterHoldGate.OP_WRITE else WriterHoldGate.OP_CANCEL
                if (inDriver) assertUnanswered(operation.get(8, TimeUnit.SECONDS), write)
                awaitCondition { harness.databaseNow().isAfter(permit.deadlineAt) }
                assertStillHeld(harness, replica, owner, admitted, permit.permitId, if (inDriver) "uncertain" else "in_flight")
            } finally {
                pause.release.countDown()
                operation.get(8, TimeUnit.SECONDS)
            }
        }
    }

    private fun assertUnanswered(
        outcome: Any,
        write: Boolean,
    ) {
        if (write) {
            outcome.shouldBeInstanceOf<SettledWriteExecutionOutcome.OutcomeUnknown>().reason shouldBe "commit_unanswered_within_budget"
        } else {
            outcome shouldBe WriterSettlementOutcome.WriterUnavailable("commit_timeout_outcome_unknown")
        }
    }

    private fun assertStillHeld(
        harness: TransitionRecoveryHarness,
        replica: TransitionInstance,
        owner: TransitionInstance,
        admitted: WriteAdmissionOutcome.Admitted,
        permitId: UUID,
        state: String,
    ) {
        val ids = setOf(admitted.record.decisionId)
        val checkpoint = evidence(harness.databaseNow(), replica, admitted).copy(reconciledPermits = setOf(permitId))
        replica.assembly.holds.reactivate(DS, checkpoint, ids) shouldBe ReactivationOutcome.Refused("drain_pending", 1)
        harness.metadataCount("write_restore_holds", "active") shouldBe 1L
        val permit = unresolved(replica)
        permit.permitId shouldBe permitId
        permit.state shouldBe state
        permit.quiescedAt shouldBe null
        listOf(replica, owner).forEach { assertBlocked(it, admitted) }
        harness.base.countWriterTable("app_settings") shouldBe 0L
        harness.base.countWriterTable("domain_audit") shouldBe 0L
        harness.base.countWriterTable("dp_settlement.receipts") shouldBe 0L
    }

    private fun finishPairedRelease(
        harness: TransitionRecoveryHarness,
        replica: TransitionInstance,
        owner: TransitionInstance,
        admitted: WriteAdmissionOutcome.Admitted,
    ) {
        awaitCondition { unresolved(replica).state == "quiesced" }
        val permit = unresolved(replica)
        val quiescedAt = requireNotNull(permit.quiescedAt)
        quiescedAt.isBefore(permit.acquiredAt) shouldBe false
        harness.base.countWriterTable("dp_settlement.receipts") shouldBe 0L
        val fresh = evidence(harness.databaseNow(), replica, admitted)
        val stale = evidence(quiescedAt.minusNanos(1), replica, admitted)
        val ids = setOf(admitted.record.decisionId)
        val permitIds = setOf(permit.permitId)
        replica.assembly.holds.reactivate(DS, fresh, ids) shouldBe ReactivationOutcome.Refused("drain_pending", 1)
        replica.assembly.holds.reactivate(DS, stale.copy(reconciledPermits = permitIds), ids) shouldBe
            ReactivationOutcome.Refused("drain_pending", 1)
        replica.assembly.holds.reactivate(DS, fresh.copy(reconciledPermits = permitIds), ids) shouldBe ReactivationOutcome.Reactivated
        harness.metadataCount("write_hold_permits") shouldBe 0L
        harness.metadataCount("write_restore_holds", "active") shouldBe 0L
        listOf(replica, owner).forEach {
            it.writer.settlement
                .verifyForActivation(DS)
                .isCompatible shouldBe true
            val record = admitted.record
            it.writer.settlement.lookup(record.decisionId, record.commandDigest, DS, Instant.now().plusSeconds(5)) shouldBe
                WriterLookupOutcome.NotFound
        }
    }

    fun sharedDrainBudget(harness: TransitionRecoveryHarness) {
        harness.seedDefaultGrant()
        val controls = WriterFixtureControls()
        harness.instance(writerControls = controls).use { replica ->
            val admissions = List(PERMIT_COUNT) { n -> admit(harness, replica, "drain-$n") }
            admissions.forEach { admitted ->
                replica.writer
                    .executeBlocking(admitted) { conn, record -> harness.base.applySettingsChange(conn, record, "theme", "drain") }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
            }
            val permitIds = seedUnresolvedPermits(harness)
            val probe = admissions.first()
            controls.onLease = ::slowLease
            withinDrainBudget("slow hold") {
                replica.assembly.holds
                    .hold(DS, "slow-drain", SHORT_DRAIN)
                    .shouldBeInstanceOf<RestoreHoldOutcome.Draining>()
                    .unresolvedPermits
                    .map { it.permitId }
                    .toSet() shouldBe permitIds
            }
            withinDrainBudget("slow await") { assertDraining(replica, permitIds) }
            replica.assembly.holds.isHeld(DS) shouldBe true
            assertBlocked(replica, probe)

            controls.onLease = { it }
            SocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).use { reserved ->
                val address = reserved.localAddress as InetSocketAddress
                controls.physicalJdbcUrl = "jdbc:postgresql://127.0.0.1:${address.port}/postgres"
                withinDrainBudget("unavailable await") { assertDraining(replica, permitIds) }
                replica.assembly.holds.isHeld(DS) shouldBe true
                assertBlocked(replica, probe)
            }

            controls.physicalJdbcUrl = null
            replica.assembly.holds.awaitDrain(DS, Duration.ofSeconds(2)) shouldBe HoldDrainStatus.Drained(1L)
            harness.metadataCount("write_hold_permits") shouldBe 0L
            harness.base.countWriterTable("dp_settlement.receipts") shouldBe PERMIT_COUNT.toLong()
        }
    }

    private fun assertDraining(
        replica: TransitionInstance,
        permitIds: Set<UUID>,
    ) {
        val status =
            replica.assembly.holds
                .awaitDrain(DS, SHORT_DRAIN)
                .shouldBeInstanceOf<HoldDrainStatus.Draining>()
        status.unresolvedPermits.map { it.permitId }.toSet() shouldBe permitIds
    }

    private fun seedUnresolvedPermits(harness: TransitionRecoveryHarness): Set<UUID> =
        harness.base.metadataAdminConnection().use { conn ->
            conn
                .prepareStatement(
                    """
                    INSERT INTO public.write_hold_permits (
                        permit_id, datasource_id, decision_id, command_digest, operation_kind,
                        hold_epoch, state, acquired_at, deadline_at, quiesced_at
                    )
                    SELECT gen_random_uuid(), datasource_id, decision_id, command_digest, 'write', 0,
                           CASE WHEN n % 2 = 0 THEN 'quiesced' ELSE 'uncertain' END,
                           now() - interval '2 seconds', now() - interval '1 second',
                           CASE WHEN n % 2 = 0 THEN now() ELSE NULL END
                      FROM (
                        SELECT *, row_number() OVER (ORDER BY decision_id) AS n FROM public.write_admissions WHERE datasource_id = ?
                      ) AS admitted
                    RETURNING permit_id
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setString(1, DS)
                    stmt.executeQuery().use { rs ->
                        buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) }
                    }
                }.also { it.size shouldBe PERMIT_COUNT }
        }

    private fun slowLease(conn: Connection): Connection =
        try {
            Thread.sleep(WRITER_STALL_MS)
            conn
        } catch (_: InterruptedException) {
            conn.close()
            throw SQLException("Fixture checkout was interrupted")
        }

    private fun withinDrainBudget(
        label: String,
        probe: () -> Unit,
    ) {
        val start = System.nanoTime()
        probe()
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        LOG.info("Restore drain ($label) returned in ${elapsed}ms")
        withClue(label) { elapsed shouldBeLessThan MAX_RETURN_MS }
    }

    private fun assertBlocked(
        replica: TransitionInstance,
        admitted: WriteAdmissionOutcome.Admitted,
    ) {
        val record = admitted.record
        val blocked = WriterHoldGate.REASON_RESTORE_HOLD
        val writer = replica.writer.settlement
        val deadline = Instant.now().plusSeconds(5)
        writer.verifyForActivation(DS).compatibility.reason shouldBe blocked
        replica.writer
            .executeBlocking(admitted, operationDeadline = deadline) { _, _ -> error("held writer executed a domain effect") }
            .shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
            .reason shouldBe blocked
        writer.lookup(record.decisionId, record.commandDigest, DS, deadline) shouldBe WriterLookupOutcome.WriterUnavailable(blocked)
        writer.settle(record.decisionId, record.commandDigest, DS, deadline) shouldBe WriterSettlementOutcome.WriterUnavailable(blocked)
    }

    private fun admit(
        harness: TransitionRecoveryHarness,
        owner: TransitionInstance,
        retry: String,
    ): WriteAdmissionOutcome.Admitted {
        owner.spring.store.provisionFences(harness.base.defaultFences().map(harness.base.digests::fenceKey))
        return owner.spring.store
            .admit(harness.base.buildCommand(retryKey = retry))
            .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
    }

    private fun perform(
        harness: TransitionRecoveryHarness,
        owner: TransitionInstance,
        admitted: WriteAdmissionOutcome.Admitted,
        deadline: Instant,
        write: Boolean,
    ): Any =
        if (write) {
            owner.writer.executeBlocking(admitted, operationDeadline = deadline) { conn, record ->
                harness.base.applySettingsChange(conn, record, "theme", "hold-commit")
            }
        } else {
            owner.writer.settlement.settle(admitted.record.decisionId, admitted.record.commandDigest, DS, deadline)
        }

    private fun unresolved(replica: TransitionInstance): UnresolvedHoldPermit =
        replica.assembly.holds
            .drainStatus(DS)
            .shouldBeInstanceOf<HoldDrainStatus.Draining>()
            .unresolvedPermits
            .single()

    private fun evidence(
        now: Instant,
        replica: TransitionInstance,
        admitted: WriteAdmissionOutcome.Admitted,
    ): PairedCheckpointEvidence {
        val ids = setOf(admitted.record.decisionId)
        return PairedCheckpointEvidence(now, now, ids, emptySet(), replica.spring.runtimeFactory.keyPinHex(), reconciledAbsent = ids)
    }

    private fun awaitCondition(checkpoint: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!checkpoint()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for the metadata primary" }
            Thread.sleep(10)
        }
    }

    private class CommitPause(
        point: PausePoint,
    ) {
        val point: PausePoint = point
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var exhaustCommitWaitAt: Instant? = null

        val barrier =
            object : WriterHandoffBarrier {
                override fun afterCommitPermitAcquired(
                    datasourceId: String,
                    decisionId: UUID,
                    operationKind: String,
                ) {
                    if (point == PausePoint.BEFORE_DRIVER) pause()
                    exhaustCommitWaitAt?.let { deadline ->
                        awaitCondition { !Instant.now().isBefore(deadline) }
                    }
                }
            }

        private fun pause() {
            entered.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (true) {
                try {
                    check(release.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS))
                    return
                } catch (_: InterruptedException) {
                    // Model a driver that stays in commit after the caller is interrupted.
                }
            }
        }

        fun wrap(conn: Connection): Connection =
            object : Connection by conn {
                override fun commit() {
                    try {
                        pause()
                        if (point == PausePoint.IN_DRIVER_FAILURE) throw SQLException("Fixture writer commit refused", "08006")
                        conn.commit()
                    } finally {
                        conn.close()
                    }
                }

                override fun abort(executor: Executor) = Unit

                override fun close() {
                    if (entered.count != 0L || release.count == 0L) conn.close()
                }
            }
    }
}
