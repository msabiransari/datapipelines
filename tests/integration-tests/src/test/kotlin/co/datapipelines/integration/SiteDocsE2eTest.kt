package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import de.mkammerer.argon2.Argon2Factory
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 033, at the wire against the FULL application: the public/private split of the new
 * surface, and the cache defence on the public side.
 *
 *  - anonymous `GET /` is the marketing site (200, tool count rendered);
 *  - anonymous `GET /dashboard` still redirects to `/login` — the private surface did not move;
 *  - anonymous `GET /docs` and `/docs/{slug}` now render (073 §C) with the PUBLIC chrome and
 *    no link into the signed-in app;
 *  - signed-in, the dashboard and the docs render — the docs in the APP chrome, so making them
 *    public did not evict logged-in readers to the marketing site;
 *  - `/robots.txt` and `/sitemap.xml` answer anonymously, and EVERY `<loc>` in the sitemap
 *    answers 200 anonymously — the sweep that makes a generated sitemap trustworthy;
 *  - `/` and the `/site/` assets carry `Cache-Control: public` (033/D1: cache headers, NOT the
 *    login rate limiter — OPEN-ITEMS T46);
 *  - 173: `/llms.txt`, `/llms-full.txt` and every `/docs/{slug}.md` answer anonymously as
 *    Markdown, and every site-relative link in the served Markdown walks to a 200 — the
 *    sweep that makes the agent surface trustworthy the way the sitemap sweep does the HTML.
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
class SiteDocsE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @Test
    fun `anonymous gets the marketing site at root with a public cache header`() {
        val response =
            given()
                .port(port)
                .accept("text/html")
                .`when`()
                .get("/")

        response.statusCode shouldBe 200
        // 115/145: the H1 speaks the buyer's outcome; the engineering story lives on /how-it-works.
        response.asString() shouldContain "Clear answers."
        response.header("Cache-Control") shouldContain "public"

        // The fact is derived, not transcribed: asserted against the catalog in
        // WebsiteFactsGuardTest — here we only prove the number made it to the wire, on the
        // page 115 moved that sentence to.
        val engineering =
            given()
                .port(port)
                .accept("text/html")
                .`when`()
                .get("/how-it-works")
        engineering.statusCode shouldBe 200
        engineering.asString() shouldContain "tools cover the full lifecycle"
    }

    @Test
    fun `site assets are public and cacheable`() {
        given()
            .port(port)
            .`when`()
            .get("/site/css/site.css")
            .then()
            .statusCode(200)
            .header("Cache-Control", org.hamcrest.Matchers.containsString("public"))
    }

    @Test
    fun `the private surface still redirects anonymous callers to login`() {
        listOf("/dashboard", "/pipelines", "/settings/api-keys").forEach { path ->
            given()
                .port(port)
                .accept("text/html")
                .redirects()
                .follow(false)
                .`when`()
                .get(path)
                .then()
                .statusCode(302)
                .header("Location", "/login")
        }
    }

    @Test
    fun `anonymous docs render with the public chrome, not the application navigation`() {
        listOf("/docs", "/docs/auth", "/docs/staging").forEach { path ->
            val response =
                given()
                    .port(port)
                    .accept("text/html")
                    .redirects()
                    .follow(false)
                    .`when`()
                    .get(path)

            response.statusCode shouldBe 200
            // The public footer's site map is on every page the site layout renders.
            response.asString() shouldContain "footer-map"
            response.asString() shouldContain "rel=\"canonical\" href=\"https://datapipelines.co$path\""
            // The signed-in navigation must NOT be there: that is the half of this change a
            // 200 alone would not catch.
            (response.asString().contains("app-nav")) shouldBe false
            response.header("Cache-Control") shouldContain "public"
        }
    }

    @Test
    fun `robots and the sitemap answer anonymously, and every listed URL is reachable`() {
        val robots =
            given()
                .port(port)
                .`when`()
                .get("/robots.txt")
        robots.statusCode shouldBe 200
        robots.asString() shouldContain "Sitemap: https://datapipelines.co/sitemap.xml"

        val sitemap =
            given()
                .port(port)
                .`when`()
                .get("/sitemap.xml")
        sitemap.statusCode shouldBe 200

        val locations = LOC.findAll(sitemap.asString()).map { it.groupValues[1] }.toList()
        // Non-vacuity: 14 registry pages + the docs index + the packaged docs. A sweep over an
        // empty list is the failure mode this whole test exists to prevent.
        check(locations.size >= MIN_SITEMAP_URLS) { "the sitemap listed only ${locations.size} URLs" }

        val unreachable =
            locations.mapNotNull { loc ->
                val path = loc.removePrefix("https://datapipelines.co").ifEmpty { "/" }
                val status =
                    given()
                        .port(port)
                        .accept("text/html")
                        .redirects()
                        .follow(false)
                        .`when`()
                        .get(path)
                        .statusCode
                if (status == 200) null else "$path answered $status anonymously"
            }
        unreachable shouldBe emptyList()
    }

    /**
     * 095 §C3/§E — the raw skill route, at the wire and ANONYMOUS. It is the delivery for an
     * agent that speaks no MCP, so the thing under test is precisely that no credential is
     * needed: the two `permitAll` entries in `SecurityConfig` are what this pins.
     */
    @Test
    fun `the skill and its references are served as markdown without a credential`() {
        val skill =
            given()
                .port(port)
                .`when`()
                .get("/skill.md")

        skill.statusCode shouldBe 200
        skill.contentType shouldContain "text/markdown"
        skill.asString() shouldContain "# datapipelines"
        skill.header("Cache-Control") shouldContain "public"

        // Every document the core's index advertises answers at its own URL — the sweep
        // that makes the index trustworthy rather than a list of hopes.
        val references = SKILL_REFERENCE.findAll(skill.asString()).map { it.groupValues[1] }.toSet()
        check(references.size >= MIN_SKILL_REFERENCES) { "the skill advertised only ${references.size} references" }
        val unreachable =
            references.mapNotNull { name ->
                val status =
                    given()
                        .port(port)
                        .`when`()
                        .get("/skill/$name.md")
                        .statusCode
                if (status == 200) null else "/skill/$name.md answered $status anonymously"
            }
        unreachable shouldBe emptyList()

        // A mistyped reference is the §4.2 envelope, not an HTML error page: this route is
        // curl'ed by agents, and an HTML body would be parsed as the manual.
        val missing =
            given()
                .port(port)
                .`when`()
                .get("/skill/nope.md")
        missing.statusCode shouldBe 404
        missing.contentType shouldContain ContentType.JSON.toString().substringBefore(";")
        missing.jsonPath().getString("error.details.reason") shouldBe "skill_reference_not_found"
    }

    /**
     * 173 §C — the agent surface, at the wire and ANONYMOUS: the llms pair and every doc's
     * Markdown twin the index links.
     */
    @Test
    fun `llms-txt and every markdown doc it links answer anonymously as markdown`() {
        val llms = anonymous("/llms.txt")
        llms.statusCode shouldBe 200
        llms.contentType shouldContain "text/markdown"
        llms.header("Cache-Control") shouldContain "public"
        llms.asString() shouldContain "# datapipelines.co"

        val full = anonymous("/llms-full.txt")
        full.statusCode shouldBe 200
        full.contentType shouldContain "text/markdown"

        val served = markdownTwins()
        served.filterValues { it.statusCode != 200 || !it.contentType.contains("text/markdown") }.keys shouldBe emptySet()
    }

    /**
     * 173 §C.2 — the rewrite's promise at the wire: every site-relative link in the served
     * Markdown walks to a 200, the HTML page names its twin, and Accept negotiation on the
     * HTML route reaches the same bytes.
     */
    @Test
    fun `every link in the served markdown resolves, and the html page negotiates its twin`() {
        val served = markdownTwins()
        val walked = mutableSetOf<String>()
        val dangling =
            served.values.flatMap { response ->
                RELATIVE_LINK
                    .findAll(response.asString())
                    .map { it.groupValues[1].substringBefore('#') }
                    .filter { walked.add(it) }
                    .filter { path -> anonymous(path).statusCode != 200 }
                    .toList()
            }
        check(walked.size >= MIN_WALKED) { "the markdown walk followed only ${walked.size} links" }
        dangling shouldBe emptyList()

        val page =
            given()
                .port(port)
                .accept("text/html")
                .`when`()
                .get("/docs/auth")
        page.asString() shouldContain "rel=\"alternate\" type=\"text/markdown\" href=\"/docs/auth.md\""
        val negotiated =
            given()
                .port(port)
                .accept("text/markdown")
                .`when`()
                .get("/docs/auth")
        negotiated.statusCode shouldBe 200
        negotiated.contentType shouldContain "text/markdown"
        negotiated.asString() shouldBe served.getValue("/docs/auth.md").asString()
    }

    /** Every `.md` twin `/llms.txt` links, fetched anonymously — the non-vacuity floor is checked here. */
    private fun markdownTwins(): Map<String, Response> {
        val docLinks = MD_LINK.findAll(anonymous("/llms.txt").asString()).map { it.groupValues[1] }.toSet()
        check(docLinks.size >= MIN_DOC_LINKS) { "llms.txt linked only ${docLinks.size} markdown docs" }
        return docLinks.associateWith { anonymous(it) }
    }

    /** An anonymous GET with no Accept header, redirects not followed. */
    private fun anonymous(path: String): Response =
        given()
            .port(port)
            .redirects()
            .follow(false)
            .`when`()
            .get(path)

    @Test
    fun `signed in, the dashboard and the operations manual render`() {
        seedUser()
        val session = login()

        given()
            .port(port)
            .cookie("dp_session", session)
            .`when`()
            .get("/dashboard")
            .then()
            .statusCode(200)

        given()
            .port(port)
            .cookie("dp_session", session)
            .`when`()
            .get("/docs")
            .then()
            .statusCode(200)

        // The operations manual, in-product: deployment.md rendered as HTML, in the APP
        // chrome — 073 made the docs public without evicting signed-in readers to the
        // marketing site, and this is the assertion that would catch it if it had.
        val doc =
            given()
                .port(port)
                .cookie("dp_session", session)
                .`when`()
                .get("/docs/deployment")
        doc.statusCode shouldBe 200
        doc.asString() shouldContain "doc-body"
        doc.asString() shouldContain "app-nav"
    }

    private fun login(): String {
        val page =
            given()
                .port(port)
                .`when`()
                .get("/login")
                .then()
                .statusCode(200)
                .extract()
        val csrf =
            checkNotNull(CSRF_FIELD.find(page.asString())) { "no _csrf hidden input on the login page" }
                .groupValues[1]
        val response =
            given()
                .port(port)
                .cookies(page.detailedCookies().asList().associate { it.name to it.value })
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("email", EMAIL)
                .formParam("password", PASSWORD)
                .redirects()
                .follow(false)
                .`when`()
                .post("/login")
                .then()
                .statusCode(302)
                .extract()
        val cookies =
            page.detailedCookies().asList().associate { it.name to it.value } +
                response.detailedCookies().asList().associate { it.name to it.value }
        val completed =
            E2eMfa.completePreSessionMfa(
                port = port,
                email = EMAIL,
                statusCode = response.statusCode(),
                location = response.header("Location"),
                cookies = cookies,
                jdbcUrl = postgres.jdbcUrl,
                dbUsername = postgres.username,
                dbPassword = postgres.password,
            )
        return checkNotNull(completed.cookies["dp_session"]) { "no dp_session after MFA completion: $completed" }
    }

    companion object {
        private val LOC = Regex("""<loc>([^<]+)</loc>""")

        /** 14 registry pages + the docs index + ~25 packaged docs. */
        private const val MIN_SITEMAP_URLS = 35

        /** The core's document index — bolded flat names, one per document (242a). */
        private val SKILL_REFERENCE = Regex("""\*\*`([a-z0-9-]+)`\*\*""")

        /** Non-vacuity floor for the reference sweep: the split landed nine. */
        private const val MIN_SKILL_REFERENCES = 8

        /** 173: a `.md` twin linked from llms.txt — `(https://datapipelines.co/docs/<slug>.md)`. */
        private val MD_LINK = Regex("""\(https://datapipelines\.co(/docs/[a-z0-9-]+\.md)\)""")

        /** 173: a site-relative Markdown link destination, fragment included. */
        private val RELATIVE_LINK = Regex("""\]\((/[^)\s]+)\)""")

        /** ~25 packaged docs; a walk over fewer than this is a broken regex, not a small site. */
        private const val MIN_DOC_LINKS = 15
        private const val MIN_WALKED = 15

        private const val SECRET_BYTES = 32
        private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        private const val EMAIL = "site-docs@datapipelines.test"

        private val CSRF_FIELD = Regex("""name="_csrf" value="([^"]+)"""")
        private val random = SecureRandom()

        /** Generated per run — no literal secret in any test fixture (HIGH-2). */
        private val PASSWORD = "e2e-site-" + (1..24).map { BASE32[random.nextInt(BASE32.length)] }.joinToString("")

        private val argon2 = Argon2Factory.create(Argon2Factory.Argon2Types.ARGON2id)

        private val seeded = AtomicBoolean(false)

        /** The module's shared containers — started on first touch, migrated by the first context's Flyway. */
        private val postgres get() = SharedE2e.postgres

        private val redis get() = SharedE2e.redis

        private fun randomSecret(): String =
            Base64
                .getEncoder()
                .encodeToString(ByteArray(SECRET_BYTES).also { random.nextBytes(it) })

        /** Seed-in-first-test (TracerBullet pattern): Flyway must have migrated first. */
        private fun seedUser() {
            if (!seeded.compareAndSet(false, true)) return
            val chars = PASSWORD.toCharArray()
            val hash =
                try {
                    argon2.hash(2, 19_456, 1, chars)
                } finally {
                    argon2.wipeArray(chars)
                }
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        """
                        INSERT INTO users (email, display_name, provider, provider_subject, is_active, password_hash)
                        VALUES ('$EMAIL', 'Site Docs', 'local', '$EMAIL', TRUE, '$hash')
                        """.trimIndent(),
                    )
                }
            }
        }

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            // Generated per run — no literal secret in any test fixture (HIGH-2).
            registry.add("datapipelines.jwt.secret") { randomSecret() }
            registry.add("datapipelines.db.encryption-key") { randomSecret() }
            registry.add("datapipelines.auth.local.enabled") { true }
        }
    }
}
