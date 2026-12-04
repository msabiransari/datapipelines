package com.example.dashboardrelay

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** S2 to S5 (D9b): the client's files through the relay, with no key, behind `RELAY_CLIENT_FILES`. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClientFilesTest {
    private val standIn = StandIn()
    private val relay = RelayUnderTest("http://127.0.0.1:${standIn.port}", mapOf("relay.base-path" to "/dp"))
    private val off = RelayUnderTest("http://127.0.0.1:${standIn.port}", mapOf("relay.client-files" to "off"))

    private val fileHeaders =
        listOf(
            "content-type" to "text/javascript; charset=utf-8",
            "etag" to "\"abc\"",
            "cache-control" to "no-cache",
            "set-cookie" to "dp=1",
            "server" to "datapipelines",
        )

    @AfterEach
    fun reset() {
        standIn.behavior = { _, x -> x.respond(200, fileHeaders, "file bytes") }
        standIn.drain(0)
    }

    /** Each test sees only its own requests at the stand-in. */
    @BeforeEach
    fun forgetEarlierRequests() {
        standIn.drain(0)
    }

    @AfterAll
    fun stop() {
        relay.close()
        off.close()
        standIn.close()
    }

    @ParameterizedTest
    @ValueSource(strings = ["/js/datapipelines.js", "/css/datapipelines.css", "/css/datapipelines-theme-dark.css", "/vendor/fonts/inter/inter-regular.woff2"])
    fun `S2 S3 S4 a client file is relayed with no key and no sign-in, with exactly its headers`(path: String) {
        reset()
        val browserHeaders = listOf("accept" to "*/*", "cookie" to "session=1", "if-none-match" to "\"old\"", "accept-encoding" to "gzip")
        for (method in listOf("GET", "HEAD")) {
            val answer = Browser(relay.port).use { it.send(method, "/dp$path", browserHeaders).answer() }
            assertThat(answer.status).isEqualTo(200)
            assertThat(answer.text).isEqualTo(if (method == "GET") "file bytes" else "")
            assertThat(answer.header("x-content-type-options")).isEqualTo("nosniff")
            assertThat(answer.header("etag")).isEqualTo("\"abc\"")
            assertThat(answer.header("cache-control")).isEqualTo("no-cache")
            assertThat(answer.header("set-cookie")).isNull()
            assertThat(answer.header("server")).isNull()
            val seen = requireNotNull(standIn.next())
            assertThat(seen.method).isEqualTo(method)
            assertThat(seen.path).isEqualTo(path)
            assertThat(seen.headerNames.filterNot { it == "host" || it == "connection" })
                .containsExactlyInAnyOrder("accept", "accept-encoding", "if-none-match")
            assertThat(seen.header("accept-encoding")).isEqualTo("identity")
        }
    }

    @Test
    fun `S4 a 304 passes with its validator and no body, a 404 passes as the upstream's`() {
        standIn.behavior = { _, x -> x.respond(304, listOf("etag" to "\"abc\""), "") }
        val notModified = Browser(relay.port).use { it.send("GET", "/dp/js/datapipelines.js", listOf("if-none-match" to "\"abc\"")).answer() }
        assertThat(notModified.status).isEqualTo(304)
        assertThat(notModified.header("etag")).isEqualTo("\"abc\"")
        assertThat(notModified.body).isEmpty()
        standIn.behavior = { _, x -> x.respond(404, listOf("content-type" to "text/plain"), "no such theme") }
        val missing = Browser(relay.port).use { it.send("GET", "/dp/css/datapipelines-theme-nosuch.css").answer() }
        assertThat(missing.status).isEqualTo(404)
        assertThat(missing.text).isEqualTo("no such theme")
        assertThat(missing.header("x-content-type-options")).isEqualTo("nosniff")
    }

    @Test
    fun `S5 a redirect on a file is 502 upstream_invalid`() {
        standIn.behavior = { _, x -> x.respond(302, listOf("location" to "/x"), "") }
        val answer = Browser(relay.port).use { it.send("GET", "/dp/js/datapipelines.js").answer() }
        assertThat(answer.status).isEqualTo(502)
        assertThat(answer.code).isEqualTo("proxy.upstream_invalid")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "POST /dp/js/datapipelines.js",
            "GET /dp/js/other.js",
            "GET /dp/css/datapipelines-theme-Dark.css",
            "GET /dp/css/datapipelines-theme-.css",
            "GET /dp/vendor/fonts/inter/../../js/datapipelines.js",
            "GET /dp/vendor/fonts/../x",
            "GET /dp/vendor/fonts/inter/..",
            "GET /dp/vendor/fonts/inter%2F..%2Fx/a.woff2",
            "GET /dp/vendor/fonts/inter/a%2Fb.woff2",
            "GET /dp/vendor/fonts/inter",
            "GET /dp/js/datapipelines.js?v=1",
            "GET /dp/js/%64atapipelines.js",
        ],
    )
    fun `S2 anything but the exact file paths is the relay's 404 and nothing goes upstream`(request: String) {
        standIn.drain(0)
        val (method, target) = request.split(" ")
        val answer = Browser(relay.port).use { it.send(method, target, Browser.SIGNED_IN).answer() }
        assertThat(answer.status).isEqualTo(404)
        assertThat(answer.code).isEqualTo("proxy.not_found")
        assertThat(standIn.drain()).isEmpty()
    }

    @Test
    fun `S6 with the setting off the files are the relay's 404`() {
        standIn.drain(0)
        val answer = Browser(off.port).use { it.send("GET", "/js/datapipelines.js", Browser.SIGNED_IN).answer() }
        assertThat(answer.status).isEqualTo(404)
        assertThat(answer.code).isEqualTo("proxy.not_found")
        assertThat(standIn.drain()).isEmpty()
    }
}
