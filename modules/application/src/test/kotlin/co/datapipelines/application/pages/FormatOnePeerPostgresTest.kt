package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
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
 * B 536: an enrolled peer whose checked fleet file admits page format 1 only (the installation's floor is 1)
 * refuses a valid sample-bearing save with 409 page.incompatible before any reservation or draft effect,
 * while the same save on a format-2 fleet and a format-1 save on the format-1 peer both settle.
 */
class FormatOnePeerPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val formatOne = build.decodeToString().replace("\"page\": [1, 2]", "\"page\": [1, 1]").toByteArray()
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
    private val workspace = UUID.randomUUID()
    private val shape = DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID())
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
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Private')", workspace, "f1-$workspace") shouldBe 1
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
    fun `a format-1 peer refuses a sample-bearing save before reservation and keeps format-1 writes`() {
        (formatOne.contentEquals(build)) shouldBe false
        val wide = commands(build)
        wide.save(DesignEdit(shape, actor, null), SHAPE)
        ShapeReleaseService(wide).release(workspace, shape.id, expected(shape), actor)
        val narrow = commands(formatOne)
        val plain = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
        narrow.save(DesignEdit(plain, actor, null), PLAIN)
        val original = expected(plain)
        val scope = continuity.pin(workspace).scope
        val settled =
            peer
                .ready(scope)
                .markers.metadata.committedSequence
        val head = history.read().head

        val sample = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
        val refusal = shouldThrow<DatapipelinesException> { narrow.save(DesignEdit(sample, actor, null), SAMPLE) }
        refusal.code shouldBe PagesErrorCodes.PAGE_INCOMPATIBLE
        PagesErrorCodes.ALL[refusal.code] shouldBe 409
        history.read().head shouldBe head
        peer
            .ready(scope)
            .markers.metadata.committedSequence shouldBe settled
        drafts(sample) shouldBe 0
        expected(plain) shouldBe original

        wide.save(DesignEdit(sample, actor, null), SAMPLE)
        drafts(sample) shouldBe 1
        peer
            .ready(scope)
            .markers.metadata.committedSequence shouldBe settled + 1
    }

    private fun commands(capabilities: ByteArray): DesignCommands {
        val rules = DesignCompatibility(PagesCapabilities.decode(capabilities), continuity, peer)
        val writer = DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4), rules)
        return DesignCommands(writer, compilation, rules, true, RefusingProtectedSelectionPort())
    }

    private fun expected(address: DesignAddress): ExpectedDesign =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    val rows = PostgresDesignRepository(db, DesignCompatibility(PagesCapabilities.decode(build)), true)
                    val draft = requireNotNull(rows.find(address, 1))
                    ExpectedDesign(draft.version, draft.digest, draft.head.revision)
                },
            ),
        )

    private fun drafts(address: DesignAddress): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM page_versions WHERE workspace_id = ? AND object_id = ?",
                Int::class.java,
                workspace,
                address.id,
            ),
        )

    private companion object {
        val SHAPE =
            """
            {"name":"FaqEntry","fields":[
              {"id":"question","label":"Question","type":"STRING","nullable":false},
              {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
             "projections":{"public":["question","answer"],"editor":["question","answer"]}}
            """.trimIndent().toByteArray()

        val PLAIN =
            """
            {"name":"About","site":"community","route":"/about","title":"About us",
             "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent().toByteArray()

        val SAMPLE =
            """
            {"name":"Faq","site":"community","route":"/questions","title":"Questions",
             "metadata":{"description":"Synthetic questions","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"entries","component":"table@1","binding":"faq",
               "props":{"caption":"Questions","columns":[{"field":"question","label":"Question"}]}}]},
             "parameters":{},"bindings":{"faq":{"type":"faq","records":"FaqEntry@1/public","cardinality":"many","required":true}},
             "demo":{"inputs":{},"rows":{"faq":[{"question":"Synthetic question 536","answer":"Synthetic answer"}]}}}
            """.trimIndent().toByteArray(Charsets.UTF_8)
    }
}
