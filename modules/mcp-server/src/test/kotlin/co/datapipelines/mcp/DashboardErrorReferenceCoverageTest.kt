package co.datapipelines.mcp

import io.kotest.assertions.fail
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The BACKWARD half of the served dashboards error reference (#1127). The forward half is
 * [co.datapipelines.integration.DashboardErrorReferenceE2eTest]: every row the reference
 * documents is provoked on the wire and named. This one holds the reference to the artifacts
 * whose codes it names — every code literal the dashboard catalog, the embedded client bundle
 * and the reference relay carry is either documented in `skill/dashboards-errors.md` or named
 * below with why it cannot be. A code deleted from the reference goes red here before a host's
 * team ever meets it on the wire; a code ADDED to those artifacts without a row goes red here
 * the same way (the scan, not a golden, is the truth — prose may move freely).
 *
 * The platform codes are DERIVED (r2), never listed: [ProducerCodeScan] reads the four routes'
 * producers — the filter-to-handler chain discovered from the sources, the runtime and refresh
 * packages whole, and every collaborator they reach that raises codes — and computes the codes
 * their own call sites raise. Each computed code has a table row, or a reason below; a new
 * producer on the path, or a new code in a traced one, fails until it has either.
 *
 * Sources are read as repo-tree text (like [DocSetGoldenTest] reads the narrative resources):
 * a source scan names the constant, the catalog does not have to be on this module's test
 * classpath. Registered in the lane check's cross-module guards because it reads beyond its
 * own module — `visualization`'s catalog, `web`'s client bundle, `pipeline-contract`'s catalog
 * and the `examples` relay.
 */
@Suppress("LargeClass") // one reference read in every direction (#1127, #1135); every case shares its table and source scanners
class DashboardErrorReferenceCoverageTest {
    private val root = SpecFiles.root

    /** The served reference itself — the raw resource the walk serves rendered (codes are identical). */
    private val reference: String =
        File(root, "modules/mcp-server/src/main/resources/skill/dashboards-errors.md").readText()

    /** `visualization`'s catalog — the runtime's own error constants (pipeline-contract §13.23's twin). */
    private val dashboardCatalog: String =
        File(root, "modules/visualization/src/main/kotlin/co/datapipelines/visualization/DashboardErrorCodes.kt")
            .readText()

    /** The embedded client SDK's bundle (the SDK module and the four renderer family files it loads). */
    private val clientBundle: List<File> =
        listOf(File(root, "modules/web/src/main/resources/static/js/datapipelines-dashboard.js")) +
            File(root, "modules/web/src/main/resources/static/js/dashboards")
                .listFiles { f: File -> f.name.endsWith(".js") }!!
                .toList()

    /** The reference relay the host's team stands in front of the four routes. */
    private val relay: String = File(root, "examples/dashboard-proxy/proxy.mjs").readText()

    /**
     * Catalog constants the reference intentionally does not document, by prefix, with the why.
     * These are the authoring and lifecycle surfaces: §13.23's own reference holds them
     * (DashboardErrorCodesSpecDriftTest, in both directions). A prefix here may not swallow a
     * documented code — the overlap check below forces the prefix list to narrow when a code
     * becomes runtime-reachable and gains a row.
     */
    private val catalogCannotReach: Map<String, String> =
        mapOf(
            "dashboard.version." to "the lifecycle — versioning verbs, not the runtime routes; §13.23's own reference holds it",
            "dashboard.release." to "the release closure's own surface; §13.23's own reference holds it",
            "dashboard.import." to "import/promotion, not the runtime routes; §13.23's own reference holds it",
            "dashboard.authoring." to "the deployment authoring switch, not the runtime routes; §13.23's own reference holds it",
            "dashboard.binding." to "the key-kind binding surface (key creation), not the runtime routes; §13.23's own reference holds it",
        )

    /** The save-time document's codes — a closed list, not a prefix (§13.23's own reference holds them). */
    private val saveTimeDocument: Set<String> =
        setOf(
            "dashboard.validation.name_invalid",
            "dashboard.validation.new_root_requires_confirmation",
            "dashboard.validation.name_taken",
            "dashboard.validation.duplicate_name",
            "dashboard.validation.unknown_object",
            "dashboard.validation.parent_action_binding",
            "dashboard.validation.scope_omits_consumer",
            "dashboard.validation.source_not_released",
            "dashboard.validation.parameter_unbound",
            "dashboard.validation.too_many_invocations",
            "dashboard.validation.layout_invalid",
            "dashboard.validation.dependency_not_found",
        )

    /** Client literals that are not error surfaces — the success event, surfaced nowhere as an error. */
    private val clientCannotReach: Map<String, String> =
        mapOf(
            "parameters.applied" to "the apply SUCCESS event (severity info), not an error surface",
        )

    private val codeRegex = Regex("\"([a-z0-9_]+(?:\\.[a-z0-9_]+)+)\"")

    @Test
    fun `every catalog constant is documented or cannot-reach`() {
        val constants =
            codeRegex
                .findAll(dashboardCatalog)
                .map { it.groupValues[1] }
                .filter { it.startsWith("dashboard.") }
                .toList()
        constants shouldHaveAtLeastSize 40 // non-vacuity: the scan saw the real catalog
        val rowCodes = codeColumnCodes()
        for (code in constants) {
            val cannotReach =
                catalogCannotReach.entries.firstOrNull { code.startsWith(it.key) } != null ||
                    code in saveTimeDocument
            when {
                code in rowCodes -> {
                    withClue("$code is documented AND cannot-reach — the prefix list is stale, narrow it") {
                        cannotReach shouldBe false
                    }
                }

                else -> {
                    withClue("$code has no row (no code column of the reference names it) and is on no cannot-reach list") {
                        cannotReach shouldBe true
                    }
                }
            }
        }
    }

    @Test
    fun `every client bundle code literal is documented`() {
        val families =
            listOf(
                "dashboard",
                "endpoint",
                "proxy",
                "rate_limit",
                "auth",
                "request",
                "pipeline",
                "actions",
                "parameters",
                "session",
                "transport",
                "host",
                "init",
                "bootstrap",
                "render",
                "stream",
            )
        val literals =
            clientBundle
                .flatMap { f -> codeRegex.findAll(f.readText()).map { it.groupValues[1] } }
                .filter { code -> families.any { code == it || code.startsWith("$it.") } }
                .toSet()
        literals shouldHaveAtLeastSize 30 // non-vacuity: the scan saw the real bundle
        val rowCodes = codeColumnCodes()
        for (code in literals.sorted()) {
            if (code in clientCannotReach) {
                withClue("$code has a row in the reference AND is on the client cannot-reach list — stale") {
                    (code in rowCodes) shouldBe false
                }
                continue
            }
            withClue("the client bundle surfaces $code but no code column of the reference names it") {
                (code in rowCodes) shouldBe true
            }
        }
    }

    @Test
    fun `every relay code is documented`() {
        val literals =
            codeRegex
                .findAll(relay)
                .map { it.groupValues[1] }
                .filter { it.startsWith("proxy.") }
                .toSet()
        literals shouldHaveAtLeastSize 8 // non-vacuity: the scan saw the real relay
        val rowCodes = codeColumnCodes()
        for (code in literals.sorted()) {
            withClue("the relay answers $code but no code column of the reference names it") {
                (code in rowCodes) shouldBe true
            }
        }
    }

    // ---- R2: the codes the routes' producers raise, derived from their own call sites ----------------------

    private val scan by lazy { ProducerCodeScan(root) }

    /**
     * The filter-to-handler inventory. Every servlet filter, handler interceptor, entry point,
     * access-denied handler and controller advice in `auth`, `web` and `mcp-server` is DISCOVERED
     * below from its supertype or annotation; each is either on the four routes' path (its file is
     * a root of the trace) or off it with the reason. A new participant fails until classified.
     */
    private val onPath: Map<String, String> =
        mapOf(
            "CorrelationIdFilter" to "every request — assigns the correlation id; refuses nothing",
            "ConfigurationAdmissionFilter" to
                "every request — the configuration latch, before CORS; refuses only once this instance latched",
            "RequestBodyCapFilter" to "mapped to the REST prefix — the body cap before any parser",
            "ApiKeyFilter" to "every API-key request — validates the key (ApiKeyService, PrincipalLiveness, SecretHasher)",
            "JwtAuthenticationFilter" to "every session request — the browser mode's cookie",
            "WorkspaceResolutionFilter" to "every authenticated request — the DP-Workspace header and the session's workspace",
            "RateLimitFilter" to "every authenticated REST request — the per-user limiter",
            "AuthEntryPoint" to "an unauthenticated API request — answers the stashed refusal or the missing-key one",
            "AuthAccessDeniedHandler" to "Spring Security's access-denied, CSRF included, on session POSTs",
            "ScopeInterceptor" to "every annotated handler — permission, key kind and workspace context",
            "ForcedPasswordChangeInterceptor" to "every session request of a person who must change a password",
            "ApiExceptionHandler" to "the REST advice — every exception a handler throws ends here",
        )

    private val offPath: Map<String, String> =
        mapOf(
            "OidcSignedInBounceFilter" to "only the OIDC authorization prefix (shouldNotFilter)",
            "LoginRateLimitFilter" to "only the sign-in prefixes (METERED_PREFIXES)",
            "SystemSignOutFilter" to "only POST /logout (isLogout)",
            "OauthProtocolFilter" to "only the issuer's own conditional chain (OauthRoutes); it answers in OAuth terms",
            "BusinessProtocolFilter" to "only the issuer's own conditional Business chain (BusinessRoute)",
            "BusinessEndpoints" to "only the issuer's own conditional Business chain (BusinessRoute)",
            "PromotionServerKeyFilter" to "only the promotion prefix (isPromotionRoute)",
            "McpAuthFilter" to "only the MCP servlet — another surface",
            "PagesSampleDispatchFilter" to "marks only private sample GETs and writes only their internal error dispatches",
            "PagesHostClassifierFilter" to
                "mixed-routing Pages host classifier (loaded only when DP_PAGES_INGRESS_FILE is set); isolates customer, " +
                "preview and probe hosts with empty 404/414 or HTML faults and passes platform requests straight through",
            "FontErrorCacheFilter" to "only font files (SecurityHeaders.isFontFile); it adds headers, refuses nothing",
            "EndpointKeyBudgetFilter" to "only published serve paths, and only an api_caller key (shouldNotFilter)",
            "UiExceptionHandler" to "the UI controllers' advice (basePackageClasses) — HTML pages, not REST",
            "AppShellAdvice" to "model attributes for ShellPage controllers — HTML only",
            "ReleaseFlashAdvice" to "model attributes for ShellPage controllers — HTML only",
            "SiteOriginAdvice" to "model attributes for ShellPage controllers — HTML only",
            "UiWorkspaceAdvice" to "model attributes for ShellPage controllers — HTML only",
        )

    /** The handler side's roots: every main source of the runtime package and the refresh engine's package. */
    private val handlerDirectories: List<String> =
        listOf(
            "modules/web/src/main/kotlin/co/datapipelines/web/dashboards/runtime",
            "modules/application/src/main/kotlin/co/datapipelines/application/dashboards",
        )

    /**
     * Collaborators a traced file references whose own source raises codes. TRACED ones are
     * scanned and walked further; the rest stop the walk with the reason. A newly referenced
     * collaborator that raises codes fails until it is classified — that is what makes the set
     * derived: a reachable producer cannot join the path silently. A referenced file that raises
     * NOTHING is walked THROUGH (r3) to whatever it names, unless it is on [stopped]; so a producer
     * behind a forwarding helper is still met.
     */
    private val traced: Map<String, String> =
        mapOf(
            "ApiKeyService" to "ApiKeyFilter -> validate: missing, invalid, expired keys",
            "PrincipalLiveness" to "ApiKeyService.validate and the session filter: deactivated identity, inactive workspace",
            "SecretHasher" to "ApiKeyService.validate -> verify: the verifier's failure",
            "JwtService" to "JwtAuthenticationFilter -> parse: the session token's verdicts",
            "ScopeMatrix" to "ScopeInterceptor -> decide: permission and workspace refusals",
            "RateLimiter" to "RateLimitFilter -> check: the limiter's fail-closed refusal",
            "AuthenticatedPrincipal" to "the runtime and the filters: requireWorkspace",
            "ParameterEvaluator" to "DashboardRuntime -> evaluateBlocking on the parameters and refresh routes",
            "SelectionKeys" to
                "ParameterEvaluator.evaluated -> refuseUnknown: a whole-request 400 on the parameters and refresh routes",
            "SetEndUser" to "DashboardRuntime -> refuseUndecided (#1135 D3): an undecided set is a 409 on both runtime routes",
            // #1135 r3 F7: no longer stopped — its codes are closed inline codes, each a row of the inline-errors table.
            "SelectorRows" to "ParameterEvaluator -> a picker's rows: what it raises lands in state.errors of the 200 answer",
        )

    private val notTraced: Map<String, String> =
        mapOf(
            "Authority" to
                "Provider.kt names its own sealed interface. Pages' policy and selection ports declare no Authority type " +
                "and no producer of the four routes calls them. " +
                "DirectDesignSelection.kt raises activation_conflict on a direct design switch.",
            "ApiErrorCatalog" to "the status and person's-text dictionary — a lookup, never a thrower",
            "ApiErrors" to "the helper object — each CALLED function is resolved at its call site instead",
            "ArtifactHttp" to "the artifact helper — each CALLED ArtifactFamily function is resolved at its call site instead",
            "PipelineRepository" to "the resolver reads a source by name; null becomes dependency_missing (traced); it throws on writes",
            "PipelineService" to "findExecutable returns null, which becomes dependency_missing (traced); it throws on other verbs",
            "PipelineNameGrammar" to
                "the §4.1 regex table and its reason constants; these routes read pattern, DESCRIPTION and matchesPrefix — " +
                "values and booleans. Its name_invalid raise is renameRefused, internal to pipeline-contract, called " +
                "only by the draft write and release verbs",
            "ExecutionSlots" to "RefreshAdmission calls acquireInstanceOnly: it returns null (becomes saturated, traced) and never throws",
            "ParameterBinder" to
                "RecordingSourceStarter catches its bind failure and carries the code as source_failed's OPEN code " +
                "(the stream table names the bind family)",
            "OidcSuccessHandler" to "only its SESSION_COOKIE name is read on this path; its codes are the sign-in callback's",
            "WorkspaceService" to
                "resolveSwitch throws only WorkspaceNotFoundException (the filter answers it: the documented 404); " +
                "resolveForSession and contextFor return null; its other throws are membership administration",
            "VisualizationTestSessionService" to "RequestBodyCapFilter reads it for the screenshot upload route's cap only",
            "DashboardService" to "read for the served version; its throwing verbs author (save, release, import)",
            "DashboardValidator" to "the runtime calls only its pure companion readsEndUser (#1124), which throws nothing",
            "VisualizationService" to "the resolver reads pinned versions; its throwing verbs author",
            "ParameterSetRepository" to "the resolver reads the pinned set; its throwing verbs author",
            "TemplateEvaluateService" to
                "the transform stage: WebDashboardTransformer catches every code it throws and carries it as the " +
                "stream's visualization_status reason — an open set the stream table names as the script's own",
            "ReadOnlyPipelineRule" to "returns a verdict; RecordingSourceStarter turns it into source_not_read_only (traced)",
            "LifecycleVerbs" to "DashboardAuditEvents reads its audit event-name table; no refusal",
            "ExpressionParser" to "parses a RELEASED set's expressions, validated at save; per-parameter state otherwise",
            "RecordedEvaluation" to "the evaluation's history record — bookkeeping, not an answer",
            "ParameterSetFailures" to "SetEndUser's save-time failure collector (#1135 D2): authoring only, never the runtime",
            // r3: met once the walk passes through files that raise nothing. The delegated execution first:
            // RecordingSourceStarter.run catches every DatapipelinesException its runner, its binder and its
            // admission throw and hands back the code alone as a source outcome — the stream's source_failed,
            // whose code set the stream table names OPEN ("whatever the execution throws").
            "PipelineExecutor" to DELEGATED_EXECUTION,
            "WebEventEmitter" to DELEGATED_EXECUTION + " (the unrecorded run; RecordingSourceStarter catches it by type)",
            "WritebackRunner" to DELEGATED_EXECUTION + " (and the admission refuses a writeback source first)",
            "CancellationRegistry" to DELEGATED_EXECUTION,
            "ExecutionRepository" to
                DELEGATED_EXECUTION + "; the execution stream's authority reads it too, which is the execution " +
                "route family's, not these routes' (RefreshStreamRegistry asks that registry only for its stream count)",
            "IdempotencyStore" to DELEGATED_EXECUTION + " (RecordingExecutionRunner's record path; a refresh never aliases)",
            "CallerNodeResolver" to DELEGATED_EXECUTION,
            "DmlSpec" to DELEGATED_EXECUTION,
            "StagingErrorCodes" to DELEGATED_EXECUTION,
            "H2EgressMapper" to DELEGATED_EXECUTION,
            "TemplateEngine" to DELEGATED_EXECUTION,
            "LocalWriteTransaction" to DELEGATED_EXECUTION + " (named as a type by ExecuteRequest; a refresh's request is read-only)",
            "ResultRetentionPolicy" to
                DELEGATED_EXECUTION +
                " (RecordingExecutionRunner's per-run executor; dashboard sources pass directSink so retention policy is never invoked)",
            "ResultFailureSanitizer" to
                DELEGATED_EXECUTION +
                " (ResultStore's caller-write sanitization; dashboard sources stream via directSink and never write caller results)",
            "ResultRestoreGuard" to
                DELEGATED_EXECUTION +
                " (the shared-computation coordinator's authority over the result store; dashboard sources stream via " +
                "directSink and never share a result, so no refresh asks it)",
            "ResultFillRepository" to
                DELEGATED_EXECUTION +
                " (the shared-computation coordinator's metadata transitions; dashboard sources stream via " +
                "directSink and never share a result, so no refresh reaches it)",
            "TypeMappingWarning" to
                "ExecuteRequest names the type; its two type_mapping codes are execution WARNINGS on the execution's " +
                "own events, never a refusal and never a stream frame",
            "TemplateRepository" to
                "TemplateService's store: the resolver, the transformer and the draft check call findVersionStatus / " +
                "findVersion, which read; it raises only on the save verbs (mappingDuplicateName, mappingDraftRace)",
            "PresentationCatalogue" to
                "EvaluateResponse calls derivedControl, which returns a control; its codes are check()'s, the set's " +
                "save-time validation",
            "SearchNeedle" to
                "UserService.search's needle — the member administration listing; the session filter calls only " +
                "UserService.snapshot",
            "ParameterEvaluationRequests" to
                "the observed-evaluation stream's own request reader (another route); RefreshStreamRegistry is handed " +
                "only that registry's activeStreamsFor, for the shared per-user stream cap",
            "ParameterEvaluationEventProjection" to
                "the observed-evaluation stream's frames (another route), reached the same way as its request reader",
            "PipelineDeserializer" to "DashboardTestPins captures a child body for the MCP test-run tool only",
            "LookupQueries" to "DashboardTestRun inspects and trials the lookup for the MCP test-run tool only",
            "ValidationFailure" to "DashboardTestResult takes validation failures as input for the MCP test-run tool only",
            "LibraryResolver" to "ExecutableBindAnalysis consumes library resolution and returns a reading, with no exception forwarded",
        )

    /**
     * Files that raise nothing and where the walk stops on purpose, each with its reason (r3). An
     * entry that raises a code, or that nothing reaches any more, fails.
     */
    private val stopped: Map<String, String> =
        mapOf(
            "WebSurfaceConfiguration" to
                "bean wiring of the whole web surface — it names every launcher, cursor and streamer as a constructor " +
                "type; the runtime's own wiring names only the scope type from it, and the calls these routes make are " +
                "traced from the classes that make them",
            "PublicPaths" to
                "the table of unauthenticated paths ScopeInterceptor and the filters consult; it names other routes' " +
                "types (the visualization test's capabilities) for their paths, and calls none of them",
            "PagesHostDispatchConfiguration" to
                "bean wiring for mixed-routing Pages host dispatch — PagesRequestBodyCap reads only " +
                "PagesHostClassifierFilter.HOST_CLASS_ATTRIBUTE and calls none of its mixed handlers or services",
        )

    /**
     * Dotted lower-case literals of the producer files that are not error codes, each with its
     * reason (r3). Every other such literal in a producer file IS a code — catalogued or not — and
     * needs a row or a cannot-reach reason. An entry no producer file carries any more fails.
     */
    private val notCodes: Map<String, String> =
        mapOf(
            "auth.api_key.rejected" to AUDIT_EVENT + " (ApiKeyFilter: a refused key)",
            "auth.api_key.used" to AUDIT_EVENT + " (ApiKeyFilter: a key's use)",
            "auth.scope.denied" to AUDIT_EVENT + " (ApiKeyFilter, ScopeInterceptor: a refused permission)",
            "auth.session.login_identity_inactive" to
                AUDIT_EVENT + " (JwtAuthenticationFilter: a live session ended because its directory login is no longer active)",
            "auth.workspace.header_rejected" to AUDIT_EVENT + " (WorkspaceResolutionFilter)",
            "auth.super_admin_acting" to AUDIT_EVENT + " (ScopeInterceptor)",
            "auth.api_key.created" to AUDIT_EVENT + " (ApiKeyService's minting)",
            "auth.api_key.revoked" to AUDIT_EVENT + " (ApiKeyService's revocation)",
            "dashboard.exported" to AUDIT_EVENT + " (DashboardAuditEvents)",
            "dashboard.imported" to AUDIT_EVENT + " (DashboardAuditEvents)",
            "dashboard.refresh" to AUDIT_EVENT + " (DashboardAuditEvents: the refresh's own audit row)",
            "dashboard.end_users.search" to AUDIT_EVENT + " (DashboardAuditEvents: the lookup's result audit)",
            "dashboard.view_as" to AUDIT_EVENT + " (DashboardAuditEvents: the privileged refresh start)",
            "end_user_lookup.template" to "the dependency field path in the draft dashboard's existing dependency refusal",
            "dashboard.key_bound" to AUDIT_EVENT + " (DashboardKeyService)",
            "dashboard.key_unbound" to AUDIT_EVENT + " (DashboardKeyService)",
            "datapipelines.web.request_body_drain" to METRIC + " (RequestBodyCapFilter)",
            "datapipelines.auth.secret_verification.failed" to METRIC + " (SecretHasher)",
            "datapipelines.dashboard.executions.reserved" to METRIC + " (DashboardMetrics)",
            "datapipelines.dashboard.refresh.duration" to METRIC + " (DashboardMetrics)",
            "datapipelines.dashboard.refresh.refused" to METRIC + " (DashboardMetrics)",
            "datapipelines.dashboard.refreshes" to METRIC + " (DashboardMetrics)",
            "datapipelines.dashboard.refreshes.active" to METRIC + " (DashboardMetrics)",
            "datapipelines.dashboard.test.workers.residual" to METRIC + " (DashboardMetrics)",
        )

    /**
     * Codes the traced producers name that cannot reach a caller of the four routes, each with the
     * reason (an entry ending in "." is a prefix). An entry that becomes documented, or that no
     * producer names any more, fails as stale.
     */
    private val producerCannotReach: Map<String, String> =
        mapOf(
            "auth.session.required" to "ScopeInterceptor refuses non-session credentials only on the two matched System Pages tree GETs",
            "pipeline.node.timeout" to "DashboardTestResult uses this delegated code to classify the MCP test summary's timed_out state",
            "auth.role_required" to
                "ScopeMatrix raises it when a role cell lacks the route's permission, and ApiKeyService when minting: " +
                "every member role and the dashboard key role hold dashboard.execute (the role cells), and every other " +
                "key kind is refused by kind first (endpoint.key_kind_refused, the key-kind order)",
            "auth.key_issuer_role_lost" to "the issuer's role would have to lack dashboard.execute, which every member role holds",
            "auth.permission.undeclared" to "the four routes declare @RequiredScope (ScopeMatrixSpecDriftTest holds it)",
            "auth.key_name_taken" to "ApiKeyService's minting verb; these routes only validate a key",
            "workspace.membership_required" to
                "AuthenticatedPrincipal.requireWorkspace — ScopeInterceptor refuses a principal with no workspace " +
                "first (workspace.not_found, documented), before any handler asks",
            "visualization.test.screenshot_too_large" to "RequestBodyCapFilter's screenshot upload cap — that route only",
            "page.limit_exceeded" to
                "RequestBodyCapFilter and ApiExceptionHandler — host-conditioned platform Pages POST/PUT routes under " +
                "/api/system/v1/workspaces/* and /pages-admin/* only, never the four dashboard runtime routes",
            "page.invalid_design" to "ApiExceptionHandler.malformedBodyCodeFor — Pages System page-design route prefix only",
            "shape.invalid_design" to "ApiExceptionHandler.malformedBodyCodeFor — Pages System shape-design route prefix only",
            "content.invalid_record" to "ApiExceptionHandler.malformedBodyCodeFor — Pages System editorial-record route prefix only",
            "page.invalid_request" to "ApiExceptionHandler.malformedBodyCodeFor — Pages System workspace route prefix only",
            "dashboard.binding.path_invalid" to "DashboardKeyService's binding verb — key creation, not these routes",
            "datasource.validation.properties_invalid" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "parameter.validation.body_invalid" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "parameter.validation.name_reserved" to "SetEndUser's save-time failure (#1135 D2): authoring, never the runtime",
            "pipeline.validation.schema_version_unsupported" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "template.validation.schema_version_unsupported" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "visualization.validation.body_invalid" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "endpoint.path_invalid" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
        )

    private val classHeader = Regex("""\bclass\s+(\w+)\b""")
    private val participantTypes =
        Regex("""\b(OncePerRequestFilter|GenericFilterBean|HandlerInterceptor|AuthenticationEntryPoint|AccessDeniedHandler|Filter)\b""")
    private val advice =
        Regex("""@(?:[\w.]+\.)?(?:Rest)?ControllerAdvice\b[^\n]*\n(?:\s*@[^\n]*\n)*\s*(?:(?:open|internal|private) )*class\s+(\w+)""")

    private fun discoveredParticipants(): Map<String, File> =
        listOf("auth", "web", "mcp-server")
            .flatMap { File(root, "modules/$it/src/main/kotlin").walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .flatMap { file ->
                val text = ProducerCodeScan.code(file)
                val bySupertype = classHeader.findAll(text).filter { participantTypes.containsMatchIn(supertypes(text, it.range.last + 1)) }
                (bySupertype.map { it.groupValues[1] } + advice.findAll(text).map { it.groupValues[1] }).map { it to file }.toList()
            }.toMap()

    /** The supertype list after a class name: past a balanced constructor parameter list, from `:` to `{` or the line's end. */
    @Suppress("CyclomaticComplexMethod") // one character scanner — its branches are Kotlin's bracket and string grammar
    private fun supertypes(
        text: String,
        from: Int,
    ): String {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        if (i < text.length && text[i] == '(') {
            var depth = 0
            do {
                if (text[i] == '(') {
                    depth++
                } else if (text[i] == ')') {
                    depth--
                }
                i++
            } while (i < text.length && depth > 0)
        }
        while (i < text.length && text[i] == ' ') i++
        if (i >= text.length || text[i] != ':') return ""
        val end = text.indexOfAny(charArrayOf('{', '\n'), i + 1).let { if (it < 0) text.length else it }
        val next = text.indexOf('\n', end).let { if (it < 0) text.length else it }
        return text.substring(i + 1, if (text.substring(i + 1, end).isBlank()) next else end)
    }

    @Test
    fun `the filter-to-handler inventory is complete`() {
        val discovered = discoveredParticipants()
        discovered.keys shouldHaveAtLeastSize onPath.size + offPath.size // non-vacuity: the discovery saw the chain
        val unclassified = discovered.keys - onPath.keys - offPath.keys
        withClue(
            "a filter/interceptor/entry point/advice joined the chain unclassified: $unclassified",
        ) { unclassified shouldBe emptySet() }
        val stale = (onPath.keys + offPath.keys) - discovered.keys
        withClue("classified participants no source declares any more: $stale") { stale shouldBe emptySet() }
        withClue("on AND off the path: ${onPath.keys intersect offPath.keys}") { (onPath.keys intersect offPath.keys) shouldBe emptySet() }
    }

    /** What one walk found: the producer files, the files it passed through, the unclassified ones met, every name it met. */
    private data class Trace(
        val producers: List<File>,
        val passedThrough: List<File>,
        val unclassified: Map<String, String>,
        val met: Set<String>,
    )

    /**
     * The trace: roots, then every collaborator their files name. A name that raises codes is
     * traced (scanned and walked further) or not traced (the walk stops) by its entry; one that
     * raises nothing is walked THROUGH to whatever it names, unless [stopped] stops it. A
     * code-raising name with no entry is recorded with the file it was reached from and its codes.
     */
    private fun trace(): Trace {
        val participants = discoveredParticipants()
        val roots =
            onPath.keys.map { participants.getValue(it) } +
                handlerDirectories.flatMap { File(root, it).walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
        val producers = roots.toMutableList()
        val passedThrough = mutableListOf<File>()
        val queue = roots.toMutableList()
        val seen = (roots.map { it.nameWithoutExtension } + ProducerCodeScan.CATALOGS.map { File(it).nameWithoutExtension }).toMutableSet()
        val met = mutableSetOf<String>()
        val unclassified = linkedMapOf<String, String>()
        var i = 0
        while (i < queue.size) {
            val from = queue[i++]
            for (name in scan.referencedSources(from).sorted()) {
                if (!seen.add(name)) continue
                met += name
                val files = scan.sourcesByName.getValue(name)
                val candidates = files.filter { scan.codesOf(it).isNotEmpty() }
                when {
                    // a named stop: not traced, off the path, or stopped on purpose — the walk ends here
                    name in notTraced || name in offPath || name in stopped -> {}

                    candidates.isEmpty() -> {
                        passedThrough += files
                        queue += files
                    }

                    name in traced -> {
                        producers += candidates
                        queue += candidates
                    }

                    else -> {
                        val codes = candidates.flatMap { scan.codesOf(it).keys }.toSortedSet()
                        unclassified[name] = "reached from ${from.nameWithoutExtension}, raises $codes"
                    }
                }
            }
        }
        return Trace(producers, passedThrough, unclassified, met)
    }

    @Test
    fun `Provider declares its own Authority and the sole Authority file contains only unrelated Pages ports`() {
        val declaration = Regex("""\b(?:class|interface|object)\s+Authority\b""")
        val ports = File(root, "modules/pages/src/main/kotlin/co/datapipelines/pages/Authority.kt")
        scan.sourcesByName["Authority"] shouldBe listOf(ports)
        declaration.containsMatchIn(ProducerCodeScan.code(ports)) shouldBe false
        val provider = File(root, "modules/dependency-contract/src/main/kotlin/co/datapipelines/dependencies/Provider.kt")
        declaration.containsMatchIn(ProducerCodeScan.code(provider)) shouldBe true
    }

    @Test
    fun `every collaborator the producers reach is classified`() {
        val walk = trace()
        withClue("collaborators that raise codes with no traced/not-traced entry (name -> where from, its codes): ${walk.unclassified}") {
            walk.unclassified shouldBe emptyMap()
        }
        val reached = walk.producers.map { it.nameWithoutExtension }.toSet()
        val staleTraced = traced.keys - reached
        withClue("traced collaborators the walk no longer reaches: $staleTraced") { staleTraced shouldBe emptySet() }
        val staleNotTraced = notTraced.keys - walk.met
        withClue("not-traced collaborators the walk no longer reaches: $staleNotTraced") { staleNotTraced shouldBe emptySet() }
        val staleStopped = stopped.keys - walk.met
        withClue("stop-list entries the walk no longer reaches: $staleStopped") { staleStopped shouldBe emptySet() }
        val raising = stopped.keys.filter { name -> scan.sourcesByName.getValue(name).any { scan.codesOf(it).isNotEmpty() } }
        withClue("stop-list entries that raise codes — classify them traced or not traced instead: $raising") {
            raising shouldBe emptyList()
        }
        withClue(
            "on more than one list: ${(traced.keys intersect notTraced.keys) + ((traced.keys + notTraced.keys) intersect stopped.keys)}",
        ) {
            ((traced.keys intersect notTraced.keys) + ((traced.keys + notTraced.keys) intersect stopped.keys)) shouldBe emptySet()
        }
        withClue("helper or catalog references that resolve to nothing: ${scan.unresolved}") { scan.unresolved shouldBe emptyList() }
    }

    @Test
    fun `every code the producers raise has a row or a reason`() {
        val computed = sortedMapOf<String, MutableSet<String>>()
        val walk = trace()
        val literals = mutableSetOf<String>()
        for (file in walk.producers) {
            scan.codesOf(file).forEach { (code, via) -> computed.getOrPut(code) { sortedSetOf() } += via }
            // every dotted literal of a producer is a code unless it is a named non-code (r3)
            scan.literalsOf(file).forEach { literal ->
                literals += literal
                if (literal !in notCodes) computed.getOrPut(literal) { sortedSetOf() } += "${file.nameWithoutExtension}: literal"
            }
        }
        computed.keys shouldHaveAtLeastSize COMPUTED_FLOOR // non-vacuity: the scan saw the real producers
        val rowCodes = codeColumnCodes()
        for ((code, via) in computed) {
            val reason = producerCannotReach.entries.firstOrNull { (k, _) -> if (k.endsWith(".")) code.startsWith(k) else code == k }
            when {
                code in rowCodes -> {
                    withClue("$code has a row AND a cannot-reach reason — stale entry") { reason shouldBe null }
                }

                else -> {
                    withClue("$code (raised by $via) has no row in the reference and no cannot-reach reason") {
                        (reason != null) shouldBe
                            true
                    }
                }
            }
        }
        val stale = producerCannotReach.keys.filter { k -> computed.keys.none { if (k.endsWith(".")) it.startsWith(k) else it == k } }
        withClue("cannot-reach entries no producer raises any more: $stale") { stale shouldBe emptyList() }
        val staleNotCodes = notCodes.keys - literals
        withClue("not-a-code entries no producer file carries any more: $staleNotCodes") { staleNotCodes shouldBe emptySet() }
        val codedNotCodes = notCodes.keys intersect computed.keys
        withClue("named non-codes that a producer also raises as a code: $codedNotCodes") { codedNotCodes shouldBe emptySet() }
        val documented = computed.keys.count { it in rowCodes }
        println(
            "[dashboards-errors scan] ${walk.producers.size} producer files, ${walk.passedThrough.size} files passed through, " +
                "${computed.size} codes computed: $documented with a row, ${computed.size - documented} cannot reach " +
                "(${producerCannotReach.size} reasons); ${notCodes.size} literals that are not codes; " +
                "${notTraced.size} not traced, ${traced.size} traced, ${stopped.size} stopped",
        )
    }

    /**
     * #1135 r3 F7 — the inline-errors table, backward: the closed codes the inline producers write into `state.errors`
     * (the evaluator, the selector runner and the selector's row reader, read from their own call sites as the route
     * producers are) each name a row of that table — the codes that share the fallback sentence included. A code the
     * evaluator raises for the whole request is not inline; it carries its reason here and its row in the HTTP tables.
     */
    @Test
    fun `every closed code the inline producers raise is a row of the inline-errors table`() {
        val raised =
            INLINE_PRODUCERS.associateWith { name ->
                scan.sourcesByName
                    .getValue(name)
                    .flatMap { scan.codesOf(it).keys }
                    .toSortedSet()
            }
        val all = raised.values.flatten().toSortedSet()
        all shouldHaveAtLeastSize INLINE_PRODUCER_FLOOR // non-vacuity: the scan read the real producers
        val inline = codeColumnCodes(listOf("Inline errors"))
        val undocumented = raised.mapValues { (_, codes) -> codes - inline - WHOLE_REQUEST.keys }.filterValues { it.isNotEmpty() }
        withClue("closed inline codes with no row in the inline-errors table (producer -> codes): $undocumented") {
            undocumented shouldBe emptyMap()
        }
        val staleWhole = WHOLE_REQUEST.keys - all
        withClue("whole-request entries no inline producer raises any more: $staleWhole") { staleWhole shouldBe emptySet() }
        val wholeAlsoInline = WHOLE_REQUEST.keys intersect inline
        withClue("whole-request codes that also have an inline row: $wholeAlsoInline") { wholeAlsoInline shouldBe emptySet() }
        println(
            "[dashboards-errors inline scan] ${all.size} codes from ${INLINE_PRODUCERS.size} producers; ${inline.size} inline rows' codes",
        )
    }

    /**
     * #1135 r4 F7 — the codes an inline producer FORWARDS: a failure built from another value's `code`
     * (`SelectorRun.Failed(e.code, …)`) carries whatever that value's producers chose, which no constant at the call site
     * names. Every such forwarding path is found in the producers' own source and must be classified: TRACED to the type
     * whose constructions choose the code (its constructor's default and every explicit code passed where it is built,
     * each needing a row of the inline-errors table), INLINE when the value is another inline producer's (scanned above),
     * or OPEN with the reason no finite set exists. A new forwarding path, or a type no classification names, is red.
     */
    @Test
    fun `every code an inline producer forwards is traced to its producers and named by the inline-errors table`() {
        val paths =
            INLINE_PRODUCERS
                .flatMap { name ->
                    scan.sourcesByName.getValue(name).flatMap { file ->
                        val text = ProducerCodeScan.code(file)
                        FORWARD.findAll(text).map { m -> "$name: ${receiverType(text, m.groupValues[1], m.range.first)}" }.toList()
                    }
                }.toSortedSet()
        paths shouldHaveAtLeastSize FORWARD_FLOOR // non-vacuity: the producers do forward codes
        val unclassified = paths - FORWARDS.keys
        withClue("forwarding paths with no classification (producer: receiver type): $unclassified") { unclassified shouldBe emptySet() }
        val stale = FORWARDS.keys - paths
        withClue("classified forwarding paths no producer has any more: $stale") { stale shouldBe emptySet() }
        val traced =
            FORWARDS
                .filterValues { it.startsWith(TRACED) }
                .mapValues { (_, how) -> forwardedCodes(how.removePrefix(TRACED)) }
        traced.forEach { (path, codes) -> withClue("$path traced no code") { codes shouldHaveAtLeastSize 2 } }
        val inline = codeColumnCodes(listOf("Inline errors"))
        val undocumented = traced.mapValues { (_, codes) -> codes - inline }.filterValues { it.isNotEmpty() }
        withClue("forwarded closed codes with no row in the inline-errors table (path -> codes): $undocumented") {
            undocumented shouldBe emptyMap()
        }
        println("[dashboards-errors forward scan] ${paths.size} forwarding paths; traced ${traced.mapValues { it.value.sorted() }}")
    }

    /** The declared type of [receiver] at [at]: the nearest earlier `catch (receiver: T)`, `receiver: T` or `is T ->` smart cast. */
    private fun receiverType(
        text: String,
        receiver: String,
        at: Int,
    ): String {
        val before = text.substring(0, at)
        val declared =
            Regex("""\b${Regex.escape(receiver)}\s*:\s*([A-Z][\w.]*)""")
                .findAll(before)
                .lastOrNull()
                ?.groupValues
                ?.get(1)
        val smartCast = Regex("""\bis\s+([A-Z][\w.]*)\s*->""").findAll(before).lastOrNull()
        val castAfterDeclaration = smartCast != null && (declared == null || smartCast.groupValues[1].startsWith(declared))
        return (if (castAfterDeclaration) smartCast.groupValues[1] else declared)?.substringAfterLast('.') ?: "?"
    }

    /**
     * The codes the constructions of [type] choose: its primary constructor's `code` default, and every code constant
     * passed where it is built in any module's main source.
     */
    private fun forwardedCodes(type: String): Set<String> {
        val sources = scan.sourcesByName.values.flatten()
        val codes = mutableSetOf<String>()
        sources.forEach { file ->
            val text = ProducerCodeScan.code(file)
            Regex("""\bclass\s+${Regex.escape(type)}\s*\(([^{]*?)\)\s*:""", RegexOption.DOT_MATCHES_ALL).find(text)?.let { m ->
                Regex("""\bcode\s*:\s*String\s*=\s*([\w.]+)""").find(m.groupValues[1])?.let { d ->
                    codes +=
                        requireNotNull(scan.resolveRef(d.groupValues[1])) { "$type's default code ${d.groupValues[1]} resolves to nothing" }
                }
            }
            Regex("""\b${Regex.escape(type)}\(([^\n]*)""").findAll(text).forEach { call ->
                Regex("""\b[A-Z][A-Za-z0-9]*(?:\.[A-Z][A-Za-z0-9_]*)*\.[A-Z][A-Z0-9_]+\b""")
                    .findAll(call.groupValues[1])
                    .mapNotNull { scan.resolveRef(it.value) }
                    .forEach { codes += it }
            }
        }
        return codes
    }

    @Test
    fun `every code in the HTTP and stream tables is catalogued`() {
        val codes = codeColumnCodes(sections = HTTP_AND_STREAM_SECTIONS)
        codes shouldHaveAtLeastSize TABLE_CODE_FLOOR
        val unknown = codes - scan.catalogValues
        withClue("table rows name codes no catalog defines (a typo): $unknown") { unknown shouldBe emptySet() }
    }

    /**
     * A sentence the stream table declares not provoked never reaches the wire the walk reads, so
     * the walk cannot compare it (r3). Its fixed text is held against the source that writes the
     * stream's reason messages instead: a reworded sentence, in the reference or in the engine,
     * fails here. Each `<placeholder>` part is free; every fixed piece must occur in the source.
     */
    @Test
    fun `every sentence the stream table declares not provoked is one the engine writes`() {
        val cells = cellsUnder(STREAM_SENTENCE_COLUMN)
        withClue("the stream table's '$STREAM_SENTENCE_COLUMN' column was not found") { cells shouldHaveAtLeastSize 1 }
        val engine = File(root, REFRESH_ENGINE).readText()
        val declared = cells.flatMap { cell -> DECLARED_QUOTE.findAll(cell).map { it.groupValues[1] } }
        println("[dashboards-errors declared sentences] ${declared.size} held against $REFRESH_ENGINE")
        val unsent = declared.filter { text -> text.split(PLACEHOLDER).any { it.isNotEmpty() && it !in engine } }
        withClue("declared sentences $REFRESH_ENGINE does not write: $unsent") { unsent shouldBe emptyList() }
    }

    /**
     * The 500 row is declared not provoked (an unexpected fault has no request that stages it), so the walk never
     * compares its two sentences (r4). They are held here against the one function that sends that answer,
     * `ApiExceptionHandler.onUnexpected`, read from its signature to its closing brace: the `message =` and the
     * `userMessage =` it passes must be string literals, and each equals the row's quotation, as whole strings. Scoped
     * to that function on purpose: the same words stand in a KDoc of the same file, in the catalog and in the UI
     * handler, none of which builds this answer.
     */
    @Test
    fun `the 500 row's two sentences are the ones ApiExceptionHandler onUnexpected sends`() {
        val rows = tableRows(USER_MESSAGE_COLUMN).filter { it.cells[STATUS_COLUMN] == "500" }
        withClue("rows with status 500 in a table with a '$USER_MESSAGE_COLUMN' column: ${rows.map { it.line }}, expected exactly one") {
            rows.size shouldBe 1
        }
        val row = rows.single()
        val body =
            functionBody(File(root, API_EXCEPTION_HANDLER).readText(), UNEXPECTED_HANDLER)
                ?: fail("$API_EXCEPTION_HANDLER: no single function '$UNEXPECTED_HANDLER' found — nothing to hold the 500 row against")
        val pairs = mapOf(MESSAGE_COLUMN to "message", USER_MESSAGE_COLUMN to "userMessage")
        val drift =
            pairs.mapNotNull { (column, argument) ->
                val quoted = quotation(row, column)
                val sent = literalArgument(body, argument)
                "line ${row.line} (the 500 row), '$column' \"$quoted\" versus $UNEXPECTED_HANDLER's $argument = \"$sent\""
                    .takeIf { quoted != sent }
            }
        println("[dashboards-errors 500 row] message and user_message held against ApiExceptionHandler.$UNEXPECTED_HANDLER")
        withClue("the 500 row's sentences differ from what the handler sends:\n${drift.joinToString("\n")}") { drift shouldBe emptyList() }
    }

    /**
     * #1237 — the 503 `auth.authorization_unavailable` row is declared not provoked (the walk shares one database with
     * every other suite, and the answer needs that database unreachable), so the walk never compares its two sentences.
     * They are held here against the one class that carries them, `AuthorizationUnavailableException`, read from its
     * `class` keyword to the end of its super-constructor call: the row's `message` and `user_message` quotations must
     * each equal one whole string literal of that span. The class passes both positionally, so the named-argument
     * reader of the 500 row does not fit.
     */
    @Test
    fun `the 503 authorization_unavailable row's two sentences are the ones its exception carries`() {
        val rows = tableRows(USER_MESSAGE_COLUMN).filter { UNAVAILABLE_CODE in wholeCodes(it.cells["code"].orEmpty()) }
        withClue("rows with code $UNAVAILABLE_CODE in a table with a '$USER_MESSAGE_COLUMN' column: ${rows.map { it.line }}, want one") {
            rows.size shouldBe 1
        }
        val row = rows.single()
        val span =
            superCallSpan(File(root, AUTH_ERRORS).readText(), UNAVAILABLE_CLASS)
                ?: fail("$AUTH_ERRORS: no single class '$UNAVAILABLE_CLASS' found — nothing to hold the 503 row against")
        val literals = STRING_LITERAL.findAll(span).map { it.groupValues[1] }.toList()
        withClue("$UNAVAILABLE_CLASS's declaration holds no string literal: ${span.take(EXCERPT)}") { literals shouldHaveAtLeastSize 1 }
        val drift =
            listOf(MESSAGE_COLUMN, USER_MESSAGE_COLUMN).mapNotNull { column ->
                val quoted = quotation(row, column)
                "line ${row.line} (the 503 row), '$column' \"$quoted\" is no whole literal of $UNAVAILABLE_CLASS: $literals"
                    .takeIf { quoted !in literals }
            }
        println("[dashboards-errors 503 row] message and user_message held against $UNAVAILABLE_CLASS")
        withClue("the 503 row's sentences differ from what the exception carries:\n${drift.joinToString("\n")}") {
            drift shouldBe emptyList()
        }
    }

    /** One data row of a table: its line in the reference and its cells by header. */
    private data class TableRow(
        val line: Int,
        val cells: Map<String, String>,
    )

    /** The data rows of every table whose header has a column [header]. */
    private fun tableRows(header: String): List<TableRow> {
        var headers: List<String>? = null
        val out = mutableListOf<TableRow>()
        reference.lines().forEachIndexed { i, line ->
            if (!line.startsWith("|")) {
                headers = null
                return@forEachIndexed
            }
            val cells = Regex("(?<!\\\\)\\|").split(line.trim().removePrefix("|").removeSuffix("|")).map { it.trim() }
            val names = headers
            when {
                names == null -> {
                    headers = cells
                }

                cells.all { it.matches(Regex("-+")) } -> {}

                header in names -> {
                    out += TableRow(i + 1, names.zip(cells).toMap())
                }
            }
        }
        return out
    }

    /** The one double-quoted quotation of [row]'s [column] cell; none or several fails, naming the cell. */
    private fun quotation(
        row: TableRow,
        column: String,
    ): String {
        val cell = row.cells[column] ?: fail("line ${row.line}: no '$column' cell")
        val quotes = Regex("\"([^\"]*)\"").findAll(cell).map { it.groupValues[1] }.toList()
        if (quotes.size != 1) fail("line ${row.line}: the '$column' cell holds ${quotes.size} quotations, expected one: $cell")
        return quotes.single()
    }

    /**
     * The text of the one function [name] in [source], from `fun name(` to the brace that closes its body (braces
     * inside string literals skipped); null when the function is absent or declared more than once.
     */
    private fun functionBody(
        source: String,
        name: String,
    ): String? {
        val start =
            Regex("\\bfun\\s+$name\\(")
                .findAll(source)
                .singleOrNull()
                ?.range
                ?.first ?: return null
        val open = source.indexOf('{', closingOf(source, source.indexOf('(', start), '(', ')'))
        return if (open < 0) null else source.substring(start, closingOf(source, open, '{', '}') + 1)
    }

    /**
     * The declaration of the one class [name] in [source], from `class name(` through the closing parenthesis of the
     * super-constructor call after its primary constructor; null when the class is absent, declared more than once, or
     * calls no super constructor.
     */
    private fun superCallSpan(
        source: String,
        name: String,
    ): String? {
        val start =
            Regex("\\bclass\\s+$name\\(")
                .findAll(source)
                .singleOrNull()
                ?.range
                ?.first ?: return null
        val afterConstructor = closingOf(source, source.indexOf('(', start), '(', ')') + 1
        val superCall = Regex("^\\s*:\\s*[\\w.]+\\(").find(source.substring(afterConstructor)) ?: return null
        val open = afterConstructor + superCall.range.last
        return source.substring(start, closingOf(source, open, '(', ')') + 1)
    }

    /** The index of the character that closes the [open] character at [at], skipping string literals. */
    private fun closingOf(
        source: String,
        at: Int,
        open: Char,
        close: Char,
    ): Int {
        var depth = 0
        var i = at
        while (i < source.length) {
            when (source[i]) {
                '"' -> i = endOfString(source, i)
                open -> depth++
                close -> if (--depth == 0) return i
            }
            i++
        }
        fail("an unclosed '$open' at $at")
    }

    private fun endOfString(
        source: String,
        at: Int,
    ): Int {
        var i = at + 1
        while (i < source.length && source[i] != '"') i += if (source[i] == '\\') 2 else 1
        return i
    }

    /** The string literal passed as `[argument] =` inside [body] — exactly one such argument, and a plain literal. */
    private fun literalArgument(
        body: String,
        argument: String,
    ): String {
        val at = Regex("\\b$argument\\s*=(?!=)").findAll(body).toList()
        if (at.size != 1) fail("$UNEXPECTED_HANDLER passes '$argument =' ${at.size} times, expected once")
        val after = body.substring(at.single().range.last + 1)
        val literal =
            Regex("^\\s*\"((?:\\\\.|[^\"\\\\])*)\"\\s*[,)]").find(after)
                ?: fail("$UNEXPECTED_HANDLER's '$argument =' is not a string literal (moved to a constant?): ${after.take(EXCERPT)}")
        val text = literal.groupValues[1]
        if ('$' in text) fail("$UNEXPECTED_HANDLER's '$argument =' is a string template, not a fixed sentence: $text")
        return text
    }

    /** The data cells of every table column headed [header]. */
    private fun cellsUnder(header: String): List<String> {
        var column: Int? = null
        var inTable = false
        val out = mutableListOf<String>()
        for (line in reference.lines()) {
            if (!line.startsWith("|")) {
                inTable = false
                continue
            }
            val cells = Regex("(?<!\\\\)\\|").split(line.trim().removePrefix("|").removeSuffix("|")).map { it.trim() }
            when {
                !inTable -> {
                    inTable = true
                    column = cells.indexOf(header).takeIf { it >= 0 }
                }

                cells.all { it.matches(Regex("-+")) } -> {}

                else -> {
                    column?.takeIf { it < cells.size }?.let { out += cells[it] }
                }
            }
        }
        return out
    }

    /**
     * THE row reader (r3): a code has a row only when it stands, as a whole backticked code, in a
     * CODE COLUMN of a table of the page — the column headed `code` (the two HTTP tables, the
     * client's table, the relay's table) or `codes it can carry` (the stream table). A mention in
     * any other cell, or in prose, is not a row. Optionally only the tables under some sections.
     */
    private fun codeColumnCodes(sections: List<String>? = null): Set<String> {
        var section = ""
        var columns: List<Int>? = null
        val out = mutableSetOf<String>()
        for (line in reference.lines()) {
            if (line.startsWith("## ")) section = line.removePrefix("## ")
            if (!line.startsWith("|")) {
                columns = null
                continue
            }
            val cells = Regex("(?<!\\\\)\\|").split(line.trim().removePrefix("|").removeSuffix("|")).map { it.trim() }
            when {
                columns == null -> {
                    columns = cells.indices.filter { cells[it] in CODE_COLUMNS }
                }

                // the separator row under the header carries no code
                cells.all { it.matches(Regex("-+")) } -> {}

                sections == null || sections.any { section.startsWith(it) } -> {
                    columns.filter { it < cells.size }.forEach { out += wholeCodes(cells[it]) }
                }
            }
        }
        return out
    }

    /** The backticked tokens of one cell that are whole codes (a `reason: …` or a `<…>` part is not). */
    private fun wholeCodes(cell: String): List<String> =
        Regex("`([^`]+)`")
            .findAll(cell)
            .map { it.groupValues[1] }
            .filter { CODE.matches(it) }
            .toList()

    private companion object {
        /** #1135 r3 F7: the files whose codes land in a parameter's `state.errors`. */
        val INLINE_PRODUCERS = listOf("ParameterEvaluator", "SelectorRunner", "SelectorRows")

        /** The evaluator's whole-request codes: refusals of the request, not a parameter's inline error. */
        val WHOLE_REQUEST =
            mapOf(
                "parameter.evaluate.timeout" to "the evaluation's deadline ends the whole request (the HTTP table's row)",
                "parameter.evaluate.response_too_large" to "an answer over its cap refuses the whole request (the HTTP table's row)",
            )

        const val INLINE_PRODUCER_FLOOR = 12

        /** A failure built from another value's code, as its first argument: `Failed(e.code, …)`. */
        val FORWARD = Regex("""\(\s*([a-z]\w*)\.code\s*[,)]""")

        const val FORWARD_FLOOR = 3
        const val TRACED = "traced:"

        /**
         * #1135 r4 F7 — every forwarding path of the inline producers (producer: the receiver's type), classified: `traced:T`
         * follows the constructions of `T`; anything else is the reason the path is not traced here.
         */
        val FORWARDS =
            mapOf(
                "SelectorRunner: TemplateRenderException" to "${TRACED}TemplateRenderException",
                "SelectorRunner: DatapipelinesException" to
                    "OPEN — the selector lease's refusal inside a metadata transaction (a defect in the caller) carries the " +
                    "platform exception's code; any code a future lease refusal chooses lands on the inline table's last row",
                "SelectorRunner: Failed" to "INLINE — the runner's own failure, re-wrapped for the save-time probe",
                "ParameterEvaluator: Failed" to
                    "INLINE — the selector runner's own failure, whose codes the runner's scan above already names",
                "ParameterEvaluator: DatapipelinesException" to
                    "MCP test only — captured selector admission checks for a matching and currently eligible pin",
            )

        const val DELEGATED_EXECUTION =
            "the delegated execution: RecordingSourceStarter catches every DatapipelinesException and carries its code " +
                "as source_failed's OPEN code (the stream table names the execution, node, staging and validation families)"
        const val AUDIT_EVENT = "an audit event name written to the audit sink, never an answer's code"
        const val METRIC = "a Micrometer meter name, never an answer's code"
        const val COMPUTED_FLOOR = 45
        const val TABLE_CODE_FLOOR = 30
        val HTTP_AND_STREAM_SECTIONS = listOf("Before the stream", "Per route", "Inside the stream")
        val CODE_COLUMNS = setOf("code", "codes it can carry")
        const val STREAM_SENTENCE_COLUMN = "fixed reason message"
        const val STATUS_COLUMN = "status"
        const val MESSAGE_COLUMN = "message (as sent)"
        const val USER_MESSAGE_COLUMN = "user_message (as sent)"
        const val API_EXCEPTION_HANDLER = "modules/web/src/main/kotlin/co/datapipelines/web/api/ApiExceptionHandler.kt"
        const val UNEXPECTED_HANDLER = "onUnexpected"
        const val AUTH_ERRORS = "modules/auth/src/main/kotlin/co/datapipelines/auth/AuthErrors.kt"
        const val UNAVAILABLE_CLASS = "AuthorizationUnavailableException"
        const val UNAVAILABLE_CODE = "auth.authorization_unavailable"
        val STRING_LITERAL = Regex("\"((?:\\\\.|[^\"\\\\])*)\"")
        const val EXCERPT = 160
        const val REFRESH_ENGINE = "modules/application/src/main/kotlin/co/datapipelines/application/dashboards/RefreshEngine.kt"
        val DECLARED_QUOTE = Regex("\"([^\"]+)\"\\s*\\(not provoked:")
        val PLACEHOLDER = Regex("<[A-Za-z_]+>")
        val CODE = Regex("[a-z0-9_]+(?:\\.[a-z0-9_]+)+")
    }
}
