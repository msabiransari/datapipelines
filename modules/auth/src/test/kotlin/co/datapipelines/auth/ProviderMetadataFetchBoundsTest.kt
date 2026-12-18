package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #1293 round 5, row K6 (R5-D8): the one method that sends a request checks scheme and origin first, refuses redirects,
 * caps the body, and gives the whole exchange one deadline, against a local stub server with a 1 second timeout.
 */
class ProviderMetadataFetchBoundsTest {
    private val requests = AtomicInteger()
    private val release = CountDownLatch(1)
    private lateinit var server: HttpServer
    private lateinit var origin: String

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        origin = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { ex ->
            requests.incrementAndGet()
            when (ex.requestURI.path) {
                "/redirect" -> {
                    ex.responseHeaders.add("Location", "$origin/jwks")
                    ex.sendResponseHeaders(FOUND, -1)
                    ex.close()
                }

                "/large" -> {
                    ex.answer(ByteArray(CAP + 1) { ' '.code.toByte() })
                }

                "/stall" -> {
                    ex.sendResponseHeaders(OK, STALLED_LENGTH)
                    ex.responseBody.write("{\"keys\":".toByteArray())
                    ex.responseBody.flush()
                    release.await(STALL_SECONDS, TimeUnit.SECONDS)
                    ex.close()
                }

                else -> {
                    ex.answer(JWKS.toByteArray())
                }
            }
        }
        server.start()
    }

    @AfterEach
    fun stop() {
        release.countDown()
        server.stop(0)
    }

    private fun client(loopback: Boolean = true) =
        ProviderMetadataHttpClient(ObjectMapper(), timeoutSeconds = 1L, allowLoopbackHttp = loopback, maxJwksBytes = CAP)

    private fun failure(
        client: ProviderMetadataHttpClient,
        uri: String,
        origins: Set<String> = setOf(origin),
    ): String = shouldThrow<ProviderMetadataException> { client.fetchManagedJwks(uri, origins) }.reasonCode

    @Test
    fun `a 302 is refused`() {
        failure(client(), "$origin/redirect") shouldBe "redirect_refused"
    }

    @Test
    fun `a body one byte over the cap is refused`() {
        failure(client(), "$origin/large") shouldBe "response_too_large"
    }

    @Test
    fun `headers sent and the body stalled fails with the fetch failure code inside the deadline`() {
        val started = System.nanoTime()
        failure(client(), "$origin/stall") shouldBe "jwks_fetch_failed"
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan BOUND_MILLIS
    }

    @Test
    fun `an origin not in the allowlist is refused before any request`() {
        failure(client(), "$origin/jwks", setOf("https://other.example")) shouldBe "origin_not_allowlisted"
        requests.get() shouldBe 0
    }

    @Test
    fun `http to 127_0_0_1 without loopback http is refused before any request`() {
        failure(client(loopback = false), "$origin/jwks", setOf("https://other.example")) shouldBe "scheme_not_allowed"
        requests.get() shouldBe 0
    }

    @Test
    fun `http to the IPv6 loopback is refused even with loopback http`() {
        failure(client(), "http://[::1]:${server.address.port}/jwks", setOf(origin)) shouldBe "scheme_not_allowed"
        requests.get() shouldBe 0
    }

    @Test
    fun `http to 127_0_0_1 with loopback http and the origin listed is fetched`() {
        val fetched = client().fetchManagedJwks("$origin/jwks", setOf(origin))
        fetched.keys
            .single()
            .path("kid")
            .asText() shouldBe "k1"
        requests.get() shouldBe 1
    }

    private fun com.sun.net.httpserver.HttpExchange.answer(body: ByteArray) {
        sendResponseHeaders(OK, body.size.toLong())
        responseBody.use { it.write(body) }
    }

    private companion object {
        const val OK = 200
        const val FOUND = 302
        const val CAP = 256
        const val STALLED_LENGTH = 4096L
        const val STALL_SECONDS = 30L
        const val BOUND_MILLIS = 3000L
        const val JWKS = """{"keys":[{"kty":"EC","kid":"k1","crv":"P-256","x":"AA","y":"AA"}]}"""
    }
}
