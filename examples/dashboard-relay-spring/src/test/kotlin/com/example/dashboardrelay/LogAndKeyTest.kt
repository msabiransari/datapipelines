package com.example.dashboardrelay

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.example.dashboardrelay.RelayUnderTest.Companion.KEY
import com.example.dashboardrelay.RelayUnderTest.Companion.UUID_A
import com.example.dashboardrelay.RelayUnderTest.Companion.config
import com.example.dashboardrelay.RelayUnderTest.Companion.visualizations
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** R24, R6 and D9: the one log line per request, and the key that never shows. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LogAndKeyTest {
    private val standIn = StandIn()
    private val relay = RelayUnderTest("http://127.0.0.1:${standIn.port}")
    private val everything = ListAppender<ILoggingEvent>().apply { start() }
    private val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    private val requests = LoggerFactory.getLogger(RequestLog.LOGGER) as Logger

    init {
        root.addAppender(everything)
        requests.addAppender(everything)
    }

    @BeforeEach
    fun clear() {
        standIn.drain(0)
        everything.list.clear()
        standIn.behavior = { _, x -> x.respond(200, StandIn.JSON, "{\"ok\":true}") }
    }

    @AfterAll
    fun stop() {
        root.detachAppender(everything)
        requests.detachAppender(everything)
        relay.close()
        standIn.close()
    }

    private fun lines(): List<String> =
        everything.list.filter { it.loggerName == RequestLog.LOGGER }.map { it.formattedMessage }

    @Test
    fun `R24 one line per request with the seven fields, the correlation id being the one sent upstream`() {
        Browser.get(relay.port, config())
        val upstreamCorrelation = requireNotNull(standIn.next()).header("dp-correlation-id")
        Thread.sleep(100)
        val line = lines().single()
        assertThat(line).matches(
            "^\\{\"route\":\"config\",\"dashboard\":\"$UUID_A\",\"status\":200,\"ms\":\\d+,\"bytes\":11," +
                "\"correlation\":\"$upstreamCorrelation\",\"left\":false}$",
        )
    }

    @Test
    fun `R24 a refusal is logged with its status, and a browser that left is logged as left`() {
        Browser.get(relay.port, config(), emptyList())
        Browser.get(relay.port, "/nowhere")
        standIn.behavior = { _, x ->
            x.startChunked(200, StandIn.EVENT_STREAM)
            x.chunk(": open\n\n")
            x.awaitClosedByRelay(5_000)
        }
        Browser(relay.port).use { browser ->
            browser.send("POST", visualizations(), Browser.SIGNED_IN, "{}".toByteArray())
            browser.head()
            browser.nextChunk()
        }
        Thread.sleep(500)
        val all = lines()
        assertThat(all).hasSize(3)
        assertThat(all[0]).contains("\"route\":\"config\"", "\"status\":401", "\"left\":false")
        assertThat(all[1]).contains("\"route\":null", "\"dashboard\":null", "\"status\":404")
        assertThat(all[2]).contains("\"route\":\"visualizations\"", "\"status\":200", "\"left\":true")
    }

    @Test
    fun `D9 R24 no log line of any logger carries the key, a body or the upstream's text`() {
        standIn.behavior = { _, x -> x.respond(500, StandIn.JSON, "{\"error\":{\"message\":\"upstream secret text\"}}") }
        Browser.get(relay.port, config())
        Browser.post(relay.port, visualizations(), "{\"selection\":\"private value\"}")
        Browser.get(relay.port, config(), emptyList())
        Thread.sleep(100)
        val text = everything.list.joinToString("\n") { it.formattedMessage + (it.throwableProxy?.message ?: "") }
        assertThat(text).isNotEmpty().doesNotContain(KEY).doesNotContain("upstream secret text").doesNotContain("private value")
    }

    @Test
    fun `1124 the end user's id reaches the upstream and no log line of any logger`() {
        val person = "person-END-USER-MARKER-5c1e"
        Browser.get(relay.port, config(), listOf("x-example-user" to person))
        Browser.post(relay.port, visualizations(), "{}", listOf("x-example-user" to person, "content-type" to "application/json"))
        Thread.sleep(100)
        assertThat(standIn.drain(100).map { it.header("dp-end-user-id") }).containsExactly(person, person)
        val text = everything.list.joinToString("\n") { it.formattedMessage + (it.throwableProxy?.message ?: "") }
        assertThat(lines()).hasSize(2)
        assertThat(text).isNotEmpty().doesNotContain(person)
    }

    @Test
    fun `R6 D9 the settings never print the key`() {
        val settings = relay.bean(RelaySettings::class.java)
        assertThat(settings.toString()).doesNotContain(KEY)
        assertThat(relay.bean(RelayProperties::class.java).toString()).doesNotContain(KEY)
        assertThat(settings.key.toString()).isEqualTo("DashboardKey(****)")
    }

    @Test
    fun `R6 a start with a missing or invalid setting fails, naming the setting and never a value`() {
        val good =
            mapOf(
                "DP_BASE_URL" to "http://127.0.0.1:9",
                "DASHBOARD_KEY" to KEY,
                "RELAY_SIGN_IN" to "header",
                "RELAY_ALLOWED_DASHBOARDS" to "*",
            )
        val cases =
            listOf(
                "DASHBOARD_KEY" to (good - "DASHBOARD_KEY"),
                "DP_BASE_URL" to (good + ("DP_BASE_URL" to "ftp://$KEY@host")),
                "RELAY_SIGN_IN" to (good + ("RELAY_SIGN_IN" to KEY)),
                "RELAY_ALLOWED_DASHBOARDS" to (good + ("RELAY_ALLOWED_DASHBOARDS" to KEY)),
                "RELAY_MAX_STREAMS" to (good + ("RELAY_MAX_STREAMS" to "0")),
                "RELAY_BASE_PATH" to (good + ("RELAY_BASE_PATH" to "/dp/../x")),
                "RELAY_CLIENT_FILES" to (good + ("RELAY_CLIENT_FILES" to "yes")),
            )
        for ((setting, env) in cases) {
            val (exit, output) = start(env)
            assertThat(exit).describedAs(setting).isNotZero()
            assertThat(output).describedAs(setting).contains("$setting is missing or invalid").doesNotContain(KEY)
        }
    }

    /** Starts the example as a team would, from the environment, in a process of its own; its exit code and output. */
    private fun start(env: Map<String, String>): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val builder =
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "com.example.dashboardrelay.RelayApplicationKt")
                .redirectErrorStream(true)
        val log = Files.createTempFile("relay-start", ".log")
        builder.redirectOutput(log.toFile())
        builder.environment().keys.removeIf { it == "DASHBOARD_KEY" || it == "DP_BASE_URL" || it.startsWith("RELAY_") }
        builder.environment().putAll(env + ("PORT" to "0") + ("SERVER_ADDRESS" to "127.0.0.1"))
        val process = builder.start()
        if (!process.waitFor(60, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        return process.exitValue() to Files.readString(log)
    }
}
