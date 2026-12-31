package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerMapping
import java.util.UUID

/**
 * AUTH-SEC-9 / AU-TEST-1: `@RequiredScope` declares the handler's §7.6 catalog permission and
 * the principal's ROLE decides (#215 — scopes are gone), denials are audited as
 * `auth.scope.denied`, an unauthenticated hit on a governed handler is `auth.api_key.missing`
 * (401), an **unannotated** handler on a governed surface is denied by default with
 * `auth.permission.undeclared`, and a key off its kind's surface is refused before its
 * permission is judged (B2's second line, behind `ApiKeyFilter`).
 */
class ScopeInterceptorTest {
    private val mapper = ObjectMapper()
    private val auditLogger = mockk<AuditLogger>(relaxed = true)
    private val interceptor = ScopeInterceptor(AuthErrorWriter(mapper), auditLogger)

    /** Method-level annotations, including a deliberately unannotated handler. */
    class ProbeController {
        @RequiredScope(Permission.PAGE_READ)
        fun privateTree() = Unit

        @RequiredScope(Permission.PIPELINE_READ)
        fun read() = Unit

        @RequiredScope(Permission.DATASOURCE_GRANT)
        fun adminOnly() = Unit

        fun unannotated() = Unit
    }

    /** Class-level annotation — the documented fallback for every handler in a controller. */
    @RequiredScope(Permission.USER_MANAGE)
    class AdminController {
        fun anything() = Unit
    }

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    /**
     * The workspace context every request carries since RBAC round 1: a principal with no
     * resolved workspace is refused with `workspace.not_found` before any role is examined
     * (D-R5). A workspace ADMIN's session — the highest member role, and since B2 the only kind
     * of principal that reaches REST and the partials besides a key on its own surface.
     */
    private fun adminContext() = WorkspaceContext(UUID.randomUUID(), "acme", WorkspaceRole.WORKSPACE_ADMIN)

    private fun authenticate() {
        val principal =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "a@b.com",
                "A",
                AuthMethod.OIDC,
                workspaceName = "acme",
                workspace = adminContext(),
            )
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun invoke(
        bean: Any,
        method: String,
        path: String = "/api/v1/probe",
    ): Pair<Boolean, MockHttpServletResponse> {
        val handler = HandlerMethod(bean, bean.javaClass.getMethod(method))
        val response = MockHttpServletResponse()
        val proceed = interceptor.preHandle(MockHttpServletRequest("GET", path), response, handler)
        return proceed to response
    }

    private fun body(response: MockHttpServletResponse): Map<*, *> =
        (mapper.readValue(response.contentAsString, Map::class.java)["error"] as Map<*, *>)

    @Test
    fun `only the two matched Pages tree reads distinguish session from role after workspace confinement`() {
        val workspace = adminContext()
        val session = AuthenticatedPrincipal(UUID.randomUUID(), "tree@example.invalid", "Reader", AuthMethod.OIDC, workspace = workspace)
        val token = session.copy(authMethod = AuthMethod.API_KEY, keyId = "synthetic-key")
        for (suffix in listOf("", "/search")) {
            val mapping = "/api/system/v1/workspaces/{workspaceId}/pages/tree$suffix"
            treeDecision(session, mapping, workspace.id).first shouldBe true
            val (allowed, response) = treeDecision(token, mapping, workspace.id)
            allowed shouldBe false
            response.status shouldBe 403
            body(response)["code"] shouldBe "auth.session.required"
            val concealed = treeDecision(token, mapping, UUID.randomUUID()).second
            concealed.status shouldBe 404
            body(concealed)["code"] shouldBe "workspace.not_found"
        }
        val ordinary = treeDecision(token, "/api/system/v1/workspaces/{workspaceId}/pages/tree/other", workspace.id)
        body(ordinary.second)["code"] shouldBe "auth.role_required"
    }

    @Test
    fun `workspace-prefixed Pages routes enforce selected workspace before matrix and before super-admin audit`() {
        val workspace = adminContext()
        val otherWorkspace = UUID.randomUUID()
        val superAdmin =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "super@example.invalid",
                "Super",
                AuthMethod.OIDC,
                workspace = workspace.copy(superAdmin = true),
            )
        for (mapping in listOf(
            "/api/system/v1/workspaces/{workspaceId}/pages",
            "/api/system/v1/workspaces/{workspaceId}/sites",
            "/pages-admin/{workspaceId}/sites",
        )) {
            val (allowed, response) = treeDecision(superAdmin, mapping, otherWorkspace)
            allowed shouldBe false
            response.status shouldBe 404
            body(response)["code"] shouldBe "workspace.not_found"
        }
        val token = superAdmin.copy(authMethod = AuthMethod.API_KEY, keyId = "k", workspace = workspace)
        val (allowedOther, respOther) = treeDecision(token, "/api/system/v1/workspaces/{workspaceId}/pages", workspace.id)
        allowedOther shouldBe false
        respOther.status shouldBe 403
        body(respOther)["code"] shouldBe "auth.role_required"
    }

    private fun treeDecision(
        caller: AuthenticatedPrincipal,
        mapping: String,
        workspace: UUID,
    ): Pair<Boolean, MockHttpServletResponse> {
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(caller, null, emptyList())
        val handler = HandlerMethod(ProbeController(), ProbeController::class.java.getMethod("privateTree"))
        val request = MockHttpServletRequest("GET", mapping.replace("{workspaceId}", workspace.toString()))
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, mapping)
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, mapOf("workspaceId" to workspace.toString()))
        val response = MockHttpServletResponse()
        return interceptor.preHandle(request, response, handler) to response
    }

    @Test
    fun `a principal whose role holds the declared permission proceeds`() {
        authenticate()
        invoke(ProbeController(), "read").first.shouldBeTrue()
    }

    /**
     * B2's second line: the MCP key is confined to `/mcp`. `ApiKeyFilter` refuses it first on the
     * wire (`AuthHttpBoundaryTest`); the interceptor states the same confinement for every MVC
     * handler, so a principal that reached one anyway is refused with the confinement code before
     * its role is asked — even a workspace admin's key on a read.
     */
    @Test
    fun `an MCP key off mcp is refused with the confinement code before its role is judged (B2)`() {
        val key =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "a@b.com",
                "A",
                AuthMethod.API_KEY,
                "dpk_ABCDEFGHIJKL",
                workspaceName = "acme",
                workspace = adminContext(),
                keyKind = ApiKeyKind.MCP,
            )
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(key, null, emptyList())

        listOf("/api/v1/probe", "/partials/probe", "/pipelines").forEach { path ->
            val (proceed, response) = invoke(ProbeController(), "read", path)

            proceed.shouldBeFalse()
            response.status shouldBe 403
            body(response)["code"] shouldBe ScopeInterceptor.ENDPOINT_KEY_KIND_REFUSED
            (body(response)["details"] as Map<*, *>)["reason"] shouldBe "mcp_key_off_surface"
        }
        invoke(ProbeController(), "read", "/mcp").first.shouldBeTrue()
    }

    @Test
    fun `a permission the role lacks is 403 auth-role_required and audited as auth-scope-denied`() {
        authenticate()

        val (proceed, response) = invoke(ProbeController(), "adminOnly")

        proceed.shouldBeFalse()
        response.status shouldBe 403
        body(response)["code"] shouldBe AuthErrorCodes.ROLE_REQUIRED
        (body(response)["details"] as Map<*, *>)["required"] shouldBe "datasource.grant"
        (body(response)["details"] as Map<*, *>)["held"] shouldBe "workspace_admin"
        verify { auditLogger.log("auth.scope.denied", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `the class-level annotation is the fallback when the method carries none`() {
        authenticate()

        val (proceed, response) = invoke(AdminController(), "anything")

        proceed.shouldBeFalse()
        response.status shouldBe 403
        (body(response)["details"] as Map<*, *>)["required"] shouldBe "user.manage"
    }

    /**
     * #215 A.6 — the ROLE refusal's details, on the REST surface and on a partial (one
     * interceptor, two paths): `required` names the catalog permission, `held` the role the
     * principal was judged as. The MCP surface's twin is `McpToolDispatcherTest`'s.
     */
    @Test
    fun `a role refusal names the catalog permission and the role - on the API and on a partial`() {
        listOf("/api/v1/probe", "/partials/probe").forEach { path ->
            val viewer =
                AuthenticatedPrincipal(
                    UUID.randomUUID(),
                    "v@b.com",
                    "V",
                    AuthMethod.OIDC,
                    workspace = WorkspaceContext(UUID.randomUUID(), "acme", WorkspaceRole.VIEWER),
                )
            SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(viewer, null, emptyList())

            val (proceed, response) = invoke(ProbeController(), "adminOnly", path)

            proceed.shouldBeFalse()
            response.status shouldBe 403
            body(response)["code"] shouldBe AuthErrorCodes.ROLE_REQUIRED
            val details = body(response)["details"] as Map<*, *>
            details["required"] shouldBe "datasource.grant"
            details["held"] shouldBe "viewer"
            details["operation"] shouldBe "datasource.grant"
        }
    }

    @Test
    fun `no principal on a scoped handler is 401 auth-api_key-missing`() {
        val (proceed, response) = invoke(ProbeController(), "read")

        proceed.shouldBeFalse()
        response.status shouldBe 401
        body(response)["code"] shouldBe "auth.api_key.missing"
    }

    /**
     * #1146 row 12 — the no-principal branch writes its 401 through the entry point's own rule
     * ([SessionEndedRedirect]): an htmx request on a page path gains `HX-Redirect` to the expired
     * notice; the same request on the API keeps the bare envelope.
     */
    @Test
    fun `no principal on a scoped handler - htmx on a page path gains HX-Redirect, on the api it does not`() {
        val (pageProceed, page) = invokeWith("/pipelines", "HX-Request" to "true")
        pageProceed.shouldBeFalse()
        page.status shouldBe 401
        body(page)["code"] shouldBe "auth.api_key.missing"
        page.getHeader("HX-Redirect") shouldBe "/login?error=expired"

        val (apiProceed, api) = invokeWith("/api/v1/probe", "HX-Request" to "true")
        apiProceed.shouldBeFalse()
        api.status shouldBe 401
        body(api)["code"] shouldBe "auth.api_key.missing"
        api.getHeader("HX-Redirect") shouldBe null
    }

    /**
     * #404 — the ASYNC re-dispatch renders the result of a request the REQUEST dispatch already
     * judged; its SecurityContext is empty on the wire, and refusing it turned a stream's
     * pre-first-frame 429/410 into this 401. It proceeds untouched: nothing written, nothing
     * audited — the same scoped handler and the same empty context as the 401 case above.
     */
    @Test
    fun `the async re-dispatch of a scoped handler proceeds with nothing written or audited (404)`() {
        val handler = HandlerMethod(ProbeController(), ProbeController::class.java.getMethod("adminOnly"))
        val request = MockHttpServletRequest("GET", "/api/v1/probe").apply { dispatcherType = jakarta.servlet.DispatcherType.ASYNC }
        val response = MockHttpServletResponse()

        interceptor.preHandle(request, response, handler).shouldBeTrue()

        response.status shouldBe 200
        response.contentAsString shouldBe ""
        verify(exactly = 0) { auditLogger.log(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an unannotated handler under the api prefix is denied by default`() {
        authenticate()

        val (proceed, response) = invoke(ProbeController(), "unannotated", path = "/api/v1/forgotten")

        proceed.shouldBeFalse()
        response.status shouldBe 403
        body(response)["code"] shouldBe AuthErrorCodes.PERMISSION_UNDECLARED
        (body(response)["details"] as Map<*, *>)["route"] shouldBe "GET /api/v1/forgotten"
        (body(response)["details"] as Map<*, *>)["reason"] shouldBe "handler_not_annotated"
    }

    @Test
    fun `an unannotated handler on the mcp endpoint is denied by default`() {
        authenticate()

        val (proceed, response) = invoke(ProbeController(), "unannotated", path = "/mcp")

        proceed.shouldBeFalse()
        response.status shouldBe 403
    }

    @Test
    fun `an unannotated handler under the partials prefix is denied by default`() {
        // 022 review F6: the htmx partials are reachable with an API key like any route —
        // they joined the governed prefixes so a forgotten annotation cannot fail open.
        authenticate()

        val (proceed, response) = invoke(ProbeController(), "unannotated", path = "/partials/datasources")

        proceed.shouldBeFalse()
        response.status shouldBe 403
        body(response)["code"] shouldBe AuthErrorCodes.PERMISSION_UNDECLARED
        (body(response)["details"] as Map<*, *>)["reason"] shouldBe "handler_not_annotated"
    }

    @Test
    fun `an annotated partial handler enforces its permission - a role that lacks it cannot mutate`() {
        // The F6 pin at the unit level: `adminOnly` declares the super admin's `datasource.grant`;
        // a workspace admin on a /partials path is denied exactly like its REST twin.
        authenticate()

        val (proceed, response) = invoke(ProbeController(), "adminOnly", path = "/partials/probe")

        proceed.shouldBeFalse()
        response.status shouldBe 403
        body(response)["code"] shouldBe AuthErrorCodes.ROLE_REQUIRED
    }

    @Test
    fun `an unannotated handler outside the matrix-governed surfaces is left alone`() {
        val (proceed, response) = invoke(ProbeController(), "unannotated", path = "/login")

        proceed.shouldBeTrue()
        response.status shouldBe 200
    }

    @Test
    fun `a non-handler-method (static resource) is never scope-checked`() {
        val response = MockHttpServletResponse()
        interceptor
            .preHandle(MockHttpServletRequest("GET", "/api/v1/probe"), response, "not-a-handler-method")
            .shouldBeTrue()
    }

    // ------------------------------------------------------------------ no reachable workspace, in a browser

    private fun authenticateSessionWithoutWorkspace() {
        val principal =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "nobody@b.com",
                "Nobody",
                AuthMethod.OIDC,
                workspace = null,
            )
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun invokeWith(
        path: String,
        vararg headers: Pair<String, String>,
    ): Pair<Boolean, MockHttpServletResponse> {
        val handler = HandlerMethod(ProbeController(), ProbeController::class.java.getMethod("read"))
        val request = MockHttpServletRequest("GET", path)
        headers.forEach { (k, v) -> request.addHeader(k, v) }
        val response = MockHttpServletResponse()
        return interceptor.preHandle(request, response, handler) to response
    }

    /**
     * §11A.1 — a PERSON with no reachable workspace navigating to a page is sent to the
     * workspaces screen (the one that can explain their state), not handed a JSON envelope.
     * Still refused (the handler never runs) and still audited.
     */
    @Test
    fun `a session with no workspace navigating to a page is redirected to the workspaces screen`() {
        authenticateSessionWithoutWorkspace()

        val (proceed, response) = invokeWith("/pipelines", "Accept" to "text/html,application/xhtml+xml")

        proceed.shouldBeFalse()
        response.status shouldBe 302
        response.redirectedUrl shouldBe "/workspaces"
        verify { auditLogger.log("auth.scope.denied", any(), any(), any(), any(), any()) }
    }

    /** The API, a fragment swap and a non-HTML client keep the catalogued 404 envelope. */
    @Test
    fun `the same session gets the JSON 404 on the api, on a partial, and without an html accept`() {
        authenticateSessionWithoutWorkspace()

        listOf(
            invokeWith("/api/v1/pipelines", "Accept" to "text/html"),
            invokeWith("/pipelines", "Accept" to "text/html", "HX-Request" to "true"),
            invokeWith("/pipelines", "Accept" to "application/json"),
        ).forEach { (proceed, response) ->
            proceed.shouldBeFalse()
            response.status shouldBe 404
            body(response)["code"] shouldBe "workspace.not_found"
        }
    }

    /** A key never has "no workspace" as a browsing problem — it keeps the envelope on every path. */
    @Test
    fun `an api key with no workspace context is the JSON 404 even on a page path`() {
        val principal =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "agent@b.com",
                "Agent",
                AuthMethod.API_KEY,
                "dpk_ABCDEFGHIJKL",
                workspaceName = "acme",
                workspace = null,
            )
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())

        val (proceed, response) = invokeWith("/pipelines", "Accept" to "text/html")

        proceed.shouldBeFalse()
        response.status shouldBe 404
        body(response)["code"] shouldBe "workspace.not_found"
    }

    /**
     * The confinement maps are read with `getValue` (L5's fact-finding): a kind missing from
     * either turns the 403 into a 500 AT REQUEST TIME, silently. Every kind is asserted present
     * in BOTH maps, and the dashboard key's surface statement is table-driven per §7.7 — on its
     * two prefixes, off everything else.
     */
    @Test
    fun `every key kind has an off-surface reason and message, and the dashboard kind's surface is the two runtime prefixes`() {
        ApiKeyKind.entries.forEach { kind ->
            withClue("$kind is missing from OFF_SURFACE_REASON — a 403 would become a 500") {
                ScopeInterceptor.OFF_SURFACE_REASON.getValue(kind).isNotEmpty() shouldBe true
            }
            withClue("$kind is missing from OFF_SURFACE_MESSAGE — a 403 would become a 500") {
                ScopeInterceptor.OFF_SURFACE_MESSAGE.getValue(kind).isNotEmpty() shouldBe true
            }
        }
        val runtime = "/api/v1/dashboards/11111111-1111-4111-8111-111111111111"
        listOf(
            "$runtime/runtime/config" to true,
            "$runtime/runtime/parameters" to true,
            "$runtime/runtime/visualizations" to true,
            "$runtime/runtime/refreshes/22222222-2222-4222-8222-222222222222/abort" to true,
            "$runtime/refreshes" to true,
            "$runtime/refreshes/22222222-2222-4222-8222-222222222222" to true,
            // The family's OTHER routes are OFF the surface — the lifecycle reads and writes, the binding verb.
            "$runtime" to false,
            "/api/v1/dashboards" to false,
            "/api/v1/dashboards/bindings" to false,
            "$runtime/versions" to false,
            "$runtime/release" to false,
            "/dashboards" to false,
            "/partials/dashboards" to false,
            "/mcp" to false,
            "/api/v1/promotion/inventory" to false,
            "/api/nyc/v1/revenue" to false,
        ).forEach { (path, onSurface) ->
            withClue(path) { ScopeInterceptor.reachableBy(ApiKeyKind.DASHBOARD, path) shouldBe onSurface }
        }
    }
}
