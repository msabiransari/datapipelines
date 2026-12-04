package com.example.dashboardrelay

import com.example.dashboardrelay.RelayUnderTest.Companion.UUID_A
import com.example.dashboardrelay.RelayUnderTest.Companion.UUID_B
import com.example.dashboardrelay.RelayUnderTest.Companion.abort
import com.example.dashboardrelay.RelayUnderTest.Companion.config
import com.example.dashboardrelay.RelayUnderTest.Companion.parameters
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** R1 to R4 and R22: which requests are relayed, and the refusals that never reach the upstream. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RoutingAndAccessTest {
    private val standIn = StandIn()
    private val relay =
        RelayUnderTest("http://127.0.0.1:${standIn.port}", mapOf("relay.allowed-dashboards" to "$UUID_A,$UUID_B"))
    private val based =
        RelayUnderTest("http://127.0.0.1:${standIn.port}", mapOf("relay.base-path" to "/dp"))

    /** Each test sees only its own requests at the stand-in. */
    @BeforeEach
    fun forgetEarlierRequests() {
        standIn.drain(0)
    }

    @AfterAll
    fun stop() {
        relay.close()
        based.close()
        standIn.close()
    }

    @Test
    fun `R1 the four routes are relayed with their method and path`() {
        standIn.drain(0)
        assertThat(Browser.get(relay.port, config()).status).isEqualTo(200)
        assertThat(Browser.post(relay.port, parameters()).status).isEqualTo(200)
        assertThat(Browser.post(relay.port, visualizations()).status).isEqualTo(200)
        assertThat(Browser.post(relay.port, abort()).status).isEqualTo(200)
        val seen = standIn.drain(100).map { "${it.method} ${it.path}" }
        assertThat(seen).containsExactly("GET ${config()}", "POST ${parameters()}", "POST ${visualizations()}", "POST ${abort()}")
    }

    @Test
    fun `R1 under a base path, the path relayed is the path without it`() {
        standIn.drain(0)
        assertThat(Browser.get(based.port, "/dp${config()}").status).isEqualTo(200)
        assertThat(standIn.next()?.path).isEqualTo(config())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "GET /api/v1/dashboards/$UUID_A/runtime/parameters",
            "POST /api/v1/dashboards/$UUID_A/runtime/config",
            "PUT /api/v1/dashboards/$UUID_A/runtime/parameters",
            "DELETE /api/v1/dashboards/$UUID_A/runtime/config",
            "GET /api/v1/dashboards/$UUID_A/runtime/config/",
            "GET /api/v1/dashboards/$UUID_A/runtime/other",
            "GET /api/v1/dashboards/$UUID_A",
            "GET /api/v1/executions",
            "GET /",
            "GET /api/v1/dashboards/not-a-uuid/runtime/config",
            "GET /api/v1/dashboards/11111111-1111-4111-8111-11111111111A/runtime/config",
            "GET /api/v1/dashboards/$UUID_A/runtime/config?x=1",
            "GET /api/v1/dashboards/$UUID_A/runtime/config?",
            "GET /api/v1/dashboards/$UUID_A/runtime/../runtime/config",
            "GET /api/v1/dashboards/$UUID_A/runtime/./config",
            "GET /api/v1/dashboards/$UUID_A%2Fruntime%2Fconfig",
            "GET /api/v1/dashboards/$UUID_A/runtime%2Fconfig",
            "GET /api/v1/dashboards/$UUID_A/runtime/%63onfig",
            "GET /api/v1//dashboards/$UUID_A/runtime/config",
            "POST /api/v1/dashboards/$UUID_A/runtime/refreshes/not-a-uuid/abort",
        ],
    )
    fun `R2 any other path, method, id or query is the relay's 404 and nothing goes upstream`(request: String) {
        standIn.drain(0)
        val (method, target) = request.split(" ")
        val answer = Browser(relay.port).use { it.send(method, target, Browser.SIGNED_IN).answer() }
        assertThat(answer.status).isEqualTo(404)
        assertThat(answer.code).isEqualTo("proxy.not_found")
        assertThat(standIn.drain()).isEmpty()
    }

    @Test
    fun `R2 a request outside the base path is not the relay's and goes on to the host`() {
        standIn.drain(0)
        val answer = Browser.get(based.port, config())
        assertThat(answer.code).isNull()
        assertThat(answer.status).isEqualTo(404)
        assertThat(standIn.drain()).isEmpty()
    }

    @Test
    fun `R3 nobody signed in is 401 and nothing goes upstream`() {
        standIn.drain(0)
        for (answer in listOf(Browser.get(relay.port, config(), emptyList()), Browser.post(relay.port, visualizations(), "{}", emptyList()))) {
            assertThat(answer.status).isEqualTo(401)
            assertThat(answer.code).isEqualTo("proxy.unauthenticated")
        }
        assertThat(Browser.get(relay.port, config(), listOf("x-example-user" to "")).status).isEqualTo(401)
        assertThat(standIn.drain()).isEmpty()
    }

    @Test
    fun `R4 a dashboard the person may not open is the same 404 as an unknown id, and nothing goes upstream`() {
        standIn.drain(0)
        val refused = Browser.get(relay.port, config("44444444-4444-4444-8444-444444444444"))
        val unknown = Browser.get(relay.port, config("not-a-uuid"))
        assertThat(refused.status).isEqualTo(404)
        assertThat(refused.text).isEqualTo(unknown.text)
        assertThat(refused.headerNames).isEqualTo(unknown.headerNames)
        assertThat(standIn.drain()).isEmpty()
    }

    @Test
    fun `R22 a sign-in that ends during a stream does not cut it, and the next request is refused`() {
        standIn.drain(0)
        val release = java.util.concurrent.CountDownLatch(1)
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            x.chunk("data: 1\n\n")
            release.await()
            x.chunk("data: 2\n\n")
            x.end()
        }
        try {
            Browser(relay.port).use { stream ->
                stream.send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray())
                assertThat(stream.head().first).isEqualTo(200)
                assertThat(stream.nextChunk()).isNotNull()
                // The person signs out: their next request carries no sign-in.
                assertThat(Browser.get(relay.port, config(), emptyList()).status).isEqualTo(401)
                release.countDown()
                assertThat(stream.nextChunk()?.toString(Charsets.UTF_8)).isEqualTo("data: 2\n\n")
                assertThat(stream.nextChunk()).isNull()
            }
        } finally {
            release.countDown()
            standIn.behavior = { _, x -> x.respond(200, StandIn.JSON, "{\"ok\":true}") }
        }
    }
}
