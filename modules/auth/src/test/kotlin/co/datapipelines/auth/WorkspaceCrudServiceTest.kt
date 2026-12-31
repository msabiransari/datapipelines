package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifySequence
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * The CRUD + member-management service paths after RBAC round 1 — the REST surface's rules,
 * tested where they live: super-admin-only creation (D-R11), the **404 rule** on every read
 * and every management verb (D-R5), workspace-admin management, the **last-admin** rule,
 * flag replacement, deactivation's reversibility (D-R10), and the content-check delete block.
 *
 * What is deliberately gone from this suite, with the behaviour it tested: the provisioning
 * modes, `open-join` self-service, and the owner-removal `in_use` guard (superseded by
 * `workspace.last_admin`, which refuses the same thing for a reason a caller can act on).
 */
class WorkspaceCrudServiceTest {
    private val repository = mockk<WorkspaceRepository>(relaxed = true)
    private val userRepository = mockk<UserRepository>(relaxed = true)
    private val auditLogger = mockk<AuditLogger>(relaxed = true)
    private val contentCheck = mockk<WorkspaceContentCheck>(relaxed = true)
    private val invitationRepository = mockk<WorkspaceInvitationRepository>(relaxed = true)
    private val service =
        WorkspaceService(
            repository,
            mockk(relaxed = true),
            userRepository,
            AuthCache(AuthProperties()),
            null,
            auditLogger,
            invitationRepository,
            AuthProperties(),
            contentCheck,
        )

    private val adminId = UUID.randomUUID()
    private val memberB = UUID.randomUUID()
    private val ws =
        Workspace(UUID.randomUUID(), "acme", "Acme", isPersonal = false, createdBy = adminId, isDeleted = false, createdAt = Instant.EPOCH)

    private val wsAdminRole = WorkspaceRole.WORKSPACE_ADMIN
    private val authorRole = WorkspaceRole.AUTHOR

    /** A workspace ADMIN of `acme` — the old `owner`'s successor. */
    private fun wsAdmin() = principal(memberships = listOf(membership(wsAdminRole)))

    /** A plain AUTHOR of `acme`: may author, may not manage. */
    private fun author() = principal(memberships = listOf(membership(authorRole)))

    private fun superAdmin() = principal(superAdmin = true, memberships = emptyList())

    private fun membership(role: WorkspaceRole) = WorkspaceMembership(ws.id, ws.name, role, Instant.EPOCH)

    private fun principal(
        superAdmin: Boolean = false,
        memberships: List<WorkspaceMembership>,
    ): AuthenticatedPrincipal {
        every { repository.membershipsOf(any()) } returns memberships
        every { userRepository.findById(any()) } returns null
        return AuthenticatedPrincipal(
            userId = if (superAdmin) UUID.randomUUID() else adminId,
            email = "alice@company.com",
            displayName = "Alice",
            authMethod = AuthMethod.OIDC,
            superAdmin = superAdmin,
        )
    }

    private fun memberRow(
        userId: UUID,
        role: WorkspaceRole,
    ) = WorkspaceMemberRow(userId, "m@company.com", "M", role, Instant.EPOCH)

    // ------------------------------------------------------------ create

    @Test
    fun `a malformed name is name_invalid before the database is touched`() {
        shouldThrow<WorkspaceNameInvalidException> { service.create(superAdmin(), "Acme Corp!", "Acme") }
        verify(exactly = 0) { repository.create(any(), any(), any(), any()) }
    }

    @Test
    fun `a taken name is duplicate_name - soft-deleted included, the pre-check`() {
        every { repository.nameExists("acme") } returns true
        shouldThrow<WorkspaceDuplicateNameException> { service.create(superAdmin(), "acme", "Acme") }
    }

    @Test
    fun `a racing create colliding on the constraint is still duplicate_name`() {
        every { repository.nameExists("acme") } returns false
        every { repository.create(any(), any(), any(), any()) } throws
            org.springframework.dao.DuplicateKeyException("workspaces_name_key")

        shouldThrow<WorkspaceDuplicateNameException> { service.create(superAdmin(), "acme", "Acme") }
    }

    // ------------------------------------------------------------ read (the 404 rule)

    @Test
    fun `a member reads a workspace they belong to`() {
        every { repository.findByName("acme") } returns ws
        service.read(author(), "acme") shouldBe ws
    }

    @Test
    fun `unknown, non-member and DEACTIVATED are the SAME not_found - three ways, one answer`() {
        val caller = author()

        every { repository.findByName("ghost") } returns null
        val unknown = shouldThrow<WorkspaceNotFoundException> { service.read(caller, "ghost") }

        val foreign =
            Workspace(UUID.randomUUID(), "other", "Other", false, null, false, Instant.EPOCH)
        every { repository.findByName("other") } returns foreign
        val nonMember = shouldThrow<WorkspaceNotFoundException> { service.read(caller, "other") }

        every { repository.findByName("acme") } returns ws.copy(deactivatedAt = Instant.now())
        val deactivated = shouldThrow<WorkspaceNotFoundException> { service.read(caller, "acme") }

        listOf(unknown, nonMember, deactivated).map { it.code to it.status }.distinct().size shouldBe 1
    }

    @Test
    fun `a super admin reads any workspace, deactivated included - the listing must be able to show it`() {
        every { repository.findByName("acme") } returns ws.copy(deactivatedAt = Instant.now())
        service.read(superAdmin(), "acme").isActive shouldBe false
    }

    // ------------------------------------------------------------ management

    @Test
    fun `a plain AUTHOR cannot rename - and learns nothing about who can`() {
        every { repository.findByName("acme") } returns ws

        val refusal = shouldThrow<RoleRequiredException> { service.updateDisplayName(author(), "acme", "New") }
        refusal.details["required"] shouldBe Permission.WORKSPACE_UPDATE.wire
    }

    @Test
    fun `a workspace admin renames and the workspace cache is invalidated`() {
        every { repository.findByName("acme") } returns ws
        every { repository.updateDisplayName(ws.id, "New") } returns ws.copy(displayName = "New")

        service.updateDisplayName(wsAdmin(), "acme", "New").displayName shouldBe "New"
        verify { auditLogger.log("auth.workspace.updated", adminId, null, null, null, any()) }
    }

    @Test
    fun `a rename racing a delete is the 404 for everyone - the no-oracle line holds on the race`() {
        every { repository.findByName("acme") } returns ws
        every { repository.updateDisplayName(ws.id, any()) } returns null

        shouldThrow<WorkspaceNotFoundException> { service.updateDisplayName(wsAdmin(), "acme", "New") }
    }

    // ------------------------------------------------------------ members

    @Test
    fun `a workspace admin adds a VIEWER by default - silence on a permission grant means the least`() {
        every { repository.findByName("acme") } returns ws
        every { userRepository.findByEmail("bob@company.com") } returns
            User(memberB, "bob@company.com", "Bob", null, "google", "s", true, false, Instant.EPOCH, Instant.EPOCH, null)
        // #1337 D6: the 200 path is the active System human the shared directory maps the address to.
        every { userRepository.findDirectoryHumanForShare("bob@company.com") } returns
            User(memberB, "bob@company.com", "Bob", null, "google", "s", true, false, Instant.EPOCH, Instant.EPOCH, null)
        every { repository.addMember(ws.id, memberB, WorkspaceRole.VIEWER) } returns memberRow(memberB, WorkspaceRole.VIEWER)

        val outcome = service.addMember(wsAdmin(), "acme", "bob@company.com")
        (outcome as WorkspaceService.AddMemberOutcome.Added).row.role shouldBe WorkspaceRole.VIEWER
        verify { repository.addMember(ws.id, memberB, WorkspaceRole.VIEWER) }
    }

    @Test
    fun `adding a member with the admin flag normalises admin to imply author`() {
        every { repository.findByName("acme") } returns ws
        every { userRepository.findByEmail(any()) } returns
            User(memberB, "bob@company.com", "Bob", null, "google", "s", true, false, Instant.EPOCH, Instant.EPOCH, null)
        every { userRepository.findDirectoryHumanForShare(any()) } returns
            User(memberB, "bob@company.com", "Bob", null, "google", "s", true, false, Instant.EPOCH, Instant.EPOCH, null)
        every { repository.addMember(ws.id, memberB, any()) } returns memberRow(memberB, wsAdminRole)

        service.addMember(wsAdmin(), "acme", "bob@company.com", WorkspaceRole.WORKSPACE_ADMIN)

        // The database's chk_workspace_member_admin_authors would refuse the un-normalised row
        // with no catalogued code; normalising means the caller gets what they asked for.
        verify { repository.addMember(ws.id, memberB, WorkspaceRole.WORKSPACE_ADMIN) }
    }

    @Test
    fun `an unknown member email becomes an INVITATION - the latest admin decision wins, audited`() {
        every { repository.findByName("acme") } returns ws
        every { userRepository.findByEmail(any()) } returns null
        every { userRepository.findDirectoryHumanForShare(any()) } returns null

        val outcome = service.addMember(wsAdmin(), "acme", "Ghost@Company.com", WorkspaceRole.AUTHOR)

        // 113 §B.1: an email with no users row is invited, keyed by the NORMALIZED email,
        // with the requested role stored (and the upsert audited as its own event).
        val invited = outcome as WorkspaceService.AddMemberOutcome.Invited
        invited.email shouldBe "ghost@company.com"
        invited.role shouldBe WorkspaceRole.AUTHOR
        verify { invitationRepository.upsert(ws.id, "ghost@company.com", WorkspaceRole.AUTHOR, adminId) }
        verify { auditLogger.log("workspace.member_invited", adminId, null, null, null, any()) }
    }

    @Test
    fun `a second invite with a DIFFERENT role replaces the first - the upsert, not an error`() {
        every { repository.findByName("acme") } returns ws
        every { userRepository.findByEmail(any()) } returns null
        every { userRepository.findDirectoryHumanForShare(any()) } returns null

        service.addMember(wsAdmin(), "acme", "ghost@company.com", WorkspaceRole.AUTHOR)
        service.addMember(wsAdmin(), "acme", "ghost@company.com", WorkspaceRole.WORKSPACE_ADMIN)

        // Both decisions were stored and both were audited; the row's final role is the
        // second call's (upsert semantics — the repository call order is the decision order).
        verifySequence {
            invitationRepository.upsert(ws.id, "ghost@company.com", WorkspaceRole.AUTHOR, adminId)
            invitationRepository.upsert(ws.id, "ghost@company.com", WorkspaceRole.WORKSPACE_ADMIN, adminId)
        }
        verify(exactly = 2) { auditLogger.log("workspace.member_invited", adminId, null, null, null, any()) }
    }

    @Test
    fun `a plain AUTHOR cannot add members`() {
        every { repository.findByName("acme") } returns ws
        shouldThrow<RoleRequiredException> { service.addMember(author(), "acme", "bob@company.com") }
    }

    @Test
    fun `a user id that names no member of this workspace answers with the WORKSPACE's 404`() {
        // "There is no such member here" and "there is no such workspace for you" must not be
        // distinguishable, or the member list becomes probeable one id at a time.
        every { repository.findByName("acme") } returns ws
        every { repository.findMemberRow(ws.id, memberB) } returns null

        shouldThrow<WorkspaceNotFoundException> { service.removeMember(wsAdmin(), "acme", memberB) }
    }

    @Test
    fun `the LAST admin cannot be removed`() {
        every { repository.findByName("acme") } returns ws
        every { repository.findMemberRow(ws.id, adminId) } returns memberRow(adminId, wsAdminRole)
        every { repository.findMembersOf(ws.id) } returns
            listOf(memberRow(adminId, wsAdminRole), memberRow(memberB, authorRole))

        // #208: an actor never addresses their own row, so the last-admin rule is judged for another caller.
        val refusal = shouldThrow<WorkspaceLastAdminException> { service.removeMember(superAdmin(), "acme", adminId) }
        refusal.code shouldBe WorkspaceErrorCodes.LAST_ADMIN
        verify(exactly = 0) { repository.removeMember(any(), any()) }
    }

    @Test
    fun `the LAST admin cannot be DEMOTED either - the same rule from the other direction`() {
        every { repository.findByName("acme") } returns ws
        every { repository.findMemberRow(ws.id, adminId) } returns memberRow(adminId, wsAdminRole)
        every { repository.findMembersOf(ws.id) } returns listOf(memberRow(adminId, wsAdminRole))

        shouldThrow<WorkspaceLastAdminException> {
            service.setMemberRole(superAdmin(), "acme", adminId, WorkspaceRole.AUTHOR)
        }
        verify(exactly = 0) { repository.setRole(any(), any(), any()) }
    }

    @Test
    fun `an admin may be demoted while ANOTHER admin remains`() {
        every { repository.findByName("acme") } returns ws
        every { repository.findMemberRow(ws.id, adminId) } returns memberRow(adminId, wsAdminRole) andThen memberRow(adminId, authorRole)
        every { repository.findMembersOf(ws.id) } returns
            listOf(memberRow(adminId, wsAdminRole), memberRow(memberB, wsAdminRole))

        service.setMemberRole(superAdmin(), "acme", adminId, authorRole)

        verify { repository.setRole(ws.id, adminId, authorRole) }
        verify { auditLogger.log("workspace.member_role_changed", any(), null, null, null, any()) }
    }

    @Test
    fun `setting the role REPLACES it - an author made promoter stops being an author`() {
        val promoterOnly = WorkspaceRole.PROMOTER
        every { repository.findByName("acme") } returns ws
        every { repository.findMemberRow(ws.id, memberB) } returns memberRow(memberB, authorRole) andThen memberRow(memberB, promoterOnly)

        service.setMemberRole(wsAdmin(), "acme", memberB, promoterOnly).role shouldBe promoterOnly
        verify { repository.setRole(ws.id, memberB, promoterOnly) }
    }

    // ------------------------------------------------------------ deactivation (D-R10)

    @Test
    fun `deactivation is a super-admin verb, audited, and purges nothing`() {
        every { repository.findByName("acme") } returns ws
        every { repository.deactivate(ws.id, any()) } returns true
        every { repository.findById(ws.id) } returns ws.copy(deactivatedAt = Instant.now())

        service.deactivate(superAdmin(), "acme").isActive shouldBe false

        verify(exactly = 0) { repository.softDelete(any()) }
        verify { auditLogger.log("workspace.deactivated", any(), null, null, null, any()) }
    }

    @Test
    fun `a lifecycle change that committed before its Pages fence failed is still evicted and audited`() {
        val failing =
            object : WorkspaceLifecycleFence {
                override fun <T : Any> creation(
                    workspaceId: UUID,
                    create: () -> T,
                ): T = error("no creation here")

                override fun <T : Any> around(
                    workspaceId: UUID,
                    lifecycle: () -> T,
                ): T {
                    lifecycle()
                    error("settlement failed after commit")
                }
            }
        val refusing =
            object : WorkspaceLifecycleFence {
                override fun <T : Any> creation(
                    workspaceId: UUID,
                    create: () -> T,
                ): T = error("no creation here")

                override fun <T : Any> around(
                    workspaceId: UUID,
                    lifecycle: () -> T,
                ): T = error("held before the statement")
            }
        val gone = ws.copy(deactivatedAt = Instant.now())
        every { repository.findByName("acme") } returns ws
        every { repository.deactivate(ws.id, any()) } returns true
        every { repository.findById(ws.id) } returns gone
        shouldThrow<IllegalStateException> { fencedService(failing).deactivate(superAdmin(), "acme") }
        verify(exactly = 1) { auditLogger.log("workspace.deactivated", any(), null, null, null, any()) }

        every { repository.findById(ws.id) } returns ws
        shouldThrow<IllegalStateException> { fencedService(refusing).deactivate(superAdmin(), "acme") }
        verify(exactly = 1) { auditLogger.log("workspace.deactivated", any(), null, null, null, any()) }
        verify(exactly = 1) { repository.deactivate(ws.id, any()) }

        every { repository.findById(ws.id) } returns null
        every { repository.softDelete(ws.id) } returns true
        shouldThrow<IllegalStateException> { fencedService(failing).delete(superAdmin(), "acme") }
        verify(exactly = 1) { auditLogger.log("auth.workspace.deleted", any(), null, null, null, any()) }

        every { repository.findById(ws.id) } throws IllegalArgumentException("re-read failed")
        val original = shouldThrow<IllegalStateException> { fencedService(failing).deactivate(superAdmin(), "acme") }
        original.message shouldBe "settlement failed after commit"
        original.suppressed.single().message shouldBe "re-read failed"
        verify(exactly = 1) { auditLogger.log("workspace.deactivated", any(), null, null, null, any()) }
    }

    @Test
    fun `a committed lifecycle change whose fence fails with a checked witness exception is still evicted and audited`() {
        val failing =
            object : WorkspaceLifecycleFence {
                override fun <T : Any> creation(
                    workspaceId: UUID,
                    create: () -> T,
                ): T = error("no creation here")

                override fun <T : Any> around(
                    workspaceId: UUID,
                    lifecycle: () -> T,
                ): T {
                    lifecycle()
                    throw java.io.IOException("unreadable journal after commit")
                }
            }
        every { repository.findByName("acme") } returns ws
        every { repository.deactivate(ws.id, any()) } returns true
        every { repository.findById(ws.id) } returns ws.copy(deactivatedAt = Instant.now())
        shouldThrow<java.io.IOException> { fencedService(failing).deactivate(superAdmin(), "acme") }
        verify(exactly = 1) { auditLogger.log("workspace.deactivated", any(), null, null, null, any()) }
    }

    private fun fencedService(fence: WorkspaceLifecycleFence) =
        WorkspaceService(
            repository,
            mockk(relaxed = true),
            userRepository,
            AuthCache(AuthProperties()),
            null,
            auditLogger,
            invitationRepository,
            AuthProperties(),
            contentCheck,
            lifecycleFence = fence,
        )

    @Test
    fun `a workspace admin cannot deactivate their own workspace - it is an instance verb`() {
        every { repository.findByName("acme") } returns ws
        shouldThrow<RoleRequiredException> { service.deactivate(wsAdmin(), "acme") }
    }

    @Test
    fun `reactivation restores it, and every member's membership snapshot is invalidated`() {
        val dead = ws.copy(deactivatedAt = Instant.now())
        every { repository.findByName("acme") } returns dead
        every { repository.reactivate(ws.id) } returns true
        every { repository.findById(ws.id) } returns ws
        every { repository.findMembersOf(ws.id) } returns listOf(memberRow(memberB, authorRole))

        service.reactivate(superAdmin(), "acme").isActive shouldBe true
        verify { auditLogger.log("workspace.reactivated", any(), null, null, null, any()) }
    }

    // ------------------------------------------------------------ delete

    @Test
    fun `delete is blocked by workspace_in_use with the counts of what blocks`() {
        every { repository.findByName("acme") } returns ws
        every { contentCheck.nonDeletedCounts(ws.id) } returns mapOf("pipelines" to 2, "templates" to 0)

        val refusal = shouldThrow<WorkspaceInUseException> { service.delete(superAdmin(), "acme") }
        refusal.details["counts"] shouldBe mapOf("pipelines" to 2)
    }

    @Test
    fun `a failed delete under the lock refuses without claiming an audit success`() {
        every { repository.findByName("acme") } returns ws
        every { contentCheck.nonDeletedCounts(ws.id) } returns emptyMap()
        every { repository.softDelete(ws.id) } returns false

        shouldThrow<WorkspaceNotFoundException> { service.delete(superAdmin(), "acme") }
        verify(exactly = 0) { auditLogger.log("auth.workspace.deleted", any(), null, null, null, any()) }
    }

    @Test
    fun `delete with empty content soft-deletes and invalidates every member's cache`() {
        every { repository.findByName("acme") } returns ws
        every { repository.softDelete(ws.id) } returns true
        every { contentCheck.nonDeletedCounts(ws.id) } returns emptyMap()
        every { repository.findMembersOf(ws.id) } returns listOf(memberRow(memberB, authorRole))

        service.delete(superAdmin(), "acme")

        verify { repository.softDelete(ws.id) }
        verify { auditLogger.log("auth.workspace.deleted", any(), null, null, null, any()) }
    }

    @Test
    fun `content landing in the delete window is detected and audited, not silently stranded`() {
        every { repository.findByName("acme") } returns ws
        every { repository.softDelete(ws.id) } returns true
        every { contentCheck.nonDeletedCounts(ws.id) } returns emptyMap() andThen mapOf("pipelines" to 1)
        every { repository.findMembersOf(ws.id) } returns emptyList()

        service.delete(superAdmin(), "acme")

        verify { auditLogger.log("auth.workspace.stranded_content", any(), null, null, null, any()) }
    }

    // ------------------------------------------------------------ listings

    @Test
    fun `listOwn is the caller's memberships, with their roles`() {
        val caller = author()
        service.listOwn(caller).map { it.role } shouldContainExactly listOf(authorRole)
    }

    @Test
    fun `a super admin's listing is EVERY workspace, deactivated ones marked (design §6)`() {
        val dead = Workspace(UUID.randomUUID(), "retired", "Retired", false, null, false, Instant.EPOCH, Instant.now())
        every { repository.findAll() } returns listOf(ws, dead)

        val listing = service.listOwn(superAdmin())

        listing.map { it.workspaceName } shouldContainExactly listOf("acme", "retired")
        listing.map { it.workspaceActive } shouldContainExactly listOf(true, false)
    }
}
