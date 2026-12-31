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
    fun `previewExchangeRedaction - exchange leaks zero handoff tokens across URLs, referer, console, storage, and cookies`() {
        newHttpsContext().use { ctx ->
            val page = ctx.newPage()
            val urls = CopyOnWriteArrayList<String>()
            val referers = CopyOnWriteArrayList<String>()
            val consoleAll = CopyOnWriteArrayList<String>()
            page.onRequest { req ->
                urls += req.url()
                req.headers()["referer"]?.let { referers += it }
            }
            page.onConsoleMessage { msg -> consoleAll += msg.text() }

            val mintedSecrets = performRealPreviewExchange(ctx, fixture.previewOrigin)
            val resp = checkNotNull(page.navigate("${fixture.previewOrigin}${seededPage.previewScope}"))
            resp.status() shouldBe 200
            page.waitForLoadState()

            val localDump =
                page.evaluate("() => JSON.stringify(Object.entries(window.localStorage))") as String
            val sessionDump =
                page.evaluate("() => JSON.stringify(Object.entries(window.sessionStorage))") as String
            localDump shouldBe "[]"

            val html = page.content()
            val cookies = ctx.cookies()
            val previewCookie = cookies.single { it.name == PagesMixedHandlers.PREVIEW_COOKIE_NAME }
            previewCookie.httpOnly shouldBe true
            previewCookie.secure shouldBe true
            previewCookie.path shouldBe "/preview"
            previewCookie.domain.startsWith(".") shouldBe false

            for (secret in mintedSecrets) {
                page.url() shouldNotContain secret
                html shouldNotContain secret
                localDump shouldNotContain secret
                sessionDump shouldNotContain secret
                urls.joinToString("\n") shouldNotContain secret
                referers.joinToString("\n") shouldNotContain secret
                consoleAll.joinToString("\n") shouldNotContain secret
            }
        }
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
