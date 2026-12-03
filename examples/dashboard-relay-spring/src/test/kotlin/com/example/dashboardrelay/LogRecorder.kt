package com.example.dashboardrelay

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/**
 * The request logger's lines and the relay's own warnings, each on an appender of its own (outside Spring the request
 * logger is additive, so one appender on both would see each request line twice). Read under each appender's own lock,
 * which logback holds while it appends from the relay's loop. Spring's start resets logback and detaches every
 * appender: a test that starts the relay calls [attach] after it.
 */
class LogRecorder : AutoCloseable {
    private val requests = LoggerFactory.getLogger(RequestLog.LOGGER) as Logger
    private val relay = LoggerFactory.getLogger(RELAY_LOGGER) as Logger
    private val requestLines = ListAppender<ILoggingEvent>()
    private val relayLines = ListAppender<ILoggingEvent>()

    init {
        attach()
    }

    fun attach() {
        for ((logger, appender) in listOf(requests to requestLines, relay to relayLines)) {
            if (!appender.isStarted) appender.start()
            if (!logger.isAttached(appender)) logger.addAppender(appender)
        }
    }

    /** The request log's lines, in order. */
    fun lines(): List<String> = read(requestLines).filter { it.loggerName == RequestLog.LOGGER }.map { it.formattedMessage }

    /** The relay's own warnings: the logger named [RELAY_LOGGER] at WARN, in order. */
    fun warnings(): List<String> =
        read(relayLines).filter { it.loggerName == RELAY_LOGGER && it.level == Level.WARN }.map { it.formattedMessage }

    fun clear() {
        synchronized(requestLines) { requestLines.list.clear() }
        synchronized(relayLines) { relayLines.list.clear() }
    }

    override fun close() {
        requests.detachAppender(requestLines)
        relay.detachAppender(relayLines)
    }

    private fun read(appender: ListAppender<ILoggingEvent>): List<ILoggingEvent> = synchronized(appender) { appender.list.toList() }

    companion object {
        /** The relay's own logger, for what is not the request line: a settlement step that failed, a release not reported. */
        const val RELAY_LOGGER = "dashboard.relay"
    }
}
