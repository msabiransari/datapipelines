package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.SettledWriteTestFixture
import co.datapipelines.application.admission.WriterHandoffBarrier
import co.datapipelines.application.admission.WriterHoldGate
import co.datapipelines.application.transition.HoldDrainStatus
import co.datapipelines.application.transition.PairedCheckpointEvidence
import co.datapipelines.application.transition.ReactivationOutcome
import co.datapipelines.application.transition.RestoreHoldListener
import co.datapipelines.application.transition.RestoreHoldOutcome
import co.datapipelines.application.transition.WriteRecoveryLimits
import co.datapipelines.application.transition.WriteRestoreHolds
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Round-4 live two-database proofs for D1 (writer-boundary restore holds & quiescence) and D2 (target-scope auth). */
internal object WriteRecoveryRound4Scenarios {
    private const val DS1 = WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID
    private const val DS2 = TransitionRecoveryHarness.ALT_DATASOURCE_ID

    /**
     * D1.4(1), (5), (6): Immediate cross-replica hold enforcement before `tick()`, unrelated `ds-2` isolation on
     * `altWriterContainer`, failed/superseded reactivation keeping both instances closed, and valid paired release.
     */
    fun twoReplicaEnforcementFailedReactivationAndIsolation(harness: TransitionRecoveryHarness) {
        harness.reset()
        harness.seedDefaultGrant()
        val verifyGate = AtomicBoolean(true)
        val onVerifyHook = AtomicReference<() -> Unit>({})
        harness.instance(holdListener = { hookedListener(it, verifyGate, onVerifyHook) }).use { inst1 ->
            harness.instance(holdListener = WriteRecoveryLiveScenarios::registrationOf).use { inst2 ->
                runTwoReplicaHoldFlow(harness, inst1, inst2, verifyGate, onVerifyHook)
            }
        }
    }

    private fun runTwoReplicaHoldFlow(
        harness: TransitionRecoveryHarness,
        inst1: TransitionInstance,
        inst2: TransitionInstance,
        verifyGate: AtomicBoolean,
        onVerifyHook: AtomicReference<() -> Unit>,
    ) {
        val fences = harness.base.defaultFences().map(harness.base.digests::fenceKey)
        inst2.spring.store.provisionFences(fences)
        val fresh = admitDefault(harness, inst2, "r4-fresh")
        val replay = admitDefault(harness, inst2, "r4-replay")
        inst1.transitions.begin(harness.logout("r4-logout"), harness.browser()).shouldBeInstanceOf<TransitionOutcome.Pending>()

        inst1.assembly.holds.hold(DS1, "restore") shouldBe RestoreHoldOutcome.Drained(DS1, 1L)
        assertReplicaBlockedBeforeTick(harness, inst2, fresh, replay)
        assertAltDatasourceWorks(harness, inst2, "alt-write-1", "alt")

        val known = setOf(fresh.record.decisionId, replay.record.decisionId)
        assertFailedAndSupersededReactivationStayClosed(harness, inst1, inst2, known, verifyGate, onVerifyHook)
        assertValidReleaseRestoresBothReplicas(harness, inst1, inst2, known)
    }

    private fun assertReplicaBlockedBeforeTick(
        harness: TransitionRecoveryHarness,
        inst2: TransitionInstance,
        fresh: WriteAdmissionOutcome.Admitted,
        replay: WriteAdmissionOutcome.Admitted,
    ) {
        val actReport = inst2.writer.settlement.verifyForActivation(DS1)
        actReport.compatibility.status shouldBe WriterCompatibilityStatus.UNAVAILABLE
        actReport.compatibility.reason shouldBe WriterHoldGate.REASON_RESTORE_HOLD
        inst2.writer
            .executeBlocking(fresh) { conn, rec -> harness.base.applySettingsChange(conn, rec, "theme", "blocked") }
            .shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
            .reason shouldBe WriterHoldGate.REASON_RESTORE_HOLD
        inst2.writer
            .executeBlocking(replay.copy(replayed = true)) { _, _ -> error("replay never executes op") }
            .shouldBeInstanceOf<SettledWriteExecutionOutcome.OutcomeUnknown>()
            .reason shouldBe WriterHoldGate.REASON_RESTORE_HOLD
        harness.base.countWriterTable("app_settings") shouldBe 0L
        harness.base.countWriterTable("domain_audit") shouldBe 0L
        harness.base.countWriterTable("dp_settlement.receipts") shouldBe 0L
        inst2.record(replay.record.decisionId)?.state shouldBe WriteAdmissionState.ADMITTED
        inst2.runtime.tick().let {
            it.cancelled shouldBe 0
            (it.deferred >= 1) shouldBe true
        }
    }

    private fun assertAltDatasourceWorks(
        harness: TransitionRecoveryHarness,
        inst: TransitionInstance,
        retryKey: String,
        settingKey: String,
    ) {
        harness.createAltWriter(inst, DS2).use { alt ->
            val altSid = UUID.randomUUID()
            val grantId = "grant-$retryKey"
            val altFences = harness.base.defaultFences(sessionId = altSid, grantId = grantId)
            harness.base.seedLiveGrant(grantId = grantId, subjectId = "user-1", sessionId = altSid, fenceTargets = altFences)
            inst.spring.store.provisionFences(altFences.map(harness.base.digests::fenceKey))
            val altAdmitted =
                inst.spring.store
                    .admit(
                        harness.base
                            .buildCommand(retryKey = retryKey, grantId = grantId, sessionId = altSid, fenceTargets = altFences)
                            .let { cmd -> cmd.copy(authority = cmd.authority.copy(datasourceId = DS2)) },
                    ).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            alt
                .executeBlocking(altAdmitted) { conn, rec -> harness.base.applySettingsChange(conn, rec, settingKey, "ok") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
            harness.countAltWriterTable("app_settings", "setting_key = '$settingKey'") shouldBe 1L
            harness.countAltWriterTable("dp_settlement.receipts", "decision_id = '${altAdmitted.record.decisionId}'") shouldBe 1L
        }
    }

    private fun assertFailedAndSupersededReactivationStayClosed(
        harness: TransitionRecoveryHarness,
        inst1: TransitionInstance,
        inst2: TransitionInstance,
        known: Set<UUID>,
        verifyGate: AtomicBoolean,
        onVerifyHook: AtomicReference<() -> Unit>,
    ) {
        val now = harness.databaseNow()
        val pin = inst1.spring.runtimeFactory.keyPinHex()
        val valid = PairedCheckpointEvidence(now, now, known, emptySet(), pin, reconciledAbsent = known)
        verifyGate.set(false)
        onVerifyHook.set {
            assertLookupBlocked(inst1)
            assertLookupBlocked(inst2)
        }
        inst1.assembly.holds.reactivate(DS1, valid, known) shouldBe
            ReactivationOutcome.Refused(WriteRestoreHolds.REASON_VERIFICATION_FAILED)
        verifyGate.set(true)
        onVerifyHook.set {
            inst2.assembly.holds.hold(DS1, "restored again") shouldBe RestoreHoldOutcome.Drained(DS1, 2L)
        }
        inst1.assembly.holds.reactivate(DS1, valid, known) shouldBe
            ReactivationOutcome.Refused(WriteRestoreHolds.REASON_HOLD_CHANGED)
        onVerifyHook.set {}
        assertLookupBlocked(inst1)
        harness.base.countWriterTable("app_settings") shouldBe 0L
        harness.base.countWriterTable("dp_settlement.receipts") shouldBe 0L
    }

    private fun assertValidReleaseRestoresBothReplicas(
        harness: TransitionRecoveryHarness,
        inst1: TransitionInstance,
        inst2: TransitionInstance,
        known: Set<UUID>,
    ) {
        val releaseTime = harness.databaseNow()
        val pin = inst1.spring.runtimeFactory.keyPinHex()
        val evidence = PairedCheckpointEvidence(releaseTime, releaseTime, known, emptySet(), pin, reconciledAbsent = known)
        inst1.assembly.holds.reactivate(DS1, evidence, known) shouldBe ReactivationOutcome.Reactivated
        harness.expediteAll()
        inst2.runtime.tick().cancelled shouldBe 2
        val postSid = UUID.randomUUID()
        val postFences = harness.base.defaultFences(sessionId = postSid)
        harness.base.seedLiveGrant(grantId = "grant-post", subjectId = "user-1", sessionId = postSid, fenceTargets = postFences)
        inst2.spring.store.provisionFences(postFences.map(harness.base.digests::fenceKey))
        val postAdmitted =
            inst2.spring.store
                .admit(
                    harness.base.buildCommand(
                        retryKey = "post-release",
                        grantId = "grant-post",
                        sessionId = postSid,
                        fenceTargets = postFences,
                    ),
                ).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        inst2.writer
            .executeBlocking(postAdmitted) { conn, rec -> harness.base.applySettingsChange(conn, rec, "theme", "restored") }
            .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
        harness.base.countWriterTable("app_settings", "setting_value = 'restored'") shouldBe 1L
    }

    /** D1.4(2): Stage-1 in-flight fresh write and cancellation roll back cleanly at `enterCommitWindow` when hold wins. */
    fun stage1PrePermitRollbackOnWriteAndCancel(harness: TransitionRecoveryHarness) {
        harness.reset()
        harness.seedDefaultGrant()
        val writePaused = CountDownLatch(1)
        val writeRelease = CountDownLatch(1)
        val cancelPaused = CountDownLatch(1)
        val cancelRelease = CountDownLatch(1)
        val armedWrite = AtomicBoolean(true)
        val armedCancel = AtomicBoolean(false)
        val barrier = stage1Barrier(armedWrite, writePaused, writeRelease, armedCancel, cancelPaused, cancelRelease)
        val pool = Executors.newFixedThreadPool(2)
        try {
            harness.instance(holdListener = WriteRecoveryLiveScenarios::registrationOf).use { inst1 ->
                harness.instance(holdListener = WriteRecoveryLiveScenarios::registrationOf, barrier = barrier).use { inst2 ->
                    inst2.spring.store.provisionFences(harness.base.defaultFences().map(harness.base.digests::fenceKey))
                    val fresh = admitDefault(harness, inst2, "s1-write")
                    val writeFuture = pool.submit(Callable { runStage2Operation(harness, inst2, fresh, WriterHoldGate.OP_WRITE) })
                    check(writePaused.await(10, TimeUnit.SECONDS))
                    inst1.assembly.holds.hold(DS1, "restore-s1-write") shouldBe RestoreHoldOutcome.Drained(DS1, 1L)
                    writeRelease.countDown()
                    writeFuture.get(15, TimeUnit.SECONDS).shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>().reason shouldBe
                        WriterHoldGate.REASON_RESTORE_HOLD
                    harness.base.countWriterTable("app_settings") shouldBe 0L
                    harness.base.countWriterTable("dp_settlement.receipts") shouldBe 0L

                    releaseHoldForDecision(harness, inst1, fresh.record.decisionId)
                    armedCancel.set(true)
                    val cancelFuture = pool.submit(Callable { runStage2Operation(harness, inst2, fresh, WriterHoldGate.OP_CANCEL) })
                    check(cancelPaused.await(10, TimeUnit.SECONDS))
                    inst1.assembly.holds.hold(DS1, "restore-s1-cancel") shouldBe RestoreHoldOutcome.Drained(DS1, 2L)
                    cancelRelease.countDown()
                    cancelFuture.get(15, TimeUnit.SECONDS).shouldBeInstanceOf<WriterSettlementOutcome.WriterUnavailable>().reason shouldBe
                        WriterHoldGate.REASON_RESTORE_HOLD
                    harness.base.countWriterTable("dp_settlement.receipts") shouldBe 0L
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** D1.4(3): Stage-2 post-permit pause, expiry, second hold, pending-drain refusal, and confirmed drain (write & cancel). */
    fun stage2PostPermitPauseExpirySecondHoldAndDrain(harness: TransitionRecoveryHarness) {
        listOf(WriterHoldGate.OP_WRITE, WriterHoldGate.OP_CANCEL).forEach { opKind ->
            runStage2PauseCase(harness, opKind)
        }
    }

    private fun runStage2PauseCase(
        harness: TransitionRecoveryHarness,
        opKind: String,
    ) {
        harness.reset()
        harness.seedDefaultGrant()
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val barrier =
            object : WriterHandoffBarrier {
                override fun afterCommitPermitAcquired(
                    datasourceId: String,
                    decisionId: UUID,
                    operationKind: String,
                ) {
                    if (datasourceId == DS1 && operationKind == opKind) {
                        paused.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
            }
        val shortLimits = WriteRecoveryLimits(commitPermitWindow = Duration.ofMillis(200))
        val pool = Executors.newFixedThreadPool(2)
        try {
            harness.instance(holdListener = WriteRecoveryLiveScenarios::registrationOf).use { inst1 ->
                harness
                    .instance(holdListener = WriteRecoveryLiveScenarios::registrationOf, limits = shortLimits, barrier = barrier)
                    .use { inst2 ->
                        inst2.spring.store.provisionFences(harness.base.defaultFences().map(harness.base.digests::fenceKey))
                        val admitted = admitDefault(harness, inst2, "s2-$opKind")
                        val opFuture = pool.submit(Callable { runStage2Operation(harness, inst2, admitted, opKind) })
                        check(paused.await(10, TimeUnit.SECONDS))
                        verifyDrainingAndExpiry(harness, inst1, inst2, admitted.record.decisionId, opKind)
                        release.countDown()
                        opFuture.get(15, TimeUnit.SECONDS)
                        inst1.assembly.holds.awaitDrain(DS1) shouldBe HoldDrainStatus.Drained(2L)
                        harness.metadataCount("write_hold_permits") shouldBe 0L
                    }
            }
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    private fun runStage2Operation(
        harness: TransitionRecoveryHarness,
        inst2: TransitionInstance,
        admitted: WriteAdmissionOutcome.Admitted,
        opKind: String,
    ): Any =
        if (opKind == WriterHoldGate.OP_WRITE) {
            inst2.writer.executeBlocking(admitted, operationDeadline = Instant.now().plusSeconds(20)) { conn, rec ->
                harness.base.applySettingsChange(conn, rec, "theme", "s2-committed")
            }
        } else {
            inst2.writer.settlement.settle(admitted.record.decisionId, admitted.record.commandDigest, DS1, Instant.now().plusSeconds(20))
        }

    private fun verifyDrainingAndExpiry(
        harness: TransitionRecoveryHarness,
        inst1: TransitionInstance,
        inst2: TransitionInstance,
        decisionId: UUID,
        opKind: String,
    ) {
        val draining =
            inst1.assembly.holds
                .hold(DS1, "restore-s2-$opKind", drainTimeout = Duration.ofMillis(100))
                .shouldBeInstanceOf<RestoreHoldOutcome.Draining>()
        draining.holdEpoch shouldBe 1L
        draining.unresolvedPermits shouldHaveSize 1
        val permit = draining.unresolvedPermits.single()
        permit.decisionId shouldBe decisionId
        permit.operationKind shouldBe opKind

        inst2.writer.settlement
            .verifyForActivation(DS1)
            .compatibility.reason shouldBe WriterHoldGate.REASON_RESTORE_HOLD
        inst1.writer.settlement
            .verifyForActivation(DS1)
            .compatibility.reason shouldBe WriterHoldGate.REASON_RESTORE_HOLD
        if (opKind == WriterHoldGate.OP_WRITE) assertAltDatasourceWorks(harness, inst2, "alt-during-draining", "alt-drain")

        awaitPrimaryPast(harness, permit.deadlineAt)
        val afterExpiry =
            inst1.assembly.holds
                .drainStatus(DS1)
                .shouldBeInstanceOf<HoldDrainStatus.Draining>()
        afterExpiry.unresolvedPermits.map { it.permitId } shouldBe listOf(permit.permitId)

        val pin = inst1.spring.runtimeFactory.keyPinHex()
        val ck = harness.databaseNow()
        val ids = setOf(decisionId)
        val baseEvidence = PairedCheckpointEvidence(ck, ck, ids, emptySet(), pin, reconciledAbsent = ids)
        inst1.assembly.holds.reactivate(DS1, baseEvidence, ids) shouldBe
            ReactivationOutcome.Refused(WriteRestoreHolds.REASON_DRAIN_PENDING, 1)
        inst2.assembly.holds.reactivate(DS1, baseEvidence.copy(reconciledPermits = setOf(permit.permitId)), ids) shouldBe
            ReactivationOutcome.Refused(WriteRestoreHolds.REASON_DRAIN_PENDING, 1)

        val secondHold =
            inst1.assembly.holds
                .hold(DS1, "restored again", drainTimeout = Duration.ofMillis(100))
                .shouldBeInstanceOf<RestoreHoldOutcome.Draining>()
        secondHold.holdEpoch shouldBe 2L
        secondHold.unresolvedPermits.map { it.permitId } shouldBe listOf(permit.permitId)
    }

    /** D1.4(3) lost-ack branches: committed-on-writer resolves to Drained; aborted/absent-on-writer requires reconciledPermits. */
    fun lostAckCommittedResolvesAndAbsentRequiresReconciledPermits(harness: TransitionRecoveryHarness) {
        lostAckCommittedResolves(harness)
        lostAckAbortedRequiresReconciledPermits(harness)
    }

    private fun lostAckCommittedResolves(harness: TransitionRecoveryHarness) {
        harness.reset()
        harness.seedDefaultGrant()
        harness.instance(holdListener = WriteRecoveryLiveScenarios::registrationOf).use { inst1 ->
            harness.instance(holdListener = WriteRecoveryLiveScenarios::registrationOf, loseCommitAck = true).use { inst2 ->
                inst2.spring.store.provisionFences(harness.base.defaultFences().map(harness.base.digests::fenceKey))
                val admitted = admitDefault(harness, inst2, "lost-ack-committed")
                val decisionId = admitted.record.decisionId
                inst2.writer
                    .executeBlocking(admitted) { conn, rec -> harness.base.applySettingsChange(conn, rec, "theme", "committed-lost-ack") }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.OutcomeUnknown>()
                harness.metadataCount(
                    "write_hold_permits",
                    "decision_id = '$decisionId' AND state = 'quiesced' AND quiesced_at IS NOT NULL",
                ) shouldBe 1L
                harness.base.readWriterReceipt(decisionId)?.first shouldBe "committed"

                inst1.assembly.holds.hold(DS1, "restore-lost-ack") shouldBe RestoreHoldOutcome.Drained(DS1, 1L)
                harness.metadataCount("write_hold_permits") shouldBe 0L
                inst1.record(decisionId)?.state shouldBe WriteAdmissionState.ADMITTED
            }
        }
    }

    private fun lostAckAbortedRequiresReconciledPermits(harness: TransitionRecoveryHarness) {
        harness.reset()
        harness.seedDefaultGrant()
        val abortBarrier =
            object : WriterHandoffBarrier {
                override fun afterCommitPermitAcquired(
                    datasourceId: String,
                    decisionId: UUID,
                    operationKind: String,
                ) {
                    if (datasourceId == DS1 && operationKind == WriterHoldGate.OP_CANCEL) terminateIdleWriterBackends(harness)
                }
            }
        harness.instance(holdListener = WriteRecoveryLiveScenarios::registrationOf).use { inst1 ->
            harness.instance(holdListener = WriteRecoveryLiveScenarios::registrationOf, barrier = abortBarrier).use { inst2 ->
                inst2.spring.store.provisionFences(harness.base.defaultFences().map(harness.base.digests::fenceKey))
                val admitted = admitDefault(harness, inst2, "lost-ack-aborted")
                val decisionId = admitted.record.decisionId
                inst2.writer.settlement
                    .settle(decisionId, admitted.record.commandDigest, DS1, Instant.now().plusSeconds(10))
                    .shouldBeInstanceOf<WriterSettlementOutcome.WriterUnavailable>()
                harness.base.readWriterReceipt(decisionId) shouldBe null
                harness.metadataCount(
                    "write_hold_permits",
                    "decision_id = '$decisionId' AND state = 'quiesced' AND quiesced_at IS NOT NULL",
                ) shouldBe 1L

                val draining =
                    inst1.assembly.holds
                        .hold(DS1, "restore-aborted", drainTimeout = Duration.ofMillis(100))
                        .shouldBeInstanceOf<RestoreHoldOutcome.Draining>()
                val permit = draining.unresolvedPermits.single()
                inst1.assembly.holds
                    .awaitDrain(DS1, Duration.ofMillis(100))
                    .shouldBeInstanceOf<HoldDrainStatus.Draining>()

                val pin = inst1.spring.runtimeFactory.keyPinHex()
                val ck = harness.databaseNow()
                val ids = setOf(decisionId)
                val withoutPermit = PairedCheckpointEvidence(ck, ck, ids, emptySet(), pin, reconciledAbsent = ids)
                inst1.assembly.holds.reactivate(DS1, withoutPermit, ids) shouldBe
                    ReactivationOutcome.Refused(WriteRestoreHolds.REASON_DRAIN_PENDING, 1)
                inst1.assembly.holds.reactivate(DS1, withoutPermit.copy(reconciledPermits = setOf(permit.permitId)), ids) shouldBe
                    ReactivationOutcome.Reactivated
                harness.metadataCount("write_hold_permits") shouldBe 0L
            }
        }
    }

    private fun hookedListener(
        writer: SettledWriteTestFixture,
        verifyGate: AtomicBoolean,
        onVerifyHook: AtomicReference<() -> Unit>,
    ): RestoreHoldListener =
        object : RestoreHoldListener {
            override fun onHold(datasourceId: String) = writer.settlement.markRestoreHeld(datasourceId)

            override fun verifyWriter(datasourceId: String): Boolean {
                val compatible = writer.settlement.verifyForHoldRelease(datasourceId).isCompatible
                onVerifyHook.get().invoke()
                return compatible && verifyGate.get()
            }

            override fun onReleased(
                datasourceId: String,
                holdEpoch: Long,
            ) = writer.settlement.releaseRestoreHold(datasourceId, holdEpoch)
        }

    private fun stage1Barrier(
        armedWrite: AtomicBoolean,
        writePaused: CountDownLatch,
        writeRelease: CountDownLatch,
        armedCancel: AtomicBoolean,
        cancelPaused: CountDownLatch,
        cancelRelease: CountDownLatch,
    ): WriterHandoffBarrier =
        object : WriterHandoffBarrier {
            override fun beforeClaim(decisionId: UUID) {
                if (armedWrite.compareAndSet(true, false)) {
                    writePaused.countDown()
                    check(writeRelease.await(15, TimeUnit.SECONDS))
                }
            }

            override fun afterVerification(datasourceId: String) {
                if (armedCancel.compareAndSet(true, false)) {
                    cancelPaused.countDown()
                    check(cancelRelease.await(15, TimeUnit.SECONDS))
                }
            }
        }

    private fun admitDefault(
        harness: TransitionRecoveryHarness,
        inst: TransitionInstance,
        retryKey: String,
    ): WriteAdmissionOutcome.Admitted =
        inst.spring.store
            .admit(harness.base.buildCommand(retryKey = retryKey))
            .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

    private fun assertLookupBlocked(inst: TransitionInstance) {
        inst.writer.settlement
            .lookup(UUID.randomUUID(), Digest32.of(ByteArray(32) { 1 }), DS1, Instant.now().plusSeconds(5))
            .shouldBeInstanceOf<WriterLookupOutcome.WriterUnavailable>()
    }

    private fun releaseHoldForDecision(
        harness: TransitionRecoveryHarness,
        inst: TransitionInstance,
        decisionId: UUID,
    ) {
        val known = setOf(decisionId)
        val now = harness.databaseNow()
        val pin = inst.spring.runtimeFactory.keyPinHex()
        inst.assembly.holds.reactivate(
            DS1,
            PairedCheckpointEvidence(now, now, known, emptySet(), pin, reconciledAbsent = known),
            known,
        ) shouldBe ReactivationOutcome.Reactivated
    }

    private fun terminateIdleWriterBackends(harness: TransitionRecoveryHarness) {
        harness.base.writerAdminConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt
                    .executeQuery(
                        "SELECT count(pg_catalog.pg_terminate_backend(pid)) FROM pg_catalog.pg_stat_activity " +
                            "WHERE datname = pg_catalog.current_database() AND usename = '" +
                            WriteAdmissionContractHarness.WRITER_RUNTIME_USER +
                            "' AND state = 'idle in transaction'",
                    ).close()
            }
        }
    }

    private fun awaitPrimaryPast(
        harness: TransitionRecoveryHarness,
        instant: Instant,
    ) {
        while (!harness.databaseNow().isAfter(instant)) Thread.sleep(10)
    }
}
