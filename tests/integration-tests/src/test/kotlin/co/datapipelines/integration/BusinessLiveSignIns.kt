package co.datapipelines.integration

import co.datapipelines.application.oauth.BusinessHumanPolicies
import co.datapipelines.application.oauth.BusinessOauthIssuer
import co.datapipelines.auth.oauth.BusinessAttemptCookie
import co.datapipelines.auth.oauth.BusinessSessionCookie
import co.datapipelines.authorization.BrowserProofProfile
import co.datapipelines.authorization.BrowserSessionProofs
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.EligibilityAnswerV1
import co.datapipelines.authorization.EligibilityHook
import co.datapipelines.authorization.EligibilityRequestV1
import co.datapipelines.authorization.EligibleCandidate
import co.datapipelines.authorization.ManagedOnboardingRegistration
import co.datapipelines.authorization.ResourceGrantOutcome
import co.datapipelines.authorization.VerifiedBusinessSession
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A browser sent to the provider: its attempt cookie, and where the provider returns it. */
internal class SentBrowser(
    val location: String,
    val cookies: Map<String, String>,
) {
    private val parameters = BusinessLiveClient.query(location)
    val state = parameters.getValue("state")
    val nonce = parameters.getValue("nonce")
    val callback: String = URI(parameters.getValue("redirect_uri")).path
}

/** The people's policies #1254 and #1300 will deliver, scripted: everybody is eligible, and [onboarding] apps take newcomers. */
internal class BusinessLivePolicies {
    val onboarding: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    val policies =
        BusinessHumanPolicies(
            eligibility = EligibilityHook(::everyone),
            onboarding = ManagedOnboardingRegistration { client, _ -> client in onboarding },
        )

    private fun everyone(request: EligibilityRequestV1): EligibilityAnswerV1 =
        EligibilityAnswerV1.Answered(
            request.candidates.map {
                EligibleCandidate(it.assignmentId, it.scope, request.primaryTime.minusSeconds(MINUTE), request.primaryTime.plusSeconds(DAY))
            },
        )

    private companion object {
        const val MINUTE = 60L
        const val DAY = 86_400L
    }
}

/** The steps of a Business sign-in over HTTP (#1239 §A.2), each at the server a case names, through the stub provider. */
internal class BusinessLiveSignIns(
    private val pair: OauthLivePair,
    val provider: String,
    private val providerClient: String,
) {
    fun send(
        app: BusinessLiveClient,
        at: LivePeer,
        address: String? = null,
        cookies: Map<String, String> = emptyMap(),
    ): SentBrowser {
        val answer = app.authorize(at.port, address, cookies)
        answer.statusCode shouldBe OauthAnswers.FOUND
        val location = answer.header("Location").shouldNotBeNull()
        location shouldStartWith pair.idp.issuer(provider)
        answer.cookies() shouldContainKey BusinessAttemptCookie.NAME
        return SentBrowser(location, answer.cookies())
    }

    /** The provider signs [subject] in and sends the browser back, to the server [at]. */
    fun comeBack(
        sent: SentBrowser,
        subject: String,
        at: LivePeer,
        nonce: String = sent.nonce,
        authenticatedAt: Instant? = null,
    ): Response {
        answered(sent, subject, nonce, authenticatedAt)
        return callback(sent, at)
    }

    /** Settles that the provider will sign [subject] in for [sent]; the browser is still there. */
    fun answered(
        sent: SentBrowser,
        subject: String,
        nonce: String = sent.nonce,
        authenticatedAt: Instant? = null,
    ) {
        val identity = OidcSignInStubIdp.Identity(subject, "$subject@example.test", providerClient, authenticatedAt)
        pair.idp.answers(sent.location, provider, identity, nonce)
    }

    /** The browser's return alone; what the provider will say was settled before. */
    fun callback(
        sent: SentBrowser,
        at: LivePeer,
        cookies: Map<String, String> = sent.cookies,
        address: String? = null,
    ): Response =
        OauthLiveClient
            .from(at.port, address)
            .redirects()
            .follow(false)
            .cookies(cookies)
            .queryParams(mapOf("code" to "code-stub", "state" to sent.state))
            .get(sent.callback)

    fun code(
        app: BusinessLiveClient,
        person: BusinessLivePerson,
        sent: SentBrowser = send(app, pair.one),
    ): String = app.returned(comeBack(sent, person.subject, pair.two))["code"].shouldNotBeNull()

    fun opening(
        app: BusinessLiveClient,
        person: BusinessLivePerson,
        sent: SentBrowser = send(app, pair.one),
    ): String = OauthAnswers.accessToken(app.redeem(pair.two.port, code(app, person, sent)))

    /** What a protected route of [at] would learn from the browser that [opened] this session. */
    fun verify(
        at: LivePeer,
        app: BusinessLiveClient,
        opened: Response,
    ): BrowserSessionVerdict =
        issuer(at).sessionVerifier.verify(
            BrowserSessionProofs(
                app.id,
                opened.cookie(BusinessSessionCookie.name(app.id)),
                opened.jsonPath().getString("session_bearer"),
                opened.jsonPath().getString("page_proof"),
                app.origin,
            ),
            BrowserProofProfile.FULL,
        )

    /** The live session [opened], as the server [at] verified it. */
    fun session(
        at: LivePeer,
        app: BusinessLiveClient,
        opened: Response,
    ): VerifiedBusinessSession = verify(at, app, opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session

    /** A resource token the live session [opened] is given by the server [at], as #1294 will ask for it. */
    fun bearer(
        at: LivePeer,
        app: BusinessLiveClient,
        opened: Response,
    ): String {
        val issued = issuer(at).resourceGrants.issue(session(at, app, opened))
        return issued.shouldBeInstanceOf<ResourceGrantOutcome.Active>().grant.accessToken
    }

    /** A request of the browser that [opened] a session, its path sent exactly as written. */
    fun request(
        at: LivePeer,
        app: BusinessLiveClient,
        opened: Response,
        bearer: Boolean = true,
    ): RequestSpecification {
        val request =
            OauthLiveClient
                .from(at.port, null)
                .urlEncodingEnabled(false)
                .redirects()
                .follow(false)
                .cookies(held(app, opened))
        return if (bearer) request.header("Authorization", "Bearer ${opened.jsonPath().getString("session_bearer")}") else request
    }

    companion object {
        /** The cookies of the browser that [opened] a session of [app]. */
        fun held(
            app: BusinessLiveClient,
            opened: Response,
        ): Map<String, String> = BusinessSessionCookie.name(app.id).let { mapOf(it to opened.cookie(it)) }

        fun issuer(at: LivePeer): BusinessOauthIssuer = at.context.getBean(BusinessOauthIssuer::class.java)
    }
}
