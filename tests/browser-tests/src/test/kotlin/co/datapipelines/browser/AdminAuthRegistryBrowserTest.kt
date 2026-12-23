package co.datapipelines.browser

import com.microsoft.playwright.Page
import com.microsoft.playwright.Request
import com.microsoft.playwright.Response
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.DriverManager
import java.sql.Statement

/**
 * Focused browser verification for #1293 (A01b) authentication administration navigation,
 * rendered visibility, and CSP-clean interaction in real Chromium.
 *
 * - A System super admin sees ONE `Admin -> Auth` rail link (`[data-nav-sub="admin-auth"]`),
 *   navigates to `/admin/auth`, `/admin/auth/system`, and `/admin/auth/providers`, and sees
 *   System provider administration controls with ZERO Business UI controls while Business is off.
 * - A non-super-admin workspace administrator sees NO `Admin -> Auth` rail link and is refused
 *   on direct navigation to `/admin/auth`, `/admin/auth/system`, `/admin/auth/providers`, and
 *   `/admin/auth/business`.
 */
class AdminAuthRegistryBrowserTest : BrowserSuite() {
    /**
     * Every browser class shares one database, and an active provider puts a button on everyone's login page. This
     * deployment configures no provider, so the rows here are this class's own.
     */
    @AfterEach
    fun removeRegisteredProviders() {
        db { it.execute("TRUNCATE public.auth_providers CASCADE") }
    }

    @Test
    fun `super admin navigates Admin to Auth and sees System provider actions with Business absent when off`() {
        val email = "auth-admin-${generatedPassword("u").take(8).lowercase()}@browser.test"
        val password = generatedPassword("pw")
        seedLocalUser(email = email, password = password, mustChange = false, isAdmin = true)
        login(email, password)
        landOnDashboard()

        val authNav = page.locator("""[data-nav-sub="admin-auth"]""")
        authNav.count() shouldBe 1
        authNav.first().isVisible shouldBe true
        authNav.first().click()
        page.waitForURL("**/admin/auth")

        // Overview page shows System Auth & Shared Providers cards, and NO Business link when off.
        page.content() shouldContain "/admin/auth/system"
        page.content() shouldContain "/admin/auth/providers"
        page.locator("""a[href="/admin/auth/business"]""").count() shouldBe 0

        // System auth administration page renders cleanly with ZERO CSP errors.
        page.navigate("$baseUrl/admin/auth/system")
        page.locator("main").isVisible shouldBe true

        // Shared providers page renders provider creation form and System controls with ZERO CSP errors.
        page.navigate("$baseUrl/admin/auth/providers")
        page.locator("#system-provider-create-form").count() shouldBe 1
        page.locator("#system-provider-create-form").isVisible shouldBe true

        // Business auth page is absent (404) when datapipelines.business.enabled=false.
        val bizResp = page.navigate("$baseUrl/admin/auth/business")
        bizResp.status() shouldBe 404
    }

    @Test
    fun `non-admin workspace administrator sees no Admin Auth nav link and is refused on direct navigation`() {
        val email = "ws-admin-${generatedPassword("u").take(8).lowercase()}@browser.test"
        val password = generatedPassword("pw")
        seedLocalUser(email = email, password = password, mustChange = false, isAdmin = false, role = "workspace_admin")
        login(email, password)
        landOnDashboard()

        page.locator("""[data-nav-sub="admin-auth"]""").count() shouldBe 0

        listOf("/admin/auth", "/admin/auth/system", "/admin/auth/providers").forEach { path ->
            val resp = page.navigate("$baseUrl$path")
            resp.status() shouldBe 403
            page.locator("#system-provider-create-form").count() shouldBe 0
        }
        val bizResp = page.navigate("$baseUrl/admin/auth/business")
        bizResp.status() shouldBe 404
    }

    @Test
    fun `W3 - a super admin registers an OIDC provider and an OAuth 2_0 provider through the form`() {
        signInAsSuperAdmin()
        // Every request URL of the walk: a boosted GET of the form would put its fields, the secret included, in one.
        val urls = mutableListOf<String>()
        page.onRequest { urls += it.url() }
        BrowserDiscoveryStub().use { stub ->
            val oidc = "w3-oidc-${suffix()}"
            page.navigate("$baseUrl/admin/auth/providers")
            page.fill("#system-provider-create-form [name=registration_id]", oidc)
            page.fill("#system-provider-create-form [name=display_name]", "W3 OIDC")
            page.fill("#system-provider-create-form [name=issuer_uri]", stub.issuer(oidc))
            page.fill("#system-provider-create-form [name=client_id]", "w3-client")
            submitProviderForm(HTTP_CREATED)
            page.locator(cell(oidc)).waitFor()
            providerColumns(oidc, "protocol") shouldBe listOf("oidc")
        }

        val oauth2 = "w3-oauth2-${suffix()}"
        page.navigate("$baseUrl/admin/auth/providers")
        page.locator("[data-protocol-fields=oauth2]").isVisible shouldBe false
        page.selectOption("#system-provider-create-form [name=protocol]", "oauth2")
        page.locator("[data-protocol-fields=oauth2]").isVisible shouldBe true
        page.fill("#system-provider-create-form [name=registration_id]", oauth2)
        page.fill("#system-provider-create-form [name=display_name]", "W3 OAuth")
        page.fill("#system-provider-create-form [name=client_id]", "w3-oauth-client")
        OAUTH2_VALUES.forEach { (name, value) -> page.fill("#system-provider-create-form [name=$name]", value) }
        page.fill("#system-provider-create-form [name=scopes]", "read:user user:email")
        submitProviderForm(HTTP_CREATED)
        page.locator(cell(oauth2)).waitFor()
        providerColumns(oauth2, "protocol", *OAUTH2_VALUES.keys.toTypedArray()) shouldBe listOf("oauth2") + OAUTH2_VALUES.values
        urls.filter { "registration_id=" in it || "client_id=" in it } shouldBe emptyList()
        page.url() shouldBe "$baseUrl/admin/auth/providers"
    }

    @Test
    fun `W3 - a workspace administrator sees no form and a create sent from a page is refused 403 with no row`() {
        val email = "w3-ws-${suffix()}@browser.test"
        val password = generatedPassword("pw")
        seedLocalUser(email = email, password = password, mustChange = false, isAdmin = false, role = "workspace_admin")
        login(email, password)
        landOnDashboard()
        val registration = "w3-denied-${suffix()}"

        val (status, _) =
            requestFromPage(
                "/api/system/v1/admin/auth/providers",
                """{"registration_id":"$registration","protocol":"oidc"}""",
            )

        status shouldBe HTTP_FORBIDDEN
        providerColumns(registration, "protocol") shouldBe emptyList()
        page.navigate("$baseUrl/admin/auth/providers").status() shouldBe HTTP_FORBIDDEN
        page.locator("#system-provider-create-form").count() shouldBe 0
    }

    @Test
    fun `W3 - a disable pressed after an out-of-band change shows the 409 message and keeps the row's change`() {
        signInAsSuperAdmin()
        val registration = "w3-stale-${suffix()}"
        page.navigate("$baseUrl/admin/auth/providers")
        val body =
            """{"registration_id":"$registration","display_name":"Stale","protocol":"oauth2","client_id":"c",""" +
                OAUTH2_VALUES.entries.joinToString(",") { (k, v) -> "\"$k\":\"$v\"" } + ""","scopes":["read:user"]}"""
        val (created, reply) = requestFromPage("/api/system/v1/admin/auth/providers", body)
        withClue(reply) { created shouldBe HTTP_CREATED }
        page.navigate("$baseUrl/admin/auth/providers")
        db {
            it.executeUpdate(
                "UPDATE public.auth_providers SET revision = revision + 1, display_name = 'Changed elsewhere' " +
                    "WHERE registration_id = '$registration'",
            )
        }
        val after = providerColumns(registration, "state", "revision", "display_name")

        val answer =
            page.waitForResponse({ it.url().contains("/api/system/v1/admin/auth/providers/") && it.request().method() == "PUT" }) {
                page.locator("tr:has-text('$registration') [data-provider-action=disable]").click()
            }

        answer.status() shouldBe HTTP_CONFLICT
        val message = jsonText(answer.text(), "error", "message")
        message.isNotBlank() shouldBe true
        page.locator("#auth-admin-feedback").textContent() shouldBe message
        providerColumns(registration, "state", "revision", "display_name") shouldBe after
    }

    @Test
    fun `W10 - a super admin approves and lists one exact entry on the System panel, and a withdrawal is refused without the runtime`() {
        signInAsSuperAdmin()
        val registration = "w10-entry-${suffix()}"
        page.navigate("$baseUrl/admin/auth/providers")
        val body =
            """{"registration_id":"$registration","display_name":"Entry","protocol":"oauth2","client_id":"c",""" +
                OAUTH2_VALUES.entries.joinToString(",") { (k, v) -> "\"$k\":\"$v\"" } + ""","scopes":["read:user"]}"""
        val (created, reply) = requestFromPage(PROVIDERS_API, body)
        withClue(reply) { created shouldBe HTTP_CREATED }
        val (providerId, revision) = providerColumns(registration, "id", "revision")
        val origin = "https://$registration.example"
        page.navigate("$baseUrl/admin/auth/providers")

        val approve = "[data-testid=system-entry-approve-form]"
        page.fill("$approve [name=target_id]", providerId)
        page.fill("$approve [name=expected_provider_revision]", revision)
        page.selectOption("$approve [name=side]", "system")
        page.selectOption("$approve [name=kind]", "browser")
        page.fill("$approve [name=origin]", origin)
        page.fill("$approve [name=redirect]", "$origin/back")
        val approved = entryCommand(providerId) { page.click("$approve [data-verb=entry-approve]") }
        withClue(approved.text()) { approved.status() shouldBe HTTP_OK }
        approved
            .request()
            .headerValue("Idempotency-Key")
            .orEmpty()
            .length shouldBe UUID_CHARS
        val approvalId = jsonText(approved.text(), "data", "approval_id")
        approvals(providerId) shouldBe listOf("$approvalId|system|browser|$origin|$origin/back|$revision|1|ACTIVE")
        page.waitForCondition { page.locator(FEEDBACK).textContent() == "Saved." }
        val managementRevision = renameEntryProvider(registration, providerId, revision)

        val list = "[data-testid=system-entry-list-form]"
        page.fill("$list [name=target_id]", providerId)
        page.click("$list [data-verb=entry-list]")
        page.locator("[data-testid=system-entry-table] td:text-is(\"$approvalId\")").waitFor()
        page.locator("[data-testid=system-entry-table] tbody tr").count() shouldBe 1

        val withdraw = "[data-testid=system-entry-withdraw-form]"
        page.fill("$withdraw [name=target_id]", providerId)
        page.fill("$withdraw [name=expected_provider_revision]", managementRevision)
        page.fill("$withdraw [name=approval_id]", approvalId)
        page.fill("$withdraw [name=expected_approval_revision]", "1")
        page.fill("$withdraw [name=reason]", "w10 retired")
        val withdrawn = entryCommand(providerId) { page.click("$withdraw [data-verb=entry-withdraw]") }
        // A withdrawal ends authority through F02, and no deployment registers the transition runtime yet (#1327, as
        // W8's disable): it is refused, the page shows the message, and the approval is unchanged.
        withClue(withdrawn.text()) { withdrawn.status() shouldBe HTTP_UNAVAILABLE }
        jsonText(withdrawn.text(), "error", "details", "reason") shouldBe "transition_runtime_unavailable"
        page.waitForCondition { page.locator(FEEDBACK).textContent() == jsonText(withdrawn.text(), "error", "message") }
        approvals(providerId) shouldBe listOf("$approvalId|system|browser|$origin|$origin/back|$revision|1|ACTIVE")
        assertReplacementRefused(registration, providerId, managementRevision, revision)
    }

    private fun renameEntryProvider(
        registration: String,
        id: String,
        revision: String,
    ): String {
        val body = """{"expected_revision":$revision,"display_name":"Renamed provider"}"""
        val (status, reply) = requestFromPage("$PROVIDERS_API/$id", body, method = "PUT")
        withClue(reply) { status shouldBe HTTP_OK }
        page.reload()
        val managementRevision = requireNotNull(page.locator("tr[data-provider-id='$id']").getAttribute("data-revision"))
        managementRevision.toLong() shouldBe revision.toLong() + 1
        providerColumns(registration, "revision", "trust_revision") shouldBe listOf(managementRevision, revision)
        return managementRevision
    }

    private fun assertReplacementRefused(
        registration: String,
        id: String,
        managementRevision: String,
        trustRevision: String,
    ) {
        val provider = providerColumns(registration, "revision", "trust_revision", "client_id")
        val body = """{"expected_revision":$managementRevision,"client_id":"replacement"}"""
        val (status, reply) = requestFromPage("$PROVIDERS_API/$id", body, method = "PUT")
        status shouldBe HTTP_CONFLICT
        jsonText(reply, "error", "details", "reason") shouldBe "entry_approvals_must_be_withdrawn"
        provider shouldBe listOf(managementRevision, trustRevision, "c")
        providerColumns(registration, "revision", "trust_revision", "client_id") shouldBe provider
    }

    @Test
    fun `W8 - one provider registration after returning through the Auth index`() {
        signInAsSuperAdmin()
        BrowserDiscoveryStub().use { stub ->
            val registration = "w8-create-${suffix()}"
            page.walkAuthRegistry(baseUrl, "providers")
            val requests = page.recordRegistryRequests(PROVIDERS_API, "POST")
            fillOidcForm(registration, stub.issuer(registration))
            page.assertAuthDocument()

            submitProviderForm(HTTP_CREATED)
            page.locator(cell(registration)).waitFor()

            println("W8 System create POST count=${requests.size}")
            requests.size shouldBe 1
            requests
                .single()
                .headerValue("DP-CSRF-Token")
                .orEmpty()
                .isNotBlank() shouldBe true
            countRegistrations(registration) shouldBe 1
            page.locator("#auth-admin-feedback.ds-alert-danger").count() shouldBe 0
        }
    }

    @Test
    fun `W8 - one provider disable after returning through the Auth index and browser history`() {
        signInAsSuperAdmin()
        BrowserDiscoveryStub().use { stub ->
            val registration = "w8-disable-${suffix()}"
            page.navigate("$baseUrl/admin/auth/providers")
            fillOidcForm(registration, stub.issuer(registration))
            submitProviderForm(HTTP_CREATED)
            page.locator(cell(registration)).waitFor()

            page.walkAuthRegistry(baseUrl, "providers")
            awaitAuthSwap()
            page.goBack()
            page.getByTestId("link-auth-providers").waitFor()
            awaitAuthSwap()
            page.goForward()
            val disable = page.locator("tr:has(td:text-is(\"$registration\")) [data-provider-action=disable]")
            disable.waitFor()
            val path = "$PROVIDERS_API/${requireNotNull(disable.getAttribute("data-provider-id"))}"
            val requests = page.recordRegistryRequests(path, "PUT")
            page.assertAuthDocument()
            val answer =
                page.waitForResponse({ it.url() == "$baseUrl$path" && it.request().method() == "PUT" }) { disable.click() }

            println("W8 System disable PUT count=${requests.size}")
            requests.size shouldBe 1
            // No deployment registers the transition runtime yet (#1327): a change that ends authority is refused and
            // writes nothing (docs/rest-api.md, "Closing and restoring authority").
            answer.status() shouldBe HTTP_UNAVAILABLE
            jsonText(answer.text(), "error", "details", "reason") shouldBe "transition_runtime_unavailable"
            providerColumns(registration, "state") shouldBe listOf("ACTIVE")
        }
    }

    private fun awaitAuthSwap() {
        page.waitForCondition { page.locator("#app-main.htmx-settling, #app-main .htmx-added").count() == 0 }
    }

    private fun fillOidcForm(
        registration: String,
        issuer: String,
    ) {
        page.fill("#system-provider-create-form [name=registration_id]", registration)
        page.fill("#system-provider-create-form [name=display_name]", "W8 OIDC")
        page.fill("#system-provider-create-form [name=issuer_uri]", issuer)
        page.fill("#system-provider-create-form [name=client_id]", "w8-client")
    }

    @Test
    fun `W10 - a next cursor pages the provider it came from and is never sent for another one`() {
        signInAsSuperAdmin()
        page.navigate("$baseUrl/admin/auth/providers")
        val long = providerWithApprovals(EntryListPanel.PAGE_ROWS + 1)
        val short = providerWithApprovals(SHORT_LIST)
        page.navigate("$baseUrl/admin/auth/providers")
        val panel =
            EntryListPanel(
                page,
                PROVIDERS_API,
                "[data-testid=system-entry-list-form]",
                "[data-testid=system-entry-table]",
                "entry-list",
            )

        panel.assertCursorBelongsToItsItem(long, short, SHORT_LIST)
        panel.type("")
        panel.assertCursorBelongsToTheItemSubmitted(long, short, SHORT_LIST)
    }

    /** A provider made through the API, with [count] approvals of its own; its ID. */
    private fun providerWithApprovals(count: Int): String {
        val registration = "w10-page-${suffix()}"
        val body =
            """{"registration_id":"$registration","display_name":"Paged","protocol":"oauth2","client_id":"c",""" +
                OAUTH2_VALUES.entries.joinToString(",") { (k, v) -> "\"$k\":\"$v\"" } + ""","scopes":["read:user"]}"""
        val (created, reply) = requestFromPage(PROVIDERS_API, body)
        withClue(reply) { created shouldBe HTTP_CREATED }
        val id = providerColumns(registration, "id").single()
        db {
            it.executeUpdate(
                "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                    "actor_user_id) SELECT gen_random_uuid(), 'system', p.id, p.trust_revision, 'browser', " +
                    "'https://$registration.example', " +
                    "'https://$registration.example/' || n, (SELECT id FROM public.users WHERE kind = 'system') " +
                    "FROM public.auth_providers p, generate_series(1, $count) n WHERE p.id = '$id'",
            )
        } shouldBe count
        return id
    }

    private fun countRegistrations(registration: String): Int =
        db { statement ->
            statement.connection.prepareStatement("SELECT count(*) FROM public.auth_providers WHERE registration_id = ?").use { query ->
                query.setString(1, registration)
                query.executeQuery().use { rows ->
                    check(rows.next())
                    rows.getInt(1)
                }
            }
        }

    private fun signInAsSuperAdmin() {
        val email = "w3-super-${suffix()}@browser.test"
        val password = generatedPassword("pw")
        seedLocalUser(email = email, password = password, mustChange = false, isAdmin = true)
        login(email, password)
        landOnDashboard()
    }

    /** Submits the System create form and asserts its answer, with the answer's body as the clue. */
    private fun submitProviderForm(expected: Int) {
        val response =
            page.waitForResponse({ it.url().endsWith("/api/system/v1/admin/auth/providers") && it.request().method() == "POST" }) {
                page.click("#system-provider-create-form button[type=submit]")
            }
        // A created provider reloads the page, which discards the body; it is read only for an unexpected answer.
        val status = response.status()
        val clue = if (status == expected) "" else runCatching { response.text() }.getOrDefault("<body unavailable>")
        withClue(clue) { status shouldBe expected }
    }

    /** Sends [json] from the current page with its double-submit token. */
    private fun requestFromPage(
        path: String,
        json: String,
        method: String = "POST",
    ): Pair<Int, String> {
        val reply =
            page.evaluate(
                """([path, body, method]) => fetch(path, {method, credentials: 'same-origin',
                  headers: {'Content-Type': 'application/json', 'DP-CSRF-Token': window.DpCsrf ? window.DpCsrf.token() :
                    decodeURIComponent((document.cookie.match(/(?:^|; )dp_csrf=([^;]*)/) || [, ''])[1])},
                  body}).then(async r => [r.status, await r.text()])""",
                listOf(path, json, method),
            ) as List<*>
        return (reply[0] as Number).toInt() to (reply[1] as String)
    }

    private fun providerColumns(
        registration: String,
        vararg columns: String,
    ): List<String> =
        db { statement ->
            statement
                .executeQuery(
                    "SELECT ${columns.joinToString(", ") { "$it::text" }} FROM public.auth_providers " +
                        "WHERE registration_id = '$registration'",
                ).use { rs -> if (rs.next()) columns.indices.map { rs.getString(it + 1) } else emptyList() }
        }

    /** The entry PUT the panel's script sends for [providerId], answered. */
    private fun entryCommand(
        providerId: String,
        action: () -> Unit,
    ): Response = page.waitForResponse({ it.url().endsWith("$PROVIDERS_API/$providerId") && it.request().method() == "PUT" }, action)

    /** Every approval of [providerId], one pipe-joined row each, oldest first. */
    private fun approvals(providerId: String): List<String> =
        db { statement ->
            statement
                .executeQuery(
                    "SELECT concat_ws('|', approval_id, side, kind, origin, redirect, provider_revision, approval_revision, state) " +
                        "FROM public.auth_entry_approvals WHERE provider_id = '$providerId'::uuid ORDER BY created_at",
                ).use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toList() }
        }

    private fun <T> db(block: (Statement) -> T): T =
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { c ->
            c.createStatement().use(block)
        }

    /**
     * The table cell whose whole text is [registration] (`:text-is`): the issuer cell also contains it. A Java
     * `Pattern` would not do: Playwright runs it as a JavaScript regex, where the `Q`/`E` quoting does not exist.
     */
    private fun cell(registration: String): String = "[data-testid=system-providers-table] td:text-is(\"$registration\")"

    private fun suffix(): String = generatedPassword("s").take(SUFFIX).lowercase().filter { it.isLetterOrDigit() }

    private companion object {
        /** The System create form derives a provider's callback from the base URL, as an installation configures it (W3). */
        @JvmStatic
        @DynamicPropertySource
        fun authBaseUrl(registry: DynamicPropertyRegistry) {
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
        }

        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_FORBIDDEN = 403
        const val HTTP_CONFLICT = 409
        const val HTTP_UNAVAILABLE = 503
        const val SUFFIX = 8
        const val SHORT_LIST = 2
        const val UUID_CHARS = 36
        const val FEEDBACK = "#auth-admin-feedback"
        const val PROVIDERS_API = "/api/system/v1/admin/auth/providers"
        val OAUTH2_VALUES =
            linkedMapOf(
                "authorization_uri" to "https://w3-oauth.example/authorize",
                "token_uri" to "https://w3-oauth.example/token",
                "user_info_uri" to "https://w3-oauth.example/user",
                "user_name_attribute" to "login",
            )
    }
}

internal fun Page.walkAuthRegistry(
    baseUrl: String,
    registry: String,
) {
    navigate("$baseUrl/admin/auth")
    evaluate("() => { window.authRegistryTestDocument = true; }")
    val indexLink = getByTestId("link-auth-$registry")
    indexLink.click()
    waitForURL("**/admin/auth/$registry")
    locator("[data-nav-sub=admin-auth]").click()
    waitForURL("**/admin/auth")
    indexLink.click()
    waitForURL("**/admin/auth/$registry")
}

internal fun Page.assertAuthDocument() {
    evaluate("() => window.authRegistryTestDocument") shouldBe true
}

internal fun Page.recordRegistryRequests(
    path: String,
    method: String,
): List<Request> {
    val requests = mutableListOf<Request>()
    onRequest { if (it.method() == method && it.url().endsWith(path)) requests += it }
    return requests
}
