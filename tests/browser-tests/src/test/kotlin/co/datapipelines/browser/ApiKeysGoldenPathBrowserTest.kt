package co.datapipelines.browser

import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.options.AriaRole
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.DriverManager

/**
 * Golden path 8 of the release checklist: API keys — since 179 (D16/D17) the workspace's keys on
 * `/api-keys`. Keys v2 (233, A15) retired the login-minted MCP key and its top-bar chip: every
 * key, `mcp` included, is created on this page, so the chip's leg of the path (prefix, copy,
 * delete-to-rotate) left with it — the `user` kind the form once refused is `mcp` now, offered
 * with the role the creator may give.
 *
 * The property that matters most for release confidence is ONCE-NESS: the plaintext of an
 * admin-minted key appears in exactly ONE render (`#keyCreated`) and never again — a reload
 * must not show it. Around it, the KINDS contract: `endpoint` and `server` mint from the
 * form, and `user` is REFUSED (the login hook mints those) — with the refusal surfacing as
 * the toast, not a dead form.
 *
 * #1137 adds the Keys page's "Allow namespace writes" box: on an authoring deployment with mutations switched on (this
 * class's context), an administrator ticks it at a parent node, and a child mutation route with no exact grant becomes
 * callable; clearing it withdraws that on the next fresh call while GET, a sibling binding and an exact grant stay.
 */
class ApiKeysGoldenPathBrowserTest : BrowserSuite() {
    private fun loginReadyUser(): LocalUser {
        val user =
            seedLocalUser(
                uniqueEmail("keys-" + generatedPassword("u").take(8)),
                generatedPassword("pw"),
                mustChange = false,
            )
        login(user.email, user.oneTimePassword)
        page.waitForURL("**/dashboard")
        createWorkspace("keysws-" + generatedPassword("w").take(8).lowercase())
        return user
    }

    /** Opens the modal on /api-keys, fills the form for [kind], submits, waits for the secret panel. */
    private fun mint(
        kind: String,
        name: String,
        bind: String? = null,
    ): String {
        page.click("text=New API key")
        page.check("#createKeyForm input[name=kind][value=$kind]")
        page.fill("#key-name", name)
        if (bind != null) page.check("#createKeyForm input[name=bindings][value=\"$bind\"]")
        val mint =
            page.waitForResponse("**/partials/api-keys") {
                page.click("#createKeyForm button[type=submit]")
            }
        mint.status() shouldBe 200
        page.waitForSelector("#keyCreated")
        // The credential renders in a readonly INPUT (a form value, invisible to innerText) —
        // the full dpk_<id>.<secret> string is the input's value.
        return page.locator("#keyCreated input[type=text]").inputValue()
    }

    private fun rowFor(name: String): Locator = page.locator("tr", Page.LocatorOptions().setHasText(name)).first()

    @Test
    fun `a minted API key's secret is shown exactly once`() {
        startTrace()
        loginReadyUser()

        page.navigate("$baseUrl/api-keys")
        page.waitForURL("**/api-keys")
        val credential = mint(kind = "endpoint", name = "browser-ci")

        credential shouldContain "dpk_"
        // The SECRET half is what must never appear again — the id half legitimately stays
        // (the create panel's prefix chip and the row's prefix).
        val secretHalf = credential.substringAfterLast(".")
        rowFor("browser-ci").waitFor()

        // ONCE-NESS: a reload must not show the secret half again.
        page.reload()
        page.waitForSelector("#keys-table")
        rowFor("browser-ci").waitFor()
        page.content() shouldNotContain secretHalf
    }

    @Test
    fun `endpoint and server mint from the one form, and user is not offered at all`() {
        startTrace()
        loginReadyUser()
        page.navigate("$baseUrl/api-keys")
        page.waitForURL("**/api-keys")

        // The binding picker always offers the root, whether or not this workspace has
        // published anything — associating there authorises the whole tree.
        mint(kind = "endpoint", name = "kind-endpoint", bind = "/")
        // The seeded browser user is an admin, which is what makes the server card visible.
        mint(kind = "server", name = "kind-server")

        page.reload()
        page.waitForSelector("#keys-table")

        rowFor("kind-endpoint").locator("text=/**").first().waitFor()
        // A server key has no bindings to show: never an empty-looking cell.
        rowFor("kind-server").waitFor()

        // D16: `user` is not offered at all — the login hook mints those, and a form that
        // offered it would be offering the service's `auth.key_kind_not_mintable` refusal
        // (the refusal of a hand-crafted POST is ApiKeyMintingTest's, over the wire).
        page.click("text=New API key")
        page.locator("#key-modal").waitFor()
        page.locator("#createKeyForm input[name=kind][value=user]").count() shouldBe 0
    }

    @Test
    fun `deleting removes the live affordance and marks the row dead`() {
        startTrace()
        loginReadyUser()
        page.navigate("$baseUrl/api-keys")
        page.waitForURL("**/api-keys")
        mint(kind = "endpoint", name = "to-delete")

        // The confirm dialog is a native confirm() — accept it for this run.
        page.onDialog { it.accept() }
        page.waitForResponse("**/partials/api-keys/*") {
            rowFor("to-delete")
                .getByRole(AriaRole.BUTTON, Locator.GetByRoleOptions().setName("Delete"))
                .click()
        }
        rowFor("to-delete").locator("text=deleted").waitFor()
    }

    @Test
    fun `allow namespace writes - ticked and saved it survives a reload and admits a child write, cleared it withdraws it`() {
        startTrace()
        loginReadyUser()
        page.navigate("$baseUrl/api-keys")
        page.waitForURL("**/api-keys")
        val suffix = generatedPassword("s").take(8).lowercase().filter { it.isLetterOrDigit() }
        val ns = "/nw$suffix/v1"
        val sibling = "/nw$suffix/v2"
        val fx = PublishedMutationAuthoringFixtures(page, baseUrl, suffix)
        seedNamespace(fx, suffix, ns, sibling)

        val credential = mint(kind = "endpoint", name = "nw-dev", bind = ns)
        page.reload()
        page.waitForSelector("#keys-table")
        // One save: the sibling node, the exact grant on the sibling's PUT, and the namespace box at the parent.
        editAssociations("nw-dev") { form ->
            form.locator("input[name=bindings][value=\"$sibling\"]").check()
            form.locator("input[name=grants][value=\"PUT $sibling/other\"]").check()
            form.locator("input[name=namespaceWrites][value=\"$ns\"]").check()
        }
        page.reload()
        page.waitForSelector("#keys-table")
        withClue("the stored marker is drawn checked after a reload") { markerBox("nw-dev", ns).isChecked shouldBe true }
        grantsOf(credential) shouldBe listOf("GET $ns true", "GET $sibling false", "PUT $sibling/other false")

        val admitted = fx.call(credential, "PUT", "/api$ns/items", "nw-$suffix-1")
        withClue(admitted.body()) { admitted.statusCode() shouldBe 200 }
        fx.count("SELECT length(state) - 7 FROM pm_state WHERE name = 'put-target'") shouldBe 1

        editAssociations("nw-dev") { form -> form.locator("input[name=namespaceWrites][value=\"$ns\"]").uncheck() }
        page.reload()
        page.waitForSelector("#keys-table")
        withClue("the cleared marker is drawn unchecked after a reload") { markerBox("nw-dev", ns).isChecked shouldBe false }
        grantsOf(credential) shouldBe listOf("GET $ns false", "GET $sibling false", "PUT $sibling/other false")

        val withdrawn = fx.call(credential, "PUT", "/api$ns/items", "nw-$suffix-2")
        withClue(withdrawn.body()) {
            withdrawn.statusCode() shouldBe 405
            withdrawn.headers().firstValue("Allow").orElse("") shouldBe "GET"
        }
        fx.count("SELECT length(state) - 7 FROM pm_state WHERE name = 'put-target'") shouldBe 1
        withClue("GET under the parent still works") { fx.call(credential, "GET", "/api$ns/items").statusCode() shouldBe 200 }
        withClue("the sibling binding survived both saves") { fx.call(credential, "GET", "/api$sibling/other").statusCode() shouldBe 200 }
        val exact = fx.call(credential, "PUT", "/api$sibling/other", "nw-$suffix-3")
        withClue("the exact grant survived both saves: ${exact.body()}") { exact.statusCode() shouldBe 200 }
        fx.count("SELECT length(state) - 7 FROM pm_state WHERE name = 'delete-target'") shouldBe 1
    }

    /** GET + PUT at `<ns>/items` and at `<sibling>/other`, each PUT appending one character to its own pm_state row. */
    private fun seedNamespace(
        fx: PublishedMutationAuthoringFixtures,
        suffix: String,
        ns: String,
        sibling: String,
    ) {
        fx.seedTarget()
        val read = "test/nw_${suffix}_read.sql"
        fx.sqlTemplate(read, "SELECT state FROM pm_state ORDER BY name")
        fx.pipeline("test/nw_${suffix}_read", "[${node("read", "DQL", read, fx.datasource)}]")
        listOf("items" to "put-target", "other" to "delete-target").forEach { (name, row) ->
            val template = "test/nw_${suffix}_$name.sql"
            fx.sqlTemplate(template, "UPDATE pm_state SET state = state || 'x' WHERE name = '$row'")
            fx.pipeline("test/nw_${suffix}_$name", "[${node("write", "DML", template, fx.datasource)}]")
        }
        listOf(
            fx.publish("$ns/items", "GET", "test/nw_${suffix}_read"),
            fx.publish("$ns/items", "PUT", "test/nw_${suffix}_items"),
            fx.publish("$sibling/other", "GET", "test/nw_${suffix}_read"),
            fx.publish("$sibling/other", "PUT", "test/nw_${suffix}_other"),
        ).forEach(fx::releaseOverRest)
        page.navigate("$baseUrl/api-keys")
        page.waitForSelector("#keys-table")
    }

    /** One DQL read or DML update node over [template] on [datasource]. */
    private fun node(
        id: String,
        type: String,
        template: String,
        datasource: String,
    ) = """{"id":"$id","description":"$id","type":"$type","source":"$datasource","template":{"id":"$template","version":1},""" +
        (if (type == "DML") """"operation":"update",""" else "") +
        """"output":{"target":"caller"},"depends_on":[]}"""

    /** Opens the row's association editor, applies [change], saves, and waits for the redrawn rows. */
    private fun editAssociations(
        name: String,
        change: (Locator) -> Unit,
    ) {
        val row = rowFor(name)
        row.locator("details.app-assoc summary").first().click()
        val form = row.locator("form.app-assoc-form").first()
        change(form)
        page
            .waitForResponse({ it.url().contains("/bindings") && it.request().method() == "POST" }) {
                form.locator("button[type=submit]").click()
            }.status() shouldBe 200
        rowFor(name).waitFor()
    }

    private fun markerBox(
        name: String,
        node: String,
    ): Locator = rowFor(name).locator("form.app-assoc-form input[name=namespaceWrites][value=\"$node\"]")

    /** The key's rows as stored — `METHOD path marker`, sorted: the second client's read of the metadata database. */
    private fun grantsOf(credential: String): List<String> =
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { c ->
            c
                .prepareStatement(
                    "SELECT method || ' ' || path_prefix || ' ' || allow_namespace_writes::text FROM endpoint_key_bindings " +
                        "WHERE api_key_id = ?",
                ).use { s ->
                    s.setString(1, credential.substringBefore('.'))
                    s.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }.sorted()
                }
        }

    @Test
    fun `the old settings screen points at the Keys page`() {
        startTrace()
        loginReadyUser()

        page.navigate("$baseUrl/settings/api-keys")
        page.waitForURL("**/settings/api-keys")

        // 091 reduced it to a link; 179 repointed it at the chip; keys v2 at the Keys page. Two
        // key tables would be two answers to one question.
        page.content() shouldNotContain "id=\"keys-table\""
        page.content() shouldContain "Keys page"
        // The old pointer's sentence, not the words "top bar" — the layout's own comments name the bar.
        page.content() shouldNotContain "MCP key is in the top bar"
        page.click("text=Manage API keys")
        page.waitForURL("**/api-keys")
        page.waitForSelector("#keys-table")
    }

    private companion object {
        /** #1137 — the namespace box needs an authoring deployment that serves mutation routes; both stated, not inherited. */
        @DynamicPropertySource
        @JvmStatic
        fun namespaceWrites(registry: DynamicPropertyRegistry) {
            registry.add("datapipelines.deployment.authoring-enabled") { "true" }
            registry.add("datapipelines.endpoints.mutations-enabled") { "true" }
        }
    }
}
