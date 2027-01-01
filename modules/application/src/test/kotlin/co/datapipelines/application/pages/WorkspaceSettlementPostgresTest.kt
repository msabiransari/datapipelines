package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import java.util.UUID

class WorkspaceSettlementPostgresTest {
    @TempDir
    lateinit var root: Path
    private val source = SharedPostgres.dataSource()
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val jdbc = JdbcTemplate(source)
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val workspace = UUID.randomUUID()
    private val scope = ContinuityScope(identity.installation, workspace)
    private val history get() = DirectoryWitness(root, identity)
    private val peer get() = WorkspaceAuthority(history)
    private val service get() = WorkspaceSettlement(reader(), peer, transaction, jdbc)

    @BeforeEach
    fun enroll() {
        Files.createFile(root.resolve("writer.lock"))
        history.provision(1L, "enrolled".toByteArray())
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", workspace, "settle-$workspace") shouldBe 1
    }

    @Test
    fun `one first-use effect settles at one with its original receipt even after a later no-op`() {
        val empty = reader().pin(workspace)
        val original = UUID.randomUUID()
        var initialized = 0
        val pending = service.reserve(empty, original) { initialized++ }
        peer.observe(scope).pending shouldBe pending
        name() shouldBe "Before"
        val observed =
            service.write(pending, {}) { db ->
                db.prepareStatement("UPDATE workspaces SET display_name = 'After' WHERE id = ?").use {
                    it.setObject(1, workspace)
                    it.executeUpdate() shouldBe 1
                }
                4L
            }
        observed.outcome shouldBe OperationOutcome.COMMITTED
        observed.resultingSiteRevision shouldBe 4L
        peer.ready(scope).markers.metadata shouldBe observed.metadata
        observed.metadata.committedSequence shouldBe 1L
        name() shouldBe "After"
        val next = service.reserve(reader().pin(workspace), UUID.randomUUID()) { error("repeat join") }
        service.write(next, {}) { 5L }.resultingSiteRevision shouldBe 5L
        receipt(original) shouldBe observed
        initialized shouldBe 1
        shouldThrow<DatapipelinesException> { service.reserve(empty, original) { error("stale join") } }
        ready().committedSequence shouldBe 2L
    }

    @Test
    fun `a peer verifies a committed reply and never cancels an ordinary contender`() {
        val pending = begin()
        val refusal = shouldThrow<DatapipelinesException> { reader().pin(workspace) }
        refusal.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        val terminal =
            transaction.execute {
                checkNotNull(
                    jdbc.execute(
                        ConnectionCallback { db ->
                            WorkspaceJournal(db).write(pending, 1L) {
                                jdbc.update("UPDATE workspaces SET display_name = 'Applied' WHERE id = ?", workspace) shouldBe 1
                                42L
                            }
                        },
                    ),
                )
            }
        peer.observe(scope).pending shouldBe pending
        service.recover(pending) shouldBe terminal
        name() shouldBe "Applied"
        ready().committedSequence shouldBe 1L
        val stale = shouldThrow<DatapipelinesException> { service.write(pending, {}) { error("second effect") } }
        stale.code shouldBe PagesErrorCodes.PAGE_CONFLICT
    }

    @Test
    fun `a failed effect rolls back before recovery consumes the original slot and delayed writer loses`() {
        val pending = begin()
        shouldThrow<IllegalStateException> {
            service.write(pending, {}) {
                jdbc.update("UPDATE workspaces SET display_name = 'Uncommitted' WHERE id = ?", workspace) shouldBe 1
                error("before local commit")
            }
        }
        name() shouldBe "Before"
        receipt(pending.operationId) shouldBe null
        peer.observe(scope).pending shouldBe pending
        service.recover(pending).outcome shouldBe OperationOutcome.CANCELLED
        val winner = history.read().head
        val stale = shouldThrow<DatapipelinesException> { service.write(pending, {}) { error("late effect") } }
        stale.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        name() shouldBe "Before"
        history.read().head shouldBe winner
        ready().epoch shouldBe 0L
        ready().committedSequence shouldBe 1L
    }

    @Test
    fun `no external reservation can be reached from an ambient metadata transaction or a preexisting hold`() {
        val pin = reader().pin(workspace)
        shouldThrow<IllegalStateException> {
            transaction.execute { service.reserve(pin, UUID.randomUUID()) { error("joined inside transaction") } }
        }
        peer.observe(scope).state shouldBe WorkspacePrefix.State.UNUSED
        peer.close(peer.observe(scope))
        val held = shouldThrow<DatapipelinesException> { service.reserve(pin, UUID.randomUUID()) { error("joined on hold") } }
        held.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        readerEvidence().isEmpty() shouldBe true
    }

    private fun reader() =
        WorkspaceContinuity(
            identity.installation,
            {
                TransactionSynchronizationManager.isActualTransactionActive() shouldBe false
                TransactionSynchronizationManager.hasResource(source) shouldBe false
                peer.observe(it)
            },
            { readerEvidence() },
        )

    private fun begin(): WorkspaceReservation = service.reserve(reader().pin(workspace), UUID.randomUUID()) {}

    private fun ready() = peer.ready(scope).markers.metadata

    private fun receipt(id: UUID): WorkspaceReceipt? = jdbc.execute(ConnectionCallback { db -> WorkspaceJournal(db).readback(scope, id) })

    private fun readerEvidence() =
        checkNotNull(jdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, workspace) }))

    private fun name(): String? = jdbc.queryForObject("SELECT display_name FROM workspaces WHERE id = ?", String::class.java, workspace)

    /** Every writer entry that reserves; each runs one update of the workspace row and returns a value. */
    enum class Entry { MUTATE, STEP, SITE, GRANT, DEFINITION }

    private val rig by lazy { EnrolledWriterRig(Files.createDirectory(root.resolve("writer")), jdbc, transaction) }

    private fun run(
        entry: Entry,
        then: () -> Unit,
    ): Any {
        val change = {
            jdbc.update("UPDATE workspaces SET display_name = 'After' WHERE id = ?", workspace) shouldBe 1
            then()
        }
        return when (entry) {
            Entry.MUTATE -> {
                rig.writer.mutate(DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID()), {}) { change().let { "done" } }
            }

            Entry.STEP -> {
                rig.writer.step(workspace, DesignKind.SHAPE) { change().let { "done" } }
            }

            Entry.SITE -> {
                rig.writer.site(workspace, {}) { change().let { 7L } }
            }

            Entry.GRANT -> {
                rig.writer.grant("ds", workspace, "datasource.write.busy") { change().let { "done" } }
            }

            Entry.DEFINITION -> {
                rig.writer.definition("ds", setOf(workspace), "datasource.write.busy") { change().let { "done" } }
            }
        }
    }

    /** Cadence reproduction, finding 1349-r4.3: the first write of a workspace that never joined. */
    @Test
    fun `finding 3 - a first write that fails before commit leaves the workspace ready`() {
        val address = DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID())
        shouldThrow<IllegalStateException> {
            rig.writer.mutate(address, {}) {
                throw IllegalStateException("simulated pre-commit database failure")
            }
        }
        rig.state(workspace) shouldBe WorkspacePrefix.State.READY
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun `a failure before commit cancels its reservation at once and is rethrown as itself`(entry: Entry) {
        rig.change(workspace)
        val failures =
            listOf(
                IllegalStateException("injected"),
                DataIntegrityViolationException("injected"),
                DatapipelinesException("datasource.write.busy", "injected"),
            )
        failures.forEachIndexed { index, failure ->
            val thrown = runCatching { run(entry) { throw failure } }.exceptionOrNull()
            (thrown === failure) shouldBe true
            name() shouldBe "Before"
            rig.state(workspace) shouldBe WorkspacePrefix.State.READY
            rig.outcomes(workspace).drop(1) shouldBe List(index + 1) { OperationOutcome.CANCELLED.name }
        }
        // Control: the same entry commits once the failure is gone.
        run(entry) {}
        name() shouldBe "After"
        rig.outcomes(workspace).last() shouldBe OperationOutcome.COMMITTED.name
        rig.probe.insideTransaction shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun `a settlement failure after commit is recovered and answered as the committed result`(entry: Entry) {
        rig.change(workspace)
        val failures =
            listOf(
                IllegalStateException("injected"),
                UncheckedIOException(IOException("injected")),
                IOException("injected"),
                SQLException("injected"),
            )
        failures.forEachIndexed { index, failure ->
            jdbc.update("UPDATE workspaces SET display_name = 'Before' WHERE id = ?", workspace)
            run(entry) { rig.transactions.failNext(failure) } shouldBe if (entry == Entry.SITE) 7L else "done"
            name() shouldBe "After"
            rig.state(workspace) shouldBe WorkspacePrefix.State.READY
            rig.outcomes(workspace) shouldBe List(index + 2) { OperationOutcome.COMMITTED.name }
        }
        rig.probe.insideTransaction shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun `the journal's own read failure arrives as a checked exception, keeps its suppressed recovery and is left to the sweep`(
        entry: Entry,
    ) {
        rig.change(workspace)
        val head = rig.journal.resolve("head")
        val readable = Files.getPosixFilePermissions(head)
        val thrown =
            try {
                runCatching { run(entry) { Files.setPosixFilePermissions(head, emptySet()) } }.exceptionOrNull()
            } finally {
                Files.setPosixFilePermissions(head, readable)
            }
        checkNotNull(thrown).javaClass shouldBe AccessDeniedException::class.java
        thrown.suppressed.map { it.javaClass } shouldBe listOf(AccessDeniedException::class.java)
        name() shouldBe "After"
        rig.state(workspace) shouldBe WorkspacePrefix.State.PENDING
        var now = 0L
        val sweep = PagesRecoverySweep(rig.rules, transaction, jdbc, Duration.ZERO, clock = { now++ })
        generateSequence { sweep.tick() }.take(SWEEP_PASSES).sumOf { it.recovered } shouldBe 1
        rig.state(workspace) shouldBe WorkspacePrefix.State.READY
        rig.outcomes(workspace) shouldBe List(2) { OperationOutcome.COMMITTED.name }
    }

    private companion object {
        const val SWEEP_PASSES = 2
    }
}
