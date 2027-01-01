package co.datapipelines.auth.oauth

import jakarta.servlet.http.Cookie
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The browser's half of a Business session, one cookie per client, so two applications never share a session (#1239 §A.2).
 * It carries only an opaque locator and proves nothing alone: every session request also needs the exact origin and its
 * bearer. Strict, because no other site ever has a reason to send it.
 */
object BusinessSessionCookie {
    private const val PREFIX = "__Host-dpa-"
    private val CLIENT = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val LOCATOR = Regex("[A-Za-z0-9_-]{43}")

    fun name(clientId: UUID): String = PREFIX + clientId

    /** The locators in a `Cookie` header, by client. A cookie sent twice proves nothing and is left out. */
    fun locators(cookieHeader: String?): Map<UUID, String> =
        cookieHeader
            .orEmpty()
            .split(';')
            .map(String::trim)
            .filter { it.startsWith(PREFIX) }
            .mapNotNull(::parsed)
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size == 1 }
            .mapValues { it.value.single() }

    /** It ends with the session's absolute deadline, which nothing extends. */
    fun of(
        clientId: UUID,
        locator: String,
        expiresAt: Instant,
        now: Instant,
    ): Cookie =
        Cookie(name(clientId), locator).apply {
            isHttpOnly = true
            secure = true
            path = "/"
            maxAge = Math.toIntExact(Duration.between(now, expiresAt).toSeconds().coerceAtLeast(0))
            setAttribute("SameSite", "Strict")
        }

    private fun parsed(cookie: String): Pair<UUID, String>? {
        val client = cookie.removePrefix(PREFIX).substringBefore('=', "")
        val locator = cookie.substringAfter('=', "")
        return if (CLIENT.matches(client) && LOCATOR.matches(locator)) UUID.fromString(client) to locator else null
    }
}
