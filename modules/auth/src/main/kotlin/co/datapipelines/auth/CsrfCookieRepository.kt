package co.datapipelines.auth

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.ResponseCookie
import org.springframework.security.web.csrf.CookieCsrfTokenRepository
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.security.web.csrf.CsrfTokenRepository

/**
 * The `dp_csrf` double-submit cookie (auth.md §8.4): JS-readable, `SameSite=Lax`, `Secure`
 * per [secure] (T33) and, while it carries a token, alive for [maxAgeSeconds] — as long as
 * the `dp_session` cookie it guards (#202).
 *
 * Spring Security 7 removed the repository's Secure and Max-Age setters; both now come from
 * the cookie customizer, which runs AFTER the repository has set its own Max-Age. A cleared
 * token (`saveToken(null)`) must still expire the cookie with `Max-Age=0`, so it is written
 * by a second repository whose customizer leaves Max-Age alone. Every other call goes to the
 * first one; both read and write the same cookie and header names (#834).
 */
internal class CsrfCookieRepository(
    secure: Boolean,
    maxAgeSeconds: Int,
) : CsrfTokenRepository {
    private val live = cookieRepository { it.secure(secure).maxAge(maxAgeSeconds.toLong()) }
    private val clearing = cookieRepository { it.secure(secure) }

    override fun generateToken(request: HttpServletRequest): CsrfToken = live.generateToken(request)

    override fun saveToken(
        token: CsrfToken?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = (if (token == null) clearing else live).saveToken(token, request, response)

    override fun loadToken(request: HttpServletRequest): CsrfToken? = live.loadToken(request)

    private fun cookieRepository(cookie: (ResponseCookie.ResponseCookieBuilder) -> Unit): CookieCsrfTokenRepository =
        CookieCsrfTokenRepository.withHttpOnlyFalse().apply {
            setCookieName(SecurityConfig.CSRF_COOKIE)
            setHeaderName(SecurityConfig.CSRF_HEADER)
            setCookieCustomizer { builder ->
                cookie(builder)
                builder.sameSite("Lax")
            }
        }
}
