package co.datapipelines.lake.maintenance.cleanup

import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.LeaseHandle
import co.datapipelines.lake.LeaseKind
import co.datapipelines.lake.LeaseOutcome
import co.datapipelines.lake.maintenance.MaintenanceHarness
import co.datapipelines.lake.maintenance.MaintenanceOutcome
import co.datapipelines.lake.maintenance.MaintenanceTable
import co.datapipelines.lake.maintenance.PartResult
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Brief 962 B (C7, C10, C15) and D7 on Postgres and MinIO: every key a cleanup deletes is decided under the table lease
 * from a reachability read taken after the acquire; a never-published table loses an abandoned append's files after the
 * grace with no commit; another run's marker goes only once that run's row is terminal; and the lease-hold time with
 * 5,000 orphans. Ages are moved by the listing decorator only ([AgingS3Client]); the remover's clock is real.
 */
class CleanupOrphanIntegrationTest {
    private val h = CleanupHarness()

    @BeforeEach
    fun reset() = h.reset()

    @AfterEach
    fun close() {
        LakeTestDb.ownerJdbc.execute("DROP TRIGGER IF EXISTS $GATE_TRIGGER ON iceberg_tables")
        LakeTestDb.ownerJdbc.execute("DROP TRIGGER IF EXISTS $HOLD_TRIGGER ON iceberg_tables")
        LakeTestDb.ownerJdbc.execute("DROP FUNCTION IF EXISTS test_962_hold()")
        h.close()
    }

    @Test
    fun `C7a a late commit held past its deadline - the acquire is refused, busy, nothing deleted, then its files survive`() {
        val t = h.table("c7a")
        h.append(t)
        val orphan = h.orphan(t)
        h.store.age = CleanupHarness.OLD
        val held = holdLateCommit(t)
        try {
            val keys = keys(t)

            val refused = h.cleanup().run(h.run(t))

            refused.outcome shouldBe MaintenanceOutcome.BUSY
            keys(t) shouldBe keys
            println("(962 C7a) refused at the acquire: outcome=${refused.outcome} deleted=${refused.figures.files} expected=0")
        } finally {
            held.release()
        }
        val late = held.landed()

        val after = h.cleanup().run(h.run(t))

        h.exists(late) shouldBe true
        h.exists(orphan) shouldBe false
        after.figures.files shouldBe 1
        println("(962 C7a) after the late commit landed: deleted=${after.figures.files} expected=1 (the orphan), its file kept")
    }

    @Test
    fun `C7b a late commit held past its deadline - the cleanup's acquire waits behind it, and its fresh read deletes none of its files`() {
        val t = h.table("c7b")
        h.append(t)
        val orphan = h.orphan(t)
        h.store.age = CleanupHarness.OLD
        val held = holdLateCommit(t)
        val cleanup =
            try {
                val waiting = CompletableFuture.supplyAsync { h.cleanup().run(h.run(t, leases = h.patientLeases())) }
                awaitLockWaiters(2) shouldBe true // the held commit (advisory) and the cleanup's acquire (the lease row)
                waiting
            } finally {
                held.release()
            }
        val late = held.landed()
        val result: PartResult = cleanup.get(MaintenanceHarness.WAIT_SECONDS, TimeUnit.SECONDS)

        h.exists(late) shouldBe true
        h.exists(orphan) shouldBe false
        result.figures.files shouldBe 1
        h.snapshotIds(t).size shouldBe 2 // the first append and the late one: the cleanup's read saw it land
        println(
            "(962 C7b) waited behind the late commit: outcome=${result.outcome} deleted=${result.figures.files} expected=1 (the orphan)",
        )
    }

    @Test
    fun `C10 a never-published table loses an abandoned first append's files after the grace, also deprecated, with no commit`() {
        listOf("active", "deprecated").forEach { status ->
            val t = h.status(h.table("c10_$status"), status)
            val abandoned = List(2) { h.orphan(t) }
            val young = h.orphan(t).also { h.store.young += it }
            h.store.age = CleanupHarness.OLD
            val revisions = h.revisionCount(t)

            val result = h.cleanup().run(h.run(t))

            result.outcome shouldBe MaintenanceOutcome.DONE
            abandoned.forEach { h.exists(it) shouldBe false }
            h.exists(young) shouldBe true
            h.revisionCount(t) shouldBe revisions
            result.details["floor"] shouldBe ExpiryFloor.NOT_APPLICABLE
            result.figures.files shouldBe 2
            h.store.young.clear()
            h.store.age = Duration.ZERO
            println("(962 C10) $status: deleted=${result.figures.files} expected=2, young kept, revisions=$revisions→${h.revisionCount(t)}")
        }
    }

    @Test
    fun `C15 the production RunStates lets a crashed run's marker go only once its row is terminal, and a marker with no row stays`() {
        val t = h.table("c15")
        h.append(t)
        val terminal = listOf("finished", "failed", "abandoned").associateWith { h.runRow(t, it) }
        val live = h.runRow(t, "running")
        val unknown = UUID.randomUUID()
        val target = h.target(t)
        (terminal.values + live + unknown).forEach {
            h.put(target.markerKey(it), 0)
            h.store.agedMarkers += target.markerKey(it) // other runs' markers, older than the grace
        }
        h.store.age = CleanupHarness.OLD

        val first = h.cleanup().run(h.run(t))

        terminal.values.forEach { h.exists(target.markerKey(it)) shouldBe false }
        h.exists(target.markerKey(live)) shouldBe true
        h.exists(target.markerKey(unknown)) shouldBe true
        first.details["left_marker_run_live"] shouldBe 1
        first.details["left_marker_run_unknown"] shouldBe 1
        first.figures.files shouldBe terminal.size.toLong()

        h.setRunState(live, "failed") // the live run crashes and is recorded

        val second = h.cleanup().run(h.run(t))

        h.exists(target.markerKey(live)) shouldBe false
        h.exists(target.markerKey(unknown)) shouldBe true
        second.figures.files shouldBe 1
        val left = first.details.filterKeys { it.startsWith("left_") }
        println(
            "(962 C15) pass1 deleted=${first.figures.files} expected=3 (finished, failed, abandoned) left=$left; " +
                "pass2 deleted=${second.figures.files} expected=1 (the run now failed); the marker with no row stays",
        )
    }

    @Test
    fun `D7 the lease is held through the deletion of 5,000 orphans - the hold time, measured`() {
        val t = h.table("d7")
        h.append(t)
        val orphans = h.orphans(t, ORPHANS)
        h.store.age = CleanupHarness.OLD

        val started = System.nanoTime()
        val result = h.cleanup().run(h.run(t))
        val held = Duration.ofNanos(System.nanoTime() - started)

        result.figures.files shouldBe ORPHANS.toLong()
        orphans.none { h.exists(it) } shouldBe true
        println(
            "(962 D7) orphans=$ORPHANS deleted=${result.figures.files} expected=$ORPHANS batches=${h.faults.deleteCalls.size} " +
                "lease held at most ${held.toMillis() / MILLIS} s ${held.toMillis() % MILLIS} ms (the part's acquire-to-release wall time)",
        )
    }

    /** The test's own listing of [t] (keys only, `dp/` keys apart: the passes' own markers come and go). */
    private fun keys(t: MaintenanceTable): Set<String> =
        h
            .listing(t)
            .map { it.key }
            .filterNot { "/dp/" in it }
            .toSet()

    /** A commit of [table] that passed the fence, held inside its transaction until [release], past its lease's deadline. */
    private inner class HeldCommit(
        private val lock: Connection,
        private val commit: CompletableFuture<String>,
    ) {
        fun release() {
            runCatching { lock.createStatement().use { it.execute("SELECT pg_advisory_unlock_all()") } }
            lock.close()
        }

        fun landed(): String = commit.get(MaintenanceHarness.WAIT_SECONDS, TimeUnit.SECONDS)
    }

    /**
     * Starts a commit of [table] and holds it past its lease's deadline, however slowly it starts (#1388).
     *
     * The commit's update stops twice. At the gate, before the fence, its transaction has begun but it holds no lease row:
     * there the generous deadline is moved to the present. The fence compares the deadline with the transaction's start, so
     * it still passes; it then share-locks the lease row, which is why the deadline cannot be moved any later. The hold
     * comes after it.
     */
    private fun holdLateCommit(table: MaintenanceTable): HeldCommit {
        createStops()
        val deadline = h.m.dbNow() + GENEROUS
        val outcome = LakeTestDb.leases.acquire(LeaseKind.TABLE, table.leaseName, UUID.randomUUID(), GENEROUS, deadline, "test-962-late")
        val lease = (outcome as? LeaseOutcome.Acquired)?.lease ?: error("writer lease not acquired: $outcome")
        val lock = LakeTestDb.connect()
        lock.createStatement().use { it.execute("SELECT pg_advisory_lock($GATE_KEY), pg_advisory_lock($HOLD_KEY)") }
        val held = HeldCommit(lock, CompletableFuture.supplyAsync { h.appendUnder(table, lease) })
        return runCatching {
            awaitStoppedAt(GATE_KEY) shouldBe true
            val passed = endLeaseNow(lease)
            lock.createStatement().use { it.execute("SELECT pg_advisory_unlock($GATE_KEY)") }
            awaitStoppedAt(HOLD_KEY) shouldBe true
            h.m.awaitDbPast(passed)
            held
        }.onFailure { held.release() }.getOrThrow()
    }

    /**
     * The two stops of a pointer update: a trigger that sorts before `dp_fence` and one that runs after the row is written.
     * A stop lifts the writer's own five-second lock timeout, so a slow test cannot end the commit it is holding; the
     * writer's statement timeout still bounds it.
     */
    private fun createStops() {
        LakeTestDb.ownerJdbc.execute(
            "CREATE OR REPLACE FUNCTION test_962_hold() RETURNS trigger LANGUAGE plpgsql AS " +
                "\$\$ BEGIN PERFORM set_config('lock_timeout', '0', true); " +
                "PERFORM pg_advisory_xact_lock_shared(TG_ARGV[0]::bigint); RETURN NEW; END \$\$",
        )
        LakeTestDb.ownerJdbc.execute(
            "CREATE TRIGGER $GATE_TRIGGER BEFORE UPDATE ON iceberg_tables FOR EACH ROW EXECUTE FUNCTION test_962_hold('$GATE_KEY')",
        )
        LakeTestDb.ownerJdbc.execute(
            "CREATE TRIGGER $HOLD_TRIGGER AFTER UPDATE ON iceberg_tables FOR EACH ROW EXECUTE FUNCTION test_962_hold('$HOLD_KEY')",
        )
    }

    /** Moves the expiry and the deadline of [lease] to the catalog's present, and answers that instant. */
    private fun endLeaseNow(lease: LeaseHandle): Instant =
        requireNotNull(
            LakeTestDb.ownerJdbc.queryForObject(
                "UPDATE lake_leases SET expires_at = n.at, deadline_at = n.at FROM (SELECT clock_timestamp() AS at) n " +
                    "WHERE operation_id = ? RETURNING deadline_at",
                Timestamp::class.java,
                lease.operationId,
            ),
        ).toInstant()

    /** Polls `pg_locks` until a backend waits for the advisory lock [key]; the bound is only ever reached by a failure. */
    private fun awaitStoppedAt(key: Int): Boolean {
        val end = System.nanoTime() + START_BOUND.toNanos()
        while (System.nanoTime() < end) {
            val waiting =
                LakeTestDb.ownerJdbc.queryForObject(
                    "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted AND classid = 0 AND objid = $key",
                    Int::class.java,
                )
            if (waiting != 0) return true
            Thread.sleep(POLL_MILLIS)
        }
        return false
    }

    /** Polls `pg_stat_activity` on its own connection until [count] backends wait on a lock. */
    private fun awaitLockWaiters(count: Int): Boolean {
        val end = System.nanoTime() + Duration.ofSeconds(MaintenanceHarness.WAIT_SECONDS).toNanos()
        LakeTestDb.connect().use { probe ->
            while (System.nanoTime() < end) {
                if (lockWaiters(probe) >= count) return true
                Thread.sleep(POLL_MILLIS)
            }
        }
        return false
    }

    private fun lockWaiters(probe: java.sql.Connection): Int =
        probe
            .prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND pid <> pg_backend_pid()")
            .use { it.executeQuery().use { rs -> rs.next().let { rs.getInt(1) } } }

    private companion object {
        const val GATE_KEY = 1388
        const val HOLD_KEY = 962

        /** Triggers of one event run in name order: this one before `dp_fence`. */
        const val GATE_TRIGGER = "aa_test_962_gate"
        const val HOLD_TRIGGER = "zz_test_962_hold"

        /** The late writer's lease: far longer than its append can take to start. */
        val GENEROUS: Duration = Duration.ofMinutes(5)
        val START_BOUND: Duration = Duration.ofSeconds(60)
        const val POLL_MILLIS = 50L
        const val ORPHANS = 5_000
        const val MILLIS = 1000
    }
}
