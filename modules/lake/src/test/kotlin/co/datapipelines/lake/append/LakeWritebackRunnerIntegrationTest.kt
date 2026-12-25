package co.datapipelines.lake.append

import co.datapipelines.lake.LakeMinio
import co.datapipelines.lake.LakeNames
import co.datapipelines.lake.LeaseKind
import co.datapipelines.lake.LeaseOutcome
import co.datapipelines.lake.delivery.DeliveryAdmission
import co.datapipelines.lake.delivery.DeliveryConclusion
import co.datapipelines.lake.delivery.DeliveryKey
import co.datapipelines.lake.delivery.DeliveryLanding
import co.datapipelines.lake.delivery.LakeDeliveryFailurePhase
import co.datapipelines.lake.delivery.LakeDeliveryState
import co.datapipelines.lake.delivery.LakeStagingStorage
import co.datapipelines.lake.delivery.TrustedDeliveryListing
import co.datapipelines.logcapture.capturingLogs
import co.datapipelines.pipeline.DatasourceFacts
import co.datapipelines.pipeline.DatasourceRegistry
import co.datapipelines.pipeline.DeliveryRef
import co.datapipelines.pipeline.LakeAppendGrant
import co.datapipelines.pipeline.LakeAppendSession
import co.datapipelines.pipeline.LakeExecutionInput
import co.datapipelines.pipeline.LakeExecutionLineage
import co.datapipelines.pipeline.LakeExecutionMetadata
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.PipelineErrorCodes.Lake
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.WriteMode
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.ReleaseNotifications
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/** Actual fenced catalog transactions, files, immutable recipes and permanent delivery evidence. */
class LakeWritebackRunnerIntegrationTest {
    private val h = AppendPublicationHarness()

    @BeforeEach
    fun reset() = h.reset()

    @Test
    fun `publication commits data recipe summaries and durable evidence before repairing the projection`() {
        LakeMinio.client().use { client ->
            h.withRequest { request, _ ->
                h.runner(client).publish(request) {} shouldBe 3
                h.deliveries.find(request.delivery.id)?.state shouldBe LakeDeliveryState.PUBLISHED
                val evidence = h.deliveries.committedEvidence(request.delivery.id, request.delivery.operationId).shouldNotBeNull()
                h.withTable { table ->
                    val snapshot = table.currentSnapshot().shouldNotBeNull()
                    snapshot.summary()["dp.operation.id"] shouldBe request.delivery.operationId.toString()
                    snapshot.summary()["dp.delivery.key"] shouldBe "feed/batch"
                    snapshot.summary()["total-records"] shouldBe "3"
                    val recipe =
                        client
                            .getObjectAsBytes {
                                it
                                    .bucket(
                                        h.properties.storage.bucket,
                                    ).key(snapshot.summary()["dp.recipe"])
                            }.asByteArray()
                    snapshot.summary()["dp.recipe.sha256"] shouldBe
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(recipe))
                    val document = PipelineJson.objectMapper().readTree(recipe)
                    document.path("pipeline").path("body_hash").asText() shouldBe request.execution.metadata?.bodyHash
                    document.path("exact_replay_possible").asBoolean() shouldBe false
                    recipe.toString(Charsets.UTF_8).contains("resolved-secret-799") shouldBe false
                    recipe.toString(Charsets.UTF_8).contains("default-secret-799") shouldBe false
                    val files = table.newScan().planFiles().use { tasks -> tasks.map { it.file() }.toList() }
                    h.native
                        .read(table, files)
                        .map { it.getField("id") as Long }
                        .sorted() shouldBe listOf(0L, 1L, 2L)
                }
                h.deliveries.find(request.delivery.id)?.metadataLocationAfter shouldBe evidence.metadataLocation
                h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 2
                h.repaired shouldBe listOf(h.properties.name)
                h.watchesStarted shouldBe 1
                h.watchesClosed shouldBe 1
                leaseCount(request) shouldBe 0
            }
        }
    }

    @Test
    fun `empty filtered delivery still commits durable duplicate evidence without a data file`() {
        LakeMinio.client().use { client ->
            h.withRequest(sql = "SELECT 1::BIGINT AS id WHERE false") { request, _ ->
                h.runner(client).publish(request) {} shouldBe 0
                h.deliveries.find(request.delivery.id)?.state shouldBe LakeDeliveryState.PUBLISHED
                h.deliveries.committedEvidence(request.delivery.id, request.delivery.operationId).shouldNotBeNull()
                h.dataKeys() shouldBe emptyList()
                h.withTable { table ->
                    table.currentSnapshot().shouldNotBeNull().summary()["dp.operation.id"] shouldBe
                        request.delivery.operationId.toString()
                }
            }
        }
    }

    @Test
    fun `a missing grant refuses before a table lease writer or recipe`() {
        LakeMinio.client().use { client ->
            h.withRequest(grant = false) { request, _ ->
                shouldThrow<DatapipelinesException> { h.runner(client).publish(request) {} }.code shouldBe Lake.APPEND_GRANT_MISSING
                h.deliveries.find(request.delivery.id)?.state shouldBe LakeDeliveryState.RECEIVED
                h.watchesStarted shouldBe 0
                leaseCount(request) shouldBe 0
                h.dataKeys() shouldBe emptyList()
                h.keys(h.recipePrefix()) shouldBe emptyList()
            }
        }
    }

    @Test
    fun `an occupied table lease refuses at admitted deadline without changing its holder or starting publication`() {
        LakeMinio.client().use { client ->
            h.withRequest(deadline = Duration.ofMillis(SHORT_DEADLINE_MILLIS)) { request, _ ->
                val leaseName = LakeNames.tableLeaseName(request.target.namespace, request.target.table)
                val other = UUID.randomUUID()
                val holderDeadline = h.leases.catalogNowPlus(Duration.ofMinutes(2))
                h.leases
                    .acquire(
                        LeaseKind.TABLE,
                        leaseName,
                        other,
                        Duration.ofMinutes(2),
                        holderDeadline,
                        "apply",
                    ).shouldBeInstanceOf<LeaseOutcome.Acquired>()
                try {
                    val checks = AtomicInteger()
                    val failure =
                        shouldThrow<DatapipelinesException> {
                            h.runner(client).publish(request) { checks.incrementAndGet() }
                        }
                    failure.code shouldBe Lake.TABLE_BUSY
                    failure.details["table_lease"] shouldBe leaseName
                    failure.details["admitted_deadline"] shouldBe request.deadline.toString()
                    Instant.parse(failure.details["admitted_deadline"] as String) shouldBe request.deadline
                    (checks.get() >= 2) shouldBe true
                    h.leases.catalogNowPlus(Duration.ZERO).isBefore(request.deadline) shouldBe false
                    h.deliveries.find(request.delivery.id)?.state shouldBe LakeDeliveryState.RECEIVED
                    h.watchesStarted shouldBe 0
                    h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 1
                    h.jdbc.queryForObject("SELECT operation_id FROM lake_leases WHERE kind = 'table'", UUID::class.java) shouldBe other
                } finally {
                    h.leases.release(other)
                }
                h.dataKeys() shouldBe emptyList()
            }
        }
    }

    @Test
    fun `a waiter publishes when the competing table lease releases past lease-wait-seconds before admitted deadline`() {
        LakeMinio.client().use { client ->
            h.withRequest(deadline = Duration.ofSeconds(10)) { request, _ ->
                val leaseName = LakeNames.tableLeaseName(request.target.namespace, request.target.table)
                val other = UUID.randomUUID()
                val holderDeadline = h.leases.catalogNowPlus(Duration.ofMinutes(2))
                h.leases
                    .acquire(
                        LeaseKind.TABLE,
                        leaseName,
                        other,
                        Duration.ofMinutes(2),
                        holderDeadline,
                        "append",
                    ).shouldBeInstanceOf<LeaseOutcome.Acquired>()
                val polledBusy = CountDownLatch(2)
                val releaser =
                    thread(isDaemon = true, name = "lake-lease-release-1021") {
                        polledBusy.await(WORKER_TIMEOUT, TimeUnit.SECONDS)
                        Thread.sleep(PAST_OLD_CAP_MILLIS)
                        h.leases.release(other)
                    }
                try {
                    h.runner(client).publish(request) { polledBusy.countDown() } shouldBe 3
                    h.deliveries.find(request.delivery.id)?.state shouldBe LakeDeliveryState.PUBLISHED
                    h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 2
                    h.watchesStarted shouldBe 1
                    h.watchesClosed shouldBe 1
                    leaseCount(request) shouldBe 0
                } finally {
                    h.leases.release(other)
                    releaser.join(TimeUnit.SECONDS.toMillis(WORKER_TIMEOUT))
                }
            }
        }
    }

    @Test
    fun `an interrupted wait restores interrupt flag invokes checkActive and propagates when not cancelled`() {
        LakeMinio.client().use { client ->
            h.withRequest(deadline = Duration.ofSeconds(10)) { request, _ ->
                val leaseName = LakeNames.tableLeaseName(request.target.namespace, request.target.table)
                val other = UUID.randomUUID()
                h.leases
                    .acquire(
                        LeaseKind.TABLE,
                        leaseName,
                        other,
                        Duration.ofMinutes(2),
                        h.leases.catalogNowPlus(Duration.ofMinutes(2)),
                        "append",
                    ).shouldBeInstanceOf<LeaseOutcome.Acquired>()
                val entered = CountDownLatch(1)
                val interruptedFlagSeen = AtomicBoolean(false)
                val cancelled = AtomicBoolean(false)
                val waiter =
                    FutureTask {
                        try {
                            runCatching {
                                h.runner(client).publish(request) {
                                    entered.countDown()
                                    if (Thread.currentThread().isInterrupted) interruptedFlagSeen.set(true)
                                    if (cancelled.get()) throw CancellationException("caller stopped")
                                }
                            }
                        } finally {
                            Thread.interrupted()
                        }
                    }
                val worker = thread(isDaemon = true, name = "lake-wait-interrupt-1021") { waiter.run() }
                try {
                    entered.await(WORKER_TIMEOUT, TimeUnit.SECONDS) shouldBe true
                    Thread.sleep(WAIT_SETTLE_MILLIS)
                    worker.interrupt()
                    waiter.get(WORKER_TIMEOUT, TimeUnit.SECONDS).exceptionOrNull().shouldBeInstanceOf<InterruptedException>()
                    interruptedFlagSeen.get() shouldBe true
                    h.deliveries.find(request.delivery.id)?.state shouldBe LakeDeliveryState.RECEIVED
                    h.watchesStarted shouldBe 0
                    h.jdbc.queryForObject("SELECT operation_id FROM lake_leases WHERE kind = 'table'", UUID::class.java) shouldBe other
                } finally {
                    worker.join(TimeUnit.SECONDS.toMillis(WORKER_TIMEOUT))
                    h.leases.release(other)
                }
            }
        }
    }

    @Test
    fun `cancellation immediately after lease acquisition releases the lease without starting publication`() {
        LakeMinio.client().use { client ->
            h.withRequest(deadline = Duration.ofSeconds(10)) { request, _ ->
                val calls = AtomicInteger()
                shouldThrow<CancellationException> {
                    h.runner(client).publish(request) {
                        if (calls.incrementAndGet() == 2) throw CancellationException("stopped after acquire")
                    }
                }
                calls.get() shouldBe 2
                h.watchesStarted shouldBe 0
                val row =
                    h.jdbc.queryForMap(
                        "SELECT state, failure_phase, failure_code FROM lake_deliveries WHERE id = ?",
                        request.delivery.id,
                    )
                row["state"] shouldBe LakeDeliveryState.FAILED.name
                row["failure_phase"] shouldBe LakeDeliveryFailurePhase.VALIDATION.wire
                row["failure_code"] shouldBe null
                leaseCount(request) shouldBe 0
                h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 1
            }
        }
    }

    @Test
    fun `post-acquire ownership refusal keeps beginPublishing distinct from admitted expiry`() {
        LakeMinio.client().use { client ->
            h.withRequest(deadline = Duration.ofSeconds(10)) { request, _ ->
                h.ledger.conclude(request.delivery, DeliveryConclusion.Failed(LakeDeliveryFailurePhase.VALIDATION, null))
                val failure = shouldThrow<DatapipelinesException> { h.runner(client).publish(request) {} }
                failure.code shouldBe Lake.TABLE_BUSY
                failure.details.containsKey("table_lease") shouldBe false
                failure.details.containsKey("admitted_deadline") shouldBe false
                leaseCount(request) shouldBe 0
                h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 1
            }
        }
    }

    @Test
    fun `post-acquire authority loss fails the claimed delivery without stealing the replacement holder`() {
        LakeMinio.client().use { client ->
            h.withRequest(deadline = Duration.ofSeconds(10)) { request, input ->
                val leaseName = LakeNames.tableLeaseName(request.target.namespace, request.target.table)
                val replacement = UUID.randomUUID()
                val takenOver = AtomicBoolean(false)
                try {
                    val failure =
                        shouldThrow<DatapipelinesException> {
                            h.runner(client).publish(request) {
                                if (input.scans == 1 && takenOver.compareAndSet(false, true)) {
                                    h.leases.release(request.delivery.operationId)
                                    h.leases
                                        .acquire(
                                            LeaseKind.TABLE,
                                            leaseName,
                                            replacement,
                                            Duration.ofMinutes(2),
                                            h.leases.catalogNowPlus(Duration.ofMinutes(2)),
                                            "apply",
                                        ).shouldBeInstanceOf<LeaseOutcome.Acquired>()
                                }
                            }
                        }
                    failure.code shouldBe Lake.APPEND_AUTHORITY_LOST
                    val row =
                        h.jdbc.queryForMap(
                            "SELECT state, failure_phase, failure_code FROM lake_deliveries WHERE id = ?",
                            request.delivery.id,
                        )
                    row["state"] shouldBe LakeDeliveryState.FAILED.name
                    row["failure_phase"] shouldBe LakeDeliveryFailurePhase.PUBLISH.wire
                    row["failure_code"] shouldBe Lake.APPEND_AUTHORITY_LOST
                    h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 1
                    h.jdbc.queryForObject("SELECT operation_id FROM lake_leases WHERE kind = 'table'", UUID::class.java) shouldBe
                        replacement
                } finally {
                    h.leases.release(replacement)
                }
            }
        }
    }

    @Test
    fun `required null validation fails before a data file recipe or catalog revision`() {
        LakeMinio.client().use { client ->
            h.withRequest(sql = "SELECT * FROM (VALUES (1::BIGINT), (NULL::BIGINT)) t(id)") { request, _ ->
                shouldThrow<DatapipelinesException> { h.runner(client).publish(request) {} }.code shouldBe Lake.APPEND_NULL_IN_REQUIRED
                h.deliveries.find(request.delivery.id)?.state shouldBe LakeDeliveryState.FAILED
                h.dataKeys() shouldBe emptyList()
                h.keys(h.recipePrefix()) shouldBe emptyList()
                h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 1
                leaseCount(request) shouldBe 0
                h.watchesClosed shouldBe 1
            }
        }
    }

    /** #1265: the writer stages the whole scan before its first `COPY`, so a cancellation while streaming writes no file. */
    @Test
    fun `cancellation while streaming marks failure releases authority and writes no file`() {
        LakeMinio.client().use { client ->
            h.withRequest { request, input ->
                var writtenChecks = 0
                shouldThrow<CancellationException> {
                    h.runner(client).publish(request) {
                        if (input.scans == 2 && ++writtenChecks == 2) throw CancellationException("Stopped by caller.")
                    }
                }
                h.deliveries.find(request.delivery.id)?.state shouldBe LakeDeliveryState.FAILED
                h.dataKeys() shouldBe emptyList()
                h.deliveries.committedEvidence(request.delivery.id) shouldBe null
                h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 1
                h.watchesClosed shouldBe 1
                leaseCount(request) shouldBe 0
            }
        }
    }

    @Test
    fun `a conflicting immutable recipe keeps the original object and never enters the catalog commit`() {
        LakeMinio.client().use { client ->
            h.withRequest { request, _ ->
                val key =
                    h.withTable { table ->
                        RecipeWriter.recipeKey(
                            table.location(),
                            h.properties.storage.bucket,
                            request.manifest.key,
                            request.delivery.operationId,
                        )
                    }
                client.putObject({ it.bucket(h.properties.storage.bucket).key(key) }, RequestBody.fromString("original-recipe"))
                shouldThrow<DatapipelinesException> { h.runner(client).publish(request) {} }.code shouldBe Lake.APPEND_RECIPE_EXISTS
                h.deliveries.find(request.delivery.id)?.state shouldBe LakeDeliveryState.FAILED
                client.getObjectAsBytes { it.bucket(h.properties.storage.bucket).key(key) }.asUtf8String() shouldBe "original-recipe"
                h.dataKeys().size shouldBe 1
                h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 1
                leaseCount(request) shouldBe 0
            }
        }
    }

    enum class ActiveCall { STAGE, COPY }

    @ParameterizedTest
    @EnumSource(ActiveCall::class)
    fun `delivery close returns during abandoned writer work and publication stays cancelled`(call: ActiveCall) {
        val block = BlockedWriter()
        val cancelled = AtomicBoolean()
        val scratch =
            DuckDbTestAppendScratch(
                feedRow = { ordinal, _ ->
                    if (call == ActiveCall.STAGE) block.hold()
                    ordinal
                },
                beforeCopy = { if (call == ActiveCall.COPY) block.hold() },
            )
        withPrepared(scratch) { delivery ->
            h.native.withInput("SELECT 1::BIGINT AS id") { input ->
                val target = output(AppendPublicationHarness.TABLE)
                val append =
                    AppendWorker {
                        delivery.session.append(target, input) {
                            if (cancelled.get()) throw CancellationException("delivery cancelled")
                        }
                    }
                try {
                    block.untilReleased { assertClosedWhileBlocked(delivery, target, input, cancelled, scratch) }
                    append.failure().shouldBeInstanceOf<DatapipelinesException>().code shouldBe Lake.APPEND_FAILED
                } finally {
                    append.join()
                }
                scratch.closed.get() shouldBe 1
                delivery.assertReleased()
                h.withTable { it.currentSnapshot() shouldBe null }
                h.keys(h.recipePrefix()) shouldBe emptyList()
            }
        }
    }

    private fun assertClosedWhileBlocked(
        delivery: PreparedDelivery,
        target: NodeOutput.Datasource,
        input: ParquetWriterHarness.NativeInput,
        cancelled: AtomicBoolean,
        scratch: DuckDbTestAppendScratch,
    ) {
        cancelled.set(true)
        assertTimeoutPreemptively(CLOSE_TIMEOUT) {
            delivery.session.close()
            // The target lock must also leave the scratch object's monitor available.
            synchronized(delivery.writer.get().shouldNotBeNull()) {
                shouldThrow<IllegalStateException> { delivery.session.append(target, input) {} }
            }
        }
        delivery.reservation.released.get() shouldBe 0
        delivery.admission.acquire { error("the ingestion slot must still be held") } shouldBe null
        scratch.closed.get() shouldBe 0
    }

    @Test
    fun `writer close failure logs deferred cleanup and still closes the landing`() {
        val untouched = "untouched_orders"
        h.addTable(untouched)
        val scratch = DuckDbTestAppendScratch()
        withPrepared(scratch, tables = listOf(AppendPublicationHarness.TABLE, untouched), failClose = true) { delivery ->
            h.native.withInput("SELECT NULL::BIGINT AS id") { input ->
                shouldThrow<DatapipelinesException> {
                    delivery.session.append(
                        output(AppendPublicationHarness.TABLE),
                        input,
                    ) {}
                }.code shouldBe
                    Lake.APPEND_NULL_IN_REQUIRED
            }
            capturingLogs { delivery.session.close() }
                .count { it.contains("event=lake.delivery.writer_cleanup_deferred") } shouldBe 1
            h.jdbc.queryForObject(
                "SELECT state FROM lake_deliveries WHERE table_id = ?",
                String::class.java,
                h.managedId(untouched),
            ) shouldBe LakeDeliveryState.FAILED.name
            delivery.assertReleased()
            scratch.closed.get() shouldBe 1
        }
    }

    @Test
    fun `two targets share one writer and the next target stages only after COPY and clear`() {
        val otherTable = "more_orders"
        h.addTable(otherTable)
        val block = BlockedWriter()
        val copying = AtomicInteger()
        val clearedBeforeSecondStage = AtomicInteger()
        lateinit var scratch: DuckDbTestAppendScratch
        scratch =
            DuckDbTestAppendScratch(
                feedRow = { ordinal, values ->
                    if (values.single() == 2L) clearedBeforeSecondStage.set(scratch.clears.get())
                    ordinal
                },
                beforeCopy = { if (copying.incrementAndGet() == 1) block.hold() },
            )
        withPrepared(scratch, tables = listOf(AppendPublicationHarness.TABLE, otherTable)) { delivery ->
            h.native.withInput("SELECT 1::BIGINT AS id") { firstInput ->
                h.native.withInput("SELECT 2::BIGINT AS id") { secondInput ->
                    checkSerializedTargets(delivery.session, firstInput, secondInput, otherTable, scratch, block)
                }
            }
            clearedBeforeSecondStage.get() shouldBe 1
            scratch.opened.get() shouldBe 1
            assertRows(AppendPublicationHarness.TABLE, listOf(1L))
            assertRows(otherTable, listOf(2L))
        }
    }

    private fun checkSerializedTargets(
        session: LakeAppendSession,
        firstInput: ParquetWriterHarness.NativeInput,
        secondInput: ParquetWriterHarness.NativeInput,
        otherTable: String,
        scratch: DuckDbTestAppendScratch,
        block: BlockedWriter,
    ) {
        val first = AppendWorker { session.append(output(AppendPublicationHarness.TABLE), firstInput) {} }
        var second: AppendWorker? = null
        try {
            block.untilReleased {
                val pending = AppendWorker { session.append(output(otherTable), secondInput) {} }
                second = pending
                pending.awaitTargetLock()
                scratch.staged.size shouldBe 1
                scratch.clears.get() shouldBe 0
            }
            first.result() shouldBe 1L
            second.shouldNotBeNull().result() shouldBe 1L
        } finally {
            first.join()
            second?.join()
        }
        scratch.staged.size shouldBe 2
        scratch.clears.get() shouldBe 2
    }

    private fun assertRows(
        tableName: String,
        expected: List<Long>,
    ) {
        h.withTable(tableName) { table ->
            val files = table.newScan().planFiles().use { tasks -> tasks.map { it.file() }.toList() }
            h.native.read(table, files).map { it.getField("id") as Long } shouldBe expected
        }
    }

    private fun withPrepared(
        scratch: DuckDbTestAppendScratch,
        tables: List<String> = listOf(AppendPublicationHarness.TABLE),
        failClose: Boolean = false,
        run: (PreparedDelivery) -> Unit,
    ) {
        LakeMinio.client().use { client ->
            val admission = DeliveryAdmission(1, 1024L, Duration.ZERO, Duration.ofMinutes(2), h.leases::catalogNowPlus)
            val reservation = TestReservation()
            val writer = AtomicReference<AppendScratchSession>()
            val port =
                object : AppendScratchPort {
                    override fun open(
                        reservation: AutoCloseable,
                        deadline: Instant,
                    ): AppendScratchSession {
                        val opened = scratch.open((reservation as TestReservation).holdWriter(), deadline)
                        return writerSession(opened, failClose).also(writer::set)
                    }
                }
            val append = managedPort(client, admission, port)
            val key = DeliveryKey("append_close", UUID.randomUUID().toString())
            val prefix = key.prefix(h.properties.storage.landingPrefix)
            client.putObject({ it.bucket(h.properties.storage.bucket).key("${prefix}rows.csv") }, RequestBody.fromString("id\n1\n"))
            client.putObject({ it.bucket(h.properties.storage.bucket).key("${prefix}_done") }, RequestBody.empty())
            val prepared = append.prepare(execution(tables), DeliveryRef(key.feed, key.id), emptyMap()) { reservation }
            prepared.session.use { session ->
                session.readCompleted()
                run(PreparedDelivery(session, admission, reservation, writer))
            }
        }
    }

    private fun writerSession(
        opened: AppendScratchSession,
        failClose: Boolean,
    ): AppendScratchSession =
        if (!failClose) {
            opened
        } else {
            object : AppendScratchSession by opened {
                override fun close() {
                    opened.close()
                    error("test writer teardown failure")
                }
            }
        }

    private fun managedPort(
        client: S3Client,
        admission: DeliveryAdmission,
        scratch: AppendScratchPort,
    ): ManagedLakeAppendPort {
        val listing =
            TrustedDeliveryListing(
                client,
                h.properties.storage,
                h.properties.admission.maxDeliveryBytes
                    .toBytes(),
            )
        return ManagedLakeAppendPort(
            h.properties,
            DeliveryLanding(admission, listing, h.h.definitions, h.ledger, h.settler),
            LakeStagingStorage { _, _, _ -> },
            h.runner(client),
            DatasourceRegistry { _, _ -> DatasourceFacts(Dialect.LAKE, readonly = true, managedLake = true) },
            scratch,
        )
    }

    private fun execution(tables: List<String>): LakeExecutionInput {
        val recipe = RecipeFixtures.publication().pipeline
        val pipeline =
            recipe.pipeline.copy(
                nodes = tables.map { Node(it, it, NodeType.DQL, "tempdb", TemplateRef("test/append.sql", 1), output(it), emptyList()) },
            )
        return LakeExecutionInput(
            UUID.randomUUID(),
            recipe.id,
            recipe.version,
            UUID.randomUUID(),
            pipeline,
            LakeExecutionMetadata(PipelineJson.objectMapper().writeValueAsString(pipeline), recipe.bodyHash, true),
            recipe.resolvedParameters,
            LakeAppendGrant(h.h.actor, "session", Instant.now()),
            LakeExecutionLineage(),
        )
    }

    private fun output(table: String): NodeOutput.Datasource =
        NodeOutput.Datasource(h.properties.name, "${AppendPublicationHarness.NAMESPACE}.$table", WriteMode.APPEND)

    private class PreparedDelivery(
        val session: LakeAppendSession,
        val admission: DeliveryAdmission,
        val reservation: TestReservation,
        val writer: AtomicReference<AppendScratchSession>,
    ) {
        fun assertReleased() {
            reservation.released.get() shouldBe 1
            admission.acquire { AutoCloseable {} }.shouldNotBeNull().use {
                admission.acquire { error("the slot must have been released only once") } shouldBe null
            }
        }
    }

    private class TestReservation :
        AutoCloseable,
        ReleaseNotifications {
        val released = AtomicInteger()
        private val lock = Any()
        private val callbacks = mutableListOf<() -> Unit>()
        private var closing = false
        private var held = false

        fun holdWriter(): AutoCloseable {
            synchronized(lock) {
                check(!closing && !held)
                held = true
            }
            return AutoCloseable { update { held = false } }
        }

        override fun afterRelease(callback: () -> Unit) {
            synchronized(lock) {
                if (released.get() == 0) {
                    callbacks += callback
                    return
                }
            }
            callback()
        }

        override fun close() = update { closing = true }

        private inline fun update(change: () -> Unit) {
            val ready =
                synchronized(lock) {
                    change()
                    if (!closing || held || released.get() != 0) return
                    released.incrementAndGet()
                    callbacks.toList().also { callbacks.clear() }
                }
            ready.forEach { it() }
        }
    }

    private class BlockedWriter {
        private val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)

        fun hold() {
            entered.countDown()
            check(release.await(WORKER_TIMEOUT, TimeUnit.SECONDS)) { "the test never released the writer" }
        }

        fun untilReleased(assertBlocked: () -> Unit) {
            try {
                entered.await(WORKER_TIMEOUT, TimeUnit.SECONDS) shouldBe true
                assertBlocked()
            } finally {
                release.countDown()
            }
        }
    }

    private class AppendWorker(
        append: () -> Long,
    ) {
        private val task = FutureTask { runCatching(append) }
        private val worker = thread(isDaemon = true, name = "lake-append-test") { task.run() }

        fun result(): Long = task.get(WORKER_TIMEOUT, TimeUnit.SECONDS).getOrThrow()

        fun failure(): Throwable? = task.get(WORKER_TIMEOUT, TimeUnit.SECONDS).exceptionOrNull()

        fun join() {
            worker.join(TimeUnit.SECONDS.toMillis(WORKER_TIMEOUT))
        }

        fun awaitTargetLock() {
            assertTimeoutPreemptively(CLOSE_TIMEOUT) {
                while (!task.isDone && !waitingAtTargetLock()) {
                    if (Thread.currentThread().isInterrupted) error("the second target did not reach the lock")
                    Thread.onSpinWait()
                }
                waitingAtTargetLock() shouldBe true
            }
        }

        private fun waitingAtTargetLock(): Boolean {
            if (worker.state != Thread.State.WAITING) return false
            val stack = worker.stackTrace
            return stack.any { it.className == ReentrantLock::class.java.name && it.methodName == "lockInterruptibly" } &&
                stack.any { it.className == ParquetAppendWriter::class.java.name && it.methodName == "write" }
        }
    }

    private fun leaseCount(request: AppendPublicationInput): Int? =
        h.jdbc.queryForObject("SELECT count(*) FROM lake_leases WHERE operation_id = ?", Int::class.java, request.delivery.operationId)

    private companion object {
        const val WORKER_TIMEOUT = 30L
        const val SHORT_DEADLINE_MILLIS = 700L
        const val PAST_OLD_CAP_MILLIS = 600L
        const val WAIT_SETTLE_MILLIS = 80L
        val CLOSE_TIMEOUT: Duration = Duration.ofSeconds(5)
    }
}
