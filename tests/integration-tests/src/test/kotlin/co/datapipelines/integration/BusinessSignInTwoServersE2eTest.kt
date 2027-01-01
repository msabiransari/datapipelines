package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.auth.oauth.BusinessAttemptCookie
import co.datapipelines.auth.oauth.BusinessSessionCookie
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.integration.OauthAnswers.BAD_REQUEST
import co.datapipelines.integration.OauthAnswers.CONFLICT
import co.datapipelines.integration.OauthAnswers.FORBIDDEN
import co.datapipelines.integration.OauthAnswers.FOUND
import co.datapipelines.integration.OauthAnswers.INVALID_GRANT
import co.datapipelines.integration.OauthAnswers.OK
import co.datapipelines.integration.OauthAnswers.UNAUTHORIZED
import co.datapipelines.integration.OauthAnswers.UNAVAILABLE
import co.datapipelines.integration.OauthAnswers.accessToken
import co.datapipelines.integration.OauthAnswers.refusedByApplication
import co.datapipelines.logcapture.capturingLogs
import io.kotest.assertions.withClue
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
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.time.Instant

/**
 * A person signs in to a Business application over HTTP (#1239 §A.2), each step at whichever of two running servers answers
 * it, against a provider that speaks OpenID Connect. The packaged routes, issuer, registry and upstream client are the ones
 * that ship; the activation, the side and the eligibility answer are scripted because later lanes deliver them.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessSignInTwoServersE2eTest {
    private val database by lazy { SharedE2e.scratchDatabase("business_sign_in_1239") }
    private val policies = BusinessLivePolicies()
    private val pair by lazy { OauthLivePair(database, LivePairShape(PROVIDER, PROVIDER_CLIENT, SETTINGS, policies.policies)) }
    private val signIns by lazy { BusinessLiveSignIns(pair, PROVIDER, PROVIDER_CLIENT) }
    private lateinit var business: BusinessLiveInstallation

    @BeforeAll
    fun start() {
        val harness = BusinessMetadataContractHarness(database)
        harness.provisionAndMigrate()
        LiveRegistryApp.uninitialize(harness)
        pair.start()
        business =
            BusinessLiveInstallation(database, pair.one.context.getBean(WriteAdmissionDigests::class.java), pair.key, PROVIDER)
    }

    @AfterAll
    fun stop() {
        if (::business.isInitialized) business.close()
        pair.close()
    }

    @Test
    fun `a sign-in started at one server returns, redeems and opens at either, and both verify its session`() {
        val app = business.application()
        val person = business.member(app)
        app.providers(pair.two.port).let {
            it.statusCode shouldBe OK
            it.jsonPath().getList<String>("providers.label") shouldBe listOf("Live sign-in")
        }

        val sent = signIns.send(app, pair.one)
        URI(sent.location).path shouldBe "/$PROVIDER/auth"
        val returned = app.returned(signIns.comeBack(sent, person.subject, pair.two))
        returned["state"] shouldBe BusinessLiveClient.STATE
        val redeemed = app.redeem(pair.one.port, returned["code"].shouldNotBeNull())
        redeemed.statusCode shouldBe OK
        val opening = accessToken(redeemed)
        opening shouldStartWith "dpa_open_"
        business.sessions(person) shouldBe emptyList()

        val opened = app.open(pair.two.port, opening, sent.cookies)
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
        pair.both.forEach { peer ->
            val live = signIns.verify(peer, app, opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
            live.subjectPrincipalId shouldBe person.principalId
            live.clientId shouldBe app.id
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `an opening grant presented at both servers at once opens one session, for the request ahead`(firstAtOne: Boolean) {
        val app = business.application()
        val person = business.member(app)
        val opening = signIns.opening(app, person)
        val servers = if (firstAtOne) pair.both else pair.both.reversed()

        val met =
            pair.locks.queued(
                "SELECT id FROM business_auth.opening_grants WHERE client_id = '${app.id}' FOR UPDATE",
                servers.map { peer -> PeerRequest(peer.name) { app.open(peer.port, opening) } },
            )

        met.peers shouldBe servers.map { it.name }
        val (first, second) = met.results
        first.statusCode shouldBe OK
        refusedByApplication(second) shouldBe (UNAUTHORIZED to INVALID_TOKEN)
        second.cookies() shouldBe emptyMap()
        refusedByApplication(app.open(pair.one.port, opening)) shouldBe (UNAUTHORIZED to INVALID_TOKEN)
        business.sessions(person) shouldBe listOf("ACTIVE")
        signIns.verify(pair.both.last(), app, first).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
    }

    @Test
    fun `a code presented again at the other server ends the session it opened, and another person's session stays`() {
        val app = business.application()
        val person = business.member(app)
        val other = business.member(app)
        val code = signIns.code(app, person)
        val opened = app.open(pair.two.port, accessToken(app.redeem(pair.one.port, code)))
        val untouched = app.open(pair.one.port, signIns.opening(app, other))
        signIns.verify(pair.one, app, opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>()

        val replayed = app.redeem(pair.two.port, code)

        replayed.statusCode shouldBe BAD_REQUEST
        replayed.jsonPath().getString("error") shouldBe "invalid_grant"
        pair.both.forEach { peer ->
            signIns.verify(peer, app, opened).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
            signIns.verify(peer, app, untouched).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        }
    }

    @Test
    fun `an opening grant is worth nothing at another application's page and still opens at its own`() {
        val app = business.application()
        val stranger = business.application()
        val person = business.member(app)
        val opening = signIns.opening(app, person)

        val foreign = app.open(pair.two.port, opening, from = stranger.origin)

        refusedByApplication(foreign) shouldBe (UNAUTHORIZED to INVALID_TOKEN)
        foreign.header("Access-Control-Allow-Origin") shouldBe null
        foreign.cookies() shouldNotContainKey BusinessSessionCookie.name(app.id)
        business.sessions(person) shouldBe emptyList()
        app.open(pair.two.port, opening).statusCode shouldBe OK
    }

    @Test
    fun `signing in again at the other server replaces the browser's session`() {
        val app = business.application()
        val person = business.member(app)
        val first = app.open(pair.one.port, signIns.opening(app, person))
        val held = BusinessLiveSignIns.held(app, first)

        val second = app.open(pair.two.port, signIns.opening(app, person), held)

        second.statusCode shouldBe OK
        second.cookie(BusinessSessionCookie.name(app.id)) shouldNotBe first.cookie(BusinessSessionCookie.name(app.id))
        signIns.verify(pair.one, app, first).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        signIns.verify(pair.one, app, second).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        business.count("sessions", "subject_principal_id = '${person.principalId}' AND state = 'ACTIVE'") shouldBe 1
    }

    @Test
    fun `a return to another browser reaches no provider, and an answer to another request signs nobody in`() {
        val app = business.application()
        val person = business.member(app)
        val sent = signIns.send(app, pair.one)
        val asked = pair.idp.tokenRequests(PROVIDER)

        // Somebody else's browser follows the link: it holds no attempt cookie.
        val borrowed = signIns.callback(sent, pair.two, cookies = emptyMap())
        refusedByApplication(borrowed) shouldBe (BAD_REQUEST to "application.invalid_input")
        pair.idp.tokenRequests(PROVIDER) shouldBe asked

        val swapped = signIns.send(app, pair.one)
        val answer = app.returned(signIns.comeBack(swapped, person.subject, pair.two, nonce = "nonce-of-another-request"))
        answer["error"] shouldBe "access_denied"
        answer shouldNotContainKey "code"
        pair.idp.tokenRequests(PROVIDER) shouldBe asked + 1
        business.sessions(person) shouldBe emptyList()
    }

    @Test
    fun `while the side cannot be proven open neither server signs in or opens, and the grant works afterwards`() {
        val app = business.application()
        val person = business.member(app)
        val opening = signIns.opening(app, person)
        listOf(ClientSideVerdict.Closed("test"), ClientSideVerdict.Unavailable("test")).forEach { verdict ->
            pair.script.side = verdict
            try {
                pair.both.forEach { peer ->
                    withClue("$verdict at ${peer.port}") {
                        refusedByApplication(app.open(peer.port, opening)) shouldBe (UNAVAILABLE to "application.unavailable")
                        val returned = app.returned(app.authorize(peer.port))
                        returned["error"] shouldBe "temporarily_unavailable"
                        app.providers(peer.port).statusCode shouldBe OK
                    }
                }
            } finally {
                pair.script.side = ClientSideVerdict.Open
            }
        }
        business.sessions(person) shouldBe emptyList()
        app.open(pair.two.port, opening).statusCode shouldBe OK
    }

    @Test
    fun `an administrator's session reads the registry at either server with the page context it was shown`() {
        val app = business.application()
        val opened = app.open(pair.two.port, signIns.opening(app, business.administrator(app)))
        val ordinary = app.open(pair.one.port, signIns.opening(app, business.member(app)))

        val page = signIns.request(pair.one, app, opened, bearer = false).get("/admin/auth/providers")
        page.statusCode shouldBe OK
        page.header("Cache-Control") shouldContain "no-store"
        val shown = SHOWN_PAGE.find(page.body.asString()).shouldNotBeNull().groupValues[1]
        shown shouldBe opened.jsonPath().getString("page_proof")

        listOf(CLIENTS, CLIENTS.replace("clients", "cl%69ents")).forEach { path ->
            withClue(path) {
                val read = signIns.request(pair.two, app, opened).header(PAGE_CONTEXT, shown).get(path)
                read.statusCode shouldBe OK
                read.body.asString() shouldContain app.id.toString()
                refusedByApplication(signIns.request(pair.one, app, opened).get(path)) shouldBe (CONFLICT to CONTEXT_CHANGED)
                refusedByApplication(
                    signIns.request(pair.one, app, opened).header(PAGE_CONTEXT, ordinary.jsonPath().getString("page_proof")).get(path),
                ) shouldBe
                    (CONFLICT to CONTEXT_CHANGED)
            }
        }
        val member = signIns.request(pair.one, app, ordinary).header(PAGE_CONTEXT, ordinary.jsonPath().getString("page_proof")).get(CLIENTS)
        refusedByApplication(member) shouldBe (FORBIDDEN to "application.not_allowed")
        // Decoded once this path holds a literal percent sign, so it is not the shared page.
        signIns.request(pair.one, app, opened, bearer = false).get("/admin/aut%2568").statusCode shouldBe LITERAL_ESCAPE
    }

    // ------------------------------------------------------------------ who may sign in, and with what

    @Test
    fun `one eligible person who administers nothing opens a session on their one assignment, until their admission goes`() {
        val app = business.application()
        val person = business.member(app)
        business.permits(person.principalId, MANAGE_PEOPLE) shouldBe false
        business.permits(business.admin, MANAGE_PEOPLE) shouldBe true
        val opened = app.open(pair.two.port, signIns.opening(app, person))
        opened.statusCode shouldBe OK
        val assignment = business.assignments(person).single()
        opened.jsonPath().getString("selected.assignment_id") shouldBe assignment.toString()
        business.selections(person) shouldBe listOf("ACTIVE" to assignment)

        business.revokeAdmission(person)

        val again = signIns.opening(app, person)
        lateinit var refused: Response
        val reasons = refusals { refused = app.open(pair.one.port, again) }
        refusedByApplication(refused) shouldBe (UNAUTHORIZED to INVALID_TOKEN)
        reasons shouldBe listOf("client_not_admitted")
        refused.cookies() shouldBe emptyMap()
        refused.body.asString() shouldNotContain "session_bearer"
        business.sessions(person).size shouldBe 1
        pair.both.forEach { signIns.verify(it, app, opened).shouldBeInstanceOf<BrowserSessionVerdict.Denied>() }
    }

    @Test
    fun `an installed application gets a token for exactly one assignment, and no browser session`() {
        val app = business.nativeApplication()
        val none = business.linked(app)
        val one = business.member(app)
        val two = business.member(app).also { business.assignAnother(it.principalId) }

        listOf(none, two).forEach { person ->
            val refused = app.redeem(pair.one.port, signIns.code(app, person))
            OauthAnswers.refused(refused) shouldBe INVALID_GRANT
            business.sessions(person) shouldBe emptyList()
        }
        val code = signIns.code(app, one)
        val issued = app.redeem(pair.one.port, code)
        val token = accessToken(issued)
        issued.cookies() shouldBe emptyMap()
        issued.jsonPath().getString("token_type") shouldBe "Bearer"
        business.count("sessions", "subject_principal_id = '${one.principalId}' AND locator_digest IS NOT NULL") shouldBe 0
        business.count("oauth_grants", "id = '${OauthLiveClient.claims(token)["jti"]}' AND state = 'ACTIVE'") shouldBe 1

        OauthAnswers.refused(app.redeem(pair.two.port, code)) shouldBe INVALID_GRANT
        business.count("oauth_grants", "id = '${OauthLiveClient.claims(token)["jti"]}' AND state = 'REVOKED'") shouldBe 1
    }

    @Test
    fun `a newcomer is taken only when they proved themselves to the provider lately, however fresh its token is`() {
        val app = business.application()
        policies.onboarding += app.id
        val evidence = "client_id = '${app.id}' AND purpose = 'managed_onboarding'"

        val stale = signIns.send(app, pair.one)
        val refused = signIns.comeBack(stale, "newcomer-${app.id}", pair.two, authenticatedAt = Instant.now().minusSeconds(STALE_SECONDS))
        app.returned(refused)["error"] shouldBe "access_denied"
        business.count("oauth_sign_in_proofs", evidence) shouldBe 0
        business.count("oauth_codes", "client_id = '${app.id}'") shouldBe 0

        val fresh = signIns.comeBack(signIns.send(app, pair.one), "newcomer-${app.id}", pair.two, authenticatedAt = Instant.now())
        app.returned(fresh) shouldContainKey "code"
        business.count("oauth_sign_in_proofs", "$evidence AND state = 'ISSUED'") shouldBe 1
    }

    @Test
    fun `a sign-in for a Business application neither reads nor clears a management session that has ended`() {
        val system = OauthLiveInstallation(business.owner, pair.script, PROVIDER)
        val manager = LivePerson(pair, system)
        val ended = manager.browser.cookies.filterKeys { it == E2eSession.COOKIE }
        ended.size shouldBe 1
        manager.browser.signOut().statusCode shouldBe FOUND
        val app = business.application()

        pair.both.forEach { peer ->
            val management =
                OauthLiveClient
                    .from(
                        peer.port,
                        null,
                    ).redirects()
                    .follow(false)
                    .cookies(ended)
                    .accept("text/html")
                    .get("/dashboard")
            management.header("Location") shouldContain "/login"
            val answer = app.authorize(peer.port, cookies = ended)
            answer.statusCode shouldBe FOUND
            answer.header("Location") shouldStartWith pair.idp.issuer(PROVIDER)
            answer.cookies().keys shouldBe setOf(BusinessAttemptCookie.NAME)
        }
    }

    // ------------------------------------------------------------------ an earlier session that cannot end yet

    @Test
    fun `an earlier session with a write in flight withholds the new one, and its status proof opens nothing`() {
        val app = business.application()
        val person = business.member(app)
        val stranger = business.application()
        val first = app.open(pair.one.port, signIns.opening(app, person))
        val write = OauthLiveWrites.business(pair.one, signIns.bearer(pair.one, app, first))
        OauthLiveWrites.admit(pair.one, write).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

        val foreign = signIns.send(app, pair.one)
        val elsewhere = signIns.opening(app, person, foreign)
        val held = BusinessLiveSignIns.held(app, first)
        val misplaced = app.open(pair.two.port, elsewhere, held + foreign.cookies, from = stranger.origin)
        refusedByApplication(misplaced) shouldBe (UNAUTHORIZED to INVALID_TOKEN)
        listOf(LOCATION, PROOF, ALLOW_ORIGIN).map(misplaced::header) shouldBe listOf(null, null, null)

        val sent = signIns.send(app, pair.one)
        val withheld = app.open(pair.two.port, signIns.opening(app, person, sent), held + sent.cookies)
        refusedByApplication(withheld) shouldBe (CONFLICT to "application.conflict")
        withheld.header(LOCATION) shouldContain "/api/business/v1/"
        withheld.header(ALLOW_ORIGIN) shouldBe app.origin
        val proof = withheld.header(PROOF).shouldNotBeNull()
        withheld.body.asString() shouldNotContain proof
        withheld.cookies() shouldBe emptyMap()

        val sessions = business.count("sessions")
        val grants = business.count("oauth_grants")
        val asOpening = app.open(pair.two.port, "dpa_open_" + proof.removePrefix("dpa_proof_"), held + sent.cookies)
        refusedByApplication(asOpening) shouldBe (UNAUTHORIZED to INVALID_TOKEN)
        val asCode = app.redeem(pair.two.port, proof.removePrefix("dpa_proof_"))
        OauthAnswers.refused(asCode) shouldBe INVALID_GRANT
        listOf(asOpening, asCode).forEach { it.cookies() shouldBe emptyMap() }
        listOf(business.count("sessions"), business.count("oauth_grants")) shouldBe listOf(sessions, grants)

        pair.one.recover()
        val opened = app.open(pair.two.port, signIns.opening(app, person), held)
        opened.statusCode shouldBe OK
        signIns.verify(pair.one, app, first).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
    }

    // ------------------------------------------------------------------ where an application is registered

    @Test
    fun `an application approved on another site gets no sign-in, no providers and no permission to call`() {
        val away = business.application("https://app.other-site.test")
        val unknown = "https://unknown.example.test"
        pair.both.forEach { peer ->
            withClue(peer.name) {
                val answer = away.authorize(peer.port)
                OauthAnswers.refused(answer) shouldBe (BAD_REQUEST to "invalid_request")
                answer.header(LOCATION) shouldBe null
                answer.cookies() shouldBe emptyMap()
                refusedByApplication(away.providers(peer.port)) shouldBe NOT_ALLOWED
                val preflight = away.preflight(peer.port)
                val unregistered = away.preflight(peer.port, unknown)
                listOf(preflight, unregistered).forEach { refused ->
                    refusedByApplication(refused) shouldBe NOT_ALLOWED
                    ALLOWANCES.map(refused::header) shouldBe ALLOWANCES.map { null }
                }
            }
        }
        business.count("oauth_attempts", "client_id = '${away.id}'") shouldBe 0
    }

    @Test
    fun `an application on a sibling host or another port of the issuer signs in from its own origin only`() {
        val app = business.application()
        val sibling = business.application("https://second.example.test")
        val port = business.application("https://dp.example.test:8443")
        listOf(app, sibling, port).forEach { registered ->
            withClue("${registered.origin}") {
                val allowed = registered.preflight(pair.two.port)
                allowed.header(ALLOW_ORIGIN) shouldBe registered.origin
                allowed.header(ALLOW_CREDENTIALS) shouldBe "true"
                val opened = registered.open(pair.two.port, signIns.opening(registered, business.member(registered)))
                opened.statusCode shouldBe OK
                opened.header(ALLOW_ORIGIN) shouldBe registered.origin
            }
        }
        val person = business.member(app)
        val opening = signIns.opening(app, person)
        val mismatched = app.open(pair.one.port, opening, from = sibling.origin)
        refusedByApplication(mismatched) shouldBe (UNAUTHORIZED to INVALID_TOKEN)
        mismatched.header(ALLOW_ORIGIN) shouldBe null
        business.sessions(person) shouldBe emptyList()
        business.count("opening_grants", "principal_id = '${person.principalId}' AND state = 'ISSUED'") shouldBe 1
    }

    @Test
    fun `an application that moved opens nothing from its former origin, and signs in from the new one`() {
        val before = business.application()
        val person = business.member(before)
        val opening = signIns.opening(before, person)

        val after = business.move(before, "https://moved-${before.id}.example.test")

        pair.both.forEach { peer ->
            val refused = before.open(peer.port, opening)
            refusedByApplication(refused) shouldBe (UNAUTHORIZED to INVALID_TOKEN)
            listOf(ALLOW_ORIGIN, ALLOW_CREDENTIALS).map(refused::header) shouldBe listOf(null, null)
        }
        business.sessions(person) shouldBe emptyList()
        business.count("opening_grants", "principal_id = '${person.principalId}' AND state = 'ISSUED'") shouldBe 1
        after.open(pair.two.port, signIns.opening(after, person)).statusCode shouldBe OK
    }

    /** Why the servers refused during [block]; the callers are told only that they were. */
    private fun refusals(block: () -> Unit): List<String> =
        capturingLogs(block = block).filter { it.startsWith("event=oauth.refused") }.map { it.substringAfter("reason=") }

    private companion object {
        const val PROVIDER = "corp"
        const val PROVIDER_CLIENT = "business-provider-client"
        const val INVALID_TOKEN = "application.invalid_token"
        const val CONTEXT_CHANGED = "application.context_changed"
        const val MANAGE_PEOPLE = "principals.manage"
        const val PAGE_CONTEXT = "X-Page-Context"
        const val CLIENTS = "/api/business/v1/admin/auth/clients"
        const val LOCATION = "Location"
        const val PROOF = "X-Transition-Proof"
        const val ALLOW_ORIGIN = "Access-Control-Allow-Origin"
        const val ALLOW_CREDENTIALS = "Access-Control-Allow-Credentials"
        val ALLOWANCES = listOf(ALLOW_ORIGIN, ALLOW_CREDENTIALS, "Access-Control-Allow-Methods", "Access-Control-Allow-Headers")
        val NOT_ALLOWED = FORBIDDEN to "application.not_allowed"
        val SHOWN_PAGE = Regex("data-page-context=\"([0-9a-f]{64})\"")
        const val STALE_SECONDS = 301L
        const val LITERAL_ESCAPE = 400
        val SETTINGS =
            mapOf(
                "datapipelines.auth.oauth.authorize-per-ip" to "1000",
                "datapipelines.auth.oauth.token-per-client" to "1000",
            )
    }
}
