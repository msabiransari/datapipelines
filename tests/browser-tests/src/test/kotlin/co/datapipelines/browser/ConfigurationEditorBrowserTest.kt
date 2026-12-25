package co.datapipelines.browser

import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.LocatorAssertions.HasValueOptions
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

class ConfigurationEditorBrowserTest {
    @Test
    fun pageAuthority() {
        ConfigurationEditorHost().use { host ->
            val base = host.start().server()
            val guest = host.guest()
            val first = requireNotNull(guest.navigate(base + PAGE))
            first.headers()["cache-control"].orEmpty() shouldContain "no-store"
            guest.locator("#configuration-editor").count() shouldBe 0
            for (role in listOf("workspace_admin", "viewer", "author", "promoter")) {
                val member = host.signedIn(base, superAdmin = false, role = role)
                assertThat(member.locator(LINK)).hasCount(0)
                val refusal = requireNotNull(member.navigate(base + PAGE))
                refusal.status() shouldBe 403
                refusal.headers()["cache-control"].orEmpty() shouldContain "no-store"
                member.locator("#configuration-editor").count() shouldBe 0
                member.context().close()
            }
            val admin = host.signedIn(base, member = false)
            assertThat(admin.locator(LINK)).isVisible()
            val answer = requireNotNull(admin.navigate(base + PAGE))
            answer.status() shouldBe 200
            answer.headers()["cache-control"].orEmpty() shouldContain "no-store"
            assertThat(admin.locator("#configuration-editor")).isVisible()
            assertThat(admin.locator("#settings input").first()).isVisible()
        }
    }

    @Test
    fun genericControls() {
        fixture { page ->
            val controls = page.locator("#settings [data-key] > label :is(input,select)")
            val approved = page.evaluate(
                """async () => {
                    const response = await fetch('$API/catalog');
                    const settings = (await response.json()).data.descriptors;
                    return settings.filter(d => d.ui_editable).map(d => d.key).sort();
                }""",
            )
            val actual = controls.evaluateAll("nodes => nodes.map(n => n.dataset.key).sort()")
            actual shouldBe approved
            (actual as List<*>).contains(ConfigurationEditorFixture.EXTRA) shouldBe true
            page.selectOption("#visibility", "all")
            page.fill("#query", "FIXTURE_WINDOW_DAYS")
            assertThat(page.locator("#settings article:visible")).hasCount(1)
            page.click("#clear")
            assertThat(page.locator("#settings article:visible")).hasCount(8)
            val days = page.locator(INPUT)
            days.fill("0")
            days.press("Tab")
            page.locator("article[data-key='$ACTIVITY'] [data-verb=configuration-preview]").click()
            assertThat(days).isFocused()
            assertThat(days).hasAttribute("aria-invalid", "true")
            assertThat(page.locator("#settings select[data-key$='.enabled']")).hasValue("false")
            assertThat(page.locator("#settings input[data-key$='.wait-seconds']")).hasValue("0")
            assertThat(page.locator("#settings input[data-key$='.note']")).hasValue("")
            assertThat(page.locator("#settings select[data-key$='.stance'] option")).hasCount(2)
        }
    }

    @Test
    fun literalContent() {
        fixture { page ->
            val note = page.locator("article[data-key$='.note']")
            assertThat(note).containsText(ConfigurationEditorFixture.LITERAL)
            note.locator("img").count() shouldBe 0
            val destination = java.net.URI(note.locator("a").first().getAttribute("href"))
            destination.path shouldBe "/docs/configuration"
            destination.isAbsolute shouldBe false
            val candidate = "<i>x"
            note.locator("input").fill(candidate)
            note.locator("[data-verb=configuration-preview]").click()
            assertThat(note.locator("[role=status]")).containsText(candidate)
            note.locator("i").count() shouldBe 0
            (page.evaluate("() => JSON.stringify([location.href, localStorage, sessionStorage])") as String)
                .contains(candidate) shouldBe false
        }
    }

    @Test
    fun saveAcrossServers() {
        ConfigurationEditorHost().use { host ->
            val first = host.start().server()
            val other = host.server(deployedDays = 9)
            val editor = host.signedIn(first)
            val peer = host.signedIn(other)
            listOf(editor to first, peer to other).forEach { (page, uri) ->
                page.navigate(uri + PAGE)
                assertThat(page.locator(INPUT)).hasValue("14")
                assertThat(page.locator("#fleet")).containsText("revision 1")
            }
            host.seedOverview()
            val firstBoot = editor.evaluate(STATUS)
            val secondBoot = peer.evaluate(STATUS)
            (firstBoot != secondBoot) shouldBe true
            overview(editor) shouldBe "2"
            overview(peer) shouldBe "2"
            preview(editor, "7")
            overview(editor) shouldBe "2"
            overview(peer) shouldBe "2"
            assertThat(peer.locator(INPUT)).hasValue("14")
            save(editor)
            assertThat(peer.locator(INPUT)).hasValue("7", HasValueOptions().setTimeout(60000.0))
            for (page in listOf(editor, peer)) {
                assertThat(page.locator("#fleet")).containsText("revision 2")
                assertThat(page.locator("#settings article:visible summary")).containsText("Applied")
                overview(page) shouldBe "1"
            }
        }
    }

    @Test
    fun conflictAndReplay() {
        ConfigurationEditorHost().use { host ->
            val base = host.start().server()
            val editor = host.signedIn(base)
            val rival = host.signedIn(base)
            listOf(editor, rival).forEach { it.navigate(base + PAGE) }
            preview(editor, "7")
            preview(rival, "9")
            save(rival)
            assertThat(editor.locator("#fleet")).containsText("revision 2")
            assertThat(editor.locator(INPUT)).hasValue("7")
            assertThat(editor.locator(SAVE)).isDisabled()
            preview(editor, "7")
            val sent = mutableListOf<Pair<String, String>>()
            editor.route("**/configuration/values") { route ->
                val request = route.request()
                if (request.method() == "PUT") {
                    sent.add(request.headers().getValue("idempotency-key") to requireNotNull(request.postData()))
                    if (sent.size == 1) {
                        route.fetch().status() shouldBe 200
                        route.abort()
                    } else {
                        route.resume()
                    }
                } else {
                    route.resume()
                }
            }
            editor.click(SAVE)
            editor.click("#retry")
            assertThat(editor.locator("#notice")).containsText("Saved revision 3")
            sent.size shouldBe 2
            sent.first() shouldBe sent.last()
            historySize(editor) shouldBe 3
        }
    }

    @Test
    fun resetAndUndo() {
        ConfigurationEditorHost().use { host ->
            val base = host.start().server(deployedDays = 21)
            val editor = host.signedIn(base)
            editor.navigate(base + PAGE)
            host.seedOverview()
            preview(editor, "7")
            save(editor)
            assertThat(editor.locator(INPUT)).hasValue("7")
            editor.click("[data-verb=configuration-reset]")
            editor.click(PREVIEW)
            save(editor)
            assertThat(editor.locator(INPUT)).hasValue("21")
            editor.click("#history")
            editor.getByText("Compare revision 2").click()
            editor.click("[data-verb=configuration-restore]")
            editor.click(PREVIEW)
            save(editor)
            assertThat(editor.locator(INPUT)).hasValue("7")
            assertThat(editor.locator("#fleet")).containsText("revision 4")
            overview(editor) shouldBe "1"
            historySize(editor) shouldBe 4
        }
    }

    @Test
    fun tamperedControl() {
        fixture { page ->
            page.selectOption("#visibility", "all")
            val fixed = page.locator("article[data-key='spring.datasource.url']")
            assertThat(fixed).isVisible()
            assertThat(fixed.locator("input,select")).hasCount(0)
            val count = historySize(page)
            val before = host.changes()
            fixed.evaluate(
                """el => {
                    const field = document.createElement("input");
                    field.value = "jdbc:postgresql://example.invalid/fixture";
                    field.dataset.key = el.dataset.key;
                    el.append(field);
                }""",
            )
            val refusals = page.evaluate(
                """async () => {
                    const headers = {'Content-Type':'application/json', 'DP-CSRF-Token':window.DpCsrf.token()};
                    headers['If-Match'] = (await fetch('$API/values')).headers.get('ETag');
                    const field = document.querySelector("input[data-key='spring.datasource.url']");
                    const change = {key: field.dataset.key, action: 'set', value: field.value};
                    const replies = [];
                    for (const extra of [{}, {ui_editable:true}]) {
                        headers['Idempotency-Key'] = crypto.randomUUID();
                        const response = await fetch('$API/values', {method:'PUT',headers,
                            body: JSON.stringify({changes:[{...change,...extra}]})});
                        replies.push([response.status, (await response.json()).error.code]);
                    }
                    return replies;
                }""",
            )
            refusals shouldBe listOf(listOf(403, "configuration.read_only"), listOf(400, "configuration.invalid"))
            historySize(page) shouldBe count
            host.changes() shouldBe before
            preview(page, "7")
            save(page)
            historySize(page) shouldBe count + 1
        }
    }

    @Test
    fun fleetAndErrors() {
        ConfigurationEditorHost().use { host ->
            val base = host.start().server()
            val page = host.signedIn(base)
            val original =
                page.evaluate(
                    """async () => {
                        const result = await fetch('$API/status');
                        return await result.text();
                    }""",
                ).toString()
            page.route("**/configuration/status") { route ->
                route.fulfill(com.microsoft.playwright.Route.FulfillOptions().setContentType("application/json").setBody(original))
            }
            page.navigate(base + PAGE)
            assertThat(page.locator(INPUT)).hasValue("14")
            page.fill(INPUT, "9")
            val cases =
                mapOf(
                    "pending" to listOf("awaiting_revision"),
                    "failed" to listOf("validation_failed", "bind_failed", "readback_mismatch"),
                    "unknown" to listOf("expired", "no_sample", "inactive", "unsupported_key"),
                )
            page.locator("#settings article:visible summary").click()
            for ((status, reasons) in cases) {
                for (reason in reasons) {
                    val payload = page.evaluate(
                        """([raw, status, reason]) => {
                            const response = JSON.parse(raw);
                            const row = response.data.instances[0].settings['$ACTIVITY'];
                            Object.assign(row, { status, reason_code:reason });
                            return JSON.stringify(response);
                        }""",
                        listOf(original, status, reason),
                    ).toString()
                    page.unroute("**/configuration/status")
                    page.route("**/configuration/status") { route ->
                        route.fulfill(com.microsoft.playwright.Route.FulfillOptions().setContentType("application/json").setBody(payload))
                    }
                    page.evaluate("() => document.dispatchEvent(new Event('visibilitychange'))")
                    assertThat(page.locator("#settings article:visible details")).containsText(reason)
                    assertThat(page.locator(INPUT)).hasValue("9")
                }
            }
            page.unroute("**/configuration/status")
            page.route("**/configuration/status") { route ->
                route.fulfill(com.microsoft.playwright.Route.FulfillOptions().setStatus(503).setBody("{}"))
            }
            page.evaluate("() => document.dispatchEvent(new Event('visibilitychange'))")
            assertThat(page.locator("#fleet")).containsText("Unknown")
            assertThat(page.locator(INPUT)).hasValue("9")
        }
    }

    @Test
    fun demotionBeforeSave() {
        ConfigurationEditorFailureChecks.demotionBeforeSave()
    }

    @Test
    fun formHelpParity() {
        ConfigurationEditorFailureChecks.formHelpParity()
    }

    @Test
    fun refusalsKeepTheirRecovery() {
        ConfigurationEditorFailureChecks.refusalsKeepTheirRecovery()
    }

    private fun overview(page: Page): String =
        page.evaluate(
            """async () => {
                const page = await fetch('/overview/pipelines');
                const html = new DOMParser().parseFromString(await page.text(), 'text/html');
                return html.querySelector('[data-count=actively-developed] .app-overview-count-v').textContent.trim();
            }""",
        ).toString()

    private fun historySize(page: Page): Int =
        (page.evaluate("async () => (await (await fetch('$API/history')).json()).data.items.length") as Number).toInt()

    private fun preview(page: Page, value: String) {
        page.fill(INPUT, value)
        page.click(PREVIEW)
        assertThat(page.locator(SAVE)).isEnabled()
    }

    private fun save(page: Page) {
        page.click(SAVE)
        assertThat(page.locator("#notice")).containsText("Saved revision")
    }

    private fun fixture(work: (Page) -> Unit) {
        ConfigurationEditorHost().use { host ->
            val base = host.start().server(fixture = true)
            val page = host.signedIn(base)
            page.navigate(base + PAGE)
            page.locator("#settings input").first().waitFor()
            work(page)
        }
    }

    private companion object {
        const val ACTIVITY = "datapipelines.ui.actively-developed-days"
        const val INPUT = "#settings input[data-key='$ACTIVITY']"
        const val PREVIEW = "[data-verb=configuration-preview]:visible"
        const val SAVE = "[data-verb=configuration-save]:visible"
        const val API = "/api/system/v1/admin/configuration"
        const val STATUS = "async () => (await (await fetch('$API/status')).json()).data.serving_boot_id"
        const val PAGE = "/admin/configuration"
        const val LINK = "a[href='$PAGE']"
    }
}
