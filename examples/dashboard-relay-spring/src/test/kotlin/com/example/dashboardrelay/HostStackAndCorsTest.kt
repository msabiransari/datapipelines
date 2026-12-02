package com.example.dashboardrelay

import com.example.dashboardrelay.RelayUnderTest.Companion.config
import com.example.dashboardrelay.RelayUnderTest.Companion.parameters
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.router
import org.springframework.web.server.WebFilter

/**
 * R15 and D5: nothing of the host's stack touches the relay's answers, even when the host turns compression on and adds
 * its own filters; and R25, the cross-origin answers.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostStackAndCorsTest {
    private val standIn = StandIn()
    private val host =
        RelayUnderTest(
            "http://127.0.0.1:${standIn.port}",
            mapOf(
                "relay.base-path" to "/dp",
                "relay.allowed-origin" to ORIGIN,
                "server.compression.enabled" to "true",
                "server.compression.min-response-size" to "1",
                "server.compression.mime-types" to "application/json,text/event-stream,text/plain",
            ),
            extraSources = listOf(HostOwnStack::class.java),
        )

    /** Each test sees only its own requests at the stand-in. */
    @BeforeEach
    fun forgetEarlierRequests() {
        standIn.drain(0)
    }

    @AfterAll
    fun stop() {
        host.close()
        standIn.close()
    }

    /** A host application's own stack: a filter that stamps, caches and logs, and a page of its own. */
    @Configuration(proxyBeanMethods = false)
    class HostOwnStack {
        @Bean
        fun hostFilter(): WebFilter =
            WebFilter { exchange, chain ->
                exchange.response.headers.set("x-host-filter", "seen")
                exchange.response.headers.set("etag", "\"host\"")
                chain.filter(exchange)
            }

        @Bean
        fun hostPage(): RouterFunction<ServerResponse> =
            router {
                GET("/page") { ServerResponse.ok().bodyValue("a host page ".repeat(100)) }
                GET("/page.json") {
                    ServerResponse.ok().contentType(org.springframework.http.MediaType.APPLICATION_JSON).bodyValue("{\"a\":\"${"x".repeat(5000)}\"}")
                }
            }
    }

    @Test
    fun `R15 Spring Boot's default compression types compress a host's JSON, and never the relay's`() {
        val body = "{\"a\":\"${"x".repeat(5000)}\"}"
        standIn.behavior = { _, x -> x.respond(200, StandIn.JSON, body) }
        val settings = mapOf("server.compression.enabled" to "true", "relay.base-path" to "/dp")
        RelayUnderTest("http://127.0.0.1:${standIn.port}", settings, extraSources = listOf(HostOwnStack::class.java)).use { defaults ->
            val gzip = listOf("accept-encoding" to "gzip")
            assertThat(Browser.get(defaults.port, "/page.json", gzip).header("content-encoding")).isEqualTo("gzip")
            val relayed = Browser.get(defaults.port, "/dp${config()}", Browser.SIGNED_IN + gzip)
            assertThat(relayed.header("content-encoding")).isNull()
            assertThat(relayed.text).isEqualTo(body)
        }
    }

    @Test
    fun `R15 with compression on in the host, the relay's answers are not compressed`() {
        val body = "{\"a\":\"${"x".repeat(5000)}\"}"
        standIn.behavior = { _, x -> x.respond(200, StandIn.JSON, body) }
        val gzip = Browser.SIGNED_IN + ("accept-encoding" to "gzip")
        for (target in listOf("/dp${config()}", "/dp/nowhere")) {
            val answer = Browser.get(host.port, target, gzip)
            assertThat(answer.header("content-encoding")).describedAs(target).isNull()
        }
        assertThat(Browser.get(host.port, "/dp${config()}", gzip).text).isEqualTo(body)
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            x.chunk("data: ${"y".repeat(5000)}\n\n")
            x.end()
        }
        val stream = Browser.post(host.port, "/dp${visualizations()}", "{}", gzip + ("content-type" to "application/json"))
        assertThat(stream.header("content-encoding")).isNull()
        assertThat(stream.text).isEqualTo("data: ${"y".repeat(5000)}\n\n")
        // The host's own page is still compressed: the switch is per answer, not off for the whole server.
        assertThat(Browser.get(host.port, "/page", listOf("accept-encoding" to "gzip")).header("content-encoding")).isEqualTo("gzip")
    }

    @Test
    fun `D5 the host's own filters never see the relay's answers, and still see the host's`() {
        standIn.behavior = { _, x -> x.respond(200, StandIn.JSON, "{}") }
        val relayed = Browser.get(host.port, "/dp${config()}")
        assertThat(relayed.header("x-host-filter")).isNull()
        assertThat(relayed.header("etag")).isNull()
        assertThat(Browser.get(host.port, "/dp/nowhere").header("x-host-filter")).isNull()
        assertThat(Browser.get(host.port, "/page").header("x-host-filter")).isEqualTo("seen")
    }

    @Test
    fun `D5 an unexpected error under the base path is the relay's proxy failed, never an error page`() {
        val handler = RelayExceptionHandler(host.bean(RelaySettings::class.java))
        val relayed = MockServerWebExchange.from(MockServerHttpRequest.get("/dp${config()}"))
        handler.handle(relayed, IllegalStateException("secret detail")).block()
        assertThat(relayed.response.statusCode?.value()).isEqualTo(500)
        val text = relayed.response.bodyAsString.block()
        assertThat(text).contains("\"code\":\"proxy.failed\"").doesNotContain("secret detail")
        val hostOwn = MockServerWebExchange.from(MockServerHttpRequest.get("/page"))
        val passed = runCatching { handler.handle(hostOwn, IllegalStateException("x")).block() }
        assertThat(passed.exceptionOrNull()).hasMessage("x")
    }

    @Test
    fun `R25 the preflight answers the exact allowed origin on the four paths only`() {
        val preflight = listOf("origin" to ORIGIN, "access-control-request-method" to "POST")
        val ok = Browser(host.port).use { it.send("OPTIONS", "/dp${parameters()}", preflight).answer() }
        assertThat(ok.status).isEqualTo(204)
        assertThat(ok.header("access-control-allow-origin")).isEqualTo(ORIGIN)
        assertThat(ok.header("access-control-allow-methods")).isEqualTo("GET, POST")
        assertThat(ok.header("access-control-allow-headers")).isEqualTo("Accept, Content-Type, X-Example-User")
        assertThat(ok.header("access-control-expose-headers")).isEqualTo("Retry-After, DP-Correlation-Id")
        assertThat(ok.header("vary")).isEqualTo("Origin")
        assertThat(ok.header("access-control-allow-credentials")).isNull()
        val strangers =
            listOf(
                "/dp${parameters()}" to listOf("origin" to "https://other.example"),
                "/dp${parameters()}" to emptyList(),
                "/dp/nowhere" to preflight,
            )
        for ((target, headers) in strangers) {
            val refused = Browser(host.port).use { it.send("OPTIONS", target, headers).answer() }
            assertThat(refused.status).isEqualTo(404)
            assertThat(refused.header("access-control-allow-origin")).isNull()
        }
        // No preflight, answered or refused, reaches the upstream.
        assertThat(standIn.drain().filter { it.method == "OPTIONS" }).isEmpty()
    }

    @Test
    fun `R25 an answer to the allowed origin carries its headers, never a wildcard, and another origin gets none`() {
        standIn.behavior = { _, x -> x.respond(200, StandIn.JSON + ("access-control-allow-origin" to "*"), "{}") }
        val allowed = Browser.get(host.port, "/dp${config()}", Browser.SIGNED_IN + ("origin" to ORIGIN))
        assertThat(allowed.header("access-control-allow-origin")).isEqualTo(ORIGIN)
        assertThat(allowed.header("access-control-expose-headers")).isEqualTo("Retry-After, DP-Correlation-Id")
        assertThat(allowed.header("vary")).isEqualTo("Origin")
        val refused = Browser.get(host.port, "/dp${config()}", listOf("origin" to ORIGIN))
        assertThat(refused.status).isEqualTo(401)
        assertThat(refused.header("access-control-allow-origin")).isEqualTo(ORIGIN)
        val other = Browser.get(host.port, "/dp${config()}", Browser.SIGNED_IN + ("origin" to "https://other.example"))
        assertThat(other.header("access-control-allow-origin")).isNull()
    }

    private companion object {
        const val ORIGIN = "https://page.example"
    }
}
