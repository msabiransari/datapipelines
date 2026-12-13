package co.datapipelines.auth

/**
 * One row of the `permitAll` allowlist: the path pattern, the sentence that says why it
 * is public, and the round that added it.
 *
 * The [reason] is not decoration. It is the field that makes an allowlist reviewable —
 * "why is this public?" is the only question worth asking about an entry, and an entry
 * that cannot answer it in a sentence is an entry nobody decided on. `docs/auth.md` §8.3
 * is generated from these three fields and drift-tested against them
 * (`PublicPathsTest`), so the doc cannot fall behind the code the way it had by 096
 * (9 documented patterns against 22 in code).
 */
data class PublicPath(
    val pattern: String,
    val reason: String,
    val since: String,
)

/**
 * The `permitAll` allowlist (auth.md §8.3) as data, so it can be TESTED — the 096 §A fix
 * for review finding F1.
 *
 * Until 096 this list was an inline `requestMatchers(...)` argument inside
 * [SecurityConfig]. Nothing asserted its contents, nothing asserted that a reason
 * existed, and nothing walked the application's request mappings against it — so a
 * controller mapped under one of the globs (the `site`, `docs`, `compare`, `login` and
 * `oauth2` patterns — written without their leading slash because a slash-star sequence
 * opens a NESTED block comment in Kotlin) would have shipped **public** with every test
 * green. The house rule this restores is `rules/04-configuration.md`'s PUBLIC_ENDPOINTS principle:
 * every endpoint is authenticated by default, the exceptions live in ONE named
 * allowlist, and each exception carries a comment explaining why.
 *
 * Three guards hang off this object, and each fails on a different mistake:
 *  1. `PublicPathsTest` freezes [ENTRIES]'s patterns as a written-out list, so ADDING a
 *     pattern is a visible diff in a test rather than one more line in a 30-line argument.
 *  2. The same test parses auth.md §8.3 and demands pattern-for-pattern, reason-for-reason
 *     equality — the doc is generated from here, and drift fails the build either way.
 *  3. `PublicRouteWalkerTest` (in `web`) walks every request mapping the module registers
 *     against these patterns and freezes the resulting PUBLIC handler set by name. A new
 *     controller that lands under a public glob fails that test, naming itself.
 *
 * The dispatcher-type permit (ASYNC/ERROR) is NOT here: it is not a path allowlist but a
 * statement about re-dispatches of an already-authorized request, and it keeps its own
 * KDoc at the call site in [SecurityConfig].
 */
object PublicPaths {
    /**
     * Every publicly reachable path pattern, in the order [SecurityConfig] declares them
     * and auth.md §8.3 renders them: the marketing site, the SEO cluster, the packaged
     * docs and skill, the crawler files, the probes, the login/OIDC surface, and the
     * static assets.
     */
    val ENTRIES: List<PublicPath> =
        listOf(
            // 033: the marketing site owns `/` (owner decision 2026-08-31) — public by
            // design; the signed-in dashboard moved to /dashboard. Constant content only
            // (Decision 4): no DB access, defended by cache headers — NO rate limiter
            // (033/D1). The login limiter keys on the CLIENT address since R8/T46
            // ([ClientAddressResolver] + `datapipelines.auth.trusted-proxies`), so pointing
            // it at `/` is now possible; the no-limiter decision stands on its own grounds
            // (immutable content, shared-cache TTL).
            PublicPath(
                "/",
                "The marketing home page: constant content, no datastore, no principal — public by design (033/D4).",
                "033",
            ),
            PublicPath(
                "/site/**",
                "The marketing site's own css/js/img assets; the design system it references rides /vendor/** below.",
                "033",
            ),
            // 073: the site's intent-cluster pages — one route per thing a searcher types.
            // Same shape as `/` and public for the same reason: GET-only, constant content,
            // the only live fact is the compile-time MCP tool count, and no request on them
            // touches a datastore or a principal. Enumerated rather than globbed, so a
            // future route under one of these prefixes cannot become public by accident.
            PublicPath(
                "/mcp-server-for-sql-databases",
                "Intent-cluster page: GET-only constant content whose only live fact is the compile-time MCP tool count.",
                "073",
            ),
            PublicPath(
                "/mcp-server/*",
                "Per-engine intent-cluster pages, one segment deep and enumerated by the page registry, not globbed open.",
                "073",
            ),
            PublicPath(
                "/add-mcp-server-to-claude-code",
                "Intent-cluster page: GET-only constant content, no datastore and no principal on the request.",
                "073",
            ),
            PublicPath(
                "/ai-data-pipeline",
                "Intent-cluster page: GET-only constant content, no datastore and no principal on the request.",
                "073",
            ),
            PublicPath(
                "/text-to-sql-agent",
                "Intent-cluster page: GET-only constant content, no datastore and no principal on the request.",
                "073",
            ),
            PublicPath(
                "/compare/*",
                "The comparison pages (airflow, dbt): GET-only constant content, one segment deep, no datastore.",
                "073",
            ),
            PublicPath(
                "/federated-query",
                "Intent-cluster page: GET-only constant content, no datastore and no principal on the request.",
                "073",
            ),
            // 089: the dp-lake product page — same shape and same reasoning as the 073
            // cluster pages above.
            PublicPath(
                "/dp-lake",
                "The dp-lake product page: same shape and same reasoning as the 073 intent-cluster pages.",
                "089",
            ),
            // Site v2 (2026-09-09): the intent pages — FAQ, roadmap, security, the published-API
            // page, the tool list, the Tableau hub and its how-to. Same shape, same reasoning.
            PublicPath("/faq", "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.", "site-v2"),
            PublicPath(
                "/roadmap",
                "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.",
                "site-v2",
            ),
            PublicPath(
                "/security",
                "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.",
                "site-v2",
            ),
            PublicPath(
                "/published-api",
                "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.",
                "site-v2",
            ),
            PublicPath(
                "/mcp-tools",
                "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.",
                "site-v2",
            ),
            PublicPath(
                "/tableau",
                "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.",
                "site-v2",
            ),
            PublicPath(
                "/tableau/*",
                "Site v2 intent pages under the Tableau hub: GET-only constant content, no datastore and no principal on the request.",
                "site-v2",
            ),
            // 111: the persona pages — one glob for the family, same shape and reasoning as
            // the rows above. The pages under it are enumerated by the page registry.
            PublicPath("/for/*", "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.", "111"),
            // 115: the engineering page the buyer-facing home page moved its vocabulary to.
            // Same shape and reasoning as every row above.
            PublicPath(
                "/how-it-works",
                "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.",
                "115",
            ),
            // 116: the demo-data page. Its one input beyond the shared chrome is the
            // SiteDemoData model — the vendored manifests parsed once at startup — so the
            // content is constant per deployment, exactly like the compile-time tool count.
            PublicPath(
                "/demo-data",
                "Demo-data page: GET-only, renders the vendored manifests parsed at startup; no datastore, no principal.",
                "116",
            ),
            // 119: the pricing page — "free and open source", stated where buyers look for it.
            PublicPath(
                "/pricing",
                "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.",
                "119",
            ),
            // 855: the services page — the owner's professional help, same constant-content shape.
            PublicPath(
                "/services",
                "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.",
                "855",
            ),
            // 119: the learned semantic layer page — the category term, answered honestly.
            PublicPath(
                "/semantic-layer",
                "Site v2 intent page: GET-only constant content, no datastore and no principal on the request.",
                "119",
            ),
            // 145: the website transition's two hub pages — the use-cases hub and the
            // generated directory. Same shape and reasoning as every row above; /explore's
            // one input beyond the registry is the packaged docs catalog /sitemap.xml reads.
            PublicPath(
                "/use-cases",
                "Site v3 hub page: GET-only constant content, no datastore and no principal on the request.",
                "145",
            ),
            PublicPath(
                "/explore",
                "Site v3 directory, generated from the page registry and the packaged docs catalog; no datastore, no principal.",
                "145",
            ),
            // 699: the three capability pages: scheduling, dashboards and parameter sets, described.
            // Exact paths, never a glob: the application's own /schedules, /dashboards and
            // /parameter-sets pages stay behind a session.
            PublicPath(
                "/pipeline-scheduling",
                "Site capability page: GET-only constant content, no datastore and no principal on the request.",
                "699",
            ),
            PublicPath(
                "/sql-dashboards",
                "Site capability page: GET-only constant content, no datastore and no principal on the request.",
                "699",
            ),
            PublicPath(
                "/reusable-parameter-sets",
                "Site capability page: GET-only constant content, no datastore and no principal on the request.",
                "699",
            ),
            // 073: the in-product spec set, public. The viewer renders the Markdown packaged
            // in the jar — DocsCatalog's only collaborator is a ClassLoader, the controller
            // reads no principal and no workspace, and no route here reaches a datastore.
            // The identical content is already public in the AGPL repository on GitHub, so
            // this exposes nothing new; it moves ~25 pages of long-tail documentation from
            // GitHub's index to ours. Anonymous requests get the public chrome, signed-in
            // ones keep the app chrome (DocsController).
            PublicPath(
                "/docs",
                "The in-product spec index: packaged Markdown, no principal, no datastore, already public in the AGPL repo.",
                "073",
            ),
            PublicPath(
                "/docs/*",
                "One packaged spec per slug, rendered from the jar or raw at its .md twin (173); the same text is public on GitHub.",
                "073",
            ),
            // 095: the agent manual, raw. `/skill.md` and `/skill/<name>.md` serve the
            // document set rendered at boot (DocRenderer) from the resources packaged in
            // this jar — SkillController reads no principal, resolves no workspace and
            // touches no datastore. It is the MANUAL: a key would mean an agent cannot
            // learn to use its key correctly until after it has one. This is the delivery
            // for clients that speak no MCP — one curl and the agent has the manual for
            // the version this deployment actually runs.
            PublicPath(
                "/skill.md",
                "The agent manual's core, raw: it is the MANUAL, so requiring a key would gate learning how to use the key.",
                "095",
            ),
            PublicPath(
                "/skill/*",
                "The manual's guides and references, rendered at boot from resources packaged in this jar.",
                "095",
            ),
            // 073: crawler infrastructure. robots.txt is a static file; sitemap.xml is
            // generated from the page registry and the packaged doc slugs — both are, by
            // definition, documents that must be readable without a login.
            PublicPath(
                "/robots.txt",
                "Crawler infrastructure: a document that is meaningless unless it is readable without a login.",
                "073",
            ),
            PublicPath(
                "/sitemap.xml",
                "Generated from the page registry and packaged doc slugs; a sitemap behind auth indexes nothing.",
                "073",
            ),
            // 173: the agent-facing index (llmstxt.org). Generated from the same two
            // registries as the sitemap, by the same kind of controller — no datastore, no
            // principal — and, like the sitemap, meaningless unless readable without a login.
            PublicPath(
                "/llms.txt",
                "The llms.txt index, generated from the page registry and the docs catalog; an agent index behind auth indexes nothing.",
                "173",
            ),
            PublicPath(
                "/llms-full.txt",
                "The full llms.txt: every packaged doc's Markdown, already public at its own .md route and on GitHub.",
                "173",
            ),
            PublicPath(
                "/health",
                "Liveness probe for orchestrators, which present no credential; flattened UP/DOWN plus version only.",
                "P3d",
            ),
            PublicPath(
                "/ready",
                "Readiness probe for orchestrators, which present no credential; flattened UP/DOWN plus version only.",
                "P3d",
            ),
            PublicPath(
                "/info",
                "Build info (version, build time, commit) — the deployment's own identity, no principal data.",
                "P3d",
            ),
            PublicPath(
                "/login",
                "The login page and the local password POST: the surface a caller uses BEFORE it has a credential.",
                "P3d",
            ),
            PublicPath(
                "/login/**",
                "Login error redirects and the OIDC callback subtree, reached before any session exists.",
                "P3d",
            ),
            PublicPath(
                "/oauth2/**",
                "The OIDC authorization redirect and callback endpoints, by definition pre-authentication.",
                "P3d",
            ),
            PublicPath(
                "/vendor/**",
                "Vendored static assets (design system, fonts, icons, Alpine, Cytoscape, htmx) served to the login page too.",
                "P3d",
            ),
            PublicPath(
                "/css/**",
                "The application stylesheets, which the unauthenticated login and error pages already render.",
                "P3d",
            ),
            PublicPath(
                "/js/**",
                "The application scripts, which the unauthenticated login and error pages already render.",
                "P3d",
            ),
            PublicPath(
                "/favicon.ico",
                "The site icon, requested by the browser on the login page before any credential exists.",
                "P3d",
            ),
            // #860: the chart document v1 schemas, `ChartSchemaController` serving the validator's own classpath
            // resources by an allowlist of file names (any other name is the 404 envelope). Public for the reason
            // the skill pair is: an agent or a host checks its document against the contract BEFORE it saves one.
            PublicPath(
                "/schemas/**",
                "The chart contract agents and hosts validate against, like /skill.md: the packaged v1 JSON Schemas, " +
                    "no principal, no datastore.",
                "860",
            ),
            // P8: Boot's BasicErrorController with the shipped defaults — no stack trace, no
            // exception message, so the body is {timestamp,status,error,path}. It must be
            // reachable anonymously or an unauthenticated error becomes a redirect loop
            // through /login. The dispatcherType ERROR permit above covers the container's
            // own error dispatch; this covers a direct GET.
            PublicPath(
                "/error",
                "Boot's default error page with no stack trace or message; an anonymous error must not loop through login.",
                "P8",
            ),
            // 353: the first two CAPABILITY-authenticated routes (the implementation spec's §11.2, the owner's
            // ruling (b)). An agent's browser holds no key — an `mcp` key reaches no MVC route — so each of these
            // is reachable without a session and authenticates by ONE capability, re-checked by its handler
            // against the run and the starter's current authority; neither carries @RequiredScope, neither reads
            // a cookie, and every capability failure is the same 404. Enumerated to the segment, never globbed open.
            PublicPath(
                "/visualizations/*/preview",
                "The visualization test preview: its ONLY credential is the ?session= preview token, checked by " +
                    "VisualizationTestCapabilities.preview; no session cookie, no other route.",
                "353",
            ),
            PublicPath(
                "/api/v1/visualizations/*/tests/sessions/*/screenshot",
                "The test screenshot upload: its ONLY credential is the single-use DP-Upload-Token, checked by " +
                    "VisualizationTestCapabilities.authorizeUpload; no cookie is read.",
                "353",
            ),
            // #1237: exact pre-session MFA protocol routes (dp-auth §4, §8). Each admits only its bound
            // server-side pre-session or step-up transaction and the exact HTTP methods in PROTOCOL_PATH_METHODS;
            // `/auth/mfa/replace` stays outside this list and behind `@RequiredScope(Permission.AUTH_FACTOR_OWN)`.
            PublicPath(
                "/auth/mfa/password",
                "Pre-session forced password change (GET, POST): bound LOGIN_PASSWORD transaction before MFA; " +
                    "never issues dp_session.",
                "1237",
            ),
            PublicPath(
                "/auth/mfa/challenge",
                "Pre-session and bound step-up TOTP verification (GET, POST): active server-side challenge " +
                    "transaction; CSRF and same-origin on POST.",
                "1237",
            ),
            PublicPath(
                "/auth/mfa/enroll",
                "Pre-session TOTP enrollment (GET blank form, POST stage=start/verify): bound LOGIN_ENROLL " +
                    "transaction and single-use authorization.",
                "1237",
            ),
            PublicPath(
                "/auth/mfa/cancel",
                "Pre-session cancellation (POST only): consumes the bound transaction, clears its cookie and " +
                    "returns to /login; CSRF and same-origin.",
                "1237",
            ),
        )

    /** The patterns alone, in declaration order — what [SecurityConfig] feeds `requestMatchers`. */
    val PATTERNS: List<String> = ENTRIES.map { it.pattern }

    /**
     * Exact HTTP method allowlist for protocol paths that are public only on specific verbs (#1237).
     * Both [SecurityConfig] and [ScopeInterceptor] consult this map so any other HTTP method on these
     * paths stays governed / denied.
     */
    val PROTOCOL_PATH_METHODS: Map<String, Set<String>> =
        mapOf(
            "/auth/mfa/password" to setOf("GET", "POST"),
            "/auth/mfa/challenge" to setOf("GET", "POST"),
            "/auth/mfa/enroll" to setOf("GET", "POST"),
            "/auth/mfa/cancel" to setOf("POST"),
        )
}
