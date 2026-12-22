package co.datapipelines.web.ui

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.DirectoryUnavailableException
import co.datapipelines.auth.LocalPasswordService
import co.datapipelines.auth.MailKind
import co.datapipelines.auth.MailProperties
import co.datapipelines.auth.MailSend
import co.datapipelines.auth.MailSendRepository
import co.datapipelines.auth.User
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceMemberRow
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.ui.ExtendedModelMap
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication
import java.time.Instant
import java.util.UUID

class AdminUsersControllerTest {
    private val themeResolver = mockk<ThemeResolver>()
    private val authProperties = AuthProperties()
    private val users = mockk<UserService>()
    private val controller = AdminUsersController(themeResolver, authProperties, AdminUsersBrowseModel(users))

    private val userId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()

    private val adminPrincipal =
        AuthenticatedPrincipal(
            userId = userId,
            email = "admin@example.com",
            displayName = "Admin",
            // RBAC round 1: instance-wide user administration is the SUPER ADMIN's
            // (`users.is_admin`, auth.md §11A.2) — the fixture states the real authority.
            authMethod = AuthMethod.OIDC,
            workspace = WorkspaceContext(workspaceId, "acme"),
            superAdmin = true,
        )

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    @Test
    fun `admin users page returns view with theme`() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(adminPrincipal, null, emptyList())
        every { themeResolver.resolve(any()) } returns "saas"
        every { users.search("", 0, AdminUsersBrowseModel.DEFAULT_LIMIT) } returns emptyList()

        val model: ExtendedModelMap = ExtendedModelMap()
        val viewName = controller.users(model, mockk(relaxed = true))

        viewName shouldBe "admin/users"
        model["activeTheme"] shouldBe "saas"
    }

    /**
     * §5 (097 §B): the page renders the shell AND the initial rows. It used to paint three
     * skeleton rows and fetch the real ones from an inline script — a fourth first-paint
     * idiom on the one screen nobody was looking at.
     */
    @Test
    fun `the page fills the rows fragment's own model and carries no inline script`() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(adminPrincipal, null, emptyList())
        every { themeResolver.resolve(any()) } returns "saas"
        every { users.search("", 0, AdminUsersBrowseModel.DEFAULT_LIMIT) } returns emptyList()

        val model: ExtendedModelMap = ExtendedModelMap()
        controller.users(model, mockk(relaxed = true))

        model["userRows"] shouldBe emptyList<Any>()
        io.mockk.verify(exactly = 1) { users.search("", 0, AdminUsersBrowseModel.DEFAULT_LIMIT) }
    }

    @Test
    fun `admin users page renders the design-system table`() {
        val html =
            engine().process(
                "admin/users",
                WebContext(
                    JakartaServletWebApplication
                        .buildApplication(MockServletContext())
                        .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
                ).apply {
                    setVariable("_csrf", mapOf("token" to "t"))
                    setVariable("workspaceHeaderFragment", "")
                    setVariable("workspaceOptions", emptyList<Any>())
                    setVariable("activeWorkspace", "acme")
                    setVariable("activeTheme", "saas")
                    setVariable("authenticated", true)
                    setVariable("currentPath", "/admin/users")
                    setVariable("localEnabled", true)
                    setVariable("userRows", emptyList<AdminUserRow>())
                },
            )

        html shouldContain "<table class=\"ds-table\">"
        html shouldNotContain "border-bottom:1px solid var(--border-default)"
        // 097 §B: the rows come from the page's own model; nothing fetches them on load.
        // (The layout's own vendored <script src=…> tags stay — what left is the inline body.)
        html shouldNotContain "htmx.ajax"
        html shouldContain "No users found"
    }

    private fun engine(): SpringTemplateEngine =
        SpringTemplateEngine().apply {
            setTemplateResolver(
                ClassLoaderTemplateResolver().apply {
                    prefix = "templates/"
                    suffix = ".html"
                    characterEncoding = "UTF-8"
                },
            )
        }
}

class AdminUsersPartialControllerTest {
    private val userService = mockk<UserService>()
    private val localPasswordService = mockk<LocalPasswordService>()
    private val workspaceService = mockk<WorkspaceService>(relaxed = true)
    private val mailSends = mockk<MailSendRepository>()
    private val partialController =
        AdminUsersPartialController(
            userService,
            localPasswordService,
            AdminUsersBrowseModel(userService),
            workspaceService,
            MailProperties(),
            mailSends,
        )

    /** The same controller with mail ON (137): the credential goes to the user, not the screen. */
    private val mailOnController =
        AdminUsersPartialController(
            userService,
            localPasswordService,
            AdminUsersBrowseModel(userService),
            workspaceService,
            MailProperties(host = "smtp.example.com", from = "dp@example.com"),
            mailSends,
        )

    private val userId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()
    private val model = ExtendedModelMap()

    private val adminPrincipal =
        AuthenticatedPrincipal(
            userId = userId,
            email = "admin@example.com",
            displayName = "Admin",
            // RBAC round 1: instance-wide user administration is the SUPER ADMIN's
            // (`users.is_admin`, auth.md §11A.2) — the fixture states the real authority.
            authMethod = AuthMethod.OIDC,
            workspace = WorkspaceContext(workspaceId, "acme"),
            superAdmin = true,
        )

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    /**
     * #215 A.6: every row action looks its row up (`administrableUser`, people only) BEFORE it
     * mutates — the target here is a person unless a test says otherwise.
     */
    @BeforeEach
    fun aPersonByDefault() {
        every { userService.administrableUser(userId) } returns sampleUser()
    }

    private fun authenticate() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(adminPrincipal, null, emptyList())
    }

    private fun sampleUser() =
        User(
            id = userId,
            email = "user@example.com",
            displayName = "Test User",
            profilePictureUrl = null,
            provider = "google",
            providerSubject = "sub123",
            isActive = true,
            isAdmin = false,
            createdAt = Instant.parse("2026-08-01T00:00:00Z"),
            updatedAt = Instant.parse("2026-08-01T00:00:00Z"),
            lastLoginAt = null,
            themePreference = null,
        )

    /**
     * 097 §C: the responses are Thymeleaf fragments now, not Kotlin strings, so the assertions
     * below render what the browser would actually receive. That is the point of the migration
     * — the markup under test is the markup the page renders, not an imitation of it.
     */
    private fun render(result: Any): String {
        val view = result as String
        val engine =
            SpringTemplateEngine().apply {
                setTemplateResolver(
                    ClassLoaderTemplateResolver().apply {
                        prefix = "templates/"
                        suffix = ".html"
                        characterEncoding = "UTF-8"
                    },
                )
            }
        val context =
            WebContext(
                JakartaServletWebApplication
                    .buildApplication(MockServletContext())
                    .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
            ).withRoles()
        model.asMap().forEach { (k, v) -> context.setVariable(k, v) }
        // A `template :: fragment` view name (the mail-status partial) renders that fragment alone,
        // as Spring's Thymeleaf view resolver would.
        val fragment = view.substringAfter(" :: ", missingDelimiterValue = "").trim()
        return if (fragment.isEmpty()) {
            engine.process(
                view,
                context,
            )
        } else {
            engine.process(view.substringBefore(" :: ").trim(), setOf(fragment), context)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun refusal(result: Any) = result as org.springframework.http.ResponseEntity<String>

    @Test
    fun `search returns table rows`() {
        authenticate()
        every { userService.search("test", 0, 20) } returns listOf(sampleUser())

        val html = render(partialController.search(model, "test", 0, 20))

        html shouldContain "Test User"
        html shouldContain "user@example.com"
    }

    @Test
    fun `search rows render status and role as design-system badges, not styled spans`() {
        authenticate()
        every { userService.search("test", 0, 20) } returns listOf(sampleUser())

        val html = render(partialController.search(model, "test", 0, 20))

        // sampleUser is active and a non-admin (029: chips are ds-badge variants now).
        html shouldContain "ds-badge ds-badge-success"
        html shouldContain "ds-badge ds-badge-default"
        html shouldNotContain "padding:var(--gap-xs)"
        html shouldNotContain "background:var(--surface-tertiary)"
    }

    /**
     * 097 §C: the row actions carried `style="color:var(--accent-…)"` — an inline style,
     * written in Kotlin where no template audit could see it. They carry the semantic utility
     * class now, and the widened InlineWidthAuditTest is what keeps them from coming back.
     */
    @Test
    fun `the action buttons carry semantic classes, never an inline style`() {
        authenticate()
        every { userService.search("test", 0, 20) } returns listOf(sampleUser())

        val html = render(partialController.search(model, "test", 0, 20))

        html shouldNotContain "style="
        html shouldContain "ds-button-ghost ds-button-sm u-danger"
        html shouldContain "hx-patch=\"/partials/admin/users/$userId/deactivate\""
        html shouldContain "hx-target=\"#user-row-$userId\""
    }

    @Test
    fun `search with no results returns empty message`() {
        authenticate()
        every { userService.search("nobody", 0, 20) } returns emptyList()

        render(partialController.search(model, "nobody", 0, 20)) shouldContain "No users found"
    }

    /**
     * #215 A.6 (gate 11): a key's identity and the System row are not people — every row action,
     * the identity reset and the mail-status read answer 404 for them, looked up BEFORE any
     * mutation, so nothing is flipped, reset or reset-passworded.
     */
    @Test
    fun `every row action answers 404 for a non-person row, before any mutation`() {
        authenticate()
        val identity = UUID.randomUUID()
        every { userService.administrableUser(identity) } returns null

        listOf("activate", "deactivate", "promote", "demote", "disable-local", "unlock", "reset-password").forEach { action ->
            (partialController.toggle(model, identity, action) as ResponseEntity<*>).statusCode shouldBe HttpStatus.NOT_FOUND
        }
        (partialController.resetIdentity(model, identity) as ResponseEntity<*>).statusCode shouldBe HttpStatus.NOT_FOUND

        io.mockk.verify(exactly = 0) { userService.activate(any(), any()) }
        io.mockk.verify(exactly = 0) { userService.deactivate(any(), any()) }
        io.mockk.verify(exactly = 0) { userService.grantAdmin(any(), any()) }
        io.mockk.verify(exactly = 0) { userService.revokeAdmin(any(), any()) }
        io.mockk.verify(exactly = 0) { userService.resetIdentity(any(), any()) }
    }

    @Test
    fun `toggle unknown action returns bad request`() {
        authenticate()
        refusal(partialController.toggle(model, userId, "unknown_action")).statusCode shouldBe HttpStatus.BAD_REQUEST
    }

    @Test
    fun `identity reset returns the refreshed row and a toast that says what comes next (#187)`() {
        authenticate()
        every { userService.resetIdentity(userId, adminPrincipal.userId) } returns true
        every { userService.administrableUser(userId) } returns sampleUser()

        val html = render(partialController.resetIdentity(model, userId))

        html shouldContain "user-row-$userId"
        html shouldContain "Identity reset"
        html shouldContain "next sign-in"
        verify { userService.resetIdentity(userId, adminPrincipal.userId) }
    }

    @Test
    fun `create local user returns the new row plus the one-time password notice`() {
        authenticate()
        every { localPasswordService.createLocalUser("new@example.com", "New", adminPrincipal.userId) } returns
            LocalPasswordService.CreateResult.Success(sampleUser(), "ABCD-EFGH-JKLM")

        val html = render(partialController.createLocalUser(model, "new@example.com", "New"))

        html shouldContain "ABCD-EFGH-JKLM"
        html shouldContain "admin-notice"
        html shouldContain "Test User"
    }

    @Test
    fun `create local user with a taken email is a 409`() {
        authenticate()
        every { localPasswordService.createLocalUser("taken@example.com", "", adminPrincipal.userId) } returns
            LocalPasswordService.CreateResult.EmailTaken

        refusal(partialController.createLocalUser(model, "taken@example.com", "")).statusCode shouldBe HttpStatus.CONFLICT
    }

    @Test
    fun `create local user with the optional workspace also adds the membership - one act, no invitation`() {
        authenticate()
        every { localPasswordService.createLocalUser("new@example.com", "New", adminPrincipal.userId, "acme") } returns
            LocalPasswordService.CreateResult.Success(sampleUser(), "ABCD-EFGH-JKLM")
        every {
            workspaceService.addMember(
                any(),
                "acme",
                "new@example.com",
                WorkspaceRole.WORKSPACE_ADMIN,
            )
        } returns
            WorkspaceService.AddMemberOutcome.Added(
                WorkspaceMemberRow(UUID.randomUUID(), "new@example.com", "New", WorkspaceRole.VIEWER, Instant.EPOCH),
            )

        val html =
            render(
                partialController.createLocalUser(
                    model,
                    "new@example.com",
                    "New",
                    workspace = "acme",
                    role = "workspace_admin",
                ),
            )

        // The user exists by the time the membership is written, so the INVITATION
        // branch never fires: addMember resolves the row directly (113 §B.3).
        html shouldContain "ABCD-EFGH-JKLM"
        // Thymeleaf escapes the quotes in the note; assert on the un-escaped prefix.
        html shouldContain "also a member of"
    }

    @Test
    fun `create local user whose optional workspace add is refused keeps the user row and says so`() {
        authenticate()
        every { localPasswordService.createLocalUser("new@example.com", "New", adminPrincipal.userId, "gone") } returns
            LocalPasswordService.CreateResult.Success(sampleUser(), "ABCD-EFGH-JKLM")
        // The controller passes sampleUser()'s email — the freshly created row's.
        every { workspaceService.addMember(any(), "gone", "user@example.com", any()) } throws
            co.datapipelines.auth.WorkspaceNotFoundException("gone")

        val html =
            render(partialController.createLocalUser(model, "new@example.com", "New", workspace = "gone"))

        // The USER was created (the row + one-time password render); only the membership
        // was refused, and the message names the code so the admin knows the next step.
        html shouldContain "ABCD-EFGH-JKLM"
        html shouldContain "was refused"
    }

    @Test
    fun `reset password returns the row plus the one-time notice`() {
        authenticate()
        every { localPasswordService.resetPassword(userId, adminPrincipal.userId) } returns "WXYZ-2345-ABCD"
        every { userService.administrableUser(userId) } returns sampleUser()

        val html = render(partialController.toggle(model, userId, "reset-password"))

        html shouldContain "WXYZ-2345-ABCD"
        html shouldContain "admin-notice"
    }

    @Test
    fun `disable local and unlock swap the row`() {
        authenticate()
        every { localPasswordService.disableLocalAccess(userId, adminPrincipal.userId) } returns true
        every { localPasswordService.unlock(userId, adminPrincipal.userId) } returns true
        every { userService.administrableUser(userId) } returns sampleUser()

        render(partialController.toggle(model, userId, "disable-local")) shouldContain "user-row-$userId"
        render(partialController.toggle(model, userId, "unlock")) shouldContain "user-row-$userId"
    }

    @Test
    fun `create refusals now reach the user as a toast`() {
        authenticate()

        val response = refusal(partialController.createLocalUser(model, "not-an-email", ""))

        response.statusCode shouldBe HttpStatus.BAD_REQUEST // the status is unchanged
        response.headers.getFirst("HX-Retarget") shouldBe "#toast" // …and now deliverable
        response.headers.getFirst("HX-Reswap") shouldBe "beforeend"
        response.body shouldContain "ds-toast-danger"
        response.body shouldContain "valid email address"
    }

    @Test
    fun `a taken email refusal is a deliverable 409 toast`() {
        authenticate()
        every { localPasswordService.createLocalUser("taken@example.com", "", adminPrincipal.userId) } returns
            LocalPasswordService.CreateResult.EmailTaken

        val response = refusal(partialController.createLocalUser(model, "taken@example.com", ""))

        response.statusCode shouldBe HttpStatus.CONFLICT
        response.headers.getFirst("HX-Retarget") shouldBe "#toast"
        response.headers.getFirst("HX-Reswap") shouldBe "beforeend"
        response.body shouldContain "ds-toast-danger"
        response.body shouldContain "already exists"
    }

    @Test
    fun `a held login directory is a deliverable 503 toast that never calls the address taken`() {
        authenticate()
        every { localPasswordService.createLocalUser("held@example.com", "", adminPrincipal.userId) } returns
            LocalPasswordService.CreateResult.DirectoryUnavailable

        val response = refusal(partialController.createLocalUser(model, "held@example.com", ""))

        response.statusCode shouldBe HttpStatus.SERVICE_UNAVAILABLE
        response.headers.getFirst("HX-Retarget") shouldBe "#toast"
        response.body shouldContain "ds-toast-danger"
        response.body shouldNotContain "already exists"
    }

    @Test
    fun `a row action the login directory refuses is a 409 toast, and a held directory a 503, without the reason code`() {
        val conflict = DirectoryReservationConflictException("credential_unavailable", UUID.randomUUID())
        val held = DirectoryUnavailableException("directory_readiness_held", UUID.randomUUID())

        listOf(conflict to HttpStatus.CONFLICT, held to HttpStatus.SERVICE_UNAVAILABLE).forEach { (thrown, status) ->
            val response = partialController.directoryRefused(thrown)

            response.statusCode shouldBe status
            response.headers.getFirst("HX-Retarget") shouldBe "#toast"
            response.body.shouldNotBeNull().also {
                it shouldContain "ds-toast-danger"
                it shouldNotContain thrown.reasonCode
                it shouldNotContain thrown.correlationId.toString()
            }
        }
    }

    @Test
    fun `create success keeps the one-time password inline and only points at it`() {
        authenticate()
        every { localPasswordService.createLocalUser("new@example.com", "New", adminPrincipal.userId) } returns
            LocalPasswordService.CreateResult.Success(sampleUser(), "ABCD-EFGH-JKLM")

        val html = render(partialController.createLocalUser(model, "new@example.com", "New"))

        html shouldContain "id=\"admin-notice\" hx-swap-oob=\"true\"" // unchanged (inline form)
        html shouldContain "ABCD-EFGH-JKLM" // still inline, persistent
        html shouldContain "hx-swap-oob=\"beforeend:#toast\""
        val toastBody = html.substringAfter("beforeend:#toast")
        toastBody shouldNotContain "ABCD-EFGH-JKLM" // never in the toast
    }

    @Test
    fun `a row action keeps the row swap and gains a toast naming the action and the email`() {
        authenticate()
        every { userService.deactivate(userId, adminPrincipal.userId) } returns true
        every { userService.administrableUser(userId) } returns sampleUser()

        val html = render(partialController.toggle(model, userId, "deactivate"))

        html shouldContain "id=\"user-row-$userId\""
        html shouldContain "hx-swap-oob=\"beforeend:#toast\""
        html shouldContain "User deactivated"
        html shouldContain "user@example.com"
    }

    @Test
    fun `reset password keeps the notice and only points a toast at it`() {
        authenticate()
        every { localPasswordService.resetPassword(userId, adminPrincipal.userId) } returns "WXYZ-2345-ABCD"
        every { userService.administrableUser(userId) } returns sampleUser()

        val html = render(partialController.toggle(model, userId, "reset-password"))

        html shouldContain "hx-swap-oob=\"beforeend:#toast\""
        val toastBody = html.substringAfter("beforeend:#toast")
        toastBody shouldNotContain "WXYZ-2345-ABCD" // the secret stays in the inline notice only
    }

    // ---- 137: what the screen shows when mail is ON --------------------------------

    private fun claim(
        kind: MailKind,
        status: MailSend.Status,
        actId: UUID = userId,
    ) = MailSend(
        id = UUID.randomUUID(),
        userId = userId,
        kind = kind,
        actId = actId,
        recipient = "user@example.com",
        claimedAt = Instant.EPOCH,
        sentAt = if (status == MailSend.Status.SENT) Instant.EPOCH else null,
        messageId = if (status == MailSend.Status.SENT) "<m@dp>" else null,
        error = if (status == MailSend.Status.FAILED) "MailSendException: relay refused" else null,
    )

    @Test
    fun `with mail on, create shows emailed-to with the claim's outcome and never the password`() {
        authenticate()
        every { localPasswordService.createLocalUser("new@example.com", "New", adminPrincipal.userId) } returns
            LocalPasswordService.CreateResult.Success(sampleUser(), "ABCD-EFGH-JKLM")
        every { mailSends.find(userId, MailKind.WELCOME, userId) } returns claim(MailKind.WELCOME, MailSend.Status.SENT)

        val html = render(mailOnController.createLocalUser(model, "new@example.com", "New"))

        html shouldNotContain "ABCD-EFGH-JKLM"
        html shouldContain "admin-notice"
        html shouldContain "Emailed to"
        html shouldContain "user@example.com"
        html shouldContain "sent"
        html shouldNotContain "hx-get" // terminal: no poll
        val toastBody = html.substringAfter("beforeend:#toast")
        toastBody shouldNotContain "ABCD-EFGH-JKLM"
    }

    @Test
    fun `with mail on, a pending claim polls the mail-status partial and a failed one shows the error`() {
        authenticate()
        every { localPasswordService.createLocalUser("new@example.com", "New", adminPrincipal.userId) } returns
            LocalPasswordService.CreateResult.Success(sampleUser(), "ABCD-EFGH-JKLM")
        every { mailSends.find(userId, MailKind.WELCOME, userId) } returns claim(MailKind.WELCOME, MailSend.Status.PENDING)

        val pending = render(mailOnController.createLocalUser(model, "new@example.com", "New"))

        pending shouldContain "hx-get=\"/partials/admin/users/$userId/mail/welcome?act=$userId\""
        pending shouldContain "sending"
        pending shouldNotContain "ABCD-EFGH-JKLM"

        every { mailSends.find(userId, MailKind.WELCOME, userId) } returns claim(MailKind.WELCOME, MailSend.Status.FAILED)
        every { userService.administrableUser(userId) } returns sampleUser()
        model.clear()
        val failed = render(mailOnController.mailStatus(model, userId, "welcome", userId))

        failed shouldContain "failed"
        failed shouldContain "relay refused"
        failed shouldNotContain "hx-get"
    }

    @Test
    fun `with mail on, reset shows the LATEST reset's outcome, not the password`() {
        authenticate()
        every { localPasswordService.resetPassword(userId, adminPrincipal.userId) } returns "WXYZ-2345-ABCD"
        every { userService.administrableUser(userId) } returns sampleUser()
        val resetId = UUID.randomUUID()
        every { mailSends.latest(userId, MailKind.PASSWORD_RESET) } returns
            claim(MailKind.PASSWORD_RESET, MailSend.Status.PENDING, actId = resetId)

        val html = render(mailOnController.toggle(model, userId, "reset-password"))

        html shouldNotContain "WXYZ-2345-ABCD"
        html shouldContain "Emailed to"
        html shouldContain "hx-get=\"/partials/admin/users/$userId/mail/password_reset?act=$resetId\""
    }

    @Test
    fun `with mail off, create and reset show the password exactly as before`() {
        authenticate()
        every { localPasswordService.createLocalUser("new@example.com", "New", adminPrincipal.userId) } returns
            LocalPasswordService.CreateResult.Success(sampleUser(), "ABCD-EFGH-JKLM")

        val html = render(partialController.createLocalUser(model, "new@example.com", "New"))

        html shouldContain "ABCD-EFGH-JKLM"
        html shouldNotContain "Emailed to"
    }

    @Test
    fun `the mail-status partial for an unknown claim says nothing was sent and does not poll`() {
        authenticate()
        every { mailSends.find(userId, MailKind.WELCOME, userId) } returns null
        every { userService.administrableUser(userId) } returns sampleUser()

        val html = render(mailOnController.mailStatus(model, userId, "welcome", userId))

        html shouldContain "no send was recorded"
        html shouldNotContain "hx-get"
    }
}
