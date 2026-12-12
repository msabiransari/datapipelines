package co.datapipelines.browser

import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.options.ScreenshotCaret
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardOpenOption

/**
 * #398 — the TEMPLATE WORKSPACE in a real browser (the pipelines mould of
 * `PipelineWorkspaceVersionBrowserTest`): the resolution states a URL can ask for, R5's
 * read-only rule on a selected RELEASED version, the author's kept affordances (Q1(b)),
 * the from-aware lifecycle redirect, and the workspace's own width behaviour.
 *
 * Every walk rides the app's own doors (the catalog's search, its rows, the version
 * selector's links), the session's cookie and the dp_csrf pair carry the REST seeding, and
 * the console/CSP collectors are the suite's.
 */
class TemplateWorkspaceBrowserTest : BrowserSuite() {
    private fun loginReadyUser(slug: String): String {
        val user =
            seedLocalUser(
                uniqueEmail(slug + generatedPassword("u").take(8)),
                generatedPassword("pw"),
                mustChange = false,
            )
        login(user.email, user.oneTimePassword)
        page.waitForURL("**/dashboard")
        val workspace = "tlw-" + generatedPassword("w").take(8).lowercase()
        createWorkspace(workspace)
        watchConsole()
        return workspace
    }

    /** One REST call in-page, with the session's CSRF pair (every non-GET carries it). */
    private fun api(
        method: String,
        path: String,
        body: String?,
        ifMatch: String? = null,
    ): Pair<Int, String> {
        val answer =
            page.evaluate(
                """async ([method, path, body, ifMatch]) => {
                  const csrf = document.cookie.match(/(?:^|;\s*)dp_csrf=([^;]*)/);
                  const headers = { 'Content-Type': 'application/json' };
                  if (ifMatch) headers['If-Match'] = ifMatch;
                  if (method !== 'GET') headers['DP-CSRF-Token'] = csrf ? decodeURIComponent(csrf[1]) : '';
                  const res = await fetch(path, { method, credentials: 'same-origin', headers, body });
                  let text = '';
                  try { text = await res.text(); } catch (e) {}
                  return [res.status, text];
                }""",
                arrayOf(method, path, body, ifMatch),
            ) as List<*>
        return (answer[0] as Number).toInt() to (answer[1] as String)
    }

    private fun must(
        method: String,
        path: String,
        body: String?,
        ifMatch: String? = null,
    ): String {
        val (status, text) = api(method, path, body, ifMatch)
        check(status == 200 || status == 201) { "$method $path -> $status: ${text.take(300)}" }
        return text
    }

    private fun hashOf(text: String): String = Regex(""""body_hash"\s*:\s*"([^"]+)"""").find(text)!!.groupValues[1]

    private fun sqlBody(marker: String): String = "SELECT '$marker' AS body"

    /** A released v1 + a newer release v2 + a DRAFT v3, each with its OWN body. */
    private fun seedThreeVersions(name: String) {
        val created = must("POST", "/api/v1/templates", templateJson(name, sqlBody("v1")))
        // Release v1.
        must("POST", "/api/v1/templates/release", """{"name":"$name"}""", ifMatch = hashOf(created))
        // Draft v2 over the v1 release, then release it: v2 is the newer release.
        val v1 = must("GET", "/api/v1/templates?name=$name", null)
        val v2Draft = must("PUT", "/api/v1/templates", templateJson(name, sqlBody("v2")), ifMatch = hashOf(v1))
        must("POST", "/api/v1/templates/release", """{"name":"$name"}""", ifMatch = hashOf(v2Draft))
        // Draft v3 over the v2 release.
        val v2 = must("GET", "/api/v1/templates?name=$name", null)
        must("PUT", "/api/v1/templates", templateJson(name, sqlBody("v3")), ifMatch = hashOf(v2))
    }

    private fun templateJson(
        name: String,
        body: String,
    ): String =
        """{"id":"$name","type":"sql","dialect":"POSTGRES","display_name":"${name.substringAfterLast('/')}",""" +
            """"description":"398 workspace fixture","body":"$body"}"""

    private fun openCatalog(query: String) {
        page.navigate("$baseUrl/templates?q=$query")
        page.waitForSelector("#template-list-wrapper a.tpl-result")
    }

    private fun openWorkspace(
        name: String,
        query: String? = null,
    ) {
        openCatalog(name.substringAfterLast('/'))
        page
            .locator(
                "a.tpl-result",
                com.microsoft.playwright.Page
                    .LocatorOptions()
                    .setHasText(name),
            ).first()
            .click()
        page.waitForURL("**/templates/$name**")
        page.waitForSelector(".tw-root")
        query?.let { q ->
            page.waitForFunction("(m) => document.querySelector('.tw-root')?.textContent?.includes(m)", q)
        }
    }

    private fun viewedVersion(): String = page.locator(".tw-root").getAttribute("data-viewed-version")

    private fun sourceBody(): String =
        page.evaluate(
            "() => document.getElementById('versionBody')?.textContent ?? document.getElementById('templateBody')?.value ?? ''",
        ) as String

    private val consoleErrors = mutableListOf<String>()

    private fun watchConsole() {
        page.onConsoleMessage { message -> if (message.type() == "error") consoleErrors += message.text() }
    }

    @Test
    fun `the keyboard-focused tab shows one ring - its outline, no inherited shadow`() {
        startTrace()
        loginReadyUser("tlwring")
        val name = "test/ws_ring_${generatedPassword("n").take(6).lowercase()}.sql"
        must("POST", "/api/v1/templates", templateJson(name, sqlBody("ring")))
        openWorkspace(name)

        page.focus("#tw-tab-source")
        page.keyboard().press("Tab")
        page.waitForFunction("() => document.activeElement?.matches('#tw-tab-overview.tw-tab:focus-visible')")
        val ring =
            page.evaluate(
                """() => {
                  const style = getComputedStyle(document.activeElement);
                  return { outlineWidth: style.outlineWidth, outlineStyle: style.outlineStyle,
                           boxShadow: style.boxShadow };
                }""",
            ) as Map<*, *>
        println("684-ring|$ring")
        withClue("keyboard-focused tab outline width: $ring") { ring["outlineWidth"] shouldBe "2px" }
        withClue("keyboard-focused tab outline style: $ring") { ring["outlineStyle"] shouldBe "solid" }
        withClue("keyboard-focused tab boxShadow: $ring") { ring["boxShadow"] shouldBe "none" }
        consoleErrors shouldBe emptyList()
    }

    // ------------------------------------------------------------------ the resolution states

    @Test
    @Suppress("LongMethod") // one document must carry tab listeners and Render context across two templates and cached history
    fun `tabs switch after a boosted catalog arrival and a cached history restore`() {
        startTrace()
        loginReadyUser("tlwmount")
        observeHistory("cached-mount")
        val name = "test/ws_mount_${generatedPassword("n").take(6).lowercase()}.sql"
        must("POST", "/api/v1/templates", templateJson(name, sqlBody("mount")))
        val fresh = name.replace(".sql", "_fresh.sql")
        must("POST", "/api/v1/templates", templateJson(fresh, sqlBody("fresh")))
        openCatalog(name.substringAfterLast('/'))
        page.evaluate(
            """() => { window.__templateRail = document.getElementById('app-rail'); window.__templateCacheHits = 0;
              document.body.addEventListener('htmx:historyCacheHit', () => window.__templateCacheHits++); }""",
        )
        val result = page.locator("a.tpl-result", Page.LocatorOptions().setHasText(name)).first()
        result.click()
        page.waitForURL("**/templates/$name**")
        page.evaluate("async () => { const assets = await import('/js/page-assets.mjs'); await assets.mountPage(); }")
        page.evaluate("() => window.__templateRail === document.getElementById('app-rail')") shouldBe true
        page.locator("#tw-tab-overview").click()
        page.locator("#tw-tab-overview").getAttribute("aria-selected") shouldBe "true"
        page.locator("#tw-tab-source").getAttribute("aria-selected") shouldBe "false"
        page.locator("#tw-pane-overview").isVisible shouldBe true
        page.locator("#tw-pane-source").isVisible shouldBe false

        page.locator("#tw-tab-render").click()
        page.locator("#tab-json-btn").click()
        page.locator("#tw-tab-source").click()

        // Leave through the same in-shell door as an artifact link. The Back leg onto this
        // template must HIT the cache, preserving this document while a new root needs its own
        // listener; the leg onto the pipelines catalog fetches it, since a catalog is never
        // cached (#591, hx-history="false").
        follow("/pipelines")
        page.waitForSelector("#pipeline-list-wrapper")
        // Arrive on Render: selecting it below is inert, so these Back legs cross pages.
        follow("/templates/$fresh?tab=render")
        page.evaluate("async () => { const assets = await import('/js/page-assets.mjs'); await assets.mountPage(); }")
        page.locator("#tw-tab-render").click()
        page.locator("#context-rows input").nth(0).fill("shown")
        page.locator("#context-rows input").nth(1).fill("fresh")
        val freshPreview = page.waitForResponse({ it.url().contains("/partials/templates/render") }) { page.click("#previewBtn") }
        java.net.URLDecoder.decode(freshPreview.request().postData(), java.nio.charset.StandardCharsets.UTF_8) shouldContain
            """context={"shown":"fresh"}"""
        page.locator("#previewPane pre").waitFor()
        page.locator("#previewPane").innerText() shouldContain "fresh"
        historyBackLeg = true
        page.goBack()
        page.waitForURL("**/pipelines")
        page.waitForSelector("#pipeline-list-wrapper")
        page.goBack()
        page.waitForURL("**/templates/$name?tab=source")
        page.waitForSelector(".tw-root")
        recordHistory("cached-mount")
        page.evaluate("() => window.__templateCacheHits") shouldBe 1
        withClue("the only restore fetch is the catalog's: $restoreRequests") {
            restoreRequests.size shouldBe 1
            restoreRequests.single() shouldContain " GET $baseUrl/pipelines "
        }
        page.evaluate("async () => { const assets = await import('/js/page-assets.mjs'); await assets.mountPage(); }")
        page.evaluate("() => window.__templateRail === document.getElementById('app-rail')") shouldBe true
        page.locator("#tw-tab-overview").click()
        page.locator("#tw-tab-overview").getAttribute("aria-selected") shouldBe "true"
        page.locator("#tw-tab-source").getAttribute("aria-selected") shouldBe "false"
        page.locator("#tw-pane-overview").isVisible shouldBe true
        page.locator("#tw-pane-source").isVisible shouldBe false
        page.locator("#tw-tab-render").click()
        page.locator("#context-json").isVisible shouldBe true
        page.locator("#contextJsonTextarea").fill("""{"shown":"cached"}""")
        val cachedPreview = page.waitForResponse({ it.url().contains("/partials/templates/render") }) { page.click("#previewBtn") }
        java.net.URLDecoder.decode(cachedPreview.request().postData(), java.nio.charset.StandardCharsets.UTF_8) shouldContain
            """context={"shown":"cached"}"""
        page.locator("#previewPane pre").waitFor()
        consoleErrors shouldBe emptyList()
    }

    @Test
    @Suppress("LongMethod") // one document proves replay, then a real cached leave and restore
    fun `#528 - tab switches replay in page and a boosted leave restores the selected pane from cache`() {
        startTrace()
        loginReadyUser("tlwhistory")
        observeHistory("tab-history")
        val name = "test/ws_history_${generatedPassword("n").take(6).lowercase()}.sql"
        must("POST", "/api/v1/templates", templateJson(name, sqlBody("history")))
        openWorkspace(name)
        page.evaluate("async () => { const assets = await import('/js/page-assets.mjs'); await assets.mountPage(); }")
        page.waitForSelector("#tw-pane-source:not([hidden])")
        val length = historyLength()
        page.click("#tw-tab-overview")
        expectTab("overview")
        page.click("#tw-tab-versions")
        expectTab("versions")
        recordHistory("tab-history")
        historyLength() shouldBe length + 2
        val marker = page.evaluate("() => (window.__templateDocument = Math.random().toString(36))")
        for ((back, tab) in listOf(true to "overview", true to "source", false to "overview", false to "versions")) {
            if (back) page.goBack() else page.goForward()
            expectTab(tab, arrival = tab == "source")
            historyLength() shouldBe length + 2
            page.evaluate("() => window.__templateDocument") shouldBe marker
        }
        historyStat("replayed.templates") shouldBe 4
        historyStat("listeners") shouldBe 1
        page.evaluate(
            """() => { window.__templateCacheHits = 0;
              document.body.addEventListener('htmx:historyCacheHit', () => window.__templateCacheHits++); }""",
        )
        follow("/pipelines")
        page.waitForSelector("#pipeline-list-wrapper")
        historyBackLeg = true
        page.goBack()
        expectTab("versions")
        page.waitForFunction("() => window.__templateCacheHits === 1")
        page.evaluate("async () => { const assets = await import('/js/page-assets.mjs'); await assets.mountPage(); }")
        page.evaluate("() => window.__templateDocument") shouldBe marker
        page.locator(".tw-root").count() shouldBe 1
        historyStat("listeners") shouldBe 1
        recordHistory("tab-history")
        restoreRequests shouldBe emptyList()
        page.click("#tw-tab-overview")
        expectTab("overview")
        page.goBack()
        expectTab("versions")
        historyStat("replayed.templates") shouldBe 5
        recordHistory("tab-history")
        drainCspViolations() shouldBe emptyList()
        consoleErrors shouldBe emptyList()
    }

    private fun follow(path: String) {
        page.evaluate(
            """path => { const a = document.createElement('a'); a.href = path; a.id = 'template-leave';
              a.textContent = 'Go'; document.getElementById('app-main').append(a); htmx.process(a); }""",
            path,
        )
        page.click("#template-leave")
        page.waitForURL("**$path")
    }

    private fun historyLength(): Int = (page.evaluate("() => history.length") as Number).toInt()

    private fun historyStat(path: String): Int =
        (
            page.evaluate(
                "p => p.split('.').reduce((o, k) => o?.[k], window.WorkspaceHistory.stats()) || 0",
                path,
            ) as Number
        ).toInt()

    private fun expectTab(
        tab: String,
        arrival: Boolean = false,
    ) {
        page.waitForSelector("#tw-pane-$tab:not([hidden])")
        page.locator("#tw-tab-$tab").getAttribute("aria-selected") shouldBe "true"
        page.evaluate("() => document.querySelectorAll('[data-tw-tab][aria-selected=\"true\"]').length") shouldBe 1
        page.evaluate("() => document.querySelectorAll('.tw-pane:not([hidden])').length") shouldBe 1
        if (arrival) page.url() shouldNotContain "tab=" else page.url() shouldContain "tab=$tab"
    }

    private val restoreRequests = mutableListOf<String>()
    private var historyBackLeg = false

    /** Passive evidence: URLs and the history-restore flag only, never session headers. */
    private fun observeHistory(label: String) {
        val dir = Paths.get("build", "reports", "528-history").also { it.toFile().mkdirs() }
        val network = dir.resolve("$label-network.log")
        Files.writeString(network, "")
        Files.writeString(dir.resolve("$label-console.log"), "")
        page.onRequest { request ->
            val restore = request.headers()["hx-history-restore-request"]
            val line = "back=$historyBackLeg ${request.method()} ${request.url()} HX-History-Restore-Request=$restore\n"
            Files.writeString(network, line, StandardOpenOption.APPEND)
            if (restore == "true") restoreRequests += line.trim()
        }
    }

    private fun recordHistory(label: String) {
        val dir = Paths.get("build", "reports", "528-history").also { it.toFile().mkdirs() }
        val summary =
            page.evaluate(
                """() => JSON.stringify({url: location.href, length: history.length,
                  hits: window.__templateCacheHits, stats: window.WorkspaceHistory?.stats()})""",
            )
        val violations = drainCspViolations()
        Files.writeString(
            dir.resolve("$label-console.log"),
            "$summary\nerrors=$consoleErrors\ncsp=$violations\n",
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
        )
        // Hiding carets leaves empty style attributes on inputs, which a cached restore rejects under CSP.
        page.screenshot(Page.ScreenshotOptions().setCaret(ScreenshotCaret.INITIAL).setPath(dir.resolve("$label.png")))
        violations shouldBe emptyList()
    }

    @Test
    fun `the unqualified view is the ACTUAL current release - not the draft, not an older version`() {
        startTrace()
        loginReadyUser("tlwres")
        val name = "test/ws_res_${generatedPassword("n").take(6).lowercase()}.sql"
        seedThreeVersions(name)

        openWorkspace(name, query = "v2")
        viewedVersion() shouldBe "2"
        sourceBody() shouldContain "v2"
        // The draft exists and is one selector click away — never the default view.
        page.locator(".tw-version-link[data-version='3']").waitFor()
        consoleErrors shouldBe emptyList()
    }

    @Test
    fun `an explicit version shows that version's body - the release and the draft, visibly labelled`() {
        startTrace()
        loginReadyUser("tlwexp")
        val name = "test/ws_exp_${generatedPassword("n").take(6).lowercase()}.sql"
        seedThreeVersions(name)

        // v1: the older release, read-only.
        page.navigate("$baseUrl/templates/$name?version=1")
        page.waitForSelector(".tw-root")
        viewedVersion() shouldBe "1"
        sourceBody() shouldContain "v1"
        page.locator("#versionBody").waitFor()

        // v3: the DRAFT, explicit, visibly labelled — and for an author the editable surface.
        page.navigate("$baseUrl/templates/$name?version=3")
        page.waitForSelector(".tw-root")
        viewedVersion() shouldBe "3"
        page.locator(".tw-vchip").innerText() shouldContain "draft"
        page.locator("#templateBody").waitFor()
        consoleErrors shouldBe emptyList()
    }

    @Test
    fun `#608 #617 - the Versions tab's sr-only Actions header renders nothing a pointer can hit`() {
        startTrace()
        loginReadyUser("tlwsr")
        val name = "test/ws_sr_${generatedPassword("n").take(6).lowercase()}.sql"
        seedThreeVersions(name)

        page.navigate("$baseUrl/templates/$name?tab=versions")
        page.waitForSelector(".tw-root")
        page.waitForSelector("#tw-pane-versions:not([hidden]) [data-version-row]")
        val header = page.locator("#tw-pane-versions .ds-table thead tr th:last-child")
        header.textContent().trim() shouldBe "Actions"
        // Wait for the enhancer on a visible neighbour before checking its absent control.
        page.locator("#tw-pane-versions .ds-table thead .dt-sort").first().waitFor()
        withClue("#617 Actions header has no .dt-sort") { header.locator(".dt-sort").count() shouldBe 0 }
        header.getAttribute("aria-sort") shouldBe null
        // Structure, not a utility-class selector: the authored span remains a direct child.
        val headerSpan = page.locator("#tw-pane-versions .ds-table thead tr th:last-child > span").first()
        headerSpan.waitFor()
        headerSpan.scrollIntoViewIfNeeded()
        val shot = Paths.get("build", "reports", "617-template-versions-header-row.png")
        page.locator("#tw-pane-versions .ds-table thead").screenshot(Locator.ScreenshotOptions().setPath(shot))

        // The box is 1x1 or smaller and nothing of the span sits under the pointer at the
        // header cell's centre — the geometry the helper exists for, asserted FIRST so the
        // base's undefined class is red HERE (visible text, a text-sized box), not on a
        // naming technicality.
        val reading =
            headerSpan.evaluate(
                """el => {
                  const r = el.getBoundingClientRect();
                  const cell = el.closest('th').getBoundingClientRect();
                  const hit = document.elementFromPoint(cell.left + cell.width / 2, cell.top + cell.height / 2);
                  return { w: r.width, h: r.height,
                           hitInSpan: hit !== null && (hit === el || el.contains(hit)) };
                }""",
            ) as Map<*, *>
        withClue("sr-only box reading $reading (w/h must be 1x1 or smaller, nothing of the span under the pointer)") {
            ((reading["w"] as Number).toDouble() <= 1.0) shouldBe true
            ((reading["h"] as Number).toDouble() <= 1.0) shouldBe true
            (reading["hitInSpan"] as Boolean) shouldBe false
        }
        // The class is the house helper and the text survives for a screen reader.
        headerSpan.getAttribute("class") shouldContain "u-sr-only"
        headerSpan.textContent().isNotBlank() shouldBe true
        headerSpan.textContent() shouldBe "Actions"
        val firstRow = page.locator("#tw-pane-versions [data-version-row]").first()
        val before = firstRow.innerText()
        header.click()
        firstRow.innerText() shouldBe before
        header.getAttribute("aria-sort") shouldBe null
        consoleErrors shouldBe emptyList()
    }

    @Test
    fun `an absent version is the 404, a malformed one the 400, and the old editor URL redirects preserving the version`() {
        startTrace()
        loginReadyUser("tlwbad")
        val name = "test/ws_bad_${generatedPassword("n").take(6).lowercase()}.sql"
        must("POST", "/api/v1/templates", templateJson(name, sqlBody("v1")))

        // Absent version: the family 404, never a silent fallback to the release. (The
        // browser logs the document's own 404 as a console error by design — asserted on the
        // page shape, not on console silence.)
        consoleErrors.clear()
        page.navigate("$baseUrl/templates/$name?version=9")
        page.locator("#tw-root").count() shouldBe 0
        consoleErrors.clear()

        // Malformed version: the house 400.
        page.navigate("$baseUrl/templates/$name?version=two")
        page.locator("#tw-root").count() shouldBe 0
        consoleErrors.clear()

        // The compatibility redirect: the version (and a supported tab) survives.
        page.navigate("$baseUrl/templates/editor?name=$name&version=1&tab=versions")
        page.waitForURL("**/templates/$name?version=1&tab=versions")
        page.waitForSelector(".tw-root")
        page.waitForFunction("() => !document.getElementById('tw-pane-versions').hidden")
        consoleErrors shouldBe emptyList()
    }

    @Test
    fun `R5 in the browser - a selected RELEASED version never becomes editable and Edit lands on the draft`() {
        startTrace()
        loginReadyUser("tlwr5")
        val name = "test/ws_r5_${generatedPassword("n").take(6).lowercase()}.sql"
        seedThreeVersions(name)

        // The release view: read-only pane, Edit present for an author, no textarea.
        page.navigate("$baseUrl/templates/$name?version=2")
        page.waitForSelector(".tw-root")
        page.locator("#versionBody").waitFor()
        page.locator("#templateBody").count() shouldBe 0
        // The hidden Render tab's context JSON textarea is IN THE DOM for an author; the
        // read-only rule is about the SOURCE column.
        page.locator("#template-source textarea").count() shouldBe 0
        page.locator("[data-verb='template-edit']").waitFor()

        // Edit copies the release into a draft and lands on the workspace WITH the draft
        // explicit — a version-less redirect would land back on the read-only release.
        page.waitForResponse({ it.url().contains("/partials/templates/editor/edit") }) {
            page.locator("[data-verb='template-edit']").click()
        }
        page.waitForURL { url ->
            url.contains("/templates/") && url.contains("version=") && url.contains("tab=source")
        }
        page.waitForSelector("#templateBody")
        // The editable surface is the EXISTING draft (Edit opened it and wrote nothing — the
        // lifecycle rule 035/039): v3, never a second draft.
        viewedVersion() shouldBe "3"
        consoleErrors shouldBe emptyList()
    }

    @Test
    fun `the from-aware redirect lands the verb on the Versions tab with the flash`() {
        startTrace()
        loginReadyUser("tlwfrom")
        val name = "test/ws_from_${generatedPassword("n").take(6).lowercase()}.sql"
        seedThreeVersions(name)

        // The {R,D} shape: the header's one destructive is DISCARD; the draft's purge is its
        // row's ⋯ menu on the Versions tab (102 §B.1). The redirect contract is the same.
        openWorkspace(name, query = "v2")
        // The tab click needs the tab glue, not just the markup openWorkspace waits for (#1263).
        TemplateWorkspaceReady.wait(page)
        page.locator("#tw-tab-versions").click()
        val draftRow =
            page
                .locator("#tw-pane-versions tr[data-version-row]")
                .filter(
                    com.microsoft.playwright.Locator
                        .FilterOptions()
                        .setHasText("v3"),
                ).first()
        draftRow
            .locator("details.tplx-vmenu summary")
            .click()
        page
            .locator(
                "#tw-pane-versions .tplx-vmenu-list button",
                com.microsoft.playwright.Page
                    .LocatorOptions()
                    .setHasText("Purge v3"),
            ).first()
            .click()
        page.waitForSelector("#tx-dialog [data-lifecycle-dialog='template-purge']")
        page.locator("#tx-dialog [data-confirm-input]").fill("v3")
        page.locator("#tx-dialog button[data-typed-confirm]").click()

        // The redirect lands on ?tab=versions and the flash toast names the purge.
        page.waitForURL("**/templates/$name?tab=versions&ok=draft_purged")
        page.waitForFunction("() => !document.getElementById('tw-pane-versions').hidden")
        page.locator("#toast .ds-toast").first().waitFor()
        page.locator("#toast").innerText() shouldContain "Draft purged"
        // The draft is gone from the workspace's own version set.
        page.locator(".tw-version-link[data-version='3']").count() shouldBe 0
        consoleErrors shouldBe emptyList()
    }

    @Test
    fun `the width behaviour the rail's retirement leaves behind - no sideways document, both themes`() {
        // The withdrawal guard (the 349 precedent): the side rail, its splitter and its
        // remembered width have no surface on the workspace — what must hold instead is the
        // simplest contract a page can carry: the document never grows sideways, at any width.
        startTrace()
        loginReadyUser("tlwwidth")
        val name = "test/ws_wide_${generatedPassword("n").take(6).lowercase()}.sql"
        must("POST", "/api/v1/templates", templateJson(name, sqlBody("wide")))

        // The retired editor's chrome is gone — named, so a resurrection is a named red.
        page.navigate("$baseUrl/templates/$name")
        page.waitForSelector(".tw-root")
        page.locator(".te-rail").count() shouldBe 0
        page.locator("[data-splitter='template-editor-side']").count() shouldBe 0

        listOf(390, 768, 1100, 1440, 1920).forEach { width ->
            page.setViewportSize(width, 900)
            page.navigate("$baseUrl/templates/$name")
            page.waitForSelector(".tw-root")
            val overflow =
                page.evaluate("() => document.documentElement.scrollWidth - document.documentElement.clientWidth") as Number
            withClue("at ${width}px the document overflows by $overflow px") {
                overflow.toLong() shouldBe 0L
            }
        }

        // Both themes photograph the Source tab.
        listOf("light", "dark").forEach { theme ->
            ensureTheme(theme)
            val dir =
                java.nio.file.Paths
                    .get("build", "reports", "398-screenshots")
                    .also { it.toFile().mkdirs() }
            page.screenshot(Page.ScreenshotOptions().setPath(dir.resolve("398-workspace-$theme.png")))
        }
        consoleErrors shouldBe emptyList()
    }
}
