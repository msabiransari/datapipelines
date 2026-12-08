package co.datapipelines.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.classic.util.ContextInitializer
import co.datapipelines.datasources.CredentialKind
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceProperties
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.IdentityBind
import co.datapipelines.datasources.IdentityStatementScope
import co.datapipelines.datasources.ReadOnlyStatementLease
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.logcapture.SnapshotListAppender
import co.datapipelines.typesystem.Dialect
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.logging.LoggingInitializationContext
import org.springframework.boot.logging.LoggingSystem
import org.springframework.core.env.StandardEnvironment
import org.springframework.jdbc.core.JdbcTemplate
import java.io.PrintWriter
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.logging.Logger
import javax.sql.DataSource
import java.util.logging.Level as JulLevel

/**
 * #1135 r4 F3 — the pool's conditional sink at its actual boundary. When a statement fails with a connection-family
 * SQLState, Hikari's `ProxyConnection` marks the connection broken and logs a WARN carrying the raw `SQLException`; a
 * driver whose error text quotes a bound value would put that value in the application's log. The route never fails
 * that way on the fixture database, so this guard drives the real read-only lease through a real Hikari pool over a
 * fixture driver that fails every execution with `08006` and quotes the values it was bound.
 *
 * The application's logging is the REAL configuration: Spring Boot's Logback system initialised from the packaged
 * `logback-spring.xml` (and the JUL bridge it installs), with a capture appender on the root logger. Positive control: a
 * statement without an identity fails the same way and its WARN, exception and quoted value reach the capture. The guard:
 * the identity-bearing statement fails with the same classification and no captured event carries its identity.
 */
class IdentityPoolWarningBoundaryTest {
    private val context = LoggerFactory.getILoggerFactory() as LoggerContext
    private val system = LoggingSystem.get(javaClass.classLoader)
    private val appender = SnapshotListAppender()
    private val fixtureDriver = FailingDataSource()
    private lateinit var hikari: HikariDataSource

    @BeforeEach
    fun configure() {
        system.beforeInitialize()
        system.initialize(LoggingInitializationContext(StandardEnvironment()), "classpath:logback-spring.xml", null)
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(appender)
        hikari =
            HikariDataSource(
                HikariConfig().apply {
                    poolName = "identity-boundary"
                    dataSource = fixtureDriver
                    maximumPoolSize = 1
                    initializationFailTimeout = -1
                },
            )
    }

    @AfterEach
    fun restore() {
        hikari.close()
        system.cleanUp()
        context.reset()
        ContextInitializer(context).autoConfig()
    }

    @Test
    fun `the pool's broken-connection warning carries an ordinary value but never the identity`() {
        val lease = ReadOnlyStatementLease(registry())
        val plain = runCatching { run(lease, PLAIN_MARKER) }.exceptionOrNull()
        val text = captured()
        withClue("positive control: the real configuration logs the pool's WARN with the raw exception and its value") {
            text shouldContain "marked as broken"
            text shouldContain PLAIN_MARKER
        }
        val identity = runCatching { run(lease, IdentityBind(IDENTITY_MARKER)) }.exceptionOrNull()
        withClue("the identity-bearing statement fails exactly as the ordinary one: ${identity?.javaClass}") {
            identity?.javaClass shouldBe plain?.javaClass
        }
        withClue("no application log event carries the identity") { captured() shouldNotContain IDENTITY_MARKER }
    }

    @Test
    fun `strict JDBC errors suppress Spring bind trace bridged driver text and pool exception text`() {
        withTrace {
            val jdbc = JdbcTemplate(hikari)
            val identity = IdentityStatementScope.aroundJdbc(protected = true) { failQuery(jdbc, IDENTITY_MARKER) }
            val protectedOutput = captured()
            val ordinary = failQuery(jdbc, PLAIN_MARKER)
            val ordinaryOutput = captured().removePrefix(protectedOutput)

            requireNotNull(identity).javaClass shouldBe requireNotNull(ordinary).javaClass
            protectedOutput shouldNotContain IDENTITY_MARKER
            ordinaryOutput shouldContain "parameter value [$PLAIN_MARKER]"
            ordinaryOutput shouldContain "driver executing [$PLAIN_MARKER]"
            ordinaryOutput shouldContain "marked as broken"
            ordinaryOutput shouldContain "java.sql.SQLException: An I/O error occurred while sending values [$PLAIN_MARKER]"
        }
    }

    @Test
    fun `successful JSON writes protect both the Spring bind and the driver's statement cleanup`() {
        withTrace {
            val jdbc = JdbcTemplate(hikari)
            val identityJson = """{"parameters":{"viewer":"$IDENTITY_MARKER"}}"""
            val ordinaryJson = """{"parameters":{"viewer":"$PLAIN_MARKER"}}"""
            val update = "UPDATE history SET payload_json = ?"

            val protectedCount = IdentityStatementScope.aroundJdbc(protected = true) { jdbc.update(update, identityJson) }
            val protectedValue = fixtureDriver.lastUpdatedValue
            val protectedOutput = captured()
            val ordinaryCount = jdbc.update(update, ordinaryJson)
            val ordinaryOutput = captured().removePrefix(protectedOutput)

            protectedCount shouldBe 1
            protectedValue shouldBe identityJson
            ordinaryCount shouldBe 1
            protectedOutput shouldNotContain IDENTITY_MARKER
            ordinaryOutput shouldContain "parameter value [$ordinaryJson]"
            ordinaryOutput shouldContain "driver updating [$ordinaryJson]"
            ordinaryOutput shouldContain "driver closing [$ordinaryJson]"
        }
    }

    private fun withTrace(block: () -> Unit) {
        val binder = context.getLogger("org.springframework.jdbc.core.StatementCreatorUtils")
        val driver = context.getLogger(DRIVER_LOG.name)
        val binderLevel = binder.level
        val driverLevel = driver.level
        val julLevel = DRIVER_LOG.level
        try {
            binder.level = Level.TRACE
            driver.level = Level.TRACE
            DRIVER_LOG.level = JulLevel.FINEST
            block()
        } finally {
            binder.level = binderLevel
            driver.level = driverLevel
            DRIVER_LOG.level = julLevel
        }
    }

    private fun failQuery(
        jdbc: JdbcTemplate,
        value: String,
    ): Throwable? = runCatching { jdbc.queryForObject("SELECT CAST(? AS TEXT) AS v", String::class.java, value) }.exceptionOrNull()

    private fun run(
        lease: ReadOnlyStatementLease,
        value: Any,
    ) = lease.open(datasource, "SELECT CAST(? AS TEXT) AS v", listOf(value), 10, 5).use { statement -> statement.query { it.next() } }

    private fun captured(): String =
        appender.events().joinToString("\n") { event ->
            event.formattedMessage + (event.throwableProxy?.let { "\n" + ThrowableProxyUtil.asString(it) } ?: "")
        }

    private fun registry(): DatasourceRegistry {
        val pool =
            object : ConnectionPool {
                override val name = datasource.name

                override fun leaseConnection(): Connection = hikari.connection

                override fun close() = Unit
            }
        return mockk<DatasourceRegistry>().also { every { it.poolFor(any()) } returns pool }
    }

    /** Simulates a driver that quotes its values in query failures, updates and statement cleanup. */
    private class FailingDataSource : DataSource {
        var lastUpdatedValue: Any? = null
            private set

        override fun getConnection(): Connection = connection()

        override fun getConnection(
            username: String?,
            password: String?,
        ): Connection = connection()

        private fun connection(): Connection =
            proxy(Connection::class.java) { method, _ ->
                when (method.name) {
                    "isValid" -> true
                    "prepareStatement" -> statement()
                    else -> null
                }
            }

        private fun statement(): PreparedStatement {
            val bound = mutableListOf<Any?>()
            return proxy(PreparedStatement::class.java) { method, args ->
                when (method.name) {
                    "setString", "setObject" -> {
                        bound += args?.getOrNull(1)
                    }

                    "executeQuery" -> {
                        DRIVER_LOG.finest("driver executing $bound")
                        throw SQLException("An I/O error occurred while sending values $bound", "08006")
                    }

                    "executeUpdate" -> {
                        lastUpdatedValue = bound.single()
                        DRIVER_LOG.finest("driver updating $bound")
                        return@proxy 1
                    }

                    "close" -> {
                        DRIVER_LOG.finest("driver closing $bound")
                    }
                }
                null
            }
        }

        override fun getLogWriter(): PrintWriter? = null

        override fun setLogWriter(out: PrintWriter?) = Unit

        override fun setLoginTimeout(seconds: Int) = Unit

        override fun getLoginTimeout(): Int = 0

        override fun getParentLogger(): Logger = Logger.getGlobal()

        override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("not a wrapper")

        override fun isWrapperFor(iface: Class<*>?): Boolean = false
    }

    private companion object {
        const val PLAIN_MARKER = "PLAIN-POOL-5a3"
        const val IDENTITY_MARKER = "IDENTITY-POOL-9c1"
        val DRIVER_LOG: Logger = Logger.getLogger("org.postgresql.core.v3.QueryExecutorImpl")

        val datasource =
            Datasource(
                name = "pool-boundary",
                displayName = "Pool boundary",
                dialect = Dialect.POSTGRES,
                jdbcUrl = "jdbc:postgresql://fixture.invalid/none",
                username = null,
                credentialKind = CredentialKind.NONE,
                secret = null,
                properties = DatasourceProperties(),
            )

        /**
         * A proxy of [type] whose methods answer through [answer]; identity methods answer as the object's own, and a
         * primitive return the answer leaves null is its zero.
         */
        @Suppress("UNCHECKED_CAST")
        fun <T> proxy(
            type: Class<T>,
            answer: (java.lang.reflect.Method, Array<out Any?>?) -> Any?,
        ): T =
            Proxy.newProxyInstance(
                type.classLoader,
                arrayOf(type),
                InvocationHandler { self, method, args ->
                    when (method.name) {
                        "hashCode" -> System.identityHashCode(self)
                        "equals" -> self === args?.getOrNull(0)
                        "toString" -> "fixture-${type.simpleName}"
                        else -> answer(method, args) ?: zero(method.returnType)
                    }
                },
            ) as T

        fun zero(type: Class<*>): Any? =
            when (type) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
    }
}
