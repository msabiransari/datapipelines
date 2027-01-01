package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.datasources.DatasourceErrorCodes
import co.datapipelines.datasources.DatasourceGrantRepository
import co.datapipelines.datasources.DatasourceWriteGuarding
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
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import co.datapipelines.typesystem.guard.PrerequisiteKey
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * A2 platform roots, explicit datasource grant and revoke (B 439, original line 261): on an enrolled installation a grant
 * and a revoke to a Pages member each settle one reservation around the real guarded repository write, which joins the
 * journal transaction after the fleet fence, the datasource key and the workspace row; the reservation is pending
 * while the grant runs; a held member refuses with 409 page.recovery_hold and a pending one with 503 page.unavailable
 * before any change; a failure after the grant statement rolls the grant back and resolves the reservation; a verified
 * nonmember changes with zero reservations; a stock installation runs the write unchanged.
 */
class DatasourceGrantFencePostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val acquired = mutableListOf<String>()
    private val recording = Recording(acquired)
    private val grants =
        DatasourceGrantRepository(
            NamedParameterJdbcTemplate(jdbc),
            DatasourceWriteGuarding(NamedParameterJdbcTemplate(jdbc), transaction, recording),
        )
    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val actor = UUID.randomUUID()
    private val member = UUID.randomUUID()
    private val stranger = UUID.randomUUID()
    private val datasource = "gf-${UUID.randomUUID().toString().take(8)}"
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
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Private')", id, "gf-$id") shouldBe 1
        }
        jdbc.update(
            "INSERT INTO datasources (name, display_name, dialect, jdbc_url, credential_kind, created_by) " +
                "VALUES (?, 'Granted', 'LAKE', 'jdbc:duckdb:', 'none', ?)",
            datasource,
            actor,
        ) shouldBe 1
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
        writer = DesignWriter(recording, transaction, jdbc, DesignFleetFence(jdbc, 4), rules)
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
    fun `a member's grant and revoke each settle one reservation under the platform lock order and a nonmember takes none`() {
        val fence = PagesDatasourceGrantFence(writer)
        committed(member) shouldBe 1L
        acquired.clear()
        fence.around(datasource, member) {
            peer.observe(scope(member)).state shouldBe WorkspacePrefix.State.PENDING
            acquired += "effect"
            grants.grant(datasource, member, actor)
        } shouldBe true
        committed(member) shouldBe 2L
        grants.isGranted(datasource, member) shouldBe true
        val effect = acquired.indexOf("effect")
        acquired.subList(effect - 2, effect) shouldBe listOf("P:$datasource@tx", "W:$member@tx")
        acquired.subList(effect + 1, effect + 3) shouldBe listOf("P:$datasource@tx", "W:$member@tx")

        fence.around(datasource, member) { grants.revoke(datasource, member) } shouldBe true
        committed(member) shouldBe 3L
        grants.isGranted(datasource, member) shouldBe false

        fence.members { listOf(stranger, member) } shouldBe setOf(member)
        PagesDatasourceGrantFence(DesignWriter(recording, transaction, jdbc, DesignFleetFence(jdbc, 4)))
            .members { error("stock plans no member") } shouldBe emptySet()
        fence.unjoined(listOf(stranger, member)) shouldBe listOf(stranger)
        PagesDatasourceGrantFence(DesignWriter(recording, transaction, jdbc, DesignFleetFence(jdbc, 4)))
            .unjoined(listOf(stranger, member)) shouldBe listOf(stranger, member)

        val head = history.read().head
        fence.around(datasource, stranger) { grants.grant(datasource, stranger, actor) } shouldBe true
        grants.isGranted(datasource, stranger) shouldBe true
        history.read().head shouldBe head
        peer.observe(scope(stranger)).state shouldBe WorkspacePrefix.State.UNUSED
    }

    @Test
    fun `a pending, held or failing member grant changes nothing and a stock installation is unchanged`() {
        val fence = PagesDatasourceGrantFence(writer)
        val settlement = WorkspaceSettlement(continuity, peer, transaction, jdbc)
        val pending = settlement.reserve(continuity.pin(member), UUID.randomUUID()) {}
        val busy = shouldThrow<DatapipelinesException> { fence.around(datasource, member) { grants.grant(datasource, member, actor) } }
        busy.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        PagesErrorCodes.ALL[busy.code] shouldBe 503
        grants.isGranted(datasource, member) shouldBe false
        settlement.write(pending, {}) { null }

        val before = committed(member)
        val failed =
            shouldThrow<DatapipelinesException> {
                fence.around(datasource, member) {
                    grants.grant(datasource, member, actor)
                    throw DatapipelinesException(DatasourceErrorCodes.WRITE_BUSY, "injected after the grant statement")
                }
            }
        failed.code shouldBe DatasourceErrorCodes.WRITE_BUSY
        grants.isGranted(datasource, member) shouldBe false
        peer.observe(scope(member)).state shouldNotBe WorkspacePrefix.State.PENDING
        // Recovery proved non-commit: the unique cancellation (null effect fields) advances the owning marker once.
        committed(member) shouldBe before + 1

        val closed = peer.close(peer.observe(scope(member)))
        fence.members { listOf(stranger, member) } shouldBe setOf(member)
        val held = shouldThrow<DatapipelinesException> { fence.around(datasource, member) { grants.grant(datasource, member, actor) } }
        held.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        PagesErrorCodes.ALL[held.code] shouldBe 409
        grants.isGranted(datasource, member) shouldBe false
        history.read().head shouldBe closed.deployment

        val stock = PagesDatasourceGrantFence(DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4)))
        stock.around(datasource, member) { grants.grant(datasource, member, actor) } shouldBe true
        grants.isGranted(datasource, member) shouldBe true
        history.read().head shouldBe closed.deployment
    }

    @Test
    fun `a grant whose settlement fails after its commit is recovered and answered as the committed success`() {
        val fence = PagesDatasourceGrantFence(writer)
        val before = committed(member)
        fence.around(datasource, member) {
            val granted = grants.grant(datasource, member, actor)
            TransactionSynchronizationManager.registerSynchronization(
                object : TransactionSynchronization {
                    override fun afterCommit(): Unit =
                        throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "injected after the journal commit")
                },
            )
            granted
        } shouldBe true
        grants.isGranted(datasource, member) shouldBe true
        committed(member) shouldBe before + 1
        peer.observe(scope(member)).state shouldBe WorkspacePrefix.State.READY
    }

    @Test
    fun `a verified nonmember changes inside one locked transaction and stays unjoined`() {
        val rig = EnrolledWriterRig(root, jdbc, transaction)
        val head = rig.head()
        var open = false
        PagesDatasourceGrantFence(rig.writer).around(datasource, stranger) {
            open = TransactionSynchronizationManager.isActualTransactionActive()
            grants.grant(datasource, stranger, actor)
        } shouldBe true
        open shouldBe true
        grants.isGranted(datasource, stranger) shouldBe true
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
        PagesDatasourceGrantFence(rig.writer).around(datasource, stranger) {
            effects++
            grants.grant(datasource, stranger, actor)
        } shouldBe true
        effects shouldBe 1
        grants.isGranted(datasource, stranger) shouldBe true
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
                PagesDatasourceGrantFence(rig.writer).around(datasource, stranger) {
                    error("the effect must not run")
                    grants.grant(datasource, stranger, actor)
                }
            }
        refused.code shouldBe DatasourceErrorCodes.WRITE_BUSY
        refused.details shouldBe mapOf("lock_wait_seconds" to 4)
        plans shouldBe 3
        grants.isGranted(datasource, stranger) shouldBe false
        rig.state(stranger) shouldBe WorkspacePrefix.State.UNUSED
        rig.probe.insideTransaction shouldBe 0
    }

    /** #1431: an interrupted first use belongs to nobody's bulk repair; its own grant waits for the sweep. */
    @Test
    fun `a recorded first use is planned as its own member, refused while it is unresolved and granted once after recovery`() {
        val rig = EnrolledWriterRig(root, jdbc, transaction)
        val fence = PagesDatasourceGrantFence(rig.writer)
        val operation = UUID.randomUUID()
        fence.members { listOf(stranger) } shouldBe emptySet()
        // Recorded after that plan and before the bulk grant's lock: the locked recheck drops the workspace.
        transaction.execute {
            jdbc.execute(ConnectionCallback { db -> WorkspaceJournal(db).initializeFirstUse(rig.scope(stranger), 1L, operation) })
        }
        for (joined in listOf(false, true)) {
            if (joined) rig.peer.join(rig.peer.observe(rig.scope(stranger)))
            val head = rig.head()
            fence.unjoined(listOf(stranger)) shouldBe emptyList()
            fence.members { listOf(stranger) } shouldBe setOf(stranger)
            val refused =
                shouldThrow<DatapipelinesException> {
                    fence.around(datasource, stranger) {
                        error("the effect must not run")
                        grants.grant(datasource, stranger, actor)
                    }
                }
            refused.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            grants.isGranted(datasource, stranger) shouldBe false
            rig.outcomes(stranger) shouldBe emptyList()
            rig.head() shouldBe head
        }
        WorkspaceSettlement(rig.continuity, rig.peer, transaction, jdbc).resume(rig.peer.observe(rig.scope(stranger)), operation)
        fence.around(datasource, stranger) { grants.grant(datasource, stranger, actor) } shouldBe true
        fence.around(datasource, stranger) { grants.grant(datasource, stranger, actor) } shouldBe false
        grants.isGranted(datasource, stranger) shouldBe true
        rig.outcomes(stranger).take(2) shouldBe listOf(OperationOutcome.CANCELLED.name, OperationOutcome.COMMITTED.name)
        rig.probe.insideTransaction shouldBe 0
    }

    private fun scope(workspace: UUID) = ContinuityScope(identity.installation, workspace)

    private fun committed(workspace: UUID): Long =
        peer
            .ready(scope(workspace))
            .markers.metadata.committedSequence

    /** Records each class-one and class-two acquisition with whether a transaction is open; locks nothing. */
    private class Recording(
        private val acquired: MutableList<String>,
    ) : MetadataWriterGuard by MetadataWriterGuard.NONE {
        override fun prerequisites(
            keys: Collection<PrerequisiteKey>,
            busyCode: String,
        ) {
            keys.forEach { acquired += "P:${it.name}${suffix()}" }
        }

        override fun workspaces(
            workspaceIds: Collection<UUID>,
            busyCode: String,
        ) {
            workspaceIds.sorted().forEach { acquired += "W:$it${suffix()}" }
        }

        override fun <T> withinOneDeadline(
            ceiling: Duration,
            block: () -> T,
        ): T = block()

        private fun suffix() = if (TransactionSynchronizationManager.isActualTransactionActive()) "@tx" else ""
    }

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
