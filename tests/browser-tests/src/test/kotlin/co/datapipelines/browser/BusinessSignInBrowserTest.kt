package co.datapipelines.browser

import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.Page
import com.microsoft.playwright.Request
import com.microsoft.playwright.options.Cookie
import com.microsoft.playwright.options.Proxy
import com.microsoft.playwright.options.SameSiteAttribute
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A Business application's own page signs a person in and opens a session in a real browser (#1239 §A.2): through the
 * installation to the provider and back, then the code exchange and the opening from the page itself.
 *
 * What only a browser decides is the subject: whether the strict session cookie of an answer to another origin is kept, how
 * it is kept, and whether the browser sends it again. It does for a page on the installation's own site and for no other, so
 * an application approved on a different site gets nothing at all.
 */
class BusinessSignInBrowserTest : BrowserSuite() {
    @Test
    fun `a page of the same site signs in and opens a session whose cookie the browser keeps and sends again`() {
        val app = application(APP)
        val context = newBrowserContext(overHttps())
        val page = context.newPage()
        page.navigate("$APP/")

        val opening = signIn(page, app)
        val opened = open(page, opening)

        opened["status"] shouldBe OK
        jsonText(opened["body"].toString(), "session_bearer").isNotEmpty() shouldBe true
        sessions(app) shouldBe "1"
        val cookie = sessionCookie(context, app).shouldNotBeNull()
        withClue("the strict host cookie as the browser stored it") {
            cookie.secure shouldBe true
            cookie.httpOnly shouldBe true
            cookie.sameSite shouldBe SameSiteAttribute.STRICT
            cookie.path shouldBe "/"
            // A cookie given a Domain is kept with a leading dot; without one it belongs to that single host.
            cookie.domain shouldBe URI(ISSUER).host
        }

        // The opening is spent, so this request is refused; that the browser attached the cookie to it is the point.
        val later =
            page.waitForRequest(
                { it.url() == OPEN && it.method() == "POST" },
            ) { open(page, opening)["status"] shouldBe UNAUTHORIZED }
        names(later) shouldContain cookie.name
        sessions(app) shouldBe "1"
    }

    @Test
    fun `a page approved on a different site gets no attempt, no cookie and no answer it can read`() {
        val other = application(OTHER_SITE)
        val app = application(APP)
        val context = newBrowserContext(overHttps())
        val page = context.newPage()
        page.navigate("$OTHER_SITE/")
        val visits = discovery.visited

        val refused = page.waitForResponse({ it.url().startsWith(AUTHORIZE) }) { start(page, other) }

        refused.status() shouldBe BAD_REQUEST
        page.waitForURL("$AUTHORIZE?**")
        host.query("SELECT count(*) FROM business_auth.oauth_attempts WHERE client_id = ?", other.id).single() shouldBe "0"
        discovery.visited shouldBe visits
        context.cookies(ISSUER) shouldBe emptyList()

        page.navigate("$OTHER_SITE/")
        page.evaluate(
            "async (url) => { try { return (await fetch(url)).status; } catch (withheld) { return 'unreadable'; } }",
            "$ISSUER/api/business/v1/providers?client_id=${other.id}&resource=$RESOURCE",
        ) shouldBe UNREADABLE

        openingOfAnotherApplication(context, page, app)
    }

    /** The different-site page holds a live opening of [app]: it reads nothing and spends nothing, and [app]'s own page opens it. */
    private fun openingOfAnotherApplication(
        context: BrowserContext,
        page: Page,
        app: Application,
    ) {
        val own = context.newPage()
        own.navigate("$APP/")
        val opening = signIn(own, app)
        val asked = CopyOnWriteArrayList<String>()
        page.onRequest { if (it.url() == OPEN) asked += it.method() }

        open(page, opening)["status"] shouldBe UNREADABLE

        withClue("the page did ask; the browser had nothing to hand over") { asked.isNotEmpty() shouldBe true }
        sessionCookie(context, app) shouldBe null
        sessions(app) shouldBe "0"
        open(own, opening)["status"] shouldBe OK
        sessions(app) shouldBe "1"
    }

    // ------------------------------------------------------------------ the application's page

    private class Application(
        val id: UUID,
        val origin: String,
    ) {
        val redirect = "$origin/$id/signed-in"
    }

    /** From the page through the provider and back, and the exchange of the code by the page; its opening grant. */
    private fun signIn(
        page: Page,
        app: Application,
    ): String {
        start(page, app)
        named(page, "the application's registered return") { page.waitForURL("${app.redirect}?**") }
        val answer = returned(page.url())
        answer["state"] shouldBe STATE
        answer["iss"] shouldBe ISSUER
        val token = exchange(page, app, answer["code"].shouldNotBeNull())
        token["status"] shouldBe OK
        page.url() shouldNotContain "dpa_"
        return jsonText(token["body"].toString(), "access_token")
    }

    /** Starts one authorization request the way a public client does: the verifier stays in the page's own storage. */
    private fun start(
        page: Page,
        app: Application,
    ) {
        page.evaluate(
            """async (request) => {
              const encode = (bytes) => btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
              const verifier = encode(crypto.getRandomValues(new Uint8Array(32)));
              const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier)));
              sessionStorage.setItem('verifier', verifier);
              const query = new URLSearchParams({...request, code_challenge: encode(digest)});
              setTimeout(() => location.assign('$AUTHORIZE?' + query), 0);
            }""",
            mapOf(
                "response_type" to "code",
                "client_id" to app.id.toString(),
                "redirect_uri" to app.redirect,
                "state" to STATE,
                "code_challenge_method" to "S256",
                "resource" to RESOURCE,
            ),
        )
    }

    private fun returned(url: String): Map<String, String> =
        URI(url).rawQuery.orEmpty().split("&").associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
        }

    private fun exchange(
        page: Page,
        app: Application,
        code: String,
    ): Map<*, *> =
        page.evaluate(
            """async (request) => {
              const body = new URLSearchParams({...request, code_verifier: sessionStorage.getItem('verifier')});
              const answer = await fetch('$ISSUER/oauth2/token', {method: 'POST', body});
              return {status: answer.status, body: await answer.text()};
            }""",
            mapOf(
                "grant_type" to "authorization_code",
                "code" to code,
                "client_id" to app.id.toString(),
                "redirect_uri" to app.redirect,
                "resource" to RESOURCE,
            ),
        ) as Map<*, *>

    /** The page's own opening, with credentials; `unreadable` when the browser withholds the answer from the page. */
    private fun open(
        page: Page,
        opening: String,
    ): Map<*, *> =
        page.evaluate(
            """async (opening) => {
              try {
                const answer = await fetch('$OPEN', {
                  method: 'POST',
                  credentials: 'include',
                  headers: {'Authorization': 'Bearer ' + opening, 'Content-Type': 'application/json'},
                  body: '{}',
                });
                return {status: answer.status, body: await answer.text()};
              } catch (withheld) {
                return {status: '$UNREADABLE', body: ''};
              }
            }""",
            opening,
        ) as Map<*, *>

    private fun sessionCookie(
        context: BrowserContext,
        app: Application,
    ): Cookie? = context.cookies(ISSUER).singleOrNull { it.name == "__Host-dpa-${app.id}" }

    /** The names of the cookies the browser sent; their values are credentials. */
    private fun names(request: Request): List<String> =
        request
            .headerValue("cookie")
            .orEmpty()
            .split("; ")
            .filter { it.isNotEmpty() }
            .map { it.substringBefore('=') }

    private fun sessions(app: Application): String? =
        host.query("SELECT count(*) FROM business_auth.sessions WHERE client_id = ?", app.id).single()

    /** The provider is a plain loopback server the browser reaches by itself; every other host is one of [HttpsOrigins]. */
    private fun overHttps(): Browser.NewContextOptions =
        Browser
            .NewContextOptions()
            .setProxy(Proxy(origins.proxy).setBypass("127.0.0.1"))
            .setIgnoreHTTPSErrors(true)

    // ------------------------------------------------------------------ the installation

    /** One approved browser application at [origin], entered through the imported provider; its rows meet every constraint. */
    private fun application(origin: String): Application {
        val app = Application(UUID.randomUUID(), origin)
        val approval = UUID.randomUUID()
        host.execute(
            "INSERT INTO business_auth.clients (id, code, kind, display_name, pkce_method, browser_origin) " +
                "VALUES (?, ?, 'browser', 'Synthetic', 'S256', ?)",
            app.id,
            "browser-${app.id}",
            origin,
        )
        host.execute(
            "INSERT INTO business_auth.client_redirects (id, client_id, client_kind, exact_uri) " +
                "VALUES (gen_random_uuid(), ?, 'browser', ?)",
            app.id,
            app.redirect,
        )
        host.execute(
            "INSERT INTO business_auth.client_audiences (id, client_id, audience) VALUES (gen_random_uuid(), ?, ?)",
            app.id,
            RESOURCE,
        )
        host.execute(
            "INSERT INTO business_auth.provider_bindings (id, provider_id, client_id, audience, label) " +
                "SELECT gen_random_uuid(), id, ?, ?, 'Synthetic sign-in' FROM public.auth_providers",
            app.id,
            RESOURCE,
        ) shouldBe 1
        host.execute(
            "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                "actor_user_id) SELECT ?, 'business', id, revision, 'browser', ?, ?, " +
                "(SELECT id FROM public.users WHERE kind = 'system') FROM public.auth_providers",
            approval,
            origin,
            app.redirect,
        ) shouldBe 1
        host.execute(
            "INSERT INTO business_auth.applications (installation_id, app_key, founding_client_id) " +
                "SELECT installation_id, ?, ? FROM business_auth.installation",
            app.id,
            app.id,
        ) shouldBe 1
        host.execute(
            "INSERT INTO business_auth.client_entries (entry_id, installation_id, app_key, client_id, client_kind, client_revision, " +
                "provider_binding_id, provider_binding_revision, approval_id, approval_revision, provider_id, provider_revision, " +
                "audience) SELECT gen_random_uuid(), i.installation_id, b.client_id, b.client_id, 'browser', 1, b.id, b.revision, " +
                "a.approval_id, a.approval_revision, a.provider_id, a.provider_revision, b.audience " +
                "FROM business_auth.installation i, business_auth.provider_bindings b, public.auth_entry_approvals a " +
                "WHERE b.client_id = ? AND a.approval_id = ?",
            app.id,
            approval,
        ) shouldBe 1
        return app
    }

    private companion object {
        const val ISSUER = "https://dp.example.test"
        const val APP = "https://app.example.test"
        const val OTHER_SITE = "https://app.other-site.test"
        const val AUTHORIZE = "$ISSUER/oauth2/authorize"
        const val OPEN = "$ISSUER/api/business/v1/open"
        const val RESOURCE = "https://api.example.test/live"
        const val STATE = "page-state"
        const val UNREADABLE = "unreadable"
        const val OK = 200
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401

        val discovery = BrowserDiscoveryStub()

        val started =
            lazy {
                BusinessBrowserApp(
                    discovery.issuer(BusinessBrowserApp.PROVIDER),
                    OauthIssuerOn(UUID.randomUUID(), business = true).initializer(),
                    mapOf("datapipelines.auth.oauth.enabled" to "true", "datapipelines.auth.base-url" to ISSUER),
                )
            }
        val host: BusinessBrowserApp get() = started.value

        /** The applications' own pages: any path answers the same empty document. */
        val pages: HttpServer by lazy {
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                createContext("/") { exchange ->
                    val body = "<!doctype html><title>Application</title>".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                    exchange.sendResponseHeaders(OK, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                start()
            }
        }
        val fronts =
            lazy {
                val page = pages.address.port
                HttpsOrigins(
                    listOf(ISSUER to host.port, APP to page, OTHER_SITE to page).associate { (url, port) ->
                        URI(url).host to port
                    },
                )
            }
        val origins: HttpsOrigins get() = fronts.value

        @AfterAll
        @JvmStatic
        fun stop() {
            if (fronts.isInitialized()) fronts.value.close()
            if (started.isInitialized()) started.value.close()
            pages.stop(0)
            discovery.close()
        }
    }
}
