package co.datapipelines.browser

import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.Page
import com.microsoft.playwright.Response
import com.microsoft.playwright.options.Proxy
import com.sun.net.httpserver.HttpServer
import de.mkammerer.argon2.Argon2Factory
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * An application on its own HTTPS origin signs a member in through this installation in a real browser (#1239 §A.1): the
 * page starts the request, the member passes the password and second-factor forms, and the browser ends at the registered
 * return and exchanges the code with its own `fetch`.
 *
 * What only a browser decides is the subject: that the forms' content policy lets the sign-in end at another origin, that
 * the attempt cookie survives the journey, and which page may read the token answer. The issuer is the packaged application
 * behind real HTTPS origins ([HttpsOrigins]); [OauthIssuerOn] stands for the later lanes.
 */
class OauthSignInBrowserTest : BrowserSuite() {
    @Test
    fun `an application's page signs a member in across origins and only its own origin reads the token`() {
        val context = newBrowserContext(overHttps())
        val answers = CopyOnWriteArrayList<Response>()
        context.onResponse(answers::add)
        val page = context.newPage()
        page.navigate("$APP/")
        page.evaluate("() => window.isSecureContext") shouldBe true

        start(page)
        page.waitForURL("$ISSUER/login")
        page.fill("#login-email", member.email)
        page.fill("#login-password", member.password)
        page.click("form button[type=submit]")
        page.waitForURL("$ISSUER/auth/mfa/challenge")
        page.fill("#mfa-challenge-code", totpCode(member.secret, Instant.now().epochSecond / TOTP_SECONDS))
        page.click("form[action='/auth/mfa/challenge'] button[type=submit]")
        named(page, "the application's registered return") { page.waitForURL("$RETURN?**") }

        val code = returnedCode(page)
        withClue("the sign-in form's own redirect chain ends on the issuer, with a page that moves on by itself") {
            answers.filter { it.url() == "$ISSUER/oauth2/authorize" }.map { it.status() } shouldBe listOf(OK)
        }

        otherOriginReadsNothing(context, page, code)
        val token = exchange(page, code)
        token["status"] shouldBe OK
        jsonText(token["body"].toString(), "token_type") shouldBe "Bearer"
        grants() shouldBe "1"

        // The browser is signed in now: the next request ends at the application without a page of the issuer.
        start(page)
        named(page, "the second return") { page.waitForURL { it.startsWith("$RETURN?") && returned(it)["code"] != code } }
        exchange(page, returnedCode(page))["status"] shouldBe OK
        grants() shouldBe "2"
    }

    /** A page of another origin holding the code and its verifier gets no answer it can read, and spends nothing. */
    private fun otherOriginReadsNothing(
        context: BrowserContext,
        page: Page,
        code: String,
    ) {
        val other = context.newPage()
        other.navigate("$OTHER/")
        val verifier = page.evaluate("() => sessionStorage.getItem('verifier')").toString()
        other.evaluate("(value) => sessionStorage.setItem('verifier', value)", verifier)
        val asked = CopyOnWriteArrayList<String>()
        other.onRequest { if (it.url() == TOKEN) asked += it.method() }
        exchange(other, code)["status"] shouldBe "unreadable"
        withClue("the request was sent; the issuer refused it, so the browser had nothing to hand over") { asked shouldBe listOf("POST") }
        grants() shouldBe "0"
        other.close()
    }

    // ------------------------------------------------------------------ the application's page

    /** Starts one authorization request the way a public client does: the verifier stays in the page's own storage. */
    private fun start(page: Page) {
        page.evaluate(
            """async (request) => {
              const encode = (bytes) => btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
              const verifier = encode(crypto.getRandomValues(new Uint8Array(32)));
              const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier)));
              sessionStorage.setItem('verifier', verifier);
              const query = new URLSearchParams({...request, code_challenge: encode(digest)});
              setTimeout(() => location.assign('$ISSUER/oauth2/authorize?' + query), 0);
            }""",
            mapOf(
                "response_type" to "code",
                "client_id" to client.toString(),
                "redirect_uri" to RETURN,
                "state" to STATE,
                "code_challenge_method" to "S256",
                "resource" to RESOURCE,
            ),
        )
    }

    private fun returnedCode(page: Page): String {
        val answer = returned(page.url())
        answer["state"] shouldBe STATE
        answer["iss"] shouldBe ISSUER
        return answer["code"].shouldNotBeNull()
    }

    private fun returned(url: String): Map<String, String> =
        URI(url).rawQuery.orEmpty().split("&").associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
        }

    /** The page's own token request; `unreadable` when the browser withholds the answer from the page. */
    private fun exchange(
        page: Page,
        code: String,
    ): Map<*, *> =
        page.evaluate(
            """async (request) => {
              const body = new URLSearchParams({...request, code_verifier: sessionStorage.getItem('verifier')});
              try {
                const answer = await fetch('$TOKEN', {method: 'POST', body});
                return {status: answer.status, body: await answer.text()};
              } catch (withheld) {
                return {status: 'unreadable', body: ''};
              }
            }""",
            mapOf(
                "grant_type" to "authorization_code",
                "code" to code,
                "client_id" to client.toString(),
                "redirect_uri" to RETURN,
                "resource" to RESOURCE,
            ),
        ) as Map<*, *>

    private fun grants(): String? = host.query("SELECT count(*) FROM public.oauth_grants WHERE client_id = ?", client).single()

    private fun overHttps(): Browser.NewContextOptions =
        Browser
            .NewContextOptions()
            .setProxy(Proxy(origins.proxy))
            .setIgnoreHTTPSErrors(true)

    // ------------------------------------------------------------------ the installation

    private class Member(
        val id: UUID,
        val email: String,
        val password: String,
        val secret: String,
    )

    /** One member with a password and an authenticator, admitted to the client. */
    private val member: Member by lazy {
        val email = uniqueEmail("oauth-${UUID.randomUUID().toString().take(SLUG)}")
        val password = generatedPassword("oauth")
        val hash = Argon2Factory.create(Argon2Factory.Argon2Types.ARGON2id).hash(2, 19_456, 1, password.toCharArray())
        val id =
            host.connection().use { insertHumanUser(it, email = email, displayName = "OAuth Member", passwordHash = hash) }
        val secret = generateBase32Secret()
        host.execute(
            "INSERT INTO public.member_authenticators (member_id, status, secret_sealed, encryption_key_version, epoch, " +
                "last_accepted_step, enrolled_at) VALUES (?, 'ACTIVE', ?, 1, 1, 0, now())",
            id,
            sealed(id, secret),
        )
        host.execute("INSERT INTO public.workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'author')", WORKSPACE, id)
        host.execute(
            "INSERT INTO public.oauth_system_admissions (id, client_id, subject_user_id, scope, workspace_id, role_ceiling) " +
                "VALUES (?, ?, ?, 'workspace', ?, 'author')",
            issuer.admission,
            client,
            id,
            WORKSPACE,
        )
        Member(id, email, password, secret)
    }

    /** One approved public client of the page's origin. */
    private val client: UUID by lazy {
        val id = UUID.randomUUID()
        val approval = UUID.randomUUID()
        val operator = host.connection().use { insertHumanUser(it, email = uniqueEmail("oauth-owner"), displayName = "Client owner") }
        host.execute(
            "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                "actor_user_id) SELECT ?, 'system', id, revision, 'browser', ?, ?, ? FROM public.auth_providers",
            approval,
            APP,
            RETURN,
            operator,
        ) shouldBe 1
        host.execute(
            "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
                "owner_epoch) VALUES (?, 'serving_browser', 'browser', 'Synthetic', ?, ?, CAST(? AS jsonb), ?, 1)",
            id,
            RESOURCE,
            APP,
            "[\"$RETURN\"]",
            operator,
        )
        host.execute(
            "INSERT INTO public.auth_system_entries (entry_id, client_id, client_revision, approval_id, approval_kind, " +
                "approval_revision, provider_id, provider_revision, audience) " +
                "SELECT gen_random_uuid(), ?, 1, ?, 'browser', 1, id, revision, ? FROM public.auth_providers",
            id,
            approval,
            RESOURCE,
        ) shouldBe 1
        id
    }

    private companion object {
        const val ISSUER = "https://dp.example.test"
        const val APP = "https://app.example.test"
        const val OTHER = "https://other.example.test"
        const val RETURN = "$APP/signed-in"
        const val TOKEN = "$ISSUER/oauth2/token"
        const val RESOURCE = "$ISSUER/api/system/v1/"
        const val STATE = "page-state"
        const val OK = 200
        const val TOTP_SECONDS = 30L
        const val SLUG = 8
        const val KEY_BYTES = 32
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128

        /** The shipped `default` workspace. */
        val WORKSPACE: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")

        val key = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val issuer = OauthIssuerOn(WORKSPACE)
        val discovery = BrowserDiscoveryStub()

        val started =
            lazy {
                BusinessBrowserApp(
                    discovery.issuer(BusinessBrowserApp.PROVIDER),
                    issuer.initializer(),
                    mapOf(
                        "datapipelines.business.enabled" to "false",
                        "datapipelines.auth.oauth.enabled" to "true",
                        "datapipelines.auth.base-url" to ISSUER,
                        "datapipelines.db.encryption-key" to Base64.getEncoder().encodeToString(key),
                    ),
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
                HttpsOrigins(listOf(ISSUER to host.port, APP to page, OTHER to page).associate { (url, port) -> URI(url).host to port })
            }
        val origins: HttpsOrigins get() = fronts.value

        /** The authenticator seed as the application stores it: version byte, nonce, and the seed sealed for its member. */
        fun sealed(
            member: UUID,
            secret: String,
        ): ByteArray {
            val nonce = ByteArray(NONCE_BYTES).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(member.toString().toByteArray())
            return byteArrayOf(1) + nonce + cipher.doFinal(secret.toByteArray())
        }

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
