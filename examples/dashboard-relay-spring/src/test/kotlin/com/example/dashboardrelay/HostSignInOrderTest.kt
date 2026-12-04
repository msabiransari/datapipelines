package com.example.dashboardrelay

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.example.dashboardrelay.RelayUnderTest.Companion.KEY
import com.example.dashboardrelay.RelayUnderTest.Companion.config
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.core.Ordered
import org.springframework.http.HttpStatus
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.security.Principal
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The README's section "Your sign-in and forged requests", each instruction run (R5, R3, R15): a host whose own sign-in
 * and forged-request check must run before the relay orders the relay after them with `relay.filter-order`, and its
 * [CallerResolver] reads the person its sign-in put on the exchange. The host's two filters stand at Spring Security's
 * place in a WebFlux application, -100, the order its `WebFilterChainProxy` is registered with; Spring Security itself is
 * not in the build.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostSignInOrderTest {
    private val standIn = StandIn()

    /** The relay ordered after the host's filters, as the README tells a host with its own sign-in to do. */
    private val after =
        RelayUnderTest(
            "http://127.0.0.1:${standIn.port}",
            mapOf("relay.filter-order" to AFTER_HOST.toString(), "relay.max-streams" to "1"),
            extraSources = listOf(HostWithSignIn::class.java),
        )

    /** The same host with the relay's default order: the relay first of all. */
    private val first =
        RelayUnderTest("http://127.0.0.1:${standIn.port}", extraSources = listOf(HostWithSignIn::class.java))

    private val requests = LoggerFactory.getLogger(RequestLog.LOGGER) as Logger
    private val lines = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun clear() {
        // Each Spring start resets logback, which detaches and stops every appender: start and attach after them.
        if (!lines.isStarted) lines.start()
        if (!requests.isAttached(lines)) requests.addAppender(lines)
        synchronized(lines) { lines.list.clear() }
        standIn.drain(0)
        callersSeen.clear()
    }

    @AfterAll
    fun stop() {
        requests.detachAppender(lines)
        after.close()
        first.close()
        standIn.close()
    }

    /**
     * A host's own stack in front of the relay: its forged-request check, which refuses a POST without the token its
     * pages send, and its sign-in, which puts the person of a session on the exchange. And its [CallerResolver], which
     * reads that person: the one the relay's beans use in place of the example's header placeholder.
     */
    @Configuration(proxyBeanMethods = false)
    class HostWithSignIn {
        @Bean
        fun hostForgedRequestCheck(): WebFilter = HostFilter(HOST_SECURITY_ORDER) { exchange, chain -> checkForgery(exchange, chain) }

        @Bean
        fun hostSignIn(): WebFilter = HostFilter(HOST_SECURITY_ORDER + 1) { exchange, chain -> signIn(exchange, chain) }

        @Bean
        @Primary
        fun hostCallerResolver(): CallerResolver =
            object : CallerResolver {
                override suspend fun caller(exchange: ServerWebExchange): String? =
                    exchange.getPrincipal<Principal>().awaitSingleOrNull()?.name?.also { callersSeen += it }

                override fun endUserIdFor(caller: String): String = caller
            }

        private fun checkForgery(
            exchange: ServerWebExchange,
            chain: WebFilterChain,
        ): Mono<Void> {
            if (exchange.request.method.name() != "POST" || exchange.request.headers.getFirst(TOKEN_HEADER) == TOKEN) {
                return chain.filter(exchange)
            }
            val response = exchange.response
            response.statusCode = HttpStatus.FORBIDDEN
            return response.writeWith(Mono.just(response.bufferFactory().wrap(HOST_REFUSAL.toByteArray())))
        }

        private fun signIn(
            exchange: ServerWebExchange,
            chain: WebFilterChain,
        ): Mono<Void> {
            if (exchange.request.headers.getFirst(SESSION_HEADER) != SESSION) return chain.filter(exchange)
            val person = Principal { PERSON }
            return chain.filter(exchange.mutate().principal(Mono.just(person)).build())
        }
    }

    /** A host filter at a stated order. */
    class HostFilter(
        private val order: Int,
        private val body: (ServerWebExchange, WebFilterChain) -> Mono<Void>,
    ) : WebFilter,
        Ordered {
        override fun getOrder(): Int = order

        override fun filter(
            exchange: ServerWebExchange,
            chain: WebFilterChain,
        ): Mono<Void> = body(exchange, chain)
    }

    /** The recorded lines; read under the appender's own lock, which logback holds while it appends from the relay's loop. */
    private fun logLines(): List<String> =
        synchronized(lines) { lines.list.toList() }.filter { it.loggerName == RequestLog.LOGGER }.map { it.formattedMessage }

    private val session = listOf(SESSION_HEADER to SESSION)
    private val json = "content-type" to "application/json"

    @Test
    fun `R5 a host filter ordered before the relay refuses a POST, and the relay neither calls upstream nor takes a place`() {
        val refused = Browser.post(after.port, visualizations(), headers = session + json)
        assertThat(refused.status).isEqualTo(403)
        assertThat(refused.text).isEqualTo(HOST_REFUSAL)
        assertThat(standIn.drain()).describedAs("upstream calls").isEmpty()
        assertThat(after.bean(RelayFilter::class.java).places.inUse()).describedAs("places in use").isZero()
        // The relay never saw the request, so it wrote no line of its own (reported as a question on R24's wording).
        assertThat(logLines()).isEmpty()
        val allowed = Browser.post(after.port, visualizations(), headers = session + json + (TOKEN_HEADER to TOKEN))
        assertThat(allowed.status).describedAs("the same POST with the host's token").isEqualTo(200)
        assertThat(standIn.drain()).hasSize(1)
        assertThat(after.bean(RelayFilter::class.java).places.inUse()).isZero()
    }

    @Test
    fun `R3 a host filter ordered before the relay establishes a person, and the CallerResolver reads it`() {
        val answer = Browser.get(after.port, config(), session)
        assertThat(answer.status).isEqualTo(200)
        assertThat(callersSeen).containsExactly(PERSON)
        assertThat(standIn.drain()).hasSize(1)
        assertThat(Browser.get(after.port, config(), Browser.SIGNED_IN).status)
            .describedAs("the example's header is not this host's sign-in")
            .isEqualTo(401)
        assertThat(standIn.drain()).isEmpty()
    }

    @Test
    fun `D-r3_6 with the default order the relay is first, so the host's filters run after it has answered`() {
        assertThat(first.bean(RelayFilter::class.java).order).isEqualTo(Ordered.HIGHEST_PRECEDENCE)
        assertThat(after.bean(RelayFilter::class.java).order).isEqualTo(AFTER_HOST)
        assertThat(Browser.get(first.port, config(), session).status).describedAs("no person yet when the relay runs").isEqualTo(401)
        assertThat(callersSeen).isEmpty()
        assertThat(Browser.post(first.port, visualizations(), headers = session + json).status)
            .describedAs("the relay answered before the forged-request check could run")
            .isEqualTo(401)
    }

    @Test
    fun `R6 relay_filter-order is empty for the default or a whole number, and anything else names the setting`() {
        fun settings(order: String) =
            RelayProperties(
                dpBaseUrl = "http://127.0.0.1:9", dashboardKey = KEY, signIn = "header", allowedDashboards = "*",
                basePath = "", allowedOrigin = "", clientFiles = "off", maxStreams = "4", maxBodyBytes = "1024",
                connectMs = "1000", headersMs = "1000", answerMs = "1000", silenceMs = "1000", upstreamCaFile = "",
                filterOrder = order,
            ).settings
        assertThat(settings("").filterOrder).isEqualTo(Ordered.HIGHEST_PRECEDENCE)
        assertThat(settings("0").filterOrder).isZero()
        assertThat(settings("-99").filterOrder).isEqualTo(-99)
        for (bad in listOf("first", "1.5", " 1", "99999999999", "-")) {
            assertThatThrownBy { settings(bad) }
                .describedAs(bad)
                .isInstanceOf(RelaySettingException::class.java)
                .hasMessage("relay.filter-order is missing or invalid (see the README)")
        }
    }

    private companion object {
        /** Spring Security's WebFlux filter order (`WebFluxSecurityConfiguration.WEB_FILTER_CHAIN_FILTER_ORDER`). */
        const val HOST_SECURITY_ORDER = -100

        /** The relay's order in this host: after both of the host's filters. */
        const val AFTER_HOST = 0

        const val TOKEN_HEADER = "x-host-request-token"
        const val TOKEN = "host-token-1"
        const val SESSION_HEADER = "x-host-session"
        const val SESSION = "session-1"
        const val PERSON = "person-from-session"
        const val HOST_REFUSAL = "refused by the host"

        val callersSeen = CopyOnWriteArrayList<String>()
    }
}
