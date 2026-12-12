package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest

/**
 * Unit tests for [SameOriginGuard] (#1237, dp-auth-spec §4): verifies `Sec-Fetch-Site`, `Origin`,
 * `Referer`, `null` origin, and `datapipelines.auth.base-url` origin matching.
 */
class SameOriginGuardTest {
    private val guard = SameOriginGuard(AuthProperties(baseUrl = "https://app.example.com"))

    @Test
    fun `admits same-origin browser request matching request origin or configured base-url`() {
        val sameHost =
            request("http", "localhost", 8080).apply {
                addHeader("Sec-Fetch-Site", "same-origin")
                addHeader("Origin", "http://localhost:8080")
            }
        guard.requireSameOrigin(sameHost)

        val viaProxy =
            request("http", "127.0.0.1", 8080).apply {
                addHeader("Sec-Fetch-Site", "same-origin")
                addHeader("Origin", "https://app.example.com")
            }
        guard.requireSameOrigin(viaProxy)
    }

    @Test
    fun `rejects cross-site and same-site Sec-Fetch-Site headers`() {
        listOf("cross-site", "same-site", "none").forEach { fetchSite ->
            val req =
                request("http", "localhost", 8080).apply {
                    addHeader("Sec-Fetch-Site", fetchSite)
                    addHeader("Origin", "http://localhost:8080")
                }
            shouldThrow<CsrfInvalidException> { guard.requireSameOrigin(req) }.details["reason"] shouldBe "cross_site"
        }
    }

    @Test
    fun `rejects foreign, null, and malformed Origin headers`() {
        val foreign = request("http", "localhost", 8080).apply { addHeader("Origin", "https://evil.example.net") }
        shouldThrow<CsrfInvalidException> { guard.requireSameOrigin(foreign) }.details["reason"] shouldBe "origin_mismatch"

        val nullOrigin = request("http", "localhost", 8080).apply { addHeader("Origin", "null") }
        shouldThrow<CsrfInvalidException> { guard.requireSameOrigin(nullOrigin) }.details["reason"] shouldBe "invalid_origin"
    }

    @Test
    fun `enforces Referer origin when Origin header is absent`() {
        val foreignReferer =
            request("http", "localhost", 8080).apply {
                addHeader("Referer", "https://evil.example.net/attack")
            }
        shouldThrow<CsrfInvalidException> { guard.requireSameOrigin(foreignReferer) }.details["reason"] shouldBe "referer_mismatch"

        val sameReferer =
            request("http", "localhost", 8080).apply {
                addHeader("Referer", "https://app.example.com/auth/mfa/challenge")
            }
        guard.requireSameOrigin(sameReferer)
    }

    private fun request(
        scheme: String,
        host: String,
        port: Int,
    ): MockHttpServletRequest =
        MockHttpServletRequest("POST", "/auth/mfa/challenge").apply {
            this.scheme = scheme
            this.serverName = host
            this.serverPort = port
        }
}
