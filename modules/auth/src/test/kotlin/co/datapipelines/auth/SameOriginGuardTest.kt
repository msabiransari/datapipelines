package co.datapipelines.auth

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.mock.web.MockHttpServletRequest

/**
 * Unit tests for [SameOriginGuard] (#1237, dp-auth-spec §4): verifies `Sec-Fetch-Site`, `Origin`,
 * `Referer`, `null` origin, and `datapipelines.auth.base-url` origin matching, and the trusted-proxy
 * rule for a TLS-terminating edge with no `base-url` (#1237 r2, C1).
 */
class SameOriginGuardTest {
    private val guard = SameOriginGuard(AuthProperties(baseUrl = "https://app.example.com"), ClientAddressResolver(emptyList()))

    /** No `base-url`; the edge at 10.0.0.2 is declared in `trusted-proxies`. */
    private val edgeGuard = SameOriginGuard(AuthProperties(), ClientAddressResolver(listOf(EDGE_CIDR)))

    // raw-list-appender: synchronous — the guard runs on the test thread; no executor
    private val appender = ListAppender<ILoggingEvent>()
    private lateinit var logger: Logger

    @BeforeEach
    fun attachAppender() {
        logger = LoggerFactory.getLogger(SameOriginGuard::class.java) as Logger
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun detachAppender() {
        logger.detachAppender(appender)
    }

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
    fun `rejects Origin carrying URL components or blank value as invalid_origin (#1237 r9 C3)`() {
        val invalidOrigins =
            listOf(
                "http://localhost:8080/path",
                "http://localhost:8080/",
                "http://localhost:8080?x=1",
                "http://localhost:8080#frag",
                "http://user@localhost:8080",
                "",
                "   ",
                "null",
                "ftp://localhost:8080",
            )
        invalidOrigins.forEach { bad ->
            val req = request("http", "localhost", 8080).apply { addHeader("Origin", bad) }
            shouldThrow<CsrfInvalidException> { guard.requireSameOrigin(req) }.details["reason"] shouldBe "invalid_origin"
        }
    }

    @Test
    fun `admits valid Origin with or without port and uppercase scheme or host (#1237 r9 C3)`() {
        val upperWithPort = request("http", "localhost", 8080).apply { addHeader("Origin", "HTTP://LOCALHOST:8080") }
        guard.requireSameOrigin(upperWithPort)

        val upperNoPort = request("http", "127.0.0.1", 8080).apply { addHeader("Origin", "HTTPS://APP.EXAMPLE.COM") }
        guard.requireSameOrigin(upperNoPort)
    }

    @Test
    fun `rejects blank Referer alone as invalid_referer and admits absent headers (#1237 r9 C3)`() {
        listOf("", "   ", "not a uri ://").forEach { bad ->
            val req = request("http", "localhost", 8080).apply { addHeader("Referer", bad) }
            shouldThrow<CsrfInvalidException> { guard.requireSameOrigin(req) }.details["reason"] shouldBe "invalid_referer"
        }

        guard.requireSameOrigin(request("http", "localhost", 8080))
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

    @Test
    fun `trusted edge peer - https Origin of the request's own portless host is admitted over http`() {
        val req = edgeRequest(EDGE_PEER, port = 80).apply { addHeader("Origin", "https://dp.example.com") }
        edgeGuard.requireSameOrigin(req)
    }

    @Test
    fun `trusted edge peer - https Origin with the same non-default port is admitted`() {
        val req = edgeRequest(EDGE_PEER, port = 8443).apply { addHeader("Origin", "https://dp.example.com:8443") }
        edgeGuard.requireSameOrigin(req)

        val otherPort = edgeRequest(EDGE_PEER, port = 8443).apply { addHeader("Origin", "https://dp.example.com") }
        shouldThrow<CsrfInvalidException> { edgeGuard.requireSameOrigin(otherPort) }.details["reason"] shouldBe "origin_mismatch"
    }

    @Test
    fun `trusted edge peer - same-host https Referer with no Origin is admitted`() {
        val req = edgeRequest(EDGE_PEER, port = 80).apply { addHeader("Referer", "https://dp.example.com/auth/mfa/challenge") }
        edgeGuard.requireSameOrigin(req)
    }

    @Test
    fun `trusted edge peer - https Origin of a foreign host is refused`() {
        val req = edgeRequest(EDGE_PEER, port = 80).apply { addHeader("Origin", "https://evil.example.net") }
        shouldThrow<CsrfInvalidException> { edgeGuard.requireSameOrigin(req) }.details["reason"] shouldBe "origin_mismatch"
    }

    @Test
    fun `untrusted peer - https Origin of the request's own host is refused`() {
        val req = edgeRequest("203.0.113.9", port = 80).apply { addHeader("Origin", "https://dp.example.com") }
        shouldThrow<CsrfInvalidException> { edgeGuard.requireSameOrigin(req) }.details["reason"] shouldBe "origin_mismatch"
    }

    @Test
    fun `empty trusted-proxies - https Origin of the request's own host is refused`() {
        val noProxies = SameOriginGuard(AuthProperties(), ClientAddressResolver(emptyList()))
        val req = edgeRequest(EDGE_PEER, port = 80).apply { addHeader("Origin", "https://dp.example.com") }
        shouldThrow<CsrfInvalidException> { noProxies.requireSameOrigin(req) }.details["reason"] shouldBe "origin_mismatch"
    }

    @Test
    fun `trusted edge peer - Sec-Fetch-Site other than same-origin is still refused`() {
        listOf("cross-site", "same-site").forEach { fetchSite ->
            val req = edgeRequest(EDGE_PEER, port = 80, fetchSite = fetchSite).apply { addHeader("Origin", "https://dp.example.com") }
            shouldThrow<CsrfInvalidException> { edgeGuard.requireSameOrigin(req) }.details["reason"] shouldBe "cross_site"
        }
    }

    @Test
    fun `a forwarded header does not make an untrusted peer's https origin same-origin`() {
        val req =
            edgeRequest("203.0.113.9", port = 80).apply {
                addHeader("Origin", "https://dp.example.com")
                addHeader("X-Forwarded-For", EDGE_PEER)
                addHeader("X-Forwarded-Proto", "https")
                addHeader("X-Forwarded-Host", "dp.example.com")
            }
        shouldThrow<CsrfInvalidException> { edgeGuard.requireSameOrigin(req) }.details["reason"] shouldBe "origin_mismatch"
    }

    @Test
    fun `each refusal is logged once with reason, method, path and client, never the Origin value`() {
        val req = edgeRequest(EDGE_PEER, port = 80).apply { addHeader("Origin", "https://evil.example.net") }
        shouldThrow<CsrfInvalidException> { edgeGuard.requireSameOrigin(req) }

        appender.list shouldHaveSize 1
        val line = appender.list.single().formattedMessage
        line shouldContain "CSRF rejected reason=origin_mismatch method=POST path=/auth/mfa/challenge client=$EDGE_PEER"
        line shouldNotContain "evil.example.net"
    }

    @Test
    fun `an admitted request logs nothing`() {
        val req = edgeRequest(EDGE_PEER, port = 80).apply { addHeader("Origin", "https://dp.example.com") }
        edgeGuard.requireSameOrigin(req)
        appender.list shouldHaveSize 0
    }

    private fun edgeRequest(
        peer: String,
        port: Int,
        fetchSite: String = "same-origin",
    ): MockHttpServletRequest =
        request("http", "dp.example.com", port).apply {
            addHeader("Sec-Fetch-Site", fetchSite)
            remoteAddr = peer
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

    private companion object {
        const val EDGE_CIDR = "10.0.0.0/24"
        const val EDGE_PEER = "10.0.0.2"
    }
}
