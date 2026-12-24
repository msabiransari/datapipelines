package co.datapipelines.auth

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

/**
 * The `dp_csrf` cookie after Security 7 moved Secure and Max-Age to the cookie customizer
 * (#834): a minted token keeps the session's lifetime (#202) and the stated Secure flag (T33),
 * and a cleared token still expires the cookie at once instead of inheriting that lifetime.
 *
 * On a Servlet 6 container the repository hands the container a [Cookie] whose `SameSite`
 * is a cookie attribute, so that attribute is what is asserted here; the mock response's
 * own header rendering omits it. `AuthHttpBoundaryTest` reads the real server's header.
 */
class CsrfCookieRepositoryTest {
    private val ttlSeconds = 8 * 3600

    private fun saved(
        repository: CsrfCookieRepository,
        clear: Boolean,
    ): Cookie {
        val request = MockHttpServletRequest()
        val response = MockHttpServletResponse()
        val token = if (clear) null else repository.generateToken(request)
        repository.saveToken(token, request, response)
        return response.getCookie(SecurityConfig.CSRF_COOKIE).shouldNotBeNull()
    }

    @Test
    fun `a minted token lives as long as the session, readable by the page, SameSite=Lax`() {
        for (secure in listOf(true, false)) {
            val cookie = saved(CsrfCookieRepository(secure = secure, maxAgeSeconds = ttlSeconds), clear = false)

            cookie.value.shouldNotBeBlank()
            cookie.maxAge shouldBe ttlSeconds
            cookie.secure shouldBe secure
            cookie.isHttpOnly shouldBe false
            cookie.path shouldBe "/"
            cookie.getAttribute("SameSite") shouldBe "Lax"
        }
    }

    @Test
    fun `a cleared token expires the cookie at once instead of inheriting the session lifetime`() {
        for (secure in listOf(true, false)) {
            val cookie = saved(CsrfCookieRepository(secure = secure, maxAgeSeconds = ttlSeconds), clear = true)

            cookie.value shouldBe ""
            cookie.maxAge shouldBe 0
            cookie.secure shouldBe secure
            cookie.getAttribute("SameSite") shouldBe "Lax"
        }
    }

    @Test
    fun `the token is read back from the cookie and the header name is the SPA's`() {
        val repository = CsrfCookieRepository(secure = true, maxAgeSeconds = ttlSeconds)
        val cookie = saved(repository, clear = false)
        val next = MockHttpServletRequest().apply { setCookies(cookie) }

        val loaded = repository.loadToken(next).shouldNotBeNull()

        loaded.token shouldBe cookie.value
        loaded.headerName shouldBe SecurityConfig.CSRF_HEADER
    }
}
