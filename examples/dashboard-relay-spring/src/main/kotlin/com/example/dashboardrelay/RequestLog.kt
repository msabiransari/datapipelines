package com.example.dashboardrelay

import org.slf4j.LoggerFactory

/**
 * R24: one log line per request, as one JSON object, through SLF4J on the logger [LOGGER]: the route, the dashboard id,
 * the status, the duration, the bytes sent, the correlation id and whether the browser left. Never the key, a body, a
 * selection or the upstream's message text: the entry has no field that could hold them.
 */
class RequestLog {
    private val logger = LoggerFactory.getLogger(LOGGER)

    fun write(entry: LogEntry) {
        logger.info(entry.json())
    }

    companion object {
        /** The logger's name. `logback-spring.xml` writes it to standard output as bare JSON lines. */
        const val LOGGER = "dashboard.relay.requests"
    }
}

/** One request's log entry. Filled in as the request goes; written once, by the request's one ending. */
class LogEntry(
    val correlation: String,
    private val startNanos: Long = System.nanoTime(),
) {
    var route: String? = null
    var dashboard: String? = null
    var status: Int? = null
    var bytes: Long = 0
    var left: Boolean = false

    fun json(): String {
        val ms = (System.nanoTime() - startNanos) / NANOS_PER_MILLI
        return "{\"route\":${text(route)},\"dashboard\":${text(dashboard)},\"status\":${status ?: "null"}," +
            "\"ms\":$ms,\"bytes\":$bytes,\"correlation\":${text(correlation)},\"left\":$left}"
    }

    /** Every value here is a route name, a UUID or null: quoted as it is, never user text. */
    private fun text(value: String?): String = if (value == null) "null" else "\"$value\""

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
