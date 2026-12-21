package co.datapipelines.lake.maintenance.compaction

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.UserService
import co.datapipelines.lake.LakeCatalogs
import co.datapipelines.lake.LakeLeases
import co.datapipelines.lake.LakeMinio
import co.datapipelines.lake.LakeProperties
import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.append.DuckDbTestAppendScratch
import co.datapipelines.lake.append.LakeAppendRuntime
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.body
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.field
import co.datapipelines.lake.definitions.LakeDefinitionsHarness
import co.datapipelines.lake.delivery.LakeProjectionInvalidation
import co.datapipelines.lake.maintenance.LakeMaintenanceAutoConfiguration
import co.datapipelines.lake.maintenance.MaintenanceDeclaration
import co.datapipelines.lake.maintenance.MaintenanceOutcome
import co.datapipelines.lake.maintenance.MaintenanceScratch
import co.datapipelines.lake.maintenance.MaintenanceTable
import co.datapipelines.lake.maintenance.MaintenanceWorker
import co.datapipelines.lake.maintenance.cleanup.AgingS3Client
import co.datapipelines.lake.maintenance.cleanup.CleanupHarness
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Companion.record
import co.datapipelines.lake.maintenance.compaction.CompactionHarness.Fixture
import co.datapipelines.lake.maintenance.plan.MaintenancePartNames.CLEANUP
import co.datapipelines.lake.maintenance.plan.MaintenancePartNames.COMPACTION
import co.datapipelines.lake.maintenance.plan.MaintenancePartNames.MANIFEST_REWRITE
import co.datapipelines.lake.maintenance.plan.MaintenancePartNames.PURGE_DELETION
import co.datapipelines.lake.maintenance.plan.MaintenancePlanner
import co.datapipelines.lake.maintenance.plan.NotDueReason
import co.datapipelines.lake.maintenance.plan.TableFigures
import co.datapipelines.lake.maintenance.remove.RemovalTables
import co.datapipelines.lake.profiles.LakeProfiles
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.scheduler.DbSchedulerSystemJobQueue
import co.datapipelines.scheduler.SchedulerAutoConfiguration
import co.datapipelines.scheduler.SchedulerTasks
import co.datapipelines.scheduler.SystemJobOutcome
import co.datapipelines.scheduler.SystemJobQueue
import com.fasterxml.jackson.databind.JsonNode
import com.github.kagkarlsson.scheduler.testhelper.ManualScheduler
import com.github.kagkarlsson.scheduler.testhelper.SettableClock
import com.github.kagkarlsson.scheduler.testhelper.TestHelper
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.apache.iceberg.DataFile
import org.apache.iceberg.DataFiles
import org.apache.iceberg.FileFormat
import org.apache.iceberg.ManifestFiles
import org.apache.iceberg.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy
import org.springframework.util.unit.DataSize
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import java.time.Duration
import java.time.Instant
import java.util.Random
import java.util.UUID
import javax.sql.DataSource

/**
 * #1019: a zero compaction declaration ceiling — `admission.scratch-bytes` equals the one delivery reservation
 * `max-delivery-bytes × staging-expansion-factor` — over the module's Postgres and MinIO, through the REAL
 * [LakeMaintenanceAutoConfiguration] on an `ApplicationContextRunner` whose `datapipelines.lake.*` keys are bound as
 * the application binds them. The planner and the part are the ones the configuration creates: both decide from the
 * bound admission keys alone, never from live free space or a part's declaration. The worker, the gate, the settlement
 * and the other parts are the configuration's too.
 *
 * The zero and the positive boots differ in `admission.max-delivery-bytes` alone: at the shipped 20GB scratch and
 * factor 10, 2GB is equality (ceiling 0) and the shipped 1GB leaves a 10GB ceiling. Real tables with REAL readable
 * candidate files follow [CompactionScratchRefusalIntegrationTest]'s granted fixture, so the part could rewrite them
 * at a positive ceiling; each table sits on the `development` profile (whole-day window), so nothing but the ceiling
 * holds its compaction.
 */
class CompactionCeilingIntegrationTest {
    private val h = CompactionHarness()
    private val bootLog = LoggerFactory.getLogger(LakeMaintenanceAutoConfiguration::class.java) as Logger
    private val clients = mutableListOf<S3Client>()

    @BeforeEach
    fun clean() {
        h.reset()
        LakeTestDb.ownerJdbc.execute("TRUNCATE scheduled_tasks")
        // The settlement before the first part repairs the table's registry row against this datasource.
        h.m.defs.registerLakeDatasource()
    }

    @AfterEach
    fun close() {
        h.close()
        clients.forEach { it.close() }
    }

    @Test
    fun `equality - the enabled compaction bean is built and exactly one WARN carries the four values`() {
        val events =
            boot(EQUAL) { context ->
                context.startupFailure shouldBe null
                context.getBeanNamesForType(CompactionPart::class.java).size shouldBe 1
            }

        unavailable(events).let {
            it.size shouldBe 1
            it.single().level shouldBe Level.WARN
        }
        unavailable(events).single().formattedMessage shouldBe
            "event=lake.maintenance.compaction_unavailable ceiling_bytes=0 scratch_bytes=${SCRATCH.toBytes()} " +
            "max_delivery_bytes=${EQUAL.toBytes()} staging_expansion_factor=$FACTOR"
    }

    @Test
    fun `positive headroom - the bean is present and the WARN count is zero`() {
        val events =
            boot(HEADROOM) { context ->
                context.startupFailure shouldBe null
                context.getBeanNamesForType(CompactionPart::class.java).size shouldBe 1
            }

        unavailable(events).shouldBeEmpty()
    }

    @Test
    fun `equality, lake disabled - no maintenance bean and the WARN count is zero`() {
        val events =
            boot(EQUAL, lakeEnabled = false) { context ->
                context.startupFailure shouldBe null
                listOf(CompactionPart::class.java, MaintenancePlanner::class.java, MaintenanceWorker::class.java).forEach {
                    context.getBeanNamesForType(it).toList().shouldBeEmpty()
                }
            }

        unavailable(events).shouldBeEmpty()
    }

    @Test
    fun `equality, enabled without a scratch port - no compaction bean and the WARN count is zero`() {
        val events =
            boot(EQUAL, scratchPort = null) { context ->
                context.startupFailure shouldBe null
                context.getBeanNamesForType(CompactionPart::class.java).toList().shouldBeEmpty()
                context.getBeanNamesForType(MaintenancePlanner::class.java).size shouldBe 1
                context.getBeanNamesForType(MaintenanceWorker::class.java).size shouldBe 1
            }

        unavailable(events).shouldBeEmpty()
    }

    @Test
    fun `the zero and the positive boots differ in one admission input alone`() {
        lateinit var zero: LakeProperties
        lateinit var positive: LakeProperties

        boot(EQUAL) { context -> zero = context.getBean(LakeProperties::class.java) }
        boot(HEADROOM) { context -> positive = context.getBean(LakeProperties::class.java) }

        zero.outsideAdmission() shouldBe positive.outsideAdmission()
        zero.admission.besidesLargestDelivery() shouldBe positive.admission.besidesLargestDelivery()
        zero.admission.maxDeliveryBytes shouldBe EQUAL
        positive.admission.maxDeliveryBytes shouldBe HEADROOM
        listOf(zero.admission, positive.admission).forEach {
            it.scratchBytes shouldBe SCRATCH
            it.stagingExpansionFactor shouldBe FACTOR
        }
    }

    @Test
    fun `empty queue - two plans at equality measure afresh, rank and enqueue nothing, warn nothing more, and the part declares nothing`() {
        val table = compactionOnly("quiet")
        val snapshot = h.load(table).currentSnapshot().snapshotId()
        val history = h.m.rows(table)
        val port = scratch()

        val events =
            boot(EQUAL, scratchPort = port) { context ->
                val planner = planner(context)
                h.plan.pass(planner)
                val first = measured(table)
                h.plan.pass(planner)
                val second = measured(table)

                // the candidates are measured, afresh by each plan, and still nothing is ranked or queued for them
                listOf(first, second).forEach {
                    it.figures.snapshotId shouldBe snapshot
                    it.figures.unsortedFiles shouldBe CANDIDATES
                    requireNotNull(it.figures.candidateBytes).shouldBeGreaterThan(0)
                }
                (second.attemptedAt > first.attemptedAt) shouldBe true
                h.plan.queue.enqueues
                    .shouldBeEmpty()
                h.plan.queue.queued
                    .shouldBeEmpty()
                h.plan.repository.lastPlan()!!.second.let {
                    it.tablesMeasured shouldBe 1
                    it.tablesWithWork shouldBe 0
                    it.tasksEnqueued shouldBe 0
                    it.tasksMoved shouldBe 0
                }
                h.m.rows(table) shouldBe history
                context.getBean(CompactionPart::class.java).declare(table) shouldBe MaintenanceDeclaration.NONE
            }

        unavailable(events).size shouldBe 1
        port.opened.get() shouldBe 0
        h.reservations.shouldBeEmpty()
    }

    @Test
    fun `existing task - a queued task at equality keeps its due time, is neither moved nor duplicated, and its run finds nothing to do`() {
        val table = compactionOnly("queued")
        val snapshot = h.load(table).currentSnapshot().snapshotId()
        val history = h.m.rows(table)
        val key = table.id.toString()
        val port = scratch()
        val schedulerClock = SettableClock().also { it.set(Instant.parse("2026-11-14T12:00:00Z")) }
        val dueAt = schedulerClock.now().plus(Duration.ofHours(1))
        lateinit var scheduler: ManualScheduler

        val events =
            boot(EQUAL, scratchPort = port, queue = DbSchedulerSystemJobQueue { scheduler }) { context ->
                val worker = context.getBean(MaintenanceWorker::class.java)
                scheduler = manual(worker, schedulerClock)
                // the task an earlier plan left: queued with a due time of its own
                context.getBean(SystemJobQueue::class.java).enqueueIfAbsent(worker, key, dueAt) shouldBe true

                h.plan.pass(planner(context))

                tasks() shouldContainExactly listOf(key to dueAt)
                h.plan.repository.lastPlan()!!.second.let {
                    it.tablesWithWork shouldBe 0
                    it.tasksEnqueued shouldBe 0
                    it.tasksMoved shouldBe 0
                }
                h.m.rows(table) shouldBe history

                schedulerClock.set(dueAt.plusSeconds(1))
                scheduler.runAnyDueExecutions()

                tasks().shouldBeEmpty()
                h.m.rows(table).size shouldBe history.size + 1
                h.lastRun(table).let {
                    it.state shouldBe "finished"
                    it.scratchReservedBytes shouldBe 0L
                }
                h.lastParts(table).let { parts ->
                    parts.keys shouldContainExactly setOf(CLEANUP, MANIFEST_REWRITE, COMPACTION)
                    parts.values.forEach(::nothingToDo)
                }
                h.load(table).currentSnapshot().snapshotId() shouldBe snapshot
            }

        unavailable(events).size shouldBe 1
        port.opened.get() shouldBe 0
        h.reservations.shouldBeEmpty()
    }

    @Test
    fun `other due parts - a cleanup-due table at equality is queued for its cleanup, done, while compaction is unattempted`() {
        val table = candidateTable("cleanup_due")
        val key = table.id.toString()
        val port = scratch()
        val store = client()
        val aged = AgingS3Client(store).apply { age = CleanupHarness.OLD }
        val orphan = orphan(table, store)

        val events =
            boot(
                EQUAL,
                scratchPort = port,
                store = aged,
                orphanGraceHours = CleanupHarness.GRACE_HOURS,
            ) { context ->
                val planner = planner(context)
                h.plan.pass(planner)

                h.plan.queue.enqueues shouldContainExactly listOf(key)
                h.plan.decide(REGISTERED, compactionAvailable = false).getValue(table.id).let {
                    it.due shouldBe setOf(CLEANUP)
                    it.notDue shouldBe mapOf(COMPACTION to NotDueReason.CAPACITY)
                }

                drainRecordedTask(context, key)

                h.lastRun(table).let {
                    it.state shouldBe "finished"
                    it.scratchReservedBytes shouldBe 0L
                }
                h.lastParts(table).let { parts ->
                    parts.keys shouldContainExactly setOf(CLEANUP, MANIFEST_REWRITE, COMPACTION)
                    parts.getValue(CLEANUP).let {
                        it["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire
                        it["attempted"].asBoolean() shouldBe true
                        it["files"].asInt() shouldBe 1
                    }
                    nothingToDo(parts.getValue(MANIFEST_REWRITE))
                    nothingToDo(parts.getValue(COMPACTION))
                }
                exists(orphan, store) shouldBe false

                h.plan.pass(planner)
                h.plan.repository.lastPlan()!!.second.let {
                    it.tablesWithWork shouldBe 0
                    it.tasksEnqueued shouldBe 0
                    it.tasksMoved shouldBe 0
                }
                h.plan.queue.enqueues.size shouldBe 1
            }

        unavailable(events).size shouldBe 1
        port.opened.get() shouldBe 0
        h.reservations.shouldBeEmpty()
    }

    @Test
    fun `other due parts - a manifest-due table at equality is queued for its fold, done, while compaction is unattempted`() {
        val table = compactionOnly("manifest_due")
        val key = table.id.toString()
        val port = scratch()
        manifests(table, MANIFEST_THRESHOLD)
        manifestCount(table) shouldBe MANIFEST_THRESHOLD + 1
        val files = h.files(table).map { it.location() }.toSet()

        val events =
            boot(EQUAL, scratchPort = port) { context ->
                val planner = planner(context)
                h.plan.pass(planner)

                h.plan.queue.enqueues shouldContainExactly listOf(key)
                h.plan.decide(REGISTERED, compactionAvailable = false).getValue(table.id).let {
                    it.due shouldBe setOf(MANIFEST_REWRITE)
                    it.notDue shouldBe mapOf(COMPACTION to NotDueReason.CAPACITY)
                }

                drainRecordedTask(context, key)

                h.lastRun(table).let {
                    it.state shouldBe "finished"
                    it.scratchReservedBytes shouldBe 0L
                }
                h.lastParts(table).let { parts ->
                    parts.keys shouldContainExactly setOf(CLEANUP, MANIFEST_REWRITE, COMPACTION)
                    parts.getValue(MANIFEST_REWRITE).let {
                        it["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire
                        it["attempted"].asBoolean() shouldBe true
                        it["folded"].asBoolean() shouldBe true
                        it["manifests_before"].asInt() shouldBe MANIFEST_THRESHOLD + 1
                    }
                    nothingToDo(parts.getValue(CLEANUP))
                    nothingToDo(parts.getValue(COMPACTION))
                }
                (manifestCount(table) < MANIFEST_THRESHOLD) shouldBe true
                h.files(table).map { it.location() }.toSet() shouldBe files

                h.plan.pass(planner)
                h.plan.repository.lastPlan()!!.second.let {
                    it.tablesWithWork shouldBe 0
                    it.tasksEnqueued shouldBe 0
                    it.tasksMoved shouldBe 0
                }
                h.plan.queue.enqueues.size shouldBe 1
            }

        unavailable(events).size shouldBe 1
        port.opened.get() shouldBe 0
        h.reservations.shouldBeEmpty()
    }

    @Test
    fun `positive headroom - the same table is queued, declared and granted, and the worker rewrites it`() {
        val table = compactionOnly("headroom")
        val snapshot = h.load(table).currentSnapshot().snapshotId()
        val key = table.id.toString()
        val port = scratch()

        val zeroEvents =
            boot(EQUAL, scratchPort = port) { context ->
                h.plan.pass(planner(context))
                h.plan.queue.enqueues
                    .shouldBeEmpty()
                context.getBean(CompactionPart::class.java).declare(table) shouldBe MaintenanceDeclaration.NONE
                h.load(table).currentSnapshot().snapshotId() shouldBe snapshot
            }
        unavailable(zeroEvents).size shouldBe 1

        val events =
            boot(HEADROOM, scratchPort = port) { context ->
                val part = context.getBean(CompactionPart::class.java)
                h.plan.pass(planner(context))

                h.plan.queue.enqueues shouldContainExactly listOf(key)
                val declared = part.declare(table)
                declared.expectsDue shouldBe true
                declared.scratchBytes.shouldBeGreaterThan(0)
                declared.scratchBytes shouldBeLessThanOrEqual ceilingBytes(HEADROOM)

                drainRecordedTask(context, key)

                h.reservations.map { it.bytes } shouldContainExactly listOf(declared.scratchBytes)
                port.opened.get() shouldBe 1
                h.lastRun(table).let {
                    it.state shouldBe "finished"
                    it.scratchReservedBytes shouldBe declared.scratchBytes
                }
                h.lastParts(table).getValue(COMPACTION).let {
                    it["outcome"].asText() shouldBe MaintenanceOutcome.DONE.wire
                    it["attempted"].asBoolean() shouldBe true
                }
                (h.load(table).currentSnapshot().snapshotId() == snapshot) shouldBe false
            }

        unavailable(events).shouldBeEmpty()
    }

    /** The real maintenance auto-configuration over the harness's database, its keys bound; [block] runs while it is alive. */
    private fun boot(
        maxDeliveryBytes: DataSize,
        scratchPort: CompactionScratchPort? = scratch(),
        queue: SystemJobQueue = h.plan.queue,
        store: S3Client = client(),
        lakeEnabled: Boolean = true,
        orphanGraceHours: Int = LakeProperties.Retention().orphanGraceHours,
        block: (AssertableApplicationContext) -> Unit,
    ): List<ILoggingEvent> {
        val storage = h.m.defs.properties.storage
        val runner =
            ApplicationContextRunner()
                .withPropertyValues(
                    "${LakeProperties.PREFIX}.enabled=$lakeEnabled",
                    "${LakeProperties.PREFIX}.storage.bucket=${storage.bucket}",
                    "${LakeProperties.PREFIX}.storage.prefix=${storage.prefix}",
                    "${LakeProperties.PREFIX}.storage.region=${storage.region}",
                    "${LakeProperties.PREFIX}.storage.endpoint=${storage.endpoint}",
                    "${LakeProperties.PREFIX}.storage.path-style=${storage.pathStyle}",
                    "${LakeProperties.PREFIX}.storage.access-key=${storage.accessKey}",
                    "${LakeProperties.PREFIX}.storage.secret-key=${storage.secretKey}",
                    "${LakeProperties.PREFIX}.admission.max-delivery-bytes=$maxDeliveryBytes",
                    "${LakeProperties.PREFIX}.admission.scratch-bytes=$SCRATCH",
                    "${LakeProperties.PREFIX}.admission.staging-expansion-factor=$FACTOR",
                    "${LakeProperties.PREFIX}.retention.orphan-grace-hours=$orphanGraceHours",
                ).withConfiguration(AutoConfigurations.of(LakeMaintenanceAutoConfiguration::class.java))
                .withUserConfiguration(BoundLakeProperties::class.java)
                .withBean(DataSource::class.java, { DelegatingDataSource(LakeTestDb.dataSource) })
                .withBean(LakeCatalogs::class.java, { h.m.defs.catalogs })
                .withBean(LakeLeases::class.java, { h.m.leases })
                .withBean(S3Client::class.java, { store })
                .withBean(LakeProfiles::class.java, { LakeProfiles.over(h.m.defs.named, h.m.defs.tx, h.m.audit) })
                .withBean(AuditEventSink::class.java, { h.m.audit })
                .withBean(MaintenanceScratch::class.java, { h.scratch })
                .withBean(SystemJobQueue::class.java, { queue })
                .withBean(UserService::class.java, { mockk<UserService> { every { systemActor() } returns h.m.system } })
                .withBean(LakeAppendRuntime::class.java, { runtime(store) })
        val withPort = if (scratchPort == null) runner else runner.withBean(CompactionScratchPort::class.java, { scratchPort })
        return capturingLogEvents(bootLog) { withPort.run { context -> block(context) } }
    }

    /** The append runtime as its auto-configuration builds it; the maintenance worker reaches its settler alone. */
    private fun runtime(store: S3Client): LakeAppendRuntime =
        LakeAppendRuntime(
            dataSource = LakeTestDb.dataSource,
            transactionManager = DataSourceTransactionManager(LakeTestDb.dataSource),
            properties = h.m.defs.properties,
            catalogs = h.m.defs.catalogs,
            client = store,
            storage = mockk(),
            heartbeat = mockk(),
            invalidation = LakeProjectionInvalidation {},
            registry = mockk(),
            audit = h.m.audit,
            scratchPort = DuckDbTestAppendScratch(),
        )

    /** The finished cleanup puts the same candidate fixture below both other maintenance thresholds. */
    private fun compactionOnly(name: String): MaintenanceTable {
        val table = candidateTable(name)
        LakeTestDb.jdbc.update(
            "INSERT INTO lake_maintenance_runs (id, table_id, kind, state, deadline_at, parts_json, started_at, ended_at) " +
                "VALUES (gen_random_uuid(), ?, 'maintenance', 'finished', now(), " +
                "CAST('[{\"name\":\"cleanup\",\"outcome\":\"done\",\"attempted\":true}]' AS jsonb), " +
                "now() - interval '2 minutes', now() - interval '1 minute')",
            table.id,
        ) shouldBe 1
        return table
    }

    /** Two readable unsorted files on the whole-day profile, eligible for compaction. */
    private fun candidateTable(name: String): MaintenanceTable {
        val table = h.table(name, KEYED)
        h.plan.assign(table, "development")
        h.append(table, unsorted(table), unsorted(table))
        return table
    }

    private fun unsorted(table: MaintenanceTable): Fixture {
        val schema = h.load(table).schema()
        val random = Random(h.files(table).size.toLong() * 31 + table.name.hashCode())
        return Fixture(List(ROWS) { record(schema, "u${random.nextInt()}", CompactionHarness.noise(random, PAD)) }, sorted = false)
    }

    /** [count] manifests of one sorted full-size fabricated entry each, in ONE fast append: never a compaction candidate. */
    private fun manifests(
        table: MaintenanceTable,
        count: Int,
    ) = h.plan.commit(table) { t ->
        val append = t.newFastAppend()
        repeat(count) {
            val output = t.io().newOutputFile("${t.location()}/metadata/ceiling-${UUID.randomUUID()}-m0.avro")
            val writer = ManifestFiles.write(FORMAT_VERSION, t.spec(), output, null)
            writer.use { it.add(fullSizeSorted(t)) }
            append.appendManifest(writer.toManifestFile())
        }
        append.commit()
    }

    private fun fullSizeSorted(t: Table): DataFile =
        DataFiles
            .builder(t.spec())
            .withPath("${t.location()}/data/${UUID.randomUUID()}.parquet")
            .withFormat(FileFormat.PARQUET)
            .withFileSizeInBytes(TARGET_BYTES)
            .withRecordCount(1L)
            .withSortOrder(t.sortOrder())
            .build()

    private fun manifestCount(table: MaintenanceTable): Int = h.load(table).let { it.currentSnapshot().allManifests(it.io()).size }

    /** The table's successful stored measurement: when it was attempted and what it read (what the plan decides from). */
    private fun measured(table: MaintenanceTable): Stored {
        val row = requireNotNull(h.plan.repository.measurement(table.id)) { "${table.name} was never measured" }
        row.errorCode shouldBe null
        val figures = requireNotNull(row.figures) { "${table.name}: the figures are NULL" }
        return Stored(row.attemptedAt, figures)
    }

    private class Stored(
        val attemptedAt: Instant,
        val figures: TableFigures,
    )

    /** An object under [table]'s `data/` that no snapshot names, PUT now: the remover's work once its listing is aged. */
    private fun orphan(
        table: MaintenanceTable,
        store: S3Client,
    ): String {
        val storage = h.m.defs.properties.storage
        val target = requireNotNull(RemovalTables(LakeTestDb.jdbc, storage).resolve(table.id))
        val key = "${target.keyPrefix}data/orphan-${UUID.randomUUID()}.parquet"
        store.putObject(
            PutObjectRequest
                .builder()
                .bucket(storage.bucket)
                .key(key)
                .build(),
            RequestBody.fromBytes(ByteArray(ORPHAN_BYTES)),
        )
        return key
    }

    private fun exists(
        key: String,
        store: S3Client,
    ): Boolean =
        try {
            store.headObject(
                HeadObjectRequest
                    .builder()
                    .bucket(h.m.defs.properties.storage.bucket)
                    .key(key)
                    .build(),
            )
            true
        } catch (_: NoSuchKeyException) {
            false
        }

    private fun planner(context: AssertableApplicationContext): MaintenancePlanner = context.getBean(MaintenancePlanner::class.java)

    private fun drainRecordedTask(
        context: AssertableApplicationContext,
        key: String,
    ) {
        checkNotNull(
            h.plan.queue.queued
                .remove(key),
        ) { "No queued maintenance task for $key" }
        context.getBean(MaintenanceWorker::class.java).run(key) shouldBe SystemJobOutcome.Done
    }

    private fun manual(
        worker: MaintenanceWorker,
        clock: SettableClock,
    ): ManualScheduler =
        TestHelper
            .createManualScheduler(TransactionAwareDataSourceProxy(LakeTestDb.dataSource), listOf(SchedulerTasks.keyedTask(worker)))
            .clock(clock)
            .also { it.serializer(SchedulerAutoConfiguration.JSON_SERIALIZER) }
            .build()

    /** The keyed task's rows: each instance and its due time. */
    private fun tasks(): List<Pair<String, Instant>> =
        LakeTestDb.jdbc.query(
            "SELECT task_instance, execution_time FROM scheduled_tasks WHERE task_name = ? ORDER BY task_instance",
            { rs, _ -> rs.getString(1) to rs.getTimestamp(2).toInstant() },
            MaintenanceWorker.NAME,
        )

    private fun unavailable(events: List<ILoggingEvent>): List<ILoggingEvent> =
        events.filter {
            it.formattedMessage.startsWith("$UNAVAILABLE ")
        }

    private fun nothingToDo(stored: JsonNode) {
        withClue("the stored entry: $stored") {
            stored["outcome"].asText() shouldBe MaintenanceOutcome.NOTHING_TO_DO.wire
            stored["attempted"].asBoolean() shouldBe false
            stored.hasNonNull("reason") shouldBe false
        }
    }

    private fun ceilingBytes(maxDeliveryBytes: DataSize): Long =
        CompactionSettings.ceiling(SCRATCH.toBytes(), maxDeliveryBytes.toBytes(), FACTOR)

    private fun client(): S3Client = LakeMinio.client().also(clients::add)

    private fun scratch(): DuckDbTestScratch = DuckDbTestScratch(LakeDefinitionsHarness.BUCKET)

    private fun LakeProperties.outsideAdmission(): List<String> =
        listOf(enabled, name, mode, storage, catalog, reads, maintenance, retention).map { it.toString() }

    private fun LakeProperties.Admission.besidesLargestDelivery(): String = toString().replace("maxDeliveryBytes=$maxDeliveryBytes", "")

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(LakeProperties::class)
    class BoundLakeProperties

    private companion object {
        /** The shipped scratch and factor; the largest delivery that takes the whole scratch, and the shipped one. */
        val SCRATCH: DataSize = DataSize.ofGigabytes(LakeProperties.DEFAULT_SCRATCH_GB)
        const val FACTOR = LakeProperties.DEFAULT_STAGING_EXPANSION_FACTOR
        val EQUAL: DataSize = DataSize.ofGigabytes(2)
        val HEADROOM: DataSize = DataSize.ofGigabytes(LakeProperties.DEFAULT_MAX_DELIVERY_GB)

        /** The built-in profile's manifest threshold (`rewrite_manifests_min_count`). */
        const val MANIFEST_THRESHOLD = 100
        const val TARGET_BYTES = 64L * 1024 * 1024
        const val FORMAT_VERSION = 2
        const val CANDIDATES = 2L
        const val ROWS = 300
        const val PAD = 1024
        const val ORPHAN_BYTES = 16
        const val UNAVAILABLE = "event=lake.maintenance.compaction_unavailable"
        val REGISTERED: Set<String> = setOf(CLEANUP, MANIFEST_REWRITE, COMPACTION, PURGE_DELETION)
        val KEYED: String = body(listOf(field(1, "k", "STRING"), field(2, "pad", "BINARY")))
    }
}
