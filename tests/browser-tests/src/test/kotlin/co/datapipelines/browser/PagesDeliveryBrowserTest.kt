package co.datapipelines.browser

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.web.ui.PagesHtmxRuntime
import co.datapipelines.web.ui.pages.PagesMixedHandlers
import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.Route
import com.microsoft.playwright.options.RequestOptions
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Browser verification through the private Host-allowlisting Caddy TLS edge (`deploy/pages/caddy/`)
 * to the real booted `DatapipelinesApplication` connector on customer and live-preview HTTPS origins
 * (#1353 A2, B 513, I 75-81).
 *
 * Uses separate fresh Playwright HTTPS contexts for `https://site.localhost:<httpsPort>` and
 * `https://preview.localhost:<httpsPort>` (after real `LivePreviewCommand.mint` + `POST /preview/exchange`),
 * with zero test-synthesized HTML, CSS, headers, or cookies.
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@ContextConfiguration(initializers = [BrowserPreviewAuthInitializer::class])
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass")
class PagesDeliveryBrowserTest {
    @LocalServerPort
    private var appPort: Int = 0

    @Autowired
    private lateinit var applicationContext: ApplicationContext

    private lateinit var playwright: Playwright
    private lateinit var browser: Browser
    private lateinit var seededPage: SeededBrowserPage
    private lateinit var runtimeBytes: ByteArray
    private lateinit var runtimeSha: String
    private lateinit var sheetBytes: ByteArray
    private lateinit var sheetSha: String
    private lateinit var expectedLogoSha: String

    @BeforeAll
    fun startEdgeBrowserAndSeed() {
        runtimeBytes =
            requireNotNull(PagesHtmxRuntime::class.java.classLoader.getResourceAsStream(PagesHtmxRuntime.RESOURCE)) {
                "Missing packaged htmx runtime"
            }.use { it.readBytes() }
        runtimeSha = PagesDeliveryBrowserFixture.sha256Hex(runtimeBytes)

        sheetBytes =
            requireNotNull(javaClass.getResourceAsStream(THEME_SHEET_RESOURCE)) {
                "Missing packaged theme sheet $THEME_SHEET_RESOURCE"
            }.use { it.readBytes() }
        sheetSha = PagesDeliveryBrowserFixture.sha256Hex(sheetBytes)

        val bundledLogoClass = Class.forName("co.datapipelines.components.BundledLogo")
        val bundledLogoObj = bundledLogoClass.getField("INSTANCE").get(null)
        val verifiedPng = bundledLogoClass.getMethod("getPng").invoke(bundledLogoObj)
        expectedLogoSha = verifiedPng.javaClass.getMethod("getSha256Hex").invoke(verifiedPng) as String

        fixture.reloadCaddyForAppPort(appPort)

        playwright = Playwright.create()
        browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        newHttpsContext().use { setupCtx ->
            seededPage = fixture.seedPageableDirectoryFixture(applicationContext, setupCtx.request())
        }
    }

    @AfterAll
    fun tearDown() {
        if (::browser.isInitialized) browser.close()
        if (::playwright.isInitialized) playwright.close()
        fixture.close()
    }

    @Test
    fun `customer HTTPS host through Caddy edge verifies delivered htmx config, runtime, logo, pager focus, hygiene, and B513 CSS`() {
        verifyHostDelivery(
            origin = fixture.customerOrigin,
            entryPath = "/directory",
            expectedCssPath = "/_pages/css/$sheetSha.css",
            expectedRuntimePath = "/_pages/runtime/$runtimeSha.js",
            expectedLogoPath = "/_pages/logo/$expectedLogoSha.png",
            isPreview = false,
        )
    }

    @Test
    fun `preview HTTPS host through Caddy edge after real exchange verifies delivered htmx config, runtime, logo, pager, and B513 CSS`() {
        val scope = seededPage.previewScope
        verifyHostDelivery(
            origin = fixture.previewOrigin,
            entryPath = scope,
            expectedCssPath = "$scope/assets/$sheetSha.css",
            expectedRuntimePath = "$scope/assets/$runtimeSha.js",
            expectedLogoPath = "$scope/assets/$expectedLogoSha.png",
            isPreview = true,
        )
    }

    @Test
    @Suppress("LongMethod")
    fun `previewExchangeRedaction exercises CSRF preview form, iframe, fallback, and sink redaction`() {
        newHttpsContext().use { ctx ->
            val adminJwt = fixture.buildAdminJwt()
            ctx.addCookies(
                listOf(
                    com.microsoft.playwright.options
                        .Cookie("dp_session", adminJwt)
                        .setUrl(fixture.platformOrigin),
                    com.microsoft.playwright.options
                        .Cookie("dp_csrf", PagesDeliveryBrowserFixture.CSRF_TOKEN)
                        .setUrl(fixture.platformOrigin),
                ),
            )
            val page = ctx.newPage()
            val urls = CopyOnWriteArrayList<String>()
            val referers = CopyOnWriteArrayList<String>()
            val consoleAll = CopyOnWriteArrayList<String>()
            val exchangedHandoffs = CopyOnWriteArrayList<String>()
            page.onRequest { req ->
                urls += req.url()
                req.headers()["referer"]?.let { referers += it }
                if (req.url().endsWith("/preview/exchange") && req.method() == "POST") {
                    req.postData()?.substringAfter("handoff=")?.substringBefore("&")?.takeIf { it.isNotBlank() }?.let {
                        exchangedHandoffs += it
                    }
                }
            }
            page.onConsoleMessage { msg -> consoleAll += msg.text() }

            // 1. Open real platform UI preview form (GET does NOT mint any handoff).
            val previewFormUrl =
                "${fixture.platformOrigin}/pages-admin/${PagesDeliveryBrowserFixture.WORKSPACE_ID}/pages/${seededPage.pageId}/preview"
            val getFormResp = checkNotNull(page.navigate(previewFormUrl))
            getFormResp.status() shouldBe 200
            page.locator("""input[name="expected_hash"]""").inputValue() shouldBe seededPage.bodyHash
            exchangedHandoffs.isEmpty() shouldBe true

            // 2. Submit the real CSRF-protected preview form on platform origin -> preview-exchange.html -> auto iframe exchange!
            page.locator("""[data-pages-preview-form] button[type="submit"]""").click()
            page.waitForSelector("""iframe[name="pages-live-preview-frame"]""")
            val previewFrame = page.frameLocator("""iframe[name="pages-live-preview-frame"]""")
            previewFrame.getByText("marker-1353-row-1").waitFor()

            // 3. Verify pages-preview-exchange.js retired/cleared the consumed token form immediately.
            page.locator("""form[data-preview-exchange-form]""").getAttribute("data-preview-consumed") shouldBe "true"
            page.waitForFunction(
                """() => {
                    const inp = document.querySelector("form[data-preview-exchange-form] input[name='handoff']");
                    return !!inp && inp.disabled && inp.value === "";
                }""",
            )
            page.locator("""form[data-preview-exchange-form] input[name="handoff"]""").inputValue() shouldBe ""
            page.locator("""form[data-preview-exchange-form] input[name="handoff"]""").isDisabled shouldBe true

            // 4. Verify single-use handoff replay refusal (404, 0 Set-Cookie) and sibling-scope confinement (404).
            exchangedHandoffs.size shouldBe 1
            val consumedHandoff = exchangedHandoffs.single()
            val replayResp =
                ctx.request().post(
                    "${fixture.previewOrigin}/preview/exchange",
                    RequestOptions
                        .create()
                        .setMaxRedirects(0)
                        .setHeader("Content-Type", "application/x-www-form-urlencoded")
                        .setData("handoff=$consumedHandoff"),
                )
            replayResp.status() shouldBe 404
            replayResp.headers()["set-cookie"] shouldBe null

            val siblingScopeResp =
                ctx.request().get("${fixture.previewOrigin}/preview/${java.util.UUID.randomUUID()}/${"0".repeat(64)}")
            siblingScopeResp.status() shouldBe 404

            // 5. Verify B:481 host-only dp_pages_preview cookie attributes.
            val cookies = ctx.cookies()
            val previewCookie = cookies.single { it.name == PagesMixedHandlers.PREVIEW_COOKIE_NAME }
            previewCookie.httpOnly shouldBe true
            previewCookie.secure shouldBe true
            previewCookie.path shouldBe "/preview"
            previewCookie.domain.startsWith(".") shouldBe false

            // 6. Full browser sink redaction scan across platform & iframe + reversible sentinel negative control!
            val secrets = listOf(consumedHandoff, previewCookie.value)
            val sinkText = collectBrowserSinks(page, urls, referers, consoleAll)
            for (secret in secrets) {
                sinkText shouldNotContain secret
            }
            val sentinel = "SENTINEL_TOKEN_1354_${java.util.UUID.randomUUID()}"
            page.evaluate("s => { window.name = s; }", sentinel)
            try {
                collectBrowserSinks(page, urls, referers, consoleAll) shouldContain sentinel
            } finally {
                page.evaluate("() => { window.name = ''; }")
            }

            // 7. Exercise localized top-level fallback control end-to-end (navigates cleanly to reviewUrl without replaying token!).
            val fallbackLink = page.locator("""a[data-preview-fallback-link]""")
            fallbackLink.waitFor()
            fallbackLink.click()
            page.waitForURL("**/pages-admin/${PagesDeliveryBrowserFixture.WORKSPACE_ID}/pages/${seededPage.pageId}/preview?version=1")
            page.locator("""input[name="expected_hash"]""").inputValue() shouldBe seededPage.bodyHash
            exchangedHandoffs.size shouldBe 1

            // 8. Exercise UNCONSUMED top-level /preview/exchange fallback when pages-preview-exchange.js is blocked!
            page.route("**/js/pages-preview-exchange.js") { route -> route.abort() }
            try {
                page.locator("""[data-pages-preview-form] button[type="submit"]""").click()
                page.waitForSelector("""form[data-preview-exchange-form] button[data-preview-top-level-submit]""")
                val exchangeForm = page.locator("""form[data-preview-exchange-form]""")
                exchangeForm.getAttribute("target") shouldBe null
                val unconsumedToken = page.locator("""form[data-preview-exchange-form] input[name="handoff"]""").inputValue()
                unconsumedToken.isNotBlank() shouldBe true
                page.locator("""button[data-preview-top-level-submit]""").isDisabled shouldBe false
                page.locator("""button[data-preview-top-level-submit]""").click()
                page.waitForURL("${fixture.previewOrigin}${seededPage.previewScope}")
                page.getByText("marker-1353-row-1").waitFor()
                val topLevelSinks = collectBrowserSinks(page, urls, referers, consoleAll)
                topLevelSinks shouldNotContain unconsumedToken
            } finally {
                page.unroute("**/js/pages-preview-exchange.js")
            }
        }
    }

    @Test
    @Suppress("LongMethod")
    fun `generated operator record forms verify error redisplay, checkbox parity, working vs published, and viewer refusal`() {
        val ws = PagesDeliveryBrowserFixture.WORKSPACE_ID
        val site = PagesDeliveryBrowserFixture.SITE_ID
        val basePath = "/pages-admin/$ws/sites/$site/types/faq/records"
        newHttpsContext().use { ctx ->
            addPlatformSessionCookies(ctx, fixture.buildAdminJwt())
            val page = ctx.newPage()
            val createResp = checkNotNull(page.navigate("${fixture.platformOrigin}$basePath/new"))
            createResp.status() shouldBe 200
            val initialKey = page.locator("""input[name="idempotency_key"]""").inputValue()
            initialKey.isNotBlank() shouldBe true

            // Invalid slug redisplays form with error alert, preserved hidden idempotency_key, and typed values.
            page.fill("#record-slug", "Bad Slug!")
            page.fill("#field-question", "First draft?")
            page.check("#field-featured")
            val invalidResp =
                page.waitForResponse({ r -> r.url().endsWith(basePath) && r.request().method() == "POST" }) {
                    page.locator("""[data-pages-record-form] form button[type="submit"]""").click()
                }
            invalidResp.status() shouldBe 400
            page.locator("[data-form-error]").waitFor()
            page.locator("[data-form-error]").isVisible shouldBe true
            page.locator("""input[name="idempotency_key"]""").inputValue() shouldBe initialKey
            page.locator("#field-question").inputValue() shouldBe "First draft?"
            page.locator("#field-featured").isChecked shouldBe true

            // Fix slug and toggle checkbox via keyboard Space + submit via keyboard Enter -> creates record!
            page.locator("#field-featured").focus()
            page.keyboard().press("Space") // uncheck
            page.locator("#field-featured").isChecked shouldBe false
            page.keyboard().press("Space") // re-check via keyboard
            page.locator("#field-featured").isChecked shouldBe true
            page.locator("#record-slug").focus()
            page.locator("#record-slug").fill("first-faq")
            page.keyboard().press("Enter")
            page.waitForURL("**$basePath/*")
            page.locator("[data-edit-revision]").innerText().trim() shouldBe "1"
            page.locator("[data-published-revision]").innerText().trim() shouldBe "null"
            page.locator("""[data-field-value="question"]""").innerText() shouldContain "First draft?"
            page.locator("""[data-field-value="featured"]""").innerText() shouldContain "true"

            val recordUrl = page.url()
            val createdId = recordUrl.substringAfterLast("/").substringBefore("?")
            // Idempotent operator retry: replay POST with the form's preserved hidden idempotency_key -> same record, 0 duplicates!
            val retryResp =
                ctx.request().post(
                    "${fixture.platformOrigin}$basePath",
                    RequestOptions
                        .create()
                        .setMaxRedirects(0)
                        .setHeader("Content-Type", "application/x-www-form-urlencoded")
                        .setData(
                            "_csrf=${PagesDeliveryBrowserFixture.CSRF_TOKEN}&idempotency_key=$initialKey&slug=first-faq" +
                                "&shape_version=FaqEntry@1&field_question=First+draft%3F&field_featured=true",
                        ),
                )
            try {
                retryResp.status() shouldBe 303
                retryResp.headers()["location"] shouldBe "$basePath/$createdId"
            } finally {
                retryResp.dispose()
            }
            val listResp = ctx.request().get("${fixture.platformOrigin}$basePath")
            try {
                listResp.status() shouldBe 200
                Regex("""href="$basePath/$createdId"""").findAll(listResp.text()).count() shouldBe 1
            } finally {
                listResp.dispose()
            }
            page.locator("[data-edit-revision]").innerText().trim() shouldBe "1"
            editPublishAndVerifyWorkingVsPublished(page, recordUrl)
            withdrawAndArchiveRecord(page, recordUrl)
        }
        verifyViewerRecordNegativeControl(basePath)
    }

    private fun addPlatformSessionCookies(
        ctx: BrowserContext,
        jwt: String,
    ) {
        ctx.addCookies(
            listOf(
                com.microsoft.playwright.options
                    .Cookie("dp_session", jwt)
                    .setUrl(fixture.platformOrigin),
                com.microsoft.playwright.options
                    .Cookie("dp_csrf", PagesDeliveryBrowserFixture.CSRF_TOKEN)
                    .setUrl(fixture.platformOrigin),
            ),
        )
    }

    private fun editPublishAndVerifyWorkingVsPublished(
        page: com.microsoft.playwright.Page,
        recordUrl: String,
    ) {
        // Edit rev 1 -> uncheck boolean checkbox (explicit false parity!) + update question.
        page.navigate("$recordUrl/edit")
        page.locator("""input[name="expected_revision"]""").inputValue() shouldBe "1"
        page.fill("#field-question", "Published v1?")
        page.uncheck("#field-featured")
        page.locator("""[data-pages-record-form] form button[type="submit"]""").click()
        page.waitForURL(recordUrl)
        page.locator("[data-edit-revision]").innerText().trim() shouldBe "2"
        page.locator("""[data-field-value="featured"]""").innerText() shouldContain "false"

        // Publish -> both working and published values visible at rev 2.
        page.navigate("$recordUrl/publish")
        page.locator("""[data-pages-record-confirm] form button[type="submit"]""").click()
        page.waitForURL(recordUrl)
        page.locator("[data-published-revision]").innerText().trim() shouldBe "2"
        page.locator("""[data-published-field-value="question"]""").innerText() shouldContain "Published v1?"

        // Edit rev 3 (after publish bumped edit_revision 2->3) -> working diverges to "Working v3?" while published stays "Published v1?".
        page.navigate("$recordUrl/edit")
        page.fill("#field-question", "Working v3?")
        page.locator("""[data-pages-record-form] form button[type="submit"]""").click()
        page.waitForURL(recordUrl)
        page.locator("[data-edit-revision]").innerText().trim() shouldBe "4"
        page.locator("""[data-field-value="question"]""").innerText() shouldContain "Working v3?"
        page.locator("""[data-published-field-value="question"]""").innerText() shouldContain "Published v1?"
    }

    private fun withdrawAndArchiveRecord(
        page: com.microsoft.playwright.Page,
        recordUrl: String,
    ) {
        page.navigate("$recordUrl/withdraw")
        page.locator("""[data-pages-record-confirm] form button[type="submit"]""").click()
        page.waitForURL(recordUrl)
        page.locator("[data-published-revision]").innerText().trim() shouldBe "null"

        page.navigate("$recordUrl/archive")
        page.locator("""[data-pages-record-confirm] form button[type="submit"]""").click()
        page.waitForURL(recordUrl)
        page.locator("[data-published-revision]").innerText().trim() shouldBe "null"
    }

    private fun verifyViewerRecordNegativeControl(basePath: String) {
        newHttpsContext().use { viewerCtx ->
            val viewerJwt = fixture.buildViewerJwt()
            addPlatformSessionCookies(viewerCtx, viewerJwt)
            val viewerPage = viewerCtx.newPage()
            val listResp = checkNotNull(viewerPage.navigate("${fixture.platformOrigin}$basePath"))
            listResp.status() shouldBe 403
            viewerPage.locator("[data-pages-records-list]").count() shouldBe 0
            viewerPage.locator("""a[href="$basePath/new"]""").count() shouldBe 0

            val postResp =
                viewerCtx.request().post(
                    "${fixture.platformOrigin}$basePath",
                    RequestOptions
                        .create()
                        .setHeader("Content-Type", "application/x-www-form-urlencoded")
                        .setHeader("Cookie", "dp_session=$viewerJwt; dp_csrf=${PagesDeliveryBrowserFixture.CSRF_TOKEN}")
                        .setData(
                            "_csrf=${PagesDeliveryBrowserFixture.CSRF_TOKEN}&slug=forbidden-slug" +
                                "&shape_version=FaqEntry@1&field_question=Nope",
                        ),
                )
            postResp.status() shouldBe 403
            postResp.text() shouldNotContain "data-pages-record-form"
        }
    }

    private fun collectBrowserSinks(
        page: com.microsoft.playwright.Page,
        urls: List<String>,
        referers: List<String>,
        consoleAll: List<String>,
    ): String {
        val domSinks =
            page.evaluate(
                """() => JSON.stringify({
                    href: window.location.href,
                    cookie: document.cookie,
                    local: Object.entries(window.localStorage),
                    session: Object.entries(window.sessionStorage),
                    name: window.name,
                    perf: performance.getEntries().map(e => e.name)
                })""",
            ) as String
        return listOf(domSinks, page.content(), urls.joinToString("\n"), referers.joinToString("\n"), consoleAll.joinToString("\n"))
            .joinToString("\n")
    }

    @Suppress("LongParameterList")
    private fun verifyHostDelivery(
        origin: String,
        entryPath: String,
        expectedCssPath: String,
        expectedRuntimePath: String,
        expectedLogoPath: String,
        isPreview: Boolean,
    ) {
        newHttpsContext().use { ctx ->
            val page = ctx.newPage()
            val consoleErrors = CopyOnWriteArrayList<String>()
            val seenCss = CopyOnWriteArrayList<Pair<String, ByteArray>>()
            val seenJs = CopyOnWriteArrayList<Pair<String, ByteArray>>()
            val seenLogo = CopyOnWriteArrayList<Pair<String, String>>()
            attachDeliveryListeners(page, expectedCssPath, expectedRuntimePath, expectedLogoPath, consoleErrors, seenCss, seenJs, seenLogo)

            val mintedSecrets =
                if (isPreview) {
                    performRealPreviewExchange(ctx, origin)
                } else {
                    emptyList()
                }
            installCspCollector(page)

            val response = checkNotNull(page.navigate("$origin$entryPath"))
            response.status() shouldBe 200
            assertDeliveredDocumentHeaders(response.headers(), isPreview)
            page.waitForLoadState()

            assertHeadOrderAndRuntime(page, origin, expectedRuntimePath, seenJs)
            assertLogoLoaded(seenLogo, origin, expectedLogoPath)
            assertCssPositiveControl(page, origin, expectedCssPath, seenCss)
            assertPagerBothEnds(page, mintedSecrets)
            assertZeroConsoleAndCspErrors(page, consoleErrors)
        }
        assertBlockedStylesheetNegativeControl(origin, entryPath, expectedCssPath, isPreview)
    }

    @Suppress("LongParameterList")
    private fun attachDeliveryListeners(
        page: com.microsoft.playwright.Page,
        expectedCssPath: String,
        expectedRuntimePath: String,
        expectedLogoPath: String,
        consoleErrors: MutableList<String>,
        seenCss: MutableList<Pair<String, ByteArray>>,
        seenJs: MutableList<Pair<String, ByteArray>>,
        seenLogo: MutableList<Pair<String, String>>,
    ) {
        page.onConsoleMessage { msg ->
            if (msg.type() == "error") consoleErrors += msg.text()
        }
        page.onResponse { resp ->
            val url = resp.url()
            if (url.endsWith(expectedCssPath) && resp.status() == 200) {
                resp.headers()["content-type"].orEmpty() shouldContain "text/css"
                seenCss += url to resp.body()
            }
            if (url.endsWith(expectedRuntimePath) && resp.status() == 200) {
                seenJs += url to resp.body()
            }
            if (url.endsWith(expectedLogoPath) && resp.status() == 200) {
                seenLogo += url to resp.headers()["content-type"].orEmpty()
            }
        }
    }

    private fun performRealPreviewExchange(
        ctx: BrowserContext,
        origin: String,
    ): List<String> {
        val handoff = fixture.mintPreviewHandoff(applicationContext, seededPage.pageId, seededPage.bodyHash)
        val exchangeResp =
            ctx.request().post(
                "$origin/preview/exchange",
                RequestOptions
                    .create()
                    .setMaxRedirects(0)
                    .setHeader("Content-Type", "application/x-www-form-urlencoded")
                    .setData("handoff=$handoff"),
            )
        exchangeResp.status() shouldBe 303
        exchangeResp.headers()["location"] shouldBe seededPage.previewScope
        val setCookie = requireNotNull(exchangeResp.headers()["set-cookie"]) { "Missing Set-Cookie on preview exchange" }
        setCookie shouldContain "${PagesMixedHandlers.PREVIEW_COOKIE_NAME}="
        setCookie shouldContain "Path=/preview"
        setCookie shouldContain "HttpOnly"
        setCookie shouldContain "Secure"
        setCookie shouldContain "SameSite=None"
        setCookie shouldContain "Partitioned"
        setCookie shouldNotContain "Domain="
        val cookieValue = setCookie.substringAfter("${PagesMixedHandlers.PREVIEW_COOKIE_NAME}=").substringBefore(';')
        return listOf(handoff, cookieValue)
    }

    private fun assertDeliveredDocumentHeaders(
        headers: Map<String, String>,
        isPreview: Boolean,
    ) {
        val csp = headers["content-security-policy"].orEmpty()
        headers["x-content-type-options"] shouldBe "nosniff"
        if (isPreview) {
            headers["cache-control"] shouldBe "private, no-store"
            headers["x-robots-tag"] shouldBe "noindex, nofollow"
            headers["referrer-policy"] shouldBe "no-referrer"
            csp shouldContain "frame-ancestors ${fixture.platformOrigin}"
            csp shouldContain "default-src 'none'"
        } else {
            headers["x-frame-options"] shouldBe "DENY"
            csp shouldBe PagesMixedHandlers.CUSTOMER_CSP
        }
    }

    private fun installCspCollector(page: com.microsoft.playwright.Page) {
        page.addInitScript(
            """(function() {
                window.__dpCspViolations = [];
                document.addEventListener('securitypolicyviolation', function(e) {
                    window.__dpCspViolations.push(e.violatedDirective + ':' + e.blockedURI);
                });
            })();""",
        )
    }

    private fun assertHeadOrderAndRuntime(
        page: com.microsoft.playwright.Page,
        origin: String,
        expectedRuntimePath: String,
        seenJs: List<Pair<String, ByteArray>>,
    ) {
        page.locator("[autofocus]").count() shouldBe 0
        page.locator("""meta[name="htmx-config"]""").count() shouldBe 1
        page.locator("script").count() shouldBe 1
        val metaBeforeScript =
            page.evaluate(
                """() => {
                    const meta = document.querySelector('meta[name="htmx-config"]');
                    const script = document.querySelector('script');
                    return !!(meta && script && (meta.compareDocumentPosition(script) & Node.DOCUMENT_POSITION_FOLLOWING));
                }""",
            )
        metaBeforeScript shouldBe true

        val htmxConfig =
            page.evaluate(
                """() => JSON.parse(document.querySelector('meta[name="htmx-config"]').getAttribute('content'))""",
            ) as Map<*, *>
        htmxConfig["includeIndicatorStyles"] shouldBe false
        htmxConfig["allowEval"] shouldBe false
        htmxConfig["allowScriptTags"] shouldBe false
        htmxConfig["historyEnabled"] shouldBe false
        (htmxConfig["historyCacheSize"] as Number).toInt() shouldBe 0
        htmxConfig["attributesToSettle"] shouldBe listOf("class", "width", "height")

        seenJs.size shouldBe 1
        seenJs.single().first shouldBe "$origin$expectedRuntimePath"
        PagesDeliveryBrowserFixture.sha256Hex(seenJs.single().second) shouldBe runtimeSha
        seenJs.single().second.contentEquals(runtimeBytes) shouldBe true
    }

    private fun assertLogoLoaded(
        seenLogo: List<Pair<String, String>>,
        origin: String,
        expectedLogoPath: String,
    ) {
        seenLogo.size shouldBe 1
        seenLogo.single().first shouldBe "$origin$expectedLogoPath"
        seenLogo.single().second shouldContain "image/png"
    }

    private fun assertCssPositiveControl(
        page: com.microsoft.playwright.Page,
        origin: String,
        expectedCssPath: String,
        seenCss: List<Pair<String, ByteArray>>,
    ) {
        seenCss.size shouldBe 1
        seenCss.single().first shouldBe "$origin$expectedCssPath"
        PagesDeliveryBrowserFixture.sha256Hex(seenCss.single().second) shouldBe sheetSha
        val accent =
            page.evaluate("() => getComputedStyle(document.documentElement).getPropertyValue('--dp-accent').trim()") as String
        accent shouldBe EXPECTED_ACCENT_HEX
        val pageMaxInline =
            page.evaluate("() => getComputedStyle(document.querySelector('.dp-page')).maxInlineSize") as String
        pageMaxInline shouldBe EXPECTED_PAGE_MAX_INLINE
    }

    private fun assertPagerBothEnds(
        page: com.microsoft.playwright.Page,
        mintedSecrets: List<String>,
    ) {
        page.locator("#dp-c-staff").textContent() shouldContain "marker-1353-row-1"
        page.locator("#dp-c-staff-next").count() shouldBe 1
        page.locator("#dp-c-staff-prev").count() shouldBe 0

        page.click("#dp-c-staff-next")
        page.waitForFunction(
            "() => document.activeElement && document.activeElement.id === 'dp-c-staff-h' && " +
                "document.querySelector('#dp-c-staff-next') === null && " +
                "document.querySelector('#dp-c-staff-prev') !== null",
        )
        page.locator("#dp-c-staff").textContent() shouldContain "marker-1353-row-2"
        assertSwapFocusAndHygiene(page, "Page 2", mintedSecrets)

        page.click("#dp-c-staff-prev")
        page.waitForFunction(
            "() => document.activeElement && document.activeElement.id === 'dp-c-staff-h' && " +
                "document.querySelector('#dp-c-staff-prev') === null && " +
                "document.querySelector('#dp-c-staff-next') !== null",
        )
        page.locator("#dp-c-staff").textContent() shouldContain "marker-1353-row-1"
        assertSwapFocusAndHygiene(page, "Page 1", mintedSecrets)
    }

    private fun assertSwapFocusAndHygiene(
        page: com.microsoft.playwright.Page,
        expectedHeading: String,
        mintedSecrets: List<String>,
    ) {
        page.locator("[autofocus]").count() shouldBe 1
        val info =
            page.evaluate(
                """() => {
                    const el = document.activeElement;
                    const readStorage = (s) => {
                        const out = {};
                        for (let i = 0; i < s.length; i++) {
                            const k = s.key(i);
                            out[k] = s.getItem(k);
                        }
                        return out;
                    };
                    return {
                        id: el ? el.id : null,
                        tag: el ? el.tagName : null,
                        cls: el ? el.className : null,
                        tabIndex: el ? el.getAttribute('tabindex') : null,
                        text: el ? el.textContent.trim() : null,
                        autofocus: el ? el.hasAttribute('autofocus') : false,
                        styles: document.querySelectorAll('style').length,
                        ls: readStorage(window.localStorage),
                        ss: readStorage(window.sessionStorage)
                    };
                }""",
            ) as Map<*, *>
        info["id"] shouldBe "dp-c-staff-h"
        info["tag"] shouldBe "H2"
        info["cls"] shouldBe "dp-result-heading"
        info["tabIndex"] shouldBe "-1"
        info["text"] shouldBe expectedHeading
        info["autofocus"] shouldBe true
        (info["styles"] as Number).toInt() shouldBe 0

        val ls = info["ls"] as Map<*, *>
        val ss = info["ss"] as Map<*, *>
        ls.size shouldBe 0
        ss.containsKey("htmx-history-cache") shouldBe false
        val storageText = (ls.entries + ss.entries).joinToString("\n") { "${it.key}=${it.value}" }
        storageText.contains("marker-1353-row-") shouldBe false
        for (secret in mintedSecrets) {
            storageText.contains(secret) shouldBe false
        }
    }

    private fun assertZeroConsoleAndCspErrors(
        page: com.microsoft.playwright.Page,
        consoleErrors: List<String>,
    ) {
        @Suppress("UNCHECKED_CAST")
        val pageCsp = page.evaluate("() => window.__dpCspViolations") as List<String>
        consoleErrors.shouldBeEmpty()
        pageCsp.shouldBeEmpty()
    }

    private fun assertBlockedStylesheetNegativeControl(
        origin: String,
        entryPath: String,
        expectedCssPath: String,
        isPreview: Boolean,
    ) {
        newHttpsContext().use { blockedCtx ->
            val page = blockedCtx.newPage()
            if (isPreview) performRealPreviewExchange(blockedCtx, origin)
            blockedCtx.route("**$expectedCssPath") { route: Route -> route.abort() }
            page.navigate("$origin$entryPath")
            page.waitForLoadState()
            val accent =
                page.evaluate("() => getComputedStyle(document.documentElement).getPropertyValue('--dp-accent').trim()") as String
            (accent == EXPECTED_ACCENT_HEX) shouldBe false
            val maxInline =
                page.evaluate("() => getComputedStyle(document.querySelector('.dp-page')).maxInlineSize") as String
            (maxInline == EXPECTED_PAGE_MAX_INLINE) shouldBe false
        }
    }

    private fun newHttpsContext(): BrowserContext = browser.newContext(Browser.NewContextOptions().setIgnoreHTTPSErrors(true))

    companion object {
        private const val THEME_SHEET_RESOURCE = "/co/datapipelines/styles/pages/v1/theme-light-neutral.css"
        private const val EXPECTED_ACCENT_HEX = "#3d4752"
        private const val EXPECTED_PAGE_MAX_INLINE = "1152px"

        private val fixture = PagesDeliveryBrowserFixture()

        internal fun secretsDir(): java.nio.file.Path = fixture.secretsDir

        @JvmStatic
        @DynamicPropertySource
        fun registerProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { fixture.postgres.jdbcUrl }
            registry.add("spring.datasource.username") { fixture.postgres.username }
            registry.add("spring.datasource.password") { fixture.postgres.password }
            registry.add("datapipelines.redis.host") { fixture.redis.host }
            registry.add("datapipelines.redis.port") { fixture.redis.getMappedPort(6379) }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.jwt.secret") { PagesDeliveryBrowserFixture.JWT_SECRET }
            registry.add("datapipelines.db.encryption-key") { PagesDeliveryBrowserFixture.DB_ENCRYPTION_KEY }
            registry.add("datapipelines.auth.local.enabled") { "true" }
            registry.add("datapipelines.auth.base-url") { fixture.platformOrigin }
            registry.add("datapipelines.org.currency.code") { "USD" }
            registry.add("datapipelines.pages.preview-origin") { fixture.previewOrigin }
            registry.add("datapipelines.pages.ingress-listeners") {
                "probe|probe|127.0.0.1|8080|127.0.0.1/32;external|external|0.0.0.0|8080|${fixture.edgeIp}/32"
            }
            registry.add("DP_PAGES_ADMISSION_MODE") { "enrolled" }
            registry.add("DP_PAGES_FLEET_CAPABILITIES_FILE") { fixture.fleetFile.toAbsolutePath().toString() }
            registry.add("DP_PAGES_FLEET_CAPABILITIES_SHA256") { fixture.fleetSha }
            registry.add("datapipelines.pages.installation-id") { PagesDeliveryBrowserFixture.INSTALLATION_ID.toString() }
            registry.add("datapipelines.pages.witness-target") {
                """{"kind":"directory","path":"${fixture.witnessDir.toAbsolutePath()}"}"""
            }
            registry.add("datapipelines.pages.enrollment-file") { fixture.enrollmentFile.toAbsolutePath().toString() }
            registry.add("DP_PAGES_INGRESS_FILE") { fixture.ingressFile.toAbsolutePath().toString() }
            registry.add("DP_PAGES_HANDOFF_PASSWORD_FILE") { fixture.handoffPwFile.toAbsolutePath().toString() }
            registry.add("DP_PAGES_PREVIEW_RECOVERY_FILE") { fixture.recoveryFile.toAbsolutePath().toString() }
        }
    }
}
