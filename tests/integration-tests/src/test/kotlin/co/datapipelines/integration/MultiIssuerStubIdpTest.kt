package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets

/**
 * [MultiIssuerStubIdp] on its own terms, a rig test with no application context, like [ThreadEndWaitTest]. The stub
 * serves every provider of several suites at once, so one client that is slow to send must not delay another.
 * The hold below only stages the slow request; the verdict is the second client's answer within its bound.
 */
internal class MultiIssuerStubIdpTest {
    @Test
    fun `a half-sent request does not delay another client's answer`() {
        MultiIssuerStubIdp().use { idp ->
            Socket("127.0.0.1", URI(idp.baseUrl).port).use { slow ->
                slow.getOutputStream().write(HALF_REQUEST_LINE.toByteArray(StandardCharsets.US_ASCII))
                slow.getOutputStream().flush()
                Thread.sleep(HOLD_MILLIS)
                val started = System.nanoTime()
                val statusLine = statusLineOf(idp.issuer("acme") + "/jwks")
                val elapsedMillis = (System.nanoTime() - started) / NANOS_PER_MILLI
                withClue("a second client is answered while the first is half-sent") { statusLine shouldBe "HTTP/1.1 200 OK" }
                withClue("and within two seconds") { elapsedMillis shouldBeLessThan ANSWER_LIMIT_MILLIS }
            }
        }
    }

    @Test
    fun `each request is on the record with its path, arrival and answer, and the record stays bounded`() {
        MultiIssuerStubIdp().use { idp ->
            statusLineOf(idp.issuer("acme") + "/jwks") shouldBe "HTTP/1.1 200 OK"
            statusLineOf(idp.issuer("acme") + "/unknown") shouldStartWith "HTTP/1.1 404"
            val taken = idp.recentRequests
            taken.map { it.path } shouldBe listOf("/acme/jwks", "/acme/unknown")
            taken.all { it.answeredAt != null } shouldBe true
            idp.describe() shouldContain "/acme/jwks"
            repeat(MultiIssuerStubIdp.RECORD_LIMIT) { statusLineOf(idp.issuer("acme") + "/jwks") }
            withClue("the record keeps only the last requests") { idp.recentRequests.size shouldBe MultiIssuerStubIdp.RECORD_LIMIT }
            idp.describe() shouldContain "requests=${2 + MultiIssuerStubIdp.RECORD_LIMIT} unanswered=0"
        }
    }

    /** The status line of a plain `GET` on [url], or a read timeout when nothing answers it. */
    private fun statusLineOf(url: String): String {
        val target = URI(url)
        return Socket("127.0.0.1", target.port).use { client ->
            client.soTimeout = READ_TIMEOUT_MILLIS
            val request = "GET ${target.path} HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
            client.getOutputStream().flush()
            checkNotNull(client.getInputStream().bufferedReader(StandardCharsets.US_ASCII).readLine()) { "no status line" }
        }
    }

    companion object {
        private const val HALF_REQUEST_LINE = "GET /slow/.well-known/openid-config"
        private const val HOLD_MILLIS = 300L
        private const val ANSWER_LIMIT_MILLIS = 2_000L
        private const val READ_TIMEOUT_MILLIS = 5_000
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
