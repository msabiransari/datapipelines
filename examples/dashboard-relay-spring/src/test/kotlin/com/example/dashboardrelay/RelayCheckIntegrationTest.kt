package com.example.dashboardrelay

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.isRegularFile
import kotlin.io.path.walk

/**
 * The checking tool (examples/dashboard-relay-check/check.mjs) against this relay, in its full profile, with the
 * relay's observation records (docs/dashboard-relay.md section 13; the tool's README, "Profiles"). This is the
 * transport conformance of the configured relay; the relay's refusals and access decisions are the other test classes'
 * (the tool prints them MANUAL).
 *
 * Each round is judged from the tool's JSON by [RelayCheckJudge] (neither can exit 0, by the tool's design). Node, the
 * tool and openssl are required here; the one skip is the explicit switch for a copy of this folder outside the
 * repository ([RelayCheckPrerequisites]).
 */
@Tag("relay-check")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RelayCheckIntegrationTest {
    private val checkDir = Path.of(System.getProperty("relay.check.dir", "../dashboard-relay-check"))
    private val work: Path = Files.createTempDirectory("relay-check")
    private val json = JsonMapper.builder().build()

    @BeforeAll
    fun prerequisites() {
        val node = runCatching { exec(listOf("node", "--version"), work.resolve("node.txt"), emptyMap(), 30).second }.getOrNull()
        val major = node?.trim()?.removePrefix("v")?.substringBefore('.')?.toIntOrNull()
        val decision =
            RelayCheckPrerequisites.decide(
                standalone = RelayCheckPrerequisites.standalone,
                toolPresent = Files.exists(checkDir.resolve("check.mjs")),
                nodeMajor = major,
                opensslPresent = TestCertificates.opensslPresent,
            )
        when (decision) {
            RelayCheckPrerequisites.Decision.Run -> Unit
            is RelayCheckPrerequisites.Decision.Skip -> Assumptions.abort<Unit>(decision.reason)
            is RelayCheckPrerequisites.Decision.Fail -> error(decision.message)
        }
    }

    @Test
    fun `round A, the full profile with observations, both certificates, the files and the origin`() {
        val obs = work.resolve("obs-a")
        val build = buildIdentity()
        exec(listOf("node", check(), "--print-setup", "--observations", obs.toString(), "--relay-build", build), work.resolve("setup-a.txt"), FULL, 60)
        val runId = json.readTree(obs.resolve("manifest.json").toFile()).get("run_id").stringValue()
        val standInPort = freePort()
        val trusted = TestCertificates.trusted
        val untrusted = TestCertificates.untrusted
        val env =
            relayEnv(freePort(), "https://127.0.0.1:$standInPort") +
                mapOf(
                    "RELAY_UPSTREAM_CA_FILE" to trusted.cert.toString(),
                    "RELAY_OBSERVATIONS" to obs.toString(),
                    "RELAY_RUN_ID" to runId,
                    "RELAY_OBSERVATIONS_BUILD" to build,
                )
        val report =
            withRelay(env, work.resolve("relay-a.log")) { port, log ->
                runCheck(
                    "round-a",
                    listOf(
                        "--relay", "http://127.0.0.1:$port", "--stand-in-port", "$standInPort",
                        "--sign-in-header", "X-Example-User: person-1", "--second-sign-in-header", "X-Example-User: person-2",
                        "--log", log.toString(), "--origin", ORIGIN, "--expect-client-files", "--slow", "--observations", obs.toString(), "--relay-build", build,
                        "--stand-in-tls-cert", trusted.cert.toString(), "--stand-in-tls-key", trusted.key.toString(),
                        "--stand-in-tls-untrusted-cert", untrusted.cert.toString(),
                        "--stand-in-tls-untrusted-key", untrusted.key.toString(), "--json",
                    ),
                    ROUND_A_SECONDS,
                )
            }
        assertThat(RelayCheckJudge.roundA(report)).describedAs("round A refused").isEmpty()
    }

    @Test
    fun `round B, the connect limit against the tool's pending listener`() {
        val obs = work.resolve("obs-b")
        Files.createDirectories(obs)
        val build = buildIdentity()
        val runId = UUID.randomUUID().toString()
        // The probe owes exactly R9.connect-timer, so its manifest schedules that case alone (the tool's own self-test
        // does the same); --print-setup schedules the three cases of round A.
        Files.writeString(
            obs.resolve("manifest.json"),
            "{\"schema_version\":1,\"run_id\":\"$runId\",\"expected_build\":\"$build\",\"created_at\":\"${java.time.Instant.now()}\"," +
                "\"status\":\"new\",\"schedule\":[{\"case\":\"R9.connect-timer\"}]}\n",
        )
        val pendingPort = freePort()
        val env =
            relayEnv(freePort(), "http://127.0.0.1:$pendingPort") +
                mapOf("RELAY_OBSERVATIONS" to obs.toString(), "RELAY_RUN_ID" to runId, "RELAY_OBSERVATIONS_BUILD" to build)
        val report =
            withRelay(env, work.resolve("relay-b.log")) { port, log ->
                runCheck(
                    "round-b",
                    listOf(
                        "--relay", "http://127.0.0.1:$port", "--stand-in-port", "${freePort()}",
                        "--sign-in-header", "X-Example-User: person-1", "--log", log.toString(),
                        "--expect-pending-connect", "$pendingPort", "--observations", obs.toString(), "--relay-build", build, "--json",
                    ),
                    ROUND_B_SECONDS,
                )
            }
        assertThat(RelayCheckJudge.roundB(report)).describedAs("round B refused").isEmpty()
    }

    // ------------------------------------------------------------------------------------------------ the parts

    private fun relayEnv(
        port: Int,
        upstream: String,
    ) = mapOf(
        "DP_BASE_URL" to upstream,
        "DASHBOARD_KEY" to FAKE_KEY,
        "RELAY_SIGN_IN" to "header",
        "RELAY_ALLOWED_DASHBOARDS" to "*",
        "RELAY_CLIENT_FILES" to "on",
        "RELAY_ALLOWED_ORIGIN" to ORIGIN,
        "PORT" to "$port",
        "SERVER_ADDRESS" to "127.0.0.1",
    )

    /** Starts the instrumented relay in a process of its own, its standard output the log the tool reads (R24). */
    private fun <T> withRelay(
        env: Map<String, String>,
        log: Path,
        body: (Int, Path) -> T,
    ): T {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val builder =
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "com.example.dashboardrelay.InstrumentedRelay")
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
        builder.environment().keys.removeIf { it == "DASHBOARD_KEY" || it == "DP_BASE_URL" || it.startsWith("RELAY_") }
        builder.environment().putAll(env)
        val process = builder.start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STARTUP_SECONDS)
            while (!STARTED.containsMatchIn(Files.readString(log))) {
                check(process.isAlive && System.nanoTime() < deadline) { "the relay did not start:\n${Files.readString(log)}" }
                Thread.sleep(POLL_MS)
            }
            return body(env.getValue("PORT").toInt(), log)
        } finally {
            process.destroy()
            if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    private fun runCheck(
        name: String,
        args: List<String>,
        seconds: Long,
    ): JsonNode {
        val out = work.resolve("$name.json")
        val (exit, text) = exec(listOf("node", check()) + args, out, FULL, seconds)
        val start = text.indexOf('{')
        check(start >= 0) { "$name: no JSON from the tool (exit $exit):\n$text" }
        return json.readTree(text.substring(start))
    }

    private fun exec(
        command: List<String>,
        output: Path,
        env: Map<String, String>,
        seconds: Long,
    ): Pair<Int, String> {
        val builder = ProcessBuilder(command).redirectOutput(output.toFile()).redirectError(output.resolveSibling("${output.fileName}.err").toFile())
        builder.environment().putAll(env)
        val process = builder.start()
        if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor()
            error("${command.take(2)} did not finish in $seconds s")
        }
        return process.exitValue() to Files.readString(output)
    }

    private fun check() = checkDir.resolve("check.mjs").toAbsolutePath().toString()

    /** The build the records claim: the SHA-256 of the relay's compiled classes. */
    private fun buildIdentity(): String {
        val classes = Path.of(RelayFilter::class.java.protectionDomain.codeSource.location.toURI())
        val digest = MessageDigest.getInstance("SHA-256")
        classes.walk().filter { it.isRegularFile() }.sorted().forEach { digest.update(Files.readAllBytes(it)) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun freePort(): Int = ServerSocket(0, 1, StandIn.LOOPBACK).use { it.localPort }

    private companion object {
        const val ORIGIN = "https://page.example"
        const val FAKE_KEY = "relay-check-fake-key"
        const val STARTUP_SECONDS = 60L
        const val POLL_MS = 200L
        const val ROUND_A_SECONDS = 900L
        const val ROUND_B_SECONDS = 180L
        val FULL = mapOf("RELAY_CHECK_PROFILE" to "full")
        val STARTED = Regex("Started \\w+ in ")
    }
}
