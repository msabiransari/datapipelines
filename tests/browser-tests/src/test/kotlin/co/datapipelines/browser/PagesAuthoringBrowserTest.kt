package co.datapipelines.browser

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import java.sql.DriverManager
import java.util.UUID

/**
 * Real Chromium browser journeys for DP Pages P8 authoring, `pages.demo.readers` notice,
 * positively calibrated 8-boundary zero-live-execution sample isolation (with disconnected-probe
 * falsification control), distinct pipeline + record demo rows, deterministic left-tree B-before-late-A
 * race cancellation, version switching, clear-sample view, history traversal, tree removal on non-page
 * screens, and viewer visibility (#1354-r2.9).
 */
class PagesAuthoringBrowserTest : BrowserSuite() {
    @Autowired
    private lateinit var server: ApplicationContext

    @Test
    @Suppress("LongMethod")
    fun `author creates bound pages, calibrates 8 real boundaries with falsification, and traverses tree quietly`() {
        startTrace()
        page.setViewportSize(1440, 1000)
        val wsName = "author" + UUID.randomUUID().toString().take(8)
        val user = seedLocalUser(uniqueEmail(wsName), generatedPassword("pw"), mustChange = false)
        login(user.email, user.oneTimePassword)
        landOnDashboard()
        createWorkspace(wsName)
        val workspaceId = lookupWorkspaceId(wsName)
        PagesAuthoringBrowserProbe.seedCalibrationSources(server, workspaceId, user.email).use { sources ->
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

            // 3. Wire 8 real production boundaries (0 manual increments), prove disconnecting one fails calibration,
            //    positively calibrate all 8 > 0 via real callers, reset to 0, then save & traverse!
            PagesAuthoringBrowserProbe(server).use { probe ->
                probe.install()
                probe.calibrateWithFalsificationAndReset(workspaceId, sources)
                verifyBoundSampleAuthoringAndRace(workspaceId, sources, probe)
            }
        }
    }

    @Suppress("LongMethod")
    private fun verifyBoundSampleAuthoringAndRace(
        workspaceId: UUID,
        sources: PagesAuthoringBrowserProbe.SeededCalibrationSources,
        probe: PagesAuthoringBrowserProbe,
    ) {
        val frame = "#app-main iframe"

        // 1. Save PageA with BOTH pipeline binding AND record binding + non-empty synthetic demo inputs & rows!
        page.fill("#design-body", boundPageBody("BrowserDirectoryA", "/browser-dir-a", "Directory A", sources))
        page.fill(
            "#design-demo",
            """{"inputs":{"q":"alpha"},"rows":{"pipe_rows":[{"label":"SYNTH_A_PIPE"}],"rec_rows":[{"label":"SYNTH_A_REC"}]}}""",
        )
        page.click("[data-pages-design-form] button[type='submit']:not([formaction])")
        page.waitForURL("**/pages-admin/$workspaceId/pages/*?version=*")
        val pageAId = extractPageId(page.url())
        page.waitForSelector(frame)
        page.frameLocator(frame).getByText("SYNTH_A_PIPE").waitFor()
        page.frameLocator(frame).getByText("SYNTH_A_REC").waitFor()
        page.locator("button:has-text('Demo')").count() shouldBe 0
        probe.assertAllEightZero()

        // 2. Save PageB v1 + release v1 + edit v2 with distinct pipeline & record demo markers (so we can switch versions!).
        page.navigate("$baseUrl/pages-admin/$workspaceId/pages/new")
        page.fill("#design-body", boundPageBody("BrowserDirectoryB", "/browser-dir-b", "Directory B", sources))
        page.fill(
            "#design-demo",
            """{"inputs":{"q":"beta-v1"},"rows":{"pipe_rows":[{"label":"SYNTH_B_V1_PIPE"}],"rec_rows":[{"label":"SYNTH_B_V1_REC"}]}}""",
        )
        page.click("[data-pages-design-form] button[type='submit']:not([formaction])")
        page.waitForURL("**/pages-admin/$workspaceId/pages/*?version=*")
        val pageBId = extractPageId(page.url())
        page.waitForSelector(frame)
        page.frameLocator(frame).getByText("SYNTH_B_V1_PIPE").waitFor()
        probe.assertAllEightZero()

        // Mark PageB v1 RELEASED in metadata DB (releasing a pipeline-bound page runs a live probe and requires mixed admission);
        // then edit PageB through the real UI form to create v2 DRAFT with distinct demo markers while all 8 live counters stay 0!
        markVersionReleased(workspaceId, UUID.fromString(pageBId), 1)

        page.navigate("$baseUrl/pages-admin/$workspaceId/pages/$pageBId/edit")
        page.fill("#design-body", boundPageBody("BrowserDirectoryB", "/browser-dir-b", "Directory B V2", sources))
        page.fill(
            "#design-demo",
            """{"inputs":{"q":"beta-v2"},"rows":{"pipe_rows":[{"label":"SYNTH_B_V2_PIPE"}],"rec_rows":[{"label":"SYNTH_B_V2_REC"}]}}""",
        )
        page.click("[data-pages-design-form] button[type='submit']:not([formaction])")
        page.waitForURL("**/pages-admin/$workspaceId/pages/$pageBId?version=2")
        page.waitForSelector(frame)
        page.frameLocator(frame).getByText("SYNTH_B_V2_PIPE").waitFor()
        page.frameLocator(frame).getByText("SYNTH_B_V2_REC").waitFor()
        probe.assertAllEightZero()

        // 3. Save PageC with bindings and EMPTY demo rows (clear-sample / bound-without-sample renders no-sample notice!).
        page.navigate("$baseUrl/pages-admin/$workspaceId/pages/new")
        page.fill("#design-body", boundPageBody("BrowserDirectoryC", "/browser-dir-c", "Directory C Empty", sources))
        page.fill("#design-demo", "")
        page.click("[data-pages-design-form] button[type='submit']:not([formaction])")
        page.waitForURL("**/pages-admin/$workspaceId/pages/*?version=*")
        val pageCId = extractPageId(page.url())
        page.waitForSelector(frame)
        page.frameLocator(frame).getByText("No sample data").waitFor()
        probe.assertAllEightZero()

        // 4. Deterministic B-before-late-A pane race using ACTUAL #nav-tree-pages leaf clicks + JS promise barrier!
        val pageAPath = "/pages-admin/$workspaceId/pages/$pageAId"
        val pageBPath = "/pages-admin/$workspaceId/pages/$pageBId"
        page.waitForSelector("#nav-tree-pages a[href='$pageAPath']")
        page.waitForSelector("#nav-tree-pages a[href='$pageBPath']")

        page.evaluate(
            """(targetPath) => {
                const original = window.fetch.bind(window);
                window.__restorePagesRaceFetch = () => { window.fetch = original; };
                window.fetch = async (path, options) => {
                    const response = await original(path, options);
                    const pathname = new URL(path, location.href).pathname;
                    if (pathname === targetPath && !window.__pageARaceHeld) {
                        window.__pageARaceHeld = true;
                        const text = await response.text();
                        await new Promise(resolve => { window.__finishPageA = resolve; });
                        return new Response(text, { status: response.status, headers: { 'Content-Type': 'text/html' } });
                    }
                    return response;
                };
            }""",
            pageAPath,
        )
        try {
            page.click("#nav-tree-pages a[href='$pageAPath']")
            page.waitForFunction("() => typeof window.__finishPageA === 'function'")
            // Click leaf B while leaf A's preparation fetch is paused!
            page.click("#nav-tree-pages a[href='$pageBPath']")
            // Assert PageB renders and commits in #app-main BEFORE releasing A!
            page.waitForURL("**$pageBPath**")
            page.waitForSelector(frame)
            page.frameLocator(frame).getByText("SYNTH_B_V1_PIPE").waitFor()
            page.frameLocator(frame).getByText("SYNTH_B_V1_REC").waitFor()
            // Release late PageA response and verify #app-main STILL displays PageB (late A discarded!).
            page.evaluate(
                "() => { window.__finishPageA(); return new Promise(r => " +
                    "requestAnimationFrame(() => requestAnimationFrame(() => r(true)))); }",
            )
            page.url() shouldContain pageBPath
            page.frameLocator(frame).getByText("SYNTH_B_V1_PIPE").waitFor()
            page.frameLocator(frame).getByText("SYNTH_A_PIPE").count() shouldBe 0
        } finally {
            page.evaluate(
                "() => { if (window.__finishPageA) window.__finishPageA(); " +
                    "if (window.__restorePagesRaceFetch) window.__restorePagesRaceFetch(); }",
            )
        }
        probe.assertAllEightZero()

        // 5. Version switching (?version=2 vs ?version=1) on PageB, then clear-sample PageC, reload, Back/Forward,
        //    catalog, and Shapes/Sites tree removal -> all 8 live counters stay 0 throughout!
        page.click("""#app-main a[href="$pageBPath?version=2"]""")
        page.waitForURL("**$pageBPath?version=2")
        page.frameLocator(frame).getByText("SYNTH_B_V2_PIPE").waitFor()
        page.frameLocator(frame).getByText("SYNTH_B_V1_PIPE").count() shouldBe 0

        page.click("""#app-main a[href="$pageBPath?version=1"]""")
        page.waitForURL("**$pageBPath?version=1")
        page.frameLocator(frame).getByText("SYNTH_B_V1_PIPE").waitFor()

        // Navigate to PageC via left tree -> bound without sample data
        val pageCPath = "/pages-admin/$workspaceId/pages/$pageCId"
        page.click("#nav-tree-pages a[href='$pageCPath']")
        page.waitForURL("**$pageCPath**")
        page.frameLocator(frame).getByText("No sample data").waitFor()

        page.reload()
        page.waitForSelector(frame)
        page.frameLocator(frame).getByText("No sample data").waitFor()

        page.goBack()
        page.waitForURL("**$pageBPath?version=1")
        page.frameLocator(frame).getByText("SYNTH_B_V1_PIPE").waitFor()
        page.goForward()
        page.waitForURL("**$pageCPath**")
        page.frameLocator(frame).getByText("No sample data").waitFor()

        page.navigate("$baseUrl/pages-admin/$workspaceId/pages/catalog")
        page.locator("body").textContent() shouldContain "single-column@1"

        page.navigate("$baseUrl/pages-admin/$workspaceId/shapes")
        page.locator("#nav-tree-pages").isVisible shouldBe false
        page.locator("#nav-tree-pages a").count() shouldBe 0

        page.navigate("$baseUrl/pages-admin/$workspaceId/sites")
        page.locator("#nav-tree-pages").isVisible shouldBe false
        page.locator("#nav-tree-pages a").count() shouldBe 0

        probe.assertAllEightZero()
    }

    private fun boundPageBody(
        name: String,
        route: String,
        title: String,
        sources: PagesAuthoringBrowserProbe.SeededCalibrationSources,
    ): String =
        """{"name":"$name","site":"community","route":"$route","title":"$title",""" +
            """"metadata":{"description":"Synthetic $title","index":true},"layout":"single-column@1",""" +
            """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
            """"slots":{"main":[""" +
            """{"id":"t1","component":"table@1","binding":"pipe_rows",""" +
            """"props":{"caption":"Pipe","columns":[{"field":"label","label":"Label"}]}},""" +
            """{"id":"t2","component":"table@1","binding":"rec_rows",""" +
            """"props":{"caption":"Rec","columns":[{"field":"label","label":"Label"}]}}]},""" +
            """"parameters":{"q":{"from":"query","type":"STRING","label":"Query","nullable":true}},"bindings":{""" +
            """"pipe_rows":{"pipeline":"${sources.pagedPipelineName}@1","shape":"${sources.shapeName}@1/public",""" +
            """"cardinality":"many","required":true,"inputs":{"q":{"parameter":"q"}},"fields":{"label":"label"},""" +
            """"paging":{"size":10,"offset_input":"start_row","limit_input":"fetch_rows","order":["id"]}},""" +
            """"rec_rows":{"type":"faq","records":"${sources.shapeName}@1/public","cardinality":"many","required":true}}}"""

    private fun extractPageId(url: String): String = url.substringAfterLast("/").substringBefore("?")

    private fun markVersionReleased(
        workspaceId: UUID,
        pageId: UUID,
        version: Int,
    ) {
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { db ->
            db.autoCommit = false
            db
                .prepareStatement(
                    "UPDATE page_versions SET status = 'RELEASED', released_at = now(), released_by = created_by " +
                        "WHERE workspace_id = ? AND object_id = ? AND version = ?",
                ).use { ps ->
                    ps.setObject(1, workspaceId)
                    ps.setObject(2, pageId)
                    ps.setInt(3, version)
                    ps.executeUpdate() shouldBe 1
                }
            db.prepareStatement("UPDATE pages SET current_version = ? WHERE workspace_id = ? AND id = ?").use { ps ->
                ps.setInt(1, version)
                ps.setObject(2, workspaceId)
                ps.setObject(3, pageId)
                ps.executeUpdate() shouldBe 1
            }
            db.commit()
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
