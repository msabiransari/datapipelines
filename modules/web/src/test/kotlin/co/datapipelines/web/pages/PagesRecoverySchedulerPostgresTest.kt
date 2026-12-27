package co.datapipelines.web.pages

import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.PagesRecoveryReport
import co.datapipelines.application.pages.PagesRecoverySweep
import co.datapipelines.application.pages.WorkspaceSettlement
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix.State
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.config.PagesRecoveryScheduler
import co.datapipelines.web.config.PagesRecoverySchedulingConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * A3 (original line 295): the Web scheduler calls Application's bounded sweep after a writer died at each of its crash
 * points, and the inline fence stands on its own while no sweep runs. A death is an [Error]: the writer resolves its
 * reservation after any exception, so only a process that stops leaves one behind.
 */
class PagesRecoverySchedulerPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val workspace = UUID.randomUUID()
    private var now = 0L
    private lateinit var rig: EnrolledWriterRig
    private lateinit var scheduler: PagesRecoveryScheduler

    @BeforeEach
    fun enroll() {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", workspace, "cr-$workspace") shouldBe 1
        rig = EnrolledWriterRig(root, jdbc, transaction)
        scheduler = PagesRecoveryScheduler(PagesRecoverySweep(rig.rules, transaction, jdbc, AGE, clock = { now }))
    }

    @AfterEach
    fun `no witness read held a metadata transaction`() {
        rig.probe.insideTransaction shouldBe 0
    }

    /** The writer's transactions in order; the reservation is taken between INITIALIZE and WRITE, the settlement after READBACK. */
    enum class Death(
        val left: State,
        val swept: State,
        val outcomes: List<String>,
        val applied: Boolean,
    ) {
        /** Membership is witnessed and its marker is not: no reservation to sweep, and a joined scope is never initialized again. */
        BEFORE_INITIALIZE(State.READY, State.READY, emptyList(), false),
        AFTER_INITIALIZE(State.READY, State.READY, emptyList(), false),
        AFTER_RESERVE(State.PENDING, State.READY, listOf("CANCELLED"), false),
        INSIDE_EFFECT(State.PENDING, State.READY, listOf("CANCELLED"), false),
        AFTER_COMMIT(State.PENDING, State.READY, listOf("COMMITTED"), true),
        BEFORE_SETTLE(State.PENDING, State.READY, listOf("COMMITTED"), true),
        AFTER_SETTLE(State.READY, State.READY, listOf("COMMITTED"), true),
    }

    @ParameterizedTest
    @EnumSource(Death::class)
    fun `the scheduler recovers what a first use left at each crash point and nothing else`(death: Death) {
        shouldThrow<Killed> { first(death) }
        rig.transactions.before = {}
        rig.transactions.after = {}
        rig.state(workspace) shouldBe death.left
        // No sweep has run: admission alone decides, before anything is read or reserved.
        val refusal = if (death.left == State.PENDING) PagesErrorCodes.PAGE_UNAVAILABLE else null
        admission(if (death == Death.BEFORE_INITIALIZE) PagesErrorCodes.PAGE_RECOVERY_HOLD else refusal)

        scheduler.sweep()
        withClue("one sighting never recovers") { rig.state(workspace) shouldBe death.left }
        now += AGE.toNanos()
        scheduler.sweep()
        rig.state(workspace) shouldBe death.swept
        rig.outcomes(workspace) shouldBe death.outcomes
        (name() == "After") shouldBe death.applied
        if (death == Death.BEFORE_INITIALIZE) {
            admission(PagesErrorCodes.PAGE_RECOVERY_HOLD)
            return
        }
        admission(null)
        val settled = rig.committed(workspace)
        settled shouldBe death.outcomes.size.toLong()
        write("Next")
        name() shouldBe "Next"
        rig.committed(workspace) shouldBe settled + 1
    }

    @Test
    fun `with the sweep held back a pending workspace refuses every entry until its own writer finishes`() {
        rig.change(workspace)
        atTheWrite {
            repeat(HELD_BACK) {
                now += AGE.toNanos()
                admission(PagesErrorCodes.PAGE_UNAVAILABLE)
            }
            rig.state(workspace) shouldBe State.PENDING
        }
        write("After")
        name() shouldBe "After"
        rig.outcomes(workspace) shouldBe listOf("COMMITTED", "COMMITTED")
        admission(null)
    }

    @Test
    fun `a paused writer whose reservation the scheduler recovered loses without its effect`() {
        rig.change(workspace)
        atTheWrite {
            scheduler.sweep()
            now += AGE.toNanos()
            scheduler.sweep()
            rig.state(workspace) shouldBe State.READY
        }
        shouldThrow<DatapipelinesException> { write("Late") }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        name() shouldBe "Before"
        rig.outcomes(workspace) shouldBe listOf("COMMITTED", "CANCELLED")
        rig.committed(workspace) shouldBe 2L
        admission(null)
    }

    @Test
    fun `A2a 101-row multi-batch CANCEL and REPLAY sweep bounds all 12 statements while shared jdbc stays unbounded`() {
        val harness = SchedulerTestHarness(root, source, jdbc, transaction)
        harness.seedIdleRows(99)
        val (cancelWs, cancelRes) = harness.seedAndReserve()
        val (replayWs, replayRes) = harness.seedAndReserve()
        harness.commitMetadataWithoutSettle(replayRes)
        val preSweepHead = harness.head()

        val reports = mutableListOf<PagesRecoveryReport>()
        val scheduled = harness.buildScheduler(reports::add)
        scheduled.sweep()
        scheduled.sweep()
        reports.map { it.scanned } shouldBe listOf(100, 1)
        reports.sumOf { it.awaiting } shouldBe 2
        reports.sumOf { it.recovered } shouldBe 0
        reports.clear()
        harness.tap.clear()

        harness.advancePastMinimumAge()
        scheduled.sweep()
        scheduled.sweep()
        reports.map { it.scanned } shouldBe listOf(100, 1)
        reports.sumOf { it.recovered } shouldBe 2
        reports.sumOf { it.deferred } shouldBe 0

        val recorded = harness.tap.executedStatements()
        assertTwelveStatementInventory(recorded)
        assertEffectiveBounds(recorded)

        harness.tap.clear()
        harness.sharedJdbc.jdbcOperations.queryForObject("SELECT 1", Int::class.java) shouldBe 1
        val sharedQuery = harness.tap.executedStatements().single()
        sharedQuery.queryTimeout shouldBe 0
        sharedQuery.networkTimeout shouldBe 0

        val cancelPrefix = harness.observe(cancelWs)
        cancelPrefix.state shouldBe State.READY
        cancelPrefix.deployment shouldNotBe preSweepHead
        checkNotNull(cancelPrefix.markers).metadata.committedSequence shouldBe 1L
        checkNotNull(cancelPrefix.markers).metadata.epoch shouldBe 0L
        harness.receiptStatus(cancelWs, cancelRes.operationId) shouldBe OperationOutcome.CANCELLED.name

        val replayPrefix = harness.observe(replayWs)
        replayPrefix.state shouldBe State.READY
        replayPrefix.deployment shouldNotBe preSweepHead
        checkNotNull(replayPrefix.markers).metadata.committedSequence shouldBe 1L
        checkNotNull(replayPrefix.markers).metadata.epoch shouldBe 1L
        harness.receiptStatus(replayWs, replayRes.operationId) shouldBe OperationOutcome.COMMITTED.name
    }

    @Test
    fun `A2a effective-bound controls detect cleared queryTimeout and cleared networkTimeout on FOR UPDATE`() {
        val clearedQuery = runForUpdateFaultControl(clearQueryTimeout = true, clearNetworkTimeout = false)
        val scan1 = clearedQuery.first { it.sql.contains("ORDER BY workspace_id") }
        val lock1 = clearedQuery.first { it.sql.contains("FOR UPDATE") }
        scan1.queryTimeout shouldBe EXPECTED_QUERY_TIMEOUT
        scan1.networkTimeout shouldBe EXPECTED_NETWORK_TIMEOUT
        lock1.queryTimeout shouldBe 0
        lock1.networkTimeout shouldBe EXPECTED_NETWORK_TIMEOUT
        shouldThrow<AssertionError> { assertEffectiveBounds(clearedQuery) }

        val clearedNetwork = runForUpdateFaultControl(clearQueryTimeout = false, clearNetworkTimeout = true)
        val scan2 = clearedNetwork.first { it.sql.contains("ORDER BY workspace_id") }
        val lock2 = clearedNetwork.first { it.sql.contains("FOR UPDATE") }
        scan2.queryTimeout shouldBe EXPECTED_QUERY_TIMEOUT
        scan2.networkTimeout shouldBe EXPECTED_NETWORK_TIMEOUT
        lock2.queryTimeout shouldBe EXPECTED_QUERY_TIMEOUT
        lock2.networkTimeout shouldBe 0
        shouldThrow<AssertionError> { assertEffectiveBounds(clearedNetwork) }
    }

    @Test
    fun `A2c live Postgres 57014 lock contention cancels locked workspace within bound and recovers sibling`() {
        val harness = SchedulerTestHarness(root, source, jdbc, transaction)
        val firstRes = harness.seedAndReserve()
        val secondRes = harness.seedAndReserve()
        val (wsA, wsB) = harness.scanOrder()
        val opA = if (wsA == firstRes.first) firstRes.second.operationId else secondRes.second.operationId
        val opB = if (wsB == firstRes.first) firstRes.second.operationId else secondRes.second.operationId

        val reports = mutableListOf<PagesRecoveryReport>()
        val scheduled = harness.buildScheduler(reports::add)
        scheduled.sweep()
        reports.single() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)
        reports.clear()
        harness.tap.clear()
        harness.advancePastMinimumAge()

        RecoveryLogCapture(PagesRecoveryScheduler::class.java, PagesRecoverySweep::class.java).use { logs ->
            runWithRowLockHeld(wsA, scheduled) { elapsedMs ->
                elapsedMs shouldBeInRange 4_000L..9_000L
                val lockAttempts = harness.tap.executedStatements().filter { it.sql.contains("FOR UPDATE") }
                val canceled = lockAttempts.firstOrNull { it.sqlState == "57014" }
                withClue("recorded FOR UPDATE statements: $lockAttempts") { canceled shouldNotBe null }
                checkNotNull(canceled).queryTimeout shouldBe EXPECTED_QUERY_TIMEOUT
                canceled.networkTimeout shouldBe EXPECTED_NETWORK_TIMEOUT
                harness.tap.executedStatements().none { it.sqlState == "08006" } shouldBe true

                harness.observe(wsA).state shouldBe State.PENDING
                harness.observe(wsA).pending?.operationId shouldBe opA
                harness.receiptCount(wsA) shouldBe 0
                harness.observe(wsB).state shouldBe State.READY
                checkNotNull(harness.observe(wsB).markers).metadata.committedSequence shouldBe 1L
                harness.receiptCount(wsB) shouldBe 1
                harness.receiptStatus(wsB, opB) shouldBe OperationOutcome.CANCELLED.name

                reports.single() shouldBe PagesRecoveryReport(true, 2, 0, 1, 1)
                logs.messages().any { it.contains("event=pages.recovery.deferred") && it.contains("workspace_id=$wsA") } shouldBe true
                logs.messages().any {
                    it.contains("event=pages.recovery.tick scanned=2 awaiting=0 recovered=1 deferred=1")
                } shouldBe true
            }
        }
        harness.assertStockSchedulerZeroIo()
    }

    private fun runWithRowLockHeld(
        lockedWorkspace: UUID,
        scheduled: PagesRecoveryScheduler,
        verifyWhileLocked: (Long) -> Unit,
    ) {
        val holder = source.connection
        val elapsedMs = AtomicLong(-1L)
        val workerFailure = AtomicReference<Throwable?>(null)
        val worker =
            Thread {
                val start = System.nanoTime()
                try {
                    scheduled.sweep()
                } catch (failure: Throwable) {
                    workerFailure.set(failure)
                } finally {
                    elapsedMs.set(Duration.ofNanos(System.nanoTime() - start).toMillis())
                }
            }
        try {
            holder.autoCommit = false
            holder.prepareStatement("SELECT 1 FROM site_continuity WHERE workspace_id = ? FOR UPDATE").use { stmt ->
                stmt.setObject(1, lockedWorkspace)
                stmt.executeQuery().use { it.next() shouldBe true }
            }
            worker.start()
            worker.join(WORKER_DEADLINE_MILLIS)
            if (worker.isAlive) throw AssertionError("sweep worker did not finish within 25 s deadline")
            workerFailure.get()?.let { throw it }
            verifyWhileLocked(elapsedMs.get())
        } finally {
            runCatching { holder.rollback() }
            runCatching { holder.close() }
            worker.join(WORKER_CLEANUP_JOIN_MILLIS)
        }
    }

    @Test
    fun `A3_1 pre-append SETTLE failure logs deferred-only then re-sights and logs recovered-only`() {
        val harness = SchedulerTestHarness(root, source, jdbc, transaction)
        val (wsA, resA) = harness.seedAndReserve()
        val (_, resB) = harness.seedAndReserve()
        harness.settle(resB)

        val reports = mutableListOf<PagesRecoveryReport>()
        val scheduled = harness.buildScheduler(reports::add)
        RecoveryLogCapture(PagesRecoveryScheduler::class.java, PagesRecoverySweep::class.java).use { logs ->
            scheduled.sweep()
            reports.removeLast() shouldBe PagesRecoveryReport(true, 2, 1, 0, 0)
            logs.messages() shouldHaveSize 0

            harness.failSettleAppendFor = wsA
            harness.advancePastMinimumAge()
            scheduled.sweep()
            harness.receiptCount(wsA) shouldBe 1
            harness.receiptStatus(wsA, resA.operationId) shouldBe OperationOutcome.CANCELLED.name
            harness.metadataMarker(wsA) shouldBe (1L to 0L)
            harness.observe(wsA).state shouldBe State.PENDING
            harness.observe(wsA).pending?.operationId shouldBe resA.operationId
            reports.removeLast() shouldBe PagesRecoveryReport(true, 2, 0, 0, 1)
            logs.messages().any {
                it.contains("event=pages.recovery.deferred workspace_id=$wsA cause=IOException")
            } shouldBe true
            logs.messages().any {
                it.contains("event=pages.recovery.tick scanned=2 awaiting=0 recovered=0 deferred=1")
            } shouldBe true

            logs.clear()
            harness.failSettleAppendFor = null
            harness.advanceSeconds(10)
            scheduled.sweep()
            reports.removeLast() shouldBe PagesRecoveryReport(true, 2, 1, 0, 0)
            logs.messages() shouldHaveSize 0
            harness.observe(wsA).state shouldBe State.PENDING

            logs.clear()
            harness.advancePastMinimumAge()
            scheduled.sweep()
            harness.receiptCount(wsA) shouldBe 1
            harness.observe(wsA).state shouldBe State.READY
            checkNotNull(harness.observe(wsA).markers).metadata.committedSequence shouldBe 1L
            reports.removeLast() shouldBe PagesRecoveryReport(true, 2, 0, 1, 0)
            logs.messages().any {
                it.contains("event=pages.recovery.tick scanned=2 awaiting=0 recovered=1 deferred=0")
            } shouldBe true
            logs.messages().none { it.contains("event=pages.recovery.deferred") } shouldBe true
        }
    }

    @Test
    fun `A3_2 post-append SETTLE readback failure reports deferred then quiet idle and recovers later reservation`() {
        val harness = SchedulerTestHarness(root, source, jdbc, transaction)
        val (wsA, resA1) = harness.seedAndReserve()
        val (wsB, _) = harness.seedAndReserve()
        val reports = mutableListOf<PagesRecoveryReport>()
        val scheduled = harness.buildScheduler(reports::add)

        RecoveryLogCapture(PagesRecoveryScheduler::class.java, PagesRecoverySweep::class.java).use { logs ->
            scheduled.sweep()
            reports.removeLast() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)
            logs.messages() shouldHaveSize 0

            harness.failPostAppendReadbackFor = wsA
            harness.advancePastMinimumAge()
            scheduled.sweep()
            assertSettledWorkspace(harness, wsA, expectedSeq = 1L, expectedReceipts = 1, op = resA1.operationId, expectedSettles = 1)
            harness.observe(wsB).state shouldBe State.READY
            reports.removeLast() shouldBe PagesRecoveryReport(true, 2, 0, 1, 1)
            logs.messages().any { it.contains("event=pages.recovery.deferred workspace_id=$wsA") } shouldBe true
            logs.messages().any { it.contains("event=pages.recovery.tick scanned=2 awaiting=0 recovered=1 deferred=1") } shouldBe true

            logs.clear()
            harness.failPostAppendReadbackFor = null
            harness.failObserveFor = wsA
            harness.advanceSeconds(10)
            scheduled.sweep()
            reports.removeLast() shouldBe PagesRecoveryReport(true, 2, 0, 0, 1)
            logs.messages().any { it.contains("event=pages.recovery.tick scanned=2 awaiting=0 recovered=0 deferred=1") } shouldBe true
            harness.receiptCount(wsA) shouldBe 1
            harness.settleEntryCount(wsA) shouldBe 1

            logs.clear()
            harness.failObserveFor = null
            harness.advanceSeconds(10)
            scheduled.sweep()
            reports.removeLast() shouldBe PagesRecoveryReport(true, 2, 0, 0, 0)
            logs.messages() shouldHaveSize 0
            harness.receiptCount(wsA) shouldBe 1
            harness.settleEntryCount(wsA) shouldBe 1

            val resA2 = harness.reserveExisting(wsA)
            harness.advanceSeconds(10)
            scheduled.sweep()
            reports.removeLast() shouldBe PagesRecoveryReport(true, 2, 1, 0, 0)
            logs.messages() shouldHaveSize 0

            harness.advancePastMinimumAge()
            scheduled.sweep()
            reports.removeLast() shouldBe PagesRecoveryReport(true, 2, 0, 1, 0)
            logs.messages().any { it.contains("event=pages.recovery.tick scanned=2 awaiting=0 recovered=1 deferred=0") } shouldBe true
            logs.messages().none { it.contains("event=pages.recovery.deferred") } shouldBe true
            assertSettledWorkspace(harness, wsA, expectedSeq = 2L, expectedReceipts = 2, op = resA2.operationId, expectedSettles = 2)
        }
    }

    private fun assertSettledWorkspace(
        harness: SchedulerTestHarness,
        ws: UUID,
        expectedSeq: Long,
        expectedReceipts: Int,
        op: UUID,
        expectedSettles: Int,
    ) {
        val prefix = harness.observe(ws)
        prefix.state shouldBe State.READY
        checkNotNull(prefix.markers).metadata.committedSequence shouldBe expectedSeq
        harness.settleEntryCount(ws) shouldBe expectedSettles
        harness.receiptCount(ws) shouldBe expectedReceipts
        harness.receiptStatus(ws, op) shouldBe OperationOutcome.CANCELLED.name
    }

    private fun runForUpdateFaultControl(
        clearQueryTimeout: Boolean,
        clearNetworkTimeout: Boolean,
    ): List<ExecutedStatement> {
        val mutator = ForUpdateTimeoutMutator(source, clearQueryTimeout, clearNetworkTimeout)
        val harness = SchedulerTestHarness(root, mutator, jdbc, transaction)
        harness.seedAndReserve()
        val scheduled = harness.buildScheduler()
        scheduled.sweep()
        harness.tap.clear()
        harness.advancePastMinimumAge()
        scheduled.sweep()
        return harness.tap.executedStatements()
    }

    private fun assertTwelveStatementInventory(recorded: List<ExecutedStatement>) {
        withClue("recorded sweep statements: $recorded") {
            recorded shouldHaveSize 12
            recorded.count { it.sql.contains("ORDER BY workspace_id LIMIT ?") && !it.sql.contains("AND workspace_id > ?") } shouldBe 1
            recorded.count { it.sql.contains("AND workspace_id > ?") } shouldBe 1
            recorded.count { it.sql.contains("FROM site_continuity") && it.sql.contains("FOR UPDATE") } shouldBe 2
            recorded.count { it.sql.contains("SELECT committed_sequence") && !it.sql.contains("FOR UPDATE") } shouldBe 2
            recorded.count { it.sql.contains("FROM site_operations") } shouldBe 4
            recorded.count { it.sql.contains("INSERT INTO site_operations") } shouldBe 1
            recorded.count { it.sql.contains("UPDATE site_continuity") } shouldBe 1
        }
    }

    private fun assertEffectiveBounds(recorded: List<ExecutedStatement>) {
        for (item in recorded) {
            withClue("statement bounds for ${item.sql}: $item") {
                item.queryTimeout shouldBe EXPECTED_QUERY_TIMEOUT
                item.networkTimeout shouldBe EXPECTED_NETWORK_TIMEOUT
                item.sqlState shouldBe null
            }
        }
    }

    /** One first use that stops at [death]. */
    private fun first(death: Death) {
        var opened = 0
        var closed = 0
        val stop = { at: Death -> if (death == at) throw Killed() }
        rig.transactions.before = {
            when (++opened) {
                INITIALIZE -> stop(Death.BEFORE_INITIALIZE)
                WRITE -> stop(Death.AFTER_RESERVE)
            }
        }
        rig.transactions.after = {
            when (++closed) {
                INITIALIZE -> stop(Death.AFTER_INITIALIZE)
                WRITE -> stop(Death.AFTER_COMMIT)
                READBACK -> stop(Death.BEFORE_SETTLE)
            }
        }
        write("After") { stop(Death.INSIDE_EFFECT) }
        opened shouldBe READBACK
        stop(Death.AFTER_SETTLE)
    }

    /** Runs [pause] after the member's reservation and before its write transaction: the preview is the first one. */
    private fun atTheWrite(pause: () -> Unit) {
        var opened = 0
        rig.transactions.before = {
            if (++opened == 2) {
                rig.transactions.before = {}
                pause()
            }
        }
    }

    /** A read, a design write and a platform write all answer [code], and none of them moves the history. */
    private fun admission(code: String?) {
        val head = rig.head()
        val browser = DesignBrowser(jdbc, true, rig.continuity)
        if (code == null) {
            browser.count(workspace)
            return
        }
        val refused = { error("a refused command reached its effect") }
        val entries =
            mapOf<String, () -> Any?>(
                "read" to { browser.count(workspace) },
                "design" to { rig.writer.mutate(address(), {}) { refused() } },
                "lifecycle" to { rig.writer.lifecycle(workspace, "workspace.write.busy") { refused() } },
            )
        for ((entry, run) in entries) {
            withClue(entry) { shouldThrow<DatapipelinesException> { run() }.code shouldBe code }
        }
        rig.head() shouldBe head
    }

    private fun write(
        name: String,
        then: () -> Unit = {},
    ) {
        rig.writer.mutate(address(), {}) {
            jdbc.update("UPDATE workspaces SET display_name = ? WHERE id = ?", name, workspace) shouldBe 1
            then()
        }
    }

    private fun address() = DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID())

    private fun name(): String? = jdbc.queryForObject("SELECT display_name FROM workspaces WHERE id = ?", String::class.java, workspace)

    /** The process stopped here. */
    private class Killed : Error("the writer's process stopped")

    private companion object {
        val AGE: Duration = Duration.ofSeconds(30)
        const val INITIALIZE = 2
        const val WRITE = 3
        const val READBACK = 4
        const val HELD_BACK = 3
        const val EXPECTED_QUERY_TIMEOUT = 5
        const val EXPECTED_NETWORK_TIMEOUT = 10_000
        const val WORKER_DEADLINE_MILLIS = 25_000L
        const val WORKER_CLEANUP_JOIN_MILLIS = 5_000L
    }
}

/** Isolated enrolled installation and witness-fault harness driving [PagesRecoverySchedulingConfiguration.scheduler]. */
private class SchedulerTestHarness(
    root: Path,
    tapTarget: DataSource,
    private val adminJdbc: JdbcTemplate,
    private val adminTransaction: TransactionTemplate,
) {
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val journal = Files.createDirectory(root.resolve("sched-${UUID.randomUUID()}"))
    private val history: DirectoryWitness
    private val directAuthority: WorkspaceAuthority
    private val capabilities =
        PagesCapabilities.decode(
            requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() },
        )
    private val bounds = ReleaseBounds()
    private val txManager: DataSourceTransactionManager
    private var now = 0L
    private var failNextAuthorityReplay = false

    val tap = StatementTap(tapTarget)
    val sharedJdbc = NamedParameterJdbcTemplate(tap)
    val probe = WitnessProbe()
    var failSettleAppendFor: UUID? = null
    var failPostAppendReadbackFor: UUID? = null
    var failObserveFor: UUID? = null

    private val sweepAuthority: WorkspaceAuthority
    private val sweepContinuity: WorkspaceContinuity
    private val baseContinuity: WorkspaceContinuity
    private val baseSettlement: WorkspaceSettlement

    init {
        Files.createFile(journal.resolve("writer.lock"))
        history = DirectoryWitness(journal, identity)
        history.provision(1L, "enrolled".toByteArray())
        directAuthority = WorkspaceAuthority(history)
        txManager = DataSourceTransactionManager(tap)
        sweepAuthority =
            WorkspaceAuthority(
                replay = { visit ->
                    if (failNextAuthorityReplay) {
                        failNextAuthorityReplay = false
                        throw IOException("lost settle readback")
                    }
                    history.replay(visit)
                },
                append = { expected, fence, kind, bytes ->
                    val targetWs = workspaceIdIn(bytes)
                    if (kind == WitnessKind.SETTLE && failSettleAppendFor == targetWs) {
                        throw IOException("witness settle append unavailable")
                    }
                    val head = history.advance(expected, fence, kind, bytes)
                    if (kind == WitnessKind.SETTLE && failPostAppendReadbackFor == targetWs) {
                        failNextAuthorityReplay = true
                    }
                    head
                },
            )
        sweepContinuity =
            WorkspaceContinuity(
                identity.installation,
                probe.around { scope ->
                    if (failObserveFor == scope.workspaceId) throw IOException("witness observe fault")
                    sweepAuthority.observe(scope)
                },
                ::captured,
            )
        baseContinuity = WorkspaceContinuity(identity.installation, directAuthority::observe, ::captured)
        baseSettlement = WorkspaceSettlement(baseContinuity, directAuthority, adminTransaction, adminJdbc)
    }

    fun buildScheduler(onReport: (PagesRecoveryReport) -> Unit = {}): PagesRecoveryScheduler =
        PagesRecoverySchedulingConfiguration.scheduler(
            DesignCompatibility(capabilities, sweepContinuity, sweepAuthority),
            txManager,
            sharedJdbc,
            bounds,
            clock = { now },
            onReport = onReport,
        )

    fun assertStockSchedulerZeroIo() {
        tap.clear()
        probe.reset()
        PagesRecoverySchedulingConfiguration
            .scheduler(DesignCompatibility(capabilities), txManager, sharedJdbc, bounds, clock = { now })
            .sweep()
        tap.executedStatements() shouldHaveSize 0
        probe.reads shouldBe 0
    }

    fun seedIdleRows(count: Int) {
        repeat(count) {
            val id = UUID.randomUUID()
            insertWorkspace(id)
            adminJdbc.update(
                "INSERT INTO site_continuity(workspace_id, installation_id, committed_sequence, metadata_epoch) VALUES (?, ?, 0, 0)",
                id,
                identity.installation,
            ) shouldBe 1
        }
    }

    fun seedAndReserve(): Pair<UUID, WorkspaceReservation> {
        val id = UUID.randomUUID()
        insertWorkspace(id)
        return id to baseSettlement.reserve(baseContinuity.pin(id), UUID.randomUUID()) {}
    }

    fun reserveExisting(workspace: UUID): WorkspaceReservation = baseSettlement.reserve(baseContinuity.pin(workspace), UUID.randomUUID()) {}

    fun settle(reservation: WorkspaceReservation) = baseSettlement.write(reservation, {}) { null }

    fun commitMetadataWithoutSettle(reservation: WorkspaceReservation) {
        adminTransaction.execute {
            adminJdbc.execute(ConnectionCallback { db -> WorkspaceJournal(db).write(reservation) { null } })
        }
    }

    fun advancePastMinimumAge() {
        now += PagesRecoverySchedulingConfiguration.minimumAge(bounds).toNanos()
    }

    fun advanceSeconds(seconds: Long) {
        now += Duration.ofSeconds(seconds).toNanos()
    }

    fun head() = history.read().head

    fun observe(workspace: UUID) = directAuthority.observe(ContinuityScope(identity.installation, workspace))

    fun scanOrder(): List<UUID> =
        adminJdbc
            .queryForList(
                "SELECT workspace_id FROM site_continuity WHERE installation_id = ? ORDER BY workspace_id",
                UUID::class.java,
                identity.installation,
            ).map { checkNotNull(it) }

    fun receiptStatus(
        workspace: UUID,
        operation: UUID,
    ): String? =
        adminJdbc.queryForObject(
            "SELECT status FROM site_operations WHERE workspace_id = ? AND operation_id = ?",
            String::class.java,
            workspace,
            operation,
        )

    fun receiptCount(workspace: UUID): Int =
        checkNotNull(
            adminJdbc.queryForObject(
                "SELECT COUNT(*) FROM site_operations WHERE workspace_id = ?",
                Int::class.java,
                workspace,
            ),
        )

    fun metadataMarker(workspace: UUID): Pair<Long, Long> =
        checkNotNull(
            adminJdbc.queryForObject(
                "SELECT committed_sequence, metadata_epoch FROM site_continuity WHERE workspace_id = ? AND installation_id = ?",
                { rs, _ -> rs.getLong(1) to rs.getLong(2) },
                workspace,
                identity.installation,
            ),
        )

    fun settleEntryCount(workspace: UUID): Int {
        var count = 0
        history.replay { entry ->
            if (entry.kind == WitnessKind.SETTLE && workspaceIdIn(entry.payload) == workspace) count++
        }
        return count
    }

    private fun insertWorkspace(id: UUID) {
        adminJdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", id, "sc-$id") shouldBe 1
    }

    private fun captured(key: ContinuityScope) =
        checkNotNull(
            adminJdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }),
        )

    private fun workspaceIdIn(bytes: ByteArray): UUID? =
        (WitnessCoordinates.document(bytes)["workspace_id"] as? String)?.let(UUID::fromString)
}
