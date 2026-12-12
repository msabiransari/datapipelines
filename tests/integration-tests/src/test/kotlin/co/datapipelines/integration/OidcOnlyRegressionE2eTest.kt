package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.Test
import org.springframework.boot.test.web.server.LocalServerPort

/**
 * The OIDC-only regression proof (026): a deployment with ONLY OIDC configured —
 * `datapipelines.auth.local.enabled` left at its default `false` — behaves exactly
 * as before local accounts existed:
 *
 *  - the login page renders NO password form and NO divider, only the provider
 *    buttons it has always rendered;
 *  - `POST /login` does not exist (404) — the method is off, not merely hidden;
 *  - the OIDC entry point redirects as always;
 *  - the `?error=` banner idiom is unchanged.
 *
 * The OIDC flow itself (callback, provisioning, workspace resolution, audit
 * events) is pinned unchanged by the pre-existing `OidcLoginIntegrationTest` in
 * the auth module, which this round did not modify.
 */
class OidcOnlyRegressionE2eTest : SharedTwoProviderOidcE2eBase() {
    @LocalServerPort
    private var port: Int = 0

    @Test
    fun `an OIDC-only deployment renders and behaves exactly as before local accounts`() {
        val page =
            given()
                .port(port)
                .`when`()
                .get("/login")
                .then()
                .statusCode(200)
                .extract()
        val html = page.asString()

        // No local method anywhere on the page — the pre-§5A page, byte-for-byte
        // in structure: same card, same buttons, nothing else. (The navbar's
        // logout form predates this round; it is not the local login form.)
        html shouldNotContain "name=\"password\""
        html shouldNotContain "id=\"login-email\""
        html shouldNotContain "or with email"
        html shouldContain "/oauth2/authorization/google"
        html shouldContain "/oauth2/authorization/microsoft"

        // The ?error= idiom is untouched.
        given()
            .port(port)
            .`when`()
            .get("/login?error=oidc_error")
            .then()
            .statusCode(200)
            .body(org.hamcrest.Matchers.containsString("Login failed. Please try again."))

        // POST /login is a 404 in this deployment — local login is not merely
        // hidden, it is not there.
        val csrf =
            checkNotNull(CSRF_COOKIE.find(page.detailedCookies().asList().joinToString(";") { "${it.name}=${it.value}" })) {
                "no dp_csrf cookie on the login page"
            }.groupValues[1]
        given()
            .port(port)
            .cookie("dp_csrf", csrf)
            .header("DP-CSRF-Token", csrf)
            .contentType(ContentType.URLENC)
            .formParam("email", "nobody@datapipelines.test")
            .formParam("password", "anything")
            .redirects()
            .follow(false)
            .`when`()
            .post("/login")
            .then()
            .statusCode(404)

        // The OIDC authorization entry point redirects to the provider as always.
        given()
            .port(port)
            .redirects()
            .follow(false)
            .`when`()
            .get("/oauth2/authorization/google")
            .then()
            .statusCode(302)
            .header("Location", org.hamcrest.Matchers.startsWith(oidc.issuer))
    }

    companion object {
        private val CSRF_COOKIE = Regex("""dp_csrf=([^;]+)""")

        /** The module's shared containers — started on first touch, migrated by the first context's Flyway. */
        private val postgres get() = SharedE2e.postgres

        private val redis get() = SharedE2e.redis

        private val oidc get() = SharedApp.oidc
    }
}
