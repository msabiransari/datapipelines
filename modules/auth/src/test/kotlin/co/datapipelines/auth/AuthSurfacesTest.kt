package co.datapipelines.auth

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

/**
 * T31 — the unauthenticated split by client shape: an HTML-accepting browser on a UI route
 * gets a 302 to `/login` with a RELATIVE Location (never `sendRedirect`'s Host-derived
 * absolute URL — a poisoned `Host` header must not aim the redirect elsewhere); the API and
 * MCP surfaces never redirect, whatever they accept; non-HTML clients keep the 401 envelope.
 */
class AuthEntryPointT31Test {
    private val entryPoint =
        AuthEntryPoint(
            AuthErrorWriter(
                com.fasterxml.jackson.databind.json.JsonMapper
                    .builder()
                    .build(),
            ),
        )

    private fun commence(
        uri: String,
        accept: String?,
    ): MockHttpServletResponse {
        val request = MockHttpServletRequest("GET", uri)
        accept?.let { request.addHeader("Accept", it) }
        val response = MockHttpServletResponse()
        entryPoint.commence(
            request,
            response,
            org.springframework.security.authentication
                .InsufficientAuthenticationException("unauthenticated"),
        )
        return response
    }

    @Test
    fun `a browser on a UI route is 302 to the relative login path`() {
        val response = commence("/pipelines", "text/html,application/xhtml+xml,application/xml;q=0.9,STAR/STAR;q=0.8".replace("STAR", "*"))
        response.status shouldBe 302
        response.getHeader("Location") shouldBe "/login"
    }

    @Test
    fun `the root redirects - and the Location never echoes a Host header`() {
        val response = commence("/", "text/html")
        response.status shouldBe 302
        response.getHeader("Location") shouldBe "/login"
    }

    /**
     * 180 (D15): a session whose user was deactivated mid-life has its cookie cleared by the
     * filter and the refusal stashed; a person navigating a page is told WHY on the login
     * screen (`?error=inactive`, the same landing the login rejection uses) rather than
     * bounced to a bare `/login` that looks like an ordinary expiry.
     */
    @Test
    fun `a browser whose session was refused as deactivated lands on login with the inactive reason`() {
        val request = MockHttpServletRequest("GET", "/pipelines")
        request.addHeader("Accept", "text/html")
        request.setAttribute(AuthAttributes.AUTH_ERROR, PrincipalDeactivatedException(java.util.UUID.randomUUID()))
        val response = MockHttpServletResponse()
        entryPoint.commence(
            request,
            response,
            org.springframework.security.authentication
                .InsufficientAuthenticationException("unauthenticated"),
        )
        response.status shouldBe 302
        response.getHeader("Location") shouldBe "/login?error=inactive"
    }

    /**
     * #847 — a native verification fault is a server outage, not a logout: a browser navigating a
     * page gets the 503 envelope for every Accept, never a redirect to `/login`.
     */
    @Test
    fun `a recorded native verification fault is a 503 for every Accept and never redirects`() {
        listOf("text/html", "text/html,application/xhtml+xml", "application/json", null).forEach { accept ->
            listOf("/pipelines", "/", "/api/v1/pipelines", "/mcp").forEach { uri ->
                val request = MockHttpServletRequest("GET", uri)
                accept?.let { request.addHeader("Accept", it) }
                request.setAttribute(
                    AuthAttributes.AUTH_ERROR,
                    SecretVerificationUnavailableException(Argon2SecretHasher.MEMORY_ALLOCATION_ERROR, null),
                )
                val response = MockHttpServletResponse()
                entryPoint.commence(
                    request,
                    response,
                    org.springframework.security.authentication
                        .InsufficientAuthenticationException("unauthenticated"),
                )
                io.kotest.assertions.withClue("$uri Accept=$accept") {
                    response.status shouldBe 503
                    response.getHeader("Location") shouldBe null
                    response.contentAsString.contains(AuthErrorCodes.SECRET_VERIFICATION_UNAVAILABLE) shouldBe true
                }
            }
        }
    }

    @Test
    fun `an API client whose session was refused as deactivated gets the 401 envelope with the code`() {
        val request = MockHttpServletRequest("GET", "/api/v1/pipelines")
        request.addHeader("Accept", "application/json")
        request.setAttribute(AuthAttributes.AUTH_ERROR, PrincipalDeactivatedException(java.util.UUID.randomUUID()))
        val response = MockHttpServletResponse()
        entryPoint.commence(
            request,
            response,
            org.springframework.security.authentication
                .InsufficientAuthenticationException("unauthenticated"),
        )
        response.status shouldBe 401
        response.getHeader("Location") shouldBe null
        response.contentAsString shouldContain "\"auth.principal_deactivated\""
    }

    @Test
    fun `api paths NEVER redirect - even a browser-navigated API URL keeps the 401 JSON`() {
        val response = commence("/api/v1/pipelines", "text/html,application/xhtml+xml")
        response.status shouldBe 401
        response.getHeader("Location") shouldBe null
    }

    @Test
    fun `mcp never redirects`() {
        val response = commence("/mcp", "text/html")
        response.status shouldBe 401
    }

    @Test
    fun `a non-HTML client on a UI path keeps the 401 JSON envelope`() {
        val response = commence("/pipelines", "*/*")
        response.status shouldBe 401
        response.contentAsString shouldNotBe ""
    }

    /**
     * #1146 — an htmx request refused 401 outside the API and MCP keeps the envelope and gains
     * HX-Redirect (ui-screens §5.1, auth.md §8.2). "The envelope" is compared byte for byte with
     * the same request WITHOUT HX-Request (the answer every row gave before the change), under one
     * fixed correlation id so the two bodies can be equal. Nested so the T31 class stays a readable size.
     */
    @Nested
    inner class SessionEnded1146 {
        private val correlationId = "0b9b3c3e-1146-4c1d-8a5e-3a1f0c7d1146"

        private fun htmx(
            method: String,
            uri: String,
            accept: String? = "*/*",
            htmx: Boolean = true,
            recorded: AuthException? = null,
            headers: List<Pair<String, String>> = emptyList(),
        ): MockHttpServletResponse {
            val request = MockHttpServletRequest(method, uri)
            accept?.let { request.addHeader("Accept", it) }
            if (htmx) request.addHeader("HX-Request", "true")
            request.addHeader(AuthErrorWriter.CORRELATION_HEADER, correlationId)
            headers.forEach { (name, value) -> request.addHeader(name, value) }
            recorded?.let { request.setAttribute(AuthAttributes.AUTH_ERROR, it) }
            val response = MockHttpServletResponse()
            entryPoint.commence(
                request,
                response,
                org.springframework.security.authentication
                    .InsufficientAuthenticationException("unauthenticated"),
            )
            return response
        }

        /** Status, content type and body equal to [expected]'s — the envelope unchanged. */
        private fun MockHttpServletResponse.sameEnvelopeAs(expected: MockHttpServletResponse) {
            status shouldBe expected.status
            contentType shouldBe expected.contentType
            contentAsString shouldBe expected.contentAsString
            contentAsString shouldNotBe ""
        }

        @Test
        fun `1146 row 1 - an htmx page GET keeps the envelope and gains HX-Redirect to the expired notice`() {
            val response = htmx("GET", "/dashboard")
            response.sameEnvelopeAs(htmx("GET", "/dashboard", htmx = false))
            response.status shouldBe 401
            response.contentAsString shouldContain "\"auth.api_key.missing\""
            response.getHeader("HX-Redirect") shouldBe "/login?error=expired"
            response.getHeader("Location") shouldBe null
        }

        @Test
        fun `1146 row 2 - an htmx partial GET gains HX-Redirect to the expired notice`() {
            val response = htmx("GET", "/partials/datasources")
            response.sameEnvelopeAs(htmx("GET", "/partials/datasources", htmx = false))
            response.getHeader("HX-Redirect") shouldBe "/login?error=expired"
        }

        @Test
        fun `1146 row 3 - an htmx partial POST gains HX-Redirect to the expired notice`() {
            val response = htmx("POST", "/partials/datasources")
            response.sameEnvelopeAs(htmx("POST", "/partials/datasources", htmx = false))
            response.getHeader("HX-Redirect") shouldBe "/login?error=expired"
        }

        @Test
        fun `1146 row 4 - the api never carries HX-Redirect, even for an htmx request`() {
            val response = htmx("GET", "/api/v1/pipelines")
            response.sameEnvelopeAs(htmx("GET", "/api/v1/pipelines", htmx = false))
            response.status shouldBe 401
            response.getHeader("HX-Redirect") shouldBe null
            response.getHeader("Location") shouldBe null
        }

        @Test
        fun `1146 row 5 - mcp answers an htmx POST exactly as today, with no HX-Redirect`() {
            val response = htmx("POST", "/mcp")
            response.sameEnvelopeAs(htmx("POST", "/mcp", htmx = false))
            response.getHeader("HX-Redirect") shouldBe null
            response.getHeader("Location") shouldBe null
        }

        @Test
        fun `1146 row 6 - a recorded native verification fault keeps its 503 and never carries HX-Redirect`() {
            val fault = SecretVerificationUnavailableException(Argon2SecretHasher.MEMORY_ALLOCATION_ERROR, null)
            val response = htmx("GET", "/dashboard", recorded = fault)
            response.sameEnvelopeAs(htmx("GET", "/dashboard", htmx = false, recorded = fault))
            response.status shouldBe 503
            response.getHeader("HX-Redirect") shouldBe null
            response.getHeader("Location") shouldBe null
        }

        @Test
        fun `1146 row 7 - a recorded deactivation sends htmx to the inactive notice`() {
            val deactivated = PrincipalDeactivatedException(java.util.UUID.randomUUID())
            val response = htmx("GET", "/dashboard", recorded = deactivated)
            response.sameEnvelopeAs(htmx("GET", "/dashboard", htmx = false, recorded = deactivated))
            response.status shouldBe 401
            response.contentAsString shouldContain "\"auth.principal_deactivated\""
            response.getHeader("HX-Redirect") shouldBe "/login?error=inactive"
        }

        @Test
        fun `1146 row 8 - a poisoned Host never reaches HX-Redirect`() {
            val response = htmx("GET", "/dashboard", headers = listOf("Host" to "evil.example", "X-Forwarded-Host" to "evil.example"))
            val target = response.getHeader("HX-Redirect")
            target shouldBe "/login?error=expired"
            target!!.startsWith("/") shouldBe true
            target.contains("evil") shouldBe false
        }

        @Test
        fun `1146 row 9 - without HX-Request a curl-shaped partial GET is answered as today`() {
            val response = htmx("GET", "/partials/datasources", htmx = false)
            response.status shouldBe 401
            response.contentAsString shouldContain "\"auth.api_key.missing\""
            response.getHeader("HX-Redirect") shouldBe null
        }

        @Test
        fun `1146 row 10 - a plain page navigation is still a 302 to the bare login path`() {
            val response = htmx("GET", "/dashboard", accept = "text/html", htmx = false)
            response.status shouldBe 302
            response.getHeader("Location") shouldBe "/login"
            response.getHeader("HX-Redirect") shouldBe null
        }

        @Test
        fun `1146 row 11 - an htmx request that accepts html gets the envelope and HX-Redirect, never a 302`() {
            val response = htmx("GET", "/dashboard", accept = "text/html")
            response.sameEnvelopeAs(htmx("GET", "/dashboard", htmx = false))
            response.status shouldBe 401
            response.getHeader("Location") shouldBe null
            response.getHeader("HX-Redirect") shouldBe "/login?error=expired"
        }

        @Test
        fun `1146 row 13 - a recorded expired or invalid session keeps its own code and goes to the expired notice`() {
            listOf(SessionExpiredException() to AuthErrorCodes.SESSION_EXPIRED, SessionInvalidException() to AuthErrorCodes.SESSION_INVALID)
                .forEach { (refusal, code) ->
                    io.kotest.assertions.withClue(code) {
                        val response = htmx("GET", "/dashboard", recorded = refusal)
                        response.sameEnvelopeAs(htmx("GET", "/dashboard", htmx = false, recorded = refusal))
                        response.status shouldBe 401
                        response.contentAsString shouldContain "\"$code\""
                        response.getHeader("HX-Redirect") shouldBe "/login?error=expired"
                    }
                }
        }

        @Test
        fun `1146 row 14 - a recorded expired session on the api keeps its envelope with no HX-Redirect`() {
            val response = htmx("GET", "/api/v1/pipelines", recorded = SessionExpiredException())
            response.sameEnvelopeAs(htmx("GET", "/api/v1/pipelines", htmx = false, recorded = SessionExpiredException()))
            response.status shouldBe 401
            response.contentAsString shouldContain "\"${AuthErrorCodes.SESSION_EXPIRED}\""
            response.getHeader("HX-Redirect") shouldBe null
        }
    }
}

/**
 * T33 — the `Secure` cookie flag keyed off `datapipelines.auth.base-url`'s scheme, for all
 * three cookies this module mints. Fail-secure: no base-url keeps the flag.
 */
class SecureCookiesT33Test {
    @Test
    fun `an https base-url keeps dp_session Secure`() {
        val properties = AuthProperties(baseUrl = "https://dp.example.com")
        sessionCookie("jwt", properties).secure shouldBe true
    }

    @Test
    fun `no base-url keeps dp_session Secure - fail-secure default`() {
        sessionCookie("jwt", AuthProperties()).secure shouldBe true
    }

    @Test
    fun `an explicit http base-url drops Secure so local login works`() {
        val properties = AuthProperties(baseUrl = "http://localhost:8080")
        val cookie = sessionCookie("jwt", properties)
        cookie.secure shouldBe false
        cookie.getAttribute("SameSite") shouldBe "Lax"
    }

    @Test
    fun `the oauth2 authorization-request cookie follows the same rule in save and expire`() {
        val jwtService =
            JwtService(
                JwtProperties(
                    java.util.Base64
                        .getEncoder()
                        .encodeToString(ByteArray(32)),
                ),
                AuthProperties(),
            )
        val mapper =
            com.fasterxml.jackson.databind.json.JsonMapper
                .builder()
                .build()

        for (secure in listOf(true, false)) {
            val repository = CookieOAuth2AuthorizationRequestRepository(jwtService, mapper, secureCookies = secure)
            val saved = MockHttpServletResponse()
            repository.saveAuthorizationRequest(
                org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest
                    .authorizationCode()
                    .authorizationUri("https://idp.example.com/authorize")
                    .clientId("client")
                    .build(),
                MockHttpServletRequest(),
                saved,
            )
            saved.cookies.single().secure shouldBe secure

            val expired = MockHttpServletResponse()
            repository.expireForTest(expired)
            expired.cookies.single().secure shouldBe secure
        }
    }
}

/** Test reach into the private expire path — same cookie rule as save, asserted for both. */
private fun CookieOAuth2AuthorizationRequestRepository.expireForTest(response: HttpServletResponse) {
    val method = CookieOAuth2AuthorizationRequestRepository::class.java.getDeclaredMethod("expire", HttpServletResponse::class.java)
    method.isAccessible = true
    method.invoke(this, response)
}
