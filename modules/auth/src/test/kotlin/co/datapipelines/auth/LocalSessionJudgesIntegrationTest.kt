package co.datapipelines.auth

import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import java.util.UUID

/**
 * #1417, row R7 for the request filter and the bounce filter: the same provider session without MFA, judged with MFA not
 * required and required, on PostgreSQL. The bounce filter runs alone with an empty security context, so its own reading of
 * the cookie decides.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocalSessionJudgesIntegrationTest {
    private val fx = ProviderPinFixture("local_session_judges", mode = ManagementMfaMode.NOT_REQUIRED)

    @AfterAll
    fun close() = fx.close()

    private val ends =
        mapOf<String, Pair<(User) -> Unit, String>>(
            "account deactivated" to ({ member: User -> fx.deactivateAccountOf(member) } to "auth.principal_deactivated"),
            "directory identity disabled" to ({ member: User -> fx.disableDirectoryIdentity(member) } to "auth.session.invalid"),
            "binding reset" to
                ({ member: User -> check(fx.userService.resetIdentity(member.id, UUID.randomUUID())) } to "auth.session.invalid"),
        )

    @Test
    fun `the request filter admits a session without MFA only while MFA is not required`() {
        val session = localSession().second

        filterAnswer(session, ManagementMfaMode.NOT_REQUIRED).first.shouldBeNull()
        val (code, cookie) = filterAnswer(session, ManagementMfaMode.REQUIRED)
        code shouldBe "auth.mfa_required"
        cookie.shouldNotBeNull().maxAge shouldBe 0
    }

    @Test
    fun `the request filter refuses the session after its account, directory identity or binding ends`() {
        ends.forEach { (label, end) ->
            withClue(label) {
                val (member, session) = localSession()
                end.first(member)

                filterAnswer(session, ManagementMfaMode.NOT_REQUIRED).first shouldBe end.second
            }
        }
    }

    @Test
    fun `the bounce filter bounces a session without MFA only while MFA is not required`() {
        val session = localSession().second

        bounces(session, ManagementMfaMode.NOT_REQUIRED) shouldBe true
        bounces(session, ManagementMfaMode.REQUIRED) shouldBe false
    }

    @Test
    fun `the bounce filter lets the login proceed after the account, directory identity or binding ends`() {
        ends.forEach { (label, end) ->
            withClue(label) {
                val (member, session) = localSession()
                end.first(member)

                bounces(session, ManagementMfaMode.NOT_REQUIRED) shouldBe false
            }
        }
    }

    @Test
    fun `control - a session with a verified factor is judged alike in both modes`() {
        val session = fx.session(fx.localMember(), LoginMethod.PWD)

        ManagementMfaMode.entries.forEach { mode ->
            withClue(mode) {
                filterAnswer(session, mode).first.shouldBeNull()
                bounces(session, mode) shouldBe true
            }
        }
    }

    /** A provider member and the session the real callback issued. */
    private fun localSession(): Pair<User, String> {
        val p = fx.provider()
        val member = fx.member(p)
        return member to
            fx
                .callbackFor(p, member)
                .getCookie(OidcSuccessHandler.SESSION_COOKIE)
                .shouldNotBeNull()
                .value
    }

    private fun repository(mode: ManagementMfaMode) = MfaRepository(NamedParameterJdbcTemplate(fx.pool), mode)

    /** The refusal's code, null when the filter set a principal, and the session cookie it answered with. */
    private fun filterAnswer(
        session: String,
        mode: ManagementMfaMode,
    ): Pair<String?, Cookie?> {
        val filter =
            JwtAuthenticationFilter(
                fx.jwt,
                repository(mode),
                AuthProperties(),
                ClientAddressResolver(emptyList()),
                providerRepository = fx.providers,
                sharedLoginDirectory = SharedPostgres.testDirectoryPort(fx.pool),
            )
        val request = request("/api/v1/whoami", session)
        val response = MockHttpServletResponse()
        val principal = principalAfter(filter, request, response)
        val error = request.getAttribute(AuthAttributes.AUTH_ERROR) as? AuthException
        (principal == null) shouldBe (error != null)
        return error?.code to response.getCookie(OidcSuccessHandler.SESSION_COOKIE)
    }

    private fun bounces(
        session: String,
        mode: ManagementMfaMode,
    ): Boolean {
        val directory = SharedPostgres.testDirectoryPort(fx.pool)
        val filter = OidcSignedInBounceFilter(fx.jwt, repository(mode), AuthProperties(), directory)
        val response = MockHttpServletResponse()
        principalAfter(filter, request("/oauth2/authorization/google", session), response).shouldBeNull()
        return response.status == HTTP_FOUND && response.getHeader("Location") == "/dashboard"
    }

    private fun principalAfter(
        filter: OncePerRequestFilter,
        request: MockHttpServletRequest,
        response: MockHttpServletResponse,
    ): AuthenticatedPrincipal? {
        SecurityContextHolder.clearContext()
        return try {
            filter.doFilter(request, response, MockFilterChain())
            SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    private fun request(
        path: String,
        session: String,
    ) = MockHttpServletRequest("GET", path).apply { setCookies(Cookie(OidcSuccessHandler.SESSION_COOKIE, session)) }

    private companion object {
        const val HTTP_FOUND = 302
    }
}
