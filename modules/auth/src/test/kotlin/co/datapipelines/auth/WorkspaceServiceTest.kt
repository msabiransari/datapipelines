package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * Workspace resolution after RBAC round 1: the `DP-Workspace` switch, session fallback,
 * login stamping, and the **404 rule** (D-R5) that replaced every membership 403 on a path
 * where a caller supplied a name.
 *
 * The resolved [WorkspaceContext] now carries the caller's capability FLAGS, so these tests
 * assert what the request will be authorized with, not merely which workspace it landed in —
 * a context with the right id and the wrong role is the failure this suite exists to catch.
 */
class WorkspaceServiceTest {
    private val repository = mockk<WorkspaceRepository>()
    private val userRepository = mockk<UserRepository>(relaxed = true)
    private val cache = AuthCache(AuthProperties())
    private val auditLogger = mockk<AuditLogger>(relaxed = true)
    private val lastUsed = mockk<LastUsedWorkspaceStore>(relaxed = true)
    private val demoSeeder = mockk<DemoWorkspaceSeeder>(relaxed = true)
    private val invitationRepository = mockk<WorkspaceInvitationRepository>(relaxed = true)

    private val userId = UUID.randomUUID()
    private val inviterId = UUID.randomUUID()
    private val wsA = workspace("alpha")
    private val wsB = workspace("beta")

    private fun service(managedDatasourceGrants: ManagedDatasourceGrants = ManagedDatasourceGrants.NONE) =
        WorkspaceService(
            repository,
            mockk(relaxed = true),
            userRepository,
            cache,
            lastUsed,
            auditLogger,
            invitationRepository,
            AuthProperties(),
            WorkspaceContentCheck.NONE,
            demoSeeder,
            managedDatasourceGrants = managedDatasourceGrants,
        )

    private fun workspace(
        name: String,
        deactivatedAt: Instant? = null,
    ): Workspace =
        Workspace(
            UUID.randomUUID(),
            name,
            name,
            isPersonal = false,
            createdBy = null,
            isDeleted = false,
            createdAt = Instant.now(),
            deactivatedAt = deactivatedAt,
        )

    private fun membership(
        ws: Workspace,
        role: WorkspaceRole = WorkspaceRole.WORKSPACE_ADMIN,
        active: Boolean = true,
    ): WorkspaceMembership = WorkspaceMembership(ws.id, ws.name, role, Instant.now(), workspaceActive = active)

    private fun principal(
        superAdmin: Boolean = false,
        memberships: List<WorkspaceMembership> = emptyList(),
    ): AuthenticatedPrincipal {
        every { repository.membershipsOf(userId) } returns memberships
        return AuthenticatedPrincipal(
            userId = userId,
            email = "alice@company.com",
            displayName = "Alice",
            // D-R1: anything this principal may do comes from the membership the context
            // resolves, which is the whole point of the round.
            authMethod = AuthMethod.OIDC,
            superAdmin = superAdmin,
        )
    }

    // ------------------------------------------------------------ resolveSwitch

    @Test
    fun `a switch to a member workspace resolves WITH that membership's role`() {
        val flags = WorkspaceRole.PROMOTER
        val principal = principal(memberships = listOf(membership(wsA, flags)))
        every { repository.findByName("alpha") } returns wsA

        service().resolveSwitch(principal, "alpha") shouldBe WorkspaceContext(wsA.id, "alpha", flags)
    }

    @Test
    fun `a switch naming a non-membership is NOT FOUND, not forbidden (D-R5)`() {
        val principal = principal(memberships = listOf(membership(wsA)))
        every { repository.findByName("beta") } returns wsB

        shouldThrow<WorkspaceNotFoundException> { service().resolveSwitch(principal, "beta") }
    }

    @Test
    fun `an unknown name and a non-membership are the SAME answer - nothing is probeable`() {
        val principal = principal(memberships = listOf(membership(wsA)))
        every { repository.findByName("ghost") } returns null

        val unknown = shouldThrow<WorkspaceNotFoundException> { service().resolveSwitch(principal, "ghost") }

        every { repository.findByName("beta") } returns wsB
        val foreign = shouldThrow<WorkspaceNotFoundException> { service().resolveSwitch(principal, "beta") }

        // Same code, same status. The details differ only by the name the caller supplied,
        // which they already knew — that is what makes the two indistinguishable.
        unknown.code shouldBe foreign.code
        unknown.status shouldBe foreign.status
    }

    @Test
    fun `a DEACTIVATED workspace is not selectable, and looks like it never existed (D-R10)`() {
        val dead = workspace("retired", deactivatedAt = Instant.now())
        val principal = principal(memberships = listOf(membership(dead)))
        every { repository.findByName("retired") } returns dead

        shouldThrow<WorkspaceNotFoundException> { service().resolveSwitch(principal, "retired") }
    }

    @Test
    fun `a super admin switches into a workspace they are not a member of, flagged implicit (D-R8)`() {
        val principal = principal(superAdmin = true, memberships = emptyList())
        every { repository.findByName("beta") } returns wsB

        val context = service().resolveSwitch(principal, "beta")

        context.id shouldBe wsB.id
        context.superAdmin shouldBe true
        // The audit flag: this action is outside their own memberships.
        context.actingViaSuperAdmin shouldBe true
    }

    @Test
    fun `a super admin who IS a member is not flagged implicit - there is nothing unusual to record`() {
        val principal = principal(superAdmin = true, memberships = listOf(membership(wsB)))
        every { repository.findByName("beta") } returns wsB

        service().resolveSwitch(principal, "beta").actingViaSuperAdmin shouldBe false
    }

    @Test
    fun `not even a super admin selects a DEACTIVATED workspace - they reactivate it first`() {
        val dead = workspace("retired", deactivatedAt = Instant.now())
        val principal = principal(superAdmin = true, memberships = emptyList())
        every { repository.findByName("retired") } returns dead

        shouldThrow<WorkspaceNotFoundException> { service().resolveSwitch(principal, "retired") }
    }

    // ------------------------------------------------------------ resolveForSession

    @Test
    fun `the stamped claim resolves while the membership is live`() {
        val principal = principal(memberships = listOf(membership(wsA), membership(wsB)))
        every { repository.findByName("beta") } returns wsB

        service().resolveForSession(principal, "beta")?.id shouldBe wsB.id
    }

    @Test
    fun `a stamped claim whose membership is gone falls back to the first ACTIVE membership`() {
        val principal = principal(memberships = listOf(membership(wsA)))
        every { repository.findByName("revoked-ws") } returns null

        service().resolveForSession(principal, "revoked-ws")?.id shouldBe wsA.id
    }

    @Test
    fun `a workspace deactivated since login does not lock a user out of the ones they can reach`() {
        val dead = workspace("retired", deactivatedAt = Instant.now())
        val principal =
            principal(memberships = listOf(membership(dead, active = false), membership(wsA)))
        every { repository.findByName("retired") } returns dead

        service().resolveForSession(principal, "retired")?.id shouldBe wsA.id
    }

    @Test
    fun `zero memberships resolve to no workspace - every operation is then refused downstream`() {
        val principal = principal(memberships = emptyList())
        every { repository.findByName("alpha") } returns null

        service().resolveForSession(principal, "alpha").shouldBeNull()
    }

    @Test
    fun `a super admin with no membership at all lands in the first active workspace (D-R8)`() {
        // Without this, the one principal who can fix an empty deployment is the one principal
        // who cannot act in it.
        val principal = principal(superAdmin = true, memberships = emptyList())
        every { repository.findByName(any()) } returns null
        every { repository.findAllActive() } returns listOf(wsA, wsB)

        val context = service().resolveForSession(principal, null)

        context?.id shouldBe wsA.id
        context?.superAdmin shouldBe true
    }

    // ------------------------------------------------------------ workspaceForLogin

    /** Sign-in completion consumes the invitations first, then asks for the workspace (#1337). */
    private fun invitationConsumer() = LoginInvitationConsumer(invitationRepository, cache, auditLogger)

    @Test
    fun `login stamps the last-used workspace while it is still a membership`() {
        every { lastUsed.lastUsed(userId) } returns "beta"
        principal(memberships = listOf(membership(wsA), membership(wsB)))

        service().workspaceForLogin(user(), "alice@company.com", LoginMethod.PWD)?.id shouldBe wsB.id
    }

    @Test
    fun `a stale last-used falls back to the first membership`() {
        every { lastUsed.lastUsed(userId) } returns "long-gone"
        principal(memberships = listOf(membership(wsA)))

        service().workspaceForLogin(user(), "alice@company.com", LoginMethod.PWD)?.id shouldBe wsA.id
    }

    @Test
    fun `a super admin logging in keeps super-admin authority on the LAST-USED stamp (#262)`() {
        // #216's twin on the login stamp: the last-used fallback built a plain member context
        // before #262, demoting the login response — the one request before
        // `resolveForSession` is asked again.
        every { lastUsed.lastUsed(userId) } returns "alpha"
        principal(memberships = listOf(membership(wsA, WorkspaceRole.AUTHOR)))

        val stamped =
            service().workspaceForLogin(user().copy(isAdmin = true), "alice@company.com", LoginMethod.PWD)
                ?: error("a member's login stamps their membership")

        stamped.id shouldBe wsA.id
        stamped.superAdmin shouldBe true
        stamped.implicit shouldBe false
        stamped.heldRole shouldBe WorkspaceContext.SUPER_ADMIN_WIRE
    }

    @Test
    fun `a super admin logging in keeps super-admin authority on the FIRST-MEMBERSHIP stamp (#262)`() {
        every { lastUsed.lastUsed(userId) } returns "long-gone"
        principal(memberships = listOf(membership(wsA, WorkspaceRole.VIEWER)))

        val stamped =
            service().workspaceForLogin(user().copy(isAdmin = true), "alice@company.com", LoginMethod.PWD)
                ?: error("a member's login stamps their membership")

        stamped.id shouldBe wsA.id
        stamped.superAdmin shouldBe true
        stamped.implicit shouldBe false
    }

    @Test
    fun `a non-super-admin's login stamp is byte-identical to the plain member context (#262 golden)`() {
        // The correction is a demotion FIX, never a promotion: without the instance flag the
        // stamped context is exactly what the pre-#262 helper produced.
        every { lastUsed.lastUsed(userId) } returns "long-gone"
        principal(memberships = listOf(membership(wsA, WorkspaceRole.AUTHOR)))

        service().workspaceForLogin(user(), "alice@company.com", LoginMethod.PWD) shouldBe
            WorkspaceContext(wsA.id, "alpha", WorkspaceRole.AUTHOR)
    }

    @Test
    fun `a first login with NO membership joins demo as a viewer (D-R11)`() {
        every { lastUsed.lastUsed(userId) } returns null
        principal(memberships = emptyList())
        val demo = WorkspaceContext(UUID.randomUUID(), "demo", WorkspaceRole.VIEWER)
        every { demoSeeder.joinDemoIfUnaffiliated(userId) } returns demo

        service().workspaceForLogin(user(), "alice@company.com", LoginMethod.PWD) shouldBe demo
    }

    @Test
    fun `a super admin whose first login joins demo keeps super-admin authority on that stamp (#271, #262's twin)`() {
        // The THIRD fallback: #262 routed the last-used and first-membership stamps through the
        // one helper; the demo join still returned the seeder's plain VIEWER context.
        every { lastUsed.lastUsed(userId) } returns null
        principal(memberships = emptyList())
        val demo = WorkspaceContext(UUID.randomUUID(), "demo", WorkspaceRole.VIEWER)
        every { demoSeeder.joinDemoIfUnaffiliated(userId) } returns demo

        val stamped =
            service().workspaceForLogin(user().copy(isAdmin = true), "alice@company.com", LoginMethod.PWD)
                ?: error("a first login with a reachable demo stamps demo")

        stamped.id shouldBe demo.id
        stamped.name shouldBe "demo"
        stamped.superAdmin shouldBe true
        // The join made a VIEWER membership — an explicit role, so the context is not implicit.
        stamped.implicit shouldBe false
        stamped.heldRole shouldBe WorkspaceContext.SUPER_ADMIN_WIRE
    }

    @Test
    fun `a non-super-admin's demo-join stamp is byte-identical to the seeder's context (#271 golden)`() {
        every { lastUsed.lastUsed(userId) } returns null
        principal(memberships = emptyList())
        val demo = WorkspaceContext(UUID.randomUUID(), "demo", WorkspaceRole.VIEWER)
        every { demoSeeder.joinDemoIfUnaffiliated(userId) } returns demo

        service().workspaceForLogin(user(), "alice@company.com", LoginMethod.PWD) shouldBe demo
    }

    @Test
    fun `no membership and no reachable demo stamps NOTHING - round 2 draws that page`() {
        every { lastUsed.lastUsed(userId) } returns null
        principal(memberships = emptyList())
        every { demoSeeder.joinDemoIfUnaffiliated(userId) } returns null

        service().workspaceForLogin(user(), "alice@company.com", LoginMethod.PWD).shouldBeNull()
    }

    @Test
    fun `an existing member never reaches the demo join - a deliberate removal is not undone`() {
        every { lastUsed.lastUsed(userId) } returns null
        principal(memberships = listOf(membership(wsA)))

        service().workspaceForLogin(user(), "alice@company.com", LoginMethod.PWD)?.id shouldBe wsA.id
        verify(exactly = 0) { demoSeeder.joinDemoIfUnaffiliated(any()) }
    }

    @Test
    fun `a pending invitation materialises at login and stamps the INVITED workspace, never demo (113)`() {
        val invitedRole = WorkspaceRole.AUTHOR
        every {
            invitationRepository.materialiseFor("alice@company.com", userId)
        } returns
            listOf(
                WorkspaceInvitationRepository.MaterialisedInvitation("alpha", invitedRole, inviterId, Instant.EPOCH),
            )
        every { lastUsed.lastUsed(userId) } returns null
        // The materialise invalidated the cache, so the resolution below re-reads the
        // memberships — which now hold the invited workspace.
        principal(memberships = listOf(membership(wsA, role = invitedRole)))

        invitationConsumer().consume(user())
        val stamped =
            service().workspaceForLogin(user(), "alice@company.com", LoginMethod.PWD)
                ?: error("an invited user's first login must stamp the invited workspace")

        stamped.id shouldBe wsA.id
        stamped.role shouldBe invitedRole
        // The materialisation was audited with the inviter and the role (auth.md §10), and
        // the demo join never fired: the invited workspace REPLACES the default (D-R11).
        verify(exactly = 0) { demoSeeder.joinDemoIfUnaffiliated(any()) }
    }

    @Test
    fun `the materialise audit names the workspace, the normalized email, the role and the INVITER`() {
        every {
            invitationRepository.materialiseFor("alice@company.com", userId)
        } returns
            listOf(
                WorkspaceInvitationRepository.MaterialisedInvitation(
                    "alpha",
                    WorkspaceRole.PROMOTER,
                    inviterId,
                    Instant.EPOCH,
                ),
            )
        every { lastUsed.lastUsed(userId) } returns null
        principal(memberships = listOf(membership(wsA)))

        invitationConsumer().consume(user())
        service().workspaceForLogin(user(), "  alice@company.com  ", LoginMethod.PWD)

        verify {
            auditLogger.log(
                "workspace.invitation_materialised",
                userId,
                null,
                null,
                null,
                match {
                    it["workspace"] == "alpha" &&
                        it["email"] == "alice@company.com" &&
                        it["role"] == "promoter" &&
                        it["inviter"] == inviterId.toString()
                },
            )
        }
    }

    // ------------------------------------------------------------ create (D-R11)

    @Test
    fun `only a super admin creates a workspace (D-R11)`() {
        val principal = principal(memberships = listOf(membership(wsA)))

        val refusal = shouldThrow<RoleRequiredException> { service().create(principal, "acme", "Acme") }

        refusal.code shouldBe AuthErrorCodes.ROLE_REQUIRED
        refusal.details["required"] shouldBe Permission.WORKSPACE_CREATE.wire
        verify(exactly = 0) { repository.create(any(), any(), any(), any()) }
    }

    @Test
    fun `a super admin creates, and the creation is audited`() {
        val principal = principal(superAdmin = true, memberships = emptyList())
        every { repository.nameExists("acme") } returns false
        val acme = workspace("acme")
        every { repository.create("acme", "Acme", false, userId) } returns acme
        every { repository.findByName("acme") } returns acme

        service().create(principal, "acme", "Acme") shouldBe acme
        verify { auditLogger.log("auth.workspace.created", userId, null, null, null, any()) }
    }

    // ------------------------------------------------------------ the managed lake's grant (#823)

    /**
     * #823 (i) — the server's own datasource is granted to the workspace the creation just wrote: once, to the created
     * id, AFTER the row exists (the port cannot grant a workspace that is not there) and BEFORE the audit line (the
     * audit records a creation that, with the grant, is complete). The port takes no datasource name and no actor.
     */
    @Test
    fun `creating a workspace grants the managed lake to the created workspace once, after the row and before the audit (#823)`() {
        val principal = principal(superAdmin = true, memberships = emptyList())
        val acme = workspace("acme")
        val events = mutableListOf<String>()
        every { repository.nameExists("acme") } returns false
        every { repository.create("acme", "Acme", false, userId) } answers
            {
                events += "create"
                acme
            }
        every { repository.findByName("acme") } returns acme
        every { auditLogger.log("auth.workspace.created", userId, null, null, null, any()) } answers
            {
                events += "audit"
            }
        val granted = mutableListOf<UUID>()
        val port =
            ManagedDatasourceGrants {
                events += "grant"
                granted += it
                true
            }

        service(port).create(principal, "acme", "Acme") shouldBe acme

        granted shouldBe listOf(acme.id)
        events shouldBe listOf("create", "grant", "audit")
    }

    /**
     * #823 (ii) — a grant that fails fails the creation: the exception reaches the caller unchanged and the audit line
     * for a creation that did not complete is never written. (That the workspace row is rolled back with it is the
     * transaction's, proven against a real database in `WorkspaceCreateTransactionIntegrationTest`.)
     */
    @Test
    fun `a managed-lake grant that throws fails the creation and writes no creation audit (#823)`() {
        val principal = principal(superAdmin = true, memberships = emptyList())
        val acme = workspace("acme")
        every { repository.nameExists("acme") } returns false
        every { repository.create("acme", "Acme", false, userId) } returns acme
        val refusal = IllegalStateException("grant refused")

        val thrown =
            shouldThrow<IllegalStateException> {
                service(ManagedDatasourceGrants { throw refusal }).create(principal, "acme", "Acme")
            }

        thrown shouldBe refusal
        verify(exactly = 0) { auditLogger.log("auth.workspace.created", any(), any(), any(), any(), any()) }
    }

    /** #823 (iii) — no datasource layer (the default port) or a lake that is off: the creation is exactly what it was. */
    @Test
    fun `a port that grants nothing leaves the creation unchanged (#823)`() {
        val principal = principal(superAdmin = true, memberships = emptyList())
        val acme = workspace("acme")
        every { repository.nameExists("acme") } returns false
        every { repository.create("acme", "Acme", false, userId) } returns acme
        every { repository.findByName("acme") } returns acme

        service(ManagedDatasourceGrants { false }).create(principal, "acme", "Acme") shouldBe acme

        verify(exactly = 1) { auditLogger.log("auth.workspace.created", userId, null, null, null, any()) }
    }

    /** #823 — a creation that is refused before a row exists grants nothing: the port is behind every refusal. */
    @Test
    fun `no refusal of a creation reaches the managed-lake grant (#823)`() {
        var calls = 0
        val port =
            ManagedDatasourceGrants {
                calls++
                true
            }
        // role, name shape, duplicate name (pre-check), duplicate name (the racing insert's DuplicateKeyException)
        shouldThrow<RoleRequiredException> {
            service(port).create(principal(memberships = listOf(membership(wsA))), "acme", "Acme")
        }
        val admin = principal(superAdmin = true, memberships = emptyList())
        shouldThrow<WorkspaceNameInvalidException> { service(port).create(admin, "ACME Corp!", "Acme") }
        every { repository.nameExists("taken") } returns true
        shouldThrow<WorkspaceDuplicateNameException> { service(port).create(admin, "taken", "Taken") }
        every { repository.nameExists("raced") } returns false
        every { repository.create("raced", "Raced", false, userId) } throws
            org.springframework.dao.DuplicateKeyException("workspaces_name_key")
        shouldThrow<WorkspaceDuplicateNameException> { service(port).create(admin, "raced", "Raced") }

        calls shouldBe 0
    }

    @Test
    fun `a malformed workspace name is rejected before the database is touched`() {
        val principal = principal(superAdmin = true, memberships = emptyList())

        shouldThrow<WorkspaceNameInvalidException> { service().create(principal, "ACME Corp!", "Acme") }
        verify(exactly = 0) { repository.create(any(), any(), any(), any()) }
    }

    private fun user() =
        User(userId, "alice@company.com", "Alice", null, "google", "sub-1", true, false, Instant.now(), Instant.now(), null)

    @Test
    fun `revoking an invitation that does not exist is workspace-invitation-not-found, not the workspace 404`() {
        every { repository.findByName("alpha") } returns wsA
        every { invitationRepository.delete(wsA.id, "ghost@company.com") } returns false

        val thrown =
            shouldThrow<WorkspaceInvitationNotFoundException> {
                service().revokeInvitation(principal(memberships = listOf(membership(wsA))), "alpha", "Ghost@Company.com")
            }

        // The workspace resolved; the not-found thing is the INVITATION. The email was
        // normalized before the lookup, and the code is the §13.12 three-segment form.
        thrown.code shouldBe "workspace.invitation.not_found"
        thrown.status shouldBe 404
        thrown.details["email"] shouldBe "ghost@company.com"
    }

    @Test
    fun `revoking an invitation succeeds, is audited, and never touches memberships`() {
        every { repository.findByName("alpha") } returns wsA
        every { invitationRepository.delete(wsA.id, "bob@company.com") } returns true

        service().revokeInvitation(principal(memberships = listOf(membership(wsA))), "alpha", "bob@company.com")

        verify {
            auditLogger.log(
                "workspace.invitation_revoked",
                userId,
                null,
                null,
                null,
                match { it["workspace"] == "alpha" && it["email"] == "bob@company.com" },
            )
        }
        // A revocation touches the invitation table only: no membership row was written,
        // removed or reflagged (the visibility read above is read-only).
        verify(exactly = 0) { repository.removeMember(any(), any()) }
        verify(exactly = 0) { repository.addMember(any(), any(), any()) }
        verify(exactly = 0) { repository.setRole(any(), any(), any()) }
    }

    @Test
    fun `an invite whose domain the allowlist would refuse at login is refused AT INVITE, with the login's code`() {
        val allowlisted =
            WorkspaceService(
                repository,
                mockk(relaxed = true),
                userRepository,
                cache,
                lastUsed,
                auditLogger,
                invitationRepository,
                AuthProperties(allowlist = AuthProperties.Allowlist(listOf("company.com"))),
                WorkspaceContentCheck.NONE,
                demoSeeder,
            )
        every { repository.findByName("alpha") } returns wsA
        every { userRepository.findByEmail("intruder@elsewhere.org") } returns null
        every { userRepository.findDirectoryHumanForShare("intruder@elsewhere.org") } returns null

        val thrown =
            shouldThrow<InvitationDomainNotAllowedException> {
                allowlisted.addMember(
                    principal(memberships = listOf(membership(wsA))),
                    "alpha",
                    "intruder@elsewhere.org",
                    WorkspaceRole.AUTHOR,
                )
            }

        // The SAME code the login would refuse the address with — an invite that could
        // never be honoured is a trap — at a 400, because the caller's REQUEST is the
        // defect the API surface is answering.
        thrown.code shouldBe AuthErrorCodes.LOGIN_DOMAIN_NOT_ALLOWED
        thrown.status shouldBe 400
        // Nothing was stored, and nothing was audited as an invitation.
        verify(exactly = 0) { invitationRepository.upsert(any(), any(), any(), any()) }
        verify(exactly = 0) { auditLogger.log("workspace.member_invited", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `inviting into a DEACTIVATED workspace is workspace-inactive for the super admin who can see it`() {
        val deactivated = workspace("alpha", deactivatedAt = Instant.now())
        every { repository.findByName("alpha") } returns deactivated

        val thrown =
            shouldThrow<WorkspaceInactiveException> {
                service().addMember(principal(superAdmin = true), "alpha", "bob@company.com")
            }

        thrown.code shouldBe WorkspaceErrorCodes.INACTIVE
        thrown.status shouldBe 404
        verify(exactly = 0) { invitationRepository.upsert(any(), any(), any(), any()) }
    }

    @Test
    fun `the members listing returns both arrays through one resolution`() {
        every { repository.findByName("alpha") } returns wsA
        every { repository.membershipsOf(userId) } returns listOf(membership(wsA))
        every { repository.findMembersOf(wsA.id) } returns
            listOf(
                WorkspaceMemberRow(userId, "a@x.test", "A", WorkspaceRole.VIEWER, Instant.EPOCH),
            )
        every { invitationRepository.findByWorkspace(wsA.id) } returns
            listOf(
                WorkspaceInvitation(wsA.id, "b@x.test", WorkspaceRole.VIEWER, invitedBy = userId, invitedAt = Instant.EPOCH),
            )

        val listing = service().membersWithInvitations(principal(memberships = listOf(membership(wsA))), "alpha")

        listing.members.single().email shouldBe "a@x.test"
        listing.invitations.single().email shouldBe "b@x.test"
    }

    // ------------------------------------------------------------ key issuance per kind (#215 §3.1)

    /** An issuer of [role] in `alpha` (none when null), reached through the ONE resolution issuance uses. */
    private fun issuer(
        role: WorkspaceRole?,
        superAdmin: Boolean = false,
    ): AuthenticatedPrincipal {
        every { repository.findById(wsA.id) } returns wsA
        every { repository.findByName("alpha") } returns wsA
        // Each issuer is a fresh membership answer: the shared cache would otherwise serve the last one.
        cache.invalidateMemberships(userId)
        return principal(superAdmin = superAdmin, memberships = listOfNotNull(role?.let { membership(wsA, it) }))
    }

    @Test
    fun `an API key is a workspace admin's to create - an author is refused api_key_create by role`() {
        val refused =
            shouldThrow<RoleRequiredException> {
                service().requireIssuancePermission(issuer(WorkspaceRole.AUTHOR), wsA.id, ApiKeyKind.ENDPOINT)
            }
        refused.details["required"] shouldBe "api_key.create"
        refused.details["held"] shouldBe "author"

        service().requireIssuancePermission(issuer(WorkspaceRole.WORKSPACE_ADMIN), wsA.id, ApiKeyKind.ENDPOINT).id shouldBe wsA.id
    }

    @Test
    fun `a server key is a super admin's alone - a workspace admin is refused server_key_create`() {
        val refused =
            shouldThrow<RoleRequiredException> {
                service().requireIssuancePermission(issuer(WorkspaceRole.WORKSPACE_ADMIN), wsA.id, ApiKeyKind.SERVER)
            }
        refused.details["required"] shouldBe "server_key.create"
    }

    @Test
    fun `a super admin creates both kinds, member or not`() {
        listOf(null, WorkspaceRole.VIEWER).forEach { membershipRole ->
            listOf(ApiKeyKind.ENDPOINT, ApiKeyKind.SERVER).forEach { kind ->
                service().requireIssuancePermission(issuer(membershipRole, superAdmin = true), wsA.id, kind).id shouldBe wsA.id
            }
        }
    }

    @Test
    fun `mcp issuance is mcp_key-create's floor - held above viewer, refused for a viewer (keys v2 A14)`() {
        // An author (and every role above author) passes the floor; a viewer is refused.
        service().requireIssuancePermission(issuer(WorkspaceRole.AUTHOR), wsA.id, ApiKeyKind.MCP)
        service().requireIssuancePermission(issuer(WorkspaceRole.PROMOTER), wsA.id, ApiKeyKind.MCP)
        shouldThrow<RoleRequiredException> {
            service().requireIssuancePermission(issuer(WorkspaceRole.VIEWER), wsA.id, ApiKeyKind.MCP)
        }
    }

    @Test
    fun `issuance into a workspace the creator cannot reach is the 404, before any role is asked`() {
        every { repository.findById(wsB.id) } returns wsB
        every { repository.findByName("beta") } returns wsB
        shouldThrow<WorkspaceNotFoundException> {
            service().requireIssuancePermission(issuer(WorkspaceRole.WORKSPACE_ADMIN), wsB.id, ApiKeyKind.ENDPOINT)
        }
    }

    // ------------------------------------------------------------ non-human rows (#215 A.6, gate 5)

    /** A key's identity or the System row, as `users` stores it. */
    private fun nonHuman(kind: UserKind): User =
        User(
            UUID.randomUUID(),
            if (kind == UserKind.SYSTEM) "system@system.invalid" else "dpk_identitykey1@keys.invalid",
            "row",
            null,
            if (kind == UserKind.SYSTEM) UserService.SYSTEM_PROVIDER else UserService.KEY_PROVIDER,
            "subject",
            true,
            false,
            Instant.now(),
            Instant.now(),
            null,
            kind = kind,
        )

    @Test
    fun `a non-human row is never a member - addMember answers no such person and writes nothing`() {
        every { repository.findByName("alpha") } returns wsA
        val admin = principal(memberships = listOf(membership(wsA)))
        listOf(UserKind.SERVICE, UserKind.SYSTEM).forEach { kind ->
            val row = nonHuman(kind)
            every { userRepository.findByEmail(row.email) } returns row

            shouldThrow<WorkspaceService.UnknownMemberEmailException> { service().addMember(admin, "alpha", row.email) }
        }
        verify(exactly = 0) { repository.addMember(any(), any(), any()) }
        verify(exactly = 0) { invitationRepository.upsert(any(), any(), any(), any()) }
    }

    @Test
    fun `a non-human row never reaches the login hook - no invitation materialised, no workspace stamped`() {
        listOf(UserKind.SERVICE, UserKind.SYSTEM).forEach { kind ->
            val row = nonHuman(kind)
            invitationConsumer().consume(row)
            service().workspaceForLogin(row, row.email, LoginMethod.PWD).shouldBeNull()
        }
        verify(exactly = 0) { invitationRepository.materialiseFor(any(), any()) }
    }
}
