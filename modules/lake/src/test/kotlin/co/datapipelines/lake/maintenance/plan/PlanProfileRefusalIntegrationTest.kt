package co.datapipelines.lake.maintenance.plan

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.maintenance.MaintenanceTable
import co.datapipelines.lake.maintenance.plan.MaintenancePartNames.CLEANUP
import co.datapipelines.lake.maintenance.plan.MaintenancePartNames.COMPACTION
import co.datapipelines.lake.maintenance.plan.PlanHarness.FileSpec
import co.datapipelines.lake.profiles.LakeProfileFixtures
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.pipeline.PipelineErrorCodes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.io.PrintWriter
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ExecutionException
import javax.sql.DataSource

/**
 * #1015: a stored lake profile that fails validation is isolated to the tables using it across both planner reads
 * (`startAttempt` and `decisionInputs`), emitting one safe WARN per refused profile id per pass while healthy tables
 * keep being measured, decided and enqueued.
 */
class PlanProfileRefusalIntegrationTest {
    private val h = PlanHarness()
    private val plannerLog = LoggerFactory.getLogger(MaintenancePlanner::class.java) as Logger
    private val registered = setOf(CLEANUP, COMPACTION)
    private val fixedClock = Clock.fixed(Instant.parse("2026-11-14T12:00:00Z"), ZoneOffset.UTC)

    @BeforeEach
    fun clean() = h.reset()

    @AfterEach
    fun close() = h.close()

    private data class UsageRow(
        val day: String,
        val measuredAt: Instant,
        val bytes: Long,
        val rows: Long,
        val files: Long,
    )

    private fun usage(table: MaintenanceTable): List<UsageRow> =
        LakeTestDb.jdbc.query(
            "SELECT usage_day::text, measured_at, current_bytes, current_rows, current_files " +
                "FROM lake_storage_usage WHERE table_id = ? ORDER BY usage_day",
            { rs, _ ->
                UsageRow(
                    rs.getString(1),
                    rs.getTimestamp(2).toInstant(),
                    rs.getLong(3),
                    rs.getLong(4),
                    rs.getLong(5),
                )
            },
            table.id,
        )

    private fun planner(
        pageSize: Int = 3,
        readers: PlanReaders = h.readers(),
    ): MaintenancePlanner = h.planner(pageSize = pageSize, readers = readers, registered = registered, clock = fixedClock)

    private fun refusalWarns(events: List<ILoggingEvent>): List<ILoggingEvent> =
        events.filter { it.formattedMessage.startsWith(REFUSAL_EVENT_PREFIX) }

    private fun seededDueTable(
        name: String,
        profileName: String,
    ): MaintenanceTable {
        val table = h.table(name)
        if (profileName != "production") h.assign(table, profileName)
        h.append(table, FileSpec(DAY_1, 1 * MIB))
        return table
    }

    private fun resetQueueWithPrequeued(
        table: MaintenanceTable,
        dueAt: Instant,
    ) {
        h.queue.queued.clear()
        h.queue.enqueues.clear()
        h.queue.queued[table.id.toString()] = dueAt
    }

    private fun assertRefusedMeasurementPreserved(
        table: MaintenanceTable,
        before: StoredMeasurement,
        usageBefore: List<UsageRow>,
        profileId: UUID,
        corruptedUpdatedAt: Instant,
    ) {
        val after = h.measurement(table).shouldNotBeNull()
        after.figures shouldBe before.figures
        after.measuredAt shouldBe before.measuredAt
        after.figuresProfileId shouldBe before.figuresProfileId
        after.figuresProfileUpdatedAt shouldBe before.figuresProfileUpdatedAt
        after.attemptId shouldNotBe before.attemptId
        after.attemptedAt.isBefore(before.attemptedAt) shouldBe false
        after.attemptProfileId shouldBe profileId
        after.attemptProfileUpdatedAt shouldBe corruptedUpdatedAt
        after.errorCode shouldBe PipelineErrorCodes.Lake.PROFILE_INVALID
        usage(table) shouldBe usageBefore
    }

    @Test
    fun `corrupt shared profile isolates its two tables while healthy table is measured decided and enqueued`() {
        val bad1 = seededDueTable("bad_one", "production")
        val bad2 = seededDueTable("bad_two", "production")
        val healthy = seededDueTable("healthy_one", "development")

        // Positive control: with valid profiles, planner moves prequeued bad1 and enqueues bad2 and healthy.
        resetQueueWithPrequeued(bad1, PREQUEUED_DUE)
        h.pass(planner(pageSize = 3))
        h.queue.queued[bad1.id.toString()] shouldNotBe PREQUEUED_DUE
        h.queue.enqueues shouldContainExactlyInAnyOrder listOf(bad2.id.toString(), healthy.id.toString())
        assertPlanCounts(measured = 3, notMeasured = 0, withWork = 3, enqueued = 2, moved = 1)

        // Restore queue fixture and snapshot fresh figures and daily usage baselines.
        resetQueueWithPrequeued(bad1, PREQUEUED_DUE)
        val bad1Before = h.measurement(bad1).shouldNotBeNull()
        val bad2Before = h.measurement(bad2).shouldNotBeNull()
        val bad1UsageBefore = usage(bad1).also { it shouldHaveSize 1 }
        val bad2UsageBefore = usage(bad2).also { it shouldHaveSize 1 }
        val readsBefore = h.control.metadataReads.size

        // Corrupt shared profile via SQL with a fresh timestamp and target_file_bytes = 1 GiB.
        h.editProfile("production", LakeProfileFixtures.document("maintenance.target_file_bytes" to "1073741824"))
        val profileId = h.profileId("production")
        val corruptedUpdatedAt = h.profileUpdatedAt("production")
        corruptedUpdatedAt shouldNotBe bad1Before.attemptProfileUpdatedAt

        val events = capturingLogEvents(plannerLog) { h.pass(planner(pageSize = 3)) }

        h.control.metadataReads.drop(readsBefore) shouldContainExactly listOf(healthy.id)
        h.queue.enqueues shouldContainExactly listOf(healthy.id.toString())
        h.queue.queued[bad1.id.toString()] shouldBe PREQUEUED_DUE
        h.queue.queued.containsKey(bad2.id.toString()) shouldBe false
        h.queue.queued.containsKey(healthy.id.toString()) shouldBe true
        assertPlanCounts(measured = 1, notMeasured = 2, withWork = 1, enqueued = 1, moved = 0)
        h.repository
            .lastPlan()
            .shouldNotBeNull()
            .second.tasksStillQueued shouldBe 0
        assertRefusedMeasurementPreserved(bad1, bad1Before, bad1UsageBefore, profileId, corruptedUpdatedAt)
        assertRefusedMeasurementPreserved(bad2, bad2Before, bad2UsageBefore, profileId, corruptedUpdatedAt)

        val warn = refusalWarns(events).shouldHaveSize(1).single()
        warn.level shouldBe Level.WARN
        warn.throwableProxy.shouldBeNull()
        warn.formattedMessage shouldBe
            "event=lake.maintenance.plan_profile_invalid profile=production profile_id=$profileId " +
            "key=maintenance.target_file_bytes rule=out_of_range bound=16777216..536870912"
        warn.formattedMessage shouldNotContain "1073741824"
    }

    @Test
    fun `one-table page handles bad measurement, off-page decision refusal, per-pass warn, and repair`() {
        val bad = seededDueTable("paged_bad", "production")
        val healthy = seededDueTable("paged_healthy", "development")
        val planner = planner(pageSize = 1)
        repeat(2) { h.pass(planner) }
        h.queue.queued.clear()
        h.queue.enqueues.clear()

        h.editProfile("production", LakeProfileFixtures.document("maintenance.target_file_bytes" to "1073741824"))
        val profileId = h.profileId("production")
        val corruptedUpdatedAt = h.profileUpdatedAt("production")
        val readsBeforePass1 = h.control.metadataReads.size

        // Pass 1: bad is prioritized by changed profile pair; fails measurement, healthy is still planned and enqueued.
        val pass1Events = capturingLogEvents(plannerLog) { h.pass(planner) }
        h.control.metadataReads.drop(readsBeforePass1) shouldContainExactly emptyList()
        assertPlanCounts(measured = 0, notMeasured = 1, withWork = 1, enqueued = 1, moved = 0)
        h.measurement(bad).shouldNotBeNull().let {
            it.attemptProfileUpdatedAt shouldBe corruptedUpdatedAt
            it.errorCode shouldBe PipelineErrorCodes.Lake.PROFILE_INVALID
        }
        refusalWarns(pass1Events) shouldHaveSize 1

        // Pass 2: healthy is now oldest so bad is off-page; healthy is measured and moved, bad skipped in decisionInputs, 1 new WARN.
        val readsBeforePass2 = h.control.metadataReads.size
        val pass2Events = capturingLogEvents(plannerLog) { h.pass(planner) }
        h.control.metadataReads.drop(readsBeforePass2) shouldContainExactly listOf(healthy.id)
        assertPlanCounts(measured = 1, notMeasured = 0, withWork = 1, enqueued = 0, moved = 1)
        h.queue.queued.containsKey(bad.id.toString()) shouldBe false
        refusalWarns(pass2Events).shouldHaveSize(1).single().formattedMessage shouldBe
            "event=lake.maintenance.plan_profile_invalid profile=production profile_id=$profileId " +
            "key=maintenance.target_file_bytes rule=out_of_range bound=16777216..536870912"

        // Repair with an advanced timestamp: bad is prioritized, measured cleanly, planned and enqueued with zero WARNs.
        h.editProfile("production", LakeProfileFixtures.BUILT_IN)
        val repairedUpdatedAt = h.profileUpdatedAt("production")
        repairedUpdatedAt shouldNotBe corruptedUpdatedAt
        val readsBeforeRepair = h.control.metadataReads.size
        val repairEvents = capturingLogEvents(plannerLog) { h.pass(planner) }

        h.control.metadataReads.drop(readsBeforeRepair) shouldContainExactly listOf(bad.id)
        refusalWarns(repairEvents) shouldHaveSize 0
        h.measurement(bad).shouldNotBeNull().let {
            it.errorCode.shouldBeNull()
            it.figuresProfileUpdatedAt shouldBe repairedUpdatedAt
        }
        h.queue.queued.containsKey(bad.id.toString()) shouldBe true
        assertPlanCounts(measured = 1, notMeasured = 0, withWork = 2, enqueued = 1, moved = 1)
    }

    private fun assertPlanCounts(
        measured: Int,
        notMeasured: Int,
        withWork: Int,
        enqueued: Int,
        moved: Int,
    ) {
        h.repository.lastPlan().shouldNotBeNull().second.let {
            it.tablesMeasured shouldBe measured
            it.tablesNotMeasured shouldBe notMeasured
            it.tablesWithWork shouldBe withWork
            it.tasksEnqueued shouldBe enqueued
            it.tasksMoved shouldBe moved
        }
    }

    @Test
    fun `invalid-only measurement page starts no reader thread while healthy control starts one on same PlanReaders`() {
        seededDueTable("only_bad", "production")
        h.editProfile("production", LakeProfileFixtures.document("maintenance.target_file_bytes" to "1073741824"))
        val readerName = "plan-refusal-reader-${UUID.randomUUID()}"

        h.readers(name = readerName).use { readers ->
            h.pass(planner(pageSize = 1, readers = readers))

            h.liveReaderThreads(readerName) shouldBe 0
            h.control.clientsBuilt.get() shouldBe 0
            h.control.metadataReads shouldContainExactly emptyList()
            h.repository.lastPlan().shouldNotBeNull().second.let {
                it.tablesMeasured shouldBe 0
                it.tablesNotMeasured shouldBe 1
            }

            // Positive control on the same PlanReaders: a healthy measurement starts one reader thread and builds one client.
            val healthy = seededDueTable("control_healthy", "development")
            h.pass(planner(pageSize = 1, readers = readers))

            h.liveReaderThreads(readerName) shouldBe 1
            h.control.clientsBuilt.get() shouldBe 1
            h.control.metadataReads shouldContainExactly listOf(healthy.id)
            h.repository
                .lastPlan()
                .shouldNotBeNull()
                .second.tablesMeasured shouldBe 1
        }
    }

    @Test
    fun `unknown key, bad zone, and cross-key refusals emit safe static diagnostics without sentinel values`() {
        seededDueTable("sentinel_table", "production")
        val profileId = h.profileId("production")

        // Unknown key sentinel
        h.editProfile("production", LakeProfileFixtures.document("maintenance.secret_sentinel_key" to "\"secret_sentinel_val\""))
        val unknownWarn = refusalWarns(capturingLogEvents(plannerLog) { h.pass(planner(pageSize = 1)) }).shouldHaveSize(1).single()
        unknownWarn.level shouldBe Level.WARN
        unknownWarn.throwableProxy.shouldBeNull()
        unknownWarn.formattedMessage shouldBe
            "event=lake.maintenance.plan_profile_invalid profile=production profile_id=$profileId " +
            "key=unknown_key rule=unknown_key bound=none"
        unknownWarn.formattedMessage shouldNotContain "secret_sentinel_key"
        unknownWarn.formattedMessage shouldNotContain "secret_sentinel_val"

        // Bad time zone sentinel
        h.editProfile("production", LakeProfileFixtures.document("retention.keep_time_zone" to "\"Sentinel/Forbidden_Zone\""))
        val zoneWarn = refusalWarns(capturingLogEvents(plannerLog) { h.pass(planner(pageSize = 1)) }).shouldHaveSize(1).single()
        zoneWarn.level shouldBe Level.WARN
        zoneWarn.throwableProxy.shouldBeNull()
        zoneWarn.formattedMessage shouldBe
            "event=lake.maintenance.plan_profile_invalid profile=production profile_id=$profileId " +
            "key=retention.keep_time_zone rule=time_zone bound=none"
        zoneWarn.formattedMessage shouldNotContain "Sentinel/Forbidden_Zone"

        // Cross-key refusal with target_file_bytes = 123456789 and max_bytes_rewritten_per_run = 200000000
        h.editProfile(
            "production",
            LakeProfileFixtures.document(
                "maintenance.target_file_bytes" to "123456789",
                "maintenance.max_bytes_rewritten_per_run" to "200000000",
            ),
        )
        val crossWarn = refusalWarns(capturingLogEvents(plannerLog) { h.pass(planner(pageSize = 1)) }).shouldHaveSize(1).single()
        crossWarn.level shouldBe Level.WARN
        crossWarn.throwableProxy.shouldBeNull()
        crossWarn.formattedMessage shouldBe
            "event=lake.maintenance.plan_profile_invalid profile=production profile_id=$profileId " +
            "key=maintenance.max_bytes_rewritten_per_run rule=below_twice_target bound=>=2*maintenance.target_file_bytes"
        crossWarn.formattedMessage shouldNotContain "123456789"
        crossWarn.formattedMessage shouldNotContain "200000000"
    }

    @Test
    fun `invalid pause policy_json and unrelated database failures still propagate`() {
        val table = seededDueTable("pause_broken", "production")
        LakeTestDb.jdbc.update(
            "UPDATE lake_tables_managed SET policy_json = CAST(? AS jsonb) WHERE id = ?",
            """{"unknown_top_level": {}}""",
            table.id,
        )

        val pauseFailure = shouldThrow<IllegalStateException> { h.repository.decisionInputs() }
        pauseFailure.message shouldBe "policy_json holds keys other than pause"
        val passFailure = shouldThrow<ExecutionException> { h.pass(planner(pageSize = 1)) }
        (passFailure.cause is IllegalStateException) shouldBe true

        val brokenRepo = PlanRepository(NamedParameterJdbcTemplate(FailingDataSource()))
        shouldThrow<DataAccessException> { brokenRepo.startAttempt(table.id, UUID.randomUUID()) }
        shouldThrow<DataAccessException> { brokenRepo.decisionInputs() }
    }

    private class FailingDataSource : DataSource {
        override fun getConnection(): Connection = throw SQLException("simulated database outage", "08006")

        override fun getConnection(
            username: String?,
            password: String?,
        ): Connection = throw SQLException("simulated database outage", "08006")

        override fun getLogWriter(): PrintWriter? = null

        override fun setLogWriter(out: PrintWriter?) = Unit

        override fun setLoginTimeout(seconds: Int) = Unit

        override fun getLoginTimeout(): Int = 0

        override fun getParentLogger(): java.util.logging.Logger = throw SQLFeatureNotSupportedException()

        override fun <T> unwrap(iface: Class<T>): T = throw SQLFeatureNotSupportedException()

        override fun isWrapperFor(iface: Class<*>): Boolean = false
    }

    private companion object {
        const val MIB = 1_048_576L
        const val DAY_1 = "2026-11-01"
        const val REFUSAL_EVENT_PREFIX = "event=lake.maintenance.plan_profile_invalid "
        val PREQUEUED_DUE: Instant = Instant.parse("2026-11-14T01:23:45Z")
    }
}
