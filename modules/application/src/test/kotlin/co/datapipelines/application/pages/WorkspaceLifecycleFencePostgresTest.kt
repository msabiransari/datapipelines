package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.WorkspaceErrorCodes
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * A2 platform roots, workspace lifecycle (B 439): on an enrolled installation deactivate and reactivate of a Pages member
 * each settle one reservation around the real repository statement; a held member refuses with 409 page.recovery_hold
 * and a pending one with 503 page.unavailable before any change; a verified nonmember changes with zero reservations
 * and stays unjoined; a stock installation runs the statement unchanged.
 */
class WorkspaceLifecycleFencePostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val workspaces = WorkspaceRepository(NamedParameterJdbcTemplate(jdbc))
    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val actor = UUID.randomUUID()
    private val member = UUID.randomUUID()
    private val stranger = UUID.randomUUID()
    private lateinit var history: DirectoryWitness
    private lateinit var peer: WorkspaceAuthority
    private lateinit var continuity: WorkspaceContinuity
    private lateinit var writer: DesignWriter

    @BeforeEach
    fun enroll() {
        SharedPostgres.insertHumanUser(
            jdbc = jdbc,
            id = actor,
            email = "$actor@example.invalid",
            displayName = "Admin",
            provider = "test",
            providerSubject = actor.toString(),
            isActive = true,
            isAdmin = true,
        )
        for (id in listOf(member, stranger)) {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Private')", id, "lf-$id") shouldBe 1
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
        val rules = DesignCompatibility(PagesCapabilities.decode(build), continuity, peer)
        writer = DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4), rules)
        val compilation =
            DesignCompilation(
                Pages.compiler(),
                mockk<PipelineRepository>(),
                ClosedDesignReader(),
                DesignLimits(),
                PagesPresentations.productionDefault(null),
            )
        DesignCommands(writer, compilation, rules, true, RefusingProtectedSelectionPort())
            .save(DesignEdit(DesignAddress(member, DesignKind.SHAPE, UUID.randomUUID()), actor, null), SHAPE)
    }

    @Test
    fun `a member's deactivate and reactivate each settle one reservation and a nonmember takes none`() {
        val fence = PagesWorkspaceLifecycleFence(writer)
        committed(member) shouldBe 1L
        fence.around(member) { workspaces.deactivate(member, actor) } shouldBe true
        committed(member) shouldBe 2L
        active(member) shouldBe false
        fence.around(member) { workspaces.reactivate(member) } shouldBe true
        committed(member) shouldBe 3L
        active(member) shouldBe true

        val head = history.read().head
        fence.around(stranger) { workspaces.deactivate(stranger, actor) } shouldBe true
        active(stranger) shouldBe false
        history.read().head shouldBe head
        peer.observe(scope(stranger)).state shouldBe WorkspacePrefix.State.UNUSED
    }

    @Test
    fun `a held or pending member refuses before any change and a stock installation is unchanged`() {
        val fence = PagesWorkspaceLifecycleFence(writer)
        val settlement = WorkspaceSettlement(continuity, peer, transaction, jdbc)
        val pending = settlement.reserve(continuity.pin(member), UUID.randomUUID()) {}
        val busy = shouldThrow<DatapipelinesException> { fence.around(member) { workspaces.deactivate(member, actor) } }
        busy.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        PagesErrorCodes.ALL[busy.code] shouldBe 503
        active(member) shouldBe true
        settlement.write(pending, {}) { null }

        val closed = peer.close(peer.observe(scope(member)))
        val held = shouldThrow<DatapipelinesException> { fence.around(member) { workspaces.deactivate(member, actor) } }
        held.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        PagesErrorCodes.ALL[held.code] shouldBe 409
        active(member) shouldBe true
        history.read().head shouldBe closed.deployment

        val stock = PagesWorkspaceLifecycleFence(DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4)))
        stock.around(member) { workspaces.deactivate(member, actor) } shouldBe true
        active(member) shouldBe false
        history.read().head shouldBe closed.deployment
    }

    @Test
    fun `a verified nonmember changes inside one locked transaction and stays unjoined`() {
        val rig = EnrolledWriterRig(root, jdbc, transaction)
        val head = rig.head()
        var open = false
        PagesWorkspaceLifecycleFence(rig.writer).around(stranger) {
            open = TransactionSynchronizationManager.isActualTransactionActive()
            workspaces.deactivate(stranger, actor)
        } shouldBe true
        open shouldBe true
        active(stranger) shouldBe false
        rig.head() shouldBe head
        rig.state(stranger) shouldBe WorkspacePrefix.State.UNUSED
        rig.probe.insideTransaction shouldBe 0
        (rig.probe.reads > 0) shouldBe true
    }

    @Test
    fun `a first use that commits between the pin and the lock turns the change into one settled member change`() {
        val rig = EnrolledWriterRig(root, jdbc, transaction)
        var joined = false
        rig.transactions.before = {
            if (!joined) {
                joined = true
                rig.change(stranger).metadata.committedSequence shouldBe 1L
            }
        }
        var effects = 0
        PagesWorkspaceLifecycleFence(rig.writer).around(stranger) {
            effects++
            workspaces.deactivate(stranger, actor)
        } shouldBe true
        effects shouldBe 1
        active(stranger) shouldBe false
        rig.committed(stranger) shouldBe 2L
        rig.outcomes(stranger) shouldBe List(2) { OperationOutcome.COMMITTED.name }
        rig.probe.insideTransaction shouldBe 0
    }

    @Test
    fun `a workspace whose membership keeps changing answers the busy code with nothing written`() {
        val rig = EnrolledWriterRig(root, jdbc, transaction)
        var plans = 0
        rig.transactions.before = {
            plans++
            jdbc.update(
                "INSERT INTO site_continuity(workspace_id, installation_id, committed_sequence, metadata_epoch) VALUES (?, ?, 0, 0)",
                stranger,
                rig.scope(stranger).installationId,
            ) shouldBe 1
        }
        // Test-only: the marker disappears again before the next pin, so every plan is made for a nonmember.
        rig.transactions.after = { SharedPostgres.ownerJdbc.update("DELETE FROM site_continuity WHERE workspace_id = ?", stranger) }
        val refused =
            shouldThrow<DatapipelinesException> {
                PagesWorkspaceLifecycleFence(rig.writer).around(stranger) {
                    error("the effect must not run")
                    workspaces.deactivate(stranger, actor)
                }
            }
        refused.code shouldBe WorkspaceErrorCodes.WRITE_BUSY
        refused.details shouldBe mapOf("lock_wait_seconds" to 4)
        plans shouldBe 3
        active(stranger) shouldBe true
        rig.state(stranger) shouldBe WorkspacePrefix.State.UNUSED
        rig.probe.insideTransaction shouldBe 0
    }

    private fun scope(workspace: UUID) = ContinuityScope(identity.installation, workspace)

    private fun committed(workspace: UUID): Long =
        peer
            .ready(scope(workspace))
            .markers.metadata.committedSequence

    private fun active(workspace: UUID): Boolean = workspaces.findById(workspace)?.isActive == true

    private companion object {
        val SHAPE =
            """
            {"name":"FaqEntry","fields":[
              {"id":"question","label":"Question","type":"STRING","nullable":false},
              {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
             "projections":{"public":["question","answer"],"editor":["question","answer"]}}
            """.trimIndent().toByteArray()
    }
}
