package co.datapipelines.browser

import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.ElementHandle
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.options.AriaRole
import com.microsoft.playwright.options.ColorScheme
import com.microsoft.playwright.options.ReducedMotion
import com.microsoft.playwright.options.ScreenshotScale
import com.microsoft.playwright.options.WaitForSelectorState
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/**
 * `./gradlew siteShots` — the marketing site's screenshots, produced by a SCRIPT (070 §C).
 *
 * ## Why this exists rather than ten hand-taken PNGs
 *
 * The editor's layout moves (059 reshaped the graph into cards; 065 re-homes the dock and
 * inspector). Every time it moves, every shot on the marketing page becomes a picture of a
 * product that no longer exists — and the page's own rule is that nothing a reader could
 * mistake for a screenshot may be illustrated or retouched. So the deliverable is the
 * command, not the images: re-run this after a UI round and the page catches up.
 *
 * ## What it drives, and why not the golden-path harness's own app
 *
 * [BrowserSuite] boots the application against throwaway containers with NO sample data. A
 * screenshot of an empty workspace is a mockup with extra steps, so this driver points at a
 * REAL demo deployment — the one `./app.sh --start --demo nyc` produces — and photographs
 * exactly what an engineer evaluating the product sees. It shares that suite's browser
 * discipline (chromium, headless, fixed viewport, no timing sleeps: every wait is a
 * selector or a response) and none of its container plumbing.
 *
 * ```bash
 * ./app.sh --start --demo nyc,trade,lake            # the deployment being photographed
 * ./gradlew siteShots -PshotsUrl=http://localhost:8080 \
 *                     -PshotsEmail=you@example.com -PshotsPassword=... \
 *                     -PshotsHeroOut=../datapipelines-orchestration/handbacks/093-shots
 *
 * ./gradlew siteShots … -PshotsOnly=workspaces,release-step   # only these captures
 * ```
 *
 * `-PshotsOnly` (169) runs a SUBSET of the `site` list — a round that re-took two shots
 * against a fresh throwaway stack should not overwrite the other PNGs with pixels from a
 * different deployment than the one the page already shows. Names are the capture methods'
 * file stems, comma-separated; blank or absent means every capture.
 *
 * The `lake` family is not optional for the `site` set since 093: the hero photographs the
 * four-engine showcase pipeline, whose rideshare node reads Parquet on S3 through the `LAKE`
 * dialect, and the dp-lake datasource shot photographs that datasource's registry.
 * `-PshotsHeroOut` is optional and produces the two hero copies the poster and the OG image
 * want; without it the hero is captured once, into the page's own image directory.
 *
 * The account must have signed in once already (logins land in the shipped `demo`
 * workspace, which is what carries the seeded examples — auth.md §4.2 step 4) and must not
 * still owe a forced password change.
 *
 * ## Determinism
 *
 * Fixed 1440x900 viewport at scale 1, `prefers-reduced-motion`, an injected stylesheet that
 * zeroes every animation, transition and caret, `document.fonts.ready` awaited before every
 * capture, and clock-bearing regions blanked ([BLANK_CLOCKS]) — because a relative timestamp
 * ("2 minutes ago") re-renders differently on every run and would make each re-run a diff.
 * Run it twice and the PNGs are byte-identical; that property is the point, and the round
 * that added this task proved it rather than asserting it.
 *
 * ## The `app` set (076 §E)
 *
 * `-PshotsSet=app` skips the marketing list and instead photographs every top-level screen
 * at BOTH 1440x900 and 2560x1440, in light AND dark — the dark pass driven through the
 * settings theme select (the control a user has), never an emulation, and the account put
 * back on light on every exit of the dark pass ([Shots.withTheme], #546) — a later `site` run
 * would heal a stray dark preference anyway ([Shots.ensureLightTheme]). One Playwright
 * video of a full boosted-navigation click-through is recorded alongside
 * (app/boost-navigation.webm), from its own context so the still-shot contexts stay clean.
 * Everything lands in an `app/` subfolder of the same output directory.
 *
 * The shot list follows the menu (#602). Since #556/#579–#585 a family's rail item links
 * its OVERVIEW, so each of the eight families is photographed twice — the overview the
 * menu leads to (`app/overview-<family>-<W>x<H>-<theme>.png`) and the flat catalog behind
 * its View all (`app/<family>-<W>x<H>-<theme>.png`, where the catalog route still exists;
 * every route in the table answered 200 on a `--demo nyc` instance when the table was
 * written, 2026-10-25). Rows in rail order:
 *
 * | section (rail order) | overview shot         | catalog shot    |
 * |----------------------|-----------------------|-----------------|
 * | /dashboard           | —                     | dashboard       |
 * | /pipelines           | overview-pipelines    | pipelines       |
 * | /templates           | overview-templates    | templates       |
 * | /datasources         | overview-datasources  | datasources     |
 * | /dashboards          | overview-dashboards   | dashboards      |
 * | /visualizations      | overview-visualizations | visualizations |
 * | /parameter-sets      | overview-parameter-sets | parameter-sets |
 * | /pages               | —                     | — (walked only) |
 * | /executions          | —                     | executions      |
 * | /schedules           | overview-schedules    | schedules       |
 * | /api-console         | overview-api-console  | api-console     |
 * | /promotion           | —                     | promotion       |
 * | /workspaces          | —                     | workspaces      |
 * | /admin               | —                     | admin-users     |
 * | /docs                | —                     | docs            |
 * | (off-rail)           | —                     | settings        |
 *
 * The direct screens (dashboard, executions, promotion, workspaces, admin users, docs)
 * keep one shot each, and settings — off-rail since 079 §B, an avatar-menu item — is
 * photographed but has no rail link to click. The click-through itself walks the rail by
 * `data-nav-section` in the order of `AppNav.ITEMS` (modules/web, …/web/ui/AppNav.kt) and
 * waits on each anchor's own `href`, so a menu re-route cannot strand it (#602); the order
 * is held in [APP_SHOT_SECTIONS] and pinned against `AppNav.ITEMS` by `SiteShotsRailOrderTest`
 * (#721) — see that table's KDoc.
 *
 * ## The `home` set (175, #175)
 *
 * `-PshotsSet=home` photographs the home page's seven capability figures — `home-connect`,
 * `home-agent-builds`, `home-no-warehouse`, `home-run-result`, `home-serve-api`,
 * `home-workspaces` and `home-review-release` — as `home-*.png` in the SAME output directory,
 * at the 1440x900 viewport with `deviceScaleFactor = 2` (2880x1800 PNGs, so the figures stay
 * sharp at the full content width). `-PshotsTheme=dark|light` (default `light`, so the `site`
 * list is unchanged) drives the account's theme through the settings select the way the `app`
 * set does, asserts the resolved theme before the first capture, and puts the account back on
 * the theme it had when the run started — the preference write and its restore are both
 * printed. The set never executes a pipeline, publishes an endpoint, mints a key, probes a
 * datasource or creates a workspace: six of the seven captures run against the LIVE
 * deployment, which is read-only for this driver, and every non-GET request the page makes is
 * logged (`WRITE <method> <url>`) so the run can be audited against that promise. The seventh,
 * `home-review-release`, seeds its draft and is therefore aimed at a throwaway lane instance
 * (`-PshotsOnly=review-release`), never at prod. `-PshotsPipeline` names the pipeline the two
 * editor captures photograph and `-PshotsInspectNode` the cross-engine join node
 * `home-no-warehouse` opens — both are read from the target's own explorer, never guessed.
 *
 * ## The `tutorial` set (174, #174)
 *
 * `-PshotsSet=tutorial` photographs the three screens the `/how-it-works` tutorial steps
 * embed and no other set covers: `tutorial-login` (the sign-in screen, the one ANONYMOUS
 * shot — captured before sign-in), `tutorial-release` (the release dialog — [releaseStep]'s
 * seeding, so a lane instance, never prod) and `tutorial-endpoint-key` (an API key — the
 * `endpoint` kind on the wire — associated with the demo path on the `/api-keys` page, whose
 * associations cell is the bound path; the page and its mint moved there in 179). The
 * mechanics are the `home` set's — [HOME_SCALE], `-PshotsTheme`, the write audit — but the
 * set is NOT read-only: the key and the endpoint are its subject, so lane instances only.
 */
object SiteShotsMain {
    private const val VIEWPORT_W = 1440
    private const val VIEWPORT_H = 900

    /**
     * The pipeline photographed for the graph, inspector and failure shots — the DEFAULT; the
     * run's `-PshotsPipeline=<name>` overrides it (#166), so a deployment carrying a richer
     * pipeline than the seeded examples can be photographed without editing this file.
     */
    private const val DEFAULT_SHOWCASE = "nyc/mobility/weather_sensitivity_by_borough"

    /**
     * The HERO pipeline (093 §B). The four-engine 089 showcase is the product's thesis in one
     * frame: yellow-taxi trips from Postgres, rideshare zone-days from Parquet on S3 (dialect
     * `LAKE`, read in place), the borough lookup from SQLite, the day's rainfall from MySQL, a
     * CALCULATOR deriving the window length, and one staging join over all of it. It needs
     * `--demo nyc,lake` (its lake node needs S3 egress); the driver fails loudly rather than
     * photographing a lesser pipeline in its place, because "several nodes, more than one
     * engine, a staging join" is what the shot is FOR.
     */
    private const val DEFAULT_HERO_PIPELINE = "nyc/mobility/taxi_vs_rideshare"

    /** [DEFAULT_SHOWCASE] unless the run names another pipeline (`-PshotsPipeline`). */
    private val showcase: String by lazy { prop("shots.pipeline", DEFAULT_SHOWCASE) }

    /** [DEFAULT_HERO_PIPELINE] unless the run names another (`-PshotsHeroPipeline`). */
    private val heroPipeline: String by lazy { prop("shots.heroPipeline", DEFAULT_HERO_PIPELINE) }

    /**
     * The node the inspector shot opens (`-PshotsInspectNode=<node id>`); blank = the first
     * node of the accessible list, which is the first card. Opened through the list (#166),
     * not the card's hover button: on an 18-node graph the fit zooms the cards down until
     * the 24 px expand affordance no longer lays out, and the list is the keyboard route the
     * product guarantees regardless of zoom (a11y.js, 031).
     */
    private val inspectNode: String by lazy { prop("shots.inspectNode", "") }

    /**
     * `-PshotsOnly=<name[,name…]>` (169): when set, [Shots.captureAll] runs only the named
     * captures. The shot list photographs a whole deployment; a round that re-took two
     * shots on its own throwaway stack must not quietly replace the other PNGs, which
     * picture a DIFFERENT deployment (different workspace, different run times).
     */
    private val shotFilter: Set<String> by lazy {
        prop("shots.only", "")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    /** The hero's viewport: taller than the shot list's 1440x900, so the dock fits under the graph. */
    private const val HERO_W = 1440
    private const val HERO_H = 1000

    /** The poster copy: 1200 CSS px at deviceScaleFactor 2 — 2400 device px wide, same aspect. */
    private const val POSTER_W = 1200
    private const val POSTER_H = 833
    private const val POSTER_SCALE = 2.0

    /** The OG copy: a 1200x630 VIEWPORT, so the crop is the browser's, never a resample. */
    private const val OG_W = 1200
    private const val OG_H = 630

    /** The LAKE datasource the `lake` demo family registers, and its dp-catalog namespace root. */
    private const val LAKE_DATASOURCE = "sample-lake"
    private const val LAKE_NAMESPACE_ROOT = "nyc"

    /** Which partial URL a lake-tables expansion fetches (datasources/detail.html). */
    private const val LAKE_PARTIAL = "/lake-tables"

    /**
     * The endpoint the driver publishes so the API section's inventory card has a row and the
     * `endpoint`-kind key has something to bind to. Both are demo state, produced by the
     * script — an empty card and an unbound key would photograph a surface nobody has used.
     * Three segments since 172's path grammar (`/api/<category>/<version>/<path>`,
     * rest-api.md §19.1): the pre-172 two-segment form is refused `400 endpoint.path_invalid`.
     */
    private const val DEMO_ENDPOINT_PATH = "/nyc/v1/revenue-by-borough"
    private const val DEMO_ENDPOINT_PIPELINE = "nyc/mobility/revenue_by_borough"

    /** A library template lives here; this one is PINNED by four pipelines, which is what used-by shows. */
    private const val SHARED_TEMPLATE = "nyc/reference/sample_zones.sql"

    /** Created by the driver if absent, so the switcher shot has something to switch between. */
    private const val SECOND_WORKSPACE = "analytics-team"

    /**
     * The release-step shot's own draft (169): a small pipeline the driver seeds so the
     * release dialog photographs with a configured check on it. No seeded demo pipeline
     * carries `checks[]`, and the release workflow's caption is about a checked draft —
     * a dialog reading "No checks on this version." would photograph the absence.
     */
    private const val RELEASE_PIPELINE = "nyc/review/release_gate"

    /** The draft template [RELEASE_PIPELINE]'s node pins — created by the driver if absent. */
    private const val RELEASE_TEMPLATE = "nyc/review/release_gate.sql"

    /** The nyc demo datasource the fixture's node and check both read (bootstrap-datasources-nyc.yml). */
    private const val RELEASE_CHECK_DATASOURCE = "sample-trips"

    /** The two shot sets `-PshotsSet` selects between; `site` is the default. */
    private const val SET_SITE = "site"
    private const val SET_APP = "app"

    /**
     * 175: the home page's capability figures. Their own set because their contract differs
     * from `site`'s in three ways: the captures are DPR-2 (a 1440x900 viewport at
     * deviceScaleFactor 2 → 2880x1800 PNGs), the theme is the run's choice
     * (`-PshotsTheme`, default light) rather than a fixed assertion, and the set is READ-ONLY
     * — six of its seven captures run against the live deployment, so nothing the `site` set
     * seeds (an endpoint, keys, a second workspace, a fresh execution) may happen here. The
     * release-dialog capture keeps its seeding and is aimed at a throwaway lane instance.
     */
    private const val SET_HOME = "home"

    /** 174 (#174): the `/how-it-works` tutorial's captures — see the KDoc section above. */
    private const val SET_TUTORIAL = "tutorial"

    /** The `home` set's device scale factor: 1440x900 CSS → 2880x1800 PNGs. */
    private const val HOME_SCALE = 2.0

    /** The two values `-PshotsTheme` accepts. */
    private const val THEME_LIGHT = "light"
    private const val THEME_DARK = "dark"

    /** The subfolder of the output dir the `app` set lands in. */
    private const val APP_DIR = "app"

    /**
     * One `(section, routes…)` row of the `app` set's shot list — see [APP_SHOT_SECTIONS].
     */
    internal data class AppSectionShots(
        val section: String?,
        val routes: List<String>,
    )

    /**
     * The `app` set's shot list (#602): one row per nav section, in rail order — the order
     * of `AppNav.ITEMS` (modules/web, …/web/ui/AppNav.kt). The table stays a table — it
     * carries each section's ROUTES, which `AppNav` does not know — and `SiteShotsRailOrderTest`
     * (#721) fails the build when its sections differ from `AppNav.ITEMS` in membership or
     * order; `ShellRenderTest` keeps the template's rendered sections honest against `AppNav`.
     *
     * A family row photographs BOTH the overview its rail item links and the flat catalog;
     * every route below answered 200 on a `--demo nyc` instance when the table was written
     * (2026-10-25). `/settings` is off-rail (079 §B, the avatar menu): photographed by the
     * still pass, never clicked.
     */
    internal val APP_SHOT_SECTIONS: List<AppSectionShots> =
        listOf(
            AppSectionShots("/dashboard", listOf("/dashboard")),
            AppSectionShots("/pipelines", listOf("/overview/pipelines", "/pipelines")),
            AppSectionShots("/templates", listOf("/overview/templates", "/templates")),
            AppSectionShots("/datasources", listOf("/overview/datasources", "/datasources")),
            AppSectionShots("/dashboards", listOf("/overview/dashboards", "/dashboards")),
            AppSectionShots("/visualizations", listOf("/overview/visualizations", "/visualizations")),
            AppSectionShots("/parameter-sets", listOf("/overview/parameter-sets", "/parameter-sets")),
            // Pages: the rail link is workspace-scoped (/pages-admin/{workspaceId}/pages), so the walk
            // clicks it by its own href and the still pass, which takes fixed routes, photographs nothing.
            AppSectionShots("/pages", emptyList()),
            AppSectionShots("/executions", listOf("/executions")),
            AppSectionShots("/schedules", listOf("/overview/schedules", "/schedules")),
            AppSectionShots("/api-console", listOf("/overview/api-console", "/api-console")),
            AppSectionShots("/promotion", listOf("/promotion")),
            AppSectionShots("/workspaces", listOf("/workspaces")),
            AppSectionShots("/admin", listOf("/admin/users")),
            AppSectionShots("/docs", listOf("/docs")),
            AppSectionShots(null, listOf("/settings")),
        )

    /** Every screen the `app` set photographs, in table order. */
    private val APP_PAGES: List<String> = APP_SHOT_SECTIONS.flatMap { it.routes }

    /** The rail sections the click-through walks, in rail order — the table's named rows. */
    internal val RAIL_SECTIONS: List<String> = APP_SHOT_SECTIONS.mapNotNull { it.section }

    /**
     * Non-vacuity floor for the recorded walk (#602): a demo admin's rail draws most of the
     * sections (the `th:if` items depend on role), so a run that clicked fewer than this
     * many did not walk the menu — it skipped it.
     */
    internal const val MIN_CLICKED_SECTIONS = 10

    /** The two review widths the `app` set captures every screen at. */
    private val APP_VIEWPORTS = listOf(1440 to 900, 2560 to 1440)

    /** The recorded click-through's frame size. */
    private const val VIDEO_W = 1920
    private const val VIDEO_H = 1080

    private lateinit var baseUrl: String
    private lateinit var outDir: Path

    @JvmStatic
    fun main(args: Array<String>) {
        baseUrl = prop("shots.url", "http://localhost:8080").trimEnd('/')
        val email = prop("shots.email", "")
        val password = prop("shots.password", "")
        outDir = Paths.get(prop("shots.out", "modules/web/src/main/resources/static/site/img"))
        require(email.isNotBlank() && password.isNotBlank()) {
            "siteShots needs an account: -PshotsEmail=… -PshotsPassword=… (see the KDoc)"
        }
        Files.createDirectories(outDir)

        val taken =
            when (prop("shots.set", SET_SITE)) {
                SET_APP -> {
                    val stills = withSignedInPage(email, password) { page -> Shots(page).captureApp() }
                    stills + recordBoostNavigation(email, password)
                }

                SET_HOME -> {
                    val theme = prop("shots.theme", THEME_LIGHT)
                    require(theme == THEME_LIGHT || theme == THEME_DARK) {
                        "-PshotsTheme must be $THEME_LIGHT or $THEME_DARK, got '$theme'"
                    }
                    withBrowser(homeContextOptions()) { page ->
                        // The set's read-only promise, made auditable: every non-GET request
                        // the page makes is printed — against prod the only ones allowed are
                        // the sign-in POST and the theme preference PATCH (both logged too).
                        page.onRequest { request ->
                            if (request.method() != "GET") println("  WRITE ${request.method()} ${request.url()}")
                        }
                        signIn(page, email, password)
                        Shots(page, ScreenshotScale.DEVICE).captureHome(theme)
                    }
                }

                SET_TUTORIAL -> {
                    val theme = prop("shots.theme", THEME_LIGHT)
                    require(theme == THEME_LIGHT || theme == THEME_DARK) {
                        "-PshotsTheme must be $THEME_LIGHT or $THEME_DARK, got '$theme'"
                    }
                    withBrowser(homeContextOptions()) { page ->
                        // The home set's write audit, kept: this set mints a key and publishes
                        // an endpoint on purpose (lane instances only), and the log says so.
                        page.onRequest { request ->
                            if (request.method() != "GET") println("  WRITE ${request.method()} ${request.url()}")
                        }
                        val shots = Shots(page, ScreenshotScale.DEVICE)
                        shots.tutorialLogin() // the one ANONYMOUS shot — before sign-in
                        signIn(page, email, password)
                        shots.captureTutorial(theme)
                    }
                }

                else -> {
                    withSignedInPage(email, password) { page -> Shots(page).captureSite() } +
                        heroExtras(email, password)
                }
            }
        println("siteShots: wrote ${taken.size} artifacts to ${outDir.toAbsolutePath()}")
        taken.forEach { println("  $it") }
    }

    /**
     * Owns the whole browser session — Playwright, the browser, the context — so [main] reads as
     * the six steps it is and each resource still closes in reverse order on any exit path.
     * The theme is the CALLER's business: the `site` list specifies light, heals a stored dark
     * theme to it and asserts it ([Shots.captureSite], #546); the `app` list drives both themes
     * on purpose.
     */
    private fun <T> withSignedInPage(
        email: String,
        password: String,
        block: (Page) -> T,
    ): T =
        withBrowser(contextOptions()) { page ->
            signIn(page, email, password)
            block(page)
        }

    /** Playwright + browser + context over [options], every resource closed in reverse order. */
    private fun <T> withBrowser(
        options: Browser.NewContextOptions,
        block: (Page) -> T,
    ): T =
        Playwright.create().use { playwright ->
            playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true)).use { browser ->
                browser.newContext(options).use { context ->
                    block(context.newPage())
                }
            }
        }

    /**
     * Fixed 1440x900 viewport at scale 1, light, reduced motion — the determinism contract, in one place.
     * `bypassCSP`: the page's `style-src` pins one stylesheet hash (#195), which refuses
     * [settle]'s injected FREEZE_CSS — the driver's own instrument, not page content — so
     * every shot died at the first `addStyleTag` (since d936efc14, 2026-09-21; #534). The
     * photographer's context opts out; the CSP real users receive is unchanged and stays
     * pinned by SecurityHeadersTest.
     */
    private fun contextOptions(): Browser.NewContextOptions =
        Browser
            .NewContextOptions()
            .setViewportSize(VIEWPORT_W, VIEWPORT_H)
            .setDeviceScaleFactor(1.0)
            .setColorScheme(ColorScheme.LIGHT)
            .setReducedMotion(ReducedMotion.REDUCE)
            .setBypassCSP(true)

    /**
     * The `home` set's context: the same contract at [HOME_SCALE], so the figures stay sharp
     * at the full content width (1440x900 CSS → 2880x1800 device px). The colour scheme stays
     * LIGHT emulation even for a dark run — the theme is the APP's own, driven through the
     * settings select the way a user drives it, never a browser emulation.
     */
    private fun homeContextOptions(): Browser.NewContextOptions = contextOptions().setDeviceScaleFactor(HOME_SCALE)

    /**
     * The folders a name sits under, outermost first: `a/b/c.sql` → `a`, `a/b`. Each is one
     * explorer expansion (067: every level is fetched on demand).
     */
    internal fun folderPrefixes(name: String): List<String> =
        name
            .split('/')
            .dropLast(1)
            .runningReduce { prefix, segment -> "$prefix/$segment" }

    private fun prop(
        key: String,
        fallback: String,
    ): String = System.getProperty("dp.$key")?.takeIf { it.isNotBlank() } ?: fallback

    private fun signIn(
        page: Page,
        email: String,
        password: String,
    ) {
        page.navigate("$baseUrl/login")
        page.fill("#login-email", email)
        page.fill("#login-password", password)
        page.click("form button[type=submit]")
        page.waitForURL("**/dashboard")
        // A forced password change would silently redirect every later navigate to the change
        // form and every shot would be that form. Fail loudly instead (auth.md §5A.4).
        check(!page.url().contains("/settings/password")) {
            "the account still owes a forced password change — sign in once by hand first"
        }
    }

    /**
     * The two extra copies of the hero (093 §B) — the poster's and the OG image's — written to
     * `-PshotsHeroOut=<dir>` and skipped entirely when that property is absent, because they do
     * not ship with the app and must not land in `static/site/img`.
     *
     * They are the SAME capture of the SAME screen, differing only in how the browser was asked
     * to paint it. `deviceScaleFactor` is a CONTEXT option in Playwright, not a page one, so the
     * poster copy needs its own browser context — which is the whole reason this is a separate
     * pass rather than three `shoot()` calls inside [Shots]. The OG copy is a 1200x630 VIEWPORT
     * captured at CSS scale: the browser lays the page out into that frame and the shutter takes
     * it whole, so the result is a crop, never a resample of a wider image.
     */
    private fun heroExtras(
        email: String,
        password: String,
    ): List<String> {
        val dir = prop("shots.heroOut", "")
        if (dir.isBlank()) {
            println("  SKIP the hero's poster and OG copies — no -PshotsHeroOut=<dir> given")
            return emptyList()
        }
        val target = Paths.get(dir)
        Files.createDirectories(target)
        val written = mutableListOf<String>()

        // Poster: 1200 CSS px at scale 2 = 2400 device px wide, captured at DEVICE scale.
        withBrowser(
            contextOptions()
                .setViewportSize(POSTER_W, POSTER_H)
                .setDeviceScaleFactor(POSTER_SCALE),
        ) { page ->
            signIn(page, email, password)
            val shots = Shots(page)
            if (!shots.heroScreen("editor-hero-2400.png")) return@withBrowser
            shots.settle()
            page.screenshot(
                Page
                    .ScreenshotOptions()
                    .setPath(target.resolve("editor-hero-2400.png"))
                    .setClip(0.0, 0.0, POSTER_W.toDouble(), POSTER_H.toDouble())
                    .setAnimations(com.microsoft.playwright.options.ScreenshotAnimations.DISABLED)
                    .setScale(com.microsoft.playwright.options.ScreenshotScale.DEVICE),
            )
            written += target.resolve("editor-hero-2400.png").toString()
        }

        // OG: the browser lays the page out into 1200x630 and the shutter takes that frame.
        withBrowser(contextOptions().setViewportSize(OG_W, OG_H)) { page ->
            signIn(page, email, password)
            val shots = Shots(page)
            if (!shots.heroScreen("editor-hero-1200x630.png")) return@withBrowser
            shots.settle()
            page.screenshot(
                Page
                    .ScreenshotOptions()
                    .setPath(target.resolve("editor-hero-1200x630.png"))
                    .setClip(0.0, 0.0, OG_W.toDouble(), OG_H.toDouble())
                    .setAnimations(com.microsoft.playwright.options.ScreenshotAnimations.DISABLED)
                    .setScale(com.microsoft.playwright.options.ScreenshotScale.CSS),
            )
            written += target.resolve("editor-hero-1200x630.png").toString()
        }
        return written
    }

    /**
     * One click-through step (#602): click the rail link whose `data-nav-section` is
     * [section] and wait for the URL THAT ANCHOR LINKS — read from the DOM before the
     * click, so the wait can never name a URL the menu does not link, however the routes
     * move (#556, #579–#585). The comparison is on the path with any `#fragment` stripped
     * (the Admin members link carries one). Returns false — printing, never hanging —
     * when this account's rail draws no such link (the `th:if` items).
     */
    private fun clickNavSection(
        page: Page,
        section: String,
    ): Boolean {
        val links = page.locator(".app-nav-link[data-nav-section='$section']")
        if (links.count() == 0) {
            println("  SKIP $section (not in this account's rail)")
            return false
        }
        val link = links.first()
        val href =
            requireNotNull(link.getAttribute("href")) {
                "the $section rail link renders without an href — the walk has nothing to wait on"
            }
        val destinationPath = URI(page.url()).resolve(href).path
        link.click()
        page.waitForURL({ url -> URI(url).path == destinationPath })
        page.waitForLoadState(com.microsoft.playwright.options.LoadState.NETWORKIDLE)
        return true
    }

    /**
     * One boosted-navigation pass, recorded (076 §E): the point of the video is that the nav
     * NEVER re-renders across the click-through — hx-boost swaps only #app-main, so per click
     * the waits are the URL change and network idle, never a fixed sleep. Its own context, so
     * the recording options stay off the still-shot contexts. Playwright finalises the .webm
     * on context.close(); it is then renamed to the stable path the evidence pack expects.
     */
    private fun recordBoostNavigation(
        email: String,
        password: String,
    ): List<String> {
        val videoDir = outDir.resolve(APP_DIR).resolve("video")
        Files.createDirectories(videoDir)
        val options =
            contextOptions()
                .setViewportSize(VIDEO_W, VIDEO_H)
                .setRecordVideoDir(videoDir)
                .setRecordVideoSize(VIDEO_W, VIDEO_H)
        // Playwright finalises the .webm on context.close(); it is renamed below.
        withBrowser(options) { page ->
            signIn(page, email, password)

            // #602: the walk follows the menu AS IT IS — every section in rail order,
            // clicked by data-nav-section, waited on that anchor's own destination.
            // /settings is still a screen and is still photographed, but it has no rail
            // link any more — it moved into the avatar menu (079 §B) — so it is not a
            // section here at all. The floor below is the walk's non-vacuity: a run that
            // clicked fewer sections skipped the menu rather than walking it.
            val clicked = mutableListOf<String>()
            RAIL_SECTIONS.forEach { section ->
                if (clickNavSection(page, section)) clicked += section
            }
            println("  walk: clicked ${clicked.size} rail sections (${clicked.joinToString(", ")})")
            check(clicked.size >= MIN_CLICKED_SECTIONS) {
                "the click-through clicked only ${clicked.size} of ${RAIL_SECTIONS.size} rail sections " +
                    "(${clicked.joinToString(", ")}) — the demo admin's rail should draw at least $MIN_CLICKED_SECTIONS"
            }

            // 079 §A/§B: the four interactions the round asks a reviewer to watch, after the
            // section walk. Each waits on the state it produces, never on a clock.
            page.locator("#rail-collapse").click()
            page.locator("html.rail-collapsed").waitFor()
            page.locator("#rail-collapse").click()
            page.locator("html:not(.rail-collapsed)").waitFor()

            page.locator("#app-avatar").click()
            page.locator("#app-user-menu:not([hidden])").waitFor()

            // The theme PATCH answers with an out-of-band swap of #theme-link, so the href
            // CHANGING is the completion signal — a sleep here would film a half-swapped page.
            page.locator("#mode-toggle").click()
            page.waitForFunction(
                "() => document.getElementById('theme-link').getAttribute('href').includes('/themes/dark.css')",
            )
            page.locator("#mode-toggle").click()
            page.waitForFunction(
                "() => document.getElementById('theme-link').getAttribute('href').includes('/themes/light.css')",
            )
            page.keyboard().press("Escape")

            // Three sections in the restored theme, so the film ends where a reader starts
            // — through the same helper, so their waits follow their anchors too (#602).
            listOf("/pipelines", "/api-console", "/executions").forEach { section ->
                clickNavSection(page, section)
            }
        }
        val produced =
            Files.list(videoDir).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".webm") }.findFirst()
            }
        check(produced.isPresent) { "the video context closed but $videoDir holds no .webm" }
        val target = outDir.resolve(APP_DIR).resolve("boost-navigation.webm")
        Files.move(produced.get(), target, StandardCopyOption.REPLACE_EXISTING)
        Files.delete(videoDir)
        return listOf("$APP_DIR/boost-navigation.webm")
    }

    /**
     * Every capture goes through here, so no shot can skip the determinism steps.
     * `LargeClass` is suppressed (the house pattern: PipelineRepository, TemplateRepository):
     * the class is the single shutter the shot list's determinism contract lives behind, and
     * each new capture set (076's app, 175's home, 174's tutorial) lands here by design.
     */
    @Suppress("LargeClass")
    internal class Shots(
        private val page: Page,
        /**
         * The screenshot scale: CSS for the fixed-scale sets, DEVICE for the `home` set —
         * whose context carries [HOME_SCALE], so DEVICE is what makes the PNG 2880x1800
         * instead of a 1440x900 bitmap painted on a denser canvas.
         */
        private val shotScale: ScreenshotScale = ScreenshotScale.CSS,
    ) {
        private val written = mutableListOf<String>()

        /**
         * The `site` set in the order it photographs. One line per capture, in the order the
         * state is produced; the publish-endpoint precondition runs before the two shots that
         * read it. Flat by design — 169's `wanted` gate per line is what detekt's complexity
         * ceiling counts, and the shot list is exactly the table it should stay.
         */
        @Suppress("CyclomaticComplexMethod")
        fun captureAll(): List<String> {
            if (wanted("datasources")) datasources()
            if (wanted("datasource-lake")) datasourceLake()
            if (wanted("template-explorer")) templateExplorer()
            if (wanted("template-used-by")) templateUsedBy()
            // 093: publish the demo endpoint FIRST — the keys shot needs a node to bind an
            // `endpoint`-kind key to, and the API-section shot needs the inventory to have a row.
            if (wanted("keys", "api-console")) publishDemoEndpoint()
            if (wanted("keys")) keys()
            if (wanted("api-console")) apiConsole()
            if (wanted("workspaces")) workspaces()
            if (wanted("editor-hero")) editorHero()
            if (wanted("graph-cards")) editorRunAndGraph()
            if (wanted("node-inspector")) nodeInspector()
            if (wanted("failure-detail")) failureDetail()
            if (wanted("executions")) executions()
            if (wanted("execution-result")) executionResult()
            if (wanted("promotion")) promotion()
            if (wanted("release-step")) releaseStep()
            if (wanted("shell-dark")) shellDark()
            sitePageReview()
            return written
        }

        /** True when [shotFilter] is empty (every capture runs) or names one of [names]. */
        private fun wanted(vararg names: String): Boolean = shotFilter.isEmpty() || names.any { it in shotFilter }

        /**
         * The `app` set (076 §E): every top-level screen at BOTH review widths in BOTH
         * themes. The theme is the account's preference, driven through the settings UI —
         * the control a user has, never a stylesheet hack — and the dark pass runs inside
         * [withTheme], so the account is put back on light on EVERY exit, a failed capture
         * included (#546: a dark pass that threw used to leave the account dark).
         */
        fun captureApp(): List<String> {
            Files.createDirectories(outDir.resolve(APP_DIR))
            setTheme(THEME_LIGHT)
            captureAppPasses(THEME_LIGHT)
            withTheme(THEME_DARK) { captureAppPasses(THEME_DARK) }
            return written
        }

        /**
         * The `site` set (#546): heal the account's theme to light FIRST, then the list. The
         * list is specified as light; a stored dark preference — left by an interrupted dark
         * pass, or set by hand — is the driver's own state to repair, never a reason to refuse.
         */
        fun captureSite(): List<String> {
            ensureLightTheme()
            return captureAll()
        }

        /**
         * Puts the account on light when it is not, printing the write so the run log says
         * what it changed, then asserts the resolved theme on a fresh page. Idempotent: an
         * account already on light issues no preference write (the [setTheme] early return).
         */
        internal fun ensureLightTheme() {
            if (currentTheme() != THEME_LIGHT) {
                println("  theme: the account was on $THEME_DARK — setting $THEME_LIGHT through the settings select")
            }
            setTheme(THEME_LIGHT)
            assertTheme(THEME_LIGHT)
        }

        /**
         * Runs [block] with the account on [theme], restoring [restore] on EVERY exit (#546).
         * The block's own exception stays the primary one; a restore that then fails is
         * attached to it as suppressed, never swallowed. After a block that returned normally,
         * a failed restore is THE error — the account was left on the wrong theme. The first
         * [setTheme] sits inside the guarded region too: a switch that half-happened (the
         * preference written, the stylesheet swap never observed) is restored like any other.
         */
        internal fun <T> withTheme(
            theme: String,
            restore: String = THEME_LIGHT,
            block: () -> T,
        ): T {
            val result =
                try {
                    setTheme(theme)
                    block()
                } catch (primary: Throwable) {
                    try {
                        setTheme(restore)
                    } catch (restoreFailure: Throwable) {
                        primary.addSuppressed(restoreFailure)
                    }
                    throw primary
                }
            setTheme(restore)
            return result
        }

        private fun captureAppPasses(theme: String) {
            APP_VIEWPORTS.forEach { (width, height) ->
                page.setViewportSize(width, height)
                APP_PAGES.forEach { route ->
                    page.navigate("$baseUrl$route")
                    page.waitForLoadState(com.microsoft.playwright.options.LoadState.NETWORKIDLE)
                    shoot("$APP_DIR/${route.substring(1).replace('/', '-')}-${width}x$height-$theme.png")
                }
            }
        }

        /**
         * The `home` set (175, #175) — the seven capability figures of the home page. READ-ONLY
         * by construction: nothing here executes a pipeline, publishes an endpoint, mints a key,
         * probes a datasource or creates a workspace, so six of the seven run against the live
         * deployment; `review-release` keeps [releaseStep]'s seeding and belongs on a throwaway
         * lane instance. The theme is the run's choice ([theme]), driven through the settings
         * select and asserted before the first capture; whatever the account had when the run
         * started is restored in the `finally`, and both writes are printed for the audit log.
         */
        @Suppress("CyclomaticComplexMethod")
        fun captureHome(theme: String): List<String> {
            val previous = currentTheme()
            if (previous != theme) {
                println("  theme: the account was on $previous — setting $theme through the settings select")
                setTheme(theme)
            }
            assertTheme(theme)
            try {
                if (wanted("connect")) homeConnect()
                if (wanted("agent-builds")) homeAgentBuilds()
                if (wanted("no-warehouse")) {
                    require(inspectNode.isNotBlank()) {
                        "home-no-warehouse needs -PshotsInspectNode=<the cross-engine join node> — read it from the target's explorer"
                    }
                    nodeInspector("home-no-warehouse.png")
                }
                if (wanted("run-result")) executionResult("home-run-result.png")
                if (wanted("serve-api")) apiConsole("home-serve-api.png")
                if (wanted("workspaces")) workspaces("home-workspaces.png", mayCreate = false)
                if (wanted("review-release")) releaseStep("home-review-release.png")
            } finally {
                if (currentTheme() != previous) {
                    setTheme(previous)
                    println("  theme: the account is back on $previous")
                }
            }
            return written
        }

        /** 174 (#174): the tutorial's sign-in screen — the one ANONYMOUS capture, before [signIn]. */
        fun tutorialLogin() {
            page.navigate("$baseUrl/login")
            waitFor("#login-email")
            settle()
            shoot("tutorial-login.png")
        }

        /**
         * 174 (#174): the tutorial's captures. The theme contract is [captureHome]'s: driven
         * through the settings select, asserted, restored. NOT read-only — lane instances only.
         */
        fun captureTutorial(theme: String): List<String> {
            val previous = currentTheme()
            if (previous != theme) {
                println("  theme: the account was on $previous — setting $theme through the settings select")
                setTheme(theme)
            }
            assertTheme(theme)
            try {
                if (wanted("release")) releaseStep("tutorial-release.png")
                if (wanted("endpoint-key")) tutorialEndpointKey()
            } finally {
                if (currentTheme() != previous) {
                    setTheme(previous)
                    println("  theme: the account is back on $previous")
                }
            }
            return written
        }

        /** Step 7's capture: the API key on the `/api-keys` page, its associations cell the bound path. */
        private fun tutorialEndpointKey() {
            publishDemoEndpoint()
            page.navigate("$baseUrl/api-keys")
            waitFor(".ds-table, .ds-empty")
            mintKeyIfAbsent("tutorial-weather-app", kind = "endpoint", binding = DEMO_ENDPOINT_PATH)
            page.navigate("$baseUrl/api-keys")
            waitFor(".ds-table")
            refuseVisibleSecret()
            shoot("tutorial-endpoint-key.png")
        }

        /** The account's current theme, read off the settings screen's resolved stylesheet. */
        private fun currentTheme(): String {
            page.navigate("$baseUrl/settings")
            waitFor("#themeSelect")
            val href = page.locator("#theme-link").getAttribute("href") ?: ""
            return THEME_HREF.find(href)?.groupValues?.get(1)
                ?: error("cannot read the account's theme from #theme-link href='$href'")
        }

        /** The resolved-theme assertion the `home` set makes before its first capture. */
        private fun assertTheme(theme: String) {
            page.navigate("$baseUrl/dashboard")
            val href = page.locator("#theme-link").getAttribute("href") ?: ""
            check(href.contains("/themes/$theme.css")) {
                "the account's theme resolves to $href — this run was asked for $theme"
            }
        }

        /**
         * `home-connect` — the datasource registry as the deployment last measured it. The
         * `site` set's Test-clicking is a WRITE probe per row and has no place in a read-only
         * run; the last-test statuses on screen are the target's own.
         */
        private fun homeConnect() {
            page.navigate("$baseUrl/datasources")
            waitFor(".ds-table")
            settle()
            shoot("home-connect.png")
        }

        /**
         * `home-agent-builds` — the editor canvas on the pipeline `-PshotsPipeline` names, rail
         * collapsed for width, fitted so every node card reads. NOT executed: an execution is a
         * write, and this set runs against prod. Cards a run never touched show their idle
         * state; the per-node run numbers are `home-run-result`'s story.
         *
         * Room to read the names: the dock is collapsed to its tab bar through the user control
         * (the dock's toggle) and restored before the run's other editor capture, which reads
         * the dock. The settings sidebar and its splitter were withdrawn in #349
         * (ui-screens.md, "No duplicate full description/settings sidebar"), so the graph
         * already owns the width; the two splitter steps that outlived them are gone (#549).
         * A fresh browser context means localStorage remembers none of it past the run.
         */
        private fun homeAgentBuilds() {
            try {
                frameAgentBuilds()
                if (canvasPaintsSanely("home-agent-builds.png")) shoot("home-agent-builds.png")
            } finally {
                unframeAgentBuilds()
            }
        }

        /**
         * The dock's state before [frameAgentBuilds] first touched it — written BEFORE that
         * first click, so a frame that throws half-way is still undone by [unframeAgentBuilds];
         * null when no frame is outstanding.
         */
        private var dockWasOpenBeforeFrame: Boolean? = null

        /**
         * The `home-agent-builds` framing (#549): rail collapsed, editor open on [pipeline],
         * dock collapsed, graph fitted. There is no "start-up settled" signal to wait for: on a
         * short window the workspace COLLAPSES the dock by default (init.js applyDockDefault,
         * #615) and keeps re-deciding on every resize of `.pe-panes` until the dock is
         * touched. So the first click on the ONE visible toggle — whichever direction — is the
         * gesture that makes the dock the person's and ends the automatic default; after it the
         * state is stable, and a second click collapses it when the first one opened it.
         * [afterCollapse] is a test seam (a no-op in production) that runs once the dock is
         * collapsed, before the fit.
         */
        internal fun frameAgentBuilds(
            pipeline: String = showcase,
            afterCollapse: () -> Unit = {},
        ) {
            setRailCollapsed(true)
            openEditor(pipeline)
            dockWasOpenBeforeFrame = page.locator(".pe-dock.pe-dock-collapsed").count() == 0
            page.locator(".pe-dock-toggle:visible").first().click()
            if (page.locator(".pe-dock.pe-dock-collapsed").count() == 0) {
                page.locator(DOCK_COLLAPSE).click()
            }
            page.locator(".pe-dock.pe-dock-collapsed").waitFor()
            afterCollapse()
            fitGraph()
            val collapsed = page.locator(".pe-dock-collapsed").count()
            check(collapsed == 1) { "home-agent-builds framed with $collapsed collapsed docks — expected exactly one" }
        }

        /**
         * Undoes [frameAgentBuilds] ON THE EDITOR PAGE (#549): the dock goes back to open only
         * when it was open before the frame touched it, then the rail is restored through the
         * CURRENT page's own toggle — [setRailCollapsed] would navigate away first. A page with
         * no rail toggle (an [openEditor] that failed) falls back to [setRailCollapsed].
         */
        internal fun unframeAgentBuilds() {
            val restoreDock = dockWasOpenBeforeFrame == true
            dockWasOpenBeforeFrame = null
            if (restoreDock && page.locator(".pe-dock.pe-dock-collapsed").count() > 0) {
                page.locator(DOCK_RESTORE).click()
                page.locator(".pe-dock:not(.pe-dock-collapsed)").waitFor()
            }
            if (page.locator("#rail-collapse").count() == 0) {
                setRailCollapsed(false)
                return
            }
            if (page.locator("html.rail-collapsed").count() > 0) {
                page.locator("#rail-collapse").click()
            }
            page.locator("html:not(.rail-collapsed)").waitFor()
        }

        /**
         * The same select#themeSelect a user drives (settings/index.html): the PATCH answers
         * with an out-of-band swap of #theme-link, so the href CHANGING is the completion
         * signal — anything else (or a sleep) photographs a half-swapped page.
         */
        private fun setTheme(theme: String) {
            page.navigate("$baseUrl/settings")
            waitFor("#themeSelect")
            val current = page.locator("#theme-link").getAttribute("href") ?: ""
            if (current.contains("/themes/$theme.css")) return
            page.selectOption("#themeSelect", theme)
            page.waitForFunction(
                "(expected) => document.querySelector('#theme-link').getAttribute('href').includes(expected)",
                "/themes/$theme.css",
            )
        }

        /**
         * The rail's collapse toggle, driven by the button a user clicks. `shell.js` writes
         * `dp-rail` to localStorage on that click, so the state survives navigation; the class
         * on `<html>` appearing (or leaving) is the completion signal, never a sleep.
         */
        private fun setRailCollapsed(collapsed: Boolean) {
            page.navigate("$baseUrl/dashboard")
            waitFor("#rail-collapse")
            val already = page.locator("html.rail-collapsed").count() > 0
            if (already == collapsed) return
            page.locator("#rail-collapse").click()
            if (collapsed) {
                page.locator("html.rail-collapsed").waitFor()
            } else {
                page.locator("html:not(.rail-collapsed)").waitFor()
            }
        }

        // ---------------------------------------------------------------- shots

        private fun datasources() {
            page.navigate("$baseUrl/datasources")
            waitFor(".ds-table")
            probeAndReloadDatasources()
            settle()
            shoot("datasources.png")
        }

        /**
         * "Latest connection test outcomes" (how-it-works.html) means every probe has run AND
         * the table shows it (#545). Per row that renders the Test verb, the click is awaited
         * on THAT button's own `hx-post` (POST, its exact path, [rowTimeoutMs]) — a row that
         * never answers fails by name instead of as one anonymous 30 s wait. The verb answers
         * with a toast only; the Last-test cell is server-rendered and nothing re-renders it,
         * so the list is navigated again and every probed row must have left `never tested`.
         * Returns the probed datasource names, in table order.
         */
        internal fun probeAndReloadDatasources(rowTimeoutMs: Double = EXECUTION_TIMEOUT_MS): List<String> {
            val probed = mutableListOf<String>()
            page.locator(".ds-table tbody tr:has($DATASOURCE_TEST)").all().forEach { row ->
                val name = rowName(row)
                val button = row.locator(DATASOURCE_TEST)
                val path =
                    requireNotNull(button.getAttribute("hx-post")) {
                        "datasource '$name': its Test button renders without an hx-post"
                    }
                try {
                    page.waitForResponse(
                        { it.request().method() == "POST" && URI(it.url()).rawPath == path },
                        Page.WaitForResponseOptions().setTimeout(rowTimeoutMs),
                    ) { button.click() }
                } catch (timeout: com.microsoft.playwright.TimeoutError) {
                    throw IllegalStateException(
                        "datasource '$name': no response to its Test (POST $path) within ${rowTimeoutMs.toLong()} ms",
                        timeout,
                    )
                }
                probed += name
            }
            check(probed.isNotEmpty()) { "the datasource list rendered no row with a Test verb — nothing was probed" }
            page.navigate("$baseUrl/datasources")
            waitFor(".ds-table")
            val cells =
                page.locator(".ds-table tbody tr").all().associate { row ->
                    rowName(row) to row.locator("td:nth-child(6)").innerText().trim()
                }
            probed.forEach { name ->
                val cell = cells[name] ?: error("datasource '$name' was probed but has no row after the reload")
                check(!cell.contains(NEVER_TESTED)) {
                    "datasource '$name' was probed but its Last-test cell still reads '$cell' after the reload"
                }
            }
            return probed
        }

        /** A datasource row's name: the first span of its first cell (partials/datasources.html). */
        private fun rowName(row: com.microsoft.playwright.Locator): String =
            row
                .locator("td:first-child > span")
                .first()
                .innerText()
                .trim()

        private fun templateExplorer() {
            // #398: the catalog at rest, then the SIDEBAR tree's expanded folder — the page
            // pane, divider and detail are gone with the explorer.
            page.navigate("$baseUrl/templates")
            waitFor("#template-list-wrapper")
            shoot("template-explorer.png")
        }

        private fun templateUsedBy() {
            // #398: the used-by surface is the WORKSPACE's Used by tab; the shot rides a
            // catalog row into it.
            page.navigate("$baseUrl/templates?q=" + SHARED_TEMPLATE.substringAfterLast('/'))
            waitFor("#template-list-wrapper")
            page
                .locator(
                    "a.tpl-result",
                    com.microsoft.playwright.Page
                        .LocatorOptions()
                        .setHasText(SHARED_TEMPLATE),
                ).first()
                .click()
            waitFor(".tw-root")
            page.locator("#tw-tab-used").click()
            waitFor("#tw-pane-used .tplx-usage")
            shoot("template-used-by.png")
        }

        /**
         * The dp-lake datasource's own page (089 §A): the dp-catalog registry as a read-only
         * namespace tree. Expanded to the leaves, because "the registry has four tables in it"
         * is the fact the shot exists to state — a collapsed folder says nothing.
         */
        private fun datasourceLake() {
            page.navigate("$baseUrl/datasources/$LAKE_DATASOURCE")
            waitFor("#lake-table-tree")
            // The namespace tree is the SAME markup as the template and pipeline explorers, so
            // the selectors transfer; only the partial URL differs (detail.html).
            expandFolder(LAKE_NAMESPACE_ROOT, LAKE_PARTIAL)
            expandFolder("$LAKE_NAMESPACE_ROOT/mobility", LAKE_PARTIAL)
            // waitForResponse fires on the RESPONSE; htmx swaps on a later tick — a bare count
            // here can read the pre-swap DOM and lose the race (109's gate run did). Wait for
            // a leaf first, then count.
            waitFor("#lake-table-tree .tpl-leaf-static")
            val leaves = page.locator("#lake-table-tree .tpl-leaf-static").count()
            check(leaves > 0) {
                "the $LAKE_DATASOURCE registry shows no tables — is the lake family loaded (--demo lake)?"
            }
            shoot("datasource-lake.png")
        }

        /**
         * The endpoint the API section's inventory card lists and the `endpoint` key binds to.
         * Idempotent: a `409` on the second run is the row already being there, which is the
         * state we want. Published through the REST surface the UI calls, not by clicking a
         * screen that does not offer publication (074 step 6: publishing stays on REST/MCP).
         */
        private fun publishDemoEndpoint() {
            page.navigate("$baseUrl/api-console")
            waitFor("body")
            val status =
                page.evaluate(
                    PUBLISH_ENDPOINT,
                    listOf(baseUrl, DEMO_ENDPOINT_PATH, DEMO_ENDPOINT_PIPELINE),
                ) as Int
            check(status == 200 || status == 201 || status == 409) {
                "publishing $DEMO_ENDPOINT_PATH answered $status — the API-section shots need it"
            }
        }

        /**
         * Keys v2 (233, A15) retired the top-bar chip, so the shot is the `/api-keys` page
         * itself: the keys table with each key's kind, the role it carries, the identity it
         * acts as and its creator, beside the New API key button. Two fixed-name keys make
         * the table read like a real one — the `mcp` key an agent would carry, at the role
         * the dialog's subset rule offers, and the `endpoint` key [apiConsole]'s association
         * column needs.
         *
         * Idempotent: the table arrives with the page but the EMPTY state is a different
         * element — wait for whichever landed before counting rows, or every run mints
         * duplicates (it minted five before that wait was here). Fixed names, not timestamped
         * ones: two runs of this command must produce the same pixels, and
         * "agent-2026-09-04" in a table cell would differ tomorrow. The create's OOB swap
         * refreshes the table in place, so no reload is needed before the shutter.
         */
        private fun keys() {
            page.navigate("$baseUrl/api-keys")
            waitFor(".ds-table, .ds-empty")
            mintKeyIfAbsent("agent-key", kind = "mcp", binding = null, role = "author")
            mintKeyIfAbsent("reporting-endpoint", kind = "endpoint", binding = DEMO_ENDPOINT_PATH)
            refuseVisibleSecret()
            shoot("keys.png")
        }

        /**
         * The API section itself: the keys table (two kinds, two reaches), the published-endpoint
         * inventory, and the MCP connection card — which renders the live tool count from
         * `McpToolCatalog.NAMES.size`, exactly as the marketing page does. One capture, because at
         * 1440x900 the whole section is one screen.
         */
        private fun apiConsole(file: String = "api-console.png") {
            page.navigate("$baseUrl/api-console")
            waitFor(".ds-table")
            page.locator("h2.ds-title:text-is('Published endpoints')").first().waitFor()
            page.locator("h2.ds-title:text-is('MCP server')").first().waitFor()
            refuseVisibleSecret()
            shoot(file)
        }

        /**
         * The create-key modal, driven the way a person drives it: Kind first (it decides what
         * the rest of the form MEANS), then — keys v2 (A14) — the role the `mcp` kind carries,
         * its options already subset-filtered for the signed-in member, then scope or bindings,
         * then the name. `check()` on the radio dispatches the change event `keyKindChanged()`
         * listens for — a `.click()` on the label would too, but the radio is what the handler
         * is bound to.
         *
         * The name lives in a SPAN inside the cell (a revoked key adds a badge beside it), so an
         * exact-text match on the `td` misses and this method mints a duplicate on every run —
         * which it did, four times, before this selector was corrected.
         */
        private fun mintKeyIfAbsent(
            name: String,
            kind: String,
            binding: String?,
            role: String? = null,
        ) {
            if (page.locator("#keys-table-body span:text-is('$name')").count() > 0) return
            page.click("button:has-text('New API key')")
            page.locator("#key-modal").waitFor()
            page.locator("#key-modal input[name=kind][value=$kind]").check()
            if (role != null) {
                // The role field only exists for the `mcp` kind, revealed by the same change
                // handler — wait for the field, never for a clock.
                page.locator("#key-role-field:not(.u-hidden)").waitFor()
                page.selectOption("#key-role", role)
            }
            if (binding != null) {
                // The bindings picker only exists for the `endpoint` kind, and only after the
                // kind's change handler has run — wait for the field, never for a clock.
                page.locator("#key-bindings-field:not(.u-hidden)").waitFor()
                val node = bindingNode(binding)
                page.locator("#key-bindings-field input[name=bindings][value='$node']").check()
            }
            page.fill("#key-name", name)
            page.waitForResponse({ it.url().contains("/partials/api-keys") }) {
                page.click("#createKeyForm button[type=submit]")
            }
            // The once-only reveal must be OFF SCREEN before the shutter: a live secret in a
            // published PNG is a leak that no later edit can undo (093 §2).
            dismissSecretReveal()
        }

        /** The offered binding node closest to [path] — its parent prefix, or the root. */
        private fun bindingNode(path: String): String {
            val parent = path.substringBeforeLast('/', "")
            val offered = page.locator("#key-bindings-field input[name=bindings][value='$parent']")
            return if (parent.isNotBlank() && offered.count() > 0) parent else "/"
        }

        /**
         * The listing shows each key's PREFIX (`dpk_` + 12 chars) — an identifier, and the only
         * way to tell two keys apart when revoking one. The SECRET is far longer and is shown
         * exactly once, at creation. Refuse to photograph anything longer than a prefix.
         */
        private fun refuseVisibleSecret() {
            val secrets = SECRET_SHAPED.findAll(page.content()).map { it.value }.filter { it.length > KEY_PREFIX_MAX }
            check(secrets.none()) {
                "a full-length API key is still on the page (${secrets.first().take(8)}…) — refusing to photograph it"
            }
        }

        /**
         * [mayCreate] separates the two callers: the `site` set owns its throwaway stack and
         * seeds a second workspace when the screen has only one; the `home` set is read-only
         * and FAILS instead — a target whose workspaces screen shows one workspace cannot
         * produce "each team has its own workspace", and creating one there is a write.
         */
        private fun workspaces(
            file: String = "workspaces.png",
            mayCreate: Boolean = true,
        ) {
            page.navigate("$baseUrl/workspaces")
            waitFor("body")
            // The screen has TWO tables — "Your workspaces" and the members list — so a bare
            // `table tbody tr` count is answered by the members table alone and the creation
            // below is skipped forever. Count the WORKSPACES table (the first one).
            val workspaceRows = page.locator("table").first().locator("tbody tr")
            if (workspaceRows.count() < 2) {
                check(mayCreate) {
                    "the $file shot needs two workspaces; the screen shows one and this set may not create one"
                }
                page.fill("form[action*='/workspaces/create'] input[name=name]", SECOND_WORKSPACE)
                page.click("form[action*='/workspaces/create'] button[type=submit]")
                page.locator("td:has-text('$SECOND_WORKSPACE')").first().waitFor()
            }
            check(page.locator("#workspace-switcher").count() == 1) { "no workspace switcher on the page" }
            check(
                page
                    .locator("table")
                    .first()
                    .locator("tbody tr")
                    .count() >= 2,
            ) {
                "the workspaces shot needs two workspaces; the screen shows " +
                    page
                        .locator("table")
                        .first()
                        .locator("tbody tr")
                        .count()
            }
            shoot(file)
        }

        /**
         * The HERO (093 §B) — the editor on the four-engine 089 showcase after a SUCCESSFUL run,
         * the Results dock open on the run's rows, the sidebar collapsed so the canvas has the
         * width, at 1440x1000.
         *
         * The rail's collapsed state is persisted in `localStorage` under `dp-rail`
         * (layouts/default.html), so it survives the navigation the editor does — which is why
         * it is set BEFORE opening the pipeline and cleared after, leaving the account exactly
         * as the other shots expect to find it.
         */
        private fun editorHero() {
            if (heroScreen()) shoot("editor-hero.png")
            page.setViewportSize(VIEWPORT_W, VIEWPORT_H)
            setRailCollapsed(false)
        }

        /**
         * Rule 2 of the marketing page: a screen that renders broken is not photographed, it is
         * REPORTED. The canvas is the one surface no selector-based wait can check — Cytoscape
         * paints to a bitmap — so this reads the colours the graph actually resolved and refuses
         * a node surface that came back as the brand colour.
         *
         * Measured 2026-09-08 (093): `readDesignTokens` resolves twelve tokens through ONE reused
         * probe span, and every read after the first returns the FIRST value. When the design-token
         * sheet is applied before the editor initialises, every node card, edge, edge label and
         * state accent therefore paints `--brand` — an indigo blob with unreadable node text. When
         * the sheet has NOT applied yet, each token falls back to its hard-coded light hex and the
         * canvas looks right, so the defect comes and goes with a stylesheet race.
         *
         * A skip, not a failure: every non-canvas shot in the list is still worth taking, and the
         * promotion shot already established the pattern.
         */
        private fun canvasPaintsSanely(shot: String): Boolean {
            @Suppress("UNCHECKED_CAST")
            val painted = page.evaluate(CANVAS_TOKENS) as Map<String, Any?>
            val nodeBg = painted["nodeBg"]?.toString().orEmpty()
            val brand = painted["brand"]?.toString().orEmpty()
            if (nodeBg.isNotBlank() && sameColour(nodeBg, brand)) {
                println("  SKIP $shot — the graph resolved its node surface to the BRAND colour")
                println("         nodeBg=$nodeBg brand=$brand surfaceRaised=${painted["surfaceRaised"]}")
                println("         one reused probe span, two reads: ${painted["reusedProbe"]}")
                println("         (graph.js colourResolver — a broken canvas is reported, not photographed)")
                return false
            }
            return true
        }

        /** `rgb(79,70,229)` and `#4f46e5` are the same colour; compare the digits, not the syntax. */
        private fun sameColour(
            a: String,
            b: String,
        ): Boolean {
            val x = colourBytes(a)
            val y = colourBytes(b)
            return x.size == 3 && x == y
        }

        /** The three sRGB bytes of a `#rrggbb` or `rgb(r, g, b)` string; empty for anything else. */
        private fun colourBytes(value: String): List<Int> {
            if (value.startsWith("#") && value.length == 7) {
                return (1..5 step 2).map { value.substring(it, it + 2).toInt(16) }
            }
            return Regex("""\d+""")
                .findAll(value)
                .map { it.value.toInt() }
                .take(3)
                .toList()
        }

        /**
         * Everything the hero shot IS, short of the shutter: the same screen in the same state,
         * so [heroExtras]' poster and OG copies photograph the hero rather than something like
         * it. It leaves the viewport where the caller set it — the three captures differ only
         * in frame, and that difference is the caller's business. Returns whether the canvas is
         * worth photographing at all ([canvasPaintsSanely]).
         */
        internal fun heroScreen(shot: String = "editor-hero.png"): Boolean {
            setRailCollapsed(true)
            if (page.viewportSize().width == VIEWPORT_W && page.viewportSize().height == VIEWPORT_H) {
                page.setViewportSize(HERO_W, HERO_H)
            }
            openEditor(heroPipeline)
            execute()
            // 080: the dock's four tabs are Details | Results | Errors | Events; a successful
            // run lands on Results, and the table is the signal the rows arrived.
            waitFor(".pe-dock")
            waitFor(".pe-dock .ds-table")
            // The results dock takes the lower half; without a fit only the first cards are in
            // frame, and the shot is supposed to show the run state of EVERY node.
            fitGraph()
            return canvasPaintsSanely(shot)
        }

        /**
         * The theme toggle is a feature; show it once (093 §C). Driven through the settings
         * select — the control a user has, never an emulation or a stylesheet hack — inside
         * [withTheme], so the account is back on light on EVERY exit, a failed capture
         * included (#546); every other shot in THIS run has already been taken.
         */
        private fun shellDark() = withTheme(THEME_DARK) { shellDarkCapture() }

        private fun shellDarkCapture() {
            page.navigate("$baseUrl/pipelines")
            waitFor("#pipeline-list-wrapper")
            // #350: the pipeline tree is the resource browser's (#554), which a Pipelines page
            // shows — open the showcase's folders, so the dark shell shows the pipeline the
            // other shots do.
            page.waitForFunction("() => window.DatapipelinesSidebarTrees.get('pipelines')?.state.levels.get(null)?.complete")
            folderPrefixes(showcase).forEach { expandTreeFolder("pipelines", it) }
            page.locator("#nav-tree-pipelines a[title='$showcase']").waitFor()
            shoot("shell-dark.png")
        }

        private fun editorRunAndGraph() {
            openEditor(showcase)
            execute()
            // 065: the results live in the bottom dock (Results | Errors), never a closable panel.
            waitFor(".pe-dock")
            waitFor(".pe-dock .ds-table")
            // The results dock takes the lower half; without a fit only the first cards are in
            // frame, and the shot is supposed to show the run state of EVERY node.
            fitGraph()
            if (!canvasPaintsSanely("graph-cards.png")) return
            shoot("graph-cards.png")
        }

        private fun nodeInspector(file: String = "node-inspector.png") {
            openEditor(showcase)
            // FIT FIRST. At the canvas's default zoom a five-node dagre layout is wider than a
            // 1440 viewport, and the right-hand cards' expand buttons land OUTSIDE it — measured
            // 2026-09-08 on `nyc/mobility/borough_od_matrix`: card 2's button sat at x=1656 and
            // `document.elementFromPoint` returned null, which Playwright reports as the page
            // background "intercepting pointer events". `scrollIntoViewIfNeeded` cannot help: a
            // Cytoscape overlay is positioned, not scrolled. The product is fine — the canvas is
            // pannable and the fit control is right there; the driver just has to use it.
            fitGraph()
            if (!canvasPaintsSanely(file)) return
            openDetailsViaList(inspectNode)
            // The resolved SQL is fetched server-side; the spinner leaving is the release signal.
            page.locator("#pe-node-sql-spinner").waitFor(
                com.microsoft.playwright.Locator
                    .WaitForOptions()
                    .setState(WaitForSelectorState.HIDDEN),
            )
            waitFor("#pe-node-sql")
            shoot(file)
        }

        /**
         * The failure shot. No seeded pipeline fails — a demo whose examples break would be a
         * bad demo — so the state is produced honestly: a pipeline pinned to a datasource
         * whose password is wrong, in this throwaway stack. Nothing is illustrated; the
         * exception chain on screen is the driver's own.
         */
        private fun failureDetail() {
            val pipeline = System.getProperty("dp.shots.failingPipeline")
            if (pipeline.isNullOrBlank()) {
                println("  SKIP failure-detail.png — no -PshotsFailingPipeline=<name> given")
                return
            }
            openEditor(pipeline)
            execute()
            // 065: the first node failure opens the dock on the Errors tab (pipeline-editor §9).
            // §9.1's modal still restates the user-facing message over the graph; the shot is
            // about the CARD and the Errors tab beneath it, so dismiss it — it is a real element
            // of the flow, not of this state. The chain is the point of the shot (dag-executor
            // §8.4) — open every collapsed level.
            waitFor(".pe-dock-error")
            val dismiss = page.locator("button:has-text('Dismiss')").first()
            if (dismiss.isVisible) {
                dismiss.click()
                dismiss.waitFor(
                    com.microsoft.playwright.Locator
                        .WaitForOptions()
                        .setState(WaitForSelectorState.HIDDEN),
                )
            }
            page.locator(".pe-dock-error details").all().forEach { it.evaluate("e => e.open = true") }
            if (!canvasPaintsSanely("failure-detail.png")) return
            settle()
            shoot("failure-detail.png")
        }

        private fun executions() {
            page.navigate("$baseUrl/executions")
            waitFor(".ds-table")
            shoot("executions.png")
        }

        /**
         * The execution DETAIL of a SUCCESS run — the badge, the per-node stats and the rows
         * themselves. This is the "agent checks its own work" story and it is not a canvas
         * screen, so it survives the graph.js token defect the editor shots do not.
         *
         * The row is chosen by its SUCCESS badge, not by position: the history is ordered by
         * time and the newest run is whatever this driver did last, which on the failure pass
         * is a FAILED one.
         */
        private fun executionResult(file: String = "execution-result.png") {
            page.navigate("$baseUrl/executions")
            waitFor(".ds-table")
            // The row is a clickable TR, not a link (partials/executions.html sets an onclick),
            // so there is nothing to click INSIDE it — click the row. Newest first, so the first
            // SUCCESS is the freshest one and its result is still inside the Redis TTL.
            val row = page.locator("tbody tr.app-row-clickable:has-text('SUCCESS')").first()
            row.waitFor()
            row.click()
            page.waitForURL(Regex(".*/executions/[0-9a-f-]+$").toPattern())
            // `#result-content` self-loads (hx-trigger="load"); the ROWS are the signal, not the
            // page frame — a shot taken on the frame photographs the spinner.
            page.locator("#result-content table tbody tr").first().waitFor()
            shoot(file)
        }

        private fun promotion() {
            page.navigate("$baseUrl/promotion")
            waitFor("body")
            // Three states are truthful but are NOT the one the shot list asks for: no target
            // configured, target unreachable, and target refusing (ui-screens §4.17). Skip
            // loudly on any of them — photographing an error page and shipping it as "here is
            // promotion" is the mocked visual this whole task exists to avoid. The shot needs a
            // live receiver; DEVELOPMENT.md §9.0 says how to run one.
            // Three states are truthful but are NOT the one the shot list asks for. Match the
            // MARKUP, not prose: `.ds-empty-title` is the element promotion/index.html renders
            // for every one of them ("No promotion target configured" when nothing is set,
            // "Could not read the target" when it is unreachable or refusing). The 070 version
            // matched a phrase list and missed "No promotion target configured" — none of its
            // alternatives is a substring of it — so it photographed the empty state and shipped
            // it as "here is promotion" (measured 2026-09-08).
            val blocked = page.locator(".ds-empty .ds-empty-title")
            if (blocked.count() > 0) {
                val why =
                    blocked
                        .first()
                        .innerText()
                        .take(80)
                        .replace("\n", " ")
                println("  SKIP promotion.png — the promotion target is not usable right now: $why")
                println("         (start a receiver — deployment.md §6.3A — and re-run for this shot)")
                return
            }
            waitFor(".ds-table")
            shoot("promotion.png")
        }

        /**
         * The release step (169): the editor's "Release v<n>…" dialog on a draft that carries
         * a configured release check — the dialog runs the check AS IT OPENS (140) and the
         * verdict rows are what the shot exists to show: the draft, the configured check and
         * the version a person would lock. No seeded pipeline carries `checks[]`, so the
         * driver seeds its own small draft through the same REST surface the UI calls, with
         * the browser's own session and CSRF (the EditorRunFixtures pattern — nothing here
         * bypasses auth).
         *
         * The dialog is photographed, never submitted: release is an explicit human verb
         * (versioning D4), and the dialog's close button is the end of the flow.
         */
        private fun releaseStep(file: String = "release-step.png") {
            seedReleaseFixture()
            openEditor(RELEASE_PIPELINE)
            val release = page.locator("#pe-release-draft")
            if (release.count() == 0) {
                println("  SKIP $file — $RELEASE_PIPELINE offers no Release button (no draft: already released?)")
                println("         (re-point -PshotsPipeline-style seeding at a draft, or drop the pipeline's release back)")
                return
            }
            page.waitForResponse({ it.url().contains("/lifecycle/release") }) { release.click() }
            waitFor("[data-lifecycle-dialog='pipeline-release']")
            // The check runs as the dialog opens (hx-trigger="load"); the pass chip is the
            // run's own answer and the submit button enabling is the footer splice landing —
            // shooting before either photographs the dialog mid-swap.
            page
                .locator("#plc-dialog-checks .app-chip-ok")
                .first()
                .waitFor(
                    com.microsoft.playwright.Locator
                        .WaitForOptions()
                        .setTimeout(WAIT_MS),
                )
            page
                .locator("#plc-release-footer button:not([disabled])")
                .first()
                .waitFor(
                    com.microsoft.playwright.Locator
                        .WaitForOptions()
                        .setTimeout(WAIT_MS),
                )
            shoot(file)
            page
                .locator("[data-lifecycle-close]")
                .first()
                .click()
            page
                .locator("[data-lifecycle-dialog='pipeline-release']")
                .waitFor(
                    com.microsoft.playwright.Locator
                        .WaitForOptions()
                        .setState(WaitForSelectorState.DETACHED),
                )
        }

        /**
         * Seeds [RELEASE_PIPELINE] idempotently: a draft template, then a draft pipeline
         * pinning it (a draft may pin a draft — versioning D58) and declaring one release
         * check whose observed value is a constant, so the dialog's verdict is stable
         * between runs. 201 = created; 409 / `duplicate_name` = the fixture is already
         * there, which is the state the shot wants. Anything else is a loud failure — a
         * silently missing fixture would only surface as a confusing editor error later.
         */
        private fun seedReleaseFixture() {
            page.navigate("$baseUrl/dashboard")
            waitFor("body")
            @Suppress("UNCHECKED_CAST")
            val seeded =
                page.evaluate(
                    SEED_RELEASE_FIXTURE,
                    listOf(RELEASE_TEMPLATE, RELEASE_PIPELINE, RELEASE_CHECK_DATASOURCE),
                ) as Map<String, Any?>
            val failed = seeded.filterValues { it != null }
            check(failed.isEmpty()) { "seeding the release fixture failed: $failed" }
        }

        /**
         * Two FULL-PAGE captures of the marketing page itself — desktop and phone — for the
         * reviewer who has to decide whether the page still lays out. They are review
         * artifacts, not shipped assets, so they land under `build/` and are never referenced
         * by the page: a layout regression is a thing to LOOK at, and 059's lesson was that
         * nobody looks unless the images are produced for them.
         */
        private fun sitePageReview() {
            val dir =
                java.nio.file.Paths
                    .get(prop("shots.review", "build/site-review"))
            Files.createDirectories(dir)
            listOf("site-1440.png" to 1440, "site-390.png" to 390).forEach { (file, width) ->
                page.setViewportSize(width, VIEWPORT_H)
                page.navigate("$baseUrl/")
                waitFor("#hero-title")
                // Every shot on the page is `loading="lazy"`, and a full-page capture does NOT
                // scroll — so without this the review capture shows the layout with empty
                // boxes where the screenshots are, which is precisely the thing being reviewed.
                page.evaluate(SCROLL_THROUGH)
                page.waitForLoadState(com.microsoft.playwright.options.LoadState.NETWORKIDLE)
                settle()
                page.screenshot(
                    Page
                        .ScreenshotOptions()
                        .setPath(dir.resolve(file))
                        .setFullPage(true)
                        .setAnimations(com.microsoft.playwright.options.ScreenshotAnimations.DISABLED)
                        .setScale(com.microsoft.playwright.options.ScreenshotScale.CSS),
                )
                written += "build/site-review/$file"
            }
            page.setViewportSize(VIEWPORT_W, VIEWPORT_H)
        }

        // ---------------------------------------------------------------- helpers

        private fun openEditor(name: String) {
            // #350: /pipelines is the flat catalog — its row for [name] IS the link into the
            // workspace (read off the row, never guessed), the same URL the sidebar leaf carries.
            page.navigate("$baseUrl/pipelines?q=" + java.net.URLEncoder.encode(name, Charsets.UTF_8))
            waitFor("#pipeline-list-wrapper")
            val row = page.locator("#pipeline-list-wrapper a.tpl-result:has(.tpl-path[title='$name'])").first()
            row.waitFor()
            val workspaceUrl =
                row.getAttribute("href")
                    ?: error("catalog row '$name' carries no href")
            page.navigate("$baseUrl$workspaceUrl")
            // 080 renamed the canvas element: `#cy-container` (065) is `#cy-canvas` now, and
            // `PipelineGraph` is constructed against that id (init.js). Waiting on the old one
            // times out on a page that rendered perfectly.
            waitFor("#cy-canvas")
            // The graph is drawn by Cytoscape after the body loads. The node CARDS are the
            // DOM signal that it finished — `#pe-node-list` is visually clipped for screen
            // readers (031) and never becomes "visible" to a waiting locator.
            page.locator(".pe-card").first().waitFor()
        }

        private fun execute() {
            page.click("button:has-text('Execute')")
            // The terminal state, not a timeout: the Execute button re-enables when the stream
            // ends (x-bind:disabled="isExecuting").
            page.locator("button:has-text('Execute'):not([disabled])").waitFor(
                com.microsoft.playwright.Locator
                    .WaitForOptions()
                    .setTimeout(EXECUTION_TIMEOUT_MS),
            )
        }

        /**
         * The card overlay becomes VISIBLE a frame before Cytoscape has positioned it, so a
         * bounding box read on the visibility signal alone comes back null or zero-sized — a
         * flake that failed one run in three before this poll existed. Waits for a box with
         * real area instead of trusting visibility.
         */
        private fun fitGraph() {
            page.locator(".pe-graph-controls button[aria-label='Fit graph to view']").click()
            // Cytoscape tweens the fit on the canvas; the injected stylesheet zeroes CSS
            // animation, which a canvas tween is not.
            page.waitForTimeout(FIT_SETTLE_MS)
        }

        /**
         * Opens a node's Details through the accessible node list (`#pe-node-list`, 031): the
         * row takes focus and Enter calls the same `openNodeDetails` the card's expand button
         * does — selection on the canvas is a side effect of opening (065 §C), so the card
         * highlights exactly as it would from a click. Layout-independent by construction.
         */
        private fun openDetailsViaList(nodeId: String) {
            val rows = page.locator("#pe-node-list li[data-node-id]")
            rows.first().waitFor(
                com.microsoft.playwright.Locator
                    .WaitForOptions()
                    .setState(WaitForSelectorState.ATTACHED),
            )
            val row = if (nodeId.isBlank()) rows.first() else page.locator("#pe-node-list li[data-node-id='$nodeId']")
            check(row.count() == 1) { "node '$nodeId' is not in the editor's node list" }
            row.evaluate("el => el.focus()")
            row.press("Enter")
            val wanted = if (nodeId.isBlank()) row.getAttribute("data-node-id").orEmpty() else nodeId
            val details = page.locator("#pe-pane-details .pe-details")
            details.waitFor()
            val shown =
                details
                    .locator(".pe-details-id")
                    .first()
                    .innerText()
                    .trim()
            check(shown == wanted) { "the Details pane opened '$shown', not '$wanted'" }
            // 140 renders the body's release checks ABOVE the node section of the Details tab,
            // so on a pipeline with checks the node is below the dock's fold: bring it to the top.
            details.evaluate("el => el.scrollIntoView({ block: 'start' })")
            page.waitForTimeout(FIT_SETTLE_MS)
            page.evaluate("() => document.activeElement && document.activeElement.blur()")
        }

        /**
         * A folder is a `<summary>` whose label carries the FULL prefix on `title` — the rule
         * every surface showing a template name follows (template-hierarchy-design §9.4), and
         * the only attribute here that is unambiguous: the visible text is the last segment
         * only, so two `mobility` folders under different parents would both match it.
         *
         * This drives the SERVER-RENDERED tree levels only — today the lake datasource's
         * lake-tables explorer, and [partial] names the URL the expansion's one-level fetch
         * goes to. The sidebar's trees are the REST component (#460) and are driven by
         * [expandTreeFolder] instead; #466 removed the sidebar's server-rendered pipelines
         * level, so this function's selectors no longer match anything there.
         */
        private fun expandFolder(
            prefix: String,
            partial: String,
        ) {
            val summary = page.locator("summary.tpl-summary:has(.tpl-label[title='$prefix'])").first()
            summary.waitFor()
            // `hx-trigger="click once"` means a second click never fetches again, so waiting for
            // a response on an ALREADY-open folder waits forever. Expanding an open folder is a
            // no-op the caller is allowed to ask for (a leaf's path is expanded blindly).
            if (summary.getAttribute("aria-expanded") == "true") return
            page.waitForResponse({ it.url().contains(partial) }) { summary.click() }
        }

        /**
         * One folder of the sidebar's REST tree (#460 — `/api/v1/pipelines/tree` rendered by
         * the `static/js/tree` component): the folder is a row carrying the FULL path on
         * `data-tree-key` as `folder:<path>`, its disclosure button sits in the row's
         * `.dp-tree-line`, and the level is loaded when the tree component's state marks it
         * `complete` — the exact contract [RestTreeBrowserFixture.openTree] and its `expand`
         * drive for the browser suite. #466 removed the sidebar's server-rendered level whose
         * disclosure markup and partial fetch `shell-dark` previously waited on;
         * [expandFolder] remains for the server-rendered lake tables only.
         *
         * An already-open folder carries `aria-expanded=true` on its row — expanding is a
         * no-op the caller is allowed to ask for (a deeper prefix needs its ancestors open).
         */
        private fun expandTreeFolder(
            family: String,
            prefix: String,
        ) {
            val row = page.locator("#nav-tree-$family [data-tree-key='folder:$prefix']").first()
            row.waitFor()
            if (row.getAttribute("aria-expanded") == "true") return
            page.click("#nav-tree-$family [data-tree-key='folder:$prefix'] > .dp-tree-line button")
            page.waitForFunction(
                "key => window.DatapipelinesSidebarTrees.get('$family').state.levels.get(key)?.complete",
                "folder:$prefix",
            )
        }

        private fun dismissSecretReveal() {
            page
                .locator(".ds-modal-close, button:has-text('Done'), button:has-text('Close')")
                .all()
                .filter { it.isVisible }
                .forEach { it.click() }
        }

        private fun waitFor(selector: String): ElementHandle? =
            page.waitForSelector(selector, Page.WaitForSelectorOptions().setTimeout(WAIT_MS))

        /**
         * Everything that must be true before the shutter: fonts resolved (a fallback face
         * re-flows every label), animations and carets dead, and every clock blanked.
         * A toast auto-hides on a timer, so its presence in frame is a function of how
         * fast the machine ran — the definition of a non-deterministic pixel; it is removed.
         * Internal rather than private because [heroExtras] takes its poster and OG
         * screenshots directly (not through [shoot]) and must settle for itself.
         */
        internal fun settle() {
            page.evaluate("() => document.querySelectorAll('#toast .ds-toast').forEach(t => t.remove())")
            page.addStyleTag(Page.AddStyleTagOptions().setContent(FREEZE_CSS))
            page.evaluate("() => document.fonts.ready")
            awaitVendoredFaces()
            page.evaluate(BLANK_CLOCKS)
            page.waitForLoadState()
        }

        /**
         * `document.fonts.ready` is NOT enough since 090 §B put the vendored faces behind
         * `font-display: optional`: "optional" lets the browser decide, at first paint, that a
         * face did not arrive in time and then NEVER use it for that page load. Two runs of this
         * command then render the same screen in two different typefaces, and every text line in
         * the capture differs by a pixel or two while every border and background matches exactly
         * — which is precisely what the 093 twice-run diff measured (`datasource-lake.png`
         * differed ONLY on its two BOLD folder labels; every regular-weight leaf row was
         * byte-identical).
         *
         * So ask for the faces explicitly and wait until the browser agrees it is using them.
         * A timeout is reported, never thrown: the shot is still a truthful photograph of the
         * product, it just cannot be compared byte-for-byte with the previous run.
         */
        private fun awaitVendoredFaces() {
            page.evaluate(LOAD_FACES)
            try {
                page.waitForFunction(FACES_IN_USE, null, Page.WaitForFunctionOptions().setTimeout(FONT_WAIT_MS))
            } catch (e: com.microsoft.playwright.TimeoutError) {
                println("  NOTE fonts: the vendored faces are not in use on this page (${e.message?.take(60)})")
                println("       — the capture is honest but will not be byte-identical to another run")
            }
        }

        private fun shoot(file: String) {
            settle()
            val target = outDir.resolve(file)
            // The scale is the set's ([shotScale]) — DEVICE on a DPR-2 context is what makes
            // the `home` set's PNGs 2880x1800 rather than a CSS-sized bitmap.
            val viewport = page.viewportSize()
            page.screenshot(
                Page
                    .ScreenshotOptions()
                    .setPath(target)
                    .setClip(0.0, 0.0, viewport.width.toDouble(), viewport.height.toDouble())
                    .setAnimations(com.microsoft.playwright.options.ScreenshotAnimations.DISABLED)
                    .setScale(shotScale),
            )
            written += file
        }
    }

    /** `dpk_` + 12 characters is the listed prefix; the minted secret is several times that. */
    private const val KEY_PREFIX_MAX = 16
    private val SECRET_SHAPED = Regex("""dpk_[A-Za-z0-9_.\-]+""")

    /** How the resolved theme reads off the `#theme-link` stylesheet href (`/themes/dark.css`). */
    private val THEME_HREF = Regex("""/themes/([a-z]+)\.css""")

    private const val FIT_SETTLE_MS = 400.0

    /** The dock's one control, by the label each direction carries (editor.html). */
    private const val DOCK_COLLAPSE = "button.pe-dock-toggle[aria-label='Collapse dock']"
    private const val DOCK_RESTORE = "button.pe-dock-toggle[aria-label='Restore dock']"

    /** A datasource row's connection-test verb, and the badge of a row never probed (partials/datasources.html). */
    private const val DATASOURCE_TEST = "button[data-verb='datasource-test']"
    private const val NEVER_TESTED = "never tested"

    private const val WAIT_MS = 30_000.0
    private const val EXECUTION_TIMEOUT_MS = 180_000.0

    /**
     * Publishes the demo endpoint from INSIDE the page, so the browser's own session cookie and
     * the CSRF token the shell already holds are the credentials — the driver never has to learn
     * the auth scheme. Returns the HTTP status; a 409 means the row is already there, which on a
     * second run is the state we want.
     */
    private val PUBLISH_ENDPOINT =
        """
        async ([base, path, pipeline]) => {
          const token = document.body.getAttribute('hx-headers');
          const csrf = token ? JSON.parse(token)['DP-CSRF-Token'] : '';
          const res = await fetch(base + '/api/v1/endpoints', {
            method: 'POST',
            credentials: 'same-origin',
            headers: {'Content-Type': 'application/json', 'DP-CSRF-Token': csrf},
            body: JSON.stringify({
              path: path,
              pipeline: pipeline,
              timeout_seconds: 30,
              description: 'Revenue and trips by borough, for the demo window.',
            }),
          });
          return res.status;
        }
        """.trimIndent()

    /**
     * Seeds the release-step fixture from INSIDE the page (session cookie + CSRF token, the
     * credentials the shell already holds). Returns a map of step → error string, null when
     * the step landed (created, or already there).
     */
    private val SEED_RELEASE_FIXTURE =
        """
        async ([template, pipeline, datasource]) => {
          const token = document.body.getAttribute('hx-headers');
          const csrf = token ? JSON.parse(token)['DP-CSRF-Token'] : '';
          const headers = {'Content-Type': 'application/json', 'DP-CSRF-Token': csrf};
          const out = {template: null, pipeline: null};
          let r = await fetch('/api/v1/templates', {
            method: 'POST', credentials: 'same-origin', headers,
            body: JSON.stringify({
              id: template, dialect: 'POSTGRES', display_name: 'Release gate probe',
              description: 'One read-only probe the release-gate screenshot reads.', imports: [],
              body: 'SELECT 1 AS probe',
            }),
          });
          if (!(r.status === 201 || r.status === 409)) out.template = r.status + ' ' + (await r.text()).slice(0, 200);
          r = await fetch('/api/v1/pipelines', {
            method: 'POST', credentials: 'same-origin', headers,
            body: JSON.stringify({
              name: pipeline, display_name: 'Release gate review',
              nodes: [{
                id: 'probe', type: 'DQL', source: datasource,
                template: { id: template, version: 1 },
                output: { target: 'tempdb', table: 'release_probe' }, depends_on: [],
              }],
              checks: [{
                id: 'datasource_ready', name: 'The trips datasource answers before this release.',
                datasource: datasource, sql: 'SELECT 1',
                expected: { kind: 'value', value: 1, tolerance: 0 },
              }],
            }),
          });
          if (!(r.status === 201)) {
            const text = await r.text();
            if (!(r.status === 409 || text.includes('duplicate_name'))) out.pipeline = r.status + ' ' + text.slice(0, 200);
          }
          return out;
        }
        """.trimIndent()

    /**
     * What the graph ACTUALLY painted with, read off the live Cytoscape instance, beside what
     * the tokens say it should be. Two reads of one reused probe span are included because they
     * are the evidence: the second is supposed to be the surface colour and comes back as the
     * brand (see [Shots.canvasPaintsSanely]).
     */
    private val CANVAS_TOKENS =
        """
        () => {
          const root = getComputedStyle(document.documentElement);
          const inst = window.__peInstance;
          const cy = inst && inst.graph && inst.graph.cy;
          const n = cy && cy.nodes().length ? cy.nodes()[0] : null;
          const probe = document.createElement('span');
          probe.style.position = 'absolute';
          probe.style.width = '0';
          probe.style.height = '0';
          probe.style.visibility = 'hidden';
          const reused = [];
          document.body.appendChild(probe);
          ['--brand', '--surface-raised'].forEach(function (name) {
            probe.style.color = '';
            probe.style.color = 'var(' + name + ')';
            reused.push(name + '=' + getComputedStyle(probe).color);
          });
          probe.parentNode.removeChild(probe);
          return {
            nodeBg: n ? n.style('background-color') : '',
            brand: root.getPropertyValue('--brand').trim(),
            surfaceRaised: root.getPropertyValue('--surface-raised').trim(),
            reusedProbe: reused.join(' ; '),
          };
        }
        """.trimIndent()

    private const val FONT_WAIT_MS = 5_000.0

    /** Ask for every weight the app paints with, so `optional` has them before it decides. */
    private val LOAD_FACES =
        """
        () => Promise.all([
          document.fonts.load('400 1em Inter'),
          document.fonts.load('500 1em Inter'),
          document.fonts.load('600 1em Inter'),
          document.fonts.load('700 1em Inter'),
          document.fonts.load('400 1em "JetBrains Mono"'),
        ]).then(() => document.fonts.ready)
        """.trimIndent()

    /** True once the browser reports it is painting with the vendored faces, not the fallbacks. */
    private val FACES_IN_USE =
        """
        () => document.fonts.check('400 1em Inter')
           && document.fonts.check('700 1em Inter')
           && document.fonts.check('400 1em "JetBrains Mono"')
        """.trimIndent()

    /** Walks the document so every `loading="lazy"` image enters the viewport and decodes. */
    private val SCROLL_THROUGH =
        """
        async () => {
          const step = window.innerHeight;
          for (let y = 0; y < document.body.scrollHeight; y += step) {
            window.scrollTo(0, y);
            await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)));
          }
          window.scrollTo(0, 0);
          await Promise.all(
            [...document.images].filter(i => !i.complete).map(i => i.decode().catch(() => {})),
          );
        }
        """.trimIndent()

    private val FREEZE_CSS =
        """
        *, *::before, *::after {
          animation-duration: 0s !important;
          animation-delay: 0s !important;
          transition-duration: 0s !important;
          transition-delay: 0s !important;
          caret-color: transparent !important;
        }
        """.trimIndent()

    /**
     * Clocks are what changes between two runs of the same command, and a screenshot pipeline
     * whose output differs every time cannot tell a real UI regression from the passage of
     * time. Absolute timestamps, relative ages, correlation ids and a result's remaining TTL
     * are replaced with a fixed placeholder of the same shape.
     *
     * **Node run times are deliberately NOT blanked.** "run time and rows on each card" is
     * content the shot list asks for; a card reading `000 ms` would be a retouched screenshot
     * of a product that never ran. They are therefore the one region that legitimately differs
     * between two runs, and this round reported that rather than hiding it.
     */
    private val BLANK_CLOCKS =
        """
        () => {
          const patterns = [
            [/\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}(:\d{2})?/g, '2026-01-01 00:00:00'],
            [/\b\d+\s*(seconds?|minutes?|hours?|days?)\s+ago\b/gi, 'moments ago'],
            // 169: the release dialog's "Last written …" reads `just now` inside the first
            // minute and `N minutes ago` after — the same clock on both sides of a boundary,
            // so both blank to the same placeholder.
            [/\bjust now\b/gi, 'moments ago'],
            // A result's remaining TTL counts down in real time and is pure noise.
            [/Expires in [^<\n]*/g, 'Expires in 60 minutes'],
            [/\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b/gi,
             '00000000-0000-0000-0000-000000000000'],
          ];
          const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
          const nodes = [];
          while (walker.nextNode()) nodes.push(walker.currentNode);
          for (const n of nodes) {
            let v = n.nodeValue;
            for (const [re, to] of patterns) v = v.replace(re, to);
            if (v !== n.nodeValue) n.nodeValue = v;
          }
        }
        """.trimIndent()
}
