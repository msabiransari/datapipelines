package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.typesystem.Dialect
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.SQLTransientConnectionException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DatasourceCertificationTest {
    @Test
    fun `late lease arriving after cancellation is closed exactly once by the single owner`() {
        val started = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val closeCount = AtomicInteger(0)
        val fakeConnection =
            java.lang.reflect.Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf(Connection::class.java),
            ) { _, method, _ ->
                if (method.name == "close") {
                    closeCount.incrementAndGet()
                    null
                } else {
                    null
                }
            } as Connection
        val pool =
            object : ConnectionPool {
                override val name: String = "ds"

                override fun leaseConnection(): Connection {
                    started.countDown()
                    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < end) {
                        try {
                            if (allowReturn.await(end - System.nanoTime(), TimeUnit.NANOSECONDS)) break
                        } catch (_: InterruptedException) {
                            // Model an uninterruptible JDBC driver that delivers a late lease after cancel.
                        }
                    }
                    return fakeConnection
                }

                override fun close() = Unit
            }
        val cancelled = AtomicBoolean(false)
        val ds =
            Datasource(
                name = "ds",
                displayName = "ds",
                dialect = Dialect.POSTGRES,
                jdbcUrl = "jdbc:postgresql://localhost:5432/db",
                username = "ro",
                credentialKind = CredentialKind.PASSWORD,
                secret = null,
            )
        val killer =
            Thread {
                started.await(5, TimeUnit.SECONDS)
                cancelled.set(true)
            }.apply { start() }
        val outcome =
            CertifiedConnectionAcquisition.acquire(
                datasource = ds,
                pool = pool,
                incarnationId = UUID.randomUUID(),
                generation = 1L,
                deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                cancelled = cancelled::get,
            )
        killer.join(2000)
        outcome shouldBe CertifiedLeaseOutcome.Cancelled
        allowReturn.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (closeCount.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        Thread.sleep(30)
        closeCount.get() shouldBe 1
    }

    @Test
    fun `early SQLTransientConnectionException before deadline returns BindingLocalTemporary`() {
        val pool =
            object : ConnectionPool {
                override val name: String = "ds"

                override fun leaseConnection(): Connection = throw SQLTransientConnectionException("Connection is not available")

                override fun close() = Unit
            }
        val ds =
            Datasource(
                name = "ds",
                displayName = "ds",
                dialect = Dialect.POSTGRES,
                jdbcUrl = "jdbc:postgresql://localhost:5432/db",
                username = "ro",
                credentialKind = CredentialKind.PASSWORD,
                secret = null,
            )
        val outcome =
            CertifiedConnectionAcquisition.acquire(
                datasource = ds,
                pool = pool,
                incarnationId = UUID.randomUUID(),
                generation = 1L,
                deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                cancelled = { false },
            )
        val temp = outcome.shouldBeInstanceOf<CertifiedLeaseOutcome.BindingLocalTemporary>()
        temp.cause.shouldBeInstanceOf<SQLTransientConnectionException>()
    }

    @Test
    fun `poolForIdentity hits on exact pair and retires superseded handle on generation or incarnation change`() {
        val inc1 = UUID.randomUUID()
        val inc2 = UUID.randomUUID()
        val retiredPools = mutableListOf<String>()
        val manager = ConnectionPoolManager()

        fun fakePool(
            tag: String,
            inc: UUID,
            gen: Long,
        ): ConnectionPool =
            object : ConnectionPool {
                override val name: String = "src"
                override val builtIncarnationId: UUID = inc
                override val builtGeneration: Long = gen

                override fun leaseConnection(): Connection = mockk(relaxed = true)

                override fun softEvict() {
                    retiredPools += tag
                }

                override fun close() = Unit
            }

        val builds = AtomicInteger(0)
        val first =
            manager.poolForIdentity("src", inc1, 1L) {
                builds.incrementAndGet()
                fakePool("p1", inc1, 1L)
            }
        first.retiredSuperseded shouldBe false
        builds.get() shouldBe 1

        // Exact hit: no rebuild, no retirement
        val hit =
            manager.poolForIdentity("src", inc1, 1L) {
                builds.incrementAndGet()
                fakePool("unexpected", inc1, 1L)
            }
        hit.pool shouldBe first.pool
        hit.retiredSuperseded shouldBe false
        builds.get() shouldBe 1

        // Generation bump: retires p1 and builds p2
        val bumped =
            manager.poolForIdentity("src", inc1, 2L) {
                builds.incrementAndGet()
                fakePool("p2", inc1, 2L)
            }
        bumped.retiredSuperseded shouldBe true
        retiredPools shouldBe listOf("p1")
        builds.get() shouldBe 2

        // Incarnation replacement: retires p2 and builds p3
        val replaced =
            manager.poolForIdentity("src", inc2, 1L) {
                builds.incrementAndGet()
                fakePool("p3", inc2, 1L)
            }
        replaced.retiredSuperseded shouldBe true
        retiredPools shouldBe listOf("p1", "p2")
        builds.get() shouldBe 3
        manager.close()
    }

    @Test
    fun `CertificationEventTracker discards superseded generations and rearms on certified observation`() {
        val tracker = CertificationEventTracker()
        val inc = UUID.randomUUID()
        tracker.recordMissing("my_source", inc, 1L)
        tracker.trackedMissingGenerations(inc) shouldBe setOf(1L)
        tracker.recordMissing("my_source", inc, 2L)
        tracker.trackedMissingGenerations(inc) shouldBe setOf(2L)
        tracker.recordCertified(inc, 2L)
        tracker.trackedMissingGenerations(inc) shouldBe emptySet()
    }
}
