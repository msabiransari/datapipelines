package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.auth.oauth.OauthPaths
import co.datapipelines.integration.OauthAnswers.FOUND
import co.datapipelines.integration.OauthAnswers.INVALID_GRANT
import co.datapipelines.integration.OauthAnswers.OK
import co.datapipelines.integration.OauthAnswers.UNAVAILABLE
import co.datapipelines.integration.OauthAnswers.UNAVAILABLE_TOKEN
import co.datapipelines.integration.OauthAnswers.accessToken
import co.datapipelines.integration.OauthAnswers.limited
import co.datapipelines.integration.OauthAnswers.refused
import co.datapipelines.integration.OauthAnswers.refusedByApplication
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotBeIn
import io.kotest.matchers.shouldBe
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * The Business routes spend the protocol's two minute budgets (#1239 §A.1), over HTTP and two running servers: a request that
 * names a registered client costs that client, any other costs its address, and without the limiter's store nothing runs.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessBudgetsE2eTest {
    private val database by lazy { SharedE2e.scratchDatabase("business_budgets_1239") }
    private val limiter by lazy { LiveLimiter() }
    private val pair by lazy {
        OauthLivePair(
            database,
            LivePairShape(PROVIDER, PROVIDER_CLIENT, LIMITS + limiter.settings, BusinessLivePolicies().policies),
        )
    }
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
        limiter.close()
    }

    @Test
    fun `an address spends one budget over both servers and every route that names no client, and a named client still gets through`() {
        val app = business.application()
        val code = code(app)
        val opening = opening(app)
        val address = pair.address()
        val routes = unnamed(app, address)
        limiter.empty()

        repeat(ADDRESS_LIMIT) { turn ->
            val (route, send) = routes[turn % routes.size]
            withClue("$route, request ${turn + 1}") { send(peer(turn)).statusCode shouldNotBeIn STOPPED }
        }

        routes.forEach { (route, send) -> pair.both.forEach { withClue("$route at ${it.name}") { limited(send(it)) } } }
        app.providers(pair.one.port, pair.address()).statusCode shouldBe OK
        app.open(pair.two.port, opening, address = address).statusCode shouldBe OK
        accessToken(app.redeem(pair.one.port, code, address))
    }

    @Test
    fun `a client spends one budget over both servers with its exchanges and its openings, from any address`() {
        val app = business.application()
        val sibling = business.application()
        val codes = List(CLIENT_LIMIT / 2) { code(app) }
        val openings = List(CLIENT_LIMIT / 2) { opening(app) }
        val unspent = opening(app)
        limiter.empty()

        codes.zip(openings).forEachIndexed { turn, (code, opening) ->
            accessToken(app.redeem(peer(turn).port, code, pair.address()))
            app.open(peer(turn + 1).port, opening, address = pair.address()).statusCode shouldBe OK
        }

        pair.both.forEach { peer ->
            limited(app.redeem(peer.port, UNKNOWN_CODE, pair.address()))
            limited(app.open(peer.port, unspent, address = pair.address()))
        }
        business.count("opening_grants", "client_id = '${app.id}' AND state = 'ISSUED'") shouldBe codes.size + 1L
        refused(sibling.redeem(pair.two.port, UNKNOWN_CODE, pair.address())) shouldBe INVALID_GRANT
        OauthLiveClient.from(pair.two.port, null).get("/.well-known/oauth-authorization-server").statusCode shouldBe OK
        OauthLiveClient.from(pair.two.port, null).get("/login").statusCode shouldBe OK
        limiter.empty()
        app.open(pair.two.port, unspent, address = pair.address()).statusCode shouldBe OK
    }

    @Test
    fun `without the limiter's store nothing protected happens, and the same inputs work once it is back`() {
        val app = business.application()
        val service = business.service().at
        val token = accessToken(service.token(pair.one.port, pair.address()))
        val person = business.member(app)
        val sent = signIns.send(app, pair.one, pair.address())
        val address = pair.address()
        val minting = service.assertion()
        val ending = service.assertion(OauthLiveClient.REVOKE)
        val code = code(app)
        val opening = opening(app)
        val protocol =
            mapOf<String, (LivePeer) -> Response>(
                "authorize" to { app.authorize(it.port, address) },
                "redeem" to { app.redeem(it.port, code, address) },
                "token" to { service.token(it.port, address, minting) },
                "revoke" to { service.revoke(it.port, address, token, ending) },
            )
        val application =
            mapOf<String, (LivePeer) -> Response>(
                "providers" to { app.providers(it.port, address) },
                "callback" to {
                    signIns.answered(sent, person.subject)
                    signIns.callback(sent, it, address = address)
                },
                "open" to { app.open(it.port, opening, address = address) },
            )

        OauthStores(business.owner).unchanged {
            limiter.cut {
                pair.both.forEach { peer ->
                    protocol.forEach { (route, send) -> stopped(route, send(peer)) { refused(it) shouldBe UNAVAILABLE_TOKEN } }
                    application.forEach { (route, send) -> stopped(route, send(peer)) { refusedByApplication(it) shouldBe STORE_AWAY } }
                }
            }
        }

        limiter.awaitBack { app.authorize(pair.one.port, pair.address()) }
        accessToken(protocol.getValue("redeem")(pair.two))
        application.getValue("open")(pair.two).statusCode shouldBe OK
        accessToken(protocol.getValue("token")(pair.two))
        protocol.getValue("revoke")(pair.two).statusCode shouldBe OK
        protocol.getValue("authorize")(pair.two).statusCode shouldBe FOUND
        application.getValue("providers")(pair.two).statusCode shouldBe OK
        app.returned(application.getValue("callback")(pair.two)).keys shouldBe setOf("code", "state", "iss")
        business.count("oauth_grants", "id = '${OauthLiveClient.claims(token)["jti"]}' AND state = 'REVOKED'") shouldBe 1L
    }

    /** One request of each route that costs its sender, the opening nobody recognises first; both servers get every kind. */
    private fun unnamed(
        app: BusinessLiveClient,
        address: String,
    ): List<Pair<String, (LivePeer) -> Response>> {
        val stranger = BusinessLiveClient(UUID.randomUUID(), app.origin, app.redirect)
        return listOf(
            "an opening nobody recognises" to { at -> app.open(at.port, UNKNOWN_OPENING, address = address) },
            "authorize" to { at -> app.authorize(at.port, address) },
            "the provider list" to { at -> app.providers(at.port, address) },
            "an exchange of an unknown client" to { at -> stranger.redeem(at.port, UNKNOWN_CODE, address) },
            "the callback" to { at ->
                OauthLiveClient
                    .from(at.port, address)
                    .queryParams(mapOf("code" to "code-stub", "state" to UNKNOWN_CODE))
                    .get("${OauthPaths.BUSINESS_CALLBACK}/$PROVIDER")
            },
        )
    }

    private fun stopped(
        route: String,
        answer: Response,
        expected: (Response) -> Unit,
    ) = withClue(route) {
        expected(answer)
        InactiveAnswers.nothingOfValue(answer)
    }

    /** A code of a person of their own. What signing in costs is forgotten first, so that no preparation meets a limit. */
    private fun code(app: BusinessLiveClient): String {
        limiter.empty()
        return signIns.code(app, business.member(app))
    }

    private fun opening(app: BusinessLiveClient): String {
        limiter.empty()
        return signIns.opening(app, business.member(app))
    }

    private fun peer(turn: Int): LivePeer = pair.both[turn % 2]

    private companion object {
        const val PROVIDER = "budgets"
        const val PROVIDER_CLIENT = "business-budgets-client"

        /** Twice every route of [unnamed], of which there is an odd number: each reaches both servers. */
        const val ADDRESS_LIMIT = 10
        const val CLIENT_LIMIT = 4
        val UNKNOWN_CODE = "A".repeat(43)
        val UNKNOWN_OPENING = "dpa_open_$UNKNOWN_CODE"
        val STOPPED = listOf(OauthAnswers.TOO_MANY, UNAVAILABLE)
        val STORE_AWAY = UNAVAILABLE to "application.unavailable"
        val LIMITS =
            mapOf(
                "datapipelines.auth.trusted-proxies" to "127.0.0.1/32,::1/128",
                "datapipelines.auth.oauth.authorize-per-ip" to "$ADDRESS_LIMIT",
                "datapipelines.auth.oauth.token-per-client" to "$CLIENT_LIMIT",
            )
    }
}
