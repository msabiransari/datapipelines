package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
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
import java.nio.file.Files
import java.nio.file.Path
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
