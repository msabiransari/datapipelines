package co.datapipelines.auth.oauth

import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest

/**
 * Binds one Business sign-in attempt to the browser that started it (#1239). It is a cookie of its own, so that a System
 * sign-in in the same browser and a Business one never overwrite or answer for each other. Lax, because the provider
 * returns the browser with a top-level navigation.
 */
object BusinessAttemptCookie {
    const val NAME = "__Host-dp_business_attempt"
    private val LOCATOR = Regex("[A-Za-z0-9_-]{43}")

    /** The locator this browser presents, or null when it holds none or more than one. */
    fun read(request: HttpServletRequest): String? =
        request.cookies
            ?.filter { it.name == NAME }
            ?.singleOrNull()
            ?.value
            ?.takeIf(LOCATOR::matches)

    fun of(
        locator: String,
        ttlSeconds: Long,
    ): Cookie =
        Cookie(NAME, locator).apply {
            isHttpOnly = true
            secure = true
            path = "/"
            maxAge = Math.toIntExact(ttlSeconds)
            setAttribute("SameSite", "Lax")
        }
}
