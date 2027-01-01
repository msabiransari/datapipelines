package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignTransition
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
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessHead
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
 * B 537/554 through the in-process writer on an enrolled installation: purge, discard and restore each settle exactly
 * one witnessed operation and never touch the enrollment seed (the floor is derived only at enrollment); a refused
 * shape removal and every verb under a hold leave the witness, the settled sequence and the rows unchanged.
 */
class EnrolledLifecycleVerbsPostgresTest {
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
    private val workspace = UUID.randomUUID()
    private val shape = DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID())
    private val faq = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
    private val about = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
    private lateinit var history: DirectoryWitness
    private lateinit var peer: WorkspaceAuthority
    private lateinit var continuity: WorkspaceContinuity
    private lateinit var commands: DesignCommands
    private lateinit var writer: DesignWriter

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
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Private')", workspace, "lv-$workspace") shouldBe 1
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
        commands = DesignCommands(writer, compilation, rules, true, RefusingProtectedSelectionPort())
    }

    @Test
    fun `each lifecycle verb settles one operation and a refused removal settles none`() {
        val seed = seed()
        commands.save(DesignEdit(shape, actor, null), SHAPE)
        ShapeReleaseService(commands).release(workspace, shape.id, expected(shape, 1), actor)
        commands.save(DesignEdit(faq, actor, null), FAQ)
        PageReleaseService(commands).release(workspace, faq.id, expected(faq, 1), actor)
        commands.save(DesignEdit(about, actor, null), page("/about"))
        PageReleaseService(commands).release(workspace, about.id, expected(about, 1), actor)
        commands.save(DesignEdit(about, actor, null), page("/about-us"))
        statuses(about) shouldBe listOf("RELEASED", "DRAFT")
        val scope = continuity.pin(workspace).scope
        var settled =
            peer
                .ready(scope)
                .markers.metadata.committedSequence
        settled shouldBe 7L

        commands.change(about, expected(about, 2), DesignTransition.PURGE, actor).currentVersion shouldBe 1
        statuses(about) shouldBe listOf("RELEASED")
        peer
            .ready(scope)
            .markers.metadata.committedSequence shouldBe ++settled

        val head = history.read().head
        val pinned = expected(shape, 1)
        for (removal in listOf(DesignTransition.DISCARD, DesignTransition.PURGE)) {
            val refusal = shouldThrow<DatapipelinesException> { commands.change(shape, pinned, removal, actor) }
            refusal.code shouldBe PagesErrorCodes.SHAPE_CONFLICT
        }
        history.read().head shouldBe head
        peer
            .ready(scope)
            .markers.metadata.committedSequence shouldBe settled
        statuses(shape) shouldBe listOf("RELEASED")

        commands.change(faq, expected(faq, 1), DesignTransition.DISCARD, actor).currentVersion shouldBe null
        peer
            .ready(scope)
            .markers.metadata.committedSequence shouldBe ++settled
        commands.change(faq, expected(faq, 1), DesignTransition.RESTORE, actor).currentVersion shouldBe 1
        peer
            .ready(scope)
            .markers.metadata.committedSequence shouldBe ++settled
        statuses(faq) shouldBe listOf("RELEASED")
        seed() shouldBe seed
    }

    @Test
    fun `under a hold no lifecycle verb reaches the rows or the witness`() {
        commands.save(DesignEdit(about, actor, null), page("/about"))
        PageReleaseService(commands).release(workspace, about.id, expected(about, 1), actor)
        commands.save(DesignEdit(about, actor, null), page("/about-us"))
        val released = expected(about, 1)
        val draft = expected(about, 2)
        val closed = peer.close(peer.observe(continuity.pin(workspace).scope))
        val attempts =
            listOf(
                DesignTransition.PURGE to draft,
                DesignTransition.DISCARD to released,
                DesignTransition.SWITCH to draft,
            )
        for ((operation, target) in attempts) {
            val refusal = shouldThrow<DatapipelinesException> { commands.change(about, target, operation, actor) }
            refusal.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
            PagesErrorCodes.ALL[refusal.code] shouldBe 409
        }
        statuses(about) shouldBe listOf("RELEASED", "DRAFT")
        history.read().head shouldBe closed.deployment
    }

    @Test
    fun `a version a site retains is never discarded or purged, and removing the retention admits the removal`() {
        commands.save(DesignEdit(about, actor, null), page("/about"))
        PageReleaseService(commands).release(workspace, about.id, expected(about, 1), actor)
        commands.save(DesignEdit(shape, actor, null), SHAPE)
        ShapeReleaseService(commands).release(workspace, shape.id, expected(shape, 1), actor)
        val site = UUID.randomUUID()
        // A disabled site whose inactive route still retains the page and whose editor mapping retains the shape.
        writer.site(workspace, {}) { db ->
            db.createStatement().use {
                it.executeUpdate(
                    "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                        "VALUES ('$site', '$workspace', 'paused', false, 1, '{}', '{}')",
                )
                it.executeUpdate(
                    "INSERT INTO site_routes VALUES ('$workspace', '$site', '${about.id}', 1, '/about', '/about', false)",
                )
                it.executeUpdate("INSERT INTO site_editor_shapes VALUES ('$workspace', '$site', 'faq', '${shape.id}', 1)")
            }
            1L
        }
        val scope = continuity.pin(workspace).scope
        val settled =
            peer
                .ready(scope)
                .markers.metadata.committedSequence
        val head = history.read().head
        for ((address, code) in listOf(about to PagesErrorCodes.PAGE_CONFLICT, shape to PagesErrorCodes.SHAPE_CONFLICT)) {
            for (removal in listOf(DesignTransition.DISCARD, DesignTransition.PURGE)) {
                shouldThrow<DatapipelinesException> { commands.change(address, expected(address, 1), removal, actor) }.code shouldBe code
            }
            statuses(address) shouldBe listOf("RELEASED")
        }
        history.read().head shouldBe head
        peer
            .ready(scope)
            .markers.metadata.committedSequence shouldBe settled

        writer.site(workspace, {}) { db ->
            db.createStatement().use {
                it.executeUpdate("DELETE FROM site_routes WHERE site_id = '$site'")
                it.executeUpdate("DELETE FROM site_editor_shapes WHERE site_id = '$site'")
            }
            2L
        }
        commands.change(about, expected(about, 1), DesignTransition.DISCARD, actor).currentVersion shouldBe null
        commands.change(shape, expected(shape, 1), DesignTransition.DISCARD, actor).currentVersion shouldBe null
        statuses(about) shouldBe listOf("DISCARDED")
        statuses(shape) shouldBe listOf("DISCARDED")
    }

    /** The enrollment seed is the first witnessed entry; its head and payload never change after enrollment. */
    private fun seed(): Pair<WitnessHead, String> {
        val entries = mutableListOf<WitnessEntry>()
        history.replay { entries += it }
        val first = entries.minBy { it.head.sequence }
        return first.head to first.payload.decodeToString()
    }

    private fun expected(
        address: DesignAddress,
        version: Int,
    ): ExpectedDesign =
        checkNotNull(
            transaction.execute {
                jdbc.execute(
                    ConnectionCallback { db ->
                        val rows = PostgresDesignRepository(db, DesignCompatibility(PagesCapabilities.decode(build)), true)
                        val stored = requireNotNull(rows.find(address, version))
                        ExpectedDesign(stored.version, stored.digest, requireNotNull(rows.lock(address)).revision)
                    },
                )
            },
        )

    private fun statuses(address: DesignAddress): List<String> {
        val table = if (address.kind == DesignKind.PAGE) "page_versions" else "shape_versions"
        return jdbc
            .queryForList(
                "SELECT status FROM $table WHERE workspace_id = ? AND object_id = ? ORDER BY version",
                String::class.java,
                workspace,
                address.id,
            ).map { checkNotNull(it) }
    }

    private companion object {
        val SHAPE =
            """
            {"name":"FaqEntry","fields":[
              {"id":"question","label":"Question","type":"STRING","nullable":false},
              {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
             "projections":{"public":["question","answer"],"editor":["question","answer"]}}
            """.trimIndent().toByteArray()

        val FAQ =
            """
            {"name":"Faq","site":"community","route":"/questions","title":"Questions",
             "metadata":{"description":"Synthetic questions","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"entries","component":"table@1","binding":"faq",
               "props":{"caption":"Questions","columns":[{"field":"question","label":"Question"}]}}]},
             "parameters":{},"bindings":{"faq":{"type":"faq","records":"FaqEntry@1/public","cardinality":"many","required":true}},
             "demo":{"inputs":{},"rows":{"faq":[{"question":"Synthetic question 537","answer":"Synthetic answer"}]}}}
            """.trimIndent().toByteArray(Charsets.UTF_8)

        fun page(route: String): ByteArray =
            """
            {"name":"About","site":"community","route":"$route","title":"About us",
             "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent().toByteArray()
    }
}
