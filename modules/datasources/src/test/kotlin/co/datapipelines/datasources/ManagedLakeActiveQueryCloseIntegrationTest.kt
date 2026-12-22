package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.datasources.pooling.HikariConnectionPool
import co.datapipelines.datasources.pooling.LakeInstanceDataSource
import co.datapipelines.datasources.pooling.LakeInstanceOwner
import co.datapipelines.typesystem.Dialect
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.util.DriverDataSource
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import java.io.IOException
import java.lang.management.ManagementFactory
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * #818b D (dp-lake record §10, proof (c)) — an EXECUTING query on a retired managed generation is stopped by the
 * production close path, observed rather than inferred.
 *
 * The managed generation is real: [DefaultDatasourceRegistry] over the Postgres metadata row, a Hikari pool of
 * duplicates of one DuckDB owner, the §15a lock, and a view over the checked-in Iceberg fixture on MinIO. The query
 * reads that view in a scalar subquery while scanning a trillion-row `range` on the calling thread, which runs for
 * minutes, so it cannot complete on its own inside the assertion bound. It runs on the physical DuckDB statement
 * behind a real lease (the lease Hikari counts as in use), and the "it is executing" evidence is that thread's CPU
 * time rising between two reads before the retirement.
 *
 * Then the generation is retired (the registry's own entry point), the ceiling passes, and the test calls the
 * production reaper ([DefaultDatasourceRegistry.reapRetiredPools], the same call the `dp-reaper` reaper makes).
 * The query must end within [TERMINATION_BOUND] of the reap call. What else could end it is ruled out: the query
 * has no statement timeout (`Statement.setQueryTimeout` is never called), the test never interrupts the
 * thread, and the cleanup that cancels the statement runs only after the assertion.
 *
 * Falsified by skipping the close in `ConnectionPoolManager.reapRetiring`'s ceiling branch: the query is then still
 * running at the bound, so the termination assertion fails.
 *
 * The second case is the guard of #818c (record §10 RULING 4 amended 2026-11-05, item 3; it replaces 818b's claim-2
 * characterization, which showed that nothing but a later lease retired an over-age generation). With no later
 * borrower, no freshness tick and no invalidation, the reaper's own pass retires the executing reader's generation
 * once it is past its age bound (the first reap after `built + age`: `expired = 1`, the live generation gone, the
 * query still running, since the lease is held), and the next reap past that retirement's ceiling hard-closes it and
 * the query ends. No `poolFor` is called after the first one, so no lease judges the age. The borrower half of the
 * old characterization is dropped: the lease path's retirement is `ConnectionPoolManagerGenerationAgeTest`'s, and a
 * borrower here would only hide whether the reaper retired on its own. Falsified by removing the retirement from
 * `ConnectionPoolManager.reapRetiring`: the first reap then retires nothing.
 *
 * The third case is #818d's (record §10 RULING 4, second amendment, item 6): proof (c) where Hikari's shutdown cannot
 * reach the reader in time, a connection creation hung in the pool's `getConnection` — see its own KDoc.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManagedLakeActiveQueryCloseIntegrationTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate

    @BeforeAll
    fun connect() {
        jdbc = NamedParameterJdbcTemplate(SharedPostgres.pooledDataSource())
    }

    @Test
    fun `an executing managed query is terminated by the reaper's hard close at the ceiling - proof c`() {
        SharedPostgres.ownerJdbc.execute("TRUNCATE datasources, users CASCADE")
        val owner = actor()
        val registry =
            DefaultDatasourceRegistry(
                DatasourceRepository(jdbc),
                testEncryptor(),
                lakeTables = { emptyList() },
                retireCeiling = CEILING,
                managedLake = { listOf(TRIPS) },
                maxGenerationAge = Duration.ofMinutes(MAX_AGE_MINUTES),
            )
        try {
            registry.syncManagedLake(managed(), owner) shouldBe ManagedLakeSync.CREATED
            val pool = registry.poolFor(registry.get(LAKE).shouldNotBeNull()).shouldBeInstanceOf<HikariConnectionPool>()
            val builtAt = registry.generationBuiltAt(LAKE).shouldNotBeNull()
            val lease = pool.leaseConnection()
            // The Hikari proxy unwraps to the physical driver connection (the author-SQL guard sits above it and
            // refuses unwrap): the statement is the driver's own, with no statement timeout set.
            val physical = pool.poolConnectionOf(lease).unwrap(java.sql.Connection::class.java)
            val statement = physical.prepareStatement(LONG_QUERY)
            val run = RunningQuery(statement)
            try {
                run.start()
                val cpu = awaitExecuting(run)
                val retiredAt = Instant.now()
                registry.retirePool(LAKE) shouldBe true
                val deadline = retiredAt.plus(CEILING)
                // The query is still running when the deadline passes: what ends it below is the close, not completion.
                Thread.sleep(Duration.between(Instant.now(), deadline).toMillis().coerceAtLeast(0) + DEADLINE_MARGIN_MS)
                withClue("the query must still be executing at the ceiling") { run.ended.count shouldBe 1L }
                val reapStarted = Instant.now()
                val outcome = registry.reapRetiredPools()
                val reapReturned = Instant.now()
                val ended = run.ended.await(TERMINATION_BOUND.toMillis(), TimeUnit.MILLISECONDS)
                val endedAt = run.endedAt.get()
                println(
                    "ACTIVE_QUERY_CLOSE built=$builtAt executing_cpu_ns=$cpu retired=$retiredAt deadline=$deadline " +
                        "reap_started=$reapStarted reap_returned=$reapReturned hard_closed=${outcome.hardClosed} " +
                        "ended=$endedAt outcome=${run.outcome.get()}",
                )
                withClue("the reaper's close must stop the executing query within $TERMINATION_BOUND of the reap call") {
                    outcome.hardClosed shouldBe 1
                    ended shouldBe true
                    Duration.between(reapStarted, endedAt.shouldNotBeNull()).toMillis() shouldBeLessThanOrEqual TERMINATION_BOUND.toMillis()
                    // Terminated, not completed: a completed count would carry a row.
                    run.outcome.get().startsWith("failed:") shouldBe true
                }
            } finally {
                // Cleanup only after the assertion: a planted (still running) query is cancelled here.
                runCatching { statement.cancel() }
                run.thread.join(CLEANUP_JOIN_MS)
                runCatching { lease.close() }
            }
        } finally {
            registry.shutdown()
        }
    }

    /**
     * #824 and #1314 — an HTTP response holds a real managed read across the general retirement deadline.
     * Once released, the read finishes with the lease still borrowed. Only the managed deadline permits a hard close.
     * Using the general ceiling for both deadlines makes the first reap report a hard close while the response is held.
     */
    @Test
    @Suppress("NestedBlockDepth") // each use owns a resource through the reaps and releases it in reverse order
    fun `a retired managed generation is hard-closed at the managed ceiling - never at the general one (#824)`(
        @TempDir scratch: Path,
    ) {
        SharedPostgres.ownerJdbc.execute("TRUNCATE datasources, users CASCADE")
        val owner = actor()
        val parquet = scratch.resolve("managed-ceiling.parquet").toFile()
        DriverManager.getConnection("jdbc:duckdb:").use { writer ->
            val target = parquet.absolutePath.replace("'", "''")
            writer.createStatement().use {
                it.execute("COPY (SELECT $PARQUET_VALUE AS id) TO '$target' (FORMAT PARQUET)")
            }
        }
        val registry =
            DefaultDatasourceRegistry(
                DatasourceRepository(jdbc),
                testEncryptor(),
                lakeTables = { emptyList() },
                retireCeiling = CEILING,
                managedRetireCeiling = MANAGED_CEILING,
                managedLake = { listOf(TRIPS) },
                maxGenerationAge = Duration.ofMinutes(MAX_AGE_MINUTES),
            )
        try {
            registry.syncManagedLake(managed(), owner) shouldBe ManagedLakeSync.CREATED
            val pool = registry.poolFor(registry.get(LAKE).shouldNotBeNull()).shouldBeInstanceOf<HikariConnectionPool>()
            pool.leaseConnection().use { lease ->
                val physical = pool.poolConnectionOf(lease).unwrap(Connection::class.java)
                HeldParquetResponse().use { response ->
                    CountingParquetServer(parquet, onRequest = response::hold).use { server ->
                        ParquetRead(physical, server.url, response).use { read ->
                            verifyManagedCeiling(registry, response, read)
                        }
                    }
                }
            }
        } finally {
            registry.shutdown()
        }
    }

    private fun verifyManagedCeiling(
        registry: DefaultDatasourceRegistry,
        response: HeldParquetResponse,
        read: ParquetRead,
    ) {
        val entered = response.awaitEntry()
        val retiredBefore = Instant.now()
        val retired = registry.retirePool(LAKE)
        val retiredAfter = Instant.now()
        retired shouldBe true

        val generalDeadline = retiredAfter.plus(CEILING)
        awaitDeadline(generalDeadline)
        val generalReapStarted = Instant.now()
        val general = registry.reapRetiredPools()
        val generalReapReturned = Instant.now()
        val pending = !read.result.isDone
        val released = response.release()
        println(
            "MANAGED_CEILING entered=$entered retired_before=$retiredBefore retired_after=$retiredAfter " +
                "general_reap_started=$generalReapStarted general_reap_returned=$generalReapReturned " +
                "general_hard_closed=${general.hardClosed} pending=$pending released=$released",
        )
        assertAll(
            { (generalReapStarted >= generalDeadline) shouldBe true },
            { withClue("the first reap at the general ceiling hard-closed ${general.hardClosed} pools") { general.hardClosed shouldBe 0 } },
            { withClue("the read must still be pending when the first reap returns") { pending shouldBe true } },
            {
                withClue("the HTTP response must be released within the shipped read timeout") {
                    (Duration.between(entered, released) < Duration.ofSeconds(LakeHttpBounds.HTTP_TIMEOUT_SECONDS)) shouldBe true
                }
            },
        )

        val earliestManagedDeadline = retiredBefore.plus(MANAGED_CEILING)
        val (value, completed) = read.completedBy(earliestManagedDeadline)
        val beforeManagedStarted = Instant.now()
        val beforeManaged = registry.reapRetiredPools()
        val beforeManagedReturned = Instant.now()
        println(
            "MANAGED_CEILING value=$value completed=$completed before_managed_reap_started=$beforeManagedStarted " +
                "before_managed_reap_returned=$beforeManagedReturned before_managed_hard_closed=${beforeManaged.hardClosed}",
        )
        value shouldBe PARQUET_VALUE
        (completed < earliestManagedDeadline) shouldBe true
        (beforeManagedReturned < earliestManagedDeadline) shouldBe true
        beforeManaged.hardClosed shouldBe 0

        val latestManagedDeadline = retiredAfter.plus(MANAGED_CEILING)
        awaitDeadline(latestManagedDeadline)
        val finalReapStarted = Instant.now()
        val final = registry.reapRetiredPools()
        println(
            "MANAGED_CEILING final_reap_started=$finalReapStarted final_reap_returned=${Instant.now()} " +
                "final_hard_closed=${final.hardClosed}",
        )
        (finalReapStarted >= latestManagedDeadline) shouldBe true
        withClue("the lease is still out at the managed ceiling") { final.hardClosed shouldBe 1 }
    }

    private fun awaitDeadline(deadline: Instant) {
        Thread.sleep(Duration.between(Instant.now(), deadline).toMillis().coerceAtLeast(0) + CEILING_MARGIN_MS)
    }

    private class HeldParquetResponse : AutoCloseable {
        private val entered = CountDownLatch(1)
        private val firstRequest = AtomicReference<Instant>()
        private val released = CountDownLatch(1)
        private val hookFailure = AtomicReference<Throwable>()

        fun hold() {
            runCatching {
                firstRequest.compareAndSet(null, Instant.now())
                entered.countDown()
                val safetyWait = MANAGED_CEILING + TERMINATION_BOUND + CEILING
                check(released.await(safetyWait.toMillis(), TimeUnit.MILLISECONDS)) { "HTTP response release timed out after $safetyWait" }
            }.onFailure { hookFailure.compareAndSet(null, it) }.getOrThrow()
        }

        fun awaitEntry(): Instant {
            withClue("DuckDB must request the loopback Parquet file") {
                entered.await(TERMINATION_BOUND.toMillis(), TimeUnit.MILLISECONDS) shouldBe true
            }
            return firstRequest.get().shouldNotBeNull()
        }

        fun release(): Instant {
            released.countDown()
            return Instant.now()
        }

        override fun close() {
            release()
            withClue("the HTTP response hook failed") { hookFailure.get()?.let { throw AssertionError(it) } }
        }
    }

    private class ParquetRead(
        physical: Connection,
        url: String,
        private val response: HeldParquetResponse,
    ) : AutoCloseable {
        val result =
            FutureTask {
                val value =
                    physical.prepareStatement("SELECT id FROM read_parquet(?)").use { statement ->
                        statement.setString(1, url)
                        statement.executeQuery().use { rows ->
                            check(rows.next()) { "Parquet fixture returned no row" }
                            val id = rows.getLong(1)
                            check(!rows.wasNull() && !rows.next()) { "Expected exactly one non-null Parquet value" }
                            id
                        }
                    }
                value to Instant.now()
            }
        private val worker =
            Thread(result, "managed-ceiling-parquet-read").apply {
                isDaemon = true
                start()
            }

        fun completedBy(deadline: Instant): Pair<Long, Instant> =
            result.get(Duration.between(Instant.now(), deadline).toNanos().coerceAtLeast(0), TimeUnit.NANOSECONDS)

        override fun close() {
            response.release()
            worker.join(CLEANUP_JOIN_MS)
            if (worker.isAlive) {
                result.cancel(true)
                worker.join(TERMINATION_BOUND.toMillis())
            }
            check(!worker.isAlive) { "Parquet worker did not terminate after the HTTP response was released" }
            // Surface SQL failures even when the timeline failed first. use preserves the primary failure.
            result.get(0, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    @Suppress("LongMethod") // one timeline is the witness: build, burn, retiring reap, deadline, closing reap, end
    fun `with no later borrower the reaper retires an executing reader's generation past its age bound and closes it`() {
        SharedPostgres.ownerJdbc.execute("TRUNCATE datasources, users CASCADE")
        val owner = actor()
        val registry =
            DefaultDatasourceRegistry(
                DatasourceRepository(jdbc),
                testEncryptor(),
                lakeTables = { emptyList() },
                retireCeiling = CEILING,
                managedLake = { listOf(TRIPS) },
                maxGenerationAge = SHORT_AGE,
            )
        try {
            registry.syncManagedLake(managed(), owner) shouldBe ManagedLakeSync.CREATED
            val pool = registry.poolFor(registry.get(LAKE).shouldNotBeNull()).shouldBeInstanceOf<HikariConnectionPool>()
            val builtAt = registry.generationBuiltAt(LAKE).shouldNotBeNull()
            val lease = pool.leaseConnection()
            val statement = pool.poolConnectionOf(lease).unwrap(java.sql.Connection::class.java).prepareStatement(LONG_QUERY)
            val run = RunningQuery(statement)
            try {
                run.start()
                awaitExecuting(run)
                // Past the age bound, with no lease, no tick and no invalidation: only the reaper's pass can retire it.
                val ageBound = builtAt.plus(SHORT_AGE)
                Thread.sleep(Duration.between(Instant.now(), ageBound).toMillis().coerceAtLeast(0) + DEADLINE_MARGIN_MS)
                val retiringReapAt = Instant.now()
                val retiring = registry.reapRetiredPools()
                val liveAfterRetire = registry.generationBuiltAt(LAKE)
                val runningAfterRetire = run.ended.count == 1L
                val deadline = retiringReapAt.plus(CEILING)
                Thread.sleep(Duration.between(Instant.now(), deadline).toMillis().coerceAtLeast(0) + DEADLINE_MARGIN_MS)
                // Still executing at the ceiling: what ends it below is the close, not completion.
                val runningAtCeiling = run.ended.count == 1L
                val closingReapAt = Instant.now()
                val closing = registry.reapRetiredPools()
                val ended = run.ended.await(TERMINATION_BOUND.toMillis(), TimeUnit.MILLISECONDS)
                val endedAt = run.endedAt.get()
                println(
                    "REAPER_RETIRES_NO_BORROWER built=$builtAt age=$SHORT_AGE ceiling=$CEILING age_bound=$ageBound " +
                        "retiring_reap=$retiringReapAt expired=${retiring.expired} hard_closed_first=${retiring.hardClosed} " +
                        "live_after_retire=$liveAfterRetire running_after_retire=$runningAfterRetire " +
                        "running_at_ceiling=$runningAtCeiling closing_reap=$closingReapAt hard_closed=${closing.hardClosed} " +
                        "ended=$endedAt outcome=${run.outcome.get()}",
                )
                assertAll(
                    { withClue("the first reap past the age bound retires the generation") { retiring.expired shouldBe 1 } },
                    { withClue("its lease is held, so the first reap closes nothing") { retiring.hardClosed shouldBe 0 } },
                    { withClue("the retired generation is no longer the live one") { liveAfterRetire shouldBe null } },
                    { runningAfterRetire shouldBe true },
                    { runningAtCeiling shouldBe true },
                    { withClue("the reap past the ceiling hard-closes it") { closing.hardClosed shouldBe 1 } },
                    { closing.expired shouldBe 0 },
                    { ended shouldBe true },
                    {
                        Duration.between(closingReapAt, endedAt.shouldNotBeNull()).toMillis() shouldBeLessThanOrEqual
                            TERMINATION_BOUND.toMillis()
                    },
                    { run.outcome.get().startsWith("failed:") shouldBe true },
                )
            } finally {
                runCatching { statement.cancel() }
                run.thread.join(CLEANUP_JOIN_MS)
                runCatching { lease.close() }
            }
        } finally {
            registry.shutdown()
        }
    }

    /**
     * #818d — proof (c) with Hikari's shutdown held: a connection creation hangs in the pool's `getConnection` (a
     * stand-in over the generation's [LakeInstanceDataSource] that blocks once armed), so `HikariPool.shutdown()`
     * first waits on its add-connection executor for the pool's login timeout, which Hikari derives from
     * `connectionTimeout` — here [HUNG_CONNECTION_TIMEOUT], longer than [HTTP_HYGIENE_TEST_BUDGET_SECONDS], as a datasource's
     * own pool setting may make it — before it aborts any leased connection. The reader is the engine's own work (an
     * in-memory range sum on a duplicate of the generation's owner: minutes of CPU) on a real lease, seen executing
     * by its thread's CPU time. The pool is retired in a real [ConnectionPoolManager] with a zero ceiling, and the pass
     * hands the close to a thread of its own, as the application's deadline closer does.
     *
     * The query must end within [HTTP_HYGIENE_TEST_BUDGET_SECONDS] of the pass: interrupt-first reaches it before Hikari's
     * first wait. Falsified by removing interrupt-first from `HikariConnectionPool.close`: the reader then waits behind
     * the hung creation, and the bound passes with the query still running.
     */
    @Test
    @Suppress("LongMethod") // one timeline is the witness: lease, executing, hung creation, pass, end
    fun `a reader stops within stalled-store hygiene budget of the close while Hikari's shutdown waits on a hung creation - proof c`() {
        val creationEntered = CountDownLatch(1)
        val releaseCreation = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val owner = LakeInstanceOwner.open(duckdbMemory(), HUNG) {}
        val lakeSource = LakeInstanceDataSource(owner, sessionInit = emptyList())
        val standIn =
            object : DataSource by lakeSource {
                override fun getConnection(): java.sql.Connection {
                    if (armed.get()) {
                        creationEntered.countDown()
                        releaseCreation.await()
                    }
                    return lakeSource.connection
                }
            }
        val pool = HikariConnectionPool(HUNG, hungHikari(standIn), owner, Dialect.LAKE)
        val manager =
            ConnectionPoolManager(
                poolFactory = { pool },
                retireCeiling = Duration.ZERO,
                closer = { retired -> Thread(retired::close, "test-pool-close").apply { isDaemon = true }.start() },
            )
        manager.poolFor(Datasource(name = HUNG, displayName = HUNG, dialect = Dialect.LAKE, jdbcUrl = "jdbc:duckdb::memory:"))
        val lease = pool.leaseConnection()
        val statement = pool.poolConnectionOf(lease).unwrap(java.sql.Connection::class.java).prepareStatement(ENGINE_QUERY)
        val run = RunningQuery(statement)
        try {
            run.start()
            val cpu = awaitExecuting(run)
            armed.set(true)
            Thread({ runCatching { pool.leaseConnection() } }, "test-borrower").apply { isDaemon = true }.start()
            withClue("Hikari's creator must be inside the hung getConnection") {
                creationEntered.await(CREATION_WAIT.toMillis(), TimeUnit.MILLISECONDS) shouldBe true
            }
            manager.retire(HUNG) shouldBe true
            val passStarted = Instant.now()
            val outcome = manager.reapRetiring()
            val ended = run.ended.await(HTTP_HYGIENE_TEST_BUDGET_SECONDS, TimeUnit.SECONDS)
            val endedAt = run.endedAt.get()
            println(
                "HUNG_CREATION_CLOSE executing_cpu_ns=$cpu pass_started=$passStarted hard_closed=${outcome.hardClosed} " +
                    "ended=$endedAt hikari_closed=${pool.isClosed} outcome=${run.outcome.get()}",
            )
            withClue("the reader must stop within stalled-store hygiene budget (${HTTP_HYGIENE_TEST_BUDGET_SECONDS} s) of the pass") {
                outcome.hardClosed shouldBe 1
                ended shouldBe true
                Duration.between(passStarted, endedAt.shouldNotBeNull()).seconds shouldBeLessThanOrEqual HTTP_HYGIENE_TEST_BUDGET_SECONDS
                run.outcome.get().startsWith("failed:") shouldBe true
            }
        } finally {
            // Cleanup only after the assertion: the hung creation is released and a planted (running) query cancelled.
            releaseCreation.countDown()
            runCatching { statement.cancel() }
            run.thread.join(CLEANUP_JOIN_MS)
            runCatching { lease.close() }
            manager.close()
        }
    }

    private fun duckdbMemory(): DataSource = DriverDataSource("jdbc:duckdb::memory:", "org.duckdb.DuckDBDriver", Properties(), null, null)

    private fun hungHikari(source: DataSource): HikariDataSource =
        HikariDataSource(
            HikariConfig().apply {
                dataSource = source
                minimumIdle = 0
                maximumPoolSize = 2
                connectionTimeout = HUNG_CONNECTION_TIMEOUT.toMillis()
                initializationFailTimeout = -1 // no connection at construction: the test drives every creation
                poolName = HUNG
            },
        )

    /**
     * CPU nanoseconds of each thread of this process that may be running a query: a native engine worker is no Java
     * thread, so the thread bean cannot see it. The JVM's own compiler, collector and VM threads are left out by name.
     * Empty where the platform has no such listing.
     */
    private fun nativeThreadCpu(): Map<Path, Long> {
        val tasks = Path.of("/proc/self/task")
        if (!Files.isDirectory(tasks)) return emptyMap()
        return Files.list(tasks).use { entries ->
            entries
                .toList()
                .mapNotNull { task ->
                    try {
                        val name = Files.readString(task.resolve("comm"))
                        if (JVM_SERVICE_THREADS.any(name::startsWith)) return@mapNotNull null
                        task to Files.readString(task.resolve("schedstat")).substringBefore(' ').toLong()
                    } catch (_: IOException) {
                        // A thread can exit between listing the task directory and reading its counters.
                        null
                    }
                }.toMap()
        }
    }

    /** Observes an unfinished query consuming CPU on its JDBC caller or a native engine worker. */
    private fun awaitExecuting(
        run: RunningQuery,
        budget: Duration = EXECUTING_BUDGET,
    ): Long {
        val threads = ManagementFactory.getThreadMXBean()
        val caller = run.thread.threadId()
        val minimum = EXECUTING_CPU_MIN.toNanos()
        val until = System.nanoTime() + budget.toNanos()
        while (System.nanoTime() < until) {
            val callerBefore = threads.getThreadCpuTime(caller)
            val nativeBefore = nativeThreadCpu()
            Thread.sleep(EXECUTING_CPU_GAP.toMillis())
            val callerAfter = threads.getThreadCpuTime(caller)
            withClue("the query ended before it was seen executing: ${run.outcome.get()}") { run.ended.count shouldBe 1L }
            if (callerBefore >= 0 && callerAfter - callerBefore >= minimum) return callerAfter
            nativeThreadCpu()
                .entries
                .firstOrNull { (task, after) ->
                    nativeBefore[task]?.let { before -> after - before >= minimum } == true
                }?.let { return it.value }
        }
        error("the unfinished query did not consume the minimum CPU within the witness budget")
    }

    @Test
    fun `the CPU witness times out while the watched statement has not started`() {
        java.sql.DriverManager.getConnection("jdbc:duckdb:").use { connection ->
            connection.prepareStatement("SELECT 1").use { statement ->
                val run = RunningQuery(statement)
                val failure =
                    org.junit.jupiter.api.assertTimeout(Duration.ofSeconds(4)) {
                        org.junit.jupiter.api.assertThrows<IllegalStateException> {
                            awaitExecuting(run, Duration.ofSeconds(2))
                        }
                    }
                failure.message shouldBe "the unfinished query did not consume the minimum CPU within the witness budget"
            }
        }
    }

    /** The query on its own thread; [outcome] is `completed:<count>` or `failed:<class>: <message>`. */
    private class RunningQuery(
        private val statement: java.sql.PreparedStatement,
    ) {
        val ended = CountDownLatch(1)
        val endedAt = AtomicReference<Instant?>(null)
        val outcome = AtomicReference("running")
        val thread =
            Thread({
                try {
                    statement.executeQuery().use { rs ->
                        rs.next()
                        outcome.set("completed:${rs.getLong(1)}")
                    }
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Exception,
                ) {
                    outcome.set("failed:${e.javaClass.simpleName}: ${e.message?.take(MESSAGE_CHARS)}")
                } finally {
                    endedAt.set(Instant.now())
                    ended.countDown()
                }
            }, "managed-active-query")

        fun start() = thread.start()
    }

    private fun actor(): UUID =
        checkNotNull(
            jdbc.queryForObject(
                "INSERT INTO users (email, display_name, provider, provider_subject) " +
                    "VALUES ('managed-close-it@example.com', 'Managed close IT', 'google', 'sub-managed-close-it') RETURNING id",
                emptyMap<String, Any>(),
                UUID::class.java,
            ),
        )

    private fun managed() =
        Datasource(
            name = LAKE,
            displayName = "Managed lake",
            description = "The server's managed lake.",
            dialect = Dialect.LAKE,
            jdbcUrl = "jdbc:duckdb::memory:",
            username = MINIO_USER,
            credentialKind = CredentialKind.PASSWORD,
            secret = MINIO_PASSWORD,
            properties =
                DatasourceProperties(
                    dialect =
                        mapOf(
                            "catalog.kind" to "s3",
                            MANAGED_DIALECT_KEY to "true",
                            "region" to "us-east-1",
                            "endpoint" to "localhost:${minio.getMappedPort(MINIO_PORT)}",
                            "url_style" to "path",
                            "memory_limit" to "512MB",
                        ),
                ),
            isReadonly = true,
        )

    private companion object {
        const val HTTP_HYGIENE_TEST_BUDGET_SECONDS = 92L

        const val LAKE = "lake"
        const val BUCKET = "dp-lake-it"
        const val MINIO_PORT = 9000
        const val MINIO_USER = "minioadmin"
        const val MINIO_PASSWORD = "minioadmin"
        const val MAX_AGE_MINUTES = 15L
        const val METADATA = "s3://$BUCKET/iceberg/trips_iceberg/metadata"
        const val CURRENT = "$METADATA/00002-dba28368-bd68-452e-bd41-3bac13f6d77b.metadata.json"

        /**
         * The scalar count reads the managed `trips` view before scanning a trillion-row range.
         * DuckDB may run the scan on the calling thread or on a native worker. The scan outlasts
         * the close assertion's bound on both drivers.
         */
        const val LONG_QUERY = "SELECT count(*) FROM range(1000000000000) r(i) WHERE i + (SELECT count(*) FROM trips) < 0"

        val TRIPS = ManagedLakeTable(listOf(LAKE, "sales"), "trips", "iceberg", metadataLocation = CURRENT, status = "active")

        /** A short ceiling, so the test waits seconds; the production default is 90 s. */
        val CEILING: Duration = Duration.ofSeconds(2)

        /** #824: the managed generation's own ceiling, longer than [CEILING]. */
        val MANAGED_CEILING: Duration = Duration.ofSeconds(10)
        const val PARQUET_VALUE = 42L

        /** How far past a ceiling a reap is called, so the reap is unambiguously past it. */
        const val CEILING_MARGIN_MS = 500L

        /** The reaper case's age bound: short, so the test crosses age + ceiling in seconds. */
        val SHORT_AGE: Duration = Duration.ofSeconds(3)

        /** How long after the reap call the query must have ended. */
        val TERMINATION_BOUND: Duration = Duration.ofSeconds(15)

        val EXECUTING_BUDGET: Duration = Duration.ofSeconds(60)
        val EXECUTING_CPU_GAP: Duration = Duration.ofMillis(500)
        val EXECUTING_CPU_MIN: Duration = Duration.ofMillis(200)

        /** Thread names (as the kernel lists them) of the JVM's own services, which burn CPU with no query running. */
        val JVM_SERVICE_THREADS = listOf("C1 Compiler", "C2 Compiler", "GC Thread", "G1 ", "VM ")
        const val DEADLINE_MARGIN_MS = 250L
        const val CLEANUP_JOIN_MS = 30_000L
        const val MESSAGE_CHARS = 200

        /** #818d's hung-creation case: its own generation name and the engine-only reader. */
        const val HUNG = "lake_hung_creation"
        const val ENGINE_QUERY = "SELECT sum(i) FROM range(1000000000000) t(i)"

        /** Longer than stalled-store hygiene budget, so a reader left to Hikari's shutdown would outlive the bound. */
        val HUNG_CONNECTION_TIMEOUT: Duration = Duration.ofSeconds(HTTP_HYGIENE_TEST_BUDGET_SECONDS + 60)
        val CREATION_WAIT: Duration = Duration.ofSeconds(10)

        @Container
        @JvmStatic
        val minio: GenericContainer<*> =
            GenericContainer(DockerImageName.parse(LakeConnectivityIntegrationTest.MINIO_IMAGE))
                .withEnv("MINIO_ROOT_USER", MINIO_USER)
                .withEnv("MINIO_ROOT_PASSWORD", MINIO_PASSWORD)
                .withCommand("server", "/data")
                .withExposedPorts(MINIO_PORT)
                .waitingFor(Wait.forHttp("/minio/health/ready").forPort(MINIO_PORT))

        /** The checked-in Iceberg fixture, uploaded key-for-key: its metadata records absolute `s3://dp-lake-it/` URIs. */
        @BeforeAll
        @JvmStatic
        fun seedBucket() {
            S3Client
                .builder()
                .endpointOverride(URI.create("http://localhost:${minio.getMappedPort(MINIO_PORT)}"))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(MINIO_USER, MINIO_PASSWORD)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .httpClient(UrlConnectionHttpClient.builder().build())
                .build()
                .use { client ->
                    client.createBucket { it.bucket(BUCKET) }
                    val fixture =
                        Path.of(
                            checkNotNull(
                                ManagedLakeActiveQueryCloseIntegrationTest::class.java.getResource("/lake-fixture/iceberg"),
                            ).toURI(),
                        )
                    Files.walk(fixture).use { paths ->
                        paths.filter { Files.isRegularFile(it) }.forEach { file ->
                            client.putObject({ it.bucket(BUCKET).key("iceberg/${fixture.relativize(file)}") }, RequestBody.fromFile(file))
                        }
                    }
                }
        }
    }
}
