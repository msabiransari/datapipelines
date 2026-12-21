package co.datapipelines.lake.maintenance.inventory

import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.maintenance.LakeMaintenanceAutoConfiguration
import co.datapipelines.lake.maintenance.MaintenanceOutcome
import co.datapipelines.lake.maintenance.MaintenanceTable
import co.datapipelines.lake.maintenance.cleanup.CleanupHarness
import co.datapipelines.lake.maintenance.cleanup.CleanupObservation
import co.datapipelines.lake.maintenance.cleanup.CleanupObserver
import co.datapipelines.lake.maintenance.cleanup.ObserverOutcome
import co.datapipelines.lake.maintenance.remove.ListedObject
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * #996 on Postgres (and MinIO where a cleanup runs): a table keeps the inventory with the newest listing time however
 * the writes arrive. The writer is the PRODUCTION bean (`lakeStorageInventory`: its five-second statement bound, its
 * transaction); what is stored is read back with this class's own SQL on its own connection, then through the public
 * read. The first-write races are forced: the contender is released only when Postgres reports it blocked by the holder.
 */
class StorageInventoryConcurrencyIntegrationTest {
    private val f = InventoryFixture()
    private val h: CleanupHarness = f.h
    private val inventory = LakeMaintenanceAutoConfiguration().lakeStorageInventory(LakeTestDb.dataSource)
    private val real = StorageInventoryObserver(inventory)

    @BeforeEach
    fun reset() = h.reset()

    @AfterEach
    fun close() = h.close()

    @Test
    fun `a cleanup's observation released after a newer sample leaves the newer six rows, and its observer says ok`() {
        val t = h.table("late")
        val other = h.table("late_other")
        f.add(t, CURRENT_BYTES)
        var older: CleanupObservation? = null
        var newer: CleanupObservation? = null
        // The older observation is held here, before its storage, while a newer one of the same table commits.
        val delayed =
            CleanupObserver { observation ->
                older = observation
                newer = laterSample(observation).also(real::observed)
                real.observed(observation)
            }

        val result = h.cleanup(observer = delayed).run(h.run(t))

        val (late, latest) = older.shouldNotBeNull() to newer.shouldNotBeNull()
        val expected = Stored.of(latest.runId, latest.listingTime, breakdownOf(latest))
        println("(996 late) older=${late.runId}@${late.listingTime} newer=${latest.runId}@${latest.listingTime} stored=${stored(t.id)}")
        breakdownOf(late) shouldNotBe breakdownOf(latest)
        breakdownOf(latest).row(StorageRow.CURRENT) shouldBe RowFigure(1, CURRENT_BYTES.toLong())
        breakdownOf(latest).row(StorageRow.NOT_REFERENCED) shouldBe RowFigure(1, LATER_BYTES)
        stored(t.id) shouldBe expected
        inventory.forTable(t.id) shouldBe StorageInventory.Measured(latest.listingTime, latest.runId, breakdownOf(latest))
        result.outcome shouldBe MaintenanceOutcome.NOTHING_TO_DO // nothing expired, nothing deleted: the skip adds no failure
        result.details["observer"] shouldBe ObserverOutcome.OK.wire

        // Another table is judged by its own rows only: the older time is its first measurement.
        val otherRun = UUID.randomUUID()
        inventory.replace(other.id, otherRun, late.listingTime, sample(OTHER))
        stored(other.id) shouldBe Stored.of(otherRun, late.listingTime, sample(OTHER))
        stored(t.id) shouldBe expected

        // The control: a strictly newer measurement, by one microsecond, still replaces all six.
        val nextRun = UUID.randomUUID()
        val next = latest.listingTime + MICROSECOND
        inventory.replace(t.id, nextRun, next, sample(SECOND))
        stored(t.id) shouldBe Stored.of(nextRun, next, sample(SECOND))
        stored(other.id) shouldBe Stored.of(otherRun, late.listingTime, sample(OTHER))
    }

    @Test
    fun `a retry at the same time keeps the first six rows and run, compared at the stored microsecond`() {
        val t = h.table("tie")
        val firstRun = UUID.randomUUID()
        inventory.replace(t.id, firstRun, TIE, sample(FIRST))
        val first = Stored.of(firstRun, TIE_STORED, sample(FIRST))
        stored(t.id) shouldBe first

        inventory.replace(t.id, UUID.randomUUID(), TIE, sample(SECOND))
        stored(t.id) shouldBe first

        // The same tie through a cleanup and the real observer: a skipped write is a success.
        val tied = CleanupObserver { real.observed(it.copy(listingTime = TIE)) }
        val result = h.cleanup(observer = tied).run(h.run(t))
        println("(996 tie) observer=${result.details["observer"]} stored=${stored(t.id)}")
        stored(t.id) shouldBe first
        result.details["observer"] shouldBe ObserverOutcome.OK.wire
        inventory.forTable(t.id) shouldBe StorageInventory.Measured(TIE_STORED, firstRun, sample(FIRST))

        // The control: the next microsecond is newer.
        val nextRun = UUID.randomUUID()
        inventory.replace(t.id, nextRun, TIE + MICROSECOND, sample(SECOND))
        stored(t.id) shouldBe Stored.of(nextRun, TIE_STORED + MICROSECOND, sample(SECOND))
    }

    @Test
    fun `an insert that fails after the deletion keeps the prior six rows, observer failed, the cleanup otherwise intact`() {
        val t = h.table("rollback")
        f.add(t, CURRENT_BYTES)
        h.cleanup(observer = real).run(h.run(t))
        val prior = stored(t.id)
        val orphan = h.orphan(t)
        h.store.age = CleanupHarness.OLD
        var failure: Throwable? = null
        val recording = CleanupObserver { o -> runCatching { real.observed(o) }.onFailure { failure = it }.getOrThrow() }

        val result = refusingLastRow(t) { h.cleanup(observer = recording).run(h.run(t)) }

        println("(996 rollback) observer=${result.details["observer"]} cause=${failure?.message} stored=${stored(t.id)}")
        // The refusal itself reports what the writing transaction saw: the prior rows were gone, so the rollback restored them.
        failure.shouldNotBeNull().message.shouldNotBeNull() shouldContain "$REFUSAL with 0 prior rows left"
        prior.rows.size shouldBe StorageRow.entries.size
        stored(t.id) shouldBe prior
        result.details["observer"] shouldBe ObserverOutcome.FAILED.wire
        result.outcome shouldBe MaintenanceOutcome.DONE
        result.figures.files shouldBe 1
        h.exists(orphan) shouldBe false

        // The control: the same write without the fault replaces them.
        val nextRun = h.run(t)
        h.cleanup(observer = real).run(nextRun).details["observer"] shouldBe ObserverOutcome.OK.wire
        stored(t.id).runs shouldBe setOf(nextRun.runId)
    }

    @Test
    fun `a table that does not exist is an error, never a skipped write`() {
        val missing = UUID.randomUUID()

        val failure = shouldThrow<IllegalStateException> { inventory.replace(missing, UUID.randomUUID(), TIE, sample(FIRST)) }

        failure.message.shouldNotBeNull() shouldContain "no managed table $missing"
        stored(missing).rows shouldBe emptyMap()
    }

    @Test
    fun `two first writes, the older one first - the waiting newer one replaces it`() {
        val t = h.table("race_older_first")

        forceFirstWrites(t, holder = OLDER, contender = NEWER)

        stored(t.id) shouldBe NEWER.stored
        inventory.forTable(t.id) shouldBe NEWER.measured
    }

    @Test
    fun `two first writes, the newer one first - the waiting older one is skipped`() {
        val t = h.table("race_newer_first")

        forceFirstWrites(t, holder = NEWER, contender = OLDER)

        stored(t.id) shouldBe NEWER.stored
        inventory.forTable(t.id) shouldBe NEWER.measured
    }

    /**
     * [holder] writes [table]'s first inventory and keeps its transaction open; [contender] writes while the table is
     * still empty to everyone else; the holder commits once Postgres reports the contender blocked by it. Both return.
     */
    private fun forceFirstWrites(
        table: MaintenanceTable,
        holder: Write,
        contender: Write,
    ) {
        val pool = Executors.newFixedThreadPool(2)
        val release = CountDownLatch(1)
        val contenderEnded = CountDownLatch(1)
        try {
            LakeTestDb.connect().use { probe ->
                val holderPid = CompletableFuture<Int>()
                val held =
                    pool.submit(
                        Callable {
                            writeInTransaction(table, holder) {
                                holderPid.complete(it)
                                check(release.await(AWAIT_SECONDS, TimeUnit.SECONDS)) { "the holder was never released" }
                            }
                        }.reportingTo(holderPid),
                    )
                val first = holderPid.get(AWAIT_SECONDS, TimeUnit.SECONDS)
                stored(table.id, probe).rows shouldBe emptyMap() // the holder's six rows are not committed
                val contenderPid = CompletableFuture<Int>()
                val waiting =
                    pool.submit(
                        Callable {
                            try {
                                writeInTransaction(table, contender, started = { contenderPid.complete(it) })
                            } finally {
                                contenderEnded.countDown()
                            }
                        }.reportingTo(contenderPid),
                    )
                val second = contenderPid.get(AWAIT_SECONDS, TimeUnit.SECONDS)
                awaitBlocked(probe, blocked = second, by = first, ended = contenderEnded)
                println("(996 race) ${table.name}: backend $second blocked by $first")
                release.countDown()
                held.get(AWAIT_SECONDS, TimeUnit.SECONDS)
                waiting.get(AWAIT_SECONDS, TimeUnit.SECONDS)
            }
        } finally {
            release.countDown()
            pool.shutdownNow()
            check(pool.awaitTermination(AWAIT_SECONDS, TimeUnit.SECONDS)) { "a writer outlived the race" }
        }
    }

    /** One repository write inside an outer transaction of its own; [started] and [written] get the backend's PID. */
    private fun writeInTransaction(
        table: MaintenanceTable,
        write: Write,
        started: (Int) -> Unit = {},
        written: (Int) -> Unit = {},
    ) = TransactionTemplate(DataSourceTransactionManager(LakeTestDb.dataSource)).executeWithoutResult {
        val pid = LakeTestDb.jdbc.queryForObject("SELECT pg_backend_pid()", Int::class.java)!!
        started(pid)
        inventory.replace(table.id, write.runId, write.measuredAt, write.breakdown)
        written(pid)
    }

    /** A writer that fails before it names its backend fails the race with its own error, not with a timeout. */
    private fun <T> Callable<T>.reportingTo(pid: CompletableFuture<Int>): Callable<T> =
        Callable { runCatching { call() }.onFailure(pid::completeExceptionally).getOrThrow() }

    /** Until `pg_blocking_pids` names [by] for [blocked]: autocommit reads on [probe], under the five-second statement bound. */
    private fun awaitBlocked(
        probe: Connection,
        blocked: Int,
        by: Int,
        ended: CountDownLatch,
    ) {
        val end = System.nanoTime() + BLOCKED_WITHIN.toNanos()
        probe.prepareStatement("SELECT ? = ANY(pg_blocking_pids(?))").use { statement ->
            statement.setInt(1, by)
            statement.setInt(2, blocked)
            while (true) {
                val isBlocked = statement.executeQuery().use { it.next() && it.getBoolean(1) }
                if (isBlocked) return
                check(!ended.await(POLL_MILLIS, TimeUnit.MILLISECONDS)) { "the contender ended without waiting for the holder" }
                check(System.nanoTime() < end) { "backend $blocked was not blocked by $by within $BLOCKED_WITHIN" }
            }
        }
    }

    /** [block] with every insert of [table]'s last inventory row refused, the refusal counting the other runs' rows it can see. */
    private fun <T> refusingLastRow(
        table: MaintenanceTable,
        block: () -> T,
    ): T {
        val owner = LakeTestDb.ownerJdbc
        owner.execute(
            "CREATE FUNCTION refuse_996() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN " +
                "RAISE EXCEPTION '$REFUSAL with % prior rows left', " +
                "(SELECT count(*) FROM lake_storage_inventory WHERE table_id = NEW.table_id AND run_id <> NEW.run_id); END \$\$",
        )
        try {
            owner.execute(
                "CREATE TRIGGER refuse_996 BEFORE INSERT ON lake_storage_inventory FOR EACH ROW " +
                    "WHEN (NEW.table_id = '${table.id}' AND NEW.row_name = '${StorageRow.entries.last().wire}') " +
                    "EXECUTE FUNCTION refuse_996()",
            )
            return block()
        } finally {
            owner.execute("DROP FUNCTION refuse_996() CASCADE")
        }
    }

    /** A later cleanup's observation of the same table: another run, one second on, one more unreferenced object. */
    private fun laterSample(older: CleanupObservation): CleanupObservation {
        val listingTime = older.listingTime + Duration.ofSeconds(1)
        val key = older.location.substringAfter("://").substringAfter('/') + "/data/later.parquet"
        return older.copy(
            runId = UUID.randomUUID(),
            listingTime = listingTime,
            inventory = older.inventory + ListedObject(key, LATER_BYTES, listingTime),
        )
    }

    private fun breakdownOf(observation: CleanupObservation): StorageBreakdown {
        val input = ClassifierInput.of(observation)
        return StorageBreakdown.of(input.listing, StorageClassifier.place(input))
    }

    private fun stored(tableId: UUID): Stored = LakeTestDb.connect().use { stored(tableId, it) }

    /** The table's rows by this test's own SQL, never the repository's read. */
    private fun stored(
        tableId: UUID,
        connection: Connection,
    ): Stored =
        connection
            .prepareStatement(
                "SELECT row_name, object_count, bytes, measured_at, run_id FROM lake_storage_inventory WHERE table_id = ?",
            ).use { statement ->
                statement.setObject(1, tableId)
                statement.executeQuery().use { rs ->
                    val rows = mutableMapOf<String, Pair<Long, Long>>()
                    val times = mutableSetOf<Instant>()
                    val runs = mutableSetOf<UUID>()
                    while (rs.next()) {
                        rows[rs.getString("row_name")] = rs.getLong("object_count") to rs.getLong("bytes")
                        times += rs.getObject("measured_at", OffsetDateTime::class.java).toInstant()
                        runs += rs.getObject("run_id", UUID::class.java)
                    }
                    Stored(rows, times, runs)
                }
            }

    /** What the table holds: figures by row name, and every distinct time and run among the rows (one each when unmixed). */
    private data class Stored(
        val rows: Map<String, Pair<Long, Long>>,
        val times: Set<Instant>,
        val runs: Set<UUID>,
    ) {
        companion object {
            fun of(
                runId: UUID,
                at: Instant,
                breakdown: StorageBreakdown,
            ) = Stored(
                breakdown.rows.map { (row, figure) -> row.wire to (figure.objects to figure.bytes) }.toMap(),
                setOf(at),
                setOf(runId),
            )
        }
    }

    private class Write(
        val measuredAt: Instant,
        val breakdown: StorageBreakdown,
    ) {
        val runId: UUID = UUID.randomUUID()
        val stored get() = Stored.of(runId, measuredAt, breakdown)
        val measured get() = StorageInventory.Measured(measuredAt, runId, breakdown)
    }

    private companion object {
        const val CURRENT_BYTES = 1009
        const val LATER_BYTES = 4001L
        const val REFUSAL = "996 refused the last row"

        // Each sample's six rows hold six different figures, and no two samples share one.
        const val FIRST = 100L
        const val SECOND = 200L
        const val OTHER = 300L

        val MICROSECOND: Duration = Duration.ofNanos(1_000)

        /** Finer than TIMESTAMPTZ holds: stored as [TIE_STORED], which is EARLIER than this value. */
        val TIE: Instant = Instant.parse("2026-12-20T12:00:00.123456400Z")
        val TIE_STORED: Instant = Instant.parse("2026-12-20T12:00:00.123456Z")

        val OLDER = Write(Instant.parse("2026-12-20T12:00:00Z"), sample(FIRST))
        val NEWER = Write(Instant.parse("2026-12-20T12:00:01Z"), sample(SECOND))

        /** Inside the production writer's five-second statement bound, which the contender's wait runs under. */
        val BLOCKED_WITHIN: Duration = Duration.ofSeconds(4)
        const val POLL_MILLIS = 10L
        const val AWAIT_SECONDS = 15L

        fun sample(base: Long): StorageBreakdown =
            StorageBreakdown.stored(StorageRow.entries.associateWith { RowFigure(base + it.ordinal, (base + it.ordinal) * base) })
    }
}
