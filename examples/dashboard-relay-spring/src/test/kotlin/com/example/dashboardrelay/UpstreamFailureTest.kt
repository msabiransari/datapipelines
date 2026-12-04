package com.example.dashboardrelay

import com.example.dashboardrelay.RelayUnderTest.Companion.config
import com.example.dashboardrelay.RelayUnderTest.Companion.parameters
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** R9 and R10: redirects, the connect, headers and answer limits, and the certificate. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UpstreamFailureTest {
    private val standIn = StandIn()
    private val relay = RelayUnderTest("http://127.0.0.1:${standIn.port}")
    private val hold = CountDownLatch(1)

    @AfterEach
    fun reset() {
        standIn.behavior = { _, x -> x.respond(200, StandIn.JSON, "{\"ok\":true}") }
        standIn.drain(0)
    }

    @AfterAll
    fun stop() {
        hold.countDown()
        relay.close()
        standIn.close()
    }

    @Test
    fun `R9 a redirect is 502 upstream_invalid and is never followed`() {
        for (status in listOf(301, 302, 303, 307, 308)) {
            standIn.behavior = { _, x -> x.respond(status, listOf("location" to "http://127.0.0.1:${standIn.port}/followed"), "") }
            val answer = Browser.get(relay.port, config())
            assertThat(answer.status).isEqualTo(502)
            assertThat(answer.code).isEqualTo("proxy.upstream_invalid")
            assertThat(answer.header("location")).isNull()
        }
        assertThat(standIn.drain().map { it.path }).doesNotContain("/followed")
    }

    @Test
    fun `R9 an upstream that cannot be reached is 502 upstream_unreachable`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        RelayUnderTest("http://127.0.0.1:$closedPort").use { down ->
            val answer = Browser.get(down.port, config())
            assertThat(answer.status).isEqualTo(502)
            assertThat(answer.code).isEqualTo("proxy.upstream_unreachable")
        }
    }

    @Test
    fun `R9 an upstream that sends no headers within the headers limit is 504`() {
        standIn.behavior = { _, _ -> hold.await(10, TimeUnit.SECONDS) }
        val start = System.nanoTime()
        val answer = Browser.get(relay.port, config())
        val ms = (System.nanoTime() - start) / 1_000_000
        assertThat(answer.status).isEqualTo(504)
        assertThat(answer.code).isEqualTo("proxy.upstream_timeout")
        assertThat(ms).isBetween(900L, 1_400L)
    }

    @Test
    fun `R10 a plain answer that is not whole within the answer limit is cut`() {
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.JSON)
            repeat(30) {
                x.chunk("{}")
                Thread.sleep(100)
            }
            x.end()
        }
        val start = System.nanoTime()
        val answer = Browser.post(relay.port, parameters())
        val ms = (System.nanoTime() - start) / 1_000_000
        assertThat(answer.status).isEqualTo(200)
        assertThat(answer.ended).isFalse()
        assertThat(ms).isBetween(1_400L, 2_200L)
    }

    @Test
    fun `R9 the certificate is verified, by the configured trust and for the right name`() {
        TestCertificates.requireOpenssl()
        val cases =
            listOf(
                TestCertificates.trusted to 200,
                TestCertificates.untrusted to 502,
                TestCertificates.otherName to 502,
            )
        for ((pair, expected) in cases) {
            StandIn(pair.serverContext()).use { tls ->
                val trust = if (pair === TestCertificates.otherName) pair.cert else TestCertificates.trusted.cert
                val settings = mapOf("relay.upstream-ca-file" to trust.toString())
                RelayUnderTest("https://127.0.0.1:${tls.port}", settings).use { secured ->
                    val answer = Browser.get(secured.port, config())
                    assertThat(answer.status).describedAs(pair.cert.fileName.toString()).isEqualTo(expected)
                    if (expected == 502) assertThat(answer.code).isEqualTo("proxy.upstream_unreachable")
                }
            }
        }
    }
}
