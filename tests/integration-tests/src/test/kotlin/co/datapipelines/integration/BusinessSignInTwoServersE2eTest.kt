package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.oauth.BusinessHumanPolicies
import co.datapipelines.application.oauth.BusinessOauthIssuer
import co.datapipelines.auth.oauth.BusinessAttemptCookie
import co.datapipelines.auth.oauth.BusinessSessionCookie
import co.datapipelines.authorization.BrowserProofProfile
import co.datapipelines.authorization.BrowserSessionProofs
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.EligibilityAnswerV1
import co.datapipelines.authorization.EligibilityHook
import co.datapipelines.authorization.EligibilityRequestV1
import co.datapipelines.authorization.EligibleCandidate
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.ConfigurableApplicationContext
import java.net.URI

/**
 * A person signs in to a Business application over HTTP (#1239 §A.2), each step at whichever of two running servers answers
 * it, against a provider that speaks OpenID Connect. The packaged routes, issuer, registry and upstream client are the ones
 * that ship; the activation, the side and the eligibility answer are scripted because later lanes deliver them.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessSignInTwoServersE2eTest {
    private class Peer(
        val port: Int,
        val context: ConfigurableApplicationContext,
    )

    /** A browser sent to the provider: its attempt cookie, and where the provider returns it. */
    private class Sent(
        val location: String,
        val cookies: Map<String, String>,
    ) {
        private val parameters = BusinessLiveClient.query(location)
        val state = parameters.getValue("state")
        val callback: String = URI(parameters.getValue("redirect_uri")).path
    }

    private val database by lazy { SharedE2e.scratchDatabase("business_sign_in_1239") }
    private val key = RegistryContractReplica.newKeyBase64()
    private val script = OauthLiveScript()
    private val idp = OidcSignInStubIdp()
    private val locks by lazy { OauthLockWatch(database) }
    private lateinit var one: Peer
    private lateinit var two: Peer
    private lateinit var business: BusinessLiveInstallation

    @BeforeAll
    fun start() {
        val harness = BusinessMetadataContractHarness(database)
        harness.provisionAndMigrate()
        LiveRegistryApp.uninitialize(harness)
        one = boot()
        two = boot()
        business = BusinessLiveInstallation(database, one.context.getBean(WriteAdmissionDigests::class.java), key, PROVIDER)
    }

    @AfterAll
    fun stop() {
        if (::business.isInitialized) business.close()
        if (::two.isInitialized) two.context.close()
        if (::one.isInitialized) one.context.close()
        idp.close()
    }

    @Test
    fun `a sign-in started at one server returns, redeems and opens at either, and both verify its session`() {
        val app = business.application()
        val person = business.member(app)
        app.providers(two.port).let {
            it.statusCode shouldBe OK
            it.jsonPath().getList<String>("providers.label") shouldBe listOf("Live sign-in")
        }

        val sent = send(app, one)
        URI(sent.location).path shouldBe "/$PROVIDER/auth"
        val returned = app.returned(comeBack(sent, person, two))
        returned["state"] shouldBe BusinessLiveClient.STATE
        val redeemed = app.redeem(one.port, returned["code"].shouldNotBeNull())
        redeemed.statusCode shouldBe OK
        val opening = redeemed.accessToken()
        opening shouldStartWith "dpa_open_"
        business.sessions(person) shouldBe emptyList()

        val opened = app.open(two.port, opening, sent.cookies)
        opened.statusCode shouldBe OK
        opened.header("Access-Control-Allow-Origin") shouldBe app.origin
        opened.header("Cache-Control") shouldContain "no-store"
        val cookie = opened.detailedCookie(BusinessSessionCookie.name(app.id))
        listOf(cookie.isHttpOnly, cookie.isSecured, cookie.path, cookie.domain, cookie.sameSite) shouldBe
            listOf(true, true, "/", null, "Strict")
        opened.jsonPath().getString("selected.principal_id") shouldBe person.principalId.toString()
        opened.jsonPath().getString("state") shouldBe "ACTIVE"
        // The cookie is for the browser alone: the page is never told its value.
        opened.body.asString() shouldNotContain cookie.value

        business.sessions(person) shouldBe listOf("ACTIVE")
        listOf(one, two).forEach { peer ->
            val live = verify(peer, app, opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
            live.subjectPrincipalId shouldBe person.principalId
            live.clientId shouldBe app.id
        }
    }

    @Test
    fun `an opening grant opens one session, however many servers it is presented to at once`() {
        val app = business.application()
        val person = business.member(app)
        val opening = opening(app, person)

        val answers =
            locks.queued(
                "SELECT id FROM business_auth.clients WHERE id = '${app.id}' FOR UPDATE",
                listOf(one, two).map { peer -> { app.open(peer.port, opening) } },
            )

        answers.map { it.statusCode } shouldContainExactlyInAnyOrder listOf(OK, UNAUTHORIZED)
        refused(answers.single { it.statusCode != OK }).second shouldBe INVALID_TOKEN
        refused(app.open(one.port, opening)) shouldBe (UNAUTHORIZED to INVALID_TOKEN)
        business.sessions(person) shouldBe listOf("ACTIVE")
    }

    @Test
    fun `a code presented again at the other server ends the session it opened, and another person's session stays`() {
        val app = business.application()
        val person = business.member(app)
        val other = business.member(app)
        val code = code(app, person)
        val opened = app.open(two.port, app.redeem(one.port, code).accessToken())
        val untouched = app.open(one.port, opening(app, other))
        verify(one, app, opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>()

        val replayed = app.redeem(two.port, code)

        replayed.statusCode shouldBe BAD_REQUEST
        replayed.jsonPath().getString("error") shouldBe "invalid_grant"
        listOf(one, two).forEach { peer ->
            verify(peer, app, opened).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
            verify(peer, app, untouched).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        }
    }

    @Test
    fun `an opening grant is worth nothing at another application's page and still opens at its own`() {
        val app = business.application()
        val stranger = business.application()
        val person = business.member(app)
        val opening = opening(app, person)

        val foreign = app.open(two.port, opening, from = stranger.origin)

        refused(foreign) shouldBe (UNAUTHORIZED to INVALID_TOKEN)
        foreign.header("Access-Control-Allow-Origin") shouldBe null
        foreign.cookies() shouldNotContainKey BusinessSessionCookie.name(app.id)
        business.sessions(person) shouldBe emptyList()
        app.open(two.port, opening).statusCode shouldBe OK
    }

    @Test
    fun `signing in again at the other server replaces the browser's session`() {
        val app = business.application()
        val person = business.member(app)
        val first = app.open(one.port, opening(app, person))
        val held = mapOf(BusinessSessionCookie.name(app.id) to first.cookie(BusinessSessionCookie.name(app.id)))

        val second = app.open(two.port, opening(app, person), held)

        second.statusCode shouldBe OK
        second.cookie(BusinessSessionCookie.name(app.id)) shouldNotBe first.cookie(BusinessSessionCookie.name(app.id))
        verify(one, app, first).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        verify(one, app, second).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        business.count("sessions", "subject_principal_id = '${person.principalId}' AND state = 'ACTIVE'") shouldBe 1
    }

    @Test
    fun `a return to another browser reaches no provider, and an answer to another request signs nobody in`() {
        val app = business.application()
        val person = business.member(app)
        val sent = send(app, one)
        val asked = idp.tokenRequests(PROVIDER)

        // Somebody else's browser follows the link: it holds no attempt cookie.
        val borrowed = comeBack(sent, person, two, cookies = emptyMap())
        refused(borrowed) shouldBe (BAD_REQUEST to "application.invalid_input")
        idp.tokenRequests(PROVIDER) shouldBe asked

        val swapped = send(app, one)
        val answer = app.returned(comeBack(swapped, person, two, nonce = "nonce-of-another-request"))
        answer["error"] shouldBe "access_denied"
        answer shouldNotContainKey "code"
        idp.tokenRequests(PROVIDER) shouldBe asked + 1
        business.sessions(person) shouldBe emptyList()
    }

    @Test
    fun `while the side cannot be proven open neither server signs in or opens, and the grant works afterwards`() {
        val app = business.application()
        val person = business.member(app)
        val opening = opening(app, person)
        listOf(ClientSideVerdict.Closed("test"), ClientSideVerdict.Unavailable("test")).forEach { verdict ->
            script.side = verdict
            try {
                listOf(one, two).forEach { peer ->
                    withClue("$verdict at ${peer.port}") {
                        refused(app.open(peer.port, opening)) shouldBe (UNAVAILABLE to "application.unavailable")
                        val returned = app.returned(app.authorize(peer.port))
                        returned["error"] shouldBe "temporarily_unavailable"
                        app.providers(peer.port).statusCode shouldBe OK
                    }
                }
            } finally {
                script.side = ClientSideVerdict.Open
            }
        }
        business.sessions(person) shouldBe emptyList()
        app.open(two.port, opening).statusCode shouldBe OK
    }

    @Test
    fun `an administrator's session reads the registry at either server with the page context it was shown`() {
        val app = business.application()
        val opened = app.open(two.port, opening(app, business.administrator(app)))
        val ordinary = app.open(one.port, opening(app, business.member(app)))

        val page = request(one, app, opened, bearer = false).get("/admin/auth/providers")
        page.statusCode shouldBe OK
        page.header("Cache-Control") shouldContain "no-store"
        val shown = SHOWN_PAGE.find(page.body.asString()).shouldNotBeNull().groupValues[1]
        shown shouldBe opened.jsonPath().getString("page_proof")

        listOf(CLIENTS, CLIENTS.replace("clients", "cl%69ents")).forEach { path ->
            withClue(path) {
                val read = request(two, app, opened).header(PAGE_CONTEXT, shown).get(path)
                read.statusCode shouldBe OK
                read.body.asString() shouldContain app.id.toString()
                refused(request(one, app, opened).get(path)) shouldBe (CONFLICT to CONTEXT_CHANGED)
                refused(request(one, app, opened).header(PAGE_CONTEXT, ordinary.jsonPath().getString("page_proof")).get(path)) shouldBe
                    (CONFLICT to CONTEXT_CHANGED)
            }
        }
        val member = request(one, app, ordinary).header(PAGE_CONTEXT, ordinary.jsonPath().getString("page_proof")).get(CLIENTS)
        refused(member) shouldBe (FORBIDDEN to "application.not_allowed")
        // Decoded once this path holds a literal percent sign, so it is not the shared page.
        request(one, app, opened, bearer = false).get("/admin/aut%2568").statusCode shouldNotBe OK
    }

    // ------------------------------------------------------------------ steps

    /** A request of the browser that [opened] a session, its path sent exactly as written. */
    private fun request(
        at: Peer,
        app: BusinessLiveClient,
        opened: Response,
        bearer: Boolean = true,
    ): RequestSpecification {
        val name = BusinessSessionCookie.name(app.id)
        val request =
            OauthLiveClient
                .from(at.port, null)
                .urlEncodingEnabled(false)
                .redirects()
                .follow(false)
                .cookie(name, opened.cookie(name))
        return if (bearer) request.header("Authorization", "Bearer ${opened.jsonPath().getString("session_bearer")}") else request
    }

    private fun send(
        app: BusinessLiveClient,
        at: Peer,
    ): Sent {
        val answer = app.authorize(at.port)
        answer.statusCode shouldBe FOUND
        val location = answer.header("Location").shouldNotBeNull()
        location shouldStartWith idp.issuer(PROVIDER)
        answer.cookies() shouldContainKey BusinessAttemptCookie.NAME
        return Sent(location, answer.cookies())
    }

    /** The provider signs [person] in and sends the browser back, to the server [at]. */
    private fun comeBack(
        sent: Sent,
        person: BusinessLivePerson,
        at: Peer,
        cookies: Map<String, String> = sent.cookies,
        nonce: String = BusinessLiveClient.query(sent.location).getValue("nonce"),
    ): Response {
        val identity = OidcSignInStubIdp.Identity(person.subject, "${person.subject}@example.test", PROVIDER_CLIENT)
        idp.answers(sent.location, PROVIDER, identity, nonce)
        return OauthLiveClient
            .from(at.port, null)
            .redirects()
            .follow(false)
            .cookies(cookies)
            .queryParams(mapOf("code" to "code-stub", "state" to sent.state))
            .get(sent.callback)
    }

    private fun code(
        app: BusinessLiveClient,
        person: BusinessLivePerson,
    ): String = app.returned(comeBack(send(app, one), person, two))["code"].shouldNotBeNull()

    private fun opening(
        app: BusinessLiveClient,
        person: BusinessLivePerson,
    ): String = app.redeem(two.port, code(app, person)).accessToken()

    /** What a protected route of [at] would learn from the browser that [opened] this session. */
    private fun verify(
        at: Peer,
        app: BusinessLiveClient,
        opened: Response,
    ): BrowserSessionVerdict =
        at.context.getBean(BusinessOauthIssuer::class.java).sessionVerifier.verify(
            BrowserSessionProofs(
                app.id,
                opened.cookie(BusinessSessionCookie.name(app.id)),
                opened.jsonPath().getString("session_bearer"),
                opened.jsonPath().getString("page_proof"),
                app.origin,
            ),
            BrowserProofProfile.FULL,
        )

    private fun boot(): Peer {
        val app =
            LiveRegistryApp(
                database,
                key,
                listOf(LiveRegistryApp.Provider(PROVIDER, idp.issuer(PROVIDER), PROVIDER_CLIENT)),
                shape = OauthLiveApp.shape(script, SETTINGS, BusinessHumanPolicies(eligibility = EligibilityHook(::everyone))),
            )
        return Peer(app.port, app.started())
    }

    private fun everyone(request: EligibilityRequestV1): EligibilityAnswerV1 =
        EligibilityAnswerV1.Answered(
            request.candidates.map {
                EligibleCandidate(it.assignmentId, it.scope, request.primaryTime.minusSeconds(MINUTE), request.primaryTime.plusSeconds(DAY))
            },
        )

    private fun refused(answer: Response): Pair<Int, String?> = answer.statusCode to answer.jsonPath().getString("error.code")

    private fun Response.accessToken(): String {
        statusCode shouldBe OK
        return jsonPath().getString("access_token").shouldNotBeNull()
    }

    private companion object {
        const val PROVIDER = "corp"
        const val PROVIDER_CLIENT = "business-provider-client"
        const val INVALID_TOKEN = "application.invalid_token"
        const val CONTEXT_CHANGED = "application.context_changed"
        const val PAGE_CONTEXT = "X-Page-Context"
        const val CLIENTS = "/api/business/v1/admin/auth/clients"
        val SHOWN_PAGE = Regex("data-page-context=\"([0-9a-f]{64})\"")
        const val MINUTE = 60L
        const val DAY = 86_400L
        const val OK = 200
        const val FOUND = 302
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val CONFLICT = 409
        const val UNAVAILABLE = 503
        val SETTINGS =
            mapOf(
                "datapipelines.auth.oauth.authorize-per-ip" to "1000",
                "datapipelines.auth.oauth.token-per-client" to "1000",
            )
    }
}
