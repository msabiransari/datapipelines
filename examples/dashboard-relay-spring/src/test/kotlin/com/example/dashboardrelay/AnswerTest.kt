package com.example.dashboardrelay

import com.example.dashboardrelay.RelayUnderTest.Companion.KEY
import com.example.dashboardrelay.RelayUnderTest.Companion.config
import com.example.dashboardrelay.RelayUnderTest.Companion.parameters
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.random.Random

/** R11 to R13, R20, R21: the answer's status, headers and bytes, and the relay's own envelopes. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AnswerTest {
    private val standIn = StandIn()
    private val relay = RelayUnderTest("http://127.0.0.1:${standIn.port}")

    @AfterAll
    fun stop() {
        relay.close()
        standIn.close()
    }

    /** Headers an upstream (or a hop) might add, none of which may reach the browser. */
    private val extra =
        listOf(
            "set-cookie" to "dp=1; Path=/",
            "etag" to "\"v1\"",
            "last-modified" to "Wed, 02 Dec 2026 00:00:00 GMT",
            "content-encoding" to "identity",
            "server" to "datapipelines",
            "access-control-allow-origin" to "*",
            "location" to "/elsewhere",
            "cache-control" to "public, max-age=600",
        )

    @ParameterizedTest
    @ValueSource(ints = [200, 400, 401, 403, 404, 409, 422, 429, 500, 503])
    fun `R11 R20 the status, the passed headers and the body are the upstream's`(status: Int) {
        val body = "{\"error\":{\"code\":\"x.y\",\"message\":\"m\",\"details\":{\"n\":$status}}}"
        val headers = StandIn.JSON + ("retry-after" to "7") + ("dp-correlation-id" to "corr-$status") + extra
        standIn.behavior = { _, x -> x.respond(status, headers, body) }
        val answer = Browser.get(relay.port, config())
        assertThat(answer.status).isEqualTo(status)
        assertThat(answer.text).isEqualTo(body)
        assertThat(answer.header("content-type")).isEqualTo("application/json")
        assertThat(answer.header("retry-after")).isEqualTo("7")
        assertThat(answer.header("dp-correlation-id")).isEqualTo("corr-$status")
        assertThat(answer.header("cache-control")).isEqualTo("no-store, no-transform")
        assertThat(answer.header("x-accel-buffering")).isEqualTo("no")
        assertThat(answer.header("x-content-type-options")).isEqualTo("nosniff")
        assertThat(answer.headerNames.filterNot { it in FRAMING })
            .containsExactlyInAnyOrder(
                "content-type",
                "retry-after",
                "dp-correlation-id",
                "cache-control",
                "x-accel-buffering",
                "x-content-type-options",
            )
    }

    @Test
    fun `R13 the stream's bytes arrive unchanged and in order, pieces of any size`() {
        val pieces = (1..40).map { Random(it).nextBytes(Random(it).nextInt(1, 70_000)) }
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            pieces.forEach { x.chunk(it) }
            x.end()
        }
        val answer = Browser.post(relay.port, visualizations())
        assertThat(answer.status).isEqualTo(200)
        assertThat(answer.ended).isTrue()
        assertThat(answer.body).isEqualTo(pieces.fold(ByteArray(0)) { all, p -> all + p })
        assertThat(answer.header("content-encoding")).isNull()
    }

    @Test
    fun `R21 the relay's envelopes are the smallest form with one of the eight codes and the R12 headers`() {
        val answer = Browser.get(relay.port, "/nowhere")
        assertThat(answer.text).matches("^\\{\"error\":\\{\"code\":\"proxy\\.not_found\",\"message\":\"[^\"]+\",\"details\":\\{}}}$")
        assertThat(answer.header("content-type")).isEqualTo("application/json")
        assertThat(answer.header("cache-control")).isEqualTo("no-store, no-transform")
        assertThat(answer.header("x-content-type-options")).isEqualTo("nosniff")
        assertThat(RelayContract.Code.entries.map { it.code })
            .containsExactlyInAnyOrder(
                "proxy.not_found",
                "proxy.unauthenticated",
                "proxy.body_too_large",
                "proxy.busy",
                "proxy.upstream_unreachable",
                "proxy.upstream_invalid",
                "proxy.upstream_timeout",
                "proxy.failed",
            )
    }

    @Test
    fun `R21 D9 no envelope carries the key or the upstream's own text`() {
        standIn.behavior = { _, x -> x.respond(302, listOf("location" to "/x"), "upstream text $KEY") }
        val answers =
            listOf(
                Browser.get(relay.port, config()),
                Browser.get(relay.port, config(), emptyList()),
                Browser.get(relay.port, "/nowhere"),
                Browser.post(relay.port, parameters(), "x".repeat(RelayContract.MAX_BODY_BYTES + 1)),
            )
        assertThat(answers.map { it.code }).doesNotContainNull()
        answers.forEach { answer ->
            assertThat(answer.text).doesNotContain(KEY).doesNotContain("upstream text")
            assertThat(answer.headers.joinToString()).doesNotContain(KEY)
        }
        standIn.behavior = { _, x -> x.respond(200, StandIn.JSON, "{\"ok\":true}") }
    }

    private companion object {
        val FRAMING = setOf("content-length", "transfer-encoding", "connection")
    }
}
