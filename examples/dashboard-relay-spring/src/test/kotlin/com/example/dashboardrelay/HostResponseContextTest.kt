package com.example.dashboardrelay

import com.example.dashboardrelay.RelayUnderTest.Companion.config
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R3, R5, R15, R21, R25: a host filter ordered before the relay keeps its request context on every answer the relay
 * gives. The host filter stands at Spring Security's order, -100, puts a marker into the Reactor context of the chain it
 * calls, and reads it back in a response hook (`beforeCommit`), which writes what it read into a response header: the
 * marker when the hook saw the host's context, `missing` when it did not. The relay runs after it, at
 * `relay.filter-order=0`. The relay's own answers (the envelope, the preflight's 204) are started inside the claim; the
 * relayed answers (the 200s) are written by the request's coroutine; both must carry the context. Each answer is read
 * from a real socket.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostResponseContextTest {
    private val standIn = StandIn()

    /** The host whose response hook finishes at once. */
    private val relay = hosted("http://127.0.0.1:${standIn.port}", AtOnceHost::class.java)

    /** The host whose response hook finishes [LATE_MS] later, on Reactor's timer thread. */
    private val lateRelay = hosted("http://127.0.0.1:${standIn.port}", LateHost::class.java)

    /** Holds the stand-in's answer until the test ends; a new one for every test. */
    @Volatile
    private var hold = CountDownLatch(1)

    private val log = LogRecorder()

    @BeforeEach
    fun clear() {
        // Spring's start resets logback, which detaches every appender: attach after the relays have started.
        log.attach()
        log.clear()
        standIn.drain(0)
    }

    @AfterEach
    fun reset() {
        hold.countDown()
        hold = CountDownLatch(1)
        standIn.behavior = { _, x -> x.respond(StandIn.OK, StandIn.JSON, "{\"ok\":true}") }
    }

    @AfterAll
    fun stop() {
        hold.countDown()
        log.close()
        relay.close()
        lateRelay.close()
        standIn.close()
    }

    @Test
    fun `the host's response hook can read its request context for a relay refusal`() {
        val answer = Browser.get(relay.port, config(), headers = emptyList())
        assertThat(answer.status).isEqualTo(UNAUTHORIZED)
        assertThat(answer.code).isEqualTo("proxy.unauthenticated")
        assertThat(answer.header(MARKER_HEADER)).isEqualTo(MARKER)
        assertOneLine(UNAUTHORIZED)
    }

    @Test
    fun `the host's response hook can read its request context for a relay preflight`() {
        val answer = preflight(relay)
        assertThat(answer.status).isEqualTo(Browser.NO_CONTENT)
        assertThat(answer.header(MARKER_HEADER)).isEqualTo(MARKER)
        assertOneLine(Browser.NO_CONTENT)
    }

    @Test
    fun `the host's response hook reads its context on the headers clock's 504, and the stream place comes back`() {
        standIn.behavior = { _, _ -> hold.await(HOLD_S, TimeUnit.SECONDS) }
        val answer = Browser.post(relay.port, visualizations())
        assertThat(answer.status).isEqualTo(GATEWAY_TIMEOUT)
        assertThat(answer.code).isEqualTo("proxy.upstream_timeout")
        assertThat(answer.header(MARKER_HEADER)).isEqualTo(MARKER)
        assertOneLine(GATEWAY_TIMEOUT)
        assertThat(relay.bean(RelayFilter::class.java).places.inUse()).describedAs("stream places in use").isZero()
    }

    @Test
    fun `the host's response hook reads its context on 502 upstream_unreachable`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        hosted("http://127.0.0.1:$closedPort", AtOnceHost::class.java).use { down ->
            log.attach()
            log.clear()
            val answer = Browser.get(down.port, config())
            assertThat(answer.status).isEqualTo(BAD_GATEWAY)
            assertThat(answer.code).isEqualTo("proxy.upstream_unreachable")
            assertThat(answer.header(MARKER_HEADER)).isEqualTo(MARKER)
            assertOneLine(BAD_GATEWAY)
        }
    }

    @Test
    fun `the host's response hook reads its context on a relayed answer`() {
        val answer = Browser.get(relay.port, config())
        assertThat(answer.status).isEqualTo(StandIn.OK)
        assertThat(answer.text).isEqualTo("{\"ok\":true}")
        assertThat(answer.header(MARKER_HEADER)).isEqualTo(MARKER)
    }

    @Test
    fun `the host's response hook reads its context on a relayed stream`() {
        standIn.behavior = { _, x ->
            x.startChunked(StandIn.OK, StandIn.EVENT_STREAM)
            FRAMES.forEach { x.chunk(it) }
            x.end()
        }
        val answer = Browser.post(relay.port, visualizations())
        assertThat(answer.status).isEqualTo(StandIn.OK)
        assertThat(answer.ended).isTrue()
        assertThat(answer.text).isEqualTo(FRAMES.joinToString(""))
        assertThat(answer.header(MARKER_HEADER)).isEqualTo(MARKER)
    }

    @Test
    fun `a host's response hook that finishes later reads its context on a relay refusal, and the envelope arrives whole`() {
        val answer = Browser.get(lateRelay.port, config(), headers = emptyList())
        assertThat(answer.status).isEqualTo(UNAUTHORIZED)
        assertThat(answer.ended).describedAs("the envelope arrived whole").isTrue()
        assertThat(answer.code).isEqualTo("proxy.unauthenticated")
        assertThat(answer.header(MARKER_HEADER)).isEqualTo(MARKER)
        assertOneLine(UNAUTHORIZED)
    }

    @Test
    fun `a host's response hook that finishes later reads its context on a relay preflight`() {
        val answer = preflight(lateRelay)
        assertThat(answer.status).isEqualTo(Browser.NO_CONTENT)
        assertThat(answer.header(MARKER_HEADER)).isEqualTo(MARKER)
    }

    private fun preflight(target: RelayUnderTest): Answer =
        Browser(target.port).use { browser -> browser.send("OPTIONS", config(), listOf("origin" to ORIGIN)).answer() }

    /** The request's line is written last, as it ends, on the relay's loop: wait for it, bounded, then count. */
    private fun assertOneLine(status: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LINE_WAIT_S)
        while (log.lines().isEmpty() && System.nanoTime() < deadline) Thread.onSpinWait()
        assertThat(log.lines()).hasSize(1)
        assertThat(log.lines().single()).contains("\"status\":$status,")
    }

    private fun hosted(
        upstream: String,
        host: Class<*>,
    ) = RelayUnderTest(
        upstream,
        mapOf("relay.filter-order" to "0", "relay.allowed-origin" to ORIGIN, "relay.max-streams" to "1"),
        extraSources = listOf(host),
    )

    /** A host whose response hook reads its context and finishes at once. Nested, so no relay's package scan finds it. */
    @Configuration(proxyBeanMethods = false)
    class AtOnceHost {
        @Bean
        fun hostResponseMarker(): WebFilter =
            HostSignInOrderTest.HostFilter(HOST_ORDER) { exchange, chain -> mark(exchange, chain, Duration.ZERO) }
    }

    /** A host whose response hook reads its context and finishes [LATE_MS] later, on another thread. */
    @Configuration(proxyBeanMethods = false)
    class LateHost {
        @Bean
        fun hostResponseMarker(): WebFilter =
            HostSignInOrderTest.HostFilter(HOST_ORDER) { exchange, chain -> mark(exchange, chain, Duration.ofMillis(LATE_MS)) }
    }

    private companion object {
        const val HOST_ORDER = -100
        const val ORIGIN = "https://page.example"
        const val MARKER_HEADER = "x-host-marker"
        const val MARKER = "from-request-context"
        const val CONTEXT_KEY = "host-marker"
        const val LATE_MS = 400L
        const val HOLD_S = 10L
        const val LINE_WAIT_S = 5L
        const val UNAUTHORIZED = 401
        const val BAD_GATEWAY = 502
        const val GATEWAY_TIMEOUT = 504
        val FRAMES = listOf("data: 1\n\n", ": comment\n\n", "data: 3\n\n")

        /**
         * The host's filter: its response hook, after [delay], writes into a header what it reads from its own Reactor
         * context; the chain it calls carries the marker in that context.
         */
        fun mark(
            exchange: ServerWebExchange,
            chain: WebFilterChain,
            delay: Duration,
        ): Mono<Void> {
            exchange.response.beforeCommit {
                val read =
                    Mono.deferContextual { context ->
                        val marker = context.getOrDefault(CONTEXT_KEY, "missing")
                        exchange.response.headers.set(MARKER_HEADER, checkNotNull(marker))
                        Mono.empty<Void>()
                    }
                if (delay.isZero) read else Mono.delay(delay).then(read)
            }
            return chain.filter(exchange).contextWrite { it.put(CONTEXT_KEY, MARKER) }
        }
    }
}
