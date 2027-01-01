package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.ServingAdmission
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import java.util.UUID

/**
 * A3 recovery sweep: a reservation left pending by a writer is recovered only on the second consecutive sighting of the
 * same pending head; a writer that settles between ticks is never cancelled; the late writer of a recovered reservation
 * loses; a held workspace and a stock installation are untouched; the bounded batch reaches every joined workspace.
 */
class PagesRecoverySweepPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val workspaces = List(3) { UUID.randomUUID() }.sorted()
    private lateinit var history: DirectoryWitness
    private lateinit var peer: WorkspaceAuthority
    private lateinit var continuity: WorkspaceContinuity
    private lateinit var settlement: WorkspaceSettlement
    private lateinit var rules: DesignCompatibility

    @BeforeEach
    fun enroll() {
        for (id in workspaces) {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", id, "sw-$id") shouldBe 1
        }
        val journal = Files.createDirectory(root.resolve("journal"))
        Files.createFile(journal.resolve("writer.lock"))
        history = DirectoryWitness(journal, identity)
        history.provision(1L, "enrolled".toByteArray())
        peer = WorkspaceAuthority(history)
        continuity =
            WorkspaceContinuity(
                identity.installation,
                peer::observe,
                { key ->
                    val snapshot = ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }
                    checkNotNull(jdbc.execute(snapshot))
                },
            )
        rules = DesignCompatibility(PagesCapabilities.decode(build), continuity, peer)
        settlement = WorkspaceSettlement(continuity, peer, transaction, jdbc)
    }

    @Test
    fun `an abandoned reservation is recovered on its second sighting and its late writer loses`() {
        var now = 0L
        val sweep = PagesRecoverySweep(rules, transaction, jdbc, Duration.ofSeconds(10), clock = { now })
        val (abandoned, live, held) = workspaces
        val left = reserve(abandoned)
        val running = reserve(live)
        settle(reserve(held))
        val closed = peer.close(peer.observe(scope(held)))

        val first = sweep.tick()
        first shouldBe PagesRecoveryReport(active = true, scanned = 3, awaiting = 2, recovered = 0, deferred = 0)
        state(abandoned) shouldBe WorkspacePrefix.State.PENDING
        settle(running).outcome shouldBe OperationOutcome.COMMITTED
        now += Duration.ofSeconds(9).toNanos()
        sweep.tick() shouldBe first.copy(awaiting = 1)
        state(abandoned) shouldBe WorkspacePrefix.State.PENDING
        now += Duration.ofSeconds(1).toNanos()

        val second = sweep.tick()
        second shouldBe PagesRecoveryReport(active = true, scanned = 3, awaiting = 0, recovered = 1, deferred = 0)
        state(abandoned) shouldBe WorkspacePrefix.State.READY
        peer
            .ready(scope(abandoned))
            .markers.metadata.committedSequence shouldBe 1L
        receipt(abandoned, left.operationId) shouldBe OperationOutcome.CANCELLED.name
        val late = shouldThrow<DatapipelinesException> { settlement.write(left, {}) { error("late effect") } }
        late.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        peer
            .ready(scope(live))
            .markers.metadata.committedSequence shouldBe 1L
        receipt(live, running.operationId) shouldBe OperationOutcome.COMMITTED.name
        state(held) shouldBe WorkspacePrefix.State.HELD
        history.read().head shouldBe peer.observe(scope(abandoned)).deployment
        (closed.deployment == history.read().head) shouldBe false
    }

    @Test
    fun `a bounded batch reaches every joined workspace and a stock installation reads nothing`() {
        val stock = DesignCompatibility(PagesCapabilities.decode(build))
        PagesRecoverySweep(stock, transaction, jdbc, Duration.ZERO).tick().active shouldBe false
        var now = 0L
        val sweep = PagesRecoverySweep(rules, transaction, jdbc, Duration.ZERO, batch = 2, clock = { now++ })
        workspaces.forEach { reserve(it) }
        val sightings = List(4) { sweep.tick() }
        sightings.map { it.scanned } shouldBe listOf(2, 1, 2, 1)
        sightings.sumOf { it.recovered } shouldBe 3
        workspaces.forEach { state(it) shouldBe WorkspacePrefix.State.READY }
    }

    @Test
    fun `a workspace whose history fails defers alone and the rest of the batch is recovered`() {
        val (before, broken, after) = workspaces
        workspaces.forEach { reserve(it) }
        val failing =
            WorkspaceContinuity(
                identity.installation,
                { key -> if (key.workspaceId == broken) error("unreadable history") else peer.observe(key) },
                { key ->
                    val snapshot = ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }
                    checkNotNull(jdbc.execute(snapshot))
                },
            )
        var now = 0L
        val sweep =
            PagesRecoverySweep(
                DesignCompatibility(PagesCapabilities.decode(build), failing, peer),
                transaction,
                jdbc,
                Duration.ZERO,
                clock = { now++ },
            )
        sweep.tick() shouldBe PagesRecoveryReport(active = true, scanned = 3, awaiting = 2, recovered = 0, deferred = 1)
        sweep.tick() shouldBe PagesRecoveryReport(active = true, scanned = 3, awaiting = 0, recovered = 2, deferred = 1)
        state(before) shouldBe WorkspacePrefix.State.READY
        state(after) shouldBe WorkspacePrefix.State.READY
        state(broken) shouldBe WorkspacePrefix.State.PENDING
    }

    @Test
    fun `a workspace whose observe throws checked IOException defers alone and siblings recover`() {
        assertCheckedObserveFaultIsolated { throw IOException("unreadable journal") }
    }

    @Test
    fun `a workspace whose observe throws checked SQLException defers alone and siblings recover`() {
        assertCheckedObserveFaultIsolated { throw SQLException("witness connection lost") }
    }

    private fun assertCheckedObserveFaultIsolated(fault: () -> Nothing) {
        workspaces.forEach { reserve(it) }
        val ordered = scanOrder()
        val (before, broken, after) = ordered
        val failing =
            WorkspaceContinuity(
                identity.installation,
                { key -> if (key.workspaceId == broken) fault() else peer.observe(key) },
                { key ->
                    val snapshot = ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }
                    checkNotNull(jdbc.execute(snapshot))
                },
            )
        var now = 0L
        val sweep =
            PagesRecoverySweep(
                DesignCompatibility(PagesCapabilities.decode(build), failing, peer),
                transaction,
                jdbc,
                Duration.ZERO,
                clock = { now++ },
            )
        sweep.tick() shouldBe PagesRecoveryReport(active = true, scanned = 3, awaiting = 2, recovered = 0, deferred = 1)
        sweep.tick() shouldBe PagesRecoveryReport(active = true, scanned = 3, awaiting = 0, recovered = 2, deferred = 1)
        state(before) shouldBe WorkspacePrefix.State.READY
        state(after) shouldBe WorkspacePrefix.State.READY
        state(broken) shouldBe WorkspacePrefix.State.PENDING
    }

    @Test
    fun `F1 raw IOException on middle sibling observe preserves earlier and later sightings and cursor`() {
        assertMultiBatchObserveFault { throw IOException("unreadable journal") }
    }

    @Test
    fun `F2 raw SQLException on middle sibling observe preserves earlier and later sightings and cursor`() {
        assertMultiBatchObserveFault { throw SQLException("witness connection lost") }
    }

    @Test
    fun `F3 raw IOException on middle sibling SETTLE append preserves cursor and replays without extra receipts`() {
        val reservations = seedAndReserve(5)
        val ordered = scanOrder()
        val w1 = ordered[0]
        val w2 = ordered[1]
        val w3 = ordered[2]
        val w4 = ordered[3]
        val w5 = ordered[4]
        var failSettle = true
        val faultyAuthority =
            WorkspaceAuthority(history::replay) { expected, fence, kind, bytes ->
                if (failSettle && kind == WitnessKind.SETTLE && workspaceIdIn(bytes) == w2) {
                    throw IOException("witness settle append unavailable")
                }
                history.advance(expected, fence, kind, bytes)
            }
        val sweepContinuity = WorkspaceContinuity(identity.installation, faultyAuthority::observe, ::captured)
        val sweepRules = DesignCompatibility(PagesCapabilities.decode(build), sweepContinuity, faultyAuthority)
        var now = 0L
        val sweep = PagesRecoverySweep(sweepRules, transaction, jdbc, Duration.ofSeconds(25), batch = 3, clock = { now })

        val step = Duration.ofSeconds(15).toNanos()
        sweep.tick() shouldBe PagesRecoveryReport(true, 3, 3, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 3, 0, 2, 1)
        state(w1) shouldBe WorkspacePrefix.State.READY
        state(w3) shouldBe WorkspacePrefix.State.READY
        state(w2) shouldBe WorkspacePrefix.State.PENDING
        receiptCount(w2) shouldBe 1
        receipt(w2, checkNotNull(reservations[w2]).operationId) shouldBe OperationOutcome.CANCELLED.name

        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 0, 2, 0)
        state(w4) shouldBe WorkspacePrefix.State.READY
        state(w5) shouldBe WorkspacePrefix.State.READY

        failSettle = false
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 3, 1, 0, 0)
        receiptCount(w2) shouldBe 1
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 0, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 3, 0, 1, 0)
        state(w2) shouldBe WorkspacePrefix.State.READY
        receiptCount(w2) shouldBe 1
    }

    @Test
    fun `F4 moving witness head causes IllegalStateException refusals on verify and advance without aborting siblings`() {
        val fixture = MovingHeadFixture(root, build, transaction, jdbc)
        val (w1, w2, w3) = fixture.ordered
        val step = Duration.ofSeconds(30).toNanos()

        fixture.tick() shouldBe PagesRecoveryReport(true, 3, 3, 0, 0)
        fixture.advanceClock(step)
        fixture.moveAfterFirstVerifyReplay = true
        fixture.tick() shouldBe PagesRecoveryReport(true, 3, 0, 2, 1)
        fixture.verifyRefusals shouldBe 1
        fixture.state(w1) shouldBe WorkspacePrefix.State.READY
        fixture.state(w3) shouldBe WorkspacePrefix.State.READY
        fixture.state(w2) shouldBe WorkspacePrefix.State.PENDING
        receiptCount(w2) shouldBe 0

        fixture.advanceClock(step)
        fixture.tick() shouldBe PagesRecoveryReport(true, 3, 1, 0, 0)
        fixture.advanceClock(step)
        fixture.moveBeforeSettleAppend = true
        fixture.tick() shouldBe PagesRecoveryReport(true, 3, 0, 0, 1)
        fixture.advanceRefusals shouldBe 1
        fixture.state(w2) shouldBe WorkspacePrefix.State.PENDING
        receiptCount(w2) shouldBe 1
        receipt(w2, checkNotNull(fixture.reservations[w2]).operationId) shouldBe OperationOutcome.CANCELLED.name

        fixture.advanceClock(step)
        fixture.tick() shouldBe PagesRecoveryReport(true, 3, 1, 0, 0)
        fixture.advanceClock(step)
        fixture.tick() shouldBe PagesRecoveryReport(true, 3, 0, 1, 0)
        fixture.state(w2) shouldBe WorkspacePrefix.State.READY
        receiptCount(w2) shouldBe 1
    }

    @Test
    fun `F5 Error subclass thrown from observe propagates uncaught out of tick`() {
        seedAndReserve(5)
        val broken = scanOrder()[1]
        val failing =
            WorkspaceContinuity(
                identity.installation,
                { key -> if (key.workspaceId == broken) throw FatalWitnessError() else peer.observe(key) },
                ::captured,
            )
        val sweep =
            PagesRecoverySweep(
                DesignCompatibility(PagesCapabilities.decode(build), failing, peer),
                transaction,
                jdbc,
                Duration.ofSeconds(25),
                batch = 3,
                clock = { 0L },
            )
        shouldThrow<FatalWitnessError> { sweep.tick() }
    }

    @Test
    fun `multi-batch cadence recovers each batch after minimumAge and self-settled writer reports Idle`() {
        seedAndReserve(5)
        val ordered = scanOrder()
        var now = 0L
        val sweep = PagesRecoverySweep(rules, transaction, jdbc, Duration.ofSeconds(25), batch = 2, clock = { now })
        val step = Duration.ofSeconds(10).toNanos()

        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 1, 1, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 0, 2, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 0, 2, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 1, 0, 1, 0)
        ordered.forEach { state(it) shouldBe WorkspacePrefix.State.READY }

        val selfSettled = ordered.first()
        val writerReservation = reserve(selfSettled)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 1, 0, 0)
        settle(writerReservation).outcome shouldBe OperationOutcome.COMMITTED
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 0, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 1, 0, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 0, 0, 0)
        receipt(selfSettled, writerReservation.operationId) shouldBe OperationOutcome.COMMITTED.name
    }

    @Test
    fun `replacement sweep after clock jump past prior eligibility re-sights with zero receipts then recovers`() {
        val reservations = seedAndReserve(5)
        val ordered = scanOrder()
        var now = 0L
        val step = Duration.ofSeconds(10).toNanos()
        val sweep1 = PagesRecoverySweep(rules, transaction, jdbc, Duration.ofSeconds(25), batch = 2, clock = { now })

        sweep1.tick() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)
        now += step
        sweep1.tick() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)

        // Jump strictly past 0 + 25 = 25 s and 10 + 25 = 35 s so sweep1 would have recovered batches 1 and 2.
        now = Duration.ofSeconds(40).toNanos()
        val sweep2 = PagesRecoverySweep(rules, transaction, jdbc, Duration.ofSeconds(25), batch = 2, clock = { now })

        sweep2.tick() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)
        installationReceiptCount() shouldBe 0
        now += step
        sweep2.tick() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)
        now += step
        sweep2.tick() shouldBe PagesRecoveryReport(true, 1, 1, 0, 0)
        installationReceiptCount() shouldBe 0
        ordered.forEach { ws ->
            peer.observe(scope(ws)).pending?.operationId shouldBe checkNotNull(reservations[ws]).operationId
        }

        now += step // t = 70 s
        sweep2.tick() shouldBe PagesRecoveryReport(true, 2, 0, 2, 0)
        installationReceiptCount() shouldBe 2
        now += step // t = 80 s
        sweep2.tick() shouldBe PagesRecoveryReport(true, 2, 0, 2, 0)
        installationReceiptCount() shouldBe 4
        now += step // t = 90 s
        sweep2.tick() shouldBe PagesRecoveryReport(true, 1, 0, 1, 0)
        installationReceiptCount() shouldBe 5
        ordered.forEach { ws ->
            state(ws) shouldBe WorkspacePrefix.State.READY
            receipt(ws, checkNotNull(reservations[ws]).operationId) shouldBe OperationOutcome.CANCELLED.name
        }
    }

    private fun assertMultiBatchObserveFault(fault: () -> Nothing) {
        val reservations = seedAndReserve(5)
        val ordered = scanOrder()
        val w1 = ordered[0]
        val w2 = ordered[1]
        val w3 = ordered[2]
        val w4 = ordered[3]
        val w5 = ordered[4]
        var injectFault = true
        val failing =
            WorkspaceContinuity(
                identity.installation,
                { key -> if (injectFault && key.workspaceId == w2) fault() else peer.observe(key) },
                ::captured,
            )
        var now = 0L
        val sweep =
            PagesRecoverySweep(
                DesignCompatibility(PagesCapabilities.decode(build), failing, peer),
                transaction,
                jdbc,
                Duration.ofSeconds(25),
                batch = 3,
                clock = { now },
            )
        val step = Duration.ofSeconds(15).toNanos()

        sweep.tick() shouldBe PagesRecoveryReport(true, 3, 2, 0, 1)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 3, 0, 2, 1)
        state(w1) shouldBe WorkspacePrefix.State.READY
        state(w3) shouldBe WorkspacePrefix.State.READY
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 0, 2, 0)
        state(w4) shouldBe WorkspacePrefix.State.READY
        state(w5) shouldBe WorkspacePrefix.State.READY
        peer.observe(scope(w2)).pending?.operationId shouldBe checkNotNull(reservations[w2]).operationId
        receiptCount(w2) shouldBe 0

        injectFault = false
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 3, 1, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 2, 0, 0, 0)
        now += step
        sweep.tick() shouldBe PagesRecoveryReport(true, 3, 0, 1, 0)
        state(w2) shouldBe WorkspacePrefix.State.READY
        receipt(w2, checkNotNull(reservations[w2]).operationId) shouldBe OperationOutcome.CANCELLED.name
    }

    private fun seedAndReserve(count: Int): Map<UUID, WorkspaceReservation> {
        val ids = List(count) { UUID.randomUUID() }
        ids.forEach { insertWorkspace(it) }
        return ids.associateWith { reserve(it) }
    }

    private fun insertWorkspace(id: UUID) {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", id, "sw-$id") shouldBe 1
    }

    private fun captured(key: ContinuityScope) = capturedFor(identity, key)

    private fun capturedFor(
        id: WitnessIdentity,
        key: ContinuityScope,
    ) = checkNotNull(jdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, id.installation, key.workspaceId) }))

    private fun workspaceIdIn(bytes: ByteArray): UUID =
        UUID.fromString(requireNotNull(WitnessCoordinates.document(bytes)["workspace_id"] as? String))

    private fun receiptCount(workspace: UUID): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM site_operations WHERE workspace_id = ?",
                Int::class.java,
                workspace,
            ),
        )

    private fun installationReceiptCount(): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM site_operations WHERE (receipt_json->>'installation_id')::uuid = ?",
                Int::class.java,
                identity.installation,
            ),
        )

    private fun scanOrder(): List<UUID> =
        jdbc
            .queryForList(
                "SELECT workspace_id FROM site_continuity WHERE installation_id = ? ORDER BY workspace_id",
                UUID::class.java,
                identity.installation,
            ).map { checkNotNull(it) }

    private class FatalWitnessError : Error("fatal witness error")

    private fun scope(workspace: UUID) = ContinuityScope(identity.installation, workspace)

    private fun state(workspace: UUID): WorkspacePrefix.State = peer.observe(scope(workspace)).state

    private fun reserve(workspace: UUID) = settlement.reserve(continuity.pin(workspace), UUID.randomUUID()) {}

    private fun settle(reservation: co.datapipelines.pages.WorkspaceReservation) = settlement.write(reservation, {}) { null }

    private fun receipt(
        workspace: UUID,
        operation: UUID,
    ): String? =
        jdbc.queryForObject(
            "SELECT status FROM site_operations WHERE workspace_id = ? AND operation_id = ?",
            String::class.java,
            workspace,
            operation,
        )
}

/** Real [ServingAdmission] + [DirectoryWitness] fixture for F4 moving-head refusal injection outside witness locks. */
private class MovingHeadFixture(
    root: Path,
    build: ByteArray,
    transaction: TransactionTemplate,
    private val jdbc: JdbcTemplate,
) {
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val location = WitnessLocation.Directory(Files.createDirectory(root.toRealPath().resolve("f4-journal")))
    private val history: DirectoryWitness
    private val moverAuthority: WorkspaceAuthority
    private val wMover = UUID.randomUUID()
    private val fleet = PagesCapabilities.decode(build)
    private var currentWorkspace: UUID? = null
    private var now = 0L

    var moveAfterFirstVerifyReplay = false
    var moveBeforeSettleAppend = false
    var verifyRefusals = 0
        private set
    var advanceRefusals = 0
        private set

    val reservations: Map<UUID, WorkspaceReservation>
    val ordered: List<UUID>
    private val sweep: PagesRecoverySweep

    init {
        Files.createFile(location.path.resolve("writer.lock"))
        val registryPath = Files.createDirectory(root.toRealPath().resolve("f4-custody")).resolve("registry.json")
        val custodian = RegistryCustodian(registryPath)
        val virgin = custodian.first(record(1L, EnrollmentPhase.ENROLLING))
        val published = custodian.update(virgin) { record(2L, EnrollmentPhase.ACTIVE) }
        history = DirectoryWitness(location.path, identity)
        history.provision(1L, seed(virgin, published))
        moverAuthority = WorkspaceAuthority(history)

        val workspaces = List(3) { UUID.randomUUID() }
        workspaces.forEach {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", it, "f4-$it") shouldBe 1
        }
        val baseContinuity = WorkspaceContinuity(identity.installation, moverAuthority::observe, ::captured)
        val baseSettlement = WorkspaceSettlement(baseContinuity, moverAuthority, transaction, jdbc)
        reservations = workspaces.associateWith { baseSettlement.reserve(baseContinuity.pin(it), UUID.randomUUID()) {} }
        ordered =
            jdbc
                .queryForList(
                    "SELECT workspace_id FROM site_continuity WHERE installation_id = ? ORDER BY workspace_id",
                    UUID::class.java,
                    identity.installation,
                ).map { checkNotNull(it) }
        val w2 = ordered[1]

        val admission =
            ServingAdmission(registryPath, published, identity, location, 1L, 1L) { visit ->
                val head = history.replay(visit)
                if (moveAfterFirstVerifyReplay && currentWorkspace == w2) {
                    moveAfterFirstVerifyReplay = false
                    moverAuthority.join(moverAuthority.observe(ContinuityScope(identity.installation, wMover)))
                }
                head
            }
        val sweepAuthority =
            WorkspaceAuthority(history::replay) { expected, fence, kind, bytes ->
                if (moveBeforeSettleAppend && kind == WitnessKind.SETTLE && workspaceIdIn(bytes) == w2) {
                    advanceMoverAndFailSettle(expected, fence, kind, bytes)
                } else {
                    history.advance(expected, fence, kind, bytes)
                }
            }
        val sweepContinuity =
            WorkspaceContinuity(identity.installation, { scope -> observeThroughAdmission(admission, scope) }, ::captured)
        val rules = DesignCompatibility(fleet, sweepContinuity, sweepAuthority)
        sweep = PagesRecoverySweep(rules, transaction, jdbc, Duration.ofSeconds(25), batch = 4, clock = { now })
    }

    fun advanceClock(deltaNanos: Long) {
        now += deltaNanos
    }

    fun tick(): PagesRecoveryReport = sweep.tick()

    fun state(workspace: UUID): WorkspacePrefix.State = moverAuthority.observe(ContinuityScope(identity.installation, workspace)).state

    private fun observeThroughAdmission(
        admission: ServingAdmission,
        scope: ContinuityScope,
    ): WorkspacePrefix {
        currentWorkspace = scope.workspaceId
        val tip =
            try {
                admission.verify(fleet) { _, _ -> }
            } catch (refused: IllegalStateException) {
                verifyRefusals++
                throw refused
            }
        return admission.prefix(scope, tip)
    }

    private fun advanceMoverAndFailSettle(
        expected: co.datapipelines.pages.witness.WitnessHead,
        fence: Long,
        kind: WitnessKind,
        bytes: ByteArray,
    ): co.datapipelines.pages.witness.WitnessHead {
        moveBeforeSettleAppend = false
        val readyMover = moverAuthority.observe(ContinuityScope(identity.installation, wMover))
        val marker = checkNotNull(readyMover.markers).metadata
        val next = ParticipantMarkers(marker.copy(committedSequence = 1L, epoch = 1L), null)
        moverAuthority.reserve(readyMover, UUID.randomUUID(), next)
        return try {
            history.advance(expected, fence, kind, bytes)
        } catch (refused: IllegalStateException) {
            advanceRefusals++
            throw refused
        }
    }

    private fun captured(key: ContinuityScope) =
        checkNotNull(jdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }))

    private fun workspaceIdIn(bytes: ByteArray): UUID =
        UUID.fromString(requireNotNull(WitnessCoordinates.document(bytes)["workspace_id"] as? String))

    private fun record(
        generation: Long,
        phase: EnrollmentPhase,
    ) = EnrollmentRecord(generation, identity.installation, phase, false, location, emptyMap(), emptyList())

    private fun seed(
        before: RegistryPin,
        after: RegistryPin,
    ): ByteArray {
        val shared =
            mapOf(
                "format" to 1L,
                "installation_id" to identity.installation.toString(),
                "attempt_id" to UUID.randomUUID().toString(),
                "predecessor_digest" to null,
            )
        val requirements =
            mapOf(
                "required_ids" to emptyList<String>(),
                "schema_floors" to emptyMap<String, Long>(),
                "writer_floors" to emptyMap<String, Long>(),
                "active_pins" to emptyList<String>(),
                "rollback_pins" to emptyList<String>(),
            )
        return WitnessCoordinates.encode(
            shared +
                mapOf(
                    "witness_id" to identity.witness.toString(),
                    "predecessor_sequence" to null,
                    "predecessor_fence" to null,
                    "epoch" to 1L,
                    "admission_generation" to 1L,
                    "before_generation" to before.generation,
                    "before_digest" to before.digest,
                    "after_generation" to after.generation,
                    "after_digest" to after.digest,
                    "seed" to shared + requirements,
                ),
        )
    }
}
