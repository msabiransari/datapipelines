package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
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
import java.util.UUID

/**
 * A2 disabled-site creation: refused with 409 page.enrollment_required before enrollment; on an enrolled installation
 * the first site of a never-joined workspace is its first witnessed write and settles one operation whose receipt
 * carries revision 1; a taken or malformed name and a held workspace are refused before any reservation or row.
 */
class SiteCommandsPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val workspace = UUID.randomUUID()
    private lateinit var history: DirectoryWitness
    private lateinit var peer: WorkspaceAuthority
    private lateinit var continuity: WorkspaceContinuity

    @BeforeEach
    fun enroll() {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Private')", workspace, "st-$workspace") shouldBe 1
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
    fun `a stock installation refuses site creation with enrollment required and writes nothing`() {
        val stock =
            SiteCommands(DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4)), PagesWriterInventory.empty())
        val refusal = shouldThrow<DatapipelinesException> { stock.createDisabled(workspace, "community") }
        refusal.code shouldBe PagesErrorCodes.PAGE_ENROLLMENT_REQUIRED
        PagesErrorCodes.ALL[refusal.code] shouldBe 409
        sites() shouldBe 0
        operations() shouldBe 0
    }

    @Test
    fun `the first site of a never-joined workspace settles one operation carrying its revision`() {
        val commands = enrolled()
        val head = history.read().head
        val created = commands.createDisabled(workspace, "community")
        created.revision shouldBe 1L
        val scope = continuity.pin(workspace).scope
        peer
            .ready(scope)
            .markers.metadata.committedSequence shouldBe 1L
        (history.read().head == head) shouldBe false
        val row = jdbc.queryForMap("SELECT workspace_id, name, enabled, revision FROM sites WHERE id = ?", created.id)
        row shouldBe mapOf("workspace_id" to workspace, "name" to "community", "enabled" to false, "revision" to 1L)
        val receipt =
            jdbc.queryForMap(
                "SELECT status, resulting_site_revision FROM site_operations WHERE workspace_id = ? AND reserved_sequence = 1",
                workspace,
            )
        receipt shouldBe mapOf("status" to "COMMITTED", "resulting_site_revision" to 1L)

        val second = commands.createDisabled(workspace, "partners")
        (second.id == created.id) shouldBe false
        peer
            .ready(scope)
            .markers.metadata.committedSequence shouldBe 2L
        sites() shouldBe 2
    }

    @Test
    fun `a taken or malformed name and a held workspace leave the witness and the rows unchanged`() {
        val commands = enrolled()
        commands.createDisabled(workspace, "community")
        val scope = continuity.pin(workspace).scope
        val head = history.read().head
        val taken = shouldThrow<DatapipelinesException> { commands.createDisabled(workspace, "community") }
        taken.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        for (name in listOf("", "Community", "-community", "a".repeat(64), "com munity")) {
            val malformed = shouldThrow<DatapipelinesException> { commands.createDisabled(workspace, name) }
            malformed.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
            PagesErrorCodes.ALL[malformed.code] shouldBe 400
        }
        history.read().head shouldBe head
        peer
            .ready(scope)
            .markers.metadata.committedSequence shouldBe 1L

        val closed = peer.close(peer.observe(scope))
        val held = shouldThrow<DatapipelinesException> { commands.createDisabled(workspace, "partners") }
        held.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        history.read().head shouldBe closed.deployment
        sites() shouldBe 1
        operations() shouldBe 1
    }

    private fun enrolled(): SiteCommands {
        val rules = DesignCompatibility(PagesCapabilities.decode(build), continuity, peer)
        return SiteCommands(
            DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4), rules),
            PagesWriterInventory.empty(),
        )
    }

    private fun sites(): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM sites WHERE workspace_id = ?", Int::class.java, workspace))

    private fun operations(): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM site_operations WHERE workspace_id = ?", Int::class.java, workspace))
}
