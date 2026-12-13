package co.datapipelines.integration

import io.restassured.response.Response

/**
 * One `Set-Cookie` header, parsed: the value and every attribute by lower-cased name (a flag such
 * as `HttpOnly` maps to an empty string). Never printed whole, so a token cannot reach a log.
 */
class SetCookie(
    val name: String,
    val value: String,
    val attributes: Map<String, String>,
) {
    override fun toString(): String = "SetCookie(name=$name, attributes=${attributes.keys})"

    companion object {
        fun parse(header: String): SetCookie {
            val parts = header.split(';').map { it.trim() }.filter { it.isNotEmpty() }
            val (name, value) = parts.first().split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            val attributes =
                parts.drop(1).associate { part ->
                    val pair = part.split('=', limit = 2)
                    pair[0].trim().lowercase() to pair.getOrElse(1) { "" }.trim()
                }
            return SetCookie(name, value, attributes)
        }

        /** The last `Set-Cookie` header [response] sends for [name], or null. */
        fun find(
            response: Response,
            name: String,
        ): SetCookie? =
            response.headers
                .getValues("Set-Cookie")
                .map(::parse)
                .lastOrNull { it.name == name }
    }
}

/**
 * A small test cookie jar with its own clock (#1237 r8 D12): it keeps each cookie's `Max-Age` and
 * stops presenting a cookie once its clock passes the cookie's deadline, as a browser does. A
 * `Max-Age` of zero or less removes the cookie. The clock moves only by [advance].
 */
class CookieJar {
    private data class Entry(
        val cookie: SetCookie,
        val expiresAt: Long?,
    )

    private var clock = 0L
    private val entries = linkedMapOf<String, Entry>()

    fun advance(seconds: Long) {
        clock += seconds
    }

    fun absorb(response: Response) {
        response.headers.getValues("Set-Cookie").map(SetCookie::parse).forEach { cookie ->
            val maxAge = cookie.attributes["max-age"]?.toLongOrNull()
            if (maxAge != null && maxAge <= 0) {
                entries.remove(cookie.name)
            } else {
                entries[cookie.name] = Entry(cookie, maxAge?.let { clock + it })
            }
        }
    }

    /** The cookie the jar last stored under [name], live or not. */
    fun setCookie(name: String): SetCookie? = entries[name]?.cookie

    /** What the jar would send now: every cookie whose deadline its clock has not reached. */
    fun present(): Map<String, String> =
        entries.filterValues { it.expiresAt == null || clock < it.expiresAt }.mapValues { it.value.cookie.value }
}
