package co.datapipelines.browser

import com.google.gson.Gson
import com.microsoft.playwright.Browser
import com.microsoft.playwright.Page
import com.microsoft.playwright.Response
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1293 r5 W4: the Business create forms in a real browser, against an application with Business on and the test
 * caller port. The provider-binding form is the case: its holder creates a row, a caller without the permission is
 * refused on the page and on a direct request, and a page proof that went stale after the page loaded is refused.
 * Without a caller port the Business page answers `404`; that case stays in [AdminAuthRegistryBrowserTest] and
 * `BusinessRegistryInventoryE2eTest`. Every case reads `business_auth.provider_bindings`, and the suite fails a case
 * that drew a CSP violation.
 */
class AdminAuthBusinessBrowserTest : BrowserSuite() {
    @Test
    fun `W4 - a holder of providers_configure submits the binding form and the row exists`() {
        val page = pageAs(HOLDER)
        val urls = mutableListOf<String>()
        page.onRequest { urls += it.url() }
        page.navigate("${host.baseUrl}$PAGE").status() shouldBe HTTP_OK
        val label = "w4-ok-${suffix()}"
        val response = submitBinding(page, targetClient, label)
        response.status() shouldBe HTTP_CREATED
        page.waitForCondition { page.locator(FEEDBACK).textContent().isNotBlank() }
        page.locator(FEEDBACK).textContent() shouldBe "Saved."
        bindings(label) shouldBe 1
        // The form is posted by the script only: no boosted GET carried its fields in a URL.
        urls.filter { "label=" in it } shouldBe emptyList()
        page.url() shouldBe "${host.baseUrl}$PAGE"
    }

    @Test
    fun `W4 - a caller without providers_configure has no bindings section and a direct request is refused`() {
        val page = pageAs(PLAIN)
        // The refused page issues no double-submit cookie; the sign-in page does, so the direct request below is
        // refused for the permission and not for a missing CSRF token (the reason literal pins which).
        page.navigate("${host.baseUrl}/login")
        page.context().cookies().any { it.name == "dp_csrf" } shouldBe true
        page.navigate("${host.baseUrl}$PAGE").status() shouldBe HTTP_FORBIDDEN
        page.locator(SECTION).count() shouldBe 0
        val label = "w4-denied-${suffix()}"
        val (status, body) = postFromPage(page, bindingJson(targetClient, label), plain.pageContextHex)
        withClue(body) {
            status shouldBe HTTP_FORBIDDEN
            jsonText(body, "error", "details", "reason") shouldBe "business_permission_required"
        }
        bindings(label) shouldBe 0
    }

    @Test
    fun `W4 - a page proof gone stale after the page loaded is refused with page_context_stale and the message shown`() {
        val page = pageAs(HOLDER)
        page.navigate("${host.baseUrl}$PAGE").status() shouldBe HTTP_OK
        val loaded = holder.pageContextHex
        holder.pageContextHex = "cd".repeat(DIGEST_BYTES)
        try {
            val label = "w4-stale-${suffix()}"
            val response = submitBinding(page, targetClient, label)
            val body = response.text()
            withClue(body) {
                response.status() shouldBe HTTP_CONFLICT
                jsonText(body, "error", "code") shouldBe "application.context_changed"
                jsonText(body, "error", "details", "reason") shouldBe "page_context_stale"
            }
            page.waitForCondition { page.locator(FEEDBACK).textContent().isNotBlank() }
            page.locator(FEEDBACK).textContent() shouldBe jsonText(body, "error", "message")
            bindings(label) shouldBe 0
        } finally {
            holder.pageContextHex = loaded
        }
    }

    @Test
    fun `W9 - one Business binding submission after returning through the Auth index`() {
        val client = createTargetClient()
        val page = pageAs(HOLDER)
        page.walkAuthRegistry(host.baseUrl, "business")
        val requests = page.recordRegistryRequests(BINDINGS_API, "POST")
        val pageContext = requireNotNull(page.locator("#business-auth-root").getAttribute("data-page-context"))
        pageContext.isNotBlank() shouldBe true
        page.assertAuthDocument()

        val response = submitBinding(page, client, "w9-${suffix()}")

        println("W9 Business binding POST count=${requests.size}")
        requests.size shouldBe 1
        response.status() shouldBe HTTP_CREATED
        requests.single().headerValue("X-Page-Context") shouldBe pageContext
        requests
            .single()
            .headerValue("DP-CSRF-Token")
            .orEmpty()
            .isNotBlank() shouldBe true
        val stored =
            host.query(
                "SELECT count(*) FROM business_auth.provider_bindings WHERE client_id = ?::uuid AND audience = ?",
                client.toString(),
                BusinessCallerPortStub.AUDIENCE,
            )
        stored.single() shouldBe "1"
        page.waitForCondition { page.locator(FEEDBACK).textContent() == "Saved." }
        page.locator("$FEEDBACK.ds-alert-danger").count() shouldBe 0
    }

    @Test
    fun `W11 - a holder binds one approved entry to a browser client and lists it, and an end is refused without the runtime`() {
        val client = createTargetClient()
        val code = host.query("SELECT code FROM business_auth.clients WHERE id = ?::uuid", client.toString()).single()
        val origin = "https://$code.example"
        val page = pageAs(HOLDER)
        page.navigate("${host.baseUrl}$PAGE").status() shouldBe HTTP_OK
        val label = "w11-${suffix()}"
        submitBinding(page, client, label).status() shouldBe HTTP_CREATED
        val bindingId = host.query("SELECT id::text FROM business_auth.provider_bindings WHERE label = ?", label).single()
        // The System approval is the precondition here; its own panel walk is AdminAuthRegistryBrowserTest W10.
        val approvalId = UUID.randomUUID().toString()
        host.execute(
            "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                "actor_user_id) SELECT ?::uuid, 'business', id, revision, 'browser', ?, ?, " +
                "(SELECT id FROM public.users WHERE kind = 'system') FROM public.auth_providers WHERE id = ?::uuid",
            approvalId,
            origin,
            "$origin/callback",
            providerId,
        ) shouldBe 1
        page.navigate("${host.baseUrl}$PAGE").status() shouldBe HTTP_OK

        val bind = "[data-testid='business-client-entry-bind-form']"
        page.fill("$bind [name=target_id]", client.toString())
        page.fill("$bind [name=expected_client_revision]", clientRevision(client))
        page.fill("$bind [name=approval_id]", approvalId)
        page.fill("$bind [name=expected_approval_revision]", "1")
        page.fill("$bind [name=provider_binding_id]", requireNotNull(bindingId))
        page.fill("$bind [name=audience]", BusinessCallerPortStub.AUDIENCE)
        val bound = entryCommand(page, client) { page.click("$bind [data-verb=client-entry-bind]") }
        withClue(bound.text()) { bound.status() shouldBe HTTP_OK }
        bound.request().headerValue("X-Page-Context") shouldBe holder.pageContextHex
        val entryId = jsonText(bound.text(), "data", "entry_id")
        entries(client) shouldBe listOf("$entryId|$approvalId|$bindingId|${BusinessCallerPortStub.AUDIENCE}|ACTIVE|1")

        val list = "[data-testid='business-client-entry-list-form']"
        page.fill("$list [name=target_id]", client.toString())
        page.click("$list [data-verb=client-entry-list]")
        page.locator("[data-testid='business-client-entry-table'] td:text-is(\"$entryId\")").waitFor()
        page.locator("[data-testid='business-client-entry-table'] tbody tr").count() shouldBe 1

        val end = "[data-testid='business-client-entry-end-form']"
        page.fill("$end [name=target_id]", client.toString())
        page.fill("$end [name=expected_client_revision]", clientRevision(client))
        page.fill("$end [name=entry_id]", entryId)
        page.fill("$end [name=expected_entry_revision]", "1")
        page.fill("$end [name=reason]", "w11 retired")
        val ended = entryCommand(page, client) { page.click("$end [data-verb=client-entry-end]") }
        // An end closes the entry's fence through F02, and no deployment registers the transition runtime yet (#1327):
        // it is refused, the page shows the message, and the entry is unchanged.
        withClue(ended.text()) { ended.status() shouldBe HTTP_UNAVAILABLE }
        jsonText(ended.text(), "error", "details", "reason") shouldBe "transition_runtime_unavailable"
        page.waitForCondition { page.locator(FEEDBACK).textContent() == jsonText(ended.text(), "error", "message") }
        entries(client) shouldBe listOf("$entryId|$approvalId|$bindingId|${BusinessCallerPortStub.AUDIENCE}|ACTIVE|1")
        // The refused end leaves the approval it used untouched.
        host.query("SELECT state FROM public.auth_entry_approvals WHERE approval_id = ?::uuid", approvalId) shouldBe listOf("ACTIVE")
    }

    @Test
    fun `W11 - a next cursor pages the client it came from and is never sent for another one`() {
        val page = pageAs(HOLDER)
        page.navigate("${host.baseUrl}$PAGE").status() shouldBe HTTP_OK
        val long = clientWithEntries(page, EntryListPanel.PAGE_ROWS + 1)
        val short = clientWithEntries(page, SHORT_LIST)
        val panel =
            EntryListPanel(
                page,
                CLIENTS_API,
                "[data-testid='business-client-entry-list-form']",
                "[data-testid='business-client-entry-table']",
                "client-entry-list",
            )

        panel.assertCursorBelongsToItsItem(long, short, SHORT_LIST)
    }

    /** A browser client with one provider binding and [count] entries, each through an approval of its own; its ID. */
    private fun clientWithEntries(
        page: Page,
        count: Int,
    ): String {
        val client = createTargetClient()
        val label = "w11-page-${suffix()}"
        submitBinding(page, client, label).status() shouldBe HTTP_CREATED
        host.execute(
            "WITH approved AS (INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, " +
                "redirect, actor_user_id) SELECT gen_random_uuid(), 'business', p.id, p.revision, 'browser', 'https://paged.example', " +
                "'https://paged.example/$client/' || n, (SELECT id FROM public.users WHERE kind = 'system') " +
                "FROM public.auth_providers p, generate_series(1, $count) n WHERE p.id = '$providerId' " +
                "RETURNING approval_id, approval_revision, provider_id, provider_revision), " +
                "app AS (INSERT INTO business_auth.applications (installation_id, app_key, founding_client_id) " +
                "SELECT installation_id, '$client', '$client' FROM business_auth.installation) " +
                "INSERT INTO business_auth.client_entries (entry_id, installation_id, app_key, client_id, client_kind, client_revision, " +
                "provider_binding_id, provider_binding_revision, approval_id, approval_revision, provider_id, provider_revision, " +
                "audience) SELECT gen_random_uuid(), i.installation_id, b.client_id, b.client_id, 'browser', 1, b.id, b.revision, " +
                "a.approval_id, a.approval_revision, a.provider_id, a.provider_revision, b.audience " +
                "FROM approved a, business_auth.installation i, business_auth.provider_bindings b WHERE b.label = ?",
            label,
        ) shouldBe count
        return client.toString()
    }

    /** The entry PUT the panel's script sends for [clientId], answered. */
    private fun entryCommand(
        page: Page,
        clientId: UUID,
        action: () -> Unit,
    ): Response = page.waitForResponse({ it.url().endsWith("$CLIENTS_API/$clientId") && it.request().method() == "PUT" }, action)

    private fun clientRevision(clientId: UUID): String =
        requireNotNull(host.query("SELECT revision::text FROM business_auth.clients WHERE id = ?::uuid", clientId.toString()).single())

    /** Every entry of [clientId], one pipe-joined row each, oldest first. */
    private fun entries(clientId: UUID): List<String?> =
        host.query(
            "SELECT concat_ws('|', entry_id, approval_id, provider_binding_id, audience, status, entry_revision) " +
                "FROM business_auth.client_entries WHERE client_id = ?::uuid ORDER BY created_at",
            clientId.toString(),
        )

    /** A page whose every request carries [token]; the people are made first, so the port knows the token. */
    private fun pageAs(token: String): Page {
        val headers = mapOf("Authorization" to "Bearer $token")
        return world.run { newBrowserContext(Browser.NewContextOptions().setExtraHTTPHeaders(headers)).newPage() }
    }

    /** The client the bindings name: created once through the Business clients API by the holder, as the page would. */
    private val targetClient: UUID
        get() = createdClient ?: createTargetClient().also { createdClient = it }

    private fun createTargetClient(): UUID {
        val code = "w4-target-${suffix()}"
        val body =
            GSON.toJson(
                mapOf(
                    "code" to code,
                    "display_name" to "W4 target",
                    "kind" to "browser",
                    "browser_origin" to "https://$code.example",
                    "redirects" to listOf("https://$code.example/callback"),
                    "audiences" to listOf(BusinessCallerPortStub.AUDIENCE),
                ),
            )
        val page = pageAs(HOLDER)
        page.navigate("${host.baseUrl}$PAGE").status() shouldBe HTTP_OK
        val (status, reply) = postFromPage(page, body, holder.pageContextHex, CLIENTS_API)
        withClue(reply) { status shouldBe HTTP_CREATED }
        return UUID.fromString(host.query("SELECT id FROM business_auth.clients WHERE code = ?", code).single())
    }

    private fun submitBinding(
        page: Page,
        clientId: UUID,
        label: String,
    ): Response {
        val form = page.locator("$SECTION form")
        form.locator("input[name='provider_id']").fill(providerId)
        form.locator("input[name='client_id']").fill(clientId.toString())
        form.locator("input[name='audience']").fill(BusinessCallerPortStub.AUDIENCE)
        form.locator("input[name='label']").fill(label)
        return page.waitForResponse({ it.url().endsWith(BINDINGS_API) && it.request().method() == "POST" }) {
            form.locator("button[type='submit']").click()
        }
    }

    private fun bindings(label: String): Int =
        host.query("SELECT count(*) FROM business_auth.provider_bindings WHERE label = ?", label).single()?.toInt() ?: 0

    private fun suffix() = UUID.randomUUID().toString().take(SUFFIX_CHARS)

    companion object {
        private const val PAGE = "/admin/auth/business"
        private const val BINDINGS_API = "/api/business/v1/admin/auth/provider-bindings"
        private const val CLIENTS_API = "/api/business/v1/admin/auth/clients"
        private const val SECTION = "[data-testid='business-provider-bindings-section']"
        private const val FEEDBACK = "#auth-admin-feedback"
        private const val HOLDER = "holder"
        private const val PLAIN = "plain"
        private const val HTTP_OK = 200
        private const val HTTP_CREATED = 201
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_CONFLICT = 409
        private const val HTTP_UNAVAILABLE = 503
        private const val DIGEST_BYTES = 32
        private const val SUFFIX_CHARS = 8
        private const val SHORT_LIST = 2
        private val GSON = Gson()

        private val stub = BrowserDiscoveryStub()
        private val callers = BusinessCallerPortStub()
        private val host: BusinessBrowserApp by lazy { BusinessBrowserApp(stub.issuer(BusinessBrowserApp.PROVIDER), callers.initializer()) }

        /** The people, the provider and the client every case uses; made once, on first use, against the one host. */
        private class World(
            val holder: StubCaller,
            val plain: StubCaller,
            val providerId: String,
        )

        private val world: World by lazy {
            val seed = BusinessBrowserSeed(host)
            val holder = seed.administratorCaller().also { callers.answer(HOLDER, it) }
            val plain = seed.plainCaller(holder.principalId, holder.clientId).also { callers.answer(PLAIN, it) }
            val providerId =
                host.query("SELECT id FROM public.auth_providers WHERE registration_id = ?", BusinessBrowserApp.PROVIDER).single()
            World(holder, plain, requireNotNull(providerId) { "the configured provider was not imported" })
        }

        private val holder: StubCaller get() = world.holder
        private val plain: StubCaller get() = world.plain
        private val providerId: String get() = world.providerId

        @Volatile
        private var createdClient: UUID? = null

        private fun bindingJson(
            clientId: UUID,
            label: String,
        ): String =
            GSON.toJson(
                mapOf(
                    "provider_id" to providerId,
                    "client_id" to clientId.toString(),
                    "audience" to BusinessCallerPortStub.AUDIENCE,
                    "label" to label,
                ),
            )

        /** A request the page's own script would send, with the CSRF cookie and the given page proof. */
        private fun postFromPage(
            page: Page,
            json: String,
            pageContext: String,
            path: String = BINDINGS_API,
        ): Pair<Int, String> {
            val reply =
                page.evaluate(
                    """([path, body, proof]) => fetch(path, {method: 'POST', credentials: 'same-origin',
                      headers: {'Content-Type': 'application/json', Accept: 'application/json', 'X-Page-Context': proof,
                        'DP-CSRF-Token': decodeURIComponent((document.cookie.match(/(?:^|; )dp_csrf=([^;]*)/) || [, ''])[1])},
                      body}).then(async r => [r.status, await r.text()])""",
                    listOf(path, json, pageContext),
                ) as List<*>
            return (reply[0] as Number).toInt() to (reply[1] as String)
        }

        @AfterAll
        @JvmStatic
        fun stopHost() {
            runCatching { host.close() }
            stub.close()
        }
    }
}
