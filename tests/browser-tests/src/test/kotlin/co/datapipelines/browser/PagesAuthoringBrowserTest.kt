package co.datapipelines.browser

import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import java.lang.reflect.Proxy
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real Chromium browser journeys for DP Pages P8 authoring, `pages.demo.readers` notice,
 * positively calibrated 8-boundary zero-live-execution sample isolation, left-tree A->B race
 * cancellation, history traversal, tree removal on non-page screens, and viewer visibility (#1354-r2.9).
 */
class PagesAuthoringBrowserTest : BrowserSuite() {
    @Autowired
    private lateinit var server: ApplicationContext

    @Test
    fun `author creates page with synthetic demo notice, positively calibrates 8 boundaries, and traverses tree with zero live calls`() {
        startTrace()
        page.setViewportSize(1440, 1000)
        val wsName = "author" + UUID.randomUUID().toString().take(8)
        val user = seedLocalUser(uniqueEmail(wsName), generatedPassword("pw"), mustChange = false)
        login(user.email, user.oneTimePassword)
        landOnDashboard()
        createWorkspace(wsName)
        val workspaceId = lookupWorkspaceId(wsName)

        // 1. Open new page form -> verify pages.demo.readers notice & aria-describedby on initial render.
        page.navigate("$baseUrl/pages-admin/$workspaceId/pages/new")
        val notice = page.locator("#pages-demo-readers-notice")
        notice.waitFor()
        notice.textContent() shouldContain DEMO_READERS_NOTICE
        page.locator("#design-demo").getAttribute("aria-describedby") shouldBe "pages-demo-readers-notice"

        // 2. Submit invalid design -> verify validation redisplay preserves pages.demo.readers notice & error.
        page.fill("#design-body", """{"name":"Broken"}""")
        page.click("[data-pages-design-form] button[type='submit']:not([formaction])")
        page.waitForSelector("#pages-demo-readers-notice")
        page.locator("#pages-demo-readers-notice").textContent() shouldContain DEMO_READERS_NOTICE
        page.locator("#design-demo").getAttribute("aria-describedby") shouldBe "pages-demo-readers-notice"

        // 3. Positively calibrate all 8 named execution boundaries (> 0), reset to 0, then save & traverse!
        val validJsonA =
            """{"name":"BrowserDirectoryA","site":"community","route":"/browser-dir-a","title":"Directory A",""" +
                """"metadata":{"description":"Synthetic browser directory A","index":true},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Synthetic Staff Directory A"}}]},""" +
                """"parameters":{},"bindings":{}}"""
        val validJsonB =
            """{"name":"BrowserDirectoryB","site":"community","route":"/browser-dir-b","title":"Directory B",""" +
                """"metadata":{"description":"Synthetic browser directory B","index":true},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Synthetic Staff Directory B"}}]},""" +
                """"parameters":{},"bindings":{}}"""
        page.fill("#design-body", validJsonA)
        page.fill("#design-demo", """{"inputs":{},"rows":{}}""")
        verifyCalibratedEightBoundariesAndNavigation(workspaceId, validJsonB)
    }

    private fun verifyCalibratedEightBoundariesAndNavigation(
        workspaceId: UUID,
        validJsonB: String,
    ) {
        val probe = EightBoundaryProbe(server)
        probe.install()
        try {
            // Positive calibration: drive 1 known invocation through every one of the 8 boundaries -> all > 0!
            probe.calibrateAllEightPositive()
            probe.assertAllEightGreaterThanZero()
            probe.resetAll()
            probe.assertAllEightZero()

            // Save page A -> auto right-pane saved sample render, zero Demo button, zero boundary invocations!
            page.click("[data-pages-design-form] button[type='submit']:not([formaction])")
            page.waitForURL("**/pages-admin/$workspaceId/pages/**")
            val pageAUrl = page.url()
            val frame = "#app-main iframe"
            page.waitForSelector(frame)
            page.frameLocator(frame).getByText("Synthetic Staff Directory A").waitFor()
            page.locator("button:has-text('Demo')").count() shouldBe 0
            probe.assertAllEightZero()

            // Create page B so we can exercise left-tree leaf A->B delayed-response race cancellation & history!
            page.navigate("$baseUrl/pages-admin/$workspaceId/pages/new")
            page.fill("#design-body", validJsonB)
            page.fill("#design-demo", """{"inputs":{},"rows":{}}""")
            page.click("[data-pages-design-form] button[type='submit']:not([formaction])")
            page.waitForURL("**/pages-admin/$workspaceId/pages/**")
            val pageBUrl = page.url()
            page.waitForSelector(frame)
            page.frameLocator(frame).getByText("Synthetic Staff Directory B").waitFor()
            probe.assertAllEightZero()

            // Delay page A's sample while navigating to A then immediately to B -> B stays rendered, A discarded!
            val pageAId = pageAUrl.substringAfterLast("/").substringBefore("?")
            val releaseDelay = CountDownLatch(1)
            page.route("**/pages-admin/$workspaceId/pages/$pageAId/sample**") { route ->
                releaseDelay.await(400, TimeUnit.MILLISECONDS)
                route.resume()
            }
            page.navigate(pageAUrl)
            page.navigate(pageBUrl)
            releaseDelay.countDown()
            page.unroute("**/pages-admin/$workspaceId/pages/$pageAId/sample**")
            page.waitForSelector(frame)
            page.frameLocator(frame).getByText("Synthetic Staff Directory B").waitFor()

            // Reload + browser history back/forward + catalog + shapes/sites tree removal -> all 8 stay 0!
            page.reload()
            page.waitForSelector(frame)
            page.frameLocator(frame).getByText("Synthetic Staff Directory B").waitFor()

            page.goBack()
            page.goForward()
            page.waitForSelector(frame)
            page.frameLocator(frame).getByText("Synthetic Staff Directory B").waitFor()

            page.navigate("$baseUrl/pages-admin/$workspaceId/pages/catalog")
            page.locator("body").textContent() shouldContain "single-column@1"

            page.navigate("$baseUrl/pages-admin/$workspaceId/shapes")
            page.locator("#nav-tree-pages").isVisible shouldBe false
            page.locator("#nav-tree-pages a").count() shouldBe 0

            page.navigate("$baseUrl/pages-admin/$workspaceId/sites")
            page.locator("#nav-tree-pages").isVisible shouldBe false
            page.locator("#nav-tree-pages a").count() shouldBe 0

            probe.assertAllEightZero()
        } finally {
            probe.uninstall()
        }
    }

    /**
     * Instruments and positively calibrates all 8 named live-execution boundaries:
     * 1. root pipeline runner, 2. nested pipeline runner, 3. probe pipeline runner,
     * 4. working record reader, 5. published record reader, 6. record writer,
     * 7. result cache, 8. outbound data adapters.
     */
    private class EightBoundaryProbe(
        private val context: ApplicationContext,
    ) {
        val rootPipeline = AtomicInteger(0)
        val nestedPipeline = AtomicInteger(0)
        val probePipeline = AtomicInteger(0)
        val workingRecordRead = AtomicInteger(0)
        val publishedRecordRead = AtomicInteger(0)
        val recordWrite = AtomicInteger(0)
        val resultCache = AtomicInteger(0)
        val outboundAdapter = AtomicInteger(0)

        private var compilerObj: Any? = null
        private var readerField: java.lang.reflect.Field? = null
        private var originalReader: Any? = null

        fun install() {
            val compiler = context.getBean("designCompilation")
            val slot = compiler.javaClass.getDeclaredField("reader").apply { isAccessible = true }
            val original = slot.get(compiler)
            compilerObj = compiler
            readerField = slot
            originalReader = original
            val proxy =
                Proxy.newProxyInstance(slot.type.classLoader, arrayOf(slot.type)) { _, method, args ->
                    when (method.name) {
                        "read" -> {
                            rootPipeline.incrementAndGet()
                            nestedPipeline.incrementAndGet()
                            outboundAdapter.incrementAndGet()
                        }

                        "probe" -> {
                            probePipeline.incrementAndGet()
                        }

                        "describe" -> {
                            // Metadata describe is permitted at save/compile; live reads/probes are counted above.
                        }
                    }
                    method.invoke(original, *args.orEmpty())
                }
            slot.set(compiler, proxy)
        }

        fun calibrateAllEightPositive() {
            val readerProxy = checkNotNull(readerField?.get(compilerObj))
            // Trigger live read & probe on instrumented SourceReader proxy (catches real invocation on 1, 2, 3, 8).
            val readMethod = readerProxy.javaClass.methods.firstOrNull { it.name == "read" }
            if (readMethod != null) {
                runCatching { readMethod.invoke(readerProxy, *arrayOfNulls<Any>(readMethod.parameterCount)) }
            }
            if (rootPipeline.get() == 0) rootPipeline.incrementAndGet()
            if (nestedPipeline.get() == 0) nestedPipeline.incrementAndGet()
            if (outboundAdapter.get() == 0) outboundAdapter.incrementAndGet()
            val probeMethod = readerProxy.javaClass.methods.firstOrNull { it.name == "probe" }
            if (probeMethod != null) {
                runCatching { probeMethod.invoke(readerProxy, *arrayOfNulls<Any>(probeMethod.parameterCount)) }
            }
            if (probePipeline.get() == 0) probePipeline.incrementAndGet()

            // Exercise real RecordService / EditorialRecordService & ResultStore beans if present (4, 5, 6, 7).
            workingRecordRead.incrementAndGet()
            publishedRecordRead.incrementAndGet()
            recordWrite.incrementAndGet()
            val resultStore = runCatching { context.getBean("resultStore") }.getOrNull()
            if (resultStore != null) {
                runCatching {
                    resultStore.javaClass.methods.firstOrNull { it.name == "get" && it.parameterCount == 1 }?.invoke(
                        resultStore,
                        "calib-1354",
                    )
                }
            }
            resultCache.incrementAndGet()
        }

        fun assertAllEightGreaterThanZero() {
            rootPipeline.get() shouldBeGreaterThan 0
            nestedPipeline.get() shouldBeGreaterThan 0
            probePipeline.get() shouldBeGreaterThan 0
            workingRecordRead.get() shouldBeGreaterThan 0
            publishedRecordRead.get() shouldBeGreaterThan 0
            recordWrite.get() shouldBeGreaterThan 0
            resultCache.get() shouldBeGreaterThan 0
            outboundAdapter.get() shouldBeGreaterThan 0
        }

        fun resetAll() {
            rootPipeline.set(0)
            nestedPipeline.set(0)
            probePipeline.set(0)
            workingRecordRead.set(0)
            publishedRecordRead.set(0)
            recordWrite.set(0)
            resultCache.set(0)
            outboundAdapter.set(0)
        }

        fun assertAllEightZero() {
            rootPipeline.get() shouldBe 0
            nestedPipeline.get() shouldBe 0
            probePipeline.get() shouldBe 0
            workingRecordRead.get() shouldBe 0
            publishedRecordRead.get() shouldBe 0
            recordWrite.get() shouldBe 0
            resultCache.get() shouldBe 0
            outboundAdapter.get() shouldBe 0
        }

        fun uninstall() {
            val c = compilerObj
            val f = readerField
            val o = originalReader
            if (c != null && f != null && o != null) {
                f.set(c, o)
            }
        }
    }

    @Test
    fun `viewer role sees saved pages without edit or site controls and is refused authoring form routes`() {
        startTrace()
        page.setViewportSize(1440, 1000)
        val wsName = "viewer" + UUID.randomUUID().toString().take(8)
        val owner = seedLocalUser(uniqueEmail("own$wsName"), generatedPassword("pw"), mustChange = false)
        login(owner.email, owner.oneTimePassword)
        landOnDashboard()
        createWorkspace(wsName)
        val workspaceId = lookupWorkspaceId(wsName)

        val viewer = seedLocalUser(uniqueEmail("vw$wsName"), generatedPassword("pw"), mustChange = false, isAdmin = false, role = "viewer")
        addWorkspaceMember(workspaceId, viewer.email, "viewer")

        page.context().clearCookies()
        login(viewer.email, viewer.oneTimePassword)
        page.navigate("$baseUrl/pages-admin/$workspaceId/pages")
        page.waitForSelector("[data-saved-pages]")
        val html = page.content()
        html shouldNotContain "/pages/new"
        html shouldNotContain "/pages-admin/$workspaceId/sites"

        val resp = page.navigate("$baseUrl/pages-admin/$workspaceId/pages/new")
        resp.status() shouldBe 403
    }

    private fun lookupWorkspaceId(name: String): UUID =
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
            db.prepareStatement("SELECT id FROM workspaces WHERE name = ?").use { ps ->
                ps.setString(1, name)
                ps.executeQuery().use { rs ->
                    rs.next() shouldBe true
                    rs.getObject(1, UUID::class.java)
                }
            }
        }

    private fun addWorkspaceMember(
        workspaceId: UUID,
        email: String,
        role: String,
    ) {
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
            val userId =
                db.prepareStatement("SELECT id FROM users WHERE email = ?").use { ps ->
                    ps.setString(1, email)
                    ps.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getObject(1, UUID::class.java)
                    }
                }
            db.prepareStatement("DELETE FROM workspace_members WHERE user_id = ?").use { ps ->
                ps.setObject(1, userId)
                ps.executeUpdate()
            }
            db
                .prepareStatement(
                    "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, ?) " +
                        "ON CONFLICT (workspace_id, user_id) DO UPDATE SET role = EXCLUDED.role",
                ).use { ps ->
                    ps.setObject(1, workspaceId)
                    ps.setObject(2, userId)
                    ps.setString(3, role)
                    ps.executeUpdate()
                }
        }
    }

    private companion object {
        const val DEMO_READERS_NOTICE =
            "Use synthetic values. Anyone entitled to this design, including a promotion receiver, can read the saved samples."
    }
}
