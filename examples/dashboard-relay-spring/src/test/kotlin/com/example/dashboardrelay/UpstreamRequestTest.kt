package com.example.dashboardrelay

import com.example.dashboardrelay.RelayUnderTest.Companion.KEY
import com.example.dashboardrelay.RelayUnderTest.Companion.config
import com.example.dashboardrelay.RelayUnderTest.Companion.parameters
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.random.Random

/** R7 and R8: the upstream request carries exactly the contract's headers, and the body byte for byte. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UpstreamRequestTest {
    private val standIn = StandIn()
    private val relay = RelayUnderTest("http://127.0.0.1:${standIn.port}")
    private val small = RelayUnderTest("http://127.0.0.1:${standIn.port}", mapOf("relay.max-body-bytes" to "1000"))

    /** Each test sees only its own requests at the stand-in. */
    @BeforeEach
    fun forgetEarlierRequests() {
        standIn.drain(0)
    }

    @AfterAll
    fun stop() {
        relay.close()
        small.close()
        standIn.close()
    }

    /** What a browser sends that must stay at the relay: cookies, origins, forged contract headers, proxies' headers. */
    private val noise =
        listOf(
            "cookie" to "session=abc",
            "origin" to "https://page.example",
            "referer" to "https://page.example/report",
            "user-agent" to "Mozilla/5.0",
            "dp-api-key" to "forged",
            "dp-correlation-id" to "forged",
            "dp-end-user-id" to "forged",
            "x-forwarded-for" to "203.0.113.9",
            "authorization" to "Bearer forged",
            "accept-encoding" to "gzip, br",
            "accept-language" to "en",
        )

    @Test
    fun `R7 a POST carries exactly the key, Accept, Content-Type, identity encoding, a fresh correlation id and the end user's id`() {
        standIn.drain(0)
        val headers = Browser.SIGNED_IN + noise + ("accept" to "text/event-stream") + ("content-type" to "application/json")
        Browser.post(relay.port, visualizations(), "{}", headers)
        val seen = requireNotNull(standIn.next())
        val contract = seen.headerNames.filterNot { it in FRAMING }
        assertThat(contract)
            .containsExactlyInAnyOrder("dp-api-key", "accept", "content-type", "accept-encoding", "dp-correlation-id", "dp-end-user-id")
        // #1124: the sign-in's person, never the forged `dp-end-user-id` the browser sent.
        assertThat(seen.header("dp-end-user-id")).isEqualTo("person-1")
        assertThat(seen.header("dp-api-key")).isEqualTo(KEY)
        assertThat(seen.header("accept")).isEqualTo("text/event-stream")
        assertThat(seen.header("content-type")).isEqualTo("application/json")
        assertThat(seen.header("accept-encoding")).isEqualTo("identity")
        assertThat(seen.header("dp-correlation-id")).matches(V4.toPattern())
    }

    @Test
    fun `R7 a GET carries no Content-Type, and no Accept when the browser sent none`() {
        standIn.drain(0)
        Browser.get(relay.port, config(), Browser.SIGNED_IN + ("content-type" to "application/json"))
        val seen = requireNotNull(standIn.next())
        assertThat(seen.headerNames.filterNot { it in FRAMING })
            .containsExactlyInAnyOrder("dp-api-key", "accept-encoding", "dp-correlation-id", "dp-end-user-id")
    }

    @Test
    fun `1124 all four routes carry the end user's id from the sign-in only - never the browser's header or body`() {
        standIn.drain(0)
        val forged = listOf("x-example-user" to "person-7", "dp-end-user-id" to "attacker")
        val json = forged + ("content-type" to "application/json")
        val body = "{\"selections\":{\"end_user_id\":\"attacker\"},\"end_user_id\":\"attacker\"}"
        Browser.get(relay.port, config(), forged)
        Browser.post(relay.port, parameters(), body, json)
        Browser.post(relay.port, visualizations(), body, json)
        Browser.post(relay.port, RelayUnderTest.abort(), body, json)
        val seen = standIn.drain(100)
        assertThat(seen).hasSize(4)
        assertThat(seen.map { it.header("dp-end-user-id") }).containsOnly("person-7")
    }

    @Test
    fun `1124 with no sign-in (the none mode) no end user's id is sent`() {
        RelayUnderTest("http://127.0.0.1:${standIn.port}", mapOf("relay.sign-in" to "none")).use { open ->
            standIn.drain(0)
            Browser.get(open.port, config(), listOf("dp-end-user-id" to "attacker"))
            val seen = requireNotNull(standIn.next())
            assertThat(seen.header("dp-end-user-id")).isNull()
        }
    }

    @Test
    fun `R7 every request gets its own correlation id`() {
        standIn.drain(0)
        repeat(5) { Browser.get(relay.port, config()) }
        val ids = standIn.drain(100).map { it.header("dp-correlation-id") }
        assertThat(ids).hasSize(5).doesNotHaveDuplicates().allMatch { it != null && V4.matches(it) }
    }

    @Test
    fun `R8 the body passes byte for byte at the limit, sized and chunked`() {
        standIn.drain(0)
        val body = Random(7).nextBytes(RelayContract.MAX_BODY_BYTES)
        for (chunked in listOf(false, true)) {
            val headers = Browser.SIGNED_IN + ("content-type" to "application/json; charset=utf-8")
            val answer = Browser(relay.port).use { it.send("POST", parameters(), headers, body, chunkedBody = chunked).answer() }
            assertThat(answer.status).isEqualTo(200)
            val seen = requireNotNull(standIn.next())
            assertThat(seen.body).isEqualTo(body)
            assertThat(seen.header("content-type")).isEqualTo("application/json; charset=utf-8")
        }
    }

    @Test
    fun `R8 a body above the limit is 413 before any upstream call, sized and chunked`() {
        standIn.drain(0)
        val body = ByteArray(RelayContract.MAX_BODY_BYTES + 1) { 'a'.code.toByte() }
        for (chunked in listOf(false, true)) {
            val answer = Browser(relay.port).use { it.send("POST", parameters(), Browser.SIGNED_IN, body, chunkedBody = chunked).answer() }
            assertThat(answer.status).isEqualTo(413)
            assertThat(answer.code).isEqualTo("proxy.body_too_large")
        }
        assertThat(standIn.drain()).isEmpty()
    }

    @Test
    fun `R8 a lower configured limit is the limit`() {
        standIn.drain(0)
        assertThat(Browser.post(small.port, parameters(), "x".repeat(1000)).status).isEqualTo(200)
        assertThat(Browser.post(small.port, parameters(), "x".repeat(1001)).status).isEqualTo(413)
        assertThat(standIn.drain(100)).hasSize(1)
    }

    @Test
    fun `R8 a refused stream body gives its stream place back`() {
        val one = RelayUnderTest("http://127.0.0.1:${standIn.port}", mapOf("relay.max-streams" to "1", "relay.max-body-bytes" to "10"))
        one.use {
            repeat(3) { assertThat(Browser.post(one.port, visualizations(), "x".repeat(11)).status).isEqualTo(413) }
            assertThat(Browser.post(one.port, visualizations(), "{}").status).isEqualTo(200)
        }
    }

    private companion object {
        /** What HTTP itself puts on the wire, which R7 lists apart from the contract's headers. */
        val FRAMING = setOf("host", "connection", "content-length", "transfer-encoding")
        val V4 = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
    }
}
