package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.datasources.DatasourceErrorCodes
import co.datapipelines.datasources.DatasourceGrantRepository
import co.datapipelines.datasources.DatasourceWriteGuarding
import co.datapipelines.datasources.DefinitionSetChanged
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
import java.time.Duration
import java.util.UUID

/**
 * A2 platform roots, datasource definition writes (original lines 251-275: DatasourcesController and the partial's
 * create/update/delete, bootstrap entries and the managed-lake sync all reach `DatasourceWriteGuarding.definition`): on
 * an enrolled installation the outermost definition write is ONE operation over the datasource's owner and every
 * grantee. Every affected member is reserved before the metadata transaction and settles one sequence after it, the
 * nested grant of a registration joins the same operation, a failure between the two writes commits neither, a hold or
 * pending continuity of any affected member refuses before any reservation, a set that changes under the key replans,
 * nonmembers take zero reservations and a stock installation runs the write unchanged.
 */
class DatasourceDefinitionFencePostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val named = NamedParameterJdbcTemplate(jdbc)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val acquired = mutableListOf<String>()
    private val recording = Recording(acquired)
    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val actor = UUID.randomUUID()
    private val owner = UUID.randomUUID()
    private val grantee = UUID.randomUUID()
    private val stranger = UUID.randomUUID()
    private val datasource = "df-${UUID.randomUUID().toString().take(8)}"
    private lateinit var history: DirectoryWitness
    private lateinit var peer: WorkspaceAuthority
    private lateinit var continuity: WorkspaceContinuity
    private lateinit var writer: DesignWriter
    private lateinit var writes: DatasourceWriteGuarding
    private lateinit var grants: DatasourceGrantRepository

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
        for (id in listOf(owner, grantee, stranger)) {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Private')", id, "df-$id") shouldBe 1
        }
        insertDatasource(datasource, owner)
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
        val fence = PagesDatasourceGrantFence(writer)
        writes = DatasourceWriteGuarding(named, transaction, recording) { fence }
        grants = DatasourceGrantRepository(named, writes)
        val compilation =
            DesignCompilation(
                Pages.compiler(),
                mockk<PipelineRepository>(),
                ClosedDesignReader(),
                DesignLimits(),
                PagesPresentations.productionDefault(null),
            )
        val commands = DesignCommands(writer, compilation, rules, true, RefusingProtectedSelectionPort())
        for (id in listOf(
            owner,
            grantee,
        )) {
            commands.save(DesignEdit(DesignAddress(id, DesignKind.SHAPE, UUID.randomUUID()), actor, null), SHAPE)
        }
        jdbc.update(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) VALUES (?, ?, ?), (?, ?, ?)",
            datasource,
            grantee,
            actor,
            datasource,
            stranger,
            actor,
        ) shouldBe 2
    }

    @Test
    fun `a definition write is one operation over the owner and every grantee, under the platform lock order`() {
        val before = listOf(committed(owner), committed(grantee))
        val head = { snapshot(stranger) }
        val strangerBefore = head()
        acquired.clear()
        writes.definition(datasource) {
            peer.observe(scope(owner)).state shouldBe WorkspacePrefix.State.PENDING
            peer.observe(scope(grantee)).state shouldBe WorkspacePrefix.State.PENDING
            acquired += "effect"
            rename(datasource, "Renamed")
        } shouldBe 1
        listOf(committed(owner), committed(grantee)) shouldBe before.map { it + 1 }
        displayName(datasource) shouldBe "Renamed"
        head() shouldBe strangerBefore
        peer.observe(scope(stranger)).state shouldBe WorkspacePrefix.State.UNUSED
        val sorted = listOf(owner, grantee, stranger).sorted().map { "W:$it@tx" }
        val effect = acquired.indexOf("effect")
        // Inside the one journal transaction: the fence's guard (key, every affected workspace sorted), then the definition
        // writer's own re-entry; nothing is acquired outside a transaction.
        val group = listOf("P:$datasource@tx") + sorted
        acquired.subList(effect - 2 * group.size, effect) shouldBe group + group
        acquired.none { !it.endsWith("@tx") && it != "effect" } shouldBe true
    }

    @Test
    fun `a registration and its grant commit together, and a failure between them commits neither`() {
        val created = "dn-${UUID.randomUUID().toString().take(8)}"
        val before = committed(owner)
        writes.definition(created, listOf(owner)) {
            insertDatasource(created, owner)
            grants.grantOnRegistration(created, owner, actor)
        }
        committed(owner) shouldBe before + 1
        grants.isGranted(created, owner) shouldBe true

        val failing = "dx-${UUID.randomUUID().toString().take(8)}"
        val failed =
            shouldThrow<DatapipelinesException> {
                writes.definition(failing, listOf(owner)) {
                    insertDatasource(failing, owner)
                    throw DatapipelinesException(DatasourceErrorCodes.WRITE_BUSY, "injected after save, before the grant")
                }
            }
        failed.code shouldBe DatasourceErrorCodes.WRITE_BUSY
        exists(failing) shouldBe false
        grants.isGranted(failing, owner) shouldBe false
        // Recovery proved non-commit and appended the one cancellation; nothing is left pending.
        committed(owner) shouldBe before + 2
        peer.observe(scope(owner)).state shouldBe WorkspacePrefix.State.READY
    }

    @Test
    fun `a multi-workspace change whose settlement fails after its commit is answered as the committed change`() {
        val before = listOf(committed(owner), committed(grantee))
        writes.definition(datasource) {
            val renamed = rename(datasource, "Committed")
            TransactionSynchronizationManager.registerSynchronization(
                object : org.springframework.transaction.support.TransactionSynchronization {
                    override fun afterCommit(): Unit =
                        throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "injected after the journal commit")
                },
            )
            renamed
        } shouldBe 1
        displayName(datasource) shouldBe "Committed"
        listOf(committed(owner), committed(grantee)) shouldBe before.map { it + 1 }
        peer.observe(scope(owner)).state shouldBe WorkspacePrefix.State.READY
        peer.observe(scope(grantee)).state shouldBe WorkspacePrefix.State.READY
    }

    @Test
    fun `a held or pending affected member refuses before any reservation and nothing is written`() {
        val settlement = WorkspaceSettlement(continuity, peer, transaction, jdbc)
        val pending = settlement.reserve(continuity.pin(grantee), UUID.randomUUID()) {}
        val ownerBefore = snapshot(owner)
        val busy = shouldThrow<DatapipelinesException> { writes.definition(datasource) { rename(datasource, "Busy") } }
        busy.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        PagesErrorCodes.ALL[busy.code] shouldBe 503
        displayName(datasource) shouldBe "Original"
        snapshot(owner) shouldBe ownerBefore
        settlement.write(pending, {}) { null }

        val closed = peer.close(peer.observe(scope(grantee)))
        val ownerHead = snapshot(owner)
        val held = shouldThrow<DatapipelinesException> { writes.definition(datasource) { rename(datasource, "Held") } }
        held.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        PagesErrorCodes.ALL[held.code] shouldBe 409
        displayName(datasource) shouldBe "Original"
        snapshot(owner) shouldBe ownerHead
        history.read().head shouldBe closed.deployment
    }

    @Test
    fun `a set that changes under the key replans, a nested write joins, and stock runs unchanged`() {
        val fence = PagesDatasourceGrantFence(writer)
        val before = committed(owner)
        var attempts = 0
        fence.definition(datasource, { setOf(owner) }) { planned ->
            attempts++
            planned shouldBe setOf(owner)
            if (attempts == 1) throw DefinitionSetChanged()
            rename(datasource, "Replanned")
        } shouldBe 1
        attempts shouldBe 2
        // The first attempt's reservation was cancelled, the second committed.
        committed(owner) shouldBe before + 2
        val refused =
            shouldThrow<DatapipelinesException> { fence.definition(datasource, { setOf(owner) }) { throw DefinitionSetChanged() } }
        refused.code shouldBe DatasourceErrorCodes.WRITE_BUSY
        peer.observe(scope(owner)).state shouldBe WorkspacePrefix.State.READY

        val nestedBefore = committed(grantee)
        writes.definition(datasource) { writes.definition(datasource) { rename(datasource, "Nested") } } shouldBe 1
        committed(grantee) shouldBe nestedBefore + 1

        val stockWriter = DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4))
        val stock = DatasourceWriteGuarding(named, transaction, MetadataWriterGuard.NONE) { PagesDatasourceGrantFence(stockWriter) }
        val head = history.read().head
        PagesDatasourceGrantFence(stockWriter).definition(datasource, { error("stock plans nothing") }) { listOf(it) } shouldBe listOf(null)
        stock.definition(datasource) { rename(datasource, "Stock") } shouldBe 1
        displayName(datasource) shouldBe "Stock"
        history.read().head shouldBe head
    }

    private fun insertDatasource(
        name: String,
        ownerId: UUID,
    ) {
        jdbc.update(
            "INSERT INTO datasources (name, display_name, dialect, jdbc_url, credential_kind, created_by, owner_workspace_id) " +
                "VALUES (?, 'Original', 'LAKE', 'jdbc:duckdb:', 'none', ?, ?)",
            name,
            actor,
            ownerId,
        ) shouldBe 1
    }

    private fun rename(
        name: String,
        display: String,
    ): Int = jdbc.update("UPDATE datasources SET display_name = ? WHERE name = ?", display, name)

    private fun displayName(name: String): String =
        checkNotNull(jdbc.queryForObject("SELECT display_name FROM datasources WHERE name = ?", String::class.java, name))

    private fun exists(name: String): Boolean =
        checkNotNull(jdbc.queryForObject("SELECT COUNT(*) FROM datasources WHERE name = ?", Int::class.java, name)) > 0

    private fun snapshot(workspace: UUID): List<Any?> =
        peer.observe(scope(workspace)).let {
            listOf(it.state, it.position, it.markers, it.pending)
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
