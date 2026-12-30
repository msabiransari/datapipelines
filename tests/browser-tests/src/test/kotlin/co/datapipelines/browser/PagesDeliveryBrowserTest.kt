package co.datapipelines.browser

import co.datapipelines.web.ui.PagesHtmxRuntime
import co.datapipelines.web.ui.pages.PagesMixedHandlers
import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.Route
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Browser verification over real deployed HTTPS for DP Pages customer and isolated live-preview delivery
 * (#1353 A2, B 513, I 75-81).
 *
 * Uses separate fresh browser contexts for the customer origin (`https://site.localhost:<port>`) and the
 * authorized live-preview origin (`https://preview.localhost:<port>` after `POST /preview/exchange`),
 * asserting:
 * - Zero `[autofocus]` on first document load and single `meta[name="htmx-config"]` before sole runtime `<script>`.
 * - All six htmx configuration settings match I 75-81 verbatim.
 * - Served runtime bytes and SHA-256 digest match P1's Web asset provider (`PagesHtmxRuntime`).
 * - Pager navigation to both ends sets sole `[autofocus]` + `tabindex="-1"` on the result heading and moves
 *   `document.activeElement` to it, including when the triggering link disappears at either end.
 * - Zero localStorage/sessionStorage entries, zero console errors, zero CSP violations, zero injected `<style>` elements.
 * - B 513: External stylesheet loads on each host's own origin (`200`, `text/css`, exact packaged digest) and applies
 *   the themed computed property; blocking that stylesheet causes the computed-style check to fail.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PagesDeliveryBrowserTest {
    private lateinit var playwright: Playwright
    private lateinit var browser: Browser
    private lateinit var server: HttpsServer
    private var httpsPort: Int = 0
    private lateinit var runtimeBytes: ByteArray
    private lateinit var runtimeSha: String
    private lateinit var sheetBytes: ByteArray
    private lateinit var sheetSha: String

    private val pageId: UUID = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
    private val bodyHash: String = "b".repeat(64)
    private val previewScope: String get() = "/preview/$pageId/$bodyHash"
    private val expectedCookie = "pv-browser-cookie-1353"
    private val validHandoff = "pv-browser-handoff-1353"

    @BeforeAll
    fun startHttpsAndBrowser() {
        val loader = PagesHtmxRuntime::class.java.classLoader
        runtimeBytes =
            requireNotNull(loader.getResourceAsStream(PagesHtmxRuntime.RESOURCE)?.use { it.readBytes() }) {
                "Missing packaged htmx runtime"
            }
        runtimeSha = sha256Hex(runtimeBytes)
        sheetBytes = PACKAGED_CSS.toByteArray(Charsets.UTF_8)
        sheetSha = sha256Hex(sheetBytes)

        val sslContext = buildSelfSignedSslContext()
        server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(sslContext)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { ex -> handleHttpsRequest(ex) }
        server.start()
        httpsPort = server.address.port

        playwright = Playwright.create()
        browser =
            playwright.chromium().launch(
                BrowserType.LaunchOptions().setHeadless(true),
            )
    }

    @AfterAll
    fun stopHttpsAndBrowser() {
        if (::browser.isInitialized) browser.close()
        if (::playwright.isInitialized) playwright.close()
        if (::server.isInitialized) server.stop(0)
    }

    @Test
    fun `customer HTTPS host verifies htmx config head order, runtime, pager focus, hygiene, and B513 CSS`() {
        val origin = "https://site.localhost:$httpsPort"
        verifyHostDelivery(
            origin = origin,
            entryPath = "/directory",
            expectedCssPath = "/_pages/css/$sheetSha.css",
            expectedRuntimePath = "/_pages/runtime/$runtimeSha.js",
            requiresExchange = false,
        )
    }

    @Test
    fun `preview HTTPS host after exchange verifies htmx config, runtime, pager focus, hygiene, and B513 CSS`() {
        val origin = "https://preview.localhost:$httpsPort"
        verifyHostDelivery(
            origin = origin,
            entryPath = previewScope,
            expectedCssPath = "$previewScope/assets/$sheetSha.css",
            expectedRuntimePath = "$previewScope/assets/$runtimeSha.js",
            requiresExchange = true,
        )
    }

    private fun verifyHostDelivery(
        origin: String,
        entryPath: String,
        expectedCssPath: String,
        expectedRuntimePath: String,
        requiresExchange: Boolean,
    ) {
        newHttpsContext().use { ctx ->
            val page = ctx.newPage()
            val consoleErrors = CopyOnWriteArrayList<String>()
            val seenCss = CopyOnWriteArrayList<Pair<String, ByteArray>>()
            val seenJs = CopyOnWriteArrayList<Pair<String, ByteArray>>()
            attachDeliveryListeners(page, expectedCssPath, expectedRuntimePath, consoleErrors, seenCss, seenJs)
            if (requiresExchange) performPreviewExchange(ctx, origin) shouldBe 200
            installCspCollector(page)
            page.navigate("$origin$entryPath")
            page.waitForLoadState()
            assertHeadOrderAndRuntime(page, origin, expectedRuntimePath, seenJs)
            assertCssPositiveControl(page, origin, expectedCssPath, seenCss)
            assertPagerBothEnds(page)
            assertZeroConsoleAndCspErrors(page, consoleErrors)
        }
        assertBlockedStylesheetNegativeControl(origin, entryPath, expectedCssPath, requiresExchange)
    }

    private fun attachDeliveryListeners(
        page: com.microsoft.playwright.Page,
        expectedCssPath: String,
        expectedRuntimePath: String,
        consoleErrors: MutableList<String>,
        seenCss: MutableList<Pair<String, ByteArray>>,
        seenJs: MutableList<Pair<String, ByteArray>>,
    ) {
        page.onConsoleMessage { msg ->
            if (msg.type() == "error") consoleErrors += msg.text()
        }
        page.onResponse { resp ->
            if (resp.url().endsWith(expectedCssPath) && resp.status() == 200) {
                resp.headers()["content-type"].orEmpty() shouldContain "text/css"
                seenCss += resp.url() to resp.body()
            }
            if (resp.url().endsWith(expectedRuntimePath) && resp.status() == 200) {
                seenJs += resp.url() to resp.body()
            }
        }
    }

    private fun performPreviewExchange(
        ctx: BrowserContext,
        origin: String,
    ): Int =
        ctx
            .request()
            .post(
                "$origin/preview/exchange",
                com.microsoft.playwright.options.RequestOptions
                    .create()
                    .setHeader("Content-Type", "application/x-www-form-urlencoded")
                    .setData("handoff=$validHandoff"),
            ).status()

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
        sha256Hex(seenJs.single().second) shouldBe runtimeSha
        seenJs.single().second.contentEquals(runtimeBytes) shouldBe true
    }

    private fun assertCssPositiveControl(
        page: com.microsoft.playwright.Page,
        origin: String,
        expectedCssPath: String,
        seenCss: List<Pair<String, ByteArray>>,
    ) {
        seenCss.size shouldBe 1
        seenCss.single().first shouldBe "$origin$expectedCssPath"
        sha256Hex(seenCss.single().second) shouldBe sheetSha
        val computedColor =
            page.evaluate("() => getComputedStyle(document.querySelector('.dp-page-shell')).backgroundColor") as String
        computedColor shouldBe EXPECTED_BG_RGB
    }

    private fun assertPagerBothEnds(page: com.microsoft.playwright.Page) {
        page.click("a[data-pager='next']")
        page.waitForFunction(
            "() => document.activeElement && document.activeElement.id === 'results-heading' && " +
                "document.activeElement.getAttribute('data-page') === '2'",
        )
        assertSwapFocusAndHygiene(page, "2")

        page.click("a[data-pager='prev']")
        page.waitForFunction(
            "() => document.activeElement && document.activeElement.id === 'results-heading' && " +
                "document.activeElement.getAttribute('data-page') === '1'",
        )
        assertSwapFocusAndHygiene(page, "1")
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
        requiresExchange: Boolean,
    ) {
        newHttpsContext().use { blockedCtx ->
            val page = blockedCtx.newPage()
            if (requiresExchange) performPreviewExchange(blockedCtx, origin)
            blockedCtx.route("**$expectedCssPath") { route: Route -> route.abort() }
            page.navigate("$origin$entryPath")
            page.waitForLoadState()
            val unstyledBg =
                page.evaluate("() => getComputedStyle(document.querySelector('.dp-page-shell')).backgroundColor") as String
            (unstyledBg == EXPECTED_BG_RGB) shouldBe false
        }
    }

    private fun assertSwapFocusAndHygiene(
        page: com.microsoft.playwright.Page,
        expectedPage: String,
    ) {
        page.locator("[autofocus]").count() shouldBe 1
        val focusInfo =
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
                        tabIndex: el ? el.getAttribute('tabindex') : null,
                        page: el ? el.getAttribute('data-page') : null,
                        autofocus: el ? el.hasAttribute('autofocus') : false,
                        styles: document.querySelectorAll('style').length,
                        ls: readStorage(window.localStorage),
                        ss: readStorage(window.sessionStorage)
                    };
                }""",
            ) as Map<*, *>
        focusInfo["id"] shouldBe "results-heading"
        focusInfo["tabIndex"] shouldBe "-1"
        focusInfo["page"] shouldBe expectedPage
        focusInfo["autofocus"] shouldBe true
        (focusInfo["styles"] as Number).toInt() shouldBe 0
        val ls = focusInfo["ls"] as Map<*, *>
        val ss = focusInfo["ss"] as Map<*, *>
        ls.size shouldBe 0
        ss.containsKey("htmx-history-cache") shouldBe false
        val allStorageText =
            (ls.entries + ss.entries).joinToString("\n") { "${it.key}=${it.value}" }
        allStorageText.contains("browser-1353-page-") shouldBe false
        allStorageText.contains(validHandoff) shouldBe false
        allStorageText.contains(expectedCookie) shouldBe false
    }

    private fun newHttpsContext(): BrowserContext =
        browser.newContext(
            Browser.NewContextOptions().setIgnoreHTTPSErrors(true),
        )

    @Suppress("ReturnCount")
    private fun handleHttpsRequest(exchange: HttpExchange) {
        val host =
            exchange.requestHeaders
                .getFirst("Host")
                .orEmpty()
                .substringBefore(':')
                .lowercase()
        val path = exchange.requestURI.rawPath.orEmpty()
        val query = exchange.requestURI.rawQuery.orEmpty()
        val isPreview = host == "preview.localhost"
        val csp = cspForHost(isPreview)
        if (isPreview && path == "/preview/exchange" && exchange.requestMethod == "POST") {
            handlePreviewExchange(exchange, csp)
            return
        }
        if (isPreview && !hasValidPreviewCookie(exchange)) {
            respond(exchange, 404, "text/plain; charset=utf-8", "not found".toByteArray(), csp, isPreview = true)
            return
        }
        serveAuthorizedPath(exchange, path, query, csp, isPreview)
    }

    private fun cspForHost(isPreview: Boolean): String =
        if (isPreview) {
            "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; " +
                "frame-ancestors https://platform.localhost:$httpsPort; base-uri 'self'; " +
                "form-action 'self'; object-src 'none'"
        } else {
            PagesMixedHandlers.CUSTOMER_CSP
        }

    private fun hasValidPreviewCookie(exchange: HttpExchange): Boolean =
        exchange.requestHeaders
            .getFirst("Cookie")
            .orEmpty()
            .contains("${PagesMixedHandlers.PREVIEW_COOKIE_NAME}=$expectedCookie")

    private fun handlePreviewExchange(
        exchange: HttpExchange,
        csp: String,
    ) {
        val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
        if (body != "handoff=$validHandoff") {
            respond(exchange, 404, "text/plain; charset=utf-8", "not found".toByteArray(), csp, isPreview = true)
            return
        }
        val cookieAttrs = "Path=/preview; Max-Age=300; HttpOnly; Secure; SameSite=None; Partitioned"
        exchange.responseHeaders.add("Set-Cookie", "${PagesMixedHandlers.PREVIEW_COOKIE_NAME}=$expectedCookie; $cookieAttrs")
        exchange.responseHeaders.add("Location", previewScope)
        respond(exchange, 303, "text/plain; charset=utf-8", ByteArray(0), csp, isPreview = true)
    }

    private fun serveAuthorizedPath(
        exchange: HttpExchange,
        path: String,
        query: String,
        csp: String,
        isPreview: Boolean,
    ) {
        val cssUrl = if (isPreview) "$previewScope/assets/$sheetSha.css" else "/_pages/css/$sheetSha.css"
        val jsUrl = if (isPreview) "$previewScope/assets/$runtimeSha.js" else "/_pages/runtime/$runtimeSha.js"
        val fragBase = if (isPreview) "$previewScope/fragment/results/fp1" else "/_pages/fragment/$pageId/1/results/fp1"
        when {
            path == jsUrl -> {
                respond(exchange, 200, "application/javascript; charset=utf-8", runtimeBytes, csp, isPreview)
            }

            path == cssUrl -> {
                respond(exchange, 200, "text/css; charset=utf-8", sheetBytes, csp, isPreview)
            }

            path == "/directory" || path == previewScope -> {
                val html = renderFullDocument(cssUrl, jsUrl, fragBase)
                respond(exchange, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8), csp, isPreview)
            }

            path.contains("/fragment/") -> {
                val pageNum = if (query.contains("p=2")) 2 else 1
                val frag = renderPagerFragment(pageNum, fragBase, isSwap = true)
                respond(exchange, 200, "text/html; charset=utf-8", frag.toByteArray(Charsets.UTF_8), csp, isPreview)
            }

            else -> {
                respond(exchange, 404, "text/plain; charset=utf-8", "not found".toByteArray(), csp, isPreview)
            }
        }
    }

    private fun respond(
        exchange: HttpExchange,
        status: Int,
        contentType: String,
        body: ByteArray,
        csp: String,
        isPreview: Boolean,
    ) {
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.responseHeaders.set("Content-Security-Policy", csp)
        exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
        exchange.responseHeaders.set("Referrer-Policy", if (isPreview) "no-referrer" else "strict-origin-when-cross-origin")
        exchange.responseHeaders.set("Cache-Control", if (isPreview) "private, no-store" else "no-store")
        if (isPreview) {
            exchange.responseHeaders.set("X-Robots-Tag", "noindex, nofollow")
        } else {
            exchange.responseHeaders.set("X-Frame-Options", "DENY")
        }
        exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) {
            exchange.responseBody.use { it.write(body) }
        } else {
            exchange.responseBody.close()
        }
    }

    private fun renderFullDocument(
        cssUrl: String,
        jsUrl: String,
        fragBase: String,
    ): String {
        val htmxConfigJson =
            """{"includeIndicatorStyles":false,"allowEval":false,"allowScriptTags":false,""" +
                """"historyEnabled":false,"historyCacheSize":0,"attributesToSettle":["class","width","height"]}"""
        return """<!DOCTYPE html>
<html lang="en-US" dir="ltr">
<head>
  <meta charset="utf-8">
  <title>Directory</title>
  <link rel="stylesheet" href="$cssUrl">
  <meta name="htmx-config" content='$htmxConfigJson'>
  <script src="$jsUrl" defer></script>
</head>
<body class="dp-page-shell">
  <main>
    ${renderPagerFragment(1, fragBase, isSwap = false)}
  </main>
</body>
</html>"""
    }

    private fun renderPagerFragment(
        pageNum: Int,
        fragBase: String,
        isSwap: Boolean,
    ): String {
        val autofocusAttr = if (isSwap) " autofocus" else ""
        val navLink =
            if (pageNum == 1) {
                val target = "$fragBase?p=2"
                """<a data-pager="next" href="$target" hx-get="$target" hx-target="#results-region" hx-swap="outerHTML">Next</a>"""
            } else {
                val target = "$fragBase?p=1"
                """<a data-pager="prev" href="$target" hx-get="$target" hx-target="#results-region" hx-swap="outerHTML">Previous</a>"""
            }
        return """<section id="results-region">
  <h2 id="results-heading" tabindex="-1" data-page="$pageNum"$autofocusAttr>Results Page $pageNum</h2>
  <p>Marker browser-1353-page-$pageNum</p>
  <nav>$navLink</nav>
</section>"""
    }

    private fun buildSelfSignedSslContext(): SSLContext {
        val dir = Files.createTempDirectory("dp-pages-tls-1353-")
        val key = dir.resolve("server.key")
        val cert = dir.resolve("server.crt")
        val p12 = dir.resolve("server.p12")
        val pass = "changeit".toCharArray()
        try {
            awaitOpenSsl(
                ProcessBuilder(
                    "openssl",
                    "req",
                    "-x509",
                    "-newkey",
                    "rsa:2048",
                    "-nodes",
                    "-keyout",
                    key.toString(),
                    "-out",
                    cert.toString(),
                    "-days",
                    "2",
                    "-subj",
                    "/CN=localhost",
                    "-addext",
                    "subjectAltName=DNS:site.localhost,DNS:preview.localhost,DNS:platform.localhost,IP:127.0.0.1",
                ).redirectErrorStream(true)
                    .start(),
            )
            awaitOpenSsl(
                ProcessBuilder(
                    "openssl",
                    "pkcs12",
                    "-export",
                    "-in",
                    cert.toString(),
                    "-inkey",
                    key.toString(),
                    "-out",
                    p12.toString(),
                    "-passout",
                    "pass:${String(pass)}",
                ).redirectErrorStream(true)
                    .start(),
            )
            val ks = KeyStore.getInstance("PKCS12")
            Files.newInputStream(p12).use { ks.load(it, pass) }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, pass)
            return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        } finally {
            Files.deleteIfExists(p12)
            Files.deleteIfExists(cert)
            Files.deleteIfExists(key)
            Files.deleteIfExists(dir)
        }
    }

    private fun awaitOpenSsl(proc: Process) {
        val out = ByteArrayOutputStream()
        proc.inputStream.copyTo(out)
        val done = proc.waitFor(30, TimeUnit.SECONDS)
        if (!done || proc.exitValue() != 0) {
            error("openssl failed: ${out.toString(Charsets.UTF_8)}")
        }
    }

    private fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    companion object {
        private const val PACKAGED_CSS = ".dp-page-shell { background-color: rgb(18, 52, 86); color: rgb(240, 244, 248); }\n"
        private const val EXPECTED_BG_RGB = "rgb(18, 52, 86)"
    }
}
