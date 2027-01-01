package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.oauth.IssuerKeyOutcome
import co.datapipelines.authorization.ResourceGrantOutcome
import co.datapipelines.web.config.WriteRecoveryScheduler
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.restassured.RestAssured.given
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID

/**
 * The issuer's conditional routes, held to auth.md §8.6.1's conditional route inventory and to the operation catalog (#1239).
 *
 * Three stock applications run over one database: the issuer off, the issuer on, and the issuer on with Business on. None has
 * anything that activates issuance, which is every installation until #1327. The rows of the table are what exactly the
 * issuer's own chains match; everything else, including every other method and spelling of the same paths, is answered by
 * the management chain exactly as it is with the issuer off. A pair of activated servers over the same database makes the
 * inputs the stock ones are then asked to serve, and serves them afterwards.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OauthPublicContractE2eTest {
    private data class Route(
        val operation: String,
        val method: String,
        val path: String,
    ) {
        /** A concrete address of the row: a provider segment stands for any registration. */
        val address: String get() = path.replace("{provider}", "corp")
    }

    private data class Preflight(
        val status: Int,
        val origin: String?,
        val credentials: String?,
    )

    private data class Row(
        val route: Route,
        val condition: String,
        val roles: String,
        val csrf: String,
        val answer: Int,
    )

    private val database by lazy { SharedE2e.scratchDatabase("oauth_public_contract_1239") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }
    private val pair by lazy {
        OauthLivePair(database, LivePairShape(PROVIDER, PROVIDER_CLIENT, ROOMY, BusinessLivePolicies().policies))
    }
    private val signIns by lazy { BusinessLiveSignIns(pair, PROVIDER, PROVIDER_CLIENT) }
    private val stores by lazy { OauthStores(harness.migrator) }
    private val doc = RoleMatrixDocE2e.read()
    private val rows = table()
    private val shared = rows.filter { it.condition == CONDITION }
    private val businessOnly = rows.filter { it.condition == BUSINESS_CONDITION }
    private lateinit var off: LivePeer
    private lateinit var on: LivePeer
    private lateinit var business: LivePeer
    private lateinit var installation: OauthLiveInstallation
    private lateinit var directory: BusinessLiveInstallation
    private val http = HttpClient.newHttpClient()

    @BeforeAll
    fun start() {
        harness.provisionAndMigrate()
        LiveRegistryApp.uninitialize(harness)
        pair.start()
        val digests = pair.one.context.getBean(WriteAdmissionDigests::class.java)
        directory = BusinessLiveInstallation(database, digests, pair.key, PROVIDER)
        installation = OauthLiveInstallation(harness.migrator, pair.script, PROVIDER)
        off = boot("off", LiveRegistryApp.Shape(OauthLiveApp.BASE_URL, ROOMY))
        on = boot("on", OauthLiveApp.shape(null, ROOMY))
        business = boot("business", OauthLiveApp.shape(null, ROOMY + ("datapipelines.business.enabled" to "true")))
    }

    @AfterAll
    fun stop() {
        if (::off.isInitialized) off.context.close()
        if (::on.isInitialized) on.context.close()
        if (::business.isInitialized) business.context.close()
        if (::directory.isInitialized) directory.close()
        pair.close()
    }

    @Test
    fun `the table names the protocol operations of both catalogs that are built, for no role`() {
        rows.size shouldBe shared.size + businessOnly.size
        shared.map { it.route } shouldContainExactlyInAnyOrder catalog("standalone")
        withClue(
            "the Business catalog changes no System row",
        ) { (catalog("standalone") - catalog("business").toSet()) shouldBe emptyList() }
        businessOnly.map { it.route } shouldContainExactlyInAnyOrder catalog("business") - catalog("standalone").toSet()
        rows.map { it.roles }.toSet() shouldBe setOf("none")
        rows.filter { it.csrf.startsWith("exempt") }.map { it.route.path } shouldContainExactlyInAnyOrder listOf(TOKEN, REVOKE, OPEN)
    }

    @Test
    fun `the issuer's chains match the rows and nothing else, ahead of an unchanged management chain`() {
        val management = managementFilters(off).single()
        mapOf(on to OAUTH_CHAINS, business to OAUTH_CHAINS + 1).forEach { (app, issuer) ->
            val chains = managementFilters(app)
            chains.size shouldBe issuer + 1
            chains.last() shouldBe management
        }
        // No handler method serves one of these paths in any profile: the only way in is the chain.
        listOf(off, on, business).forEach { app ->
            val paths = EntryDiscovery.handlerMethods(app.context).map { it.pattern.trimEnd('/') }
            paths.filter { pattern -> rows.any { it.route.path.trimEnd('/') == pattern } } shouldBe emptyList()
        }
    }

    @Test
    fun `each row answers an anonymous request as documented, and is not there without its condition`() {
        val problems =
            rows.flatMap { row ->
                val (present, missing) = listOf(off, on, business).partition { it in installed(row) }
                val answers = present.map { probe(it, row.route.method, row.route.address) }
                val absent = missing.map { probe(it, row.route.method, row.route.address) }
                answers.filter { it.statusCode() != row.answer }.map { "${row.route}: ${it.statusCode()}, documented ${row.answer}" } +
                    answers.filter { cookies(it).isNotEmpty() }.map { "${row.route}: sets ${cookies(it)}" } +
                    absent.filter { it.statusCode() !in ABSENT }.map { "${row.route}: ${it.statusCode()} without its condition" }
            }
        problems.joinToString("\n") shouldBe ""
    }

    @Test
    fun `every other method and spelling of a row is answered by management as with the issuer off`() {
        val requests =
            rows.flatMap { row ->
                METHODS.filter { it != row.route.method }.map { it to row.route.address } +
                    aliases(row.route).map { row.route.method to it }
            }
        val problems =
            requests.filter { it != PREFLIGHT }.flatMap { (method, path) ->
                val expected = seen(probe(off, method, path))
                listOf(on, business)
                    .map { seen(probe(it, method, path)) }
                    .filter { it != expected }
                    .map { "$method $path: $it, off $expected" }
            }
        println("event=oauth.public.contract rows=${rows.size} aliases=${requests.size}")
        problems.joinToString("\n") shouldBe ""
    }

    /** The one registered preflight. It reaches the issuer past the container's own cross-origin filter, and names no other origin. */
    @Test
    fun `the opening's preflight is answered to a registered origin where Business is on, and by management elsewhere`() {
        harness.migrator.update(
            "INSERT INTO business_auth.clients (id, code, kind, display_name, pkce_method, browser_origin) " +
                "VALUES (?, 'preflight', 'browser', 'Preflight', 'S256', ?)",
            UUID.randomUUID(),
            ORIGIN,
        )
        preflight(business, ORIGIN) shouldBe Preflight(NO_CONTENT, ORIGIN, "true")
        preflight(business, "https://other.example.test") shouldBe Preflight(FORBIDDEN, null, null)
        preflight(business, "$ORIGIN.example") shouldBe Preflight(FORBIDDEN, null, null)
        preflight(on, ORIGIN) shouldBe preflight(off, ORIGIN)
        preflight(on, ORIGIN).origin shouldBe null
    }

    // ------------------------------------------------------------------ what an activated server would have done

    @ParameterizedTest
    @MethodSource("systemRequests")
    fun `a System request answers as unavailable on a stock server and changes nothing, and succeeds on an activated one`(
        request: InactiveRequest,
    ) {
        proves(request, listOf(on, business))
    }

    @ParameterizedTest
    @MethodSource("businessRequests")
    fun `a Business request answers as unavailable on a stock server and changes nothing, and succeeds on an activated one`(
        request: InactiveRequest,
    ) {
        proves(request, listOf(business))
    }

    fun systemRequests(): List<InactiveRequest> = InactiveSystemRequests(pair, installation).all()

    fun businessRequests(): List<InactiveRequest> = InactiveBusinessRequests(pair, directory, signIns).all()

    private fun proves(
        request: InactiveRequest,
        stock: List<LivePeer>,
    ) {
        stock.forEach { server ->
            withClue(server.name) {
                val answer = stores.unchanged(request.spent) { request.send(server) }
                request.refused(answer)
                InactiveAnswers.nothingOfValue(answer)
            }
        }
        request.active(request.send(pair.one))
    }

    /** What #1294 will ask for a live session, at the port it will ask through. */
    @Test
    fun `a stock server gives a live Business session no resource token`() {
        val app = directory.application()
        val opened = app.open(pair.one.port, signIns.opening(app, directory.member(app)))
        val session = signIns.session(pair.one, app, opened)

        stores.unchanged {
            BusinessLiveSignIns
                .issuer(business)
                .resourceGrants
                .issue(session)
                .shouldBeInstanceOf<ResourceGrantOutcome.Impaired>()
        }
        BusinessLiveSignIns
            .issuer(pair.one)
            .resourceGrants
            .issue(session)
            .shouldBeInstanceOf<ResourceGrantOutcome.Active>()
    }

    /** The session's own logout is #1294's: until then nobody handles its path. */
    @Test
    fun `the Business session logout has no handler, and is answered as with the issuer off`() {
        EntryDiscovery.handlerMethods(business.context).filter { it.pattern.trimEnd('/') == LOGOUT } shouldBe emptyList()
        val expected = probe(off, "POST", LOGOUT)
        expected.statusCode() shouldBeIn ABSENT
        listOf(on, business).forEach { seen(probe(it, "POST", LOGOUT)) shouldBe seen(expected) }
    }

    @Test
    fun `an unregistered client is refused here and an invented code is refused as one, with no issuer active`() {
        // An unregistered client has no verified return: it is refused here, before anything else is asked.
        stores.unchanged { OauthLiveClient(UUID.randomUUID(), on.port).authorize().statusCode shouldBe BAD_REQUEST }
        val invented = stores.unchanged { OauthLiveClient(installation.browser, on.port).redeem("A".repeat(SECRET_CHARS)) }
        OauthAnswers.refused(invented) shouldBe OauthAnswers.INVALID_GRANT
    }

    /**
     * A management sign-out stays what it is without an issuer: it ends the sign-in and leaves that sign-in's own receipt.
     * What was issued under it is closed only by a server that can settle it, and until then the receipt says so.
     */
    @Test
    fun `a stock sign-out closes no grant itself, and leaves the one receipt an activated server settles`() {
        val idle = LivePerson(pair, installation)
        val holder = LivePerson(pair, installation)
        val token = OauthAnswers.accessToken(holder.at.redeem(holder.code()))
        listOf(idle to listOf("sign_in_closure SETTLED"), holder to listOf("sign_in_closure PENDING")).forEach { (person, receipts) ->
            stores.unchanged(spent = "public.oauth_revocations") {
                person.browser.signOut(business.port).statusCode shouldBe FOUND
            }
            person.receipts() shouldBe receipts
        }
        holder.grants("ACTIVE") shouldBe 1

        pair.one.maintain()

        holder.receipts() shouldBe listOf("sign_in_closure SETTLED")
        holder.grants("ACTIVE") shouldBe 0
        installation.count("oauth_grants", "id = '${OauthLiveClient.claims(token)["jti"]}' AND state = 'REVOKED'") shouldBe 1
    }

    @Test
    fun `the recovery turn of a stock server leaves an accepted key command to an activated one`() {
        val service = installation.service()
        val kid = OauthLiveKeys.kidOf(OauthAnswers.accessToken(service.token(pair.one.port, pair.address())))
        val keys = OauthLiveKeys(pair, harness.migrator)
        val command = keys.rotation(kid)
        keys.submit(command).shouldBeInstanceOf<IssuerKeyOutcome.Pending>()

        stores.unchanged { listOf(on, business).forEach { it.context.getBean(WriteRecoveryScheduler::class.java).sweep() } }
        keys.status(command).shouldBeInstanceOf<IssuerKeyOutcome.Pending>()

        pair.one.recover()
        keys.status(command).shouldBeInstanceOf<IssuerKeyOutcome.Applied>()
    }

    @Test
    fun `the documents name the configured issuer whatever the request says about itself, and offer Business only where it is on`() {
        listOf(on, business).forEach { app ->
            val issuer =
                given()
                    .port(app.port)
                    .header("Host", "attacker.example")
                    .header("X-Forwarded-Host", "attacker.example")
                    .header("X-Forwarded-Proto", "http")
                    .get(DISCOVERY)
            issuer.statusCode shouldBe OK
            issuer.jsonPath().getString("issuer") shouldBe OauthLiveApp.BASE_URL
            issuer.jsonPath().getString("token_endpoint") shouldBe OauthLiveApp.BASE_URL + TOKEN
            val businessResource = listOf(OauthLiveApp.BASE_URL + "/api/business/v1/").takeIf { app === business }.orEmpty()
            issuer.jsonPath().getList<String>("protected_resources") shouldBe listOf(OauthLiveClient.RESOURCE) + businessResource
            issuer.jsonPath().getList<String>("scopes_supported") shouldBe
                listOf("workspace", "system") + listOf("business:session").takeIf { app === business }.orEmpty()
            issuer.header("Cache-Control").orEmpty() shouldContain "no-store"
        }
    }

    // ------------------------------------------------------------------ the applications

    private fun boot(
        name: String,
        shape: LiveRegistryApp.Shape,
    ): LivePeer {
        val provider = LiveRegistryApp.Provider(PROVIDER, pair.idp.issuer(PROVIDER), PROVIDER_CLIENT)
        val live = LiveRegistryApp(database.named(name), pair.key, listOf(provider), shape = shape)
        return LivePeer(name, live.port, live.started())
    }

    private fun installed(row: Row): List<LivePeer> = if (row in businessOnly) listOf(business) else listOf(on, business)

    private fun preflight(
        app: LivePeer,
        origin: String,
    ): Preflight {
        val request =
            HttpRequest
                .newBuilder(URI("http://localhost:${app.port}$OPEN"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", origin)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "authorization, content-type")
                .build()
        val answer = http.send(request, HttpResponse.BodyHandlers.discarding())

        fun header(name: String): String? = answer.headers().firstValue(name).orElse(null)
        return Preflight(answer.statusCode(), header("Access-Control-Allow-Origin"), header("Access-Control-Allow-Credentials"))
    }

    /** The filters of every security chain of [app], in order; the issuer's own chains come first. */
    private fun managementFilters(app: LivePeer): List<List<String>> =
        EntryRuntime
            .securityChain(app.context)
            .groupBy { it.name.substringBefore(" #") }
            .values
            .map { chain -> chain.map { "${it.type} ${it.pattern}" } }

    /** Sent by the JDK's client, which keeps the path exactly as it is written here. */
    private fun probe(
        app: LivePeer,
        method: String,
        path: String,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI("http://localhost:${app.port}$path"))
                .header("Cookie", "${E2eSession.CSRF_COOKIE}=${E2eSession.CSRF_TOKEN}")
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
        if (method !in BODILESS) request.header("Content-Type", "application/x-www-form-urlencoded")
        return http.send(request.method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
    }

    /** What a caller can tell of an answer: its status, where it sends the caller, and what the route allows. */
    private fun seen(answer: HttpResponse<String>): String =
        listOf("Location", "Allow", "Access-Control-Allow-Origin")
            .joinToString(" ", "${answer.statusCode()} ") { answer.headers().firstValue(it).orElse("-") }

    /** The cookies an answer sets to a value; clearing one sets none. */
    private fun cookies(answer: HttpResponse<String>): List<String> =
        answer
            .headers()
            .allValues("Set-Cookie")
            .map { it.substringBefore(';') }
            .filterNot { it.endsWith("=") }
            .map { it.substringBefore('=') }

    /** Other spellings a proxy or a framework might fold into [route]. A provider's own id may contain a dot. */
    private fun aliases(route: Route): List<String> {
        val path = route.address
        val toggled = if (path.endsWith("/")) path.dropLast(1) else "$path/"
        val suffixed = "$path.json".takeIf { path == route.path }
        return listOfNotNull(toggled, suffixed, path.uppercase(), "$path/extra", path.replaceFirst("/", "//"), "$path;v=1", "$path%2F")
    }

    // ------------------------------------------------------------------ the two sources

    private fun table(): List<Row> {
        val body = doc.substringAfter(MARKER, "").also { require(it.isNotEmpty()) { "no $MARKER in auth.md" } }
        return body
            .lineSequence()
            .dropWhile { !it.startsWith("|") }
            .takeWhile { it.startsWith("|") }
            .drop(HEADER_LINES)
            .map { line ->
                line
                    .trim()
                    .trim('|')
                    .split("|")
                    .map { it.trim().removeSurrounding("`") }
            }.map { c ->
                require(c.size == COLUMNS) { "expected $COLUMNS cells: $c" }
                Row(Route(c[0], c[1].substringBefore(' '), c[1].substringAfter(' ')), c[2], c[3], c[4], c[5].toInt())
            }.toList()
    }

    /** The protocol operations of a committed catalog that #1239 owns, read from the source tree and not through the application. */
    private fun catalog(mode: String): List<Route> {
        val file = File(harness.root, "modules/authorization/src/main/resources/auth-contracts/v1/$mode.json")
        return ObjectMapper()
            .readTree(file)
            .path("operations")
            .filter { it.path("purpose").asText() == "protocol" && it.path("operation_id").asText() !in LATER }
            .map { Route(it.path("operation_id").asText(), it.path("method").asText(), it.path("route").asText()) }
    }

    private companion object {
        const val MARKER = "**The conditional route inventory:**"
        const val CONDITION = "datapipelines.auth.oauth.enabled=true"
        const val BUSINESS_CONDITION = "$CONDITION, datapipelines.business.enabled=true"
        const val TOKEN = "/oauth2/token"
        const val OPEN = "/api/business/v1/open"
        const val ORIGIN = "https://preflight.example.test"
        val PREFLIGHT = "OPTIONS" to OPEN

        /** The session's own operations: the catalog names them, and #1294, #1295 and #1300 build them. */
        val LATER =
            setOf(
                "session.bootstrap",
                "context.list",
                "context.select",
                "session.token",
                "session.logout",
                "acting.end",
                "transition.status",
                "transition.complete",
            )
        const val REVOKE = "/oauth2/revoke"
        const val DISCOVERY = "/.well-known/oauth-authorization-server"
        const val HEADER_LINES = 2
        const val COLUMNS = 8
        const val OAUTH_CHAINS = 2
        const val LOGOUT = "/api/business/v1/logout"
        const val PROVIDER = "contract"
        const val PROVIDER_CLIENT = "public-contract-client"
        const val SECRET_CHARS = 43
        const val OK = 200
        const val FOUND = 302
        const val BAD_REQUEST = 400
        const val NO_CONTENT = 204
        const val FORBIDDEN = 403
        val BODILESS = setOf("GET", "HEAD", "OPTIONS")

        /** How management answers a path nobody registered to an anonymous caller. */
        val ABSENT = setOf(302, 401, 403, 404)
        val METHODS = listOf("GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS")
        val ROOMY =
            mapOf(
                "datapipelines.auth.oauth.authorize-per-ip" to "1000",
                "datapipelines.auth.oauth.token-per-client" to "1000",
                "datapipelines.auth.rate-limit.login-per-minute" to "1000",
            )
    }
}
