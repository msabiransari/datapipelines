package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.URI
import java.sql.DriverManager
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * **The relay the #1135 r3 datasource observations rest on, observed itself** ([PgWireObserver]): a statement sent
 * through it is recorded with its text, type OID and bound value; one sent straight to the server is not (it observes
 * exactly its own traffic); a statement pgjdbc has promoted to a named server-side statement (after its prepare
 * threshold, when `Parse` is no longer re-sent) still carries its text; a held statement does not reach the server until
 * released.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PgWireObserverTest {
    private val source = SharedE2e.scratchDatabase("pgwire_observer")
    private val upstream = URI(source.jdbcUrl.removePrefix("jdbc:"))
    private val observer = PgWireObserver(upstream.host, upstream.port)

    @AfterAll
    fun close() = observer.close()

    @Test
    fun `a typed bind through the relay is recorded with its text, its varchar OID and its value`() {
        val mark = observer.mark()
        relayed().use { connection ->
            connection.prepareStatement("SELECT CAST(? AS TEXT) AS v").use { statement ->
                statement.setString(1, "OBSERVED-VALUE-31")
                statement.executeQuery().use { it.next() shouldBe true }
            }
        }
        val seen = observer.since(mark).single { "AS v" in it.sql }
        seen.sql shouldContain "CAST(\$1 AS TEXT)"
        seen.parameterTypes shouldBe listOf(PgWireObserver.VARCHAR_OID)
        seen.values shouldBe listOf("OBSERVED-VALUE-31")
    }

    @Test
    fun `a statement sent straight to the server is not recorded - the relay observes exactly its own traffic`() {
        val mark = observer.mark()
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { it.executeQuery("SELECT 'DIRECT-ONLY-77' AS d").use { rs -> rs.next() } }
        }
        observer.since(mark).filter { "DIRECT-ONLY-77" in it.sql } shouldBe emptyList()
        // Non-vacuity: the same statement through the relay is seen.
        relayed().use { connection ->
            connection.createStatement().use { it.executeQuery("SELECT 'DIRECT-ONLY-77' AS d").use { rs -> rs.next() } }
        }
        observer.since(mark).count { "DIRECT-ONLY-77" in it.sql } shouldBe 1
    }

    @Test
    fun `a statement past the prepare threshold still carries its text on every execution`() {
        val mark = observer.mark()
        relayed().use { connection ->
            connection.prepareStatement("SELECT CAST(? AS TEXT) AS repeated").use { statement ->
                repeat(EXECUTIONS) { index ->
                    statement.setString(1, "R$index")
                    statement.executeQuery().use { it.next() }
                }
            }
        }
        val seen = observer.since(mark).filter { "AS repeated" in it.sql }
        seen.map { it.values.single() } shouldBe List(EXECUTIONS) { "R$it" }
    }

    @Test
    fun `a held statement reaches the server only when released`() {
        val hold = observer.hold { "HELD-STATEMENT-12" in it }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val result =
                pool.submit<String> {
                    relayed().use { connection ->
                        connection.createStatement().use { statement ->
                            statement.executeQuery("SELECT 'HELD-STATEMENT-12' AS h").use { rs ->
                                rs.next()
                                rs.getString(1)
                            }
                        }
                    }
                }
            hold.awaitHeld(WAIT_SECONDS) shouldBe true
            Thread.sleep(SETTLE_MILLIS)
            result.isDone shouldBe false
            hold.release()
            result.get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe "HELD-STATEMENT-12"
        } finally {
            hold.release()
            pool.shutdownNow()
        }
    }

    private fun relayed() = DriverManager.getConnection(observer.urlFor(source.jdbcUrl), source.username, source.password)

    private companion object {
        const val EXECUTIONS = 8
        const val WAIT_SECONDS = 20L
        const val SETTLE_MILLIS = 300L
    }
}
