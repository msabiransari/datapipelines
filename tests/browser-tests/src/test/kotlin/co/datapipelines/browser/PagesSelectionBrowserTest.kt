package co.datapipelines.browser

import co.datapipelines.web.config.PagesEditorialBoundaryProbe
import com.microsoft.playwright.Route
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class PagesSelectionBrowserTest : BrowserSuite() {
    @Test
    fun `selecting a saved version replaces the sandbox and keeps the workspace tree mounted`() {
        val detail = openSavedPages()
        val leaf = "#nav-tree-pages a[href='$detail']"
        page.click(leaf)
        page.waitForURL("**$detail")
        checkSample(2)
        page.waitForSelector("$leaf[aria-current='page']")
        page.evaluate(
            """() => {
                const frame = document.querySelector('#app-main iframe');
                document.body.addEventListener('dp:pages-clear', () => {
                    window.cleared = !frame.isConnected && !document.querySelector('#app-main [aria-current]');
                }, {once:true});
            }""",
        )
        page.click("#app-main a[href='$detail?version=1']")
        page.waitForURL("**$detail?version=1")
        page.evaluate("() => window.cleared") shouldBe true
        checkSample(1)
        page.evaluate("() => window.originalTree === document.querySelector('#nav-tree-pages')") shouldBe true
    }

    @Autowired
    private lateinit var server: ApplicationContext

    @Test
    fun `sample-only changes drive selection error recovery and reload without requesting live rows`() {
        val detail = openSavedPages(samples = true)
        val counts = SampleBoundaries()
        val compiler = server.getBean("designCompilation")
        val slot = compiler.javaClass.getDeclaredField("reader").apply { isAccessible = true }
        val original = slot.get(compiler)
        val observed =
            Proxy.newProxyInstance(slot.type.classLoader, arrayOf(slot.type)) { _, method, args ->
                if (method.name == "read") counts.read()
                if (method.name == "describe") counts.descriptions.incrementAndGet()
                method.invoke(original, *args.orEmpty())
            }
        val recordService = server.getBean("recordService")
        val editorialCounters = EditorialBoundaryCounters(recordService)
        val installSql = loadContentStoreInstallSql()
        val workspaceId = UUID.fromString(detail.substringAfter("/pages-admin/").substringBefore("/pages/"))
        val twoRowPage = seedTwoRowSamplePage(workspaceId)
        val limitsField = compiler.javaClass.getDeclaredField("limits").apply { isAccessible = true }
        val originalLimits = limitsField.get(compiler)
        val probe =
            PagesEditorialBoundaryProbe::class.java
                .getMethod(
                    "calibrateAndReset",
                    recordService.javaClass,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                ).invoke(
                    null,
                    recordService,
                    SharedBrowserE2e.jdbcUrl,
                    SharedBrowserE2e.username,
                    SharedBrowserE2e.password,
                    installSql,
                ) as PagesEditorialBoundaryProbe
        try {
            slot.set(compiler, observed)
            counts.calibrate(observed)
            editorialCounters.assertQuiet()
            verifySampleNavigationAndRefusals(detail, counts, editorialCounters)
            verifyLoweredSampleLimitAndLiveContrast(
                compiler,
                limitsField,
                originalLimits,
                workspaceId,
                twoRowPage,
                counts,
                editorialCounters,
                probe,
                recordService,
            )
        } finally {
            limitsField.set(compiler, originalLimits)
            slot.set(compiler, original)
            probe.close()
        }
    }

    private fun verifySampleNavigationAndRefusals(
        detail: String,
        counts: SampleBoundaries,
        editorialCounters: EditorialBoundaryCounters,
    ) {
        page.click("#nav-tree-pages a[href='$detail']")
        assertMarker(2)
        counts.descriptions.get() shouldBe 0
        counts.assertQuiet()
        editorialCounters.assertQuiet()
        page.click("#app-main a[href='$detail?version=1']")
        assertMarker(1)
        counts.assertQuiet()
        editorialCounters.assertQuiet()
        page.reload()
        assertMarker(1)
        counts.assertQuiet()
        editorialCounters.assertQuiet()
        val refusal409 = page.request().get("$baseUrl$detail/sample?version=1&hash=${"0".repeat(64)}")
        refusal409.status() shouldBe 409
        counts.assertQuiet()
        editorialCounters.assertQuiet()
        page.route("**$detail?version=2") { route ->
            route.fulfill(Route.FulfillOptions().setStatus(503).setBody("Down"))
        }
        page.click("#app-main a[href='$detail?version=2']")
        page.waitForSelector("#dp-navigation-notice")
        page.unroute("**$detail?version=2")
        counts.assertQuiet()
        editorialCounters.assertQuiet()
    }

    @Suppress("LongParameterList")
    private fun verifyLoweredSampleLimitAndLiveContrast(
        compiler: Any,
        limitsField: java.lang.reflect.Field,
        originalLimits: Any,
        workspaceId: UUID,
        twoRowPage: Pair<UUID, String>,
        counts: SampleBoundaries,
        editorialCounters: EditorialBoundaryCounters,
        probe: PagesEditorialBoundaryProbe,
        recordService: Any,
    ) {
        val copyLimits =
            originalLimits.javaClass.getDeclaredMethod(
                "copy",
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
            )
        val loweredLimits =
            copyLimits.invoke(
                originalLimits,
                originalLimits.javaClass.getMethod("getMaxComponents").invoke(originalLimits),
                originalLimits.javaClass.getMethod("getMaxBindings").invoke(originalLimits),
                1L,
                originalLimits.javaClass.getMethod("getMaxProjectedBytes").invoke(originalLimits),
                originalLimits.javaClass.getMethod("getMaxDesignBytes").invoke(originalLimits),
            )
        limitsField.set(compiler, loweredLimits)
        val sampleOver =
            page.request().get(
                "$baseUrl/pages-admin/$workspaceId/pages/${twoRowPage.first}/sample?version=1&hash=${twoRowPage.second}",
            )
        sampleOver.status() shouldBe 413
        counts.assertQuiet()
        editorialCounters.assertQuiet()

        val readLiveMethod =
            PagesEditorialBoundaryProbe::class.java.getMethod(
                "readLivePublished",
                recordService.javaClass,
                Int::class.javaPrimitiveType,
            )
        val liveRowCount = readLiveMethod.invoke(probe, recordService, 1) as Int
        liveRowCount shouldBe 1
        editorialCounters.assertPublishedOnly(1L)
    }

    /** Observes the live Spring `recordService` bean's real write, working-read and published-read counters (B 511/514). */
    private class EditorialBoundaryCounters(
        recordService: Any,
    ) {
        private val countersObj = recordService.javaClass.getMethod("getCounters").invoke(recordService)
        private val writes = countersObj.javaClass.getMethod("getWrites").invoke(countersObj) as java.util.concurrent.atomic.AtomicLong
        private val workingReads =
            countersObj.javaClass.getMethod("getWorkingReads").invoke(countersObj) as java.util.concurrent.atomic.AtomicLong
        private val publishedReads =
            countersObj.javaClass.getMethod("getPublishedReads").invoke(countersObj) as java.util.concurrent.atomic.AtomicLong

        fun assertQuiet() {
            writes.get() shouldBe 0L
            workingReads.get() shouldBe 0L
            publishedReads.get() shouldBe 0L
        }

        fun assertPublishedOnly(expectedPublished: Long) {
            writes.get() shouldBe 0L
            workingReads.get() shouldBe 0L
            publishedReads.get() shouldBe expectedPublished
        }
    }

    private fun loadContentStoreInstallSql(): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        val root = checkNotNull(dir) { "Could not locate repository root" }.toPath()
        return Files.readString(root.resolve("modules/pages-store/src/main/resources/content-store/v1/install.sql"))
    }

    private fun seedTwoRowSamplePage(workspaceId: UUID): Pair<UUID, String> =
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
            db.autoCommit = false
            val owner =
                db.prepareStatement("SELECT user_id FROM workspace_members WHERE workspace_id = ? LIMIT 1").use { st ->
                    st.setObject(1, workspaceId)
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        rs.getObject(1, UUID::class.java)
                    }
                }
            val shapeDigest =
                db
                    .prepareStatement(
                        "SELECT v.body_hash FROM shapes h JOIN shape_versions v ON h.id = v.object_id " +
                            "WHERE h.workspace_id = ? AND h.name = 'SampleEntry' AND v.version = 1",
                    ).use { st ->
                        st.setObject(1, workspaceId)
                        st.executeQuery().use { rs ->
                            check(rs.next())
                            rs.getString(1)
                        }
                    }
            val pageId = UUID.randomUUID()
            db.prepareStatement("INSERT INTO pages (id,workspace_id,name,next_version) VALUES (?,?,'TwoRowGuide',2)").use {
                it.setObject(1, pageId)
                it.setObject(2, workspaceId)
                it.executeUpdate() shouldBe 1
            }
            val pins = """[{"family":"shape","name":"SampleEntry","version":1,"released":true,"digest":"$shapeDigest"}]"""
            val body =
                """{"access_policy":"public-directory","bindings":{"faq":{"cardinality":"many","records":"SampleEntry@1/public",""" +
                    """"required":true,"type":"faq"}},"demo":{"inputs":{},"rows":{"faq":[{"answer":"A1","question":"Row 1"},""" +
                    """{"answer":"A2","question":"Row 2"}]}},"layout":"single-column@1","metadata":{"description":"Two rows",""" +
                    """"index":true},"name":"TwoRowGuide","parameters":{},"route":"/two-rows","site":"community","slots":{"main":[""" +
                    """{"binding":"faq","component":"table@1","id":"entries","props":{"caption":"Two","columns":[{"field":"question",""" +
                    """"label":"Question"}]}}]},"theme":{"preset":"light"},"title":"TwoRowGuide"}"""
            insertVersion(db, workspaceId, pageId, owner, 1, StoredBody(body, "page", pins, 2))
            db.prepareStatement("UPDATE pages SET current_version = 1 WHERE id = ?").use {
                it.setObject(1, pageId)
                it.executeUpdate() shouldBe 1
            }
            db.commit()
            pageId to hash(body)
        }

    private fun assertMarker(version: Int) {
        val child = "#app-main iframe"
        page.waitForSelector("$child[src*='/sample?version=$version&hash=']")
        page.frameLocator(child).getByText("Marker $version").waitFor()
        page.frameLocator(child).getByText("Marker ${3 - version}").count() shouldBe 0
    }

    // P2 has only one executable port. Its calibrated fake fans out to each downstream
    // boundary so a leaked call still fails even if its result is dropped by the caller.
    private class SampleBoundaries {
        val descriptions = AtomicInteger()
        private val calls = listOf("pipeline", "nested", "probe", "recordRead", "recordWrite", "cache", "outbound")
        private val counters = calls.associateWith { AtomicInteger() }

        fun read() {
            for (boundary in calls) counters.getValue(boundary).incrementAndGet()
        }

        fun calibrate(reader: Any) {
            // Browser boots the whole app at runtime. Its compile classpath omits the Pages contracts.
            val method = reader.javaClass.methods.single { it.name == "read" }
            val ctor =
                method.parameterTypes
                    .single()
                    .constructors
                    .single()
            val purpose = ctor.parameterTypes[1].enumConstants.first()
            val callback = ctor.parameterTypes[10]
            val cancel = Proxy.newProxyInstance(callback.classLoader, arrayOf(callback)) { _, _, _ -> false }
            val request =
                ctor.newInstance(
                    UUID.randomUUID().toString(),
                    purpose,
                    emptyList<Any>(),
                    emptyList<String>(),
                    emptyMap<String, Any>(),
                    emptyMap<String, String>(),
                    emptyList<String>(),
                    0L,
                    1,
                    Long.MAX_VALUE,
                    cancel,
                    1024L,
                    1024L,
                )
            method.invoke(reader, request)
            counters.mapValues { it.value.getAndSet(0) } shouldBe calls.associateWith { 1 }
        }

        fun assertQuiet() {
            counters.mapValues { it.value.get() } shouldBe calls.associateWith { 0 }
        }
    }

    private fun openSavedPages(samples: Boolean = false): String {
        startTrace()
        page.setViewportSize(1440, 1000)
        val name = "saved" + UUID.randomUUID().toString().take(8)
        val user = seedLocalUser(uniqueEmail(name), generatedPassword("pw"), mustChange = false)
        login(user.email, user.oneTimePassword)
        landOnDashboard()
        createWorkspace(name)
        val id = UUID.randomUUID()
        val workspace = seed(name, user.email, id, samples)
        val detail = "/pages-admin/$workspace/pages/$id"
        page.navigate("$baseUrl/dashboard")
        page.evaluate("() => { window.originalTree = document.querySelector('#nav-tree-pages'); }")
        page.click(".app-nav-link[data-nav-section='/pages']")
        page.waitForSelector("[data-saved-pages]")
        val leaf = "#nav-tree-pages a[href='$detail']"
        page.waitForSelector(leaf)
        return detail
    }

    @Test
    fun `a preparation refusal cannot leave the last version selected`() = refuseSelection(1)

    @Test
    fun `a boosted refusal cannot restore the previous frame after successful preparation`() = refuseSelection(2)

    private fun refuseSelection(failingRead: Int) {
        val detail = openSavedPages()
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        var reads = 0
        page.route("**$detail?version=1") { route ->
            reads++
            if (reads == failingRead) {
                route.fulfill(Route.FulfillOptions().setStatus(503).setBody("Down"))
            } else {
                route.resume()
            }
        }
        page.click("#app-main a[href='$detail?version=1']")
        page.waitForSelector("#dp-navigation-notice")
        reads shouldBe failingRead
        page.url() shouldBe "$baseUrl$detail"
        page.locator("#app-main iframe, #app-main [aria-current], #nav-tree-pages [aria-current]").count() shouldBe 0
    }

    @Test
    fun `history reads the saved version again after leaving the page`() {
        val detail = openSavedPages()
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        page.click("#app-main a[href='$detail?version=1']")
        checkSample(1)
        page.goBack()
        page.waitForURL("**$detail")
        checkSample(2)
        page.goForward()
        page.waitForURL("**$detail?version=1")
        checkSample(1)
    }

    @Test
    fun `every theme and the refusal use only their packaged sheet inside an opaque child`() {
        val detail = openSavedPages()
        val subrequests = mutableListOf<String>()
        page.onRequest { request ->
            if (request.frame() != page.mainFrame() && !request.isNavigationRequest) subrequests.add(request.url())
        }
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        for (version in listOf(2, 1, 3, 4)) {
            if (version != 2) {
                page.click("#app-main a[href='$detail?version=$version']")
                checkSample(version)
            }
            checkSheet("theme-" + theme(version))
        }
        page.route("**$detail/sample?**") { route ->
            route.resume(Route.ResumeOptions().setUrl("$baseUrl$detail/sample"))
        }
        val refusal =
            page.waitForResponse({ it.url().contains("/sample") }) {
                page.click("#app-main a[href='$detail?version=1']")
            }
        refusal.status() shouldBe 400
        page.url() shouldBe "$baseUrl$detail?version=1"
        page.locator("#app-main [aria-current='page']").count() shouldBe 1
        checkSheet("status")
        subrequests shouldBe emptyList<String>()
    }

    @Test
    fun `a delayed preparation cannot supersede a newer version even if cancellation arrives too late`() {
        val detail = openSavedPages()
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        page.evaluate(
            """() => {
                const original = window.fetch.bind(window);
                window.fetch = async (path, options) => {
                    const response = await original(path, options);
                    if (new URL(path, location.href).search === '?version=1') {
                        const text = await response.text();
                        await new Promise(resolve => { window.finishEarlier = resolve; });
                        return new Response(text, {headers: {'Content-Type': 'text/html'}});
                    }
                    return response;
                };
            }""",
        )
        page.click("#app-main a[href='$detail?version=1']")
        page.waitForFunction("() => typeof window.finishEarlier === 'function'")
        page.locator("#app-main iframe, #nav-tree-pages [aria-current]").count() shouldBe 0
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        page.evaluate("() => { window.finishEarlier(); return new Promise(resolve => requestAnimationFrame(() => resolve(true))); }")
        page.url() shouldBe "$baseUrl$detail"
        checkSample(2)
    }

    @Test
    fun `expiring a session before the next choice leaves the shell and destroys the old sandbox`() {
        val detail = openSavedPages()
        page.click("#nav-tree-pages a[href='$detail']")
        checkSample(2)
        page.context().clearCookies()
        page.click("#app-main a[href='$detail?version=1']")
        page.waitForURL("**/login**")
        page.locator("#login-email").isVisible shouldBe true
        page.locator("iframe[data-saved-sample], #app-main iframe").count() shouldBe 0
    }

    private fun theme(version: Int): String =
        when (version) {
            1 -> "light-ocean"
            2 -> "dark-ocean"
            3 -> "light-neutral"
            else -> "dark-neutral"
        }

    private fun checkSheet(name: String) {
        val path = "/co/datapipelines/styles/pages/v1/$name.css"
        val packaged = requireNotNull(javaClass.getResourceAsStream(path)).use { it.readBytes() }
        val child = page.frameLocator("#app-main iframe")
        val inline = child.locator("style").textContent()
        val hash = MessageDigest.getInstance("SHA-256")
        hash.digest(inline.toByteArray()).toList() shouldBe hash.digest(packaged).toList()
        val accent = inline.substringAfter("--dp-accent:").substringBefore(';')
        child.locator("html").evaluate("el => getComputedStyle(el).getPropertyValue('--dp-accent').trim()") shouldBe accent
        child.locator("html[lang='en-US'][dir='ltr']").count() shouldBe 1
        page.locator("#app-main iframe").getAttribute("sandbox") shouldBe ""
    }

    private fun checkSample(version: Int) {
        val frame = "#app-main iframe"
        page.waitForSelector("$frame[src*='/sample?version=$version&hash=']")
        page.locator(frame).getAttribute("sandbox") shouldBe ""
        page.locator(frame).getAttribute("title") shouldBe "Guide · Sample data · $version"
        page.frameLocator(frame).getByText("Welcome $version").waitFor()
        page.locator("#app-main [aria-current='page']").count() shouldBe 1
    }

    private fun seed(
        workspace: String,
        email: String,
        id: UUID,
        samples: Boolean,
    ): UUID =
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
            db.autoCommit = false
            val owner = lookup(db, "SELECT id FROM users WHERE email = ?", email)
            val scope = lookup(db, "SELECT id FROM workspaces WHERE name = ?", workspace)
            db.prepareStatement("INSERT INTO pages (id,workspace_id,name,next_version) VALUES (?,?,'Guide',?)").use {
                it.setObject(1, id)
                it.setObject(2, scope)
                it.setInt(3, if (samples) 3 else 5)
                it.executeUpdate() shouldBe 1
            }
            if (samples) {
                seedSamples(db, scope, id, owner)
            } else {
                for (version in 1..4) insertVersion(db, scope, id, owner, version)
            }
            db.prepareStatement("UPDATE pages SET current_version = 2 WHERE id = ?").use {
                it.setObject(1, id)
                it.executeUpdate() shouldBe 1
            }
            db.commit()
            scope
        }

    private fun lookup(
        db: Connection,
        query: String,
        key: String,
    ): UUID =
        db.prepareStatement(query).use {
            it.setString(1, key)
            it.executeQuery().use { rows ->
                check(rows.next())
                rows.getObject(1, UUID::class.java)
            }
        }

    private fun seedSamples(
        db: Connection,
        scope: UUID,
        id: UUID,
        owner: UUID,
    ) {
        val shape = UUID.randomUUID()
        val fields =
            """
            {"fields":[{"id":"question","label":"Question","nullable":false,"type":"STRING"},{"id":"answer","label":"Ans
            wer","nullable":false,"type":"STRING"}],"name":"SampleEntry","projections":{"editor":["question","answer"],"
            public":["question","answer"]}}
            """.trimIndent().replace("\n", "")
        db.prepareStatement("INSERT INTO shapes(id,workspace_id,name,next_version) VALUES (?,?,'SampleEntry',2)").use {
            it.setObject(1, shape)
            it.setObject(2, scope)
            it.executeUpdate() shouldBe 1
        }
        val digest = hash(fields)
        insertVersion(db, scope, shape, owner, 1, StoredBody(fields, "shape", "[]", 1))
        db.prepareStatement("UPDATE shapes SET current_version=1 WHERE id=?").use {
            it.setObject(1, shape)
            it.executeUpdate() shouldBe 1
        }
        val pins = """[{"family":"shape","name":"SampleEntry","version":1,"released":true,"digest":"$digest"}]"""
        for (version in 1..2) {
            val definition =
                """
                {"access_policy":"public-directory","bindings":{"faq":{"cardinality":"many","records":"SampleEntry@1/public"
                ,"required":true,"type":"faq"}},"demo":{"inputs":{},"rows":{"faq":[{"answer":
                "Synthetic answer","question":"Marker $version"}]}},"layout":"single-column@1","metadata":{"description":"Synthetic que
                stions","index":true},"name":"Guide","parameters":{},"route":"/questions","site":"community","slots":{"main"
                :[{"binding":"faq","component":"table@1","id":"entries","props":{"caption":"Guide","columns":[{"field":"ques
                tion","label":"Question"}]}}]},"theme":{"preset":"light"},"title":"Guide"}
                """.trimIndent().replace("\n", "")
            insertVersion(db, scope, id, owner, version, StoredBody(definition, "page", pins, 2))
        }
    }

    private fun hash(body: String): String =
        MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun insertVersion(
        db: Connection,
        workspace: UUID,
        id: UUID,
        actor: UUID,
        version: Int,
    ) {
        val (preset, accent) = theme(version).split('-')
        val body =
            """
            {"access_policy":"public-directory","bindings":{},"layout":"single-column@1",
            "metadata":{"description":"Who we are","index":true},"name":"Guide","parameters":{},"route":"/guide",
            "site":"community","slots":{"main":[{"component":"heading@1","id":"intro","props":{"text":"Welcome $version"}}]},
            "theme":{"accent":"$accent","preset":"$preset"},"title":"Guide"}
            """.trimIndent().replace("\n", "")
        insertVersion(db, workspace, id, actor, version, StoredBody(body, "page", "[]", 1))
    }

    private data class StoredBody(
        val body: String,
        val family: String,
        val pins: String,
        val format: Int,
    )

    private fun insertVersion(
        db: Connection,
        workspace: UUID,
        id: UUID,
        actor: UUID,
        version: Int,
        stored: StoredBody,
    ) {
        val body = stored.body
        val digest = hash(body)
        val sql = """
            INSERT INTO ${stored.family}_versions (workspace_id, object_id, version, status, schema_format, body_json,
                body_hash, pins_json, requirements_json, created_by, released_at, released_by)
            VALUES (?, ?, ?, 'RELEASED', ?, ?::jsonb, ?, ?::jsonb, '[]', ?, now(), ?)
        """
        db.prepareStatement(sql).use {
            it.setObject(1, workspace)
            it.setObject(2, id)
            it.setInt(3, version)
            it.setInt(4, stored.format)
            it.setString(5, body)
            it.setString(6, digest)
            it.setString(7, stored.pins)
            it.setObject(8, actor)
            it.setObject(9, actor)
            it.executeUpdate() shouldBe 1
        }
    }
}
