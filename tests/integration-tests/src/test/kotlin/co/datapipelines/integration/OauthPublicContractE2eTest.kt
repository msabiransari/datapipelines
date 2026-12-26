package co.datapipelines.integration

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured.given
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.ConfigurableApplicationContext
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
 * the management chain exactly as it is with the issuer off.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OauthPublicContractE2eTest {
    private class App(
        val port: Int,
        val context: ConfigurableApplicationContext,
    )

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
    private val key = RegistryContractReplica.newKeyBase64()
    private val doc = RoleMatrixDocE2e.read()
    private val rows = table()
    private val shared = rows.filter { it.condition == CONDITION }
    private val businessOnly = rows.filter { it.condition == BUSINESS_CONDITION }
    private lateinit var off: App
    private lateinit var on: App
    private lateinit var business: App
    private val http = HttpClient.newHttpClient()

    @BeforeAll
    fun start() {
        harness.provisionAndMigrate()
        off = boot(LiveRegistryApp.Shape(OauthLiveApp.BASE_URL, ROOMY))
        on = boot(OauthLiveApp.shape(null, ROOMY))
        business = boot(OauthLiveApp.shape(null, ROOMY + ("datapipelines.business.enabled" to "true")))
    }

    @AfterAll
    fun stop() {
        if (::off.isInitialized) off.context.close()
        if (::on.isInitialized) on.context.close()
        if (::business.isInitialized) business.context.close()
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

    @Test
    fun `without an activation an authorization is returned as unavailable, a token is refused, and nothing is written`() {
        val registered = OauthLiveInstallation(harness.migrator, OauthLiveScript(), SEEDED_PROVIDER)
        val client = OauthLiveClient(registered.browser, on.port)
        // The return address is verified, so the application learns it from the answer and not from a page of this origin.
        val authorize = client.authorize()
        authorize.statusCode shouldBe FOUND
        OauthLiveClient.returned(authorize.header("Location")) shouldBe
            mapOf("error" to "temporarily_unavailable", "state" to OauthLiveClient.STATE, "iss" to OauthLiveApp.BASE_URL)
        // An unregistered client has no verified return: it is refused here, before anything else is asked.
        OauthLiveClient(UUID.randomUUID(), on.port).authorize().statusCode shouldBe BAD_REQUEST
        // No code can exist here, so an invented one is an ordinary refusal of a registered client.
        val token = client.redeem("A".repeat(SECRET_CHARS))
        token.statusCode shouldBe BAD_REQUEST
        token.jsonPath().getString("error") shouldBe "invalid_grant"
        listOf("oauth_attempts", "oauth_codes", "oauth_grants", "oauth_revocations").forEach { table ->
            withClue(table) { harness.migrator.queryForObject("SELECT count(*) FROM public.$table", Int::class.java) shouldBe 0 }
        }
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

    private fun boot(shape: LiveRegistryApp.Shape): App {
        val live = LiveRegistryApp(database, key, emptyList(), shape = shape)
        return App(live.port, live.started())
    }

    private fun installed(row: Row): List<App> = if (row in businessOnly) listOf(business) else listOf(on, business)

    private fun preflight(
        app: App,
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
    private fun managementFilters(app: App): List<List<String>> =
        EntryRuntime
            .securityChain(app.context)
            .groupBy { it.name.substringBefore(" #") }
            .values
            .map { chain -> chain.map { "${it.type} ${it.pattern}" } }

    /** Sent by the JDK's client, which keeps the path exactly as it is written here. */
    private fun probe(
        app: App,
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
        const val SEEDED_PROVIDER = "idp-example"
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
        val ROOMY = mapOf("datapipelines.auth.oauth.authorize-per-ip" to "1000", "datapipelines.auth.rate-limit.login-per-minute" to "1000")
    }
}
