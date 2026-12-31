package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DesignPromotableFamily
import co.datapipelines.application.promotion.DesignReceiveFence
import co.datapipelines.application.promotion.DesignTransferStorage
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.PostgresDesignRepository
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
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * A2 receive fence (I 215/223): a page or shape promotion step on an enrolled receiver runs through the real transfer
 * storage inside its own transaction, under one workspace reservation taken outside it. A first step joins a
 * never-joined workspace; each step settles one operation; a held receiver refuses before any row; a step refused
 * after its insert rolls back and recovers its reservation; another family's step never touches the witness.
 */
class DesignReceiveFencePostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val stockRules = DesignCompatibility(PagesCapabilities.verifyBuild(build))
    private val pipelines = mockk<PipelineRepository>()
    private val compilation =
        DesignCompilation(Pages.compiler(), pipelines, ClosedDesignReader(), DesignLimits(), PagesPresentations.productionDefault(null))
    private val stockWriter = DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4))
    private val stock = DesignCommands(stockWriter, compilation, stockRules, true, RefusingProtectedSelectionPort())
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val actor = UUID.randomUUID()
    private val sender = UUID.randomUUID()
    private val receiver = UUID.randomUUID()
    private val scope = OwnerScope.Workspace(receiver)
    private lateinit var history: DirectoryWitness
    private lateinit var peer: WorkspaceAuthority
    private lateinit var fence: DesignReceiveFence
    private lateinit var family: DesignPromotableFamily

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
        for (id in listOf(sender, receiver)) {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Private')", id, "rf-$id") shouldBe 1
        }
        val journal = Files.createDirectory(root.resolve("journal"))
        Files.createFile(journal.resolve("writer.lock"))
        history = DirectoryWitness(journal, identity)
        history.provision(1L, "enrolled".toByteArray())
        peer = WorkspaceAuthority(history)
        val continuity =
            WorkspaceContinuity(
                identity.installation,
                peer::observe,
                { key ->
                    val snapshot = ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }
                    checkNotNull(jdbc.execute(snapshot))
                },
            )
        val rules = DesignCompatibility(PagesCapabilities.decode(build), continuity, peer)
        val writer = DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4), rules)
        val commands = DesignCommands(writer, compilation, rules, true, RefusingProtectedSelectionPort())
        fence = DesignReceiveFence(writer)
        family =
            DesignPromotableFamily(
                BuiltInPromotableFamilies.SHAPE,
                DesignTransferStorage(DesignKind.SHAPE, jdbc, commands, writer, rules),
                pipelines,
            )
    }

    @Test
    fun `each enrolled receive step settles one operation and the first joins the workspace`() {
        val design = released()
        observe().state shouldBe WorkspacePrefix.State.UNUSED
        val key = family.identity(scope, design)
        val stored = fence.around(receiver, BuiltInPromotableFamilies.SHAPE.key) { save(design) }
        (stored is SaveOutcome.Added) shouldBe true
        observe().state shouldBe WorkspacePrefix.State.READY
        committed() shouldBe 1L
        val pointed = fence.around(receiver, BuiltInPromotableFamilies.SHAPE.key) { point(key) }
        pointed shouldBe true
        committed() shouldBe 2L
        family.storage.findPointer(scope, key)?.currentVersion shouldBe 1
        val head = history.read().head
        fence.around(receiver, FamilyKey.API_ENDPOINT) { "unfenced" } shouldBe "unfenced"
        history.read().head shouldBe head
    }

    @Test
    fun `a held receiver and a refused step leave no row and no pending reservation`() {
        val design = released()
        val key = family.identity(scope, design)
        val refused =
            shouldThrow<DatapipelinesException> {
                fence.around(receiver, BuiltInPromotableFamilies.SHAPE.key) {
                    save(design)
                    throw DatapipelinesException(PagesErrorCodes.SHAPE_CONFLICT, "Refused after the insert")
                }
            }
        refused.code shouldBe PagesErrorCodes.SHAPE_CONFLICT
        family.storage.findStoredVersion(scope, key, 1) shouldBe null
        (observe().state == WorkspacePrefix.State.PENDING) shouldBe false
        observe().pending shouldBe null

        val closed = peer.close(peer.observe(ContinuityScope(identity.installation, receiver)))
        val held = shouldThrow<DatapipelinesException> { fence.around(receiver, BuiltInPromotableFamilies.SHAPE.key) { save(design) } }
        held.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        family.storage.findStoredVersion(scope, key, 1) shouldBe null
        history.read().head shouldBe closed.deployment
    }

    private fun save(design: PortableDesign): SaveOutcome =
        checkNotNull(
            transaction.execute {
                val key = family.identity(scope, design)
                family.storage.lockForSave(scope, listOf(key))
                family.storage.saveRelease(SaveContext(scope, actor), design, design.digest)
            },
        )

    private fun point(key: co.datapipelines.dependencies.ScopedObjectKey): Boolean =
        checkNotNull(transaction.execute { family.storage.setPointerIfNone(scope, key, 1) })

    private fun released(): PortableDesign {
        val address = DesignAddress(sender, DesignKind.SHAPE, UUID.randomUUID())
        stock.save(DesignEdit(address, actor, null), SHAPE)
        val expected =
            checkNotNull(
                transaction.execute {
                    jdbc.execute(
                        ConnectionCallback { db ->
                            val rows = PostgresDesignRepository(db, stockRules, true)
                            val draft = requireNotNull(rows.find(address, 1))
                            ExpectedDesign(draft.version, draft.digest, requireNotNull(rows.lock(address)).revision)
                        },
                    )
                },
            )
        ShapeReleaseService(stock).release(sender, address.id, expected, actor)
        val original = stock.portable(address, 1)
        val format = original.schemaFormat
        return family.decode(family.encode(original, format), format, CodecLimits())
    }

    private fun observe(): WorkspacePrefix = peer.observe(ContinuityScope(identity.installation, receiver))

    private fun committed(): Long =
        peer
            .ready(ContinuityScope(identity.installation, receiver))
            .markers.metadata.committedSequence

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
