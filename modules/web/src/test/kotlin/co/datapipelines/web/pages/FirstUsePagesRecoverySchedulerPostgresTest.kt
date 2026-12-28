package co.datapipelines.web.pages

import co.datapipelines.application.pages.PagesRecoveryReport
import co.datapipelines.application.pages.PagesRecoverySweep
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WorkspacePrefix.State
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.config.PagesRecoveryScheduler
import co.datapipelines.web.config.PagesRecoverySchedulingConfiguration
import co.datapipelines.web.release.JdbcReleaseMutationGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.measureNanoTime

/**
 * #1431: a first use that stops at any seam of its single writer. Each case first asserts what is durable, then that
 * admission, a starting peer and a young sweep change nothing, then that the aged sweep finishes it under the operation the
 * writer recorded first, and then that the workspace takes the next write.
 */
class FirstUsePagesRecoverySchedulerPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val clock = SkewedClock()
    private val workspace = UUID.randomUUID()
    private val reports = mutableListOf<PagesRecoveryReport>()
    private var now = 0L
    private lateinit var rig: EnrolledWriterRig
    private lateinit var scheduler: PagesRecoveryScheduler

    @BeforeEach
    fun enroll() {
        // A starting peer refuses rows of another installation, and every suite of this module enrolls its own.
        SharedPostgres.ownerJdbc.execute("TRUNCATE site_continuity, sites, site_content_stores CASCADE")
        insert(workspace)
        rig = EnrolledWriterRig(root, jdbc, transaction, JdbcReleaseMutationGuard(jdbc, CrashSeams.BUDGET_SECONDS.toInt(), clock))
        scheduler = PagesRecoveryScheduler(PagesRecoverySweep(rig.rules, transaction, jdbc, AGE, clock = { now }), reports::add)
    }

    @AfterEach
    fun `no witness read held a metadata transaction`() {
        rig.probe.insideTransaction shouldBe 0
    }

    internal data class Crash(
        val caller: Caller,
        val seam: Seam,
        val cause: Cause,
    )

    @Test
    fun `the inventory names every caller, seam and cause exactly once`() {
        val inventory = crashes()
        inventory.shouldBeUnique()
        inventory.filter { it.caller == Caller.MUTATE }.map { it.cause } shouldBe Cause.entries
        inventory.groupingBy { it.seam }.eachCount() shouldBe
            mapOf(Seam.PRE_S1 to 4, Seam.POST_S1 to 7, Seam.POST_S2 to 8, Seam.POST_RESERVE to 6, Seam.POST_COMMIT to 9)
        inventory.groupingBy { it.caller }.eachCount() shouldBe mapOf(Caller.MUTATE to 28, Caller.STEP to 2, Caller.SITE to 4)
        inventory.size shouldBe CASES
    }

    @ParameterizedTest
    @MethodSource("crashes")
    internal fun `a first use that stops leaves one recoverable state`(crash: Crash) {
        val left = crash.cause.left
        val operation = crashed(crash)

        durable(left, operation)
        val head = rig.head()
        admission(left.refusal)
        rig.startPeer()
        tick() shouldBe PagesRecoveryReport(true, if (left.marker == null) 0 else scanned(), left.recovered, 0, 0)
        rig.head() shouldBe head
        durable(left, operation)

        now += AGE.toNanos()
        recovers(left)
        val outcomes = left.outcomes.ifEmpty { if (left.recovered == 0) emptyList() else listOf("CANCELLED") }
        rig.outcomes(workspace) shouldBe outcomes
        name() shouldBe if (left.applied) "After" else "Before"
        if (operation != null) settledUnder(operation, left.applied)
        nextWrite(crash, left, outcomes)
    }

    /** An upgraded V83 row has no record; its first reservation is an ordinary one from a confirmed zero. */
    @Test
    fun `a committed sequence one over a confirmed zero marker is settled once by the sweep`() {
        rig.change(workspace)
        val zero = UUID.randomUUID().also(::insert)
        jdbc.update(
            "INSERT INTO site_continuity(workspace_id, installation_id, committed_sequence, metadata_epoch) " +
                "SELECT ?, installation_id, 0, 0 FROM site_continuity WHERE workspace_id = ?",
            zero,
            workspace,
        ) shouldBe 1
        rig.peer.join(rig.peer.observe(rig.scope(zero)))
        CrashSeams(rig, source, jdbc, zero, clock).use { seams ->
            Cause.DEATH_BEFORE_SETTLE.plant(seams)
            shouldThrow<WriterKilled> { write(Caller.MUTATE, "After", zero) }
        }
        rig.state(zero) shouldBe State.PENDING
        rig.startPeer()

        tick() shouldBe PagesRecoveryReport(true, 2, 1, 0, 0)
        now += AGE.toNanos()
        tick() shouldBe PagesRecoveryReport(true, 2, 0, 1, 0)
        tick() shouldBe PagesRecoveryReport(true, 2, 0, 0, 0)
        rig.committed(zero) shouldBe 1L
        rig.outcomes(zero) shouldBe listOf("COMMITTED")
        name(zero) shouldBe "After"
    }

    /**
     * Another session holds the row lock of a recorded first use: the production scheduler's sweep gives up on it at its own
     * statement bound, finishes the sibling in the same tick, and finishes this one later under the operation it recorded.
     */
    @Test
    fun `a first use whose row is locked is cancelled at the statement bound and its sibling recovers in the same tick`() {
        val sibling = UUID.randomUUID().also(::insert)
        val operation = rig.interrupted(workspace, WitnessKind.MEMBERSHIP)
        val beside = rig.interrupted(sibling, WitnessKind.RESERVE)
        val tap = StatementTap(source)
        val bounds = ReleaseBounds()
        val age = PagesRecoverySchedulingConfiguration.minimumAge(bounds).toNanos()
        val production =
            PagesRecoverySchedulingConfiguration.scheduler(
                rig.rules,
                DataSourceTransactionManager(tap),
                NamedParameterJdbcTemplate(tap),
                bounds,
                clock = { now },
                onReport = reports::add,
            )
        production.sweep()
        reports.single() shouldBe PagesRecoveryReport(true, 2, 2, 0, 0)
        now += age

        val elapsed = lockedOut(production)
        elapsed shouldBeInRange 4_000L..9_000L
        reports.last() shouldBe PagesRecoveryReport(true, 2, 0, 1, 1)
        rig.committed(sibling) shouldBe 1L
        rig.witnessed(sibling) shouldBe listOf(beside to "CANCELLED")
        val stopped = rig.peer.observe(rig.scope(workspace))
        stopped.state shouldBe State.PENDING
        stopped.pending?.operationId shouldBe operation
        rig.rows("site_operations", workspace) shouldBe 0
        recordedOperation() shouldBe operation
        tap.executedStatements().filter { it.sqlState != null }.map { it.sqlState } shouldBe listOf("57014")

        repeat(2) {
            production.sweep()
            now += age
        }
        reports.last() shouldBe PagesRecoveryReport(true, 2, 0, 1, 0)
        settledUnder(operation, applied = false)
        val recorded = tap.executedStatements()
        for (part in listOf("first_use_clean", "FOR UPDATE", "INSERT INTO site_operations", "UPDATE site_continuity")) {
            withClue(part) { recorded.any { part in it.sql } shouldBe true }
        }
        for (statement in recorded) {
            withClue(statement) { (statement.queryTimeout to statement.networkTimeout) shouldBe (5 to 10_000) }
        }
    }

    /** One sweep of [production] on its own thread while this one holds the workspace's marker row; its duration in ms. */
    private fun lockedOut(production: PagesRecoveryScheduler): Long {
        val worker = Executors.newSingleThreadExecutor()
        try {
            return source.connection.use { holder ->
                holder.autoCommit = false
                try {
                    holdMarker(holder)
                    val sweep = worker.submit<Long> { Duration.ofNanos(measureNanoTime { production.sweep() }).toMillis() }
                    sweep.get(LOCKED_SECONDS, TimeUnit.SECONDS)
                } finally {
                    holder.rollback()
                }
            }
        } finally {
            worker.shutdownNow()
        }
    }

    private fun holdMarker(holder: Connection) {
        holder.prepareStatement("SELECT 1 FROM site_continuity WHERE workspace_id = ? FOR UPDATE").use { lock ->
            lock.setObject(1, workspace)
            lock.executeQuery().use { it.next() shouldBe true }
        }
    }

    /** Runs the first use into [crash], checks what its caller saw, and answers the operation it recorded, if it got that far. */
    private fun crashed(crash: Crash): UUID? {
        var recorded: UUID? = null
        CrashSeams(rig, source, jdbc, workspace, clock).use { seams ->
            crash.cause.plant(seams)
            // The recorded operation is read as soon as S1 is durable, on a connection of its own.
            val planted = rig.transactions.afterCommit
            rig.transactions.afterCommit = {
                if (recorded == null) recorded = recordedOperation()
                planted()
            }
            val outcome = runCatching { write(crash.caller, "After", workspace, seams.effect) }
            replied(crash, seams, outcome)
            seams.fired shouldBe 1
        }
        return recorded
    }

    private fun replied(
        crash: Crash,
        seams: CrashSeams,
        outcome: Result<Any>,
    ) {
        val thrown = outcome.exceptionOrNull()
        when (val reply = crash.cause.reply) {
            is Reply.Refused -> {
                val code = if (crash.caller == Caller.SITE) reply.code.replace("shape.", "page.") else reply.code
                (thrown as? DatapipelinesException)?.code shouldBe code
            }

            is Reply.Thrown -> {
                checkNotNull(thrown) shouldBeSameInstanceAs checkNotNull(seams.planted)
                thrown.suppressed.size shouldBe reply.suppressed
            }

            Reply.Dies -> {
                (thrown is WriterKilled) shouldBe true
            }

            Reply.Returns -> {
                outcome.getOrThrow() shouldBe if (crash.caller == Caller.SITE) SITE_REVISION else "done"
            }
        }
    }

    private fun durable(
        left: Left,
        operation: UUID?,
    ) {
        val prefix = rig.peer.observe(rig.scope(workspace))
        prefix.state shouldBe left.state
        val rows =
            jdbc.query(
                "SELECT committed_sequence, metadata_epoch, first_use_fence, first_use_operation_id FROM site_continuity " +
                    "WHERE workspace_id = ?",
                { row, _ ->
                    val record = row.getObject(3, Long::class.javaObjectType)?.let { it to row.getObject(4, UUID::class.java) }
                    (row.getLong(1) to row.getLong(2)) to record
                },
                workspace,
            )
        rows shouldBe listOfNotNull(left.marker?.let { it to if (left.recorded) prefix.deployment.fence to operation else null })
        rig.outcomes(workspace) shouldBe left.outcomes
        name() shouldBe if (left.applied) "After" else "Before"
        prefix.pending?.operationId shouldBe if (left.state == State.PENDING) checkNotNull(operation) else null
        (operation == null) shouldBe (left == Left.NOTHING)
    }

    private fun recovers(left: Left) {
        RecoveryLogCapture(PagesRecoveryScheduler::class.java, PagesRecoverySweep::class.java).use { logs ->
            val scanned = if (left.marker == null) 0 else scanned()
            tick() shouldBe PagesRecoveryReport(true, scanned, 0, left.recovered, 0)
            val line = "event=pages.recovery.tick scanned=$scanned awaiting=0 recovered=1 deferred=0"
            logs.messages() shouldBe if (left.recovered == 0) emptyList() else listOf(line)
        }
    }

    /** Both stores hold sequence one under [operation], and the record is gone. */
    private fun settledUnder(
        operation: UUID,
        applied: Boolean,
    ) {
        rig.committed(workspace) shouldBe 1L
        rig.witnessed(workspace) shouldBe listOf(operation to if (applied) "COMMITTED" else "CANCELLED")
        val receipts =
            jdbc.queryForList(
                "SELECT operation_id FROM site_operations WHERE workspace_id = ? AND reserved_sequence = 1",
                UUID::class.java,
                workspace,
            )
        receipts shouldBe listOf(operation)
        recordedOperation() shouldBe null
        rig.startPeer()
    }

    private fun nextWrite(
        crash: Crash,
        left: Left,
        outcomes: List<String>,
    ) {
        if (crash.cause == Cause.WORKSPACE_DELETED) {
            shouldThrow<DatapipelinesException> { write(crash.caller, "Next") }.code shouldBe "workspace.not_found"
            rig.rows("site_continuity", workspace) shouldBe 0
            return
        }
        admission(null)
        write(crash.caller, "Next")
        name() shouldBe "Next"
        rig.committed(workspace) shouldBe left.next
        rig.outcomes(workspace) shouldBe outcomes + "COMMITTED"
    }

    private fun admission(code: String?) {
        withClue("pin") {
            runCatching { rig.continuity.pin(workspace) }.exceptionOrNull()?.let { (it as DatapipelinesException).code } shouldBe code
        }
    }

    private fun tick(): PagesRecoveryReport {
        reports.clear()
        scheduler.sweep()
        return reports.single()
    }

    /** A moved head leaves its sibling's row beside the crashed workspace. */
    private fun scanned(): Int = checkNotNull(jdbc.queryForObject("SELECT count(*) FROM site_continuity", Int::class.java))

    private fun recordedOperation(): UUID? =
        jdbc
            .queryForList("SELECT first_use_operation_id FROM site_continuity WHERE workspace_id = ?", UUID::class.java, workspace)
            .singleOrNull()

    private fun write(
        caller: Caller,
        name: String,
        id: UUID = workspace,
        then: () -> Unit = {},
    ): Any {
        val change = {
            jdbc.update("UPDATE workspaces SET display_name = ? WHERE id = ?", name, id) shouldBe 1
            then()
        }
        return when (caller) {
            Caller.MUTATE -> rig.writer.mutate(DesignAddress(id, DesignKind.SHAPE, UUID.randomUUID()), {}) { change().let { "done" } }
            Caller.STEP -> rig.writer.step(id, DesignKind.SHAPE) { change().let { "done" } }
            Caller.SITE -> rig.writer.site(id, {}) { change().let { SITE_REVISION } }
        }
    }

    private fun insert(id: UUID) {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", id, "fu-$id") shouldBe 1
    }

    private fun name(id: UUID = workspace): String? =
        jdbc.queryForObject("SELECT display_name FROM workspaces WHERE id = ?", String::class.java, id)

    private companion object {
        val AGE: Duration = Duration.ofSeconds(30)
        const val SITE_REVISION = 7L
        const val CASES = 34
        const val LOCKED_SECONDS = 25L

        @JvmStatic
        fun crashes(): List<Crash> {
            val deaths = listOf(Cause.DEATH_AFTER_S1, Cause.DEATH_AFTER_S2)
            return Cause.entries.map { Crash(Caller.MUTATE, it.seam, it) } +
                deaths.map { Crash(Caller.STEP, it.seam, it) } +
                (deaths + Cause.S3B_REPLY_LOST + Cause.SETTLE_READBACK_LOST).map { Crash(Caller.SITE, it.seam, it) }
        }
    }
}
