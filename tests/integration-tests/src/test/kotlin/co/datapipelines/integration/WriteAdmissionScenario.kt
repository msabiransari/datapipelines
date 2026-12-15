package co.datapipelines.integration

import co.datapipelines.application.admission.LateCompletionAuditor
import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.SettledWriteTestFixture
import co.datapipelines.application.admission.WriterFixtureControls
import co.datapipelines.application.admission.WriterHandoffBarrier
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private const val DATASOURCE_ID = WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID

/** One seeded grant, provisioned fences and an activated writer, with the assertions every round-2 scenario shares. */
internal class WriteAdmissionScenario(
    contractHarness: WriteAdmissionContractHarness,
    springHarness: WriteAdmissionContractHarness.SpringHarness,
    val writer: SettledWriteTestFixture,
    val controls: WriterFixtureControls,
    val lateAudits: List<UUID>,
) {
    val harness = contractHarness
    val spring = springHarness

    /** How many times a domain operation ran, across every [write]. */
    val callbacks = AtomicInteger(0)

    fun command(retryKey: String): WriteAdmissionCommand = harness.buildCommand(retryKey = retryKey, payloadValue = retryKey)

    fun admit(retryKey: String): WriteAdmissionOutcome.Admitted =
        spring.store.admit(command(retryKey)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

    fun write(
        admitted: WriteAdmissionOutcome.Admitted,
        deadline: Instant = admitted.record.deadlineAt,
        duringOperation: () -> Unit = {},
    ): SettledWriteExecutionOutcome =
        writer.executeBlocking(admitted, operationDeadline = deadline) { conn, record ->
            callbacks.incrementAndGet()
            duringOperation()
            harness.applySettingsChange(conn, record, "key-${record.decisionId}", "applied")
        }

    fun retry(
        admitted: WriteAdmissionOutcome.Admitted,
        deadline: Instant = admitted.record.deadlineAt,
    ): SettledWriteExecutionOutcome = write(harness.retryOf(spring, admitted), deadline)

    fun settle(
        admitted: WriteAdmissionOutcome.Admitted,
        deadline: Instant = admitted.record.deadlineAt,
    ): WriterSettlementOutcome =
        writer.settlement.settle(admitted.record.decisionId, admitted.record.commandDigest, DATASOURCE_ID, deadline)

    fun lookup(
        admitted: WriteAdmissionOutcome.Admitted,
        deadline: Instant = admitted.record.deadlineAt,
    ): WriterLookupOutcome = writer.settlement.lookup(admitted.record.decisionId, admitted.record.commandDigest, DATASOURCE_ID, deadline)

    fun activationStatus(): WriterCompatibilityStatus =
        writer.settlement
            .verifyForActivation(DATASOURCE_ID)
            .compatibility
            .status

    fun metadataState(admitted: WriteAdmissionOutcome.Admitted): WriteAdmissionState? =
        spring.store.findAdmission(admitted.record.decisionId)?.state

    /** The writer holds nothing of [admitted] and metadata still says it is unsettled, read on independent connections. */
    fun assertNothingWritten(admitted: WriteAdmissionOutcome.Admitted) {
        val id = admitted.record.decisionId
        harness.countWriterTable("dp_settlement.receipts", "decision_id = '$id'") shouldBe 0L
        harness.countWriterTable("app_settings", "last_decision_id = '$id'") shouldBe 0L
        harness.countWriterTable("domain_audit", "decision_id = '$id'") shouldBe 0L
        harness.countMetadataTable("write_admissions", "decision_id = '$id' AND state = 'admitted'") shouldBe 1L
    }

    /** The writer holds exactly one effect, one audit and one committed receipt of [admitted]. */
    fun assertWrittenOnce(admitted: WriteAdmissionOutcome.Admitted): UUID {
        val id = admitted.record.decisionId
        harness.countWriterTable("app_settings", "last_decision_id = '$id'") shouldBe 1L
        harness.countWriterTable("domain_audit", "decision_id = '$id'") shouldBe 1L
        val (outcome, receiptRef) = requireNotNull(harness.readWriterReceipt(id))
        outcome shouldBe "committed"
        return requireNotNull(receiptRef)
    }

    /** A fresh write, its replay and a cancellation all work: the writer is usable again. */
    fun assertUsable(label: String) {
        val fresh = admit("$label-write")
        val committed = write(fresh).shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
        val replay = retry(fresh).shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
        replay.replayed.shouldBeTrue()
        replay.receiptRef shouldBe committed.receiptRef
        assertWrittenOnce(fresh) shouldBe committed.receiptRef
        settle(admit("$label-cancel")) shouldBe WriterSettlementOutcome.Cancelled
    }
}

/** Runs [block] against a freshly seeded grant and an activated writer fixture. */
internal fun <T> WriteAdmissionContractHarness.withScenario(
    controls: WriterFixtureControls = WriterFixtureControls(),
    barrier: WriterHandoffBarrier = WriterHandoffBarrier.NOOP,
    authorityUnavailable: AtomicReference<Boolean> = AtomicReference(false),
    activateOnCreate: Boolean = true,
    block: WriteAdmissionScenario.() -> T,
): T {
    resetAllState()
    val fences = defaultFences()
    seedLiveGrant(
        grantId = "grant-1",
        subjectId = "user-1",
        sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
        fenceTargets = fences,
    )
    val lateAudits = mutableListOf<UUID>()
    val auditor = LateCompletionAuditor { id, _, suppressed -> if (suppressed) lateAudits += id }
    return createApplicationContext(authorityUnavailable = authorityUnavailable).use { spring ->
        spring.store.provisionFences(fences.map(digests::fenceKey))
        createWriterFixture(
            spring,
            lateAuditor = auditor,
            controls = controls,
            barrier = barrier,
            activateOnCreate = activateOnCreate,
        ).use { writer -> WriteAdmissionScenario(this, spring, writer, controls, lateAudits).block() }
    }
}

/** The admission as a retry sees it: metadata reread, and marked as already dispatched once. */
internal fun WriteAdmissionContractHarness.retryOf(
    spring: WriteAdmissionContractHarness.SpringHarness,
    admitted: WriteAdmissionOutcome.Admitted,
): WriteAdmissionOutcome.Admitted =
    WriteAdmissionOutcome.Admitted(requireNotNull(spring.store.findAdmission(admitted.record.decisionId)), replayed = true)

/** Operator recovery after a reinstall: forget the old pin and activate against what is installed now. */
internal fun WriteAdmissionContractHarness.reactivate(writer: SettledWriteTestFixture) {
    writer.settlement.clearVerifiedCache(DATASOURCE_ID)
    writer.settlement
        .verifyForActivation(DATASOURCE_ID)
        .isCompatible
        .shouldBeTrue()
}

/** Runs [block] and requires it to return within [limitMs]. */
internal fun <T> returnsWithin(
    limitMs: Long,
    block: () -> T,
): T {
    val started = System.nanoTime()
    return block().also { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan limitMs }
}

/** Waits like a driver inside a system call: an interrupt does not end it. */
internal fun awaitIgnoringInterrupts(latch: CountDownLatch) {
    val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(LATCH_LIMIT_SECONDS)
    while (latch.count > 0) {
        check(System.nanoTime() < limit) { "latch was never released" }
        try {
            latch.await(LATCH_LIMIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            continue
        }
    }
}

private const val LATCH_LIMIT_SECONDS = 20L
