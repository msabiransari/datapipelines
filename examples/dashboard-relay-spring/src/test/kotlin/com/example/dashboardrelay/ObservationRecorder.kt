@file:JvmName("InstrumentedRelay")

package com.example.dashboardrelay

import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The checking tool's observation records (examples/dashboard-relay-check/README.md, "The observation interchange"),
 * written from the relay's [RelayTaps] seam: one line in `records.jsonl` per relayed answer, its events in the order
 * they happened. This is test code: the shipped relay has no recorder, only the seam, which does nothing by default.
 *
 * The case token is read where the tool puts it: the `relay_check_case` member of a POST body, or an
 * `If-None-Match: relay-check-validator-<token>` on a file request.
 */
class ObservationRecorder(
    private val dir: Path,
    private val runId: String,
    private val build: String,
) : RelayTaps {
    override fun open(answer: TappedAnswer): RelayTap = Record(answer)

    private inner class Record(
        private val answer: TappedAnswer,
    ) : RelayTap {
        private val events = mutableListOf<Map<String, Any>>()
        private var written = false

        private fun event(
            ev: String,
            vararg fields: Pair<String, Any>,
        ) {
            events += linkedMapOf<String, Any>("seq" to events.size, "mono_ms" to System.nanoTime() / NANOS_PER_MILLI, "ev" to ev) + fields
        }

        override fun dialStart() = event("dial_start")

        override fun connected(dialMs: Long) = event("connected", "dial_ms" to dialMs)

        override fun tlsVerified() = event("tls_verified")

        override fun tlsRefused(code: String) = event("tls_refused", "code" to code)

        override fun headers() = event("headers")

        override fun readRequested() = event("read_requested")

        override fun readCompleted(bytes: Int) = event("read_completed", "bytes" to bytes)

        override fun readTerminal() = event("read_terminal")

        override fun writerPaused(retained: Long) = event("writer_paused", "retained" to retained)

        override fun writerProgress(retained: Long) = event("writer_progress", "retained" to retained)

        override fun writerResumed() = event("writer_resumed")

        override fun completed(
            readBytes: Long,
            writtenBytes: Long,
        ) = event("completed", "read_bytes" to readBytes, "written_bytes" to writtenBytes)

        override fun disconnected() = event("disconnected")

        override fun released(retained: Long) {
            if (written) return
            written = true
            event("released", "retained" to retained)
            val token = token()
            val record =
                linkedMapOf(
                    "schema_version" to 1,
                    "kind" to "relay-check-observation",
                    "run_id" to runId,
                    "build" to build,
                    "relay_port" to answer.relayPort,
                    "token" to token,
                    "case" to (token?.substringBefore(':') ?: ""),
                    "request_id" to "${answer.method} ${answer.relPath}",
                    "relay_base" to answer.relayBase,
                    "correlation_id" to answer.correlation,
                    "route" to answer.route,
                    "dashboard" to answer.dashboard,
                    "stream" to answer.stream,
                    "events" to events,
                    "at" to System.currentTimeMillis(),
                )
            val line = JSON.writeValueAsString(record) + "\n"
            synchronized(LOCK) {
                Files.writeString(dir.resolve("records.jsonl"), line, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            }
        }

        private fun token(): String? {
            VALIDATOR.matchEntire(answer.ifNoneMatch ?: "")?.let { return it.groupValues[1] }
            val body = answer.body ?: return null
            if (!body.toString(Charsets.UTF_8).contains("relay_check_case")) return null
            return runCatching { JSON.readTree(body).get("relay_check_case")?.stringValue() }.getOrNull()
        }
    }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
        private val JSON = JsonMapper.builder().build()
        private val LOCK = Any()
        private val VALIDATOR = Regex("^\"?relay-check-validator-(.+?)\"?$")

        /** The recorder the environment asks for (the reference's names), or null when it asks for none. */
        fun fromEnvironment(): ObservationRecorder? {
            val dir = System.getenv("RELAY_OBSERVATIONS")?.takeIf { it.isNotEmpty() } ?: return null
            return ObservationRecorder(Path.of(dir), System.getenv("RELAY_RUN_ID") ?: "", System.getenv("RELAY_OBSERVATIONS_BUILD") ?: "")
        }
    }
}

/**
 * The example started with its observation recorder, for the checking tool's instrumented rounds: the same application
 * as `RelayApplicationKt`, plus the recorder the environment names. Test code only.
 */
fun main(args: Array<String>) {
    val recorder = ObservationRecorder.fromEnvironment()
    org.springframework.boot.builder
        .SpringApplicationBuilder(RelayApplication::class.java)
        .initializers({ ctx -> if (recorder != null) ctx.beanFactory.registerSingleton("relayTaps", recorder) })
        .run(*args)
}
