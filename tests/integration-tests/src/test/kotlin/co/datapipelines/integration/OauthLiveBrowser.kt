package co.datapipelines.integration

import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response

/** One browser at a running application (#1239): the cookies it holds, and a person signing in to management with it. */
internal class OauthLiveBrowser(
    private val port: Int,
    private val database: SharedE2e.SharedPostgresRef,
) {
    val cookies: MutableMap<String, String> = mutableMapOf()

    fun absorb(response: Response): Response =
        response.also { answer ->
            answer.detailedCookies().asList().forEach {
                if (it.value.isNullOrEmpty()) cookies.remove(it.name) else cookies[it.name] = it.value
            }
        }

    /** The password step of the sign-in form. */
    fun login(
        email: String,
        password: String,
    ): Response {
        val page = absorb(given().port(port).cookies(cookies).get("/login"))
        val csrf = requireNotNull(CSRF.find(page.asString())) { "the sign-in page has no form token" }.groupValues[1]
        return absorb(
            given()
                .port(port)
                .cookies(cookies)
                .contentType(ContentType.URLENC)
                .formParams(mapOf("_csrf" to csrf, "email" to email, "password" to password))
                .redirects()
                .follow(false)
                .post("/login"),
        )
    }

    /** The second factor (and a forced password change), ending where the application sends the browser. */
    fun finish(
        email: String,
        primary: Response,
        change: Pair<String, String>? = null,
    ): E2eMfa.MfaOutcome =
        E2eMfa
            .completePreSessionMfa(
                port = port,
                email = email,
                statusCode = primary.statusCode,
                location = primary.header("Location"),
                cookies = cookies,
                jdbcUrl = database.jdbcUrl,
                dbUsername = MetadataLogins.MIGRATOR,
                dbPassword = database.password,
                forcedCurrentPassword = change?.first,
                forcedNewPassword = change?.second,
            ).also { outcome -> cookies.putAll(outcome.cookies.filterValues(String::isNotEmpty)) }

    /** Signs out of management. */
    fun signOut(port: Int = this.port): Response =
        given()
            .port(port)
            .cookies(cookies)
            .header("Origin", "http://localhost:$port")
            .contentType(ContentType.URLENC)
            .formParam("_csrf", cookies.getValue(E2eSession.CSRF_COOKIE))
            .redirects()
            .follow(false)
            .post("/logout")

    private companion object {
        val CSRF = Regex("""name="_csrf" value="([^"]+)"""")
    }
}
