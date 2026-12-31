package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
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
import co.datapipelines.pages.witness.WitnessReconstruction
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.NavigationRequest
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.ReadLens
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
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * Original line 459 (B 324/400 and I 269 against B 245/402–404 and I 331), directory backend: a shared restore fences
 * every workspace, including one that never joined and one joined only by private design. Neither has a site, so
 * neither can reach the same-workspace site that release requires: private design reads, the first save and site
 * creation are all refused with 409 page.recovery_hold under the one held generation, and the witness is unchanged.
 * The stock reader of the same rows is unaffected.
 */
class SitelessHoldPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val compilation =
        DesignCompilation(
            Pages.compiler(),
            mockk<PipelineRepository>(),
            ClosedDesignReader(),
            DesignLimits(),
            PagesPresentations.productionDefault(null),
        )
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val actor = UUID.randomUUID()
    private val designed = UUID.randomUUID()
    private val virgin = UUID.randomUUID()
    private lateinit var history: DirectoryWitness
    private lateinit var peer: WorkspaceAuthority
    private lateinit var continuity: WorkspaceContinuity

    @BeforeEach
    fun enroll() {
        SharedPostgres.insertHumanUser(
            jdbc = jdbc,
            id = actor,
            email = "$actor@example.invalid",
            displayName = "Designer",
            provider = "test",
            providerSubject = actor.toString(),
            isActive = true,
            isAdmin = true,
        )
        for (id in listOf(designed, virgin)) {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Private')", id, "sh-$id") shouldBe 1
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
    }

    @Test
    fun `a shared restore holds both site-less histories and neither can reach a site`() {
        val rules = DesignCompatibility(PagesCapabilities.decode(build), continuity, peer)
        val writer = DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4), rules)
        val commands = DesignCommands(writer, compilation, rules, true, RefusingProtectedSelectionPort())
        val sites = SiteCommands(writer, PagesWriterInventory.empty())
        val shape = DesignAddress(designed, DesignKind.SHAPE, UUID.randomUUID())
        commands.save(DesignEdit(shape, actor, null), SHAPE)
        observe(designed).state shouldBe WorkspacePrefix.State.READY
        observe(virgin).state shouldBe WorkspacePrefix.State.UNUSED

        val receipt = WitnessReconstruction(history).rebuild(history.read().head, 2L, "deployment_owner")
        receipt.held shouldBe setOf(designed)
        val head = history.read().head
        val browser = DesignBrowser(jdbc, true, continuity)
        for (workspace in listOf(designed, virgin)) {
            val prefix = observe(workspace)
            prefix.state shouldBe WorkspacePrefix.State.HELD
            prefix.holdGeneration shouldBe receipt.generation
            refused { browser.count(workspace) }
            refused { browser.navigation(NavigationRequest(workspace, ReadLens.Everything, "", "", null)) }
            refused { commands.save(DesignEdit(DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID()), actor, null), SHAPE) }
            refused { sites.createDisabled(workspace, "community") }
        }
        refused { commands.save(DesignEdit(shape, actor, null), SHAPE) }
        history.read().head shouldBe head
        count("SELECT count(*) FROM sites WHERE workspace_id IN (?, ?)") shouldBe 0
        count("SELECT count(*) FROM site_continuity WHERE workspace_id = ?", virgin) shouldBe 0
        count("SELECT count(*) FROM site_operations WHERE workspace_id = ?", virgin) shouldBe 0
        DesignBrowser(jdbc, true).count(designed) shouldBe 0
        count("SELECT count(*) FROM shape_versions WHERE workspace_id = ?", designed) shouldBe 1
    }

    /** #1431: the same restore over a first use that stopped before and after its membership was witnessed. */
    @Test
    fun `a shared restore holds an interrupted first use as it stands and nothing resumes it`() {
        val rules = DesignCompatibility(PagesCapabilities.decode(build), continuity, peer)
        val writer = DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4), rules)
        val commands = DesignCommands(writer, compilation, rules, true, RefusingProtectedSelectionPort())
        val records = listOf(designed, virgin).associateWith { UUID.randomUUID() }
        for ((id, operation) in records) {
            transaction.execute {
                jdbc.execute(
                    ConnectionCallback { db ->
                        WorkspaceJournal(db).initializeFirstUse(ContinuityScope(identity.installation, id), 1L, operation)
                    },
                )
            }
        }
        peer.join(observe(designed))

        val receipt = WitnessReconstruction(history).rebuild(history.read().head, 2L, "deployment_owner")
        receipt.held shouldBe setOf(designed)
        val head = history.read().head
        val browser = DesignBrowser(jdbc, true, continuity)
        var now = 0L
        val sweep = PagesRecoverySweep(rules, transaction, jdbc, Duration.ofSeconds(1), BATCH, clock = { now })
        repeat(3) {
            sweep.tick().let { listOf(it.recovered, it.deferred) } shouldBe listOf(0, 0)
            now += Duration.ofSeconds(2).toNanos()
        }
        for ((workspace, operation) in records) {
            observe(workspace).state shouldBe WorkspacePrefix.State.HELD
            observe(workspace).holdGeneration shouldBe receipt.generation
            refused { browser.count(workspace) }
            refused { commands.save(DesignEdit(DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID()), actor, null), SHAPE) }
            count("SELECT count(*) FROM site_operations WHERE workspace_id = ?", workspace) shouldBe 0
            val kept = "SELECT first_use_operation_id FROM site_continuity WHERE workspace_id = ?"
            jdbc.queryForObject(kept, UUID::class.java, workspace) shouldBe operation
        }
        history.read().head shouldBe head
    }

    private fun observe(workspace: UUID): WorkspacePrefix = peer.observe(ContinuityScope(identity.installation, workspace))

    private fun refused(action: () -> Any) {
        val refusal = shouldThrow<DatapipelinesException> { action() }
        refusal.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        PagesErrorCodes.ALL[refusal.code] shouldBe 409
    }

    private fun count(
        sql: String,
        vararg only: UUID,
    ): Int {
        val arguments: Array<Any> = if (only.isEmpty()) arrayOf(designed, virgin) else arrayOf(*only)
        return checkNotNull(jdbc.queryForObject(sql, Int::class.java, *arguments))
    }

    private companion object {
        const val BATCH = 100
        val SHAPE =
            """
            {"name":"FaqEntry","fields":[
              {"id":"question","label":"Question","type":"STRING","nullable":false},
              {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
             "projections":{"public":["question","answer"],"editor":["question","answer"]}}
            """.trimIndent().toByteArray()
    }
}
