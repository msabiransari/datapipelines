package co.datapipelines.web.ui

import co.datapipelines.application.endpoints.EndpointKeyBinding
import co.datapipelines.application.endpoints.EndpointKeyBindingRepository
import co.datapipelines.application.endpoints.EndpointKeyService
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPublishService
import co.datapipelines.application.endpoints.ManagedEndpointKeys
import co.datapipelines.application.endpoints.PublishedEndpoint
import co.datapipelines.application.endpoints.PublishedEndpointRepository
import co.datapipelines.auth.ApiKey
import co.datapipelines.auth.ApiKeyExpiryInvalidException
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.ApiKeyRepository
import co.datapipelines.auth.ApiKeyService
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.IssuedApiKey
import co.datapipelines.auth.KeyKindNotMintableException
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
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
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 091 — `/settings/api-keys` is a LINK now (ui-screens.md §4.10); 179 repointed it at the
 * Keys page, and keys v2 (A15) retired the top-bar chip: every kind, the `mcp` key
 * included, is created on `/api-keys`. What this test protects is that the
 * redirect-by-hand is not a dead end: the route still answers, and the page it renders
 * points at the screen the keys live on.
 */
class ApiKeysControllerTest {
    private val themeResolver = mockk<ThemeResolver>()
    private val controller = ApiKeysController(themeResolver)

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    @Test
    fun `the settings route still answers, and reads no keys at all`() {
        every { themeResolver.resolve(any()) } returns "saas"

        val model: ExtendedModelMap = ExtendedModelMap()
        val viewName = controller.apiKeys(model, mockk(relaxed = true))

        viewName shouldBe "settings/api-keys"
        model["activeTheme"] shouldBe "saas"
        // The page has nothing to hide, so it asks the repository for nothing — the whole
        // point of reducing it. A `keys` attribute here would mean the table came back.
        model.containsKey("keys") shouldBe false
    }

    @Test
    fun `the page is the pointer and nothing else - no table, no form, no secret`() {
        val html =
            engine().process(
                "settings/api-keys",
                webContext().apply { fillLayoutChrome() },
            )

        html shouldContain "/api-console"
        // Keys v2 (233, A15) retired the top-bar chip: the pointer points at the Keys page now.
        html shouldContain "Keys page"
        html shouldNotContain "MCP key is in the top bar"
        // …and the link to the Keys page renders — navApiKeys is true for every member with
        // a workspace (withRoles defaults to the fullest set), never a table or form here.
        html shouldContain "href=\"/api-keys\""
        html shouldNotContain "id=\"keys-table\""
        html shouldNotContain "createKeyForm"
        html shouldNotContain "shown once"
    }

    private fun WebContext.fillLayoutChrome() {
        setVariable("_csrf", mapOf("token" to "t"))
        setVariable("workspaceHeaderFragment", "")
        setVariable("workspaceOptions", emptyList<Any>())
        setVariable("activeWorkspace", "acme")
        setVariable("activeTheme", "saas")
        setVariable("authenticated", true)
        setVariable("currentPath", "/settings/api-keys")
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

    private fun webContext(): WebContext =
        WebContext(
            JakartaServletWebApplication
                .buildApplication(MockServletContext())
                .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
        ).withRoles()
}

/**
 * Keys v2 (A15) — the ONE partial left of the top bar's pair: the show-once secret read,
 * now serving the KEYS PAGE (the chip and delete-to-rotate are gone with the login mint).
 *
 * The properties worth a test here are the ones a screenshot cannot show: the secret is
 * served ONLY by the copy endpoint (never rendered into a page), only the key's CREATOR may
 * open it, and a cross-site or navigating request is refused before the one-shot open —
 * the copy survives for the real Copy click.
 */
class ApiKeysPartialControllerTest {
    private val apiKeyService = mockk<ApiKeyService>()
    private val controller = ApiKeysPartialController(apiKeyService)

    private val userId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()

    private val principal =
        AuthenticatedPrincipal(
            userId = userId,
            email = "a@b.c",
            displayName = "A",
            authMethod = AuthMethod.OIDC,
            workspace = WorkspaceContext(workspaceId, "acme"),
        )

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    private fun authenticate() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    @Test
    fun `the secret endpoint serves the opened plaintext, no-store, or 404`() {
        authenticate()
        every { apiKeyService.openSealedSecret("dpk_abc123", userId) } returns "dpk_abc123.supersecret"

        val response = controller.secret("dpk_abc123")

        response.statusCode shouldBe HttpStatus.OK
        response.body shouldBe "dpk_abc123.supersecret"
        response.headers.cacheControl shouldBe "no-store"

        // A key minted before V31 — or after its one read — has nothing to open.
        every { apiKeyService.openSealedSecret("dpk_abc123", userId) } returns null
        controller.secret("dpk_abc123").statusCode shouldBe HttpStatus.NOT_FOUND
    }

    @Test
    fun `the secret endpoint refuses a cross-site or navigating request before it opens anything`() {
        authenticate()
        every { apiKeyService.openSealedSecret("dpk_abc123", userId) } returns "dpk_abc123.supersecret"

        // A hostile page's link or window.open, a sibling subdomain, the address bar: all 403,
        // and the one-shot open never runs — the copy survives for the real Copy click.
        controller.secret("dpk_abc123", "cross-site", "navigate").statusCode shouldBe HttpStatus.FORBIDDEN
        controller.secret("dpk_abc123", "cross-site", "no-cors").statusCode shouldBe HttpStatus.FORBIDDEN
        controller.secret("dpk_abc123", "same-site", "cors").statusCode shouldBe HttpStatus.FORBIDDEN
        controller.secret("dpk_abc123", "none", "navigate").statusCode shouldBe HttpStatus.FORBIDDEN
        controller.secret("dpk_abc123", "same-origin", "navigate").statusCode shouldBe HttpStatus.FORBIDDEN
        verify(exactly = 0) { apiKeyService.openSealedSecret(any(), any()) }

        // The page's own copy fetch (same-origin, cors) opens it.
        val response = controller.secret("dpk_abc123", "same-origin", "cors")
        response.statusCode shouldBe HttpStatus.OK
        response.body shouldBe "dpk_abc123.supersecret"
        verify(exactly = 1) { apiKeyService.openSealedSecret("dpk_abc123", userId) }
    }

    @Test
    fun `a principal with no workspace has nothing to open`() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(
                principal.copy(workspace = null),
                null,
                emptyList(),
            )

        controller.secret("dpk_abc123").statusCode shouldBe HttpStatus.NOT_FOUND
        verify(exactly = 0) { apiKeyService.openSealedSecret(any(), any()) }
    }
}

/**
 * 179 (D17) — the `/api-keys` page's partials: create, delete, associate.
 *
 * The properties worth a test here are the ones a screenshot cannot show: the secret appears
 * in exactly ONE render and the toast only points at it; the table refresh is an OOB swap at
 * TABLE level (a nested `tbody` OOB element is destroyed by the browser's fragment parser);
 * and the form's own values are re-resolved server-side, so a hand-crafted POST gets the
 * same answer the form's user would.
 */
class ApiKeysAdminControllerTest {
    private val apiKeyService = mockk<ApiKeyService>()
    private val apiKeyRepository = mockk<ApiKeyRepository>()

    // The real issuance service, so the kind/bindings contract is exercised rather than
    // stubbed — a mock here would let a contradiction through that production refuses.
    private val bindingRepository = mockk<EndpointKeyBindingRepository>(relaxed = true)
    private val auditSink = mockk<AuditEventSink>(relaxed = true)
    private val publishedEndpoints = mockk<co.datapipelines.application.endpoints.PublishedEndpointRepository>()
    private val publishing = mockk<EndpointPublishService>()

    // L5 — the dashboard bindings' own service/table pair, the dashboard family's reads relaxed
    // (the picker's folders derive from them).
    private val dashboardBindingRepository = mockk<co.datapipelines.application.dashboards.DashboardKeyBindingRepository>(relaxed = true)

    private val dashboardKeys = mockk<co.datapipelines.application.dashboards.DashboardKeyService>(relaxed = true)

    private val dashboards = mockk<co.datapipelines.visualization.DashboardService>(relaxed = true)
    private val userRepository = mockk<UserRepository>()
    private val themeResolver = mockk<ThemeResolver>()
    private val controller =
        ApiKeysAdminController(
            apiKeyService,
            apiKeyRepository,
            EndpointKeyService(
                apiKeyService,
                bindingRepository,
                auditSink,
                publishedEndpoints,
                AuthoringGuard(true),
                ManagedEndpointKeys.NONE,
            ),
            publishing,
            ApiKeyRows(bindingRepository, dashboardBindingRepository),
            bindingRepository,
            dashboardKeys,
            dashboardBindingRepository,
            dashboards,
            userRepository,
            themeResolver,
        )

    private val userId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()

    private val principal =
        AuthenticatedPrincipal(
            userId = userId,
            email = "a@b.c",
            displayName = "A",
            authMethod = AuthMethod.OIDC,
            workspace = WorkspaceContext(workspaceId, "acme", co.datapipelines.auth.WorkspaceRole.WORKSPACE_ADMIN),
        )

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    private fun authenticate() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun sampleKey(id: String = "dpk_abc123") =
        ApiKey(
            id = id,
            userId = userId,
            name = "ci",
            keyHash = "hash",
            isRevoked = false,
            createdAt = Instant.parse("2026-08-01T00:00:00Z"),
            lastUsedAt = null,
            expiresAt = null,
            workspaceId = workspaceId,
            workspaceName = "acme",
            kind = ApiKeyKind.ENDPOINT,
            role = KeyRole.API_CALLER,
        )

    private fun sampleIssued() =
        IssuedApiKey(
            record = sampleKey(),
            plaintext = "dpk_abc123.supersecret",
        )

    private fun stubPageReads() {
        // The picker is derived from the same published tree the bind-time check reads (#1137: a save changes GET nodes
        // only within what the form offered, the picker's nodes for a form without bindingsOffered).
        every { publishing.list(any()) } returns
            listOf(publishedAt("/nyc/v1/revenue/{borough}"), publishedAt("/lending/v1/summary"))
        // The page reads the workspace's keys of EVERY kind (keys v2) and labels their users.
        every { apiKeyRepository.findByWorkspace(workspaceId) } returns listOf(sampleKey())
        every { userRepository.findById(userId) } returns null
        // #191: the bind-time check reads the workspace's published tree; these fixtures bind
        // under /nyc and /lending, so both subtrees are published here.
        every { publishedEndpoints.findByWorkspace(workspaceId) } returns
            listOf(publishedAt("/nyc/v1/revenue/{borough}"), publishedAt("/lending/v1/summary"))
    }

    private fun publishedAt(
        pattern: String,
        method: co.datapipelines.application.endpoints.EndpointMethod = co.datapipelines.application.endpoints.EndpointMethod.GET,
    ) = co.datapipelines.application.endpoints.PublishedEndpoint.of(
        id = UUID.randomUUID(),
        workspaceId = workspaceId,
        pathPattern = pattern,
        isEnabled = true,
        createdBy = userId,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
        method = method,
    )

    @Test
    fun `create mints through the shared service and returns the once-shown panel`() {
        authenticate()
        stubPageReads()
        every { apiKeyService.issue(any(), any(), any(), any(), ApiKeyKind.ENDPOINT, null) } returns sampleIssued()

        val model: ExtendedModelMap = ExtendedModelMap()
        val viewName = controller.create("endpoint", null, "ci", null, null, null, model)

        viewName shouldBe "partials/api-key-created"
        model["key"] shouldBe "dpk_abc123.supersecret"
        model["keyId"] shouldBe "dpk_abc123"
        model["keyKind"] shouldBe "endpoint"
        // #215: the panel names the key's role — its kind's for the transport kinds (keys v2
        // gives the mcp kind the CHOICE).
        model["keyRole"] shouldBe "api caller"
    }

    @Test
    fun `create carries the requested role for an mcp key - the subset rule is the service's (A14)`() {
        authenticate()
        stubPageReads()
        val requestedRole = slot<KeyRole>()
        every { apiKeyService.issue(any(), any(), any(), any(), ApiKeyKind.MCP, capture(requestedRole)) } returns
            IssuedApiKey(
                record = sampleKey().copy(kind = ApiKeyKind.MCP, role = KeyRole.AUTHOR, name = "agent"),
                plaintext = "dpk_abc123.supersecret",
            )

        val model: ExtendedModelMap = ExtendedModelMap()
        val viewName = controller.create("mcp", "author", "agent", null, null, null, model)

        viewName shouldBe "partials/api-key-created"
        model["keyKind"] shouldBe "mcp"
        model["keyRole"] shouldBe "author"
        requestedRole.captured shouldBe KeyRole.AUTHOR
    }

    @Test
    fun `no kind, no mint - the catalogued refusal (keys v2 A15)`() {
        authenticate()
        stubPageReads()

        val refused =
            shouldThrow<KeyKindNotMintableException> {
                controller.create(null, null, "ci", null, null, null, ExtendedModelMap())
            }

        refused.code shouldBe "auth.key_kind_not_mintable"
        refused.status shouldBe 400
    }

    @Test
    fun `a pre-v2 kind wire word is an unknown kind now - refused, never reinterpreted (A19)`() {
        authenticate()
        stubPageReads()

        val refused =
            shouldThrow<DatapipelinesException> {
                controller.create("user", null, "ci", null, null, null, ExtendedModelMap())
            }

        refused.code shouldBe PipelineErrorCodes.Endpoint.KEY_KIND_REFUSED
        refused.details["reason"] shouldBe "kind_unknown"
    }

    @Test
    fun `an unknown kind is a catalogued refusal, not a 500`() {
        authenticate()

        val refused =
            shouldThrow<DatapipelinesException> {
                controller.create("wizard", null, "k", null, null, null, ExtendedModelMap())
            }

        refused.code shouldBe PipelineErrorCodes.Endpoint.KEY_KIND_REFUSED
        refused.details["reason"] shouldBe "kind_unknown"
    }

    @Test
    fun `the expiry select becomes an instant server-side, and a bad one is refused`() {
        authenticate()
        stubPageReads()
        val expires = slot<Instant>()
        every {
            apiKeyService.issue(any(), any(), any(), capture(expires), ApiKeyKind.ENDPOINT, any())
        } returns sampleIssued()

        controller.create("endpoint", null, "k", "30", null, null, ExtendedModelMap())
        val thirtyDays = Duration.between(Instant.now(), expires.captured).toDays()
        withClue("30 days from now, give or take the test's own clock") {
            (thirtyDays in 29..30) shouldBe true
        }

        // …and the form's values are not trusted: a preset nobody rendered is a 400, not a
        // silently unexpiring key. Broadening the credential is the wrong way to fail.
        val refused =
            shouldThrow<ApiKeyExpiryInvalidException> {
                controller.create("endpoint", null, "k", "3000", null, null, ExtendedModelMap())
            }
        refused.details["reason"] shouldBe "unknown_preset"
    }

    @Test
    fun `associations arrive as repeated checkboxes and reach issuance as paths`() {
        authenticate()
        stubPageReads()
        every { apiKeyService.issue(any(), any(), any(), any(), ApiKeyKind.ENDPOINT, null) } returns sampleIssued()

        controller.create("endpoint", null, "serve", null, null, listOf("/nyc", "/lending"), ExtendedModelMap())

        verify { bindingRepository.insert(match { it.pathPrefix == "/nyc" }) }
        verify { bindingRepository.insert(match { it.pathPrefix == "/lending" }) }
    }

    @Test
    fun `create renders the secret once, refreshes the table out-of-band, and toasts a pointer`() {
        authenticate()
        stubPageReads()
        every { apiKeyService.issue(any(), any(), any(), any(), ApiKeyKind.ENDPOINT, null) } returns sampleIssued()

        val model: ExtendedModelMap = ExtendedModelMap()
        val view = controller.create("endpoint", null, "ci", null, null, null, model)
        val html =
            engine().process(
                view,
                webContext().apply { model.forEach { (k, v) -> setVariable(k, v) } },
            )

        html shouldContain "Your new API key (shown once)" // the secret persists inline
        html shouldContain "hx-swap-oob=\"beforeend:#toast\""
        html shouldContain "copy it now" // the toast POINTS, never carries
        // …and the issued plaintext never appears anywhere after the OOB marker.
        html.substringAfter("hx-swap-oob=\"beforeend:#toast\"") shouldNotContain "dpk_abc123.supersecret"
        // E2: the table is refreshed out-of-band, from the same markup as the page. The OOB
        // element MUST be the <table>: a <tbody hx-swap-oob> nested inside the response's div is
        // DESTROYED by the browser's HTML parser (table-only tags outside table context are
        // dropped tokens — verified against htmx 2.0.10's makeFragment in a real browser), so
        // the refresh would silently never happen.
        Regex("""<table[^>]*id="keys-table"[^>]*hx-swap-oob="true"""")
            .containsMatchIn(html) shouldBe true
        html shouldNotContain "<tbody id=\"keys-table-body\" hx-swap-oob"
        html shouldContain "id=\"keys-table-body\""
    }

    @Test
    fun `delete hands the PRINCIPAL to the one revocation verb and rebuilds the rows (A14)`() {
        authenticate()
        every { apiKeyRepository.findById("dpk_abc123") } returns sampleKey()
        every { apiKeyService.revokeAs(match { it.userId == userId }, "dpk_abc123") } returns true
        every { publishing.list(any()) } returns emptyList()
        every { apiKeyRepository.findByWorkspace(workspaceId) } returns listOf(sampleKey().copy(isRevoked = true))
        every { userRepository.findById(userId) } returns null

        val model: ExtendedModelMap = ExtendedModelMap()
        val view = controller.revoke("dpk_abc123", model)
        val html =
            engine().process(
                view,
                webContext().apply { model.forEach { (k, v) -> setVariable(k, v) } },
            )

        view shouldBe "partials/api-keys-rows"
        // A14: the created-by / api_key.revoke / server_key.revoke judgement is the SERVICE's —
        // both delete routes hand it the principal and render its answer.
        verify { apiKeyService.revokeAs(match { it.userId == userId }, "dpk_abc123") }
        html shouldContain "hx-swap-oob=\"beforeend:#toast\""
        html shouldContain ">deleted<"
    }

    @Test
    fun `a silent refusal redraws the table and discloses nothing (A14)`() {
        authenticate()
        stubPageReads()
        every { apiKeyRepository.findById("dpk_other") } returns
            sampleKey("dpk_other").copy(workspaceId = UUID.randomUUID())
        every { apiKeyService.revokeAs(any(), "dpk_other") } returns false

        val model: ExtendedModelMap = ExtendedModelMap()
        val view = controller.revoke("dpk_other", model)

        view shouldBe "partials/api-keys-rows"
        verify { apiKeyService.revokeAs(any(), "dpk_other") }
    }

    @Test
    fun `associate writes the delta between the posted set and the current bindings - an older form never removes what it did not show`() {
        // #1137: /old is bound but no published route lies under it, so the picker (the only nodes a form drawn before
        // #1137 rendered) never showed it. An unrelated save from such a form adds /lending and leaves /old alone.
        authenticate()
        stubPageReads()
        every { apiKeyRepository.findById("dpk_abc123") } returns sampleKey()
        every { bindingRepository.findByKey("dpk_abc123") } returns
            listOf(
                co.datapipelines.application.endpoints
                    .EndpointKeyBinding("/nyc", "dpk_abc123", workspaceId, userId, Instant.now()),
                co.datapipelines.application.endpoints
                    .EndpointKeyBinding("/old", "dpk_abc123", workspaceId, userId, Instant.now()),
            )

        associate("dpk_abc123", listOf("/nyc", "/lending"), null, null)

        // /nyc was already bound (idempotent), /lending is added, /old (never offered) is kept.
        verify(exactly = 1) { bindingRepository.insert(match { it.pathPrefix == "/lending" }) }
        verify(exactly = 0) { bindingRepository.insert(match { it.pathPrefix == "/nyc" }) }
        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }

        // The current form OFFERS /old (bindingsOffered) and drew it ticked (bindingsDrawn) — unticking it there is the
        // explicit removal.
        associate(
            "dpk_abc123",
            listOf("/nyc"),
            null,
            null,
            bindingsOffered = listOf("/", "/nyc", "/lending", "/old"),
            bindingsDrawn = listOf("/nyc", "/old"),
        )

        verify(exactly = 1) { bindingRepository.delete("/old", "dpk_abc123", workspaceId) }
        verify(exactly = 0) { bindingRepository.delete("/nyc", any(), any(), any()) }
    }

    @Test
    fun `associate judges GET node grants only - a mutation grant is neither the GET grant nor removed by it`() {
        // #1037: the form edits GET node grants. A POST grant at /lending/v1/summary is a different grant:
        // posting that path must ADD the GET node grant, and must never remove or reuse the POST grant.
        authenticate()
        stubPageReads()
        every { apiKeyRepository.findById("dpk_abc123") } returns sampleKey()
        every { bindingRepository.findByKey("dpk_abc123") } returns
            listOf(
                co.datapipelines.application.endpoints
                    .EndpointKeyBinding("/nyc", "dpk_abc123", workspaceId, userId, Instant.now()),
                co.datapipelines.application.endpoints.EndpointKeyBinding(
                    "/lending/v1/summary",
                    "dpk_abc123",
                    workspaceId,
                    userId,
                    Instant.now(),
                    co.datapipelines.application.endpoints.EndpointMethod.POST,
                    java.util.UUID.randomUUID(),
                ),
            )

        associate("dpk_abc123", listOf("/nyc", "/lending/v1/summary"), null, null, ExtendedModelMap())

        verify(exactly = 1) {
            bindingRepository.insert(
                match { it.pathPrefix == "/lending/v1/summary" && it.method == co.datapipelines.application.endpoints.EndpointMethod.GET },
            )
        }

        // Leaving the path out of the form is a GET-only delta too: the POST grant is not the form's to remove.
        associate("dpk_abc123", listOf("/nyc"), null, null, ExtendedModelMap())

        verify(exactly = 0) { bindingRepository.delete("/lending/v1/summary", any(), any(), any()) }
    }

    @Test
    fun `associate writes the method-grant delta over the OFFERED routes only, each grant on exactly its route`() {
        // #1040: the form's method grants. POST is checked (bind it, with its method, on that route), DELETE is offered
        // but unchecked (unbind it), and the PUT grant on a route the form never offered is not the form's to remove.
        authenticate()
        stubPageReads()
        val post = publishedAt("/lending/v1/applications", co.datapipelines.application.endpoints.EndpointMethod.POST)
        every { apiKeyRepository.findById("dpk_abc123") } returns sampleKey()
        every {
            publishedEndpoints.findByPath(
                "/lending/v1/applications",
                co.datapipelines.application.endpoints.EndpointMethod.POST,
            )
        } returns
            post
        every { bindingRepository.findByKey("dpk_abc123") } returns
            listOf(
                grant("/lending/v1/applications/{id}", co.datapipelines.application.endpoints.EndpointMethod.DELETE),
                grant("/lending/v1/other", co.datapipelines.application.endpoints.EndpointMethod.PUT),
            )

        associate(
            "dpk_abc123",
            null,
            listOf("POST /lending/v1/applications", "PUT /lending/v1/not-offered"),
            listOf("POST /lending/v1/applications", "DELETE /lending/v1/applications/{id}"),
            ExtendedModelMap(),
        )

        verify(exactly = 1) {
            bindingRepository.insert(
                match {
                    it.pathPrefix == "/lending/v1/applications" &&
                        it.method == co.datapipelines.application.endpoints.EndpointMethod.POST &&
                        it.endpointId == post.id
                },
            )
        }
        verify(exactly = 1) {
            bindingRepository.delete(
                "/lending/v1/applications/{id}",
                "dpk_abc123",
                workspaceId,
                co.datapipelines.application.endpoints.EndpointMethod.DELETE,
            )
        }
        // A checked value the form did not offer is ignored, and the grant on a route it did not show survives.
        verify(exactly = 0) { bindingRepository.insert(match { it.pathPrefix == "/lending/v1/not-offered" }) }
        verify(exactly = 0) { bindingRepository.delete("/lending/v1/other", any(), any(), any()) }
        // No GET node grant was created or removed by a grant save.
        verify(exactly = 0) { bindingRepository.insert(match { it.method == co.datapipelines.application.endpoints.EndpointMethod.GET }) }
    }

    @Test
    fun `a hand-crafted grant that is not a mutation route is refused before anything is written`() {
        authenticate()
        stubPageReads()
        every { apiKeyRepository.findById("dpk_abc123") } returns sampleKey()
        every { bindingRepository.findByKey("dpk_abc123") } returns emptyList()
        listOf("GET /nyc/v1/revenue", "PATCH /lending/v1/applications", "POST").forEach { raw ->
            val refused =
                shouldThrow<DatapipelinesException> {
                    associate("dpk_abc123", null, listOf(raw), listOf(raw), ExtendedModelMap())
                }
            refused.code shouldBe PipelineErrorCodes.Endpoint.METHOD_INVALID
        }
        verify(exactly = 0) { bindingRepository.insert(any()) }
        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }
    }

    @Test
    fun `the redrawn associations form offers each published mutation route as a method grant, checked when held`() {
        // #1040: the redraw after a save carries the pickers (before, a redrawn form had none until a reload). A
        // write-only key shows its POST grant checked and no GET node checked; the GET route is never a method grant.
        authenticate()
        stubPageReads()
        every { publishing.list(any()) } returns
            listOf(
                publishedAt("/lending/v1/applications"),
                publishedAt("/lending/v1/applications", co.datapipelines.application.endpoints.EndpointMethod.DELETE),
                publishedAt("/lending/v1/applications", co.datapipelines.application.endpoints.EndpointMethod.POST),
            )
        every { apiKeyRepository.findById("dpk_abc123") } returns sampleKey()
        every { bindingRepository.findByKey("dpk_abc123") } returns
            listOf(grant("/lending/v1/applications", co.datapipelines.application.endpoints.EndpointMethod.POST))
        val offered = listOf("POST /lending/v1/applications", "DELETE /lending/v1/applications")

        val model = ExtendedModelMap()
        val view = associate("dpk_abc123", null, listOf("POST /lending/v1/applications"), offered, model)
        val html = engine().process(view, webContext().apply { model.forEach { (k, v) -> setVariable(k, v) } })
        val doc = org.jsoup.Jsoup.parse("<table><tbody>$html</tbody></table>")

        doc.select("input[name=grantsOffered]").eachAttr("value") shouldBe offered
        doc.select("input[name=grants][checked]").eachAttr("value") shouldBe listOf("POST /lending/v1/applications")
        doc.select("input[name=bindings]").eachAttr("value") shouldBe listOf("/", "/lending", "/lending/v1", "/lending/v1/applications")
        doc.select("input[name=bindings][checked]").size shouldBe 0
        // Already held: nothing re-bound.
        verify(exactly = 0) { bindingRepository.insert(any()) }
    }

    @Test
    fun `the create and delete redraws carry the same pickers as the page - a redrawn form is never empty`() {
        // #1040: before, both redraws rendered every row's associations form with no node and no grant until a reload.
        authenticate()
        stubPageReads()
        every { publishing.list(any()) } returns
            listOf(publishedAt("/lending/v1/applications", co.datapipelines.application.endpoints.EndpointMethod.POST))
        every { apiKeyService.issue(any(), any(), any(), any(), ApiKeyKind.ENDPOINT, null) } returns sampleIssued()
        every { apiKeyRepository.findById("dpk_abc123") } returns sampleKey()
        every { apiKeyService.revokeAs(any(), "dpk_abc123") } returns true

        val created = ExtendedModelMap().also { controller.create("endpoint", null, "ci", null, null, null, it) }
        val deleted = ExtendedModelMap().also { controller.revoke("dpk_abc123", it) }

        listOf(created, deleted).forEach { model ->
            model["methodRoutes"] shouldBe listOf("POST /lending/v1/applications")
            model["bindingNodes"] shouldBe listOf("/", "/lending", "/lending/v1", "/lending/v1/applications")
        }
    }

    private fun grant(
        path: String,
        method: co.datapipelines.application.endpoints.EndpointMethod,
    ) = co.datapipelines.application.endpoints.EndpointKeyBinding(
        path,
        "dpk_abc123",
        workspaceId,
        userId,
        Instant.now(),
        method,
        UUID.randomUUID(),
    )

    @Test
    fun `associate refuses a key of another kind or workspace as not found`() {
        authenticate()
        // An MCP key (somebody's agent credential) must never take a binding from this page.
        every { apiKeyRepository.findById("dpk_user1") } returns sampleKey("dpk_user1").copy(kind = ApiKeyKind.MCP, role = KeyRole.AUTHOR)

        val refused =
            shouldThrow<DatapipelinesException> {
                associate("dpk_user1", listOf("/nyc"), null, null, ExtendedModelMap())
            }
        refused.code shouldBe PipelineErrorCodes.Endpoint.NOT_FOUND
    }

    /**
     * The association partial as the pre-#1137 tests post it: no namespace-writes fields; [bindingsOffered] and the nodes
     * the form drew ticked ([bindingsDrawn]) when named.
     */
    private fun associate(
        keyId: String,
        selected: List<String>?,
        grants: List<String>?,
        offered: List<String>?,
        model: ExtendedModelMap = ExtendedModelMap(),
        bindingsOffered: List<String>? = null,
        bindingsDrawn: List<String>? = null,
    ): String = controller.associate(keyId, selected, grants, offered, bindingsOffered, null, null, bindingsDrawn, null, null, model)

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

    private fun webContext(): WebContext =
        WebContext(
            JakartaServletWebApplication
                .buildApplication(MockServletContext())
                .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
        ).withRoles()
}

/**
 * #1137 — the Keys page's "Allow namespace writes" box (auth.md §7.7), one named case per row of the lane's form table,
 * against the REAL [EndpointKeyService] (its refusals and audit events are what the page reuses) over a mocked binding
 * table and a RECORDING audit sink: a missing marker event must be observable, so the sink is a fake whose list is read,
 * never a strict mock (rules/14).
 *
 * The workspace publishes `/nyc/v1/revenue/{borough}` and `/lending/v1/summary`, so the picker offers `/`, `/lending`,
 * `/lending/v1`, `/lending/v1/summary`, `/nyc`, `/nyc/v1` and `/nyc/v1/revenue`. `/old` is a RETAINED parent: the key is
 * bound there, but no published route lies at or below it any more.
 */
class ApiKeysNamespaceWritesControllerTest {
    private val apiKeyService = mockk<ApiKeyService>(relaxed = true)
    private val apiKeyRepository = mockk<ApiKeyRepository>()
    private val bindingRepository = mockk<EndpointKeyBindingRepository>(relaxed = true)
    private val publishedEndpoints = mockk<PublishedEndpointRepository>()
    private val publishing = mockk<EndpointPublishService>()
    private val userRepository = mockk<UserRepository>()
    private val audit = RecordingAudit()

    private val userId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    @Test
    fun `form table - Legacy save applies the association edits and preserves markers and retained paths`() {
        stored(get("/nyc", marked = true), get("/old", marked = true))

        save(selected = listOf("/nyc", "/lending"), offered = null)

        verify(exactly = 1) { bindingRepository.insert(match { it.pathPrefix == "/lending" && it.method == EndpointMethod.GET }) }
        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        audit.count(NAMESPACE_EVENT) shouldBe 0
        audit.count(BOUND_EVENT) shouldBe 1
    }

    @Test
    fun `form table - First enable binds the GET node and marks it in the same save`() {
        stored()

        save(selected = listOf("/lending"), markersOffered = listOf("/lending"), markers = listOf("/lending"))

        verifyOrder {
            bindingRepository.insert(match { it.pathPrefix == "/lending" && it.method == EndpointMethod.GET })
            bindingRepository.setNamespaceWrites("/lending", KEY, workspaceId, userId, true)
        }
        audit.count(BOUND_EVENT) shouldBe 1
        audit.count(NAMESPACE_EVENT) shouldBe 1
    }

    @Test
    fun `form table - Clear removes the stored marker, also with authoring off and after the last route is gone`() {
        stored(get("/nyc", marked = true))
        save(selected = listOf("/nyc"), markersOffered = listOf("/nyc"))
        verify(exactly = 1) { bindingRepository.setNamespaceWrites("/nyc", KEY, workspaceId, userId, false) }
        audit.count(NAMESPACE_EVENT) shouldBe 1

        // A receiver (authoring off), at a retained parent whose last route is gone: clearing is still permitted.
        stored(get("/old", marked = true))
        save(
            controller(authoring = false),
            selected = listOf("/old"),
            offered = PICKER + "/old",
            markersOffered = listOf("/old"),
        )
        verify(exactly = 1) { bindingRepository.setNamespaceWrites("/old", KEY, workspaceId, userId, false) }
        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }
        audit.count(NAMESPACE_EVENT) shouldBe 1
    }

    @Test
    fun `form table - No change succeeds without a marker event`() {
        stored(get("/nyc", marked = true), get("/lending"))

        save(selected = listOf("/nyc", "/lending"), markersOffered = listOf("/nyc", "/lending"), markers = listOf("/nyc"))

        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { bindingRepository.insert(any()) }
        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }
        audit.events shouldBe emptyList()
    }

    @Test
    fun `form table - Disabled preserves the marker of a retained binding whose box was not offered`() {
        stored(get("/nyc", marked = true), get("/old", marked = true))

        save(selected = listOf("/nyc", "/old"), offered = PICKER + "/old", markersOffered = emptyList(), markers = emptyList())

        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }
        audit.events shouldBe emptyList()
    }

    @Test
    fun `form table - Remove deletes an offered, deselected GET row and its marker, regardless of the posted marker`() {
        stored(get("/nyc", marked = true))

        save(selected = emptyList(), markersOffered = listOf("/nyc"), markers = emptyList())

        verify(exactly = 1) { bindingRepository.delete("/nyc", KEY, workspaceId, EndpointMethod.GET) }
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        audit.count(UNBOUND_EVENT) shouldBe 1
        audit.count(NAMESPACE_EVENT) shouldBe 0
    }

    @Test
    fun `form table - Remove with disabled marker deletes a retained parent's association, even on a receiver`() {
        stored(get("/old", marked = true))

        save(controller(authoring = false), selected = emptyList(), offered = PICKER + "/old")

        verify(exactly = 1) { bindingRepository.delete("/old", KEY, workspaceId, EndpointMethod.GET) }
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `form table - Untick GET alone deletes the association and its marker though the marker is still posted`() {
        stored(get("/nyc", marked = true))

        save(selected = emptyList(), markersOffered = listOf("/nyc"), markers = listOf("/nyc"))

        verify(exactly = 1) { bindingRepository.delete("/nyc", KEY, workspaceId, EndpointMethod.GET) }
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        audit.count(NAMESPACE_EVENT) shouldBe 0
    }

    @Test
    fun `form table - Empty non-root parent disables enablement and says why, while a stored marker stays visible and clearable`() {
        stored(get("/old"), get("/gone", marked = true))

        val doc = rendered(save(selected = listOf("/old", "/gone"), offered = PICKER + listOf("/old", "/gone")))

        doc.select("input[name=bindingsOffered]").eachAttr("value") shouldBe listOf("/") + (PICKER - "/" + "/old" + "/gone").sorted()
        val old = doc.selectFirst("input[name=namespaceWrites][value=/old]")!!
        old.hasAttr("disabled") shouldBe true
        old.hasAttr("checked") shouldBe false
        doc.select("input[name=namespaceWritesOffered][value=/old]").size shouldBe 0
        doc.getElementById(old.attr("aria-describedby").split(' ').last())!!.text() shouldContain "Publish a route at or below this path"

        val gone = doc.selectFirst("input[name=namespaceWrites][value=/gone]")!!
        gone.hasAttr("disabled") shouldBe false
        gone.hasAttr("checked") shouldBe true
        doc.select("input[name=namespaceWritesOffered][value=/gone]").size shouldBe 1
        doc.select("input[name=bindings][value=/gone][checked]").size shouldBe 1

        // A forged tick on the empty parent is the service's tree refusal, and nothing is written.
        val refused =
            shouldThrow<DatapipelinesException> {
                save(selected = listOf("/old"), offered = PICKER + "/old", markersOffered = listOf("/old"), markers = listOf("/old"))
            }
        refused.code shouldBe PipelineErrorCodes.Endpoint.PATH_INVALID
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `form table - Inconsistent markers are refused 400 endpoint path_invalid before any edit is applied`() {
        stored(get("/nyc"))
        val cases =
            mapOf(
                "a ticked marker whose box was not offered" to Triple(listOf("/nyc", "/lending"), emptyList(), listOf("/nyc")),
                "a ticked marker on a node neither bound nor selected" to
                    Triple(listOf("/nyc"), listOf("/lending"), listOf("/lending")),
                "a ticked marker outside the offered nodes" to Triple(listOf("/nyc"), listOf("/elsewhere"), listOf("/elsewhere")),
            )
        cases.forEach { (case, form) ->
            withClue(case) {
                val refused =
                    shouldThrow<DatapipelinesException> {
                        save(selected = form.first, markersOffered = form.second, markers = form.third)
                    }
                refused.code shouldBe PipelineErrorCodes.Endpoint.PATH_INVALID
            }
        }
        verify(exactly = 0) { bindingRepository.insert(any()) }
        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        audit.events shouldBe emptyList()
    }

    @Test
    fun `a compound save is validated whole - a valid bind and unbind beside a refused enable write nothing`() {
        stored(get("/nyc"), get("/lending"))
        // /nyc/v1 is a new bind the service would apply BEFORE reaching the refused enable — only whole validation stops it.

        val refused =
            shouldThrow<DatapipelinesException> {
                save(
                    controller(authoring = false),
                    selected = listOf("/lending", "/nyc/v1"),
                    markersOffered = listOf("/lending"),
                    markers = listOf("/lending"),
                )
            }

        refused.code shouldBe PipelineErrorCodes.Endpoint.AUTHORING_DISABLED
        verify(exactly = 0) { bindingRepository.insert(any()) }
        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        audit.events shouldBe emptyList()
    }

    @Test
    fun `stale - writes allowed elsewhere after the drawing survive an unrelated save, and the redraw shows them`() {
        // The editor drew /nyc bound and unmarked; since then the marker was set elsewhere. The save ticks /lending only.
        stored(get("/nyc", marked = true))

        val doc =
            rendered(
                save(
                    selected = listOf("/nyc", "/lending"),
                    markersOffered = PICKER,
                    drawn = listOf("/nyc"),
                    markersDrawn = emptyList(),
                ),
            )

        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }
        audit.count(NAMESPACE_EVENT) shouldBe 0
        verify(exactly = 1) { bindingRepository.insert(match { it.pathPrefix == "/lending" && it.method == EndpointMethod.GET }) }
        audit.count(BOUND_EVENT) shouldBe 1
        doc.select("input[name=namespaceWrites][value=/nyc][checked]").size shouldBe 1
        doc.select("input[name=namespaceWritesDrawn][value=/nyc]").size shouldBe 1
    }

    @Test
    fun `stale - writes cleared elsewhere after the drawing are not restored by an unrelated save, and the redraw shows them clear`() {
        // The editor drew /nyc bound and marked; since then the marker was cleared elsewhere. The save ticks /lending only.
        stored(get("/nyc"))

        val doc =
            rendered(
                save(
                    selected = listOf("/nyc", "/lending"),
                    markersOffered = PICKER,
                    markers = listOf("/nyc"),
                    drawn = listOf("/nyc"),
                    markersDrawn = listOf("/nyc"),
                ),
            )

        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }
        audit.count(NAMESPACE_EVENT) shouldBe 0
        verify(exactly = 1) { bindingRepository.insert(match { it.pathPrefix == "/lending" && it.method == EndpointMethod.GET }) }
        audit.count(BOUND_EVENT) shouldBe 1
        doc.select("input[name=namespaceWrites][value=/nyc][checked]").size shouldBe 0
        doc.select("input[name=namespaceWritesDrawn][value=/nyc]").size shouldBe 0
    }

    @Test
    fun `stale - a node bound and marked elsewhere after the drawing is not removed by an unrelated save`() {
        // The editor drew /nyc unbound; since then it was bound and marked elsewhere. The save ticks /lending only.
        stored(get("/nyc", marked = true))

        val doc = rendered(save(selected = listOf("/lending"), markersOffered = PICKER, drawn = emptyList(), markersDrawn = emptyList()))

        verify(exactly = 0) { bindingRepository.delete(any(), any(), any(), any()) }
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        audit.count(NAMESPACE_EVENT) shouldBe 0
        audit.count(UNBOUND_EVENT) shouldBe 0
        verify(exactly = 1) { bindingRepository.insert(match { it.pathPrefix == "/lending" && it.method == EndpointMethod.GET }) }
        audit.count(BOUND_EVENT) shouldBe 1
        doc.select("input[name=bindings][value=/nyc][checked]").size shouldBe 1
        doc.select("input[name=namespaceWrites][value=/nyc][checked]").size shouldBe 1
    }

    @Test
    fun `a forged drawn field that claims a box was unchecked is refused exactly as a forged tick is`() {
        // Security (#1137 r2): the drawn fields choose WHICH permitted change a save makes and never skip a check. A post
        // claiming /nyc's box was drawn unchecked and is now checked is an enable — refused on the managed key and with
        // authoring off, nothing written.
        stored(get("/nyc"))
        val managed = controller(managed = { id, ws -> id == KEY && ws == workspaceId })
        val forged = { c: ApiKeysAdminController ->
            save(c, selected = listOf("/nyc"), markersOffered = listOf("/nyc"), markers = listOf("/nyc"), markersDrawn = emptyList())
        }

        shouldThrow<DatapipelinesException> { forged(managed) }.code shouldBe PipelineErrorCodes.Endpoint.KEY_KIND_REFUSED
        shouldThrow<DatapipelinesException> { forged(controller(authoring = false)) }.code shouldBe
            PipelineErrorCodes.Endpoint.AUTHORING_DISABLED
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { bindingRepository.insert(any()) }
        audit.events shouldBe emptyList()
    }

    @Test
    fun `the managed demo key is refused an enable from the page, and its box is drawn disabled with the reason`() {
        stored(get("/nyc"))
        val managed = controller(managed = { id, ws -> id == KEY && ws == workspaceId })

        val refused =
            shouldThrow<DatapipelinesException> {
                save(managed, selected = listOf("/nyc"), markersOffered = listOf("/nyc"), markers = listOf("/nyc"))
            }
        refused.code shouldBe PipelineErrorCodes.Endpoint.KEY_KIND_REFUSED
        refused.details["reason"] shouldBe "managed_key"
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }

        val doc = rendered(save(managed, selected = listOf("/nyc")))
        doc.select("input[name=namespaceWrites]:not([disabled])").size shouldBe 0
        doc.select("input[name=namespaceWritesOffered]").size shouldBe 0
        doc.text() shouldContain "managed by the deployment"
    }

    @Test
    fun `authoring off draws every unmarked box disabled with the reason once, and a suspended marker clearable`() {
        stored(get("/nyc", marked = true))

        val doc = rendered(save(controller(authoring = false), selected = listOf("/nyc")))

        doc.select("input[name=namespaceWritesOffered]").eachAttr("value") shouldBe listOf("/nyc")
        doc.select("input[name=namespaceWrites]:not([disabled])").eachAttr("value") shouldBe listOf("/nyc")
        doc.select("input[name=namespaceWrites][value=/nyc][checked]").size shouldBe 1
        doc.text() shouldContain "authoring is disabled here"
        doc.text() shouldContain "Suspended while authoring is off"
    }

    @Test
    fun `the persisted marker renders checked on the redraw, with the box named and described by its path`() {
        stored(get("/nyc", marked = true), get("/lending"))

        val doc = rendered(save(selected = listOf("/nyc", "/lending")))

        val nyc = doc.selectFirst("input[name=namespaceWrites][value=/nyc]")!!
        nyc.hasAttr("checked") shouldBe true
        nyc.parent()!!.text() shouldBe "Allow namespace writes"
        doc.getElementById(nyc.attr("aria-describedby"))!!.text() shouldBe "/nyc/**"
        doc.select("input[name=namespaceWrites][value=/lending][checked]").size shouldBe 0
        doc.select("[data-namespace-writes]").eachText() shouldBe listOf("writes /nyc/**")
        // Exact method grants stay their own, distinguishable checkboxes (none are published here).
        doc.select("input[name=grants]").size shouldBe 0
    }

    @Test
    fun `a key of another workspace or another kind takes no marker - not found, nothing written`() {
        authenticate()
        every { apiKeyRepository.findById("dpk_foreign") } returns key("dpk_foreign").copy(workspaceId = UUID.randomUUID())
        every { apiKeyRepository.findById("dpk_mcp") } returns key("dpk_mcp").copy(kind = ApiKeyKind.MCP, role = KeyRole.AUTHOR)
        listOf("dpk_foreign", "dpk_mcp").forEach { id ->
            val refused =
                shouldThrow<DatapipelinesException> {
                    controller().associate(
                        id,
                        listOf("/nyc"),
                        null,
                        null,
                        PICKER,
                        listOf("/nyc"),
                        listOf("/nyc"),
                        null,
                        null,
                        null,
                        ExtendedModelMap(),
                    )
                }
            refused.code shouldBe PipelineErrorCodes.Endpoint.NOT_FOUND
        }
        verify(exactly = 0) { bindingRepository.insert(any()) }
        verify(exactly = 0) { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) }
    }

    // ---------------------------------------------------------------------------------- fixtures

    private fun controller(
        authoring: Boolean = true,
        managed: ManagedEndpointKeys = ManagedEndpointKeys.NONE,
    ) = ApiKeysAdminController(
        apiKeyService,
        apiKeyRepository,
        EndpointKeyService(apiKeyService, bindingRepository, audit, publishedEndpoints, AuthoringGuard(authoring), managed),
        publishing,
        ApiKeyRows(bindingRepository, mockk(relaxed = true)),
        bindingRepository,
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk(relaxed = true),
        userRepository,
        mockk(),
    )

    /**
     * One save of the bindings partial as the #1137 form posts it ([offered] null: a form drawn before #1137). The drawn
     * fields default to what the server draws for the [stored] rows — the GET nodes bound ([drawn]) and the markers set
     * ([markersDrawn]) — so a case posts what its form drew; a stale case passes the earlier drawing explicitly.
     */
    private fun save(
        controller: ApiKeysAdminController = controller(),
        selected: List<String>,
        offered: List<String>? = PICKER,
        markersOffered: List<String> = emptyList(),
        markers: List<String> = emptyList(),
        drawn: List<String> = storedRows.filter { it.method == EndpointMethod.GET }.map { it.pathPrefix },
        markersDrawn: List<String> = storedRows.filter { it.allowNamespaceWrites }.map { it.pathPrefix },
    ): ExtendedModelMap {
        val model = ExtendedModelMap()
        controller.associate(
            KEY,
            selected,
            null,
            null,
            offered,
            markersOffered,
            markers,
            drawn,
            markersDrawn,
            null,
            model,
        ) shouldBe "partials/api-keys-rows"
        return model
    }

    private var storedRows: List<EndpointKeyBinding> = emptyList()

    /** The key's stored rows, and the page reads every save's redraw needs. */
    private fun stored(vararg rows: EndpointKeyBinding) {
        authenticate()
        audit.events.clear()
        io.mockk.clearMocks(bindingRepository, answers = false, recordedCalls = true, childMocks = false)
        val published = listOf(published("/nyc/v1/revenue/{borough}"), published("/lending/v1/summary"))
        every { publishing.list(any()) } returns published
        every { publishedEndpoints.findByWorkspace(workspaceId) } returns published
        every { apiKeyRepository.findById(KEY) } returns key(KEY)
        every { apiKeyRepository.findByWorkspace(workspaceId) } returns listOf(key(KEY))
        every { userRepository.findById(any()) } returns null
        storedRows = rows.toList()
        every { bindingRepository.findByKey(KEY) } returns rows.toList()
        every { bindingRepository.setNamespaceWrites(any(), any(), any(), any(), any()) } answers {
            EndpointKeyBindingRepository.NamespaceWritesState(allow = arg(4), bound = true, created = false)
        }
    }

    private fun rendered(model: ExtendedModelMap): org.jsoup.nodes.Document {
        val html = engine().process("partials/api-keys-rows", webContext().apply { model.forEach { (k, v) -> setVariable(k, v) } })
        return org.jsoup.Jsoup.parse("<table><tbody>$html</tbody></table>")
    }

    private fun get(
        path: String,
        marked: Boolean = false,
    ) = EndpointKeyBinding(path, KEY, workspaceId, userId, Instant.now(), EndpointMethod.GET, null, marked)

    private fun published(pattern: String) =
        PublishedEndpoint.of(
            id = UUID.randomUUID(),
            workspaceId = workspaceId,
            pathPattern = pattern,
            isEnabled = true,
            createdBy = userId,
            createdAt = Instant.now(),
            updatedAt = Instant.now(),
            method = EndpointMethod.GET,
        )

    private fun key(id: String) =
        ApiKey(
            id = id,
            userId = userId,
            name = "dev",
            keyHash = "hash",
            isRevoked = false,
            createdAt = Instant.parse("2026-08-01T00:00:00Z"),
            lastUsedAt = null,
            expiresAt = null,
            workspaceId = workspaceId,
            workspaceName = "acme",
            kind = ApiKeyKind.ENDPOINT,
            role = KeyRole.API_CALLER,
        )

    private fun authenticate() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(
                AuthenticatedPrincipal(
                    userId = userId,
                    email = "a@b.c",
                    displayName = "A",
                    authMethod = AuthMethod.OIDC,
                    workspace = WorkspaceContext(workspaceId, "acme", co.datapipelines.auth.WorkspaceRole.WORKSPACE_ADMIN),
                ),
                null,
                emptyList(),
            )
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

    private fun webContext(): WebContext =
        WebContext(
            JakartaServletWebApplication
                .buildApplication(MockServletContext())
                .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
        ).withRoles()

    /** Records every audit event by name — the effect a marker transition must produce exactly once. */
    private class RecordingAudit : AuditEventSink {
        val events = mutableListOf<String>()

        override fun log(
            event: String,
            userId: UUID?,
            keyId: String?,
            sourceIp: String?,
            userAgent: String?,
            details: Map<String, Any?>,
        ) {
            events += event
        }

        fun count(event: String) = events.count { it == event }
    }

    private companion object {
        const val KEY = "dpk_dev12345"
        const val NAMESPACE_EVENT = "endpoint.key_namespace_writes"
        const val BOUND_EVENT = "endpoint.key_bound"
        const val UNBOUND_EVENT = "endpoint.key_unbound"
        val PICKER = listOf("/", "/lending", "/lending/v1", "/lending/v1/summary", "/nyc", "/nyc/v1", "/nyc/v1/revenue")
    }
}
