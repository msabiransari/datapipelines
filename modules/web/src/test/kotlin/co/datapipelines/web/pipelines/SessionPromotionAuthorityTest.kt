package co.datapipelines.web.pipelines

import co.datapipelines.auth.PrincipalLiveness
import co.datapipelines.auth.RoleRequiredException
import co.datapipelines.auth.User
import co.datapipelines.auth.UserService
import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** #1349 A2: the promoter is judged from the live auth state each time a page or shape step is about to be handed over. */
class SessionPromotionAuthorityTest {
    private val users = mockk<UserService>()
    private val workspaces = mockk<WorkspaceService>()
    private val rows = mockk<WorkspaceRepository>()
    private val liveness = mockk<PrincipalLiveness>()
    private val authority = SessionPromotionAuthority(users, workspaces, rows, liveness)
    private val now = Instant.parse("2026-12-27T00:00:00Z")
    private val workspace = Workspace(UUID.randomUUID(), "acme", "Acme", false, null, false, now)
    private val actor = UUID.randomUUID()

    init {
        every { users.snapshot(actor) } returns person()
        every { rows.findById(workspace.id) } returns workspace
        every { liveness.check(any(), any()) } returns null
        role(WorkspaceRole.PROMOTER)
    }

    @Test
    fun `the roles that hold promotion are admitted and the others refused`() {
        val admitted = WorkspaceRole.entries.filter { role(it).let { admitted() } }
        admitted.toSet() shouldBe setOf(WorkspaceRole.PROMOTER, WorkspaceRole.WORKSPACE_ADMIN)
        role(WorkspaceRole.VIEWER)
        every { users.snapshot(actor) } returns person().copy(isAdmin = true)
        withClue("a super admin promotes in any workspace") { admitted() shouldBe true }
    }

    @Test
    fun `a removed member, a deactivated person and an inactive or deleted workspace are refused`() {
        admitted() shouldBe true
        every { workspaces.contextFor(any(), "acme") } returns null
        withClue("removed member") { admitted() shouldBe false }
        every { workspaces.contextFor(any(), "acme") } returns WorkspaceContext(UUID.randomUUID(), "acme", WorkspaceRole.PROMOTER)
        withClue("a context of another workspace") { admitted() shouldBe false }
        role(WorkspaceRole.PROMOTER)
        every { liveness.check(actor, any()) } returns PrincipalLiveness.Refusal.UserDeactivated(actor)
        withClue("deactivated person or workspace") { admitted() shouldBe false }
        every { liveness.check(actor, any()) } returns null
        every { rows.findById(workspace.id) } returns workspace.copy(isDeleted = true)
        withClue("deleted workspace") { admitted() shouldBe false }
        every { rows.findById(workspace.id) } returns workspace
        every { users.snapshot(actor) } returns null
        withClue("no such user") { admitted() shouldBe false }
    }

    private fun admitted(): Boolean =
        try {
            authority.require(workspace.id, actor)
            true
        } catch (_: RoleRequiredException) {
            false
        }

    private fun role(role: WorkspaceRole) {
        every { workspaces.contextFor(any(), "acme") } returns WorkspaceContext(workspace.id, "acme", role)
    }

    private fun person() =
        User(
            id = actor,
            email = "a@example.invalid",
            displayName = "A",
            provider = "test",
            providerSubject = "a-sub",
            isActive = true,
            isAdmin = false,
            createdAt = now,
            updatedAt = now,
        )
}
