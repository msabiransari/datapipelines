package co.datapipelines.auth

import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.http.server.PathContainer
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.util.pattern.PathPattern
import org.springframework.web.util.pattern.PathPatternParser

/**
 * Enforces the §7.6 matrix on controller handlers (auth.md §8.1, filter step 7) via
 * [RequiredScope]: the declared catalog [Permission] is judged by [ScopeMatrix.allowed] against
 * the caller's role — a session's or MCP key's member role, or a key's [KeyRole] (#215).
 *
 * ## Default deny (AUTH-SEC-9)
 * A handler the §8.3 allowlist does **not** make public and that carries **no**
 * `@RequiredScope` — on the method or on its controller class — is **denied**, not served.
 * Forgetting the annotation is the realistic failure mode (a new endpoint, a hurried
 * refactor), and fail-open there means an unscoped endpoint ships silently. The denial is
 * logged at ERROR naming the handler, because it is a wiring bug an operator must see, not a
 * user error.
 *
 * The rule was three prefixes until 096 §C: `/api`, `/partials` (added in the 022b fix round,
 * review F6 — a mutating partial without the floor bypassed its REST twin's scope, so a
 * `read` key could register a datasource) and `/mcp`. That left THIRTEEN authenticated UI
 * pages in neither the allowlist nor the governed set: the chain authenticated them and
 * nothing scoped them, so any `user` key reached them at the implicit read floor, and a
 * future mutation on a page route would have been unguarded (review finding F3). The rule is
 * now stated the only way that cannot leave a gap: **public, or governed.** The three old
 * prefixes are a strict subset of it — none of them appears in the allowlist — so nothing
 * that was governed before is ungoverned now.
 *
 * The public handlers are still allowed through unannotated, which was the original reason
 * for stopping at the prefixes and is preserved exactly: the login page, the static assets,
 * the marketing site, the packaged docs and the health probes are gated by the filter chain's
 * `permitAll` list ([PublicPaths]), not by the scope matrix. An ANNOTATED handler is enforced
 * on any path, public included — the allowlist governs only the default-deny.
 *
 * ## The async re-dispatch is not judged again (#404)
 * A streaming handler (an `SseEmitter`, a `DeferredResult`) returns on the REQUEST dispatch and
 * its completion re-enters the DispatcherServlet as an ASYNC dispatch, which runs every
 * interceptor again before the concurrent result is rendered. The handler method is NOT invoked
 * on that dispatch — the adapter only renders the value or exception the REQUEST dispatch's
 * handler produced — so there is nothing left to authorize. And the SecurityContext is empty
 * there: the credential filters are `OncePerRequestFilter`s that skip async dispatches, and no
 * filter saves the context for one. Judging it anyway refused every completion as `401
 * auth.api_key.missing` — invisible after the first frame (the response is committed and the
 * writer stands down), but the WHOLE answer of a stream completed with an error before its first
 * frame: the execute route's `429` slot refusal and the idempotent follow's `410` never-started
 * give-up both reached the wire as that 401. The chain's `dispatcherTypeMatchers(ASYNC,
 * ERROR).permitAll()` (SecurityConfig) rests on the same premise; this is its twin. Only an
 * ASYNC dispatch passes: the ERROR dispatch's handler is Boot's unannotated `/error`, which the
 * §8.3 allowlist already lets through, and a REQUEST dispatch keeps every check below — the kind
 * confinement, the matrix, the 401 and the D-R8 audit, once per request.
 */
class ScopeInterceptor(
    private val errorWriter: AuthErrorWriter,
    private val auditLogger: AuditLogger,
    private val businessAuthorizer: BusinessRequestAuthorizer = BusinessRequestAuthorizer.NONE,
) : HandlerInterceptor {
    private val log = LoggerFactory.getLogger(ScopeInterceptor::class.java)

    override fun preHandle(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any,
    ): Boolean {
        // #404 — the REQUEST dispatch judged this request; an ASYNC dispatch only renders its result.
        if (request.dispatcherType == DispatcherType.ASYNC || handler !is HandlerMethod) return true
        val rawPrincipal = SecurityContextHolder.getContext().authentication?.principal
        return if (rawPrincipal is BusinessBrowserPrincipal) {
            handleBusinessCaller(request, response, handler, rawPrincipal)
        } else {
            evaluateSystemRequest(request, response, handler, rawPrincipal as? AuthenticatedPrincipal)
        }
    }

    private fun evaluateSystemRequest(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: HandlerMethod,
        principal: AuthenticatedPrincipal?,
    ): Boolean {
        // §7.7 — the KIND confinement is decided FIRST, before the annotation is even read.
        // A key's reach is a route family before it is an operation, so the question "may this
        // credential be here at all?" is not the annotation's to answer — and asking it second
        // would leave every UNannotated handler outside the governed prefixes (every UI page) as
        // a way around the confinement for a credential that authorises none of them. Every kind
        // is confined since #215 B2: the MCP (`user`) key reaches no MVC route at all — its one
        // surface is the `/mcp` servlet — and `ApiKeyFilter` has already refused it;
        // this is the second line, so a handler reached some other way still refuses it. The rule reads the request
        // path as routing reads it, decoded once (`decodedAppPath()`); a path that cannot be read is off every surface.
        val kind = principal?.keyKind
        return if (principal != null && kind != null && request.decodedAppPath()?.let { reachableBy(kind, it) } != true) {
            denyKind(request, response, principal, kind)
        } else {
            evaluateSystemPermission(request, response, handler, principal, declaredPermission(handler))
        }
    }

    private fun evaluateSystemPermission(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: HandlerMethod,
        principal: AuthenticatedPrincipal?,
        permission: Permission?,
    ): Boolean =
        when {
            // No declared permission: allowed off the governed prefixes (the login page, static
            // assets, health probes are gated by the chain's `permitAll`), default-denied on them.
            permission == null -> {
                if (isScopeGoverned(request)) denyUnannotated(request, response, handler) else true
            }

            // Authentication is enforced upstream; reaching a scoped handler without a
            // principal means no credentials were presented (§9 auth.api_key.missing). #1146: the
            // same rule as the entry point decides whether the 401 also carries HX-Redirect.
            principal == null -> {
                writeUnauthenticated(request, response)
                false
            }

            // #1293: Business-only API routes always answer F01 application.not_allowed to System principals.
            permission in RolePermissions.BUSINESS_ONLY && BusinessAuthRoutes.isBusinessApiRoute(request.appPath()) -> {
                denyBusinessApiForSystem(request, response, principal, permission)
            }

            // Every principal is judged — an `endpoint` key and the promotion peer by their key
            // role (#215 slice (b)); the path bindings (`EndpointAuthorizer`) and the promotion
            // filter stay as the second gate on the routes those keys reach.
            else -> {
                // Workspace confinement precedes role evaluation on every System/UI workspace-prefixed route;
                // session-before-matrix applies only to literal tree GETs and the UI sample route (#1354 P-2).
                val refusal = workspacePrefixedRefusal(request, principal, permission)
                when (val decision = refusal ?: ScopeMatrix.allowed(principal, permission, principal.workspace)) {
                    is ScopeMatrix.Decision.Allowed -> {
                        auditSuperAdminAction(request, principal, permission)
                        true
                    }

                    is ScopeMatrix.Decision.Refused -> {
                        deny(request, response, principal, permission, decision)
                    }
                }
            }
        }

    private fun isWorkspacePrefixedRoute(request: HttpServletRequest): Boolean {
        val mapping = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)?.toString() ?: return false
        return mapping.startsWith(SYSTEM_WORKSPACE_PREFIX) || mapping.startsWith(PAGES_ADMIN_WORKSPACE_PREFIX)
    }

    private fun isSessionRequiredDesignRead(
        request: HttpServletRequest,
        permission: Permission,
    ): Boolean {
        if (permission != Permission.PAGE_READ || request.method != "GET") return false
        val mapping = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)?.toString()
        return mapping == DESIGN_TREE || mapping == "$DESIGN_TREE/search" || mapping == "$DESIGN_LIST/{id}/sample"
    }

    private fun workspacePrefixedRefusal(
        request: HttpServletRequest,
        principal: AuthenticatedPrincipal,
        permission: Permission,
    ): ScopeMatrix.Decision.Refused? {
        if (!isWorkspacePrefixedRoute(request)) return null
        val variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
        val selected = principal.workspace
        return when {
            selected == null || selected.id.toString() != variables?.get("workspaceId") -> {
                ScopeMatrix.Decision.Refused(WorkspaceErrorCodes.NOT_FOUND, "Workspace not found", "Workspace not found.")
            }

            isSessionRequiredDesignRead(request, permission) && principal.authMethod != AuthMethod.OIDC -> {
                ScopeMatrix.Decision.Refused(AuthErrorCodes.SESSION_REQUIRED, "Session required", "Sign in to continue.")
            }

            else -> {
                null
            }
        }
    }

    private fun handleBusinessCaller(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: HandlerMethod,
        principal: BusinessBrowserPrincipal,
    ): Boolean {
        val path = request.decodedAppPath()
        val permission = declaredPermission(handler)
        val eligible =
            path != null &&
                permission != null &&
                businessAuthorizer.isEnabled() &&
                (
                    (BusinessAuthRoutes.isSharedAuthPage(path) && request.method == "GET") ||
                        (BusinessAuthRoutes.isBusinessOnlyRoute(path) && permission in RolePermissions.BUSINESS_ONLY)
                )
        if (!eligible) {
            return writeBusinessDenial(
                request,
                response,
                BusinessRequestAuthResult.Denied(
                    status = HTTP_FORBIDDEN,
                    code = BusinessRequestAuthorizer.CODE_NOT_ALLOWED,
                    message = "Business caller may not access this route",
                    userMessage = "You do not have permission to perform this action.",
                    details = mapOf("reason" to "business_off_surface"),
                ),
            )
        }
        return when (val decision = businessAuthorizer.authorize(principal, permission, request)) {
            is BusinessRequestAuthResult.Verified -> {
                request.setAttribute(BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR, decision.principal)
                true
            }

            is BusinessRequestAuthResult.Denied -> {
                writeBusinessDenial(request, response, decision)
            }

            BusinessRequestAuthResult.Absent -> {
                writeBusinessDenial(
                    request,
                    response,
                    BusinessRequestAuthResult.Denied(
                        status = HTTP_UNAUTHORIZED,
                        code = BusinessRequestAuthorizer.CODE_INVALID_TOKEN,
                        message = "Business authentication required",
                        userMessage = "Please sign in to continue.",
                    ),
                )
            }
        }
    }

    private fun writeUnauthenticated(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        if (BusinessAuthRoutes.isBusinessApiRoute(request.appPath())) {
            errorWriter.write(
                request = request,
                response = response,
                status = HTTP_UNAUTHORIZED,
                code = BusinessRequestAuthorizer.CODE_INVALID_TOKEN,
                message = "Authentication required",
                userMessage = "Please sign in to continue.",
            )
            return
        }
        SessionEndedRedirect.writeRefusal(request, response, ApiKeyMissingException(), errorWriter)
    }

    private fun denyBusinessApiForSystem(
        request: HttpServletRequest,
        response: HttpServletResponse,
        principal: AuthenticatedPrincipal,
        permission: Permission,
    ): Boolean {
        auditLogger.log(
            event = "auth.scope.denied",
            userId = principal.userId,
            keyId = principal.keyId,
            details = mapOf("operation" to permission.wire, "code" to BusinessRequestAuthorizer.CODE_NOT_ALLOWED),
        )
        errorWriter.write(
            request = request,
            response = response,
            status = HTTP_FORBIDDEN,
            code = BusinessRequestAuthorizer.CODE_NOT_ALLOWED,
            message = "System credentials cannot access Business administration routes",
            userMessage = "You do not have permission to perform this action.",
            details = mapOf("reason" to "system_caller_denied"),
        )
        return false
    }

    private fun writeBusinessDenial(
        request: HttpServletRequest,
        response: HttpServletResponse,
        denial: BusinessRequestAuthResult.Denied,
    ): Boolean {
        auditLogger.log(
            event = "auth.scope.denied",
            details = mapOf("code" to denial.code, "path" to request.requestURI) + denial.details,
        )
        errorWriter.write(
            request = request,
            response = response,
            status = denial.status,
            code = denial.code,
            message = denial.message,
            userMessage = denial.userMessage,
            details = denial.details,
        )
        return false
    }

    /**
     * D-R8 — a super admin acting in a workspace they hold no explicit membership in leaves a
     * row saying so. Emitted on the ALLOW path, at the one choke point every governed handler
     * passes, so no route can be added that reaches a foreign workspace unaudited (the same
     * default-deny reasoning the unannotated branch exists for).
     *
     * Reads are deliberately included: D-R5's whole promise
     * is that a workspace's contents are invisible from outside, and the one principal exempted
     * from that promise is the one whose reads most need to be on the record.
     */
    private fun auditSuperAdminAction(
        request: HttpServletRequest,
        principal: AuthenticatedPrincipal,
        permission: Permission,
    ) {
        val context = principal.workspace ?: return
        if (!context.actingViaSuperAdmin) return
        auditLogger.log(
            event = SUPER_ADMIN_ACTING,
            userId = principal.userId,
            keyId = principal.keyId,
            details =
                mapOf(
                    "operation" to permission.wire,
                    "workspace" to context.name,
                    "path" to request.requestURI,
                    "method" to request.method,
                ) + AuditLogger.actingVia(context),
        )
    }

    /**
     * §7.7 — the refusal a confined kind gets off its own surface.
     *
     * Refused HERE rather than by each handler, so a new route cannot become reachable to a
     * scopeless key by forgetting a check — the same default-deny reasoning the unannotated-
     * handler branch exists for. One error code for both kinds ([ENDPOINT_KEY_KIND_REFUSED],
     * catalogued as "the key's kind is wrong for what it is doing"); the `reason` detail and
     * the message say WHICH kind, because that is the part an operator can act on.
     */
    private fun denyKind(
        request: HttpServletRequest,
        response: HttpServletResponse,
        principal: AuthenticatedPrincipal,
        kind: ApiKeyKind,
    ): Boolean {
        val reason = OFF_SURFACE_REASON.getValue(kind)
        auditLogger.log(
            event = "auth.scope.denied",
            userId = principal.userId,
            keyId = principal.keyId,
            details = mapOf("reason" to reason, "path" to request.requestURI),
        )
        errorWriter.write(
            request = request,
            response = response,
            status = HTTP_FORBIDDEN,
            code = ENDPOINT_KEY_KIND_REFUSED,
            message = OFF_SURFACE_MESSAGE.getValue(kind),
            userMessage = "This kind of API key can't be used here.",
            details = mapOf("reason" to reason),
        )
        return false
    }

    /**
     * Audits `auth.scope.denied` (§10.1) and writes the refusal the matrix decided — its
     * catalogued code, its status and its details, unmodified.
     *
     * The interceptor does not re-derive WHY: [ScopeMatrix.allowed] already distinguished a
     * role that does not hold the permission (`auth.role_required` — an MCP key's own chosen
     * role included, keys v2) and an unreachable workspace (`workspace.not_found`), and a
     * second judgement here is a second place for them to drift. (`auth.key_issuer_role_lost`
     * is not this interceptor's answer: since keys v2 a key carries its own role and refuses
     * with `auth.role_required`; that code remains only on the context-judged path.)
     */
    private fun deny(
        request: HttpServletRequest,
        response: HttpServletResponse,
        principal: AuthenticatedPrincipal,
        permission: Permission,
        decision: ScopeMatrix.Decision.Refused,
    ): Boolean {
        auditLogger.log(
            event = "auth.scope.denied",
            userId = principal.userId,
            keyId = principal.keyId,
            details = mapOf("operation" to permission.wire, "code" to decision.code) + decision.details,
        )
        // A PERSON with no reachable workspace, navigating to a page: the one screen that can
        // explain their state is the workspaces screen (ui-screens §4.13 no-workspace page,
        // reachable by auth.md §11A.1's `workspace.read` exception). A JSON envelope in a
        // browser tab explains nothing. Keys, partial swaps and the API keep the envelope —
        // htmx does not follow a redirect into a fragment, and a client wants the code.
        if (!SecurityHeaders.isSample(request) &&
            !request.appPath().startsWith(PAGES_ADMIN_PREFIX) &&
            isPageNavigationWithoutWorkspace(request, principal, decision)
        ) {
            response.sendRedirect(request.contextPath + NO_WORKSPACE_PAGE)
            return false
        }
        errorWriter.write(
            request = request,
            response = response,
            status = statusFor(decision.code),
            code = decision.code,
            message = decision.message,
            userMessage = decision.userMessage,
            details = decision.details,
        )
        return false
    }

    private fun isPageNavigationWithoutWorkspace(
        request: HttpServletRequest,
        principal: AuthenticatedPrincipal,
        decision: ScopeMatrix.Decision.Refused,
    ): Boolean =
        principal.authMethod != AuthMethod.API_KEY &&
            principal.workspace == null &&
            decision.code == WorkspaceErrorCodes.NOT_FOUND &&
            !isMachineSurface(request.appPath()) &&
            request.getHeader("HX-Request") == null &&
            (request.getHeader("Accept") ?: "").contains("text/html")

    /** The API, the fragments and MCP answer machines; every other path is a page a person reads. */
    private fun isMachineSurface(path: String): Boolean =
        path.startsWith(API_PREFIX) || path.startsWith(PARTIALS_PREFIX) || path.startsWith(MCP_PREFIX)

    /**
     * The HTTP status for a matrix refusal. Only `workspace.not_found` is a 404 — that is
     * D-R5's entire point, and it must not be a 403 by accident here after every repository
     * was taught to make it a 404.
     */
    private fun statusFor(code: String): Int = if (code == WorkspaceErrorCodes.NOT_FOUND) HTTP_NOT_FOUND else HTTP_FORBIDDEN

    /** The §7.6 catalog permission this handler declares — method annotation first, class-level fallback. */
    private fun declaredPermission(handler: HandlerMethod): Permission? =
        handler.getMethodAnnotation(RequiredScope::class.java)?.value
            ?: handler.beanType.getAnnotation(RequiredScope::class.java)?.value

    /**
     * True on every surface the §7.6 matrix governs — which, since 096 §C, is **everything
     * the §8.3 allowlist does not make public**.
     *
     * It used to be three prefixes: `/api/`, `/partials/` and `/mcp`. The KDoc's stated
     * reason for stopping there was that the handlers OUTSIDE them are the ones the filter
     * chain's `permitAll` list gates — the login page, the static assets, the health probes
     * — and that reason is honoured exactly, not overridden: those handlers are still
     * allowed through, because they are still on [PublicPaths.ENTRIES]. What the prefixes
     * got wrong was everything else in that "outside" — thirteen authenticated UI pages
     * that no allowlist and no matrix row had ever heard of, which the chain authenticated
     * and then nobody scoped (review finding F3). Stating the rule as "public, or governed"
     * closes that gap and removes the approximation: a future page route cannot land in a
     * fourth URL space and be ungoverned by accident.
     *
     * The three old prefixes are a strict subset of the new rule — none of them appears in
     * the allowlist — so no request that was governed before is ungoverned now.
     */
    private fun isScopeGoverned(request: HttpServletRequest): Boolean {
        val path = request.appPath()
        val parsed = PathContainer.parsePath(path)
        return PUBLIC_ENTRIES.none { (pattern, allowedMethods) ->
            pattern.matches(parsed) && (allowedMethods == null || request.method in allowedMethods)
        }
    }

    private fun denyUnannotated(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: HandlerMethod,
    ): Boolean {
        log.error(
            "DEFAULT DENY: handler {}#{} serves {} {} without @RequiredScope. Annotate it with the " +
                "auth.md §7.6 catalog permission it requires (Permission).",
            handler.beanType.name,
            handler.method.name,
            request.method,
            request.requestURI,
        )
        errorWriter.write(
            request = request,
            response = response,
            status = HTTP_FORBIDDEN,
            code = AuthErrorCodes.PERMISSION_UNDECLARED,
            message = "Handler declares no §7.6 permission; denied by default",
            userMessage = "You do not have permission to perform this action.",
            details = mapOf("reason" to "handler_not_annotated", "route" to "${request.method} ${request.appPath()}"),
        )
        return false
    }

    companion object {
        private const val SYSTEM_WORKSPACE_PREFIX = "/api/system/v1/workspaces/{workspaceId}/"
        private const val PAGES_ADMIN_WORKSPACE_PREFIX = "/pages-admin/{workspaceId}/"
        private const val PAGES_ADMIN_PREFIX = "/pages-admin/"
        private const val DESIGN_LIST = "/pages-admin/{workspaceId}/pages"
        private const val DESIGN_TREE = "/api/system/v1/workspaces/{workspaceId}/pages/tree"

        /**
         * The governed-prefix constants, shared with the build-time guards in `web`
         * (RequiredScopeCoverageTest, 025 C6): the runtime deny and the compile-time
         * coverage check must own ONE spelling, or they drift — the interceptor denying
         * `/partials/` while the test scanned `/partials` (broader by one character) was
         * exactly the shape a drift would leave behind.
         */
        const val API_PREFIX = "/api/"
        const val PARTIALS_PREFIX = "/partials/"
        const val MCP_PREFIX = "/mcp"

        /** Where a person with no reachable workspace is sent instead of a JSON 404 (§11A.1). */
        const val NO_WORKSPACE_PAGE = "/workspaces"

        /**
         * The §8.3 allowlist, parsed once with the SAME parser Spring Security's chain
         * matches those patterns with — so "is this handler public?" gets the same answer
         * here as it got two filters earlier, rather than a second, drifting spelling of it.
         */
        private val PUBLIC_ENTRIES: List<Pair<PathPattern, Set<String>?>> =
            PathPatternParser.defaultInstance.let { parser ->
                PublicPaths.PATTERNS.map { pattern ->
                    parser.parse(pattern) to PublicPaths.PROTOCOL_PATH_METHODS[pattern]
                }
            }

        /**
         * The published-endpoint rule (ruling R-EP5): a request is on the published surface when
         * it is under `/api/` and its FIRST segment — the category — is not reserved (`v[0-9]+`,
         * the product's own namespace, or the literal `api`). Never a literal prefix: the handler
         * mapping carries the same constraint in its pattern
         * (`EndpointPath.CATEGORY_URL_PATTERN`), and the two are pinned to each other by
         * `EndpointCategoryRuleTest` in `web` — the one module that sees both.
         */
        fun isPublishedEndpointPath(uri: String): Boolean {
            if (!uri.startsWith(API_PREFIX)) return false
            val category = uri.removePrefix(API_PREFIX).substringBefore('/')
            return category.isNotEmpty() && !RESERVED_ENDPOINT_CATEGORY.matches(category)
        }

        /** The reserved-category test, mirrored from `EndpointPath.RESERVED_CATEGORY` (see above). */
        private val RESERVED_ENDPOINT_CATEGORY = Regex("^v[0-9]+$|^api$|^system$|^business$")

        /** §13.14's code, spelled here because `auth` does not depend on `pipeline-contract`. */
        const val ENDPOINT_KEY_KIND_REFUSED = "endpoint.key_kind_refused"

        /**
         * The whole reach of each key kind over MVC routes (§7.7), in ONE expression (keys v2,
         * A16): an `endpoint` key gets the published-endpoint surface ONLY — its result paging
         * (`/api/<category>/v<n>/<path>/executions/{id}` and `/result`) rides the published
         * paths, so no separate reach is granted and the framework's own
         * `/api/v1/executions/…` reads are OFF its surface (A16 retired them); a `server` key
         * gets the promotion receiver's route family; the MCP key gets NO MVC route (A10, B2 —
         * "MCP key should be only MCP"): its surface is the `/mcp` servlet, which never reaches
         * this interceptor; a `dashboard` key (L5) gets the runtime routes of the dashboards
         * its bindings cover — the reach statement names the two prefixes, and the BINDINGS are
         * the lens the runtime reads through (an unbound key is admitted to the prefix and
         * served nothing, which is the endpoint key's "unbound authorises nothing" verbatim).
         *
         * A server key normally reaches the promotion routes through `DP-Promotion-Key`, whose
         * filter runs upstream and refuses the whole prefix without a valid one; the prefix is
         * named here so this table states the kind's authority in full rather than relying on
         * "something else would have stopped it".
         */
        fun reachableBy(
            kind: ApiKeyKind,
            uri: String,
        ): Boolean =
            when (kind) {
                ApiKeyKind.MCP -> uri == MCP_PREFIX || uri.startsWith("$MCP_PREFIX/")
                ApiKeyKind.ENDPOINT -> isPublishedEndpointPath(uri)
                ApiKeyKind.SERVER -> uri.startsWith(PromotionServerKeyFilter.PROMOTION_PREFIX)
                ApiKeyKind.DASHBOARD -> isDashboardRuntimePath(uri)
            }

        /**
         * The `dashboard` key's two prefixes (the dashboards spec §5): a dashboard's runtime
         * routes and its refreshes routes — the per-dashboard `/runtime/…` and `/refreshes/…`
         * subtrees under `/api/v1/dashboards/`. Everything else — the lifecycle REST routes,
         * the pages, the partials, the binding routes themselves — is off the surface. The
         * runtime/{id} shape is matched structurally (an id segment, then the family's own
         * subtree), never by a literal id list.
         */
        fun isDashboardRuntimePath(uri: String): Boolean {
            if (!uri.startsWith("$API_PREFIX${DASHBOARDS_SEGMENT}/")) return false
            val rest = uri.removePrefix("$API_PREFIX${DASHBOARDS_SEGMENT}/")
            val id = rest.substringBefore('/')
            if (id.isEmpty()) return false
            val family = rest.removePrefix("$id/")
            return family.startsWith(RUNTIME_FAMILY) || family.startsWith(REFRESHES_FAMILY)
        }

        private const val DASHBOARDS_SEGMENT = "v1/dashboards"
        private const val RUNTIME_FAMILY = "runtime"
        private const val REFRESHES_FAMILY = "refreshes"

        /** The audit `reason` for each kind, off its surface. */
        val OFF_SURFACE_REASON: Map<ApiKeyKind, String> =
            mapOf(
                ApiKeyKind.MCP to "mcp_key_off_surface",
                ApiKeyKind.ENDPOINT to "endpoint_key_off_surface",
                ApiKeyKind.SERVER to "server_key_off_surface",
                ApiKeyKind.DASHBOARD to "dashboard_key_off_surface",
            )

        /** What the refusal tells the caller — the operator-actionable half. */
        val OFF_SURFACE_MESSAGE: Map<ApiKeyKind, String> =
            mapOf(
                ApiKeyKind.MCP to
                    "An MCP key connects an MCP client to /mcp and nothing else; REST and the UI take a signed-in session.",
                ApiKeyKind.ENDPOINT to
                    "An API key may only call the published endpoints it is bound to, and page the results of the " +
                    "executions it started, under those endpoints' paths.",
                ApiKeyKind.SERVER to
                    "A server key may only be presented as DP-Promotion-Key on the promotion routes of a receiving deployment.",
                ApiKeyKind.DASHBOARD to
                    "A dashboard key may only call the runtime routes of the dashboards its folder bindings cover — " +
                    "a dashboard with no binding on any ancestor of its name is served to no one.",
            )

        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404

        /** D-R8's audit event (auth.md §10.1) — a super admin acting outside their memberships. */
        const val SUPER_ADMIN_ACTING = "auth.super_admin_acting"
    }
}
