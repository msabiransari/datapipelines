package co.datapipelines.web.config

import co.datapipelines.datasources.CredentialKind
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.PoolInvalidationPublisher
import co.datapipelines.datasources.pooling.PoolRetirementCause
import co.datapipelines.datasources.pooling.ProjectionRepairReadResult
import co.datapipelines.datasources.pooling.ProjectionRepairSnapshot
import co.datapipelines.datasources.pooling.ProjectionRepairSnapshotProvider
import co.datapipelines.logcapture.capturingLogs
import co.datapipelines.typesystem.Dialect
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.redis.connection.Message
import org.springframework.data.redis.connection.SubscriptionListener
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.charset.StandardCharsets
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * The two halves of §5.7's invalidation channel (050/R1), unit level: the publisher's payload
 * and failure policy, the subscriber's self-ignore and tolerance. The cross-instance behavior
 * those two produce together is the two-application-context E2E's job — nothing here proves
 * propagation.
 */
class DatasourceInvalidationChannelTest {
    private val mapper = jacksonObjectMapper()

    // ---------------------------------------------------------------------- publisher

    @Test
    fun `the publisher sends origin plus name on the shared channel`() {
        val redis = mockk<StringRedisTemplate>(relaxed = true)

        RedisPoolInvalidationPublisher(redis, mapper, instanceId = "A").publish("sales")

        verify {
            redis.convertAndSend(
                PoolInvalidationChannel.NAME,
                mapper.writeValueAsString(PoolInvalidationMessage(origin = "A", name = "sales")),
            )
        }
    }

    @Test
    fun `a Redis fault at publish is a WARN - the already-committed save never fails`() {
        val redis = mockk<StringRedisTemplate>()
        every { redis.convertAndSend(any<String>(), any<String>()) } throws DataAccessResourceFailureException("down")

        RedisPoolInvalidationPublisher(redis, mapper, instanceId = "A").publish("sales")

        // Reach here without exception = the contract held; nothing else to assert.
    }

    @Test
    fun `the publisher sends optional cause wire value and remains readable by old subscribers`() {
        val redis = mockk<StringRedisTemplate>(relaxed = true)
        val captured = slot<String>()

        RedisPoolInvalidationPublisher(redis, mapper, instanceId = "A")
            .publish("lake", PoolRetirementCause.PROJECTION_REPAIR)

        verify(exactly = 1) { redis.convertAndSend(PoolInvalidationChannel.NAME, capture(captured)) }
        captured.captured shouldBe """{"origin":"A","name":"lake","cause":"projection_repair"}"""
        val oldReaderResult = mapper.readValue(captured.captured, LegacyPoolInvalidationMessage::class.java)
        oldReaderResult shouldBe LegacyPoolInvalidationMessage(origin = "A", name = "lake")
    }

    @Test
    fun `legacy one-argument JVM methods exist on DatasourceRegistry and PoolInvalidationPublisher`() {
        val retire = DatasourceRegistry::class.java.getMethod("retirePool", String::class.java)
        val publish = PoolInvalidationPublisher::class.java.getMethod("publish", String::class.java)
        retire.returnType shouldBe Boolean::class.javaPrimitiveType
        publish.returnType shouldBe Void.TYPE

        val redis = mockk<StringRedisTemplate>(relaxed = true)
        val publisher: PoolInvalidationPublisher = RedisPoolInvalidationPublisher(redis, mapper, instanceId = "A")
        publish.invoke(publisher, "sales")
        verify(exactly = 1) {
            redis.convertAndSend(PoolInvalidationChannel.NAME, """{"origin":"A","name":"sales"}""")
        }
    }

    // ---------------------------------------------------------------------- subscriber

    private fun message(json: String): Message =
        mockk {
            every { body } returns json.toByteArray(StandardCharsets.UTF_8)
        }

    @Test
    fun `a foreign origin retires the named pool with peer_invalidation`() {
        val registry = mockk<DatasourceRegistry>()
        every { registry.retirePool("sales", PoolRetirementCause.PEER_INVALIDATION) } returns true

        DatasourceInvalidationListener(registry, mapper, instanceId = "B")
            .onMessage(message("""{"origin":"A","name":"sales"}"""), null)

        verify(exactly = 1) { registry.retirePool("sales", PoolRetirementCause.PEER_INVALIDATION) }
    }

    @Test
    fun `only exact projection_repair cause requests comparison and all other causes retire unconditionally`() {
        val snapshotProvider = ProjectionRepairSnapshotProvider { ProjectionRepairReadResult.Failed("unused") }
        val registry = mockk<DatasourceRegistry>()
        every {
            registry.retirePoolAfterProjectionRepair("lake", snapshotProvider, PoolRetirementCause.PEER_INVALIDATION)
        } returns false andThen true
        every { registry.retirePool("lake", PoolRetirementCause.PEER_INVALIDATION) } returns true

        val listener = DatasourceInvalidationListener(registry, mapper, instanceId = "B", snapshotProvider = snapshotProvider)

        val logs =
            capturingLogs {
                // Suppressed projection_repair -> no remote invalidation INFO log.
                listener.onMessage(message("""{"origin":"A","name":"lake","cause":"projection_repair"}"""), null)
                // Retired projection_repair -> logs remote invalidation and uses PEER_INVALIDATION cause.
                listener.onMessage(message("""{"origin":"A","name":"lake","cause":"projection_repair"}"""), null)
                // Non-projection causes (missing, null, wrong case, trailing space, unknown, other valid cause).
                listOf(
                    """{"origin":"A","name":"lake"}""",
                    """{"origin":"A","name":"lake","cause":null}""",
                    """{"origin":"A","name":"lake","cause":""}""",
                    """{"origin":"A","name":"lake","cause":"PROJECTION_REPAIR"}""",
                    """{"origin":"A","name":"lake","cause":"projection_repair "}""",
                    """{"origin":"A","name":"lake","cause":"unrecognized_cause"}""",
                    """{"origin":"A","name":"lake","cause":"pool_property_change"}""",
                    """{"origin":"A","name":"lake","cause":"datasource_deletion"}""",
                ).forEach { payload -> listener.onMessage(message(payload), null) }
            }

        verify(exactly = 2) {
            registry.retirePoolAfterProjectionRepair("lake", snapshotProvider, PoolRetirementCause.PEER_INVALIDATION)
        }
        verify(exactly = 8) { registry.retirePool("lake", PoolRetirementCause.PEER_INVALIDATION) }
        logs.count { it.contains("event=datasource.pool_invalidated_remotely") } shouldBe 9
    }

    @Test
    fun `the instance's own message is skipped - local retirement was synchronous`() {
        val registry = mockk<DatasourceRegistry>(relaxed = true)

        DatasourceInvalidationListener(registry, mapper, instanceId = "B")
            .onMessage(message("""{"origin":"B","name":"sales","cause":"projection_repair"}"""), null)

        verify(exactly = 0) { registry.retirePool(any()) }
        verify(exactly = 0) { registry.retirePool(any(), any()) }
        verify(exactly = 0) { registry.retirePoolAfterProjectionRepair(any(), any(), any()) }
    }

    @Test
    fun `a garbled payload is dropped without touching the subscription`() {
        val registry = mockk<DatasourceRegistry>(relaxed = true)

        DatasourceInvalidationListener(registry, mapper, instanceId = "B")
            .onMessage(message("not json at all"), null)

        verify(exactly = 0) { registry.retirePool(any()) }
        verify(exactly = 0) { registry.retirePool(any(), any()) }
        verify(exactly = 0) { registry.retirePoolAfterProjectionRepair(any(), any(), any()) }
    }

    @Test
    fun `unknown JSON fields do not break the parse - forwards-compat between versions`() {
        val registry = mockk<DatasourceRegistry>()
        every { registry.retirePool("sales", PoolRetirementCause.PEER_INVALIDATION) } returns false

        DatasourceInvalidationListener(registry, mapper, instanceId = "B")
            .onMessage(message("""{"origin":"A","name":"sales","futureField":1}"""), null)

        verify(exactly = 1) { registry.retirePool("sales", PoolRetirementCause.PEER_INVALIDATION) }
    }

    @Test
    fun `retiring no pool is silent - the foreign instance simply had none`() {
        val registry = mockk<DatasourceRegistry>()
        every { registry.retirePool("unused_here", PoolRetirementCause.PEER_INVALIDATION) } returns false

        // No exception, no state: the listener's only observable is the registry call, covered
        // above; this pins the no-op return path executes.
        DatasourceInvalidationListener(registry, mapper, instanceId = "B")
            .onMessage(message("""{"origin":"A","name":"unused_here"}"""), null)
    }

    // ------------------------------------------------------- reconcile on (re)subscribe (094)

    @Test
    fun `every subscription confirmation reconciles this instance's pools`() {
        // The container fires this on the initial subscribe AND after every Redis reconnect —
        // which is the whole missed-message story: a save published while this instance was
        // disconnected is gone from pub/sub forever, so the reconnect must ASK.
        val registry = mockk<DatasourceRegistry>()
        every { registry.reconcilePools() } returns 2

        DatasourceInvalidationListener(registry, mapper, instanceId = "B")
            .onChannelSubscribed(PoolInvalidationChannel.NAME.toByteArray(StandardCharsets.UTF_8), 1)

        verify(exactly = 1) { registry.reconcilePools() }
    }

    @Test
    fun `a failing reconcile never escapes the container callback`() {
        // An exception out of a listener callback kills the subscription for every later
        // message; a failed reconcile is retried at the next (re)subscription instead.
        val registry = mockk<DatasourceRegistry>()
        every { registry.reconcilePools() } throws DataAccessResourceFailureException("metadata db down")

        DatasourceInvalidationListener(registry, mapper, instanceId = "B")
            .onChannelSubscribed(PoolInvalidationChannel.NAME.toByteArray(StandardCharsets.UTF_8), 1)

        verify(exactly = 1) { registry.reconcilePools() }
    }

    @Test
    fun `the listener is a SubscriptionListener - which is what makes the container call it`() {
        // The binding is `instanceof SubscriptionListener` inside RedisMessageListenerContainer
        // (pinned spring-data-redis 3.5.13). If this class stopped implementing the interface,
        // every reconcile would silently stop happening and no other test would notice.
        SubscriptionListener::class.java
            .isAssignableFrom(DatasourceInvalidationListener::class.java) shouldBe true
    }

    // ------------------------------------------------------- snapshot reader bounds & saturation (#1022)

    @Test
    fun `snapshot reader enforces total wait budget, immediate saturation fallback, abandonment stop and clean shutdown`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val secondReadRan = AtomicBoolean(false)
        val calls = AtomicInteger(0)

        val reader =
            ProjectionRepairSnapshotReader(
                readSnapshot = { _, abandoned ->
                    val call = calls.incrementAndGet()
                    if (call == 1) {
                        entered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        // Stop between reads once abandoned.
                        if (!abandoned.get()) secondReadRan.set(true)
                        finished.countDown()
                        ProjectionRepairSnapshot(null, emptyList(), emptyList())
                    } else {
                        ProjectionRepairSnapshot(null, emptyList(), emptyList())
                    }
                },
                waitBudget = Duration.ofMillis(120),
            )

        try {
            val started = System.nanoTime()
            val timedOut = reader.read("lake")
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

            entered.await(2, TimeUnit.SECONDS) shouldBe true
            timedOut shouldBe ProjectionRepairReadResult.Failed("timeout")
            // Caller did not wait for the blocked worker to release.
            elapsedMs shouldBeLessThan 1_000L
            reader.isBusy shouldBe true

            // While the worker is still occupied, a second caller gets immediate mandatory fallback without queueing.
            val satStart = System.nanoTime()
            reader.read("lake") shouldBe ProjectionRepairReadResult.Failed("occupied")
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - satStart) shouldBeLessThan 100L
            calls.get() shouldBe 1

            // Release the held worker: it observes abandonment, skips further reads, discards late result, frees slot.
            release.countDown()
            finished.await(2, TimeUnit.SECONDS) shouldBe true
            secondReadRan.get() shouldBe false

            val freeBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (reader.isBusy && System.nanoTime() < freeBy) Thread.onSpinWait()
            reader.isBusy shouldBe false

            // Subsequent read succeeds cleanly once the worker is free.
            reader.read("lake").shouldBeInstanceOf<ProjectionRepairReadResult.Available>()
            calls.get() shouldBe 2
        } finally {
            reader.close()
        }

        reader.isClosed shouldBe true
        reader.read("lake") shouldBe ProjectionRepairReadResult.Failed("closed")
    }

    @Test
    fun `snapshot reader uses 1 s statement bound and 6 s socket bound on a dedicated read-only REPEATABLE READ connection`() {
        // The snapshot's transaction ends after 1 s and a cold JVM can spend that on class loading alone, so a discarded
        // first read loads the classes. The caller wait is widened because the test above owns it.
        readSnapshot(SnapshotMetadata())

        val metadata = SnapshotMetadata()
        val result = readSnapshot(metadata)

        val snapshot = result.shouldBeInstanceOf<ProjectionRepairReadResult.Available>().snapshot
        snapshot.row?.name shouldBe "lake"
        assertAll(
            // The datasource row, the registrations and the managed catalog: each statement sets both of its bounds.
            { metadata.queryTimeouts.toList() shouldBe listOf(1, 1, 1) },
            { metadata.networkTimeouts.toList() shouldBe listOf(6_000, 6_000, 6_000) },
            // One leased connection, one transaction: the three reads see one snapshot.
            { verify(exactly = 1) { metadata.dataSource.connection } },
            {
                verifyOrder {
                    metadata.session.setReadOnly(true)
                    metadata.session.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
                    metadata.session.setAutoCommit(false)
                    metadata.session.prepareStatement(any<String>())
                    metadata.session.commit()
                }
            },
        )
    }

    private fun readSnapshot(metadata: SnapshotMetadata): ProjectionRepairReadResult =
        ProjectionRepairSnapshotReader
            .overMetadata(
                NamedParameterJdbcTemplate(metadata.dataSource),
                lakeEnabled = true,
                waitBudget = Duration.ofSeconds(10),
            ).use { it.read("lake") }

    /** The metadata store the comparison reads: a live `lake` row with no tables. Records the bounds each statement sets. */
    private class SnapshotMetadata {
        val queryTimeouts = CopyOnWriteArrayList<Int>()
        val networkTimeouts = CopyOnWriteArrayList<Int>()
        val session = mockk<Connection>(relaxed = true)
        val dataSource = mockk<DataSource>(relaxed = true)

        init {
            every { dataSource.connection } returns session
            every { session.autoCommit } returns true
            every { session.setNetworkTimeout(any(), any()) } answers { networkTimeouts += secondArg<Int>() }
            every { session.prepareStatement(any<String>()) } answers { statement(firstArg()) }
        }

        private fun statement(sql: String): PreparedStatement {
            // A relaxed result set answers `next()` with false: no registrations and no managed tables.
            val rows = if ("FROM datasources d" in sql) datasourceRow() else mockk<ResultSet>(relaxed = true)
            return mockk(relaxed = true) {
                every { connection } returns session
                every { setQueryTimeout(any()) } answers { queryTimeouts += firstArg<Int>() }
                every { executeQuery() } returns rows
            }
        }

        private fun datasourceRow(): ResultSet =
            mockk(relaxed = true) {
                every { next() } returnsMany listOf(true, false)
                every { getString(any<String>()) } returns ""
                every { getString("name") } returns "lake"
                every { getString("dialect") } returns Dialect.LAKE.wire
                every { getString("credential_kind") } returns CredentialKind.NONE.wire
                every { getBytes(any<String>()) } returns ByteArray(0)
                every { getObject(any<String>(), UUID::class.java) } returns UUID.randomUUID()
                every { getObject(any<String>(), OffsetDateTime::class.java) } returns OffsetDateTime.now()
            }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class LegacyPoolInvalidationMessage(
        val origin: String,
        val name: String,
    )
}
