package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.configurationstore.BoundedConfigurationStore
import co.datapipelines.application.configurationstore.ConfigurationConnections
import co.datapipelines.application.configurationstore.ConfigurationProcess
import co.datapipelines.application.configurationstore.ConfigurationTimings
import co.datapipelines.application.configurationstore.ConfigurationWorkBudget
import co.datapipelines.application.configurationstore.MetadataConfigurationObservations
import co.datapipelines.application.configurationstore.MetadataConfigurationStatus
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataAccessException
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.CannotCreateTransactionException
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The connections of the refresh beside a metadata pool that lets its own callers wait longer than one refresh may take. */
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class ConfigurationConnectionsIntegrationTest {
    private val fixture = CommandFixture(CommandTables())
    private val build = fixture.build().start()
    private val head = fixture.head()
    private val metadata = metadataPool()
    private val loginTimeout = DriverManager.getLoginTimeout()
    private val connections = ConfigurationConnections.over(metadata)
    private val store = BoundedConfigurationStore(connections.dataSource, connections.transactions)
    private val observations =
        MetadataConfigurationObservations(
            connections.dataSource,
            connections.transactions,
            ConfigurationProcess("instance-a", "1.0.0"),
            ConfigurationTimings(Duration.ofSeconds(30), Duration.ofSeconds(600)),
        )
    private val status = MetadataConfigurationStatus(connections.dataSource, connections.transactions)
    private val boot = ConfigurationBoot(FIRST, UUID.fromString("00000000-0000-4000-9000-000000000001"))
    private val good = mapOf(DAYS to SettingReading(SettingReading.Result.READ, num(14)))

    @AfterEach
    fun close() {
        connections.close()
        metadata.close()
    }

    @Test
    fun `without a free connection the read, the report, the cleanup and the status each end within the budget`() {
        observations.register(boot, emptyMap()) shouldBe ObservationOutcome.RECORDED
        observations.report(boot, 2, head) { good } shouldBe ObservationOutcome.RECORDED
        SharedPostgres.ownerJdbc.update(EXPIRED_COPY, UUID.fromString("00000000-0000-4000-9000-000000000009"))
        val before = rows()
        val works =
            mapOf<String, () -> Any?>(
                "read" to { store.withLockedState { it.readState()?.head?.id } },
                "report" to { observations.report(boot, 3, head) { good } },
                "prune" to { observations.prune(FIRST) },
                "status" to { status.read().instances.size },
            )

        val held = everyConnection()
        val ends = works.mapValues { (_, work) -> CompletableFuture.supplyAsync { timed(work) } }.mapValues { it.value.join() }
        for ((name, end) in ends) {
            println("event=configuration.checkout_exhausted work=$name millis=${end.millis}")
            withClue("$name: $end") {
                end.failure shouldBe CannotCreateTransactionException::class
                end.millis shouldBeLessThan LIMIT_MILLIS
            }
        }
        held.forEach(Connection::close)

        withClue("a work that gave up holds no place in the queue and writes nothing later") {
            pool()?.hikariPoolMXBean?.threadsAwaitingConnection shouldBe 0
            everyConnection().forEach(Connection::close)
            rows() shouldBe before
        }
        works.getValue("read")() shouldBe head
        works.getValue("report")() shouldBe ObservationOutcome.RECORDED
        works.getValue("prune")() shouldBe 1
        works.getValue("status")() shouldBe 1
        rows().single().let { it["report_sequence"] to it["health"] } shouldBe (3L to "applied")
    }

    @Test
    fun `the time spent waiting for a connection is taken from the wait for the lock`() {
        val held = everyConnection()
        metadata.connection.use { blocker ->
            blocker.autoCommit = false
            blocker.createStatement().use { it.execute("SELECT 1 FROM public.system_config_state FOR UPDATE") }
            val read = CompletableFuture.supplyAsync { timed { store.withLockedState { it.readState() } } }
            Thread.sleep(WAITED_MILLIS)
            held.forEach(Connection::close)
            val end = read.join()
            withClue(end) {
                // The lock and the statement have the same limit, and either may be the one PostgreSQL reports.
                listOf(CannotAcquireLockException::class, QueryTimeoutException::class) shouldContain end.failure
                end.millis shouldBeGreaterThan WAITED_MILLIS + 1_000
                end.millis shouldBeLessThan LIMIT_MILLIS
            }
            blocker.rollback()
        }
        store.withLockedState { it.readState()?.head?.id } shouldBe head
    }

    @Test
    fun `they are apart from the metadata pool, under its login, and leave its waits alone`() {
        val held = List(METADATA_SIZE) { metadata.connection }
        val took = timed { store.withLockedState { it.readState() } }
        took.failure shouldBe null
        took.millis shouldBeLessThan 1_000L
        held.forEach(Connection::close)

        val name = "SELECT current_user"
        JdbcTemplate(connections.dataSource).queryForObject(name, String::class.java) shouldBe
            JdbcTemplate(metadata).queryForObject(name, String::class.java)
        shouldThrow<DataAccessException> {
            JdbcTemplate(connections.dataSource).execute("DELETE FROM public.system_config_revisions")
        }
        connections.dataSource.connection.use { it.networkTimeout } shouldBe
            ConfigurationWorkBudget.BUDGET.plus(ConfigurationWorkBudget.SOCKET_GRACE).toMillis()
        metadata.connectionTimeout shouldBe METADATA_WAIT_MILLIS
        withClue("the login timeout of the JVM belongs to the other pools") { DriverManager.getLoginTimeout() shouldBe loginTimeout }

        connections.close()
        shouldThrow<CannotCreateTransactionException> { store.withLockedState { it.readState() } }
        metadata.connection.use { it.isValid(1) } shouldBe true
    }

    @Test
    fun `a source without a pool gets the same bounds`() {
        ConfigurationConnections.over(SharedPostgres.dataSource()).use { plain ->
            val held = List(ConfigurationConnections.SIZE) { plain.dataSource.connection }
            val end = timed { BoundedConfigurationStore(plain.dataSource, plain.transactions).withLockedState { it.readState() } }
            end.failure shouldBe CannotCreateTransactionException::class
            end.millis shouldBeLessThan LIMIT_MILLIS
            held.forEach(Connection::close)
        }
    }

    private data class End(
        val millis: Long,
        val failure: Any?,
    )

    private fun timed(work: () -> Any?): End {
        val from = System.nanoTime()
        val failure = runCatching(work).exceptionOrNull()
        return End(Duration.ofNanos(System.nanoTime() - from).toMillis(), failure?.let { it::class })
    }

    /** Every connection of the pool that the works use. */
    private fun everyConnection(): List<Connection> = List(checkNotNull(pool()).maximumPoolSize) { connections.dataSource.connection }

    private fun pool(): HikariDataSource? = connections.dataSource.unwrap(HikariDataSource::class.java)

    private fun rows(): List<Map<String, Any?>> =
        SharedPostgres.ownerJdbc.queryForList("SELECT * FROM public.system_config_instances ORDER BY boot_id").map { row ->
            row.mapValues { (_, value) -> if (value is Number || value == null) value else value.toString() }
        }

    private companion object {
        const val METADATA_SIZE = 2
        const val METADATA_WAIT_MILLIS = 12_000L
        const val WAITED_MILLIS = 2_000L

        /** The budget and what a loaded machine needs to notice that it is spent. */
        const val LIMIT_MILLIS = 5_500L

        /** A registration long past its pruning time. */
        val EXPIRED_COPY =
            """
            INSERT INTO public.system_config_instances
                (generation, boot_id, instance_id, build_id, report_sequence, observations_json, health, reason_code,
                 observed_at, expires_at, prune_at)
            SELECT generation, ?, instance_id, build_id, 1, '{}'::jsonb, 'unknown', 'no_sample',
                   observed_at - interval '2 days', observed_at - interval '1 day', observed_at - interval '1 hour'
            FROM public.system_config_instances
            """.trimIndent()

        /** The metadata pool as the application configures it: the restricted login and a wait longer than the budget. */
        fun metadataPool(): HikariDataSource {
            val plain = SharedPostgres.dataSource()
            return HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = plain.url
                    username = plain.username
                    password = plain.password
                    maximumPoolSize = METADATA_SIZE
                    connectionTimeout = METADATA_WAIT_MILLIS
                },
            )
        }
    }
}
