package co.datapipelines.web.datasources

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignFleetFence
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.PagesDatasourceGrantFence
import co.datapipelines.application.pages.WorkspaceSettlement
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceGrantRepository
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DatasourceWriteGuarding
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.api.ApiExceptionHandler
import co.datapipelines.web.ui.ActorNames
import co.datapipelines.web.ui.DatasourceGrantsPartialController
import co.datapipelines.web.ui.UiExceptionHandler
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * #1349 A1 (original line 271, open item R3-1): explicit grant and revoke through the real REST handler and the real UI
 * partial, over their production mappings and advices, on an enrolled operational workspace. Each change settles exactly
 * one witnessed operation, which a second peer reading the same journal confirms; a held member refuses with 409
 * page.recovery_hold through both entries, a pending one with 503 page.unavailable, and neither writes the grant or
 * the journal. The installation's enrollment is a directory witness with a real metadata participant; the Spring
 * security chain and the role check are not in this harness (RoleWalkE2eTest owns them).
 */
class DatasourceGrantsEnrolledHttpPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val actor = UUID.randomUUID()
    private val member = UUID.randomUUID()
    private val memberName = "gh-${member.toString().take(8)}"
    private val datasource = "gh-${UUID.randomUUID().toString().take(8)}"
    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private lateinit var journal: Path
    private lateinit var history: DirectoryWitness
    private lateinit var peer: WorkspaceAuthority
    private lateinit var continuity: WorkspaceContinuity
    private lateinit var grants: DatasourceGrantRepository
    private lateinit var mvc: MockMvc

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
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Member')", member, memberName) shouldBe 1
        jdbc.update(
            "INSERT INTO datasources (name, display_name, dialect, jdbc_url, credential_kind, created_by) " +
                "VALUES (?, 'Granted', 'POSTGRES', 'jdbc:postgresql://db.invalid/x', 'none', ?)",
            datasource,
            actor,
        ) shouldBe 1
        journal = Files.createDirectory(root.resolve("journal"))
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
        val settlement = WorkspaceSettlement(continuity, peer, transaction, jdbc)
        settlement.write(settlement.reserve(continuity.pin(member), UUID.randomUUID()) {}, {}) { null }
        val sql = NamedParameterJdbcTemplate(jdbc)
        grants = DatasourceGrantRepository(sql, DatasourceWriteGuarding(sql, transaction, MetadataWriterGuard.NONE))
        val rules = DesignCompatibility(PagesCapabilities.decode(build), continuity, peer)
        val fence = PagesDatasourceGrantFence(DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4), rules))
        val registry = mockk<DatasourceRegistry>()
        val row = mockk<Datasource>(relaxed = true)
        every { row.dialect } returns Dialect.POSTGRES
        every { row.name } returns datasource
        every { registry.get(datasource) } returns row
        val workspaces = mockk<WorkspaceService>(relaxed = true)
        every { workspaces.read(any(), memberName) } returns
            Workspace(member, memberName, "Member", false, actor, false, Instant.EPOCH)
        val audit = mockk<AuditLogger>(relaxed = true)
        mvc =
            MockMvcBuilders
                .standaloneSetup(
                    DatasourceGrantsController(registry, workspaces, grants, audit, fence),
                    DatasourceGrantsPartialController(registry, workspaces, grants, mockk<ActorNames>(relaxed = true), audit, fence),
                ).setControllerAdvice(UiExceptionHandler(), ApiExceptionHandler())
                .build()
        val principal = AuthenticatedPrincipal(actor, "$actor@example.invalid", "Admin", AuthMethod.OIDC, superAdmin = true)
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    @Test
    fun `grant and revoke through REST and the partial each settle one operation a second peer reads`() {
        val rest = "/api/v1/datasources/$datasource/grants/$memberName"
        val partial = "/partials/datasources/$datasource/grants"
        val start = secondPeer()
        mvc
            .post(rest)
            .andReturn()
            .response.status shouldBe 200
        granted() shouldBe true
        secondPeer() shouldBe start + 1
        mvc
            .delete(rest)
            .andReturn()
            .response.status shouldBe 204
        granted() shouldBe false
        secondPeer() shouldBe start + 2
        mvc
            .post(partial) { param("workspace", memberName) }
            .andReturn()
            .response.status shouldBe 200
        granted() shouldBe true
        secondPeer() shouldBe start + 3
        mvc
            .post("$partial/$memberName/remove")
            .andReturn()
            .response.status shouldBe 200
        granted() shouldBe false
        secondPeer() shouldBe start + 4
    }

    @Test
    fun `a held member refuses both entries with 409 and a pending one with 503, writing neither grant nor journal`() {
        val rest = "/api/v1/datasources/$datasource/grants/$memberName"
        val partial = "/partials/datasources/$datasource/grants"
        val settlement = WorkspaceSettlement(continuity, peer, transaction, jdbc)
        val pending = settlement.reserve(continuity.pin(member), UUID.randomUUID()) {}
        var head = history.read().head
        refused(mvc.post(rest).andReturn(), 503, PagesErrorCodes.PAGE_UNAVAILABLE)
        refused(mvc.post(partial) { param("workspace", memberName) }.andReturn(), 503, PagesErrorCodes.PAGE_UNAVAILABLE)
        history.read().head shouldBe head
        settlement.write(pending, {}) { null }
        grants.grant(datasource, member, actor) shouldBe true
        peer.close(peer.observe(scope()))
        peer.observe(scope()).state shouldBe WorkspacePrefix.State.HELD
        head = history.read().head
        refused(mvc.delete(rest).andReturn(), 409, PagesErrorCodes.PAGE_RECOVERY_HOLD)
        refused(mvc.post("$partial/$memberName/remove").andReturn(), 409, PagesErrorCodes.PAGE_RECOVERY_HOLD)
        granted() shouldBe true
        history.read().head shouldBe head
    }

    /** The status the production advice answered and the refusal it resolved (the partial renders a view, not JSON). */
    private fun refused(
        result: MvcResult,
        status: Int,
        code: String,
    ) {
        result.response.status shouldBe status
        (result.resolvedException as DatapipelinesException).code shouldBe code
    }

    private fun granted(): Boolean = grants.isGranted(datasource, member)

    private fun scope() = ContinuityScope(identity.installation, member)

    /** A separate peer over the same journal directory, opened fresh for each read. */
    private fun secondPeer(): Long =
        WorkspaceAuthority(DirectoryWitness(journal, identity))
            .ready(scope())
            .markers.metadata.committedSequence
}
