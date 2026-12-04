package com.example.dashboardrelay

import com.example.dashboardrelay.RelayUnderTest.Companion.config
import com.example.dashboardrelay.RelayUnderTest.Companion.parameters
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The end user's id, fixture-owned (#1124; the owner's amendment to #1121): the checking tool sends no identity stimulus
 * to a configured relay, so THIS class holds the example to it. Two KNOWN people — in this example the sign-in record is
 * the `X-Example-User` header and `endUserIdFor` returns that record — and each upstream request is compared with its
 * own person's expected id, never with "differs from the other".
 *
 * - F1 two people, each on all four routes: eight upstream requests, each with its own person's id.
 * - F2 their calls interleaved: one person's stream open and one person's body still arriving while the other calls.
 * - F3 every F1 request also carrying the browser's `DP-End-User-Id` and `end_user_id` in the body.
 * - F4 nobody signed in while sign-in is required: 401 `proxy.unauthenticated` and nothing upstream.
 * - F5, the log, is `LogAndKeyTest`'s; the `none` mode is `UpstreamRequestTest`'s.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EndUserIdentityTest {
    private val standIn = StandIn()
    private val relay = RelayUnderTest("http://127.0.0.1:${standIn.port}")

    /** Each test sees only its own requests at the stand-in, answered at once. */
    @BeforeEach
    fun forgetEarlierRequests() {
        standIn.behavior = { _, exchange -> exchange.respond(StandIn.OK, JSON, "{\"ok\":true}") }
        standIn.drain(0)
    }

    @AfterAll
    fun stop() {
        relay.close()
        standIn.close()
    }

    @Test
    fun `F1 two known people on all four routes - eight upstream requests, each with its own person's id`() {
        assertThat(fourRoutes(PERSON_A)).containsExactly(OK, OK, OK, OK)
        assertThat(fourRoutes(PERSON_B)).containsExactly(OK, OK, OK, OK)
        assertEndUsers(upstream(EIGHT), List(FOUR) { PERSON_A } + List(FOUR) { PERSON_B })
    }

    @Test
    fun `F2 interleaved - one person's stream open and body arriving while the other calls, never the other's id`() {
        val release = CountDownLatch(1)
        val heldOne = AtomicBoolean(false)
        standIn.behavior = { seen, exchange ->
            if (seen.path.endsWith("/visualizations") && heldOne.compareAndSet(false, true)) {
                exchange.startChunked(StandIn.OK, listOf("content-type" to "text/event-stream"))
                exchange.chunk(": open\n\n")
                release.await(WAIT_SECONDS, TimeUnit.SECONDS)
                exchange.end()
            } else {
                exchange.respond(StandIn.OK, JSON, "{\"ok\":true}")
            }
        }
        Browser(relay.port).use { stream ->
            // A's stream: open at the stand-in, its answer still flowing.
            assertThat(stream.send("POST", visualizations(), signedIn(PERSON_A), BODY.toByteArray()).head().first).isEqualTo(OK)
            HeldBody(relay.port, parameters(), signedIn(PERSON_A), BODY.toByteArray()).use { pending ->
                // A's parameters call: signed in and admitted, its body declared and not yet sent.
                Thread.sleep(ADMIT_MS)
                assertThat(fourRoutes(PERSON_B)).containsExactly(OK, OK, OK, OK)
                assertThat(pending.finish()).isEqualTo(OK)
            }
            assertThat(Browser.get(relay.port, config(), signedIn(PERSON_A)).status).isEqualTo(OK)
            assertThat(Browser.post(relay.port, RelayUnderTest.abort(), BODY, signedIn(PERSON_A)).status).isEqualTo(OK)
            release.countDown()
            // The head was read above; the rest of A's stream runs to its normal end (a cut throws).
            assertThat(generateSequence { stream.nextChunk() }.count()).isPositive()
        }
        val seen = upstream(EIGHT)
        // Upstream order: A's stream, B's four, A's parameters (its body completed), A's config and abort.
        assertThat(seen.map { it.path.substringAfterLast('/') })
            .containsExactly("visualizations", "config", "parameters", "visualizations", "abort", "parameters", "config", "abort")
        assertEndUsers(seen, listOf(PERSON_A) + List(FOUR) { PERSON_B } + List(THREE) { PERSON_A })
    }

    @Test
    fun `F3 the browser's id in a header and the body of every F1 request - the expected id upstream, the browser's in no header`() {
        assertThat(fourRoutes(PERSON_A, forged = true)).containsExactly(OK, OK, OK, OK)
        assertThat(fourRoutes(PERSON_B, forged = true)).containsExactly(OK, OK, OK, OK)
        val seen = upstream(EIGHT)
        assertEndUsers(seen, List(FOUR) { PERSON_A } + List(FOUR) { PERSON_B })
        assertThat(seen.filter { request -> request.headers.any { it.second.contains(FORGED) } }.map { it.path })
            .describedAs("the browser's id travels in no upstream header")
            .isEmpty()
    }

    @Test
    fun `F4 nobody signed in while sign-in is required - the browser's DP-End-User-Id gets 401 and nothing upstream`() {
        val forged = listOf("dp-end-user-id" to FORGED, "accept" to "application/json")
        val answers =
            listOf(
                Browser.get(relay.port, config(), forged),
                Browser.post(relay.port, parameters(), BODY, forged + JSON),
                Browser.post(relay.port, visualizations(), BODY, forged + JSON),
                Browser.post(relay.port, RelayUnderTest.abort(), BODY, forged + JSON),
            )
        assertThat(answers.map { "${it.status} ${String(it.body).substringAfter("\"code\":\"").substringBefore('"')}" })
            .containsOnly("401 proxy.unauthenticated")
            .hasSize(FOUR)
        assertThat(standIn.drain(StandIn.QUIET_MS)).describedAs("no upstream request").isEmpty()
    }

    // ----------------------------------------------------------------------------------------------- harness

    /** One person's four calls, in order; with [forged], each also carries the browser's id in a header and the body. */
    private fun fourRoutes(
        person: String,
        forged: Boolean = false,
    ): List<Int> {
        val headers = signedIn(person) + if (forged) listOf("dp-end-user-id" to FORGED) else emptyList()
        val body = if (forged) "{\"selections\":{\"end_user_id\":\"$FORGED\"},\"end_user_id\":\"$FORGED\"}" else BODY
        return listOf(
            Browser.get(relay.port, config(), headers.filterNot { it.first == "content-type" }),
            Browser.post(relay.port, parameters(), body, headers),
            Browser.post(relay.port, visualizations(), body, headers),
            Browser.post(relay.port, RelayUnderTest.abort(), body, headers),
        ).map { it.status }
    }

    /** Exactly [count] upstream requests, in arrival order. */
    private fun upstream(count: Int): List<Seen> {
        val seen = List(count) { requireNotNull(standIn.next()) { "upstream request ${it + 1} of $count never arrived" } }
        assertThat(standIn.drain(StandIn.QUIET_MS)).describedAs("no further upstream request").isEmpty()
        return seen
    }

    /** Every upstream request's id against the expected list, all at once, so a regression names each request. */
    private fun assertEndUsers(
        seen: List<Seen>,
        expected: List<String>,
    ) {
        val got = seen.map { "${it.path.substringAfterLast('/')} ${it.header("dp-end-user-id")}" }
        assertThat(got).describedAs("each upstream request carries its own caller's expected id")
            .containsExactlyElementsOf(seen.zip(expected).map { (request, id) -> "${request.path.substringAfterLast('/')} $id" })
    }

    /** A POST whose head is sent now and whose body only when [finish] is called: the request is open meanwhile. */
    private class HeldBody(
        port: Int,
        target: String,
        headers: List<Pair<String, String>>,
        private val body: ByteArray,
    ) : AutoCloseable {
        private val socket = java.net.Socket(StandIn.LOOPBACK, port).apply { soTimeout = Browser.TIMEOUT_MS }

        init {
            val head = StringBuilder("POST $target HTTP/1.1\r\nhost: 127.0.0.1\r\n")
            headers.forEach { (name, value) -> head.append(name).append(": ").append(value).append("\r\n") }
            head.append("content-length: ${body.size}\r\n\r\n")
            socket.getOutputStream().apply { write(head.toString().toByteArray(Charsets.ISO_8859_1)) }.flush()
        }

        /** Sends the body; the answer's status. */
        fun finish(): Int {
            socket.getOutputStream().apply { write(body) }.flush()
            val head = requireNotNull(StandIn.readHead(java.io.BufferedInputStream(socket.getInputStream()))) { "no answer" }
            return head.substringBefore("\r\n").split(" ")[1].toInt()
        }

        override fun close() = socket.close()
    }

    private fun signedIn(person: String) = listOf("x-example-user" to person, "accept" to "application/json") + JSON

    private companion object {
        const val PERSON_A = "person-a-1124"
        const val PERSON_B = "person-b-1124"
        const val FORGED = "forged-browser-end-user-4d1c"
        const val BODY = "{}"
        const val OK = 200
        const val THREE = 3
        const val FOUR = 4
        const val EIGHT = 8
        const val ADMIT_MS = 150L
        const val WAIT_SECONDS = 10L
        val JSON = listOf("content-type" to "application/json")
    }
}
