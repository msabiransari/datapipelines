package co.datapipelines.web.config

import ch.qos.logback.classic.Logger
import co.datapipelines.lake.delivery.LakeStagingStorage
import co.datapipelines.lake.maintenance.compaction.CompactionDeadlinePassed
import co.datapipelines.lake.maintenance.compaction.CompactionScratchExhausted
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.staging.Staging
import co.datapipelines.staging.StagingPreparation
import co.datapipelines.staging.StagingScratchLimitException
import co.datapipelines.staging.TrustedScratchDatabase
import co.datapipelines.staging.TrustedStagingInitializer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.UncheckedIOException
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.nio.file.NoSuchFileException
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.sql.Statement
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * #969 D5 step 5, C14's controls and #1264 R4/A10: the web adapter over a stand-in trusted database and a fixed clock.
 * The deadline is decided by the clock before anything else; before it, only staging's scratch-limit exception
 * converts, and an "Interrupted" or a plain [SQLException] passes unchanged (so the part fails: neither `deadline` nor
 * `capacity`). The open sets and reads back insertion order and UTC before the lock; a `COPY` binds its keys as one
 * array, hands the live cursor over once, closes it and frees the array; the disk sampler's peak catches a spill the
 * boundary readings miss, and no sampler outlives its statement. The real store and engine are
 * `ManagedLakeCompactionE2eTest`'s.
 */
class TrustedCompactionScratchTest {
    private val deadline = Instant.parse("2026-11-14T03:00:00Z")
    private val before = Clock.fixed(deadline.minusMillis(2_500), ZoneOffset.UTC)
    private val after = Clock.fixed(deadline, ZoneOffset.UTC)

    @Test
    fun `before the deadline an Interrupted and a plain SQLException pass unchanged`() {
        for (thrown in listOf(SQLException("Interrupted"), SQLException("IO Error: no such key", "58030"))) {
            val db = StandIn(failOnQuery = thrown)
            val session = scratch().open(db.preparation, deadline, SCOPE)
            val caught = shouldThrow<SQLException> { session.copy(SQL, listOf("s3://b/f.parquet")) { } }
            caught shouldBeSameInstanceAs thrown
        }
    }

    @Test
    fun `before the deadline the scratch-limit exception and only it becomes capacity's exception, with the grant`() {
        val limit = StagingScratchLimitException(UUID.randomUUID(), GRANT, measuredBytes = null, engineReading = "9.0 GiB")
        val session = scratch().open(StandIn(failOnQuery = limit).preparation, deadline, SCOPE)

        val caught = shouldThrow<CompactionScratchExhausted> { session.copy(SQL, listOf("s3://b/f.parquet")) { } }

        caught.grantBytes shouldBe GRANT
        caught.engineReading shouldBe "9.0 GiB"
    }

    @Test
    fun `after the deadline any failure of the copy is the deadline, decided by the clock, the scratch one included`() {
        val limit = StagingScratchLimitException(UUID.randomUUID(), GRANT, measuredBytes = null, engineReading = "9.0 GiB")
        for (thrown in listOf(SQLTimeoutException("secret-bearing text", "HY008"), limit, IllegalStateException("x"))) {
            val clock = MovableClock(before.instant())
            val db = StandIn(failOnQuery = thrown, onQuery = { clock.now = deadline })
            val session = scratch(clock).open(db.preparation, deadline, SCOPE)
            val events =
                capturingLogEvents(LoggerFactory.getLogger(TrustedCompactionScratch::class.java) as Logger) {
                    shouldThrow<CompactionDeadlinePassed> { session.copy(SQL, listOf("s3://b/f.parquet")) { } }
                }
            val line = events.single().formattedMessage
            line shouldContain "event=lake.maintenance.compaction_deadline"
            line shouldContain "cause=${thrown.javaClass.simpleName}"
            line shouldNotContain "secret-bearing"
            withClue("no sampler outlives a timed-out statement") { liveSamplers().shouldBeEmpty() }
        }
    }

    @Test
    fun `an open that fails after the deadline is the deadline, before it the failure passes as it is`() {
        val refusal = IllegalStateException("creation_failed")
        val late = StandIn(failOnOpen = refusal)
        shouldThrow<CompactionDeadlinePassed> { scratch(after).open(late.preparation, deadline, SCOPE) }
        val early = StandIn(failOnOpen = refusal)
        shouldThrow<IllegalStateException> {
            scratch().open(early.preparation, deadline, SCOPE)
        } shouldBeSameInstanceAs refusal
    }

    @Test
    fun `the initializer configures storage and the output secret, sets three settings and checks the engine before the lock`() {
        val db = StandIn()
        val storage = RecordingStorage(db.initialization)
        scratch(storage = storage).open(db.preparation, deadline, SCOPE).close()

        storage.deadlines shouldContainExactly listOf(deadline)
        db.initialization shouldContainExactly
            listOf(
                "storage",
                OUTPUTS_STATEMENT,
                "SET s3_url_compatibility_mode = true",
                "SET preserve_insertion_order = true",
                "SET TimeZone = 'UTC'",
                "SELECT current_setting('preserve_insertion_order'), current_setting('TimeZone')",
                OUTPUT_PROBE,
                INPUT_PROBE,
                "open",
            )
        db.timeouts shouldContainExactly listOf(3)
    }

    @Test
    fun `G16 - each wrong secret choice refuses the open on its own check`() {
        val cases =
            listOf(
                Triple(OUTPUT_PROBE, "dp_lake", "wrong secret for compaction outputs"),
                Triple(INPUT_PROBE, "dp_lake_outputs", "wrong secret for compaction inputs"),
            )
        cases.forEach { (query, answer, message) ->
            val db = StandIn(secretAnswers = SECRET_ANSWERS + (query to answer))
            val refusal = shouldThrow<IllegalStateException> { scratch().open(db.preparation, deadline, SCOPE) }
            refusal.message.orEmpty() shouldContain message
            refusal.message.orEmpty() shouldNotContain OUTPUTS_STATEMENT
            db.opened.get() shouldBe 0
        }
    }

    @Test
    fun `an outputs statement failure uses the deadline at failure and the adapter omits the statement from its log`() {
        val failure = SQLException("initialization failed", "58030")
        val clock = MovableClock(before.instant())
        val db = StandIn(onOutputs = { throw failure })
        shouldThrow<SQLException> { scratch(clock).open(db.preparation, deadline, SCOPE) } shouldBeSameInstanceAs failure
        db.opened.get() shouldBe 0

        val late =
            StandIn(onOutputs = {
                clock.now = deadline
                throw failure
            })
        val events =
            capturingLogEvents(LoggerFactory.getLogger(TrustedCompactionScratch::class.java) as Logger) {
                val refusal = shouldThrow<CompactionDeadlinePassed> { scratch(clock).open(late.preparation, deadline, SCOPE) }
                refusal.message.orEmpty() shouldNotContain OUTPUTS_STATEMENT
                refusal.cause shouldBe null
            }
        events.single().formattedMessage shouldContain "event=lake.maintenance.compaction_deadline"
        events.single().formattedMessage shouldNotContain OUTPUTS_STATEMENT
        late.opened.get() shouldBe 0
    }

    @Test
    fun `G10 - a database that does not keep insertion order or UTC fails the open, each setting on its own`() {
        val cases = mapOf("does not preserve insertion order" to (false to "UTC"), "time zone is not UTC" to (true to "Europe/Paris"))
        cases.forEach { (message, settings) ->
            withClue(message) {
                val db = StandIn(settings = settings)
                val refused =
                    shouldThrow<IllegalStateException> {
                        scratch().open(db.preparation, deadline, SCOPE)
                    }
                refused.message.orEmpty() shouldContain message
                db.opened.get() shouldBe 0
            }
        }
    }

    @Test
    fun `a copy binds the files as one array, sets the remaining timeout, hands over the live cursor once, then closes and frees`() {
        val db = StandIn()
        val session = scratch().open(db.preparation, deadline, SCOPE)
        val setUp = db.executed.toList()
        val seen = AtomicInteger()
        val openWhenSeen = AtomicBoolean()

        session.copy(SQL, listOf("s3://b/a?.parquet", "s3://b/[b].parquet")) {
            seen.incrementAndGet()
            openWhenSeen.set(!db.cursorClosed.get())
        }

        db.prepared shouldContainExactly listOf(SQL)
        db.bound shouldContainExactly listOf(listOf("s3://b/a?.parquet", "s3://b/[b].parquet"))
        db.timeouts shouldContainExactly listOf(3, 3)
        seen.get() shouldBe 1
        openWhenSeen.get() shouldBe true
        db.cursorClosed.get() shouldBe true
        db.freed.get() shouldBe 1
        withClue("nothing is set after the lock") { db.executed shouldContainExactly setUp }
        liveSamplers().shouldBeEmpty()
        session.close()
        db.closes.get() shouldBe 1
    }

    @Test
    fun `a failing copy still frees its array, closes its statement and stops its sampler`() {
        val db = StandIn(failOnQuery = SQLException("IO Error"))
        val session = scratch().open(db.preparation, deadline, SCOPE)
        shouldThrow<SQLException> { session.copy(SQL, listOf("s3://b/f.parquet")) { } }
        db.freed.get() shouldBe 1
        db.statementClosed.get() shouldBe 1
        liveSamplers().shouldBeEmpty()
    }

    @Test
    fun `G8 A10 - a spill that comes and goes inside the copy is the peak, above both boundary readings`() {
        val disk = SpillingDisk()
        val db = StandIn(disk = disk::read, onQuery = disk::spill)
        val session = scratch().open(db.preparation, deadline, SCOPE)

        val peak = session.copy(SQL, listOf("s3://b/f.parquet")) { }

        println("(A10) readings ${disk.readings}")
        disk.readings.first() shouldBe BASELINE
        disk.readings.last() shouldBe BASELINE
        peak shouldBeGreaterThan disk.readings.first()
        peak shouldBeGreaterThan disk.readings.last()
        peak shouldBe SPILL
        liveSamplers().shouldBeEmpty()
    }

    @Test
    fun `a vanished spill entry skips a reading`() {
        val vanished = AtomicInteger()
        val gone =
            StandIn(disk = { if (vanished.incrementAndGet() % 2 == 0) throw UncheckedIOException(NoSuchFileException("x")) else BASELINE })
        val ok = scratch().open(gone.preparation, deadline, SCOPE)
        ok.copy(SQL, listOf("s3://b/f.parquet")) { Thread.sleep(SAMPLES_MS) } shouldBe BASELINE
    }

    @Test
    fun `a sampling failure fails the copy or rides on the copy's own failure`() {
        val broken = IllegalStateException("disk unreadable")
        val sampling = StandIn(disk = { throw broken })
        val failing = scratch().open(sampling.preparation, deadline, SCOPE)
        shouldThrow<IllegalStateException> { failing.copy(SQL, listOf("s3://b/f.parquet")) { } } shouldBeSameInstanceAs broken

        val primary = SQLException("IO Error")
        val both = StandIn(failOnQuery = primary, disk = { throw broken })
        val session = scratch().open(both.preparation, deadline, SCOPE)
        val caught = shouldThrow<SQLException> { session.copy(SQL, listOf("s3://b/f.parquet")) { } }
        caught shouldBeSameInstanceAs primary
        caught.suppressed.toList() shouldContainExactly listOf(broken)
        liveSamplers().shouldBeEmpty()
    }

    @Test
    fun `a reservation that is not the staging factory's preparation is a wiring defect`() {
        shouldThrow<IllegalArgumentException> {
            scratch().open(AutoCloseable { }, deadline, SCOPE)
        }.message.orEmpty() shouldContain "not the staging factory's preparation"
    }

    /** A disk that reads [BASELINE] until [spill] raises it to [SPILL] for a few samples and lowers it back. */
    private class SpillingDisk {
        private val bytes = AtomicLong(BASELINE)
        private val highReads = AtomicInteger()
        val readings = CopyOnWriteArrayList<Long>()

        fun read(): Long {
            val now = bytes.get()
            readings += now
            if (now == SPILL) highReads.incrementAndGet()
            return now
        }

        fun spill() {
            bytes.set(SPILL)
            val until = System.nanoTime() + SPILL_WAIT_NANOS
            while (highReads.get() < HIGH_READS && System.nanoTime() < until) Thread.sleep(1)
            bytes.set(BASELINE)
        }
    }

    private fun scratch(
        clock: Clock = before,
        storage: RecordingStorage = RecordingStorage(),
    ): TrustedCompactionScratch {
        val outputs =
            CompactionOutputsSecret { scope ->
                scope shouldBe SCOPE
                OUTPUTS_STATEMENT
            }
        return TrustedCompactionScratch(storage, outputs, clock)
    }

    private class RecordingStorage(
        private val initialization: MutableList<String> = mutableListOf(),
    ) : LakeStagingStorage {
        val deadlines = CopyOnWriteArrayList<Instant>()

        override fun configure(
            connection: Connection,
            deadline: Instant,
            statements: co.datapipelines.pipeline.LakeStatementExecution,
        ) {
            initialization += "storage"
            deadlines += deadline
        }
    }

    private class MovableClock(
        @Volatile var now: Instant,
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant(): Instant = now
    }

    /** A trusted database stand-in: one JDBC connection of proxies; its body passes failures as the engine gave them. */
    private class StandIn(
        private val failOnQuery: Exception? = null,
        private val failOnOpen: Exception? = null,
        private val onQuery: () -> Unit = {},
        private val settings: Pair<Boolean, String> = true to "UTC",
        private val disk: () -> Long = { BASELINE },
        private val secretAnswers: Map<String, String> = SECRET_ANSWERS,
        private val onOutputs: () -> Unit = {},
    ) {
        val executed = CopyOnWriteArrayList<String>()
        val initialization = CopyOnWriteArrayList<String>()
        val prepared = CopyOnWriteArrayList<String>()
        val bound = CopyOnWriteArrayList<List<String>>()
        val timeouts = CopyOnWriteArrayList<Int>()
        val closes = AtomicInteger()
        val opened = AtomicInteger()
        val freed = AtomicInteger()
        val statementClosed = AtomicInteger()
        val cursorClosed = AtomicBoolean()

        private val connection: Connection =
            proxy(Connection::class.java) { name, args ->
                when (name) {
                    "createStatement" -> statement()
                    "prepareStatement" -> prepared(args[0] as String)
                    "createArrayOf" -> keys(@Suppress("UNCHECKED_CAST") (args[1] as Array<Any?>).map { it as String })
                    else -> null
                }
            }

        private fun statement(): Statement =
            proxy(Statement::class.java) { name, args ->
                when (name) {
                    "setQueryTimeout" -> timeouts.add(args[0] as Int).let { null }
                    "execute" -> executeInitialization(args[0] as String)
                    "executeQuery" -> queryInitialization(args[0] as String)
                    else -> null
                }
            }

        private fun executeInitialization(sql: String): Boolean {
            initialization += sql
            if (sql == OUTPUTS_STATEMENT) onOutputs()
            return executed.add(sql)
        }

        private fun queryInitialization(sql: String): ResultSet {
            initialization += sql
            val answer = if (sql.startsWith("SELECT name FROM which_secret")) secretAnswers.getValue(sql) else settings.second
            var rows = 1
            return proxy(ResultSet::class.java) { name, _ ->
                when (name) {
                    "next" -> rows-- > 0
                    "getBoolean" -> settings.first
                    "getString" -> answer
                    else -> null
                }
            }
        }

        private fun prepared(sql: String): PreparedStatement {
            prepared += sql
            return proxy(PreparedStatement::class.java) { name, args ->
                when (name) {
                    "setQueryTimeout" -> timeouts.add(args[0] as Int).let { null }
                    "setArray" -> bound.add(lastKeys).let { null }
                    "executeQuery" -> query()
                    "close" -> statementClosed.incrementAndGet().let { null }
                    else -> null
                }
            }
        }

        private fun query(): ResultSet {
            onQuery()
            failOnQuery?.let { throw it }
            return proxy(ResultSet::class.java) { name, _ -> if (name == "close") cursorClosed.set(true).let { null } else null }
        }

        private var lastKeys: List<String> = emptyList()

        private fun keys(values: List<String>): java.sql.Array {
            lastKeys = values
            return proxy(java.sql.Array::class.java) { name, _ -> if (name == "free") freed.incrementAndGet().let { null } else null }
        }

        val database =
            object : TrustedScratchDatabase {
                override val executionId: UUID = UUID.randomUUID()
                override val reservedBytes: Long = GRANT

                override fun <T> withRoot(body: (Connection) -> T): T = body(connection)

                override fun diskBytes(): Long = disk()

                override fun close() {
                    closes.incrementAndGet()
                }
            }

        val preparation =
            object : StagingPreparation {
                override val executionId: UUID = database.executionId
                override val reservedBytes: Long = GRANT

                override fun open(initializer: TrustedStagingInitializer): Staging = error("never an author database")

                override fun openTrusted(initializer: TrustedStagingInitializer): TrustedScratchDatabase {
                    failOnOpen?.let { throw it }
                    initializer.initialize(connection)
                    initialization += "open"
                    opened.incrementAndGet()
                    return database
                }

                override fun afterRelease(callback: () -> Unit) = Unit

                override fun close() = Unit
            }
    }

    private companion object {
        const val GRANT = 64L shl 20
        const val SCOPE = "s3://b/t/data/a-run-"
        const val OUTPUTS_STATEMENT = "outputs statement marker"
        const val OUTPUT_PROBE = "SELECT name FROM which_secret('${SCOPE}0/x.parquet', 's3')"
        const val INPUT_PROBE = "SELECT name FROM which_secret('s3://b/t/data/x.parquet', 's3')"
        val SECRET_ANSWERS = mapOf(OUTPUT_PROBE to "dp_lake_outputs", INPUT_PROBE to "dp_lake")
        const val SQL =
            "COPY (SELECT c1 AS \"k\" FROM read_parquet(?, schema = MAP {}, hive_partitioning = false)) " +
                "TO 's3://b/t/data/x' (RETURN_STATS true)"
        const val BASELINE = 4_096L
        const val SPILL = 900_000_000L
        const val HIGH_READS = 2
        const val SPILL_WAIT_NANOS = 5_000_000_000L
        const val SAMPLES_MS = 300L

        /** The sampler threads alive now: none may outlive the copy that started it. */
        fun liveSamplers(): List<Thread> = Thread.getAllStackTraces().keys.filter { it.name == "compaction-scratch-sampler" && it.isAlive }

        /** A JDBC proxy whose unhandled calls answer their return type's default. */
        fun <T> proxy(
            type: Class<T>,
            handle: (String, Array<Any?>) -> Any?,
        ): T =
            type.cast(
                Proxy.newProxyInstance(
                    type.classLoader,
                    arrayOf(type),
                    InvocationHandler { _, method, args ->
                        val answer = handle(method.name, args ?: emptyArray())
                        answer ?: when (method.returnType) {
                            java.lang.Boolean.TYPE -> false
                            Integer.TYPE -> 0
                            java.lang.Long.TYPE -> 0L
                            else -> null
                        }
                    },
                ),
            )
    }
}
