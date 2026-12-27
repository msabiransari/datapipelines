package co.datapipelines.browser

import co.datapipelines.browser.ConfigurationEditorPage.Companion.ACTIVITY
import co.datapipelines.browser.ConfigurationEditorPage.Companion.API
import co.datapipelines.browser.ConfigurationEditorPage.Companion.EXPIRED
import co.datapipelines.browser.ConfigurationEditorPage.Companion.LINK
import co.datapipelines.browser.ConfigurationEditorPage.Companion.PATH
import co.datapipelines.browser.ConfigurationEditorPage.Companion.READS
import co.datapipelines.browser.ConfigurationEditorPage.Companion.SETTLE
import co.datapipelines.browser.ConfigurationEditorPage.Companion.STORES
import co.datapipelines.browser.ConfigurationEditorPerson.Companion.SESSION
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.microsoft.playwright.APIResponse
import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import com.microsoft.playwright.options.RequestOptions
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.net.HttpCookie
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Every kind of caller of the page on one shipped server, in one [business] setting that the database confirms. Each probe
 * puts its caller's credential in place again, because a refused session loses its cookie. A clue names the caller, never
 * what was sent.
 */
internal class ConfigurationEditorCallerChecks(
    private val host: ConfigurationEditorHost,
    private val base: String,
    private val business: Boolean,
) {
    /** What a refused caller gets. [location] is where an HTML reader is sent, or null when the refusal itself is the page. */
    private class Refusal(
        val status: Int,
        val code: String,
        val location: String? = null,
        val sessionRemoved: Boolean = false,
        val reason: String? = null,
    )

    fun run() {
        println("1366-caller|browser|business=$business")
        withClue("the service schema of the Business setting") { host.holdsBusinessSchema() shouldBe business }
        val before = host.changes()
        val target = saved()
        for (role in listOf("viewer", "author", "promoter", "workspace_admin")) otherRole(role)
        for (member in listOf(true, false)) demoted(member)
        for (member in listOf(true, false)) lostSession(member)
        keysAndBearers()
        host.changes() shouldBe before
        saved() shouldBe target
        // Last: nothing on this host has an active workspace after it.
        emptyInstance()
    }

    /** The values document, as a qualified page reads it. */
    private fun saved(): JsonObject {
        val reader = host.editor(base)
        val document = JsonParser.parseString(reader.api("values")).asJsonObject.getAsJsonObject("data")
        reader.page.context().close()
        return document
    }

    private fun otherRole(role: String) {
        val person = host.person(base, superAdmin = false, role = role)
        withClue(role) {
            rail(person, linked = false)
            refuses(role, person.page, ROLE_REQUIRED) { person.wears() }
        }
        person.page.context().close()
    }

    private fun demoted(member: Boolean) {
        val who = "demoted super admin, ${state(member)}"
        val person = host.person(base, member = member)
        val refusal = if (member) ROLE_REQUIRED else NO_WORKSPACE
        withClue(who) {
            admitted("super admin, ${state(member)}", person)
            withClue("the open page") { endsOnTheOpenPage(person, refusal) }
            refuses(who, person.page, refusal) { person.wears() }
            person.wears()
            rail(person, linked = false)
            host.memberships(person.id) shouldBe if (member) 1 else 0
        }
        person.page.context().close()
    }

    /** The editor that was already open when its person stopped being an administrator, without any navigation. */
    private fun endsOnTheOpenPage(
        person: ConfigurationEditorPerson,
        refusal: Refusal,
    ) {
        val editor = ConfigurationEditorPage(person.page, base)
        val address = editor.page.url()
        val before = host.changes()
        assertThat(editor.card).containsText("Saved target $TARGET")
        editor.field.fill(DRAFT)
        val refusals = refusalsSeenBy(editor.page)
        host.demote()
        editor.refresh()
        editor.page.waitForCondition { refusals.isNotEmpty() }
        refusals.first() shouldBe "${refusal.status} ${refusal.code}"
        assertThat(editor.page.locator(ROOT)).hasText(EXPIRED)
        assertThat(editor.page.locator("#settings")).hasCount(0)
        editor.page.url() shouldBe address
        holdsNothing(editor.page)
        val asked = editor.asked()
        editor.refresh()
        editor.page.waitForTimeout(SETTLE)
        asked.shouldBeEmpty()
        host.changes() shouldBe before
    }

    /** Rows about the session itself. Each starts from the same person, admitted, and changes one thing. */
    private fun lostSession(member: Boolean) {
        val person = host.person(base, member = member)
        val admin = "super admin, ${state(member)}"
        val now = Instant.now().epochSecond
        val expired = person.signedAgain(host, "iat" to now - HOUR, "exp" to now - MINUTE)
        val aged = person.signedAgain(host, "mfa_at" to now - SESSION_HOURS * HOUR - MINUTE)
        val system = person.signedAgain(host, "sub" to host.systemIdentity())
        // The token signed again without a change is admitted, so what follows is refused for the changed claim alone.
        admitted("$admin, signed again", person, person.signedAgain(host))

        admitted(admin, person)
        refuses("no session, ${state(member)}", person.page, NO_SESSION) { person.leavesSession() }
        for ((what, refusal, token) in listOf(
            Triple("expired session", SESSION_EXPIRED, expired),
            Triple("aged second factor", FACTOR, aged),
            Triple("the system identity", SESSION_INVALID, system),
        )) {
            val who = "$what, ${state(member)}"
            admitted(admin, person)
            if (refusal !== SESSION_INVALID) withClue("$who, the open page") { leavesTheOpenPage(person, refusal, token) }
            refuses(who, person.page, refusal) { person.wears(token) }
        }
        admitted(admin, person)
        host.resetFactors()
        refuses("factor reset, ${state(member)}", person.page, FACTOR) { person.wears() }
        host.memberships(person.id) shouldBe if (member) 1 else 0
        person.page.context().close()
    }

    /** An editor of its own, so that no other page of the same browser spends the refused session first. */
    private fun leavesTheOpenPage(
        person: ConfigurationEditorPerson,
        refusal: Refusal,
        token: String,
    ) {
        person.page.navigate(BLANK)
        val before = host.changes()
        val editor = ConfigurationEditorPage(person.page.context().newPage(), base).open()
        editor.field.fill(DRAFT)
        val refusals = refusalsSeenBy(editor.page)
        person.wears(token)
        editor.refresh()
        editor.page.waitForCondition { refusals.isNotEmpty() }
        refusals.first() shouldBe "${refusal.status} ${refusal.code}"
        editor.page.waitForURL("**/login?error=expired")
        holdsNothing(editor.page)
        host.changes() shouldBe before
        editor.page.close()
    }

    private fun keysAndBearers() {
        val minter = host.editor(base)
        val agents = listOf("author", "promoter", "workspace_admin").map { "mcp" to it }
        val kinds = agents + listOf("endpoint", "server", "dashboard").map { it to null }
        val bodies =
            kinds.map { (kind, role) ->
                mapOf("name" to "caller-$kind-${role ?: "key"}", "kind" to kind) + listOfNotNull(role?.let { "role" to it })
            }
        val minted = minter.page.evaluate(MINT, bodies) as List<*>
        val keys =
            kinds.zip(minted).map { (kind, answer) ->
                val (status, key) = answer as List<*>
                println("1366-mint|browser|${kind.first}|${kind.second ?: "-"}|$status|key present: ${key is String}")
                withClue("minting a key of kind $kind") {
                    status shouldBe 201
                    (key is String) shouldBe true
                }
                kind to key.toString()
            }
        minter.page.context().close()
        val caller = host.guest()
        for ((kind, key) in keys) {
            val refusal = Refusal(403, "endpoint.key_kind_refused", reason = "${kind.first}_key_off_surface")
            refuses(listOfNotNull(kind.first, "key", kind.second).joinToString(" "), caller, refusal, "DP-API-Key" to key)
        }
        val agent = keys.first { it.first.second == "workspace_admin" }.second
        val server = keys.first { it.first.first == "server" }.second
        refuses("the mcp key as a bearer", caller, NO_SESSION, "Authorization" to "Bearer $agent")
        refuses("the server key as a promotion key", caller, NO_SESSION, "DP-Promotion-Key" to server)
        refuses("an unverified Business bearer", caller, NO_SESSION, "Authorization" to "Bearer ${UUID.randomUUID()}")
        caller.context().close()
    }

    /** The qualified person keeps the page while no workspace of the instance is active. The state is read on both sides. */
    private fun emptyInstance() {
        val person = host.person(base, member = false)
        val who = "super admin, empty instance"
        admitted("super admin, no membership", person)
        val before = host.changes()

        fun noWorkspaceAtAll() {
            host.activeWorkspaces() shouldBe 0
            host.memberships(person.id) shouldBe 0
            person.wears()
            val content = asks(who, person.page, "/api/v1/pipelines", null, null)
            content.status() shouldBe 404
            code(content) shouldBe "workspace.not_found"
        }
        host.emptyInstance()
        withClue("before the empty instance's probes") { noWorkspaceAtAll() }
        admitted(who, person)
        withClue("after the empty instance's probes") { noWorkspaceAtAll() }
        host.changes() shouldBe before
    }

    /** The control of every other row. It ends with the editor open, and asks for everything with the session put in place. */
    private fun admitted(
        who: String,
        person: ConfigurationEditorPerson,
        token: String? = null,
    ) = withClue(who) {
        val page = person.page
        page.navigate(BLANK)
        person.wears(token)
        rail(person, linked = true)
        page.navigate(BLANK)
        for (accept in listOf(HTML, null)) {
            person.wears(token)
            val answer = asks(who, page, PATH, accept, null)
            answer.status() shouldBe 200
            answer.headers()["cache-control"].orEmpty() shouldContain "no-store"
            answer.text() shouldContain "id=\"configuration-editor\""
        }
        for (path in READS + "history") {
            person.wears(token)
            val answer = asks(who, page, "$API/$path", null, null)
            answer.status() shouldBe 200
            answer.headers()["cache-control"].orEmpty() shouldContain "no-store"
            JsonParser.parseString(answer.text()).asJsonObject.has("data") shouldBe true
        }
        person.wears(token)
        val loaded = mutableMapOf<String, Int>()
        page.onResponse { if (API in it.url()) loaded.putIfAbsent(it.url().substringAfterLast('/'), it.status()) }
        requireNotNull(page.navigate(base + PATH)).status() shouldBe 200
        URI(page.url()).path shouldBe PATH
        assertThat(page.locator("#entries tr a").first()).isVisible()
        page.locator("#entries tr[data-key='$ACTIVITY'] a").click()
        assertThat(page.locator("#detail input[data-key='$ACTIVITY']")).isVisible()
        for (read in READS) withClue(read) { loaded[read] shouldBe 200 }
    }

    /**
     * No probe may hand out the editor or a setting. [credential] is a header that a caller without a browser sends. Such a
     * caller has no page to navigate to.
     */
    private fun refuses(
        who: String,
        page: Page,
        refusal: Refusal,
        credential: Pair<String, String>? = null,
        wears: () -> Unit = {},
    ) = withClue(who) {
        val before = host.changes()
        // An editor that is still open would ask too, and spend the credential of the next probe.
        page.navigate(BLANK)
        wears()
        val reader = asks(who, page, PATH, HTML, credential)
        if (refusal.location == null) refused(reader, refusal) else redirected(reader, refusal.location)
        discloses(reader)
        wears()
        val plain = asks(who, page, PATH, null, credential)
        refused(plain, refusal)
        discloses(plain)
        if (credential == null) {
            wears()
            navigates(page, refusal)
        }
        val removals = plain.headersArray().filter { it.name.equals("set-cookie", ignoreCase = true) && it.value.startsWith("$SESSION=") }
        withClue("the session cookie is removed") {
            val cookies = removals.map { HttpCookie.parse(it.value).single() }
            cookies.any { it.value.isEmpty() && it.maxAge == 0L } shouldBe refusal.sessionRemoved
            removals.size shouldBe if (refusal.sessionRemoved) 1 else 0
            if (refusal.sessionRemoved) page.context().cookies().none { it.name == SESSION } shouldBe true
        }
        for (path in READS + "history") {
            wears()
            withClue(path) {
                val answer = asks(who, page, "$API/$path", null, credential)
                refused(answer, refusal)
                discloses(answer)
            }
        }
        host.changes() shouldBe before
    }

    private fun navigates(
        page: Page,
        refusal: Refusal,
    ) {
        val answer = requireNotNull(page.navigate(base + PATH))
        val address = URI(page.url())
        if (refusal.location == null) answer.status() shouldBe refusal.status
        listOfNotNull(address.path, address.query).joinToString("?") shouldBe (refusal.location ?: PATH)
        answer.headers()["cache-control"].orEmpty() shouldContain "no-store"
        assertThat(page.locator(ROOT)).hasCount(0)
        page.content() shouldNotContain "configuration-editor"
        page.content() shouldNotContain ACTIVITY
    }

    private fun redirected(
        answer: APIResponse,
        location: String,
    ) {
        answer.status() shouldBe 302
        val sent = answer.headers()["location"].orEmpty()
        // The two redirects are written by different parts of the server, and only this one may carry the host.
        (if (location == NO_WORKSPACE_PAGE) URI(sent).path else sent) shouldBe location
    }

    private fun refused(
        answer: APIResponse,
        refusal: Refusal,
    ) {
        answer.status() shouldBe refusal.status
        code(answer) shouldBe refusal.code
        refusal.reason?.let { details(answer)?.get("reason")?.asString shouldBe it }
        answer.headers().containsKey("location") shouldBe false
    }

    private fun discloses(answer: APIResponse) {
        answer.headers()["cache-control"].orEmpty() shouldContain "no-store"
        answer.text() shouldNotContain "configuration-editor"
        answer.text() shouldNotContain ACTIVITY
        answer.text() shouldNotContain "\"data\""
    }

    /** One request with the cookies in place and at most one header more, recorded by the names of what it carried. */
    private fun asks(
        who: String,
        page: Page,
        path: String,
        accept: String?,
        credential: Pair<String, String>?,
    ): APIResponse {
        val options = RequestOptions.create().setMaxRedirects(0)
        accept?.let { options.setHeader("Accept", it) }
        credential?.let { (name, value) -> options.setHeader(name, value) }
        val carrier = credential?.first ?: if (page.context().cookies().any { it.name == SESSION }) SESSION else "none"
        val answer = page.context().request().get(base + path, options)
        val sent = answer.headers()["location"] ?: "-"
        val reason = details(answer)?.get("reason")?.asString ?: "-"
        val fields = listOf(who, "GET", path, accept ?: "*/*", carrier, answer.status(), sent, code(answer) ?: "-", reason)
        println("1366-caller|browser|" + fields.joinToString("|"))
        return answer
    }

    private fun error(answer: APIResponse): JsonObject? =
        answer.text().takeIf { it.startsWith("{") }?.let { JsonParser.parseString(it).asJsonObject.getAsJsonObject("error") }

    private fun code(answer: APIResponse): String? = error(answer)?.get("code")?.asString

    private fun details(answer: APIResponse): JsonObject? = error(answer)?.getAsJsonObject("details")

    /** The rail is looked for on the page where the sign-in landed: a refused page has none, whoever asks for it. */
    private fun rail(
        person: ConfigurationEditorPerson,
        linked: Boolean,
    ) {
        requireNotNull(person.page.navigate(person.landing)).status() shouldBe 200
        assertThat(person.page.locator("nav.app-nav")).isVisible()
        val link = person.page.locator(LINK)
        if (linked) assertThat(link).isVisible() else assertThat(link).hasCount(0)
    }

    private fun holdsNothing(page: Page) {
        for (text in listOf(page.content(), page.evaluate(STORES).toString())) {
            for (part in listOf("$TARGET", DRAFT, ACTIVITY)) withClue(part) { (part in text) shouldBe false }
        }
    }

    /**
     * The status and code of each refusal that the server gives this document from now on. They are read before the page's
     * own script sees the answer, because a signed-out page leaves at once and takes the body with it.
     */
    private fun refusalsSeenBy(page: Page): List<String> {
        val seen = CopyOnWriteArrayList<String>()
        page.exposeFunction("configurationRefusal") { (status, code) -> seen.add("$status $code") }
        page.evaluate(REPORT_REFUSALS, API)
        return seen
    }

    private fun state(member: Boolean) = if (member) "member" else "no membership"

    companion object {
        /** The saved window of these hosts: a number that nothing else on a page or in a store holds by chance. */
        const val TARGET = 23517
        private const val DRAFT = "31873"
        private const val ROOT = "#configuration-editor"
        private const val BLANK = "about:blank"
        private const val HTML = "text/html"
        private const val NO_WORKSPACE_PAGE = "/workspaces"
        private const val MINUTE = 60L
        private const val HOUR = 3600L

        /** The default of `datapipelines.auth.jwt.ttl-hours`, which this host does not set. */
        private const val SESSION_HOURS = 8L
        private val ROLE_REQUIRED = Refusal(403, "auth.role_required")
        private val NO_WORKSPACE = Refusal(404, "workspace.not_found", NO_WORKSPACE_PAGE)
        private val NO_SESSION = Refusal(401, "auth.api_key.missing", "/login")
        private val SESSION_EXPIRED = Refusal(401, "auth.session.expired", "/login", sessionRemoved = true)
        private val SESSION_INVALID = Refusal(401, "auth.session.invalid", "/login", sessionRemoved = true)
        private val FACTOR = Refusal(401, "auth.mfa_required", "/login?error=mfa_required", sessionRemoved = true)

        private const val REPORT_REFUSALS =
            """api => {
                const send = window.fetch;
                window.fetch = async (path, init) => {
                    const answer = await send(path, init);
                    if (String(path).startsWith(api) && !answer.ok) {
                        await window.configurationRefusal(answer.status, (await answer.clone().json()).error.code);
                    }
                    return answer;
                };
            }"""

        /** Answers with a status and a key for each body, in their order. */
        private const val MINT =
            """async bodies => {
                const headers = {'Content-Type': 'application/json', 'DP-CSRF-Token': window.DpCsrf.token()};
                const minted = [];
                for (const body of bodies) {
                    const init = {method: 'POST', headers, body: JSON.stringify(body)};
                    const response = await fetch('/api/v1/auth/api-keys', init);
                    minted.push([response.status, (await response.json()).data?.key ?? null]);
                }
                return minted;
            }"""
    }
}
