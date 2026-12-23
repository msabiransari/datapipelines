package co.datapipelines.browser

import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Frame
import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.PlaywrightException
import com.microsoft.playwright.Request
import com.microsoft.playwright.Response
import com.microsoft.playwright.TimeoutError
import com.microsoft.playwright.Tracing
import com.microsoft.playwright.options.LoadState
import de.mkammerer.argon2.Argon2Factory
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInfo
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The browser suite's boot harness (module-structure §5.12, TEST-GAP-2026-09.md).
 *
 * One full application per spec class: SpringBootTest on a random port against the
 * module's [SharedBrowserE2e] containers (round 060's one-container-per-JVM convention —
 * never a per-class `@Container`), LOCAL accounts enabled, no OIDC providers — one
 * command, zero manual setup. The seeded users' stored hashes are real Argon2id of the
 * known passwords with auth's exact parameters (2 / 19 456 / 1), same declared-exception
 * rationale as the integration suite's seeding.
 *
 * **Order independence is a gate, not a hope** (060's shuffle seeds run the suite in any
 * order): every test seeds its OWN user with a unique email, and no test's assertions
 * depend on another test having run. [seedLocalUser] is idempotent per email.
 *
 * Playwright runs chromium-only, headless, with tracing captured to build/reports.
 * No timing sleeps anywhere: Playwright's auto-wait and explicit response waits are the
 * only synchronization primitives.
 */
@SpringBootTest(
    classes = [co.datapipelines.DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
abstract class BrowserSuite {
    @LocalServerPort
    protected var port: Int = 0

    protected val baseUrl: String get() = "http://localhost:$port"

    protected lateinit var page: Page
    private lateinit var context: BrowserContext

    @BeforeEach
    fun freshPage() {
        tracingThisTest = false
        context = newBrowserContext()
        page = context.newPage().patient()
    }

    @AfterEach
    fun closePage(testInfo: TestInfo) {
        // The trace covers one test and is saved with a collision-safe name before context.close()
        // so any test, Spring teardown, CSP, or class-level connection-budget failure retains its trace.
        // Always close the primary context and any distinct secondary contexts opened via newSession() /
        // newBrowserContext(), preserving any close failure without closing a failed primary context twice.
        var teardownFailure: Throwable? = null
        try {
            if (tracingThisTest) {
                tracingThisTest = false
                if (::context.isInitialized) {
                    context.tracing().stop(Tracing.StopOptions().setPath(tracePath(testInfo)))
                }
            }
        } catch (err: Throwable) {
            teardownFailure = err
        }
        val closeError = closeAllOpenContexts()
        if (closeError != null) {
            if (teardownFailure == null) teardownFailure = closeError else teardownFailure.addSuppressed(closeError)
        }
        // 188 (#188): ZERO Content-Security-Policy violations across every page every test
        // visited — the live counterpart of InlineScriptAuditTest. Chromium reports a refused
        // inline script, handler or style as a console error naming the policy; every page
        // any context of this suite opens is watched (newBrowserContext), and the test that
        // caused one fails here by name, with the page URL and the browser's own sentence.
        val violations = drainCspViolations()
        val cspError =
            if (violations.isNotEmpty()) {
                AssertionError("Content-Security-Policy violations during this test:\n" + violations.joinToString("\n"))
            } else {
                null
            }
        if (teardownFailure != null) {
            if (cspError != null) teardownFailure.addSuppressed(cspError)
            throw teardownFailure
        }
        if (cspError != null) throw cspError
    }

    private fun closeAllOpenContexts(): Throwable? {
        val primary = if (::context.isInitialized) context else null
        var (firstFailure, connectionBusy) = primary?.let(::closeContextBounded) ?: (null to false)
        var sawHalfClosedContext = false
        if (!connectionBusy) {
            val (closable, sawHalfClosed) = collectClosableRemainingContexts(primary)
            sawHalfClosedContext = sawHalfClosed
            val (mergedFailure, busy) = closeExtraContexts(closable, firstFailure)
            firstFailure = mergedFailure
            connectionBusy = busy
        }
        val hadTrackedCloseFailure = consumeFailedContextCloseFlag()
        if (firstFailure != null || hadTrackedCloseFailure || sawHalfClosedContext) {
            retirePoisonedBrowser(skipBrowserRpc = connectionBusy)
        } else {
            clearTrackedContextCloses()
        }
        return firstFailure
    }

    private fun closeExtraContexts(
        closable: List<BrowserContext>,
        initialFailure: Throwable?,
    ): Pair<Throwable?, Boolean> {
        var firstFailure = initialFailure
        for (extra in closable) {
            val (err, busy) = closeContextBounded(extra)
            if (err != null) {
                val existing = firstFailure
                if (existing == null) firstFailure = err else existing.addSuppressed(err)
            }
            if (busy) return firstFailure to true
        }
        return firstFailure to false
    }

    private fun collectClosableRemainingContexts(primary: BrowserContext?): Pair<List<BrowserContext>, Boolean> {
        val snapshot =
            synchronized(browserLock) {
                runCatching { browserHolder?.contexts()?.toList() }.getOrNull().orEmpty()
            }
        val closable = ArrayList<BrowserContext>(snapshot.size)
        var sawHalfClosed = false
        for (raw in snapshot) {
            if (raw === primary) continue
            if (wasContextCloseAttempted(raw) || isRawContextClosingOrClosed(raw)) {
                sawHalfClosed = true
            } else {
                closable.add(raw)
            }
        }
        return closable to sawHalfClosed
    }

    /** Subclass tests call this FIRST so a failing run leaves a diagnoseable trace. */
    protected fun startTrace() {
        context.tracing().start(Tracing.StartOptions().setScreenshots(true).setSnapshots(true))
        tracingThisTest = true
    }

    /** Asserts a page contains a public marker without including page markup in the failure. */
    protected fun assertRedactedPageContains(
        content: String,
        marker: String,
        what: String,
    ) {
        if (!content.contains(marker)) throw AssertionError("Expected $what to contain its required marker (page redacted)")
    }

    /**
     * Explicit, bounded readiness for public marketing and docs geometry/contrast checks:
     * waits for `load`, then uses Playwright's timeout-bounded `waitForFunction` (never an
     * unbounded Promise in `evaluate`) until every `link[data-late-style]` is flipped to
     * `media="all"` and loaded, `document.fonts` is loaded, eager or in-viewport images
     * are complete, and finite entrance animations have settled. On timeout, reports the route
     * without an unbounded RPC into a potentially stalled renderer.
     */
    protected fun waitForSitePageReady(on: Page = page) {
        on.waitForLoadState(LoadState.LOAD)
        named(on, "site page readiness (${on.url()})", ::siteReadyFacts) {
            on.waitForFunction(SITE_READY_PREDICATE_JS)
        }
    }

    private fun siteReadyFacts(on: Page): String =
        "url=${on.url()} (page readiness predicate did not settle: late styles, fonts, visible images, or entrance animations)"

    private fun tracePath(testInfo: TestInfo): java.nio.file.Path {
        val rawName =
            buildString {
                testInfo.testClass.ifPresent { append(it.simpleName).append('-') }
                testInfo.testMethod.ifPresent { append(it.name) }
            }.ifBlank { "test" }
        val safeName = rawName.replace(Regex("[^A-Za-z0-9._-]+"), "_").take(MAX_TRACE_NAME_CHARS)
        val seq = TRACE_SEQUENCE.incrementAndGet()
        val pid = ProcessHandle.current().pid()
        return Paths
            .get("build", "reports", "browser-traces", "trace-$safeName-p$pid-$seq-${System.currentTimeMillis()}.zip")
            .also { it.parent.toFile().mkdirs() }
    }

    private var tracingThisTest = false

    /**
     * Drives the local login form (auth.md §5A). Asserts nothing — the caller decides
     * what the outcome should be; this helper only types and clicks.
     *
     * #825: each step that can time out is [named]. The fields' step names the FIELDS, never
     * what was typed into them.
     */
    protected fun login(
        email: String,
        password: String,
    ) = login(page, email, password)

    /**
     * [login] on an explicit page (#831) — a fixture signing in a SECOND session (a promoter or
     * a member beside the admin) drives the identical form, with the identical named steps,
     * instead of a hand-rolled copy whose waits time out bare.
     */
    protected fun login(
        on: Page,
        email: String,
        password: String,
    ) {
        named(on, "the login page navigation ($baseUrl/login)") {
            on.navigate("$baseUrl/login")
        }
        named(on, "the login form's fields (#login-email, #login-password on $baseUrl/login)", ::shellInitFacts) {
            on.fill("#login-email", email)
            on.fill("#login-password", password)
        }
        named(on, "the login form's submit button ('form button[type=submit]' on $baseUrl/login)") {
            on.click("form button[type=submit]")
        }
        if (mfaSecretsByEmail.containsKey(email.lowercase())) {
            // The first wait after the submit is where a sign-in that never lands stops, so it carries
            // the landing step's name (#831), not a bare Playwright timeout (#1237).
            named(on, "the post-login landing (**/dashboard)") {
                on.waitForURL { url -> URI(url).path != "/login" || !URI(url).query.isNullOrBlank() }
            }
            if (URI(on.url()).path == "/auth/mfa/challenge") {
                completeMfaChallenge(on, email)
            }
        }
    }

    /** Completes the `/auth/mfa/challenge` form on [on] for a seeded [email] using its TOTP seed (#1237). */
    protected fun completeMfaChallenge(
        on: Page,
        email: String,
    ) {
        val secret = checkNotNull(mfaSecretsByEmail[email.lowercase()]) { "no seeded MFA secret for $email" }
        val code = totpCode(secret, nextTotpStep(email))
        named(on, "the MFA challenge input (#mfa-challenge-code on $baseUrl/auth/mfa/challenge)") {
            on.fill("#mfa-challenge-code", code)
        }
        named(on, "the MFA challenge submit ('form[action=\"/auth/mfa/challenge\"] button[type=submit]')") {
            on.click("form[action='/auth/mfa/challenge'] button[type=submit]")
        }
    }

    /**
     * #831: the redirect a successful [login] ends in, as the derived fixtures wait for it — [named],
     * so a login that never lands reads as the landing step and the page it stayed on (the login
     * form, typically), not as a bare timeout. The test classes' own copies of this wait are a
     * separate sweep.
     */
    protected fun landOnDashboard(on: Page = page) {
        named(on, "the post-login landing (**/dashboard)") { on.waitForURL("**/dashboard") }
    }

    /**
     * Runs [block]; a timeout becomes an AssertionError naming [what] and where the page was —
     * Playwright's bare `TimeoutError` named neither the element nor the document, and four of
     * these reds spent a gate each on setup waits nobody could attribute (#355).
     *
     * #825: [facts], when given, appends what the page itself held when the wait gave up (a
     * render or init wait passes [shellInitFacts]). It is read defensively, so a probe that
     * throws can never replace the named red. It sits BEFORE [block] on purpose: callers pass
     * the block as a trailing lambda, which Kotlin binds to the LAST function-typed parameter.
     *
     * #831: the body is [namedWait], which the suite's support objects call directly.
     */
    protected fun named(
        on: Page,
        what: String,
        facts: ((Page) -> String)? = null,
        block: () -> Unit,
    ) = namedWait(on, what, facts, block)

    /**
     * #554: shows [family]'s panel of the resource browser on [on] and waits for its root level.
     * The browser shows the family of the CURRENT page, so off a page of that family this follows
     * the menu's link (a boosted swap: the same document) or, with the menu off screen (a phone),
     * navigates to the catalog; on a phone it then opens the browser drawer.
     *
     * #825: the navigation, the drawer click and the root-level wait are each [named]; the
     * root-level red also prints the tree as the wait left it ([treeFacts]).
     */
    protected fun openBrowserTree(
        family: String,
        on: Page = page,
    ) {
        if (!(on.evaluate("() => location.pathname") as String).startsWith("/$family")) {
            val link = on.locator(".app-nav-link[data-nav-section='/$family']")
            val viaLink = link.isVisible
            val via = if (viaLink) "the menu's /$family section link" else "$baseUrl/$family"
            named(on, "the $family page navigation ($via, waiting for **/$family)") {
                if (viaLink) link.click() else on.navigate("$baseUrl/$family")
                on.waitForURL("**/$family")
            }
        }
        val closedDrawer =
            "() => matchMedia('(max-width: 760.98px)').matches && !document.documentElement.classList.contains('browser-open')"
        if (on.evaluate(closedDrawer) == true) {
            named(on, "the phone browser drawer's open button (#browser-open, family $family)") { on.click("#browser-open") }
        }
        named(on, "the $family browser tree's root level (DatapipelinesSidebarTrees '$family', parent null)", { treeFacts(it, family) }) {
            on.waitForFunction("family => window.DatapipelinesSidebarTrees.get(family)?.state.levels.get(null)?.complete", family)
        }
    }

    /**
     * #825: [family]'s browser tree as its root-level wait left it — whether it is mounted (and
     * which families are), its level count, and the root level's status, completion, row count
     * and the widget's own error sentence — then the document's facts. No DOM and no row content;
     * read defensively like [shellInitFacts], because a page mid-navigation refuses evaluate.
     */
    private fun treeFacts(
        on: Page,
        family: String,
    ): String {
        val tree =
            runCatching {
                on.evaluate(
                    """
                    family => {
                      const trees = window.DatapipelinesSidebarTrees;
                      if (!trees) return 'tree=absent (no window.DatapipelinesSidebarTrees)';
                      const tree = trees.get(family);
                      if (!tree) return 'tree=absent (mounted: ' + (Array.from(trees.keys()).join(',') || 'none') + ')';
                      const levels = tree.state.levels;
                      const root = levels.get(null);
                      if (!root) return 'tree=mounted levels=' + levels.size + ' rootLevel=absent';
                      return 'tree=mounted levels=' + levels.size + ' rootLevel=' + root.status + ' complete=' + root.complete +
                        ' rows=' + root.nodes.size + (root.error ? ' error=' + root.error.message : '');
                    }
                    """.trimIndent(),
                    family,
                ) as String
            }.getOrElse { "the tree probe itself failed: $it" }
        return "$tree, document: ${shellInitFacts(on)}"
    }

    /**
     * Drives the SELF-SERVE workspace creation flow (the default provisioning mode,
     * configuration.md §3.17): a first-login user has NO workspace until they create one
     * at /workspaces. Plain form POST + redirect — no htmx to wait out.
     */
    protected fun createWorkspace(name: String) = createWorkspaceOn(page, name)

    /**
     * [createWorkspace] on an explicit page — a test driving a SECOND session (a member beside
     * an admin) needs the identical flow, and a hand-rolled copy is how one of them quietly
     * stops waiting for the row and races the next navigation.
     *
     * [renderTimeoutMs] bounds the create form's first render (#825); it exists for
     * BrowserSuiteSetupWaitsBrowserTest's planted render failure alone, which would otherwise
     * wait the whole first-render bound. Every other caller keeps the default.
     */
    protected fun createWorkspaceOn(
        page: Page,
        name: String,
        renderTimeoutMs: Double = FIRST_RENDER_TIMEOUT_MS,
    ) {
        submitWorkspaceCreate(page, name, renderTimeoutMs)
        enterWorkspace(page, name)
    }

    /**
     * [createWorkspaceOn] WITHOUT entering the new workspace — the raw product behaviour, for
     * the one suite whose subject is the switcher itself. [renderTimeoutMs] as there.
     */
    protected fun createWorkspaceWithoutEntering(
        name: String,
        renderTimeoutMs: Double = FIRST_RENDER_TIMEOUT_MS,
    ) = submitWorkspaceCreate(page, name, renderTimeoutMs)

    /**
     * The create flow both entry points share, up to the created row (#825 lifted it, so the two
     * cannot drift): each step that can time out is [named].
     */
    private fun submitWorkspaceCreate(
        page: Page,
        name: String,
        renderTimeoutMs: Double,
    ) {
        named(page, "the workspaces page navigation ($baseUrl/workspaces)") {
            page.navigate("$baseUrl/workspaces")
            page.waitForURL("**/workspaces")
        }
        // The form arrives with the page's first render, and its first appearance is the one
        // wait the whole flow hangs on: under a loaded gate it has outrun the action default
        // three gates running (#327, and #283/#303 before it). Wait for THAT event with the
        // loaded-box bound, then fill — the input is present, so the fill keeps the default.
        val render = "the workspace create form's first render ($WORKSPACE_NAME_INPUT, bound ${renderTimeoutMs.toLong()}ms)"
        named(page, render, ::shellInitFacts) {
            page.locator(WORKSPACE_NAME_INPUT).waitFor(Locator.WaitForOptions().setTimeout(renderTimeoutMs))
        }
        named(page, "the workspace create form's name field ($WORKSPACE_NAME_INPUT)") {
            page.fill(WORKSPACE_NAME_INPUT, name)
        }
        // Wait for the form-submit navigation to settle, THEN the row — a selector wait
        // started before the submit can bind to the outgoing document. `?` is a glob
        // metacharacter, so the query is matched with plain wildcards.
        named(page, "the workspace create form's submit button ($WORKSPACE_CREATE_SUBMIT)") {
            page.click(WORKSPACE_CREATE_SUBMIT)
        }
        // The name appears in THREE places (the table cell, the switcher's hidden
        // <option>, the members heading) — a bare text= wait resolves to the first,
        // the hidden option, and waits for visibility forever. Wait for the visible
        // table cell.
        named(page, "the created workspace's row (the visible table cell naming '$name')") {
            page.locator("td", Page.LocatorOptions().setHasText(name)).first().waitFor()
        }
    }

    /**
     * Switches the session INTO [name] through the product's own switcher.
     *
     * Creating a workspace does not enter it: since D-R11 the creator is a super admin acting
     * instance-wide, not a member who was just provisioned, so the session's active workspace
     * is still whatever it was. Nearly every fixture means "and work in it", and the switch is
     * also the only thing that re-stamps the session cookie's `active_workspace` claim.
     *
     * #761: a red out of here names the ONE [SwitchPhase] that did not finish and carries only
     * the facts that phase can have, so a dead shell never reads as a refused switch. [initTimeoutMs]
     * bounds the shell-init wait; it exists for WorkspaceSwitchOutcomeBrowserTest's planted init
     * failure alone, which would otherwise wait the whole first-render bound. Every other caller
     * keeps the default.
     */
    protected fun enterWorkspace(
        page: Page,
        name: String,
        initTimeoutMs: Double = FIRST_RENDER_TIMEOUT_MS,
    ) {
        val outcome = WorkspaceSwitchOutcome("$baseUrl/workspace/switch", initTimeoutMs)
        // Watched from BEFORE the reload: the render and init phases name the loads that failed.
        val loadFailed = Consumer<Request> { outcome.recordFailedLoad(it) }
        val requested = Consumer<Request> { if (outcome.matches(it)) outcome.request = it }
        val responded = Consumer<Response> { if (outcome.matches(it.request())) outcome.response = it }
        val failed = Consumer<Request> { if (outcome.matches(it)) outcome.failure = it.failure() }
        val navigated = Consumer<Frame> { if (it == page.mainFrame()) outcome.navigationUrl = it.url() }
        page.onRequestFailed(loadFailed)
        try {
            // A full reload first: the create submit is hx-boosted, so only the main content was
            // swapped and the rail still holds the switcher rendered BEFORE this workspace existed.
            // The switcher's first render after the reload is a first-render wait too (#327): the
            // loaded-box bound, then the select acts on a present element at the default patience.
            page.reload()
            page.locator("#workspace-switcher").waitFor(Locator.WaitForOptions().setTimeout(FIRST_RENDER_TIMEOUT_MS))
            // The switch's own transport is watched from here on, as before #761: the reload's
            // navigation must never stand in for the switch's.
            page.onRequest(requested)
            page.onResponse(responded)
            page.onRequestFailed(failed)
            page.onFrameNavigated(navigated)
            outcome.phase = SwitchPhase.SHELL_INIT
            // #629: the switch is submitted by shell.js's delegated change listener; select only
            // once its init ran, so a change can never fire into a page with no listener.
            page.waitForFunction(
                "() => window.__dpShellInit === true",
                null,
                Page.WaitForFunctionOptions().setTimeout(initTimeoutMs),
            )
            outcome.phase = SwitchPhase.SELECT
            // `force`: the select is an invisible overlay on the switcher card (the label is the
            // hit target), so Playwright's visibility precondition never clears on it.
            page.selectOption("#workspace-switcher", arrayOf(name), Page.SelectOptionOptions().setForce(true))
            outcome.phase = SwitchPhase.SWITCH_REQUEST
            awaitSwitchRequest(page, outcome)
            outcome.phase = SwitchPhase.SWITCH_RESULT
            // Observe the POST itself: an abort has no response and must fail immediately;
            // an absent request must be distinguishable from a response redirecting elsewhere.
            page.waitForCondition { outcome.failure != null || (outcome.response != null && outcome.navigationUrl != null) }
            val location = outcome.response?.headerValue("location")
            if (outcome.failure != null || location !in setOf("/dashboard", "$baseUrl/dashboard")) {
                outcome.fail(page, name)
            }
            outcome.phase = SwitchPhase.DASHBOARD_LANDING
            page.waitForURL("$baseUrl/dashboard")
            outcome.phase = SwitchPhase.SELECTED_VALUE
            val selected = page.locator("#workspace-switcher").inputValue()
            if (selected != name) {
                outcome.selected = selected
                outcome.fail(page, name)
            }
        } catch (e: PlaywrightException) {
            outcome.fail(page, name, e)
        } finally {
            page.offRequestFailed(loadFailed)
            page.offRequest(requested)
            page.offResponse(responded)
            page.offRequestFailed(failed)
            page.offFrameNavigated(navigated)
        }
    }

    /**
     * #629: on CI the change once produced no POST for the whole 90 s bound (request=none, the
     * page still on /workspaces). Wait a short bound for the request; without one, print what
     * the page held and re-dispatch the change ONCE through the product's own listener, so the
     * next red names its state instead of a bare timeout. The switch is idempotent, so a slow
     * first submit followed by the re-dispatch posts the same workspace twice.
     */
    private fun awaitSwitchRequest(
        page: Page,
        outcome: WorkspaceSwitchOutcome,
    ) {
        val bound = "${SWITCH_REQUEST_TIMEOUT_MS.toLong()}ms"
        try {
            page.waitForCondition(
                { outcome.request != null || outcome.failure != null },
                Page.WaitForConditionOptions().setTimeout(SWITCH_REQUEST_TIMEOUT_MS),
            )
            outcome.requestWait = "observed within $bound"
        } catch (_: TimeoutError) {
            outcome.pageState = switcherState(page)
            println("WARN #629 no switch POST after ${SWITCH_REQUEST_TIMEOUT_MS}ms; re-dispatching change once: ${outcome.pageState}")
            outcome.requestWait = "none within $bound, re-dispatching the change once"
            page.evaluate(
                "() => document.getElementById('workspace-switcher').dispatchEvent(new Event('change', { bubbles: true }))",
            )
            outcome.requestWait = "none within $bound, the change re-dispatched once"
        }
    }

    /** The switcher's own state, read for a diagnostic: no cookie, token or body. */
    private fun switcherState(page: Page): String =
        page
            .evaluate(
                """
                () => {
                  const select = document.getElementById('workspace-switcher');
                  return JSON.stringify({
                    readyState: document.readyState,
                    shellInit: window.__dpShellInit === true,
                    value: select ? select.value : null,
                    options: select ? select.options.length : null,
                    formAction: select && select.form ? select.form.getAttribute('action') : null,
                  });
                }
                """.trimIndent(),
            ).toString()

    /**
     * The in-document facts of a shell-init wait — url, document readiness, the flag — read
     * defensively, because a page mid-navigation refuses evaluate. ONE probe for the suite:
     * [enterWorkspace]'s render and init phases (#761) and AppShellBrowserTest's own waits (#717).
     *
     * #831: the body is [documentFacts], so the suite's support objects print the same facts.
     */
    protected fun shellInitFacts(on: Page): String = documentFacts(on)

    /**
     * #761: [enterWorkspace]'s steps, in order. A red names the phase that did not finish — [label]
     * leads its message, [step] says what did not happen — and prints only what that phase can
     * have observed.
     */
    private enum class SwitchPhase(
        val label: String,
        val step: String,
    ) {
        SWITCHER_RENDER("switcher-render", "the reload and the switcher's first render did not finish"),
        SHELL_INIT("shell-init", "the window.__dpShellInit wait did not finish"),
        SELECT("select", "the forced selectOption did not finish"),
        SWITCH_REQUEST("switch-request", "the wait for the switch request and its one re-dispatch did not finish"),
        SWITCH_RESULT("switch-result", "the switch request's outcome was not a redirect to /dashboard"),
        DASHBOARD_LANDING("dashboard-landing", "the navigation to /dashboard did not finish"),
        SELECTED_VALUE("selected-value", "the switcher on /dashboard did not show the requested workspace"),
    }

    /**
     * The switch's transport metadata and the document's own state only: never cookies, header
     * values or bodies, and a failed load's URL without its query or fragment (#761).
     */
    private inner class WorkspaceSwitchOutcome(
        private val url: String,
        private val initTimeoutMs: Double,
    ) {
        var phase = SwitchPhase.SWITCHER_RENDER
        var request: Request? = null
        var response: Response? = null
        var failure: String? = null
        var navigationUrl: String? = null
        var pageState: String? = null
        var requestWait: String? = null
        var selected: String? = null
        private val failedLoads = mutableListOf<String>()
        private var failedLoadCount = 0

        fun matches(request: Request): Boolean = request.url() == url && request.method() == "POST"

        /** Every failed load since the reload is counted; the first [FAILED_LOADS_KEPT] are kept. */
        fun recordFailedLoad(request: Request) {
            failedLoadCount++
            if (failedLoads.size < FAILED_LOADS_KEPT) {
                failedLoads += "${request.resourceType()} ${originAndPath(request.url())} ${request.failure()}"
            }
        }

        fun fail(
            page: Page,
            name: String,
            cause: Throwable? = null,
        ): Nothing = throw AssertionError(message(page, name), cause)

        private fun message(
            page: Page,
            name: String,
        ): String =
            "Workspace switch to '$name' did not reach /dashboard with the requested workspace: " +
                "phase=${phase.label} (${phase.step}), " +
                (facts(page) + "finalUrl=${page.url()}").joinToString(", ")

        /** What [phase] can have observed — never a fact only a later phase would learn. */
        private fun facts(page: Page): List<String> =
            when (phase) {
                SwitchPhase.SWITCHER_RENDER -> renderPhaseFacts(page)
                SwitchPhase.SHELL_INIT -> documentPhaseFacts(page, initTimeoutMs, requestFact())
                SwitchPhase.SELECT -> listOf(requestFact(), "switcher=${switcherFacts(page)}")
                SwitchPhase.SWITCH_REQUEST -> listOf(requestFact(), requestWaitFact()) + pageStateFact()
                SwitchPhase.SWITCH_RESULT -> listOf(requestFact(), requestWaitFact()) + pageStateFact() + transportFacts()
                SwitchPhase.DASHBOARD_LANDING -> listOf(requestFact()) + transportFacts()
                SwitchPhase.SELECTED_VALUE -> listOf("selected=${selected ?: "not read"}")
            }

        /** Reload uses the supplied page's navigation timeout; only the switcher's render has our explicit bound. */
        private fun renderPhaseFacts(page: Page) =
            listOf(
                "reloadBound=page navigation timeout",
                "switcherRenderBound=${FIRST_RENDER_TIMEOUT_MS.toLong()}ms",
                "select=not run",
                documentFact(page),
                failedLoadsFact(),
            )

        /** The init phase: its bound, what the switch had done, the document, the failed loads. */
        private fun documentPhaseFacts(
            page: Page,
            bound: Double,
            switchFact: String,
        ) = listOf("bound=${bound.toLong()}ms", switchFact, documentFact(page), failedLoadsFact())

        private fun requestFact() = "request=${request?.let { "${it.method()} ${it.url()}" } ?: "none"}"

        private fun requestWaitFact() = "requestWait=${requestWait ?: "did not finish"}"

        /** Printed only when the request wait timed out and read it — never a stand-in claim. */
        private fun pageStateFact() = listOfNotNull(pageState?.let { "pageState=$it" })

        private fun transportFacts() =
            listOf(
                "status=${response?.status() ?: "none"}",
                "Location=${response?.headerValue("location") ?: "none"}",
                "failure=${failure ?: "none"}",
            )

        private fun documentFact(page: Page) = "document=${shellInitFacts(page)}"

        private fun switcherFacts(page: Page) = runCatching { switcherState(page) }.getOrElse { "the switcher probe itself failed: $it" }

        private fun failedLoadsFact(): String {
            if (failedLoadCount == 0) return "failedLoads=none since the reload"
            val shown = if (failedLoadCount > failedLoads.size) " (the first ${failedLoads.size} shown)" else ""
            return "failedLoads=$failedLoadCount since the reload$shown [${failedLoads.joinToString("; ")}]"
        }

        /** Origin and path only: a query or a fragment can carry a capability. */
        private fun originAndPath(raw: String): String =
            runCatching {
                val uri = java.net.URI(raw)
                val port = if (uri.port == -1) "" else ":${uri.port}"
                if (uri.isOpaque || uri.host == null) "${uri.scheme}:" else "${uri.scheme}://${uri.host}$port${uri.rawPath.orEmpty()}"
            }.getOrElse { "(an unparseable URL)" }
    }

    /** A logged-out session — a fresh context+page pair the test must [Session.close]. */
    protected class Session(
        val page: Page,
        private val ctx: BrowserContext,
    ) {
        fun close() = ctx.close()
    }

    protected fun newSession(): Session {
        val ctx = newBrowserContext()
        return Session(ctx.newPage().patient(), ctx)
    }

    /**
     * Playwright's per-action default is 30 s. On a 2-vCPU CI runner that is ALSO running the
     * unit suite in parallel, the screenshot-set tests (`the handback screenshots`, `the seven
     * widths…`, `the dialog screenshot set`) — dozens of navigations each — exceeded it on a
     * single page load (2026-09-11, every GitHub run) while every assertion they make held.
     * The same assertions get 90 s of patience per action under `CI=true` (GitHub sets it) OR
     * under `dp.browser.ciPatience` (scripts/pregate.sh passes `-Pdp.browser.ciPatience=true`
     * for the browser classes it selects, #438; scripts/gate.sh no longer runs this suite,
     * owner ruling 2026-10-09): a loaded local pre-gate and a 2-vCPU runner are the
     * same condition, and the setting is dedicated rather than an exported `CI=true` because a
     * third-party reader of `CI` would flip too. A plain local run keeps the 30 s, because on a
     * laptop a 30 s wait IS the defect.
     *
     * One class of action is exempt from that principle and always gets
     * [FIRST_RENDER_TIMEOUT_MS]: the FIRST appearance of a page's chrome after a navigation or
     * reload — the create form's input after `navigate("/workspaces")`, the switcher after the
     * create's reload. That wait competes with everything else the box is doing (a gate's
     * clean build, four lanes compiling), so its overrun is the BOX's load, not a product
     * defect — and a shots test runs dozens of navigations, so one unlucky render reds a
     * whole gate while every assertion it would have made held (#327's red was exactly this,
     * on a local gate's clean build under load ~11; the incremental run passed minutes
     * later). A genuinely broken render still fails the same assertion, 90 s later, once.
     */
    private fun Page.patient(): Page =
        apply {
            actionTimeoutMillis(System.getenv("CI"), System.getProperty(CI_PATIENCE_PROPERTY))
                ?.let { setDefaultTimeout(it) }
        }

    /** A per-test local user: its one-time password, its chosen password, its unique email, and optional TOTP seed. */
    protected class LocalUser(
        val email: String,
        val oneTimePassword: String,
        val chosenPassword: String,
        val totpSecret: String? = null,
    )

    /**
     * Seeds ONE local user with a unique email — the suite's isolation unit. No two tests
     * share a user, so execution order cannot matter. [isAdmin] defaults TRUE because almost
     * every golden path needs an admin; a suite asserting a D8 refusal passes `false` and gets
     * a plain workspace MEMBER. [seedAuthenticator] defaults TRUE so ordinary browser suites
     * authenticate through the real `/auth/mfa/challenge` step; MFA enrollment tests pass FALSE.
     */
    protected fun seedLocalUser(
        email: String,
        password: String,
        mustChange: Boolean,
        isAdmin: Boolean = true,
        // 114 / D22: the ONE role the seeded `default` membership carries (V29). Defaulted to
        // the workspace ADMIN every golden path needs; a suite whose subject is what a VIEWER,
        // an AUTHOR or a PROMOTER can see passes its own. The value set is the database's
        // (`chk_workspace_member_role`), so a typo here is a refused insert, not a fixture.
        role: String = "workspace_admin",
        seedAuthenticator: Boolean = true,
    ): LocalUser {
        val argon2 = Argon2Factory.create(Argon2Factory.Argon2Types.ARGON2id)
        val hash = argon2.hash(2, 19_456, 1, password.toCharArray())
        val normalizedEmail = email.lowercase()
        var seededSecret: String? = null
        DriverManager
            .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
            .use { connection ->
                insertHumanUser(
                    connection = connection,
                    email = normalizedEmail,
                    displayName = "Browser User",
                    provider = "local",
                    providerSubject = normalizedEmail,
                    isActive = true,
                    isAdmin = isAdmin,
                    passwordHash = hash,
                    mustChangePassword = mustChange,
                )
                connection.createStatement().use { statement ->
                    // D-R11: a user with NO membership joins `demo` as a VIEWER on first
                    // login, and `demo` then becomes their first membership — the workspace
                    // every suite would land in, holding the shipped example content. That is
                    // the product's behaviour for a brand-new person and exactly wrong for
                    // these fixtures, which mean "somebody who already works here". So the
                    // membership is seeded, as a real deployment's super admin would have
                    // granted it: workspace ADMIN of `default` unless the suite says otherwise.
                    statement.execute(
                        """
                        INSERT INTO workspace_members (workspace_id, user_id, role)
                        SELECT 'defa0000-0000-0000-0000-000000000001', id, '$role'
                          FROM users WHERE email = '$normalizedEmail'
                        ON CONFLICT (workspace_id, user_id) DO NOTHING
                        """.trimIndent(),
                    )
                }
                if (seedAuthenticator) {
                    seededSecret = seedBrowserAuthenticator(connection, normalizedEmail)
                }
            }
        return LocalUser(normalizedEmail, password, generatedPassword("chosen"), seededSecret)
    }

    /** Seeds a human user fixture paired with its `public.auth_identities` reservation (#1337), idempotent per email. */
    @Suppress("LongParameterList")
    protected fun insertHumanUser(
        connection: java.sql.Connection,
        id: UUID = UUID.randomUUID(),
        email: String,
        displayName: String,
        provider: String = "local",
        providerSubject: String = email.trim().lowercase(),
        isActive: Boolean = true,
        isAdmin: Boolean = false,
        passwordHash: String? = null,
        mustChangePassword: Boolean = false,
    ): UUID {
        val normalized = email.trim().lowercase()
        val existingId =
            connection.prepareStatement("SELECT id FROM public.users WHERE email = ?").use { ps ->
                ps.setString(1, normalized)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
            }
        if (existingId != null) return existingId
        val identityId = UUID.randomUUID()
        val state = if (isActive) "ACTIVE" else "DISABLED"
        connection
            .prepareStatement(
                """
                INSERT INTO public.auth_identities (
                    id, normalized_email, side, local_account_id, state, ever_active, generation, revision
                ) VALUES (?, ?, 'system', ?, ?, TRUE, nextval('public.auth_directory_generation_seq'), 1)
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, identityId)
                ps.setString(2, normalized)
                ps.setObject(3, id)
                ps.setString(4, state)
                ps.executeUpdate()
            }
        connection
            .prepareStatement(
                """
                INSERT INTO public.users (
                    id, email, display_name, provider, provider_subject,
                    is_active, is_admin, password_hash, must_change_password, kind,
                    auth_identity_id, auth_identity_side
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'human', ?, 'system')
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, id)
                ps.setString(2, normalized)
                ps.setString(3, displayName)
                ps.setString(4, provider)
                ps.setString(5, providerSubject)
                ps.setBoolean(6, isActive)
                ps.setBoolean(7, isAdmin)
                ps.setString(8, passwordHash)
                ps.setBoolean(9, mustChangePassword)
                ps.setObject(10, identityId)
                ps.executeUpdate()
            }
        return id
    }

    private fun seedBrowserAuthenticator(
        connection: java.sql.Connection,
        normalizedEmail: String,
    ): String {
        val memberId =
            connection.prepareStatement("SELECT id FROM public.users WHERE email = ?").use { ps ->
                ps.setString(1, normalizedEmail)
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "Seeded user missing for $normalizedEmail" }
                    rs.getObject(1, UUID::class.java)
                }
            }
        val secret = mfaSecretsByEmail.computeIfAbsent(normalizedEmail) { generateBase32Secret() }
        val sealed = sealBrowserMfaSeed(memberId, secret)
        connection
            .prepareStatement(
                """
                INSERT INTO public.member_authenticators (
                    member_id, status, secret_sealed, encryption_key_version, epoch, last_accepted_step, enrolled_at
                ) VALUES (?, 'ACTIVE', ?, 1, 1, 0, NOW())
                ON CONFLICT (member_id) DO NOTHING
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, memberId)
                ps.setBytes(2, sealed)
                ps.executeUpdate()
            }
        return secret
    }

    /**
     * Puts the signed-in user's theme into [mode] (`light` / `dark`) through the top bar's own
     * toggle, and waits for the PATCH's out-of-band `#theme-link` swap — the href changing is
     * the completion signal. A no-op when the page already shows that mode. The deployment
     * default is `dark` (owner, 2026-09-11), so a test that photographs "light then dark" starts
     * by asking for light; it must not assume where the toggle begins.
     *
     * #825: the href read and the three waits are each [named] with the document's facts; the
     * read is a wait too (the locator waits for `#theme-link` to exist).
     */
    protected fun ensureTheme(mode: String) {
        val wanted = "/themes/$mode.css"
        var current = ""
        named(page, "the #theme-link href read (wanted $wanted)", ::shellInitFacts) {
            current = page.locator("#theme-link").first().getAttribute("href") ?: ""
        }
        if (current.contains(wanted)) return
        val swap = "wanted $wanted, current href $current"
        named(page, "the theme PATCH response ($swap)", ::shellInitFacts) {
            page.waitForResponse("**/partials/profile/theme") { page.locator("#mode-toggle").click() }
        }
        named(page, "the #theme-link swap ($swap)", ::shellInitFacts) {
            page.waitForFunction("() => document.getElementById('theme-link').getAttribute('href').includes('$wanted')")
        }
        named(page, "the html[data-theme='$mode'] update ($swap)", ::shellInitFacts) {
            page.locator("html[data-theme='$mode']").waitFor()
        }
    }

    /** Generates per-run secrets — no literal secret in any fixture (the HIGH-2 rule). */
    protected fun generatedPassword(prefix: String): String =
        "$prefix-" + (1..24).map { BASE32[SECURE_RANDOM.nextInt(BASE32.length)] }.joinToString("")

    /**
     * Suite-unique email. Lowercased because [co.datapipelines.auth.LocalAuthService]
     * normalizes the submitted email (`trim().lowercase()`) — a mixed-case stored email
     * can never log in, and the suite must honor the app's contract, not fight it.
     */
    protected fun uniqueEmail(slug: String): String = "$slug@browser.datapipelines.test".lowercase()

    companion object {
        const val CI_ACTION_TIMEOUT_MS = 90_000.0

        /**
         * The setting that gives a plain local run GitHub's per-action patience (#438). ONE
         * name for both the Gradle project property the gates pass (`-Pdp.browser.ciPatience=true`)
         * and the system property the browser module's `test` task forwards from it.
         */
        internal const val CI_PATIENCE_PROPERTY = "dp.browser.ciPatience"

        /**
         * The per-action default for a page: [CI_ACTION_TIMEOUT_MS] under `CI=true` (GitHub
         * sets it) or under the gates' [CI_PATIENCE_PROPERTY], `null` — Playwright's 30 s
         * stays — when both are absent or `"false"`. CI wins over `"false"` so a stray flag
         * never makes GitHub's runner impatient. Any OTHER value of the setting is a typo and
         * REFUSES here (loud at the entry point) rather than silently running at 30 s.
         */
        internal fun actionTimeoutMillis(
            ciEnv: String?,
            gatePatience: String?,
        ): Double? {
            // check() throws IllegalStateException (detekt's UseCheckOrError), which is the
            // contract this entry point wants: a mistyped setting refuses loudly.
            check(gatePatience == null || gatePatience == "true" || gatePatience == "false") {
                "$CI_PATIENCE_PROPERTY must be 'true' or 'false', not '$gatePatience'"
            }
            return if (ciEnv == "true" || gatePatience == "true") CI_ACTION_TIMEOUT_MS else null
        }

        /**
         * The bound for FIRST-RENDER waits (see [patient]'s KDoc for which waits and why):
         * the loaded-box bound that survived #283/#303/#327 — one number on CI and off it,
         * because a loaded local gate and a 2-vCPU runner are the same condition for these.
         */
        const val FIRST_RENDER_TIMEOUT_MS = 90_000.0

        /** #629: how long a selected workspace may go without its switch POST before one re-dispatch. */
        private const val SWITCH_REQUEST_TIMEOUT_MS = 15_000.0

        private const val SECRET_BYTES = 32
        private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        private const val TOTP_PERIOD_SECONDS = 30L
        private const val TOTP_MODULO = 1_000_000
        private const val GCM_NONCE_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private val SECURE_RANDOM = SecureRandom()
        private val ENCRYPTION_KEY: String = randomSecret()
        private val mfaSecretsByEmail = ConcurrentHashMap<String, String>()
        private val mfaLastStepByEmail = ConcurrentHashMap<String, Long>()

        internal fun generateBase32Secret(): String {
            val raw = ByteArray(20).also { SECURE_RANDOM.nextBytes(it) }
            val out = StringBuilder()
            var buffer = 0
            var bits = 0
            for (b in raw) {
                buffer = (buffer shl 8) or (b.toInt() and 0xFF)
                bits += 8
                while (bits >= 5) {
                    bits -= 5
                    out.append(BASE32[(buffer ushr bits) and 0x1F])
                }
            }
            if (bits > 0) out.append(BASE32[(buffer shl (5 - bits)) and 0x1F])
            return out.toString()
        }

        internal fun totpCode(
            base32Secret: String,
            step: Long,
        ): String {
            val cleaned = base32Secret.uppercase().replace(Regex("[\\s=-]"), "")
            val key = ByteArray((cleaned.length * 5) / 8)
            var buffer = 0
            var bits = 0
            var index = 0
            for (ch in cleaned) {
                buffer = (buffer shl 5) or BASE32.indexOf(ch)
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    key[index++] = ((buffer ushr bits) and 0xFF).toByte()
                }
            }
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(key.copyOf(index), "HmacSHA1"))
            val digest = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array())
            val offset = digest[digest.lastIndex].toInt() and 0x0F
            val binary =
                ((digest[offset].toInt() and 0x7F) shl 24) or
                    ((digest[offset + 1].toInt() and 0xFF) shl 16) or
                    ((digest[offset + 2].toInt() and 0xFF) shl 8) or
                    (digest[offset + 3].toInt() and 0xFF)
            return (binary % TOTP_MODULO).toString().padStart(6, '0')
        }

        /**
         * A six-digit code that none of [secrets] accepts around [step] (#1237 r8 D13): outside the
         * server's one-step window, widened by one step each way for the gap between the test's
         * clock and the application's. A negative case is derived, never a literal.
         */
        internal fun codeRejectedAt(
            step: Long,
            vararg secrets: String,
        ): String {
            require(secrets.isNotEmpty()) { "At least one secret is required" }
            val accepted = secrets.flatMap { secret -> (step - 2L..step + 2L).map { totpCode(secret, it) } }.toSet()
            return (0 until TOTP_MODULO).asSequence().map { it.toString().padStart(6, '0') }.first { it !in accepted }
        }

        /**
         * Picks a valid code of [oldSecret] from `{step, step - 1, step + 1}` that [newSecret] does
         * not accept in its verification window around [step] (#1237 r9 C14). Fails loudly if all
         * three steps collide.
         */
        internal fun oldFactorCodeRejectedByNew(
            step: Long,
            oldSecret: String,
            newSecret: String,
        ): String {
            val newAccepted = (step - 2L..step + 2L).map { totpCode(newSecret, it) }.toSet()
            return listOf(step, step - 1L, step + 1L)
                .map { totpCode(oldSecret, it) }
                .firstOrNull { it !in newAccepted }
                ?: error("All three old-factor TOTP steps collided with the new factor's window")
        }

        internal fun nextTotpStep(email: String): Long {
            val key = email.lowercase()
            val center = Instant.now().epochSecond / TOTP_PERIOD_SECONDS
            val prev = mfaLastStepByEmail[key]
            if (prev != null && prev >= center + 1) {
                DriverManager
                    .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
                    .use { connection ->
                        connection
                            .prepareStatement(
                                "UPDATE public.member_authenticators SET last_accepted_step = 0 " +
                                    "WHERE member_id = (SELECT id FROM public.users WHERE email = ?)",
                            ).use { ps ->
                                ps.setString(1, key)
                                ps.executeUpdate()
                            }
                    }
                mfaLastStepByEmail[key] = center
                return center
            }
            return mfaLastStepByEmail.compute(key) { _, previous ->
                val candidate = if (previous == null) center else maxOf(center, previous + 1)
                minOf(candidate, center + 1)
            }!!
        }

        private fun sealBrowserMfaSeed(
            memberId: UUID,
            base32Secret: String,
        ): ByteArray {
            val keyBytes = Base64.getDecoder().decode(ENCRYPTION_KEY)
            val nonce = ByteArray(GCM_NONCE_BYTES).also { SECURE_RANDOM.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(memberId.toString().toByteArray(Charsets.UTF_8))
            val encrypted = cipher.doFinal(base32Secret.toByteArray(Charsets.UTF_8))
            return ByteArray(1 + nonce.size + encrypted.size).apply {
                this[0] = 1.toByte()
                System.arraycopy(nonce, 0, this, 1, nonce.size)
                System.arraycopy(encrypted, 0, this, 1 + nonce.size, encrypted.size)
            }
        }

        /** #761: how many failed loads since the reload a render/init red prints (all are counted). */
        private const val FAILED_LOADS_KEPT = 10

        /** #825: the create form's name input and submit button, ONE spelling for the shared create flow. */
        private const val WORKSPACE_NAME_INPUT = "form[action*='/workspaces/create'] input[name=name]"
        private const val WORKSPACE_CREATE_SUBMIT = "form[action*='/workspaces/create'] button[type=submit]"
        private const val MAX_TRACE_NAME_CHARS = 80
        private val TRACE_SEQUENCE = AtomicLong(0L)

        private const val SITE_READY_PREDICATE_JS =
            """
            () => {
              if (document.readyState !== 'complete') return false;
              const sheetReady = (link) => {
                if (!link.sheet) return false;
                if (link.href && window.performance && performance.getEntriesByName) {
                  const entries = performance.getEntriesByName(link.href, 'resource');
                  if (entries.length > 0) {
                    const last = entries[entries.length - 1];
                    if (typeof last.responseStatus === 'number' && last.responseStatus >= 400) return false;
                  }
                }
                try {
                  return link.sheet.cssRules.length > 0;
                } catch (_crossOrigin) {
                  return true;
                }
              };
              const lateLinks = Array.from(document.querySelectorAll('link[data-late-style]'));
              for (const link of lateLinks) {
                if (link.media !== 'all' || link.disabled || !sheetReady(link)) return false;
              }
              const styleLinks = Array.from(document.querySelectorAll('link[rel="stylesheet"]:not([data-late-style])'));
              for (const link of styleLinks) {
                if (link.disabled) continue;
                const media = (link.media || '').trim();
                const active = !media || media === 'all' || media === 'screen' || (window.matchMedia && window.matchMedia(media).matches);
                if (active && !sheetReady(link)) return false;
              }
              const vh = window.innerHeight || document.documentElement.clientHeight;
              for (const img of Array.from(document.images)) {
                if (img.complete) continue;
                const rect = img.getBoundingClientRect();
                const inView = rect.bottom >= 0 && rect.top <= vh && rect.width > 0 && rect.height > 0;
                if (img.loading !== 'lazy' || inView) return false;
              }
              const layoutRoot = document.body || document.documentElement;
              if (layoutRoot && layoutRoot.getBoundingClientRect) {
                void layoutRoot.getBoundingClientRect();
              }
              if (document.fonts && document.fonts.status !== 'loaded') return false;
              if ('IntersectionObserver' in window) {
                const viewKey = (window.innerWidth || 0) + 'x' + (window.innerHeight || 0) +
                  '@' + (window.scrollX || 0) + ',' + (window.scrollY || 0);
                let gate = window.__dpSiteReadyIo;
                if (!gate || gate.key !== viewKey) {
                  if (gate && gate.observer) gate.observer.disconnect();
                  gate = { key: viewKey, settled: false, observer: null };
                  window.__dpSiteReadyIo = gate;
                  const obs = new IntersectionObserver(() => {
                    obs.disconnect();
                    gate.observer = null;
                    setTimeout(() => {
                      requestAnimationFrame(() => {
                        if (window.__dpSiteReadyIo === gate) gate.settled = true;
                      });
                    }, 0);
                  });
                  gate.observer = obs;
                  obs.observe(document.documentElement);
                  return false;
                }
                if (!gate.settled) return false;
              }
              if (document.getAnimations) {
                for (const anim of document.getAnimations()) {
                  const timing = anim.effect && anim.effect.getComputedTiming ? anim.effect.getComputedTiming() : null;
                  if ((anim.playState === 'running' || anim.pending) && timing && timing.iterations !== Infinity) return false;
                }
              }
              return true;
            }
            """

        private fun randomSecret(): String =
            Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES).also { SECURE_RANDOM.nextBytes(it) })

        @JvmStatic
        private var playwright: Playwright? = null

        @JvmStatic
        private var browserHolder: Browser? = null

        @JvmStatic
        protected fun newBrowserContext(): BrowserContext = createBrowserContext(null)

        /** A context with options — a public-site arm's reduced motion, dark scheme or no-JS posture (145). */
        @JvmStatic
        protected fun newBrowserContext(options: Browser.NewContextOptions): BrowserContext = createBrowserContext(options)

        private val closeAttemptedContexts: MutableSet<BrowserContext> =
            Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))

        private val closeFailedContexts: MutableSet<BrowserContext> =
            Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))

        @JvmStatic
        private fun wasContextCloseAttempted(raw: BrowserContext): Boolean = closeAttemptedContexts.contains(raw)

        @JvmStatic
        private fun isRawContextClosingOrClosed(raw: BrowserContext): Boolean =
            runCatching {
                val field = raw.javaClass.getDeclaredField("closingOrClosed")
                field.trySetAccessible() && field.getBoolean(raw)
            }.getOrDefault(false)

        @JvmStatic
        private fun consumeFailedContextCloseFlag(): Boolean {
            val hadFailure = closeFailedContexts.isNotEmpty()
            closeFailedContexts.clear()
            closeAttemptedContexts.clear()
            return hadFailure
        }

        @JvmStatic
        private fun clearTrackedContextCloses() {
            closeFailedContexts.clear()
            closeAttemptedContexts.clear()
        }

        private fun trackBrowserContext(raw: BrowserContext): BrowserContext =
            Proxy.newProxyInstance(
                BrowserContext::class.java.classLoader,
                arrayOf(BrowserContext::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "equals" -> {
                        proxy === args?.getOrNull(0) || raw === args?.getOrNull(0)
                    }

                    "hashCode" -> {
                        System.identityHashCode(raw)
                    }

                    "toString" -> {
                        raw.toString()
                    }

                    "close" -> {
                        if (!closeAttemptedContexts.add(raw)) {
                            null
                        } else {
                            invokeRawContextClose(raw, method, args)
                        }
                    }

                    else -> {
                        try {
                            if (args == null) method.invoke(raw) else method.invoke(raw, *args)
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                    }
                }
            } as BrowserContext

        private fun invokeRawContextClose(
            raw: BrowserContext,
            method: java.lang.reflect.Method,
            args: Array<out Any?>?,
        ): Any? =
            try {
                if (args == null) method.invoke(raw) else method.invoke(raw, *args)
            } catch (e: InvocationTargetException) {
                closeFailedContexts.add(raw)
                throw e.targetException
            } catch (err: Throwable) {
                closeFailedContexts.add(raw)
                throw err
            }

        private fun createBrowserContext(options: Browser.NewContextOptions?): BrowserContext {
            val active = browser
            val created =
                try {
                    if (options == null) active.newContext() else active.newContext(options)
                } catch (_: RuntimeException) {
                    // Playwright's Java client can keep isConnected == true after an abrupt driver
                    // transport exit; invalidate and relaunch once before propagating any failure.
                    closeBrowser()
                    val relaunched = browser
                    if (options == null) relaunched.newContext() else relaunched.newContext(options)
                }
            return trackBrowserContext(created.watchingCsp())
        }

        /** The CSP violations seen since the last drain — see [closePage]. Static: one per test JVM. */
        private val cspViolations = java.util.concurrent.CopyOnWriteArrayList<String>()

        /** Every page this context opens reports a CSP refusal into [cspViolations]. */
        private fun BrowserContext.watchingCsp(): BrowserContext =
            apply {
                val consolePath = Paths.get("build", "reports", "browser-console", "console-${System.nanoTime()}.log")
                Files.createDirectories(consolePath.parent)
                onPage { page ->
                    page.onConsoleMessage { message ->
                        val text = message.text()
                        val location = message.location()
                        // Java Playwright formats location as url:line:column (the URL may contain colons).
                        val sourceUrl = location.substringBeforeLast(':').substringBeforeLast(':')
                        // Preview URLs carry capabilities: preserve the console, never the page's query.
                        val safeLocation = sourceUrl.substringBefore('?') + location.removePrefix(sourceUrl)
                        val event = "${page.url().substringBefore('?')} — ${message.type()} location=$safeLocation — $text"
                        // Record CSP violations before diagnostic file I/O so an I/O failure can never hide one.
                        if (text.contains("Content Security Policy")) {
                            cspViolations += event
                        }
                        Files.writeString(
                            consolePath,
                            "$event\n",
                            StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND,
                        )
                    }
                }
            }

        /** Returns what was collected and clears it — the per-test read in [closePage]. */
        @JvmStatic
        protected fun drainCspViolations(): List<String> = cspViolations.toList().also { cspViolations.clear() }

        private val browserLock = Any()
        private var browserShutdownRegistered = false

        private val browser: Browser
            get() =
                synchronized(browserLock) {
                    if (browserHolder?.isConnected != true) {
                        runCatching { browserHolder?.close() }
                        browserHolder = null
                        runCatching { playwright?.close() }
                        playwright = null
                        val created = Playwright.create()
                        playwright = created
                        browserHolder = created.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
                        if (!browserShutdownRegistered) {
                            browserShutdownRegistered = true
                            Runtime.getRuntime().addShutdownHook(
                                Thread(::closeBrowser, "browser-suite-playwright-shutdown"),
                            )
                        }
                    }
                    checkNotNull(browserHolder)
                }

        /**
         * Closes the fork JVM's shared Chromium and Playwright driver at worker JVM exit instead of
         * after every subclass (`@AfterAll`), avoiding 160+ redundant browser launches per run while
         * keeping per-test `BrowserContext` isolation and CSP draining in `closePage`.
         */
        @JvmStatic
        fun closeBrowser() =
            synchronized(browserLock) {
                clearTrackedContextCloses()
                runCatching { browserHolder?.close() }
                browserHolder = null
                runCatching { playwright?.close() }
                playwright = null
            }

        private const val CONTEXT_CLOSE_JOIN_MS = 5_000L
        private const val POISONED_BROWSER_CLOSE_JOIN_MS = 2_000L

        @JvmStatic
        private fun closeContextBounded(target: BrowserContext): Pair<Throwable?, Boolean> {
            if (!Proxy.isProxyClass(target.javaClass) && !closeAttemptedContexts.add(target)) return null to false
            val thrown = AtomicReference<Throwable?>(null)
            val closer =
                Thread(
                    {
                        try {
                            target.close()
                        } catch (err: Throwable) {
                            thrown.set(err)
                        }
                    },
                    "browser-suite-close-context",
                ).apply { isDaemon = true }
            closer.start()
            try {
                closer.join(CONTEXT_CLOSE_JOIN_MS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return interrupted to closer.isAlive
            }
            if (closer.isAlive) {
                return TimeoutException("Playwright BrowserContext.close() did not complete within ${CONTEXT_CLOSE_JOIN_MS}ms") to true
            }
            return thrown.get() to false
        }

        /**
         * Detaches a browser whose context failed to close so the next test launches a clean instance,
         * running the potentially wedged close calls on a bounded daemon thread. When a context close
         * timed out or was interrupted while still polling the single-threaded Playwright Connection,
         * skip the browser RPC and close Playwright's PipeTransport directly so the wedged thread unblocks cleanly.
         */
        @JvmStatic
        private fun retirePoisonedBrowser(skipBrowserRpc: Boolean = false) {
            clearTrackedContextCloses()
            val (staleBrowser, stalePlaywright) =
                synchronized(browserLock) {
                    val b = browserHolder
                    val p = playwright
                    browserHolder = null
                    playwright = null
                    b to p
                }
            if (staleBrowser == null && stalePlaywright == null) return
            val closer =
                Thread(
                    {
                        if (!skipBrowserRpc) {
                            runCatching { staleBrowser?.close() }
                        }
                        runCatching { stalePlaywright?.close() }
                    },
                    "browser-suite-retire-poisoned",
                ).apply { isDaemon = true }
            closer.start()
            val wasInterrupted = Thread.interrupted()
            try {
                closer.join(POISONED_BROWSER_CLOSE_JOIN_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                if (wasInterrupted) Thread.currentThread().interrupt()
            }
        }

        /**
         * #933 — the connection budget's tripwire, once per class after its cases: the shared
         * server's client count, printed into the class's own output, and a named failure of THIS
         * class when it is above [SharedBrowserE2e.CONNECTION_BUDGET_THRESHOLD] (or the check is
         * refused at the ceiling) — instead of dozens of unrelated-looking refusals in the classes
         * that happen to run next. Not the repair: the demand is bounded where it is produced.
         */
        @JvmStatic
        @AfterAll
        fun checkConnectionBudget(testInfo: TestInfo) {
            val className = testInfo.testClass.map { it.simpleName }.orElse(testInfo.displayName)
            println(SharedBrowserE2e.checkConnectionBudget(className))
        }

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { SharedBrowserE2e.jdbcUrl }
            registry.add("spring.datasource.username") { SharedBrowserE2e.username }
            registry.add("spring.datasource.password") { SharedBrowserE2e.password }
            // #933 (a): a context the cache keeps between its classes keeps an idle floor of 2 on the
            // ONE shared server. A floor, not a cap: the pool can hold more, up to its maximum size,
            // and an idle connection above the floor is retired only after the 10 s idle timeout
            // (HikariCP's lowest), not at once. The product's maximum pool size stays, so a case
            // under load keeps what production gives it.
            registry.add("spring.datasource.hikari.minimum-idle") { 2 }
            registry.add("spring.datasource.hikari.idle-timeout") { 10_000 }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { SharedBrowserE2e.redisHost }
            registry.add("datapipelines.redis.port") { SharedBrowserE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { randomSecret() }
            registry.add("datapipelines.db.encryption-key") { ENCRYPTION_KEY }
            // LOCAL accounts only — no OIDC providers registered, so the login page is
            // exactly the local form and the suite never touches an identity provider.
            registry.add("datapipelines.auth.local.enabled") { true }
            registry.add("datapipelines.auth.rate-limit.login-per-minute") { 100 }
            registry.add("datapipelines.auth.oauth.mfa-per-account") { 1000 }
            // The suites were written against the member gate ON (the pre-186 default, now
            // false): the ws_admin surfaces they assert — the Register verb among them — are
            // gated by it.
            registry.add("datapipelines.workspaces.member-datasources-enabled") { "true" }
            // 186: browser suites register file-backed datasources (SQLite fixture files) from
            // temp directories — declare the temp family as the file root for this context.
            registry.add("datapipelines.datasources.file-roots") { System.getProperty("java.io.tmpdir") }
        }
    }
}

/**
 * The body of [BrowserSuite.named] (#355, #825), lifted to the file's top level by #831 so the
 * suite's support OBJECTS — which cannot call a protected member — raise the identical red: one
 * implementation, no copy. Runs [block]; a Playwright timeout becomes an AssertionError reading
 * `<what> timed out — url=<where the page was>`, plus ` — <facts>` when [facts] is given (read
 * defensively, so a probe that throws never replaces the named red); anything else is rethrown.
 * [facts] sits BEFORE [block]: callers pass the block as a trailing lambda.
 */
internal fun namedWait(
    on: Page,
    what: String,
    facts: ((Page) -> String)? = null,
    block: () -> Unit,
) {
    try {
        block()
    } catch (e: PlaywrightException) {
        if (e.message?.contains("Timeout") == true) {
            val held = facts?.let { probe -> " — " + runCatching { probe(on) }.getOrElse { "the facts probe itself failed: $it" } }
            throw AssertionError("$what timed out — url=${on.url()}${held.orEmpty()}", e)
        }
        throw e
    }
}

/**
 * The body of [BrowserSuite.shellInitFacts] (#761), lifted by #831 beside [namedWait] so a support
 * object's render or init wait carries the same document facts — url, document readiness, the
 * shell's init flag — read defensively, because a page mid-navigation refuses evaluate.
 */
internal fun documentFacts(on: Page): String =
    runCatching {
        on.evaluate(
            "() => 'url=' + location.href + " +
                "' readyState=' + document.readyState + " +
                "' __dpShellInit=' + String(window.__dpShellInit)",
        ) as String
    }.getOrElse { "the document probe itself failed: $it" }
