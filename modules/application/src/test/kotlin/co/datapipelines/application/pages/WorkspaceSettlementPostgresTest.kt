package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.ContinuityScope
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
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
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
                            WorkspaceJournal(db).write(pending) {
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
}
