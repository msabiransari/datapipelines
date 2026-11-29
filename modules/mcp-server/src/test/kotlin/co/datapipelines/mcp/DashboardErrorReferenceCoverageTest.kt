package co.datapipelines.mcp

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
        for (code in constants) {
            val cannotReach =
                catalogCannotReach.entries.firstOrNull { code.startsWith(it.key) } != null ||
                    code in saveTimeDocument
            when {
                code in reference -> {
                    withClue("$code is documented AND cannot-reach — the prefix list is stale, narrow it") {
                        cannotReach shouldBe false
                    }
                }

                else -> {
                    withClue("$code is neither documented in the reference nor on a cannot-reach list") {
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
        for (code in literals.sorted()) {
            if (code in clientCannotReach) {
                withClue("$code is documented in the reference AND on the client cannot-reach list — stale") {
                    (code in reference) shouldBe false
                }
                continue
            }
            withClue("the client bundle surfaces $code but the reference documents it nowhere") {
                reference shouldContain code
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
        for (code in literals.sorted()) {
            withClue("the relay answers $code but the reference documents it nowhere") {
                reference shouldContain code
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
            "PromotionServerKeyFilter" to "only the promotion prefix (isPromotionRoute)",
            "McpAuthFilter" to "only the MCP servlet — another surface",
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
     * derived: a reachable producer cannot join the path silently.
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
        )

    private val notTraced: Map<String, String> =
        mapOf(
            "ApiErrorCatalog" to "the status and person's-text dictionary — a lookup, never a thrower",
            "ApiErrors" to "the helper object — each CALLED function is resolved at its call site instead",
            "ArtifactHttp" to "the artifact helper — each CALLED ArtifactFamily function is resolved at its call site instead",
            "PipelineRepository" to "the resolver reads a source by name; null becomes dependency_missing (traced); it throws on writes",
            "PipelineService" to "findExecutable returns null, which becomes dependency_missing (traced); it throws on other verbs",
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
            "VisualizationService" to "the resolver reads pinned versions; its throwing verbs author",
            "ParameterSetRepository" to "the resolver reads the pinned set; its throwing verbs author",
            "TemplateEvaluateService" to
                "the transform stage: WebDashboardTransformer catches every code it throws and carries it as the " +
                "stream's visualization_status reason — an open set the stream table names as the script's own",
            "ReadOnlyPipelineRule" to "returns a verdict; RecordingSourceStarter turns it into source_not_read_only (traced)",
            "LifecycleVerbs" to "DashboardAuditEvents reads its audit event-name table; no refusal",
            "SelectorRows" to "an evaluation's per-parameter state: what it raises lands in state.errors of the 200 answer",
            "ExpressionParser" to "parses a RELEASED set's expressions, validated at save; per-parameter state otherwise",
            "RecordedEvaluation" to "the evaluation's history record — bookkeeping, not an answer",
        )

    /**
     * Codes the traced producers name that cannot reach a caller of the four routes, each with the
     * reason (an entry ending in "." is a prefix). An entry that becomes documented, or that no
     * producer names any more, fails as stale.
     */
    private val producerCannotReach: Map<String, String> =
        mapOf(
            "auth.role_required" to
                "every member role and the dashboard key role hold dashboard.execute; ApiKeyService raises it only when minting",
            "auth.key_issuer_role_lost" to "the issuer's role would have to lack dashboard.execute, which every member role holds",
            "auth.permission.undeclared" to "the four routes declare @RequiredScope (ScopeMatrixSpecDriftTest holds it)",
            "auth.key_name_taken" to "ApiKeyService's minting verb; these routes only validate a key",
            "workspace.membership_required" to
                "AuthenticatedPrincipal.requireWorkspace — ScopeInterceptor refuses a principal with no workspace " +
                "first (workspace.not_found, documented), before any handler asks",
            "visualization.test.screenshot_too_large" to "RequestBodyCapFilter's screenshot upload cap — that route only",
            "dashboard.binding.path_invalid" to "DashboardKeyService's binding verb — key creation, not these routes",
            "datasource.validation.properties_invalid" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "parameter.validation.body_invalid" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "pipeline.validation.schema_version_unsupported" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "template.validation.schema_version_unsupported" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "visualization.validation.body_invalid" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "endpoint.path_invalid" to "ApiExceptionHandler.malformedBodyCodeFor — another route prefix",
            "parameter.evaluate.constraint_violation" to PER_PARAMETER,
            "parameter.evaluate.invalid_value_type" to PER_PARAMETER,
            "parameter.evaluate.required_missing" to PER_PARAMETER,
            "parameter.evaluate.selectors_saturated" to PER_PARAMETER,
            "parameter.evaluate.too_many_values" to PER_PARAMETER,
            "pipeline.execution.datasource_unreachable" to PER_PARAMETER,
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

    /** The trace: roots, then every classified-traced collaborator reachable from them; the unclassified ones it met. */
    private fun trace(): Pair<List<File>, Map<String, String>> {
        val participants = discoveredParticipants()
        val roots =
            onPath.keys.map { participants.getValue(it) } +
                handlerDirectories.flatMap { File(root, it).walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
        val files = roots.toMutableList()
        val seen = (files.map { it.nameWithoutExtension } + ProducerCodeScan.CATALOGS.map { File(it).nameWithoutExtension }).toMutableSet()
        val unclassified = linkedMapOf<String, String>()
        var i = 0
        while (i < files.size) {
            val from = files[i++]
            for (name in scan.referencedSources(from).sorted()) {
                if (!seen.add(name)) continue
                val candidates = scan.sourcesByName.getValue(name).filter { scan.codesOf(it).isNotEmpty() }
                when {
                    candidates.isEmpty() || name in notTraced || name in offPath -> Unit
                    name in traced -> files += candidates
                    else -> unclassified[name] = from.nameWithoutExtension
                }
            }
        }
        return files to unclassified
    }

    @Test
    fun `every collaborator the producers reach is classified`() {
        val (files, unclassified) = trace()
        withClue("collaborators that raise codes, reached from (value), with no traced/not-traced entry: $unclassified") {
            unclassified shouldBe emptyMap()
        }
        val reached = files.map { it.nameWithoutExtension }.toSet()
        val staleTraced = traced.keys - reached
        withClue("traced collaborators the walk no longer reaches: $staleTraced") { staleTraced shouldBe emptySet() }
        withClue("helper or catalog references that resolve to nothing: ${scan.unresolved}") { scan.unresolved shouldBe emptyList() }
    }

    @Test
    fun `every code the producers raise has a row or a reason`() {
        val computed = sortedMapOf<String, MutableSet<String>>()
        val producers = trace().first
        for (file in producers) scan.codesOf(file).forEach { (code, via) -> computed.getOrPut(code) { sortedSetOf() } += via }
        computed.keys shouldHaveAtLeastSize COMPUTED_FLOOR // non-vacuity: the scan saw the real producers
        val rowCodes = tableRowCodes()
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
        val documented = computed.keys.count { it in rowCodes }
        println(
            "[dashboards-errors scan] ${producers.size} producer files, ${computed.size} codes computed: " +
                "$documented with a row, ${computed.size - documented} cannot reach (${producerCannotReach.size} reasons)",
        )
    }

    @Test
    fun `every code in the HTTP and stream tables is catalogued`() {
        val codes = tableRowCodes(sections = HTTP_AND_STREAM_SECTIONS)
        codes shouldHaveAtLeastSize TABLE_CODE_FLOOR
        val unknown = codes - scan.catalogValues
        withClue("table rows name codes no catalog defines (a typo): $unknown") { unknown shouldBe emptySet() }
    }

    /** Backticked dotted codes on TABLE ROW lines (prose mentions do not count), optionally only under some sections. */
    private fun tableRowCodes(sections: List<String>? = null): Set<String> {
        var section = ""
        val out = mutableSetOf<String>()
        for (line in reference.lines()) {
            if (line.startsWith("## ")) section = line.removePrefix("## ")
            if (!line.startsWith("|") || (sections != null && sections.none { section.startsWith(it) })) continue
            Regex("`([a-z0-9_]+(?:\\.[a-z0-9_]+)+)`").findAll(line).forEach { out += it.groupValues[1] }
        }
        return out
    }

    private companion object {
        const val PER_PARAMETER =
            "a per-parameter error inside the 200 parameters answer's state.errors (the note under the per-route table)"
        const val COMPUTED_FLOOR = 45
        const val TABLE_CODE_FLOOR = 30
        val HTTP_AND_STREAM_SECTIONS = listOf("Before the stream", "Per route", "Inside the stream")
    }
}
