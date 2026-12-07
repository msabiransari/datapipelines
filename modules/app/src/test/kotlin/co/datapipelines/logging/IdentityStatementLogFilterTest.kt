package co.datapipelines.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import co.datapipelines.datasources.IdentityStatementScope
import co.datapipelines.logcapture.SnapshotListAppender
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.slf4j.bridge.SLF4JBridgeHandler
import org.w3c.dom.Element
import java.sql.SQLException
import javax.xml.parsers.DocumentBuilderFactory
import java.util.logging.Level as JulLevel
import java.util.logging.Logger as JulLogger

/**
 * #1135 r4 F3 — [IdentityStatementLogFilter] on the application's real Logback context, with the JUL bridge installed
 * the way Spring Boot's Logback system installs it: inside [IdentityStatementScope] the PostgreSQL driver's JUL `FINEST`
 * protocol line and Hikari's broken-connection WARN are refused before they reach an appender, whatever level they were
 * enabled at, while the product's own loggers and spring-jdbc's binder keep logging. Every refusal has a positive control:
 * the same event, logged outside the window, reaches the same appender.
 */
class IdentityStatementLogFilterTest {
    private val context = LoggerFactory.getILoggerFactory() as LoggerContext
    private val root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    private val filter = IdentityStatementLogFilter().also { it.context = context }
    private val appender = SnapshotListAppender()
    private val julDriver = JulLogger.getLogger(PG_LOGGER)
    private val previous = mutableMapOf<Logger, Level?>()
    private var julPrevious: JulLevel? = null

    @BeforeEach
    fun install() {
        filter.start()
        context.addTurboFilter(filter)
        root.addAppender(appender)
        SLF4JBridgeHandler.removeHandlersForRootLogger()
        SLF4JBridgeHandler.install()
        julPrevious = julDriver.level
        julDriver.level = JulLevel.FINEST
        listOf(PG_LOGGER, HIKARI_LOGGER, PRODUCT_LOGGER, BINDER_LOGGER).forEach { name ->
            context.getLogger(name).let { logger ->
                previous[logger] = logger.level
                logger.level = Level.TRACE
            }
        }
    }

    @AfterEach
    fun remove() {
        context.turboFilterList.remove(filter)
        root.detachAppender(appender)
        SLF4JBridgeHandler.uninstall()
        julDriver.level = julPrevious
        previous.forEach { (logger, level) -> logger.level = level }
    }

    @Test
    fun `inside the window the driver's JUL protocol line is refused - outside it the same line is logged`() {
        julDriver.finest(" FE=> Bind(stmt=null,portal=null,\$1=<'PLAIN-JUL-3c1'>)")
        IdentityStatementScope.around(identity = true) { julDriver.finest(" FE=> Bind(stmt=null,portal=null,\$1=<'IDENTITY-JUL-8a2'>)") }
        val messages = appender.messages()
        withClue("positive control: the bridge carries the driver's FINEST line to the application's appender") {
            messages.any { "PLAIN-JUL-3c1" in it } shouldBe true
        }
        withClue("the identity-bearing statement's driver line never reaches it") {
            messages.none { "IDENTITY-JUL-8a2" in it } shouldBe true
        }
    }

    @Test
    fun `inside the window the pool's broken-connection WARN with its raw exception is refused`() {
        val hikari = LoggerFactory.getLogger(HIKARI_LOGGER)
        hikari.warn("Connection marked as broken because of SQLSTATE(08006)", SQLException("PLAIN-HIKARI-4e0", "08006"))
        IdentityStatementScope.around(identity = true) {
            hikari.warn("Connection marked as broken because of SQLSTATE(08006)", SQLException("IDENTITY-HIKARI-1f3", "08006"))
        }
        val thrown = appender.events().mapNotNull { it.throwableProxy?.message }
        withClue("positive control: the WARN and its exception reach the appender outside the window") {
            thrown shouldContain "PLAIN-HIKARI-4e0"
        }
        withClue("inside the window the WARN never reaches it") { thrown shouldNotContain "IDENTITY-HIKARI-1f3" }
    }

    @Test
    fun `inside the window the product's loggers and the binder keep logging - outside it nothing is refused`() {
        IdentityStatementScope.around(identity = true) {
            LoggerFactory.getLogger(PRODUCT_LOGGER).warn("PRODUCT-LINE-2b9")
            LoggerFactory.getLogger(BINDER_LOGGER).trace("BINDER-LINE-5d4")
        }
        IdentityStatementScope.around(identity = false) { LoggerFactory.getLogger(HIKARI_LOGGER).warn("UNSCOPED-LINE-6c8") }
        appender.messages() shouldContain "PRODUCT-LINE-2b9"
        appender.messages() shouldContain "BINDER-LINE-5d4"
        appender.messages() shouldContain "UNSCOPED-LINE-6c8"
    }

    @Test
    fun `a nested window keeps the outer one open, and the thread leaves none behind`() {
        IdentityStatementScope.around(identity = true) {
            IdentityStatementScope.around(identity = true) { IdentityStatementScope.active shouldBe true }
            IdentityStatementScope.active shouldBe true
        }
        IdentityStatementScope.active shouldBe false
        IdentityStatementLogFilter.admitted("co.datapipelines.parameters.SelectorRunner") shouldBe true
        IdentityStatementLogFilter.admitted("co.datapipelinesX.Other") shouldBe false
        IdentityStatementLogFilter.admitted("org.postgresql.core.v3.QueryExecutorImpl") shouldBe false
    }

    @Test
    fun `the application's logging configuration declares the filter`() {
        val stream = requireNotNull(javaClass.classLoader.getResourceAsStream("logback-spring.xml")) { "logback-spring.xml" }
        val document = stream.use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
        val filters = document.getElementsByTagName("turboFilter")
        val classes = (0 until filters.length).map { (filters.item(it) as Element).getAttribute("class") }
        classes shouldBe listOf(IdentityStatementLogFilter::class.java.name)
    }

    private companion object {
        const val PG_LOGGER = "org.postgresql.core.v3.QueryExecutorImpl"
        const val HIKARI_LOGGER = "com.zaxxer.hikari.pool.ProxyConnection"
        const val PRODUCT_LOGGER = "co.datapipelines.parameters.SelectorRunner"
        const val BINDER_LOGGER = "org.springframework.jdbc.core.StatementCreatorUtils"
    }
}
