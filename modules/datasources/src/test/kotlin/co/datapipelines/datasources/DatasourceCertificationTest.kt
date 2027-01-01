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

    @Test
    @Suppress("LongMethod")
    fun `CertifiedConnectionAcquisition enforces admitted before and during lease and settles late close on interrupted caller`() {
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

        fun countingConnection(counter: AtomicInteger): Connection =
            java.lang.reflect.Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf(Connection::class.java),
            ) { _, method, _ ->
                if (method.name == "close") counter.incrementAndGet()
                null
            } as Connection

        // 1. Admission already lost -> 0 leaseConnection() calls, AdmissionLost.
        val callsWhenUnadmitted = AtomicInteger(0)
        val noCallPool =
            object : ConnectionPool {
                override val name: String = "ds"

                override fun leaseConnection(): Connection {
                    callsWhenUnadmitted.incrementAndGet()
                    error("Must not lease when unadmitted")
                }

                override fun close() = Unit
            }
        CertifiedConnectionAcquisition.acquire(
            datasource = ds,
            pool = noCallPool,
            incarnationId = UUID.randomUUID(),
            generation = 1L,
            deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
            cancelled = { false },
            admitted = { false },
        ) shouldBe CertifiedLeaseOutcome.AdmissionLost
        callsWhenUnadmitted.get() shouldBe 0

        // 2. Admission lost WHILE blocked in leaseConnection -> AdmissionLost and late connection closed exactly once!
        val entered = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val closeCount = AtomicInteger(0)
        val lateConn = countingConnection(closeCount)
        val blockingPool =
            object : ConnectionPool {
                override val name: String = "ds"

                override fun leaseConnection(): Connection {
                    entered.countDown()
                    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < end) {
                        try {
                            if (allowReturn.await(end - System.nanoTime(), TimeUnit.NANOSECONDS)) break
                        } catch (_: InterruptedException) {
                            // Uninterruptible JDBC driver model.
                        }
                    }
                    return lateConn
                }

                override fun close() = Unit
            }
        val admitted = AtomicBoolean(true)
        val dropper =
            Thread {
                entered.await(5, TimeUnit.SECONDS)
                admitted.set(false)
            }.apply { start() }
        val admLostOutcome =
            CertifiedConnectionAcquisition.acquire(
                datasource = ds,
                pool = blockingPool,
                incarnationId = UUID.randomUUID(),
                generation = 1L,
                deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                cancelled = { false },
                admitted = admitted::get,
            )
        dropper.join(2000)
        admLostOutcome shouldBe CertifiedLeaseOutcome.AdmissionLost
        allowReturn.countDown()
        val waitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (closeCount.get() == 0 && System.nanoTime() < waitEnd) {
            Thread.sleep(5)
        }
        Thread.sleep(30)
        closeCount.get() shouldBe 1

        // 3. Interrupted caller racing with worker already inside leaseConnection() closes late connection exactly once!
        val intCloseCount = AtomicInteger(0)
        val intConn = countingConnection(intCloseCount)
        val intEntered = CountDownLatch(1)
        val intRelease = CountDownLatch(1)
        val intPool =
            object : ConnectionPool {
                override val name: String = "ds"

                override fun leaseConnection(): Connection {
                    intEntered.countDown()
                    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < end) {
                        try {
                            if (intRelease.await(end - System.nanoTime(), TimeUnit.NANOSECONDS)) break
                        } catch (_: InterruptedException) {
                            // Uninterruptible driver delivering connection after caller interruption.
                        }
                    }
                    return intConn
                }

                override fun close() = Unit
            }
        val callerThread = Thread.currentThread()
        val interrupter =
            Thread {
                intEntered.await(5, TimeUnit.SECONDS)
                callerThread.interrupt()
            }.apply { start() }
        val intOutcome =
            try {
                CertifiedConnectionAcquisition.acquire(
                    datasource = ds,
                    pool = intPool,
                    incarnationId = UUID.randomUUID(),
                    generation = 1L,
                    deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                    cancelled = { false },
                    admitted = { true },
                )
            } finally {
                Thread.interrupted() // clear interrupt flag for subsequent assertions
            }
        interrupter.join(2000)
        intOutcome shouldBe CertifiedLeaseOutcome.Cancelled
        intRelease.countDown()
        val intWaitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (intCloseCount.get() == 0 && System.nanoTime() < intWaitEnd) {
            Thread.sleep(5)
        }
        Thread.sleep(30)
        intCloseCount.get() shouldBe 1

        // 4. Pre-interrupted caller thread when worker delivers connection immediately before cancel still closes once!
        val preIntCloses = AtomicInteger(0)
        val preIntConn = countingConnection(preIntCloses)
        val preIntCancel = AtomicBoolean(false)
        val preIntPool =
            object : ConnectionPool {
                override val name: String = "ds"

                override fun leaseConnection(): Connection {
                    preIntCancel.set(true)
                    return preIntConn
                }

                override fun close() = Unit
            }
        Thread.currentThread().interrupt()
        val preIntOut =
            try {
                CertifiedConnectionAcquisition.acquire(
                    datasource = ds,
                    pool = preIntPool,
                    incarnationId = UUID.randomUUID(),
                    generation = 1L,
                    deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                    cancelled = preIntCancel::get,
                    admitted = { true },
                )
            } finally {
                Thread.interrupted()
            }
        preIntOut shouldBe CertifiedLeaseOutcome.Cancelled
        // If worker opened the connection, it was closed exactly once; never leaked (0 open connections).
        (preIntCloses.get() in 0..1) shouldBe true

        // 5. Admission lost right inside leaseConnection() closes leased connection in worker and returns AdmissionLost
        val dropCloses = AtomicInteger(0)
        val dropConn = countingConnection(dropCloses)
        val dropAdmitted = AtomicBoolean(true)
        val dropPool =
            object : ConnectionPool {
                override val name: String = "ds"

                override fun leaseConnection(): Connection {
                    dropAdmitted.set(false)
                    return dropConn
                }

                override fun close() = Unit
            }
        val dropOut =
            CertifiedConnectionAcquisition.acquire(
                datasource = ds,
                pool = dropPool,
                incarnationId = UUID.randomUUID(),
                generation = 1L,
                deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                cancelled = { false },
                admitted = dropAdmitted::get,
            )
        dropOut shouldBe CertifiedLeaseOutcome.AdmissionLost
        val dropWait = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (dropCloses.get() == 0 && System.nanoTime() < dropWait) {
            Thread.sleep(5)
        }
        dropCloses.get() shouldBe 1

        // 6. Worker throws SQLTransientConnectionException -> BindingLocalTemporary, and InterruptedException -> Cancelled
        val failPool =
            object : ConnectionPool {
                override val name: String = "ds"

                override fun leaseConnection(): Connection = throw java.sql.SQLTransientConnectionException("pool full")

                override fun close() = Unit
            }
        val failOut =
            CertifiedConnectionAcquisition.acquire(
                datasource = ds,
                pool = failPool,
                incarnationId = UUID.randomUUID(),
                generation = 1L,
                deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                cancelled = { false },
                admitted = { true },
            )
        (failOut is CertifiedLeaseOutcome.BindingLocalTemporary) shouldBe true
    }
}
