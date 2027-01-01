package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The administrator check of a held site stops with its caller and never takes more than eight threads (#1354-r6.1).
 * Every case runs through both production callers: [SiteReconciliation.reconcile] and the held read of [SiteStatusReader].
 */
class ReconcileAuthorityBoundPostgresTest {
    /** The two production callers of the bounded check. */
    enum class Entry { RECONCILE, HELD_READ }

    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val workspace = UUID.randomUUID()
    private val site = UUID.randomUUID()
    private lateinit var rig: EnrolledWriterRig
    private lateinit var evidence: OneReport

    @BeforeEach
    fun hold() {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Bound')", workspace, "ab-$workspace") shouldBe 1
        rig = EnrolledWriterRig(root, jdbc, transaction)
        rig.change(workspace)
        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'bounded', false, ?, '{}', '{}')",
            site,
            workspace,
            REVISION,
        ) shouldBe 1
        rig.hold(workspace)
        evidence = OneReport(checkNotNull(rig.peer.observe(rig.scope(workspace)).holdGeneration))
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun `a timed-out check is interrupted, leaves the authority and changes nothing`(entry: Entry) {
        val authority = BlockingAuthority()
        val before = state()
        val started = System.nanoTime()
        refusal(entry, authority, SHORT_TIMEOUT_MS) shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        elapsedMs(started) shouldBeLessThan SHORT_TIMEOUT_MS + MARGIN_MS
        authority.awaitLeft(1) shouldBe true
        authority.interrupts.get() shouldBe 1
        state() shouldBe before
        evidence.touches.get() shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun `repeated timeouts neither grow the pool nor leave a check running`(entry: Entry) {
        val authority = BlockingAuthority()
        repeat(TIMEOUTS) { round ->
            refusal(entry, authority, SHORT_TIMEOUT_MS) shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            liveCheckThreads() shouldBeLessThanOrEqualTo BOUND
            authority.awaitLeft(round + 1) shouldBe true
        }
        authority.entered.get() shouldBe TIMEOUTS
        authority.interrupts.get() shouldBe TIMEOUTS
        authority.inside() shouldBe 0
        succeeds(entry)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun `with eight checks inside the authority the ninth caller is refused at once`(entry: Entry) {
        val authority = BlockingAuthority(answer = ReconcileAuthority.Decision.NOT_ADMINISTRATOR)
        val callers = Executors.newFixedThreadPool(BOUND)
        try {
            val parked = List(BOUND) { callers.submit(Callable { refusal(entry, authority, LONG_TIMEOUT_MS) }) }
            authority.awaitEntered(BOUND) shouldBe true
            val started = System.nanoTime()
            // The ninth stands in its own thread: an unbounded pool would keep it for the whole timeout.
            refusedAtOnce(entry, authority, started)
            authority.entered.get() shouldBe BOUND
            liveCheckThreads() shouldBe BOUND
            authority.release()
            parked.forEach { it.get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe AuthErrorCodes.ROLE_REQUIRED }
        } finally {
            authority.release()
            callers.shutdownNow()
        }
        succeeds(entry)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun `a check that ignores its interrupt keeps its slot until it really ends`(entry: Entry) {
        val authority = BlockingAuthority(ignoresInterrupts = true)
        val callers = Executors.newFixedThreadPool(BOUND)
        try {
            val timedOut = List(BOUND) { callers.submit(Callable { refusal(entry, authority, SHORT_TIMEOUT_MS) }) }
            timedOut.forEach { it.get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe PagesErrorCodes.PAGE_UNAVAILABLE }
            val admitted = authority.entered.get()
            admitted shouldBe BOUND
            refusedAtOnce(entry, authority, System.nanoTime())
            authority.entered.get() shouldBe admitted
            liveCheckThreads() shouldBe BOUND
        } finally {
            authority.release()
            callers.shutdownNow()
        }
        authority.awaitLeft(BOUND) shouldBe true
        succeeds(entry)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun `every other answer of the authority reaches the caller unchanged`(entry: Entry) {
        val before = state()
        refusal(entry, { ReconcileAuthority.Decision.NOT_ADMINISTRATOR }) shouldBe AuthErrorCodes.ROLE_REQUIRED
        refusal(entry, { ReconcileAuthority.Decision.UNAVAILABLE }) shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        refusal(entry, { throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "typed") }) shouldBe PagesErrorCodes.PAGE_CONFLICT
        refusal(entry, { throw IllegalStateException("authority-backend-fault") }) shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        state() shouldBe before
        evidence.touches.get() shouldBe 0
        succeeds(entry)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun `an interrupted caller is refused, keeps its interrupt and stops its check`(entry: Entry) {
        val authority = BlockingAuthority()
        val code = AtomicReference<String>()
        val flagKept = AtomicBoolean()
        val caller =
            Thread {
                code.set(refusal(entry, authority, LONG_TIMEOUT_MS))
                flagKept.set(Thread.currentThread().isInterrupted)
            }
        caller.start()
        authority.awaitEntered(1) shouldBe true
        caller.interrupt()
        caller.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        code.get() shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        flagKept.get() shouldBe true
        authority.awaitLeft(1) shouldBe true
        authority.interrupts.get() shouldBe 1
    }

    private fun refusedAtOnce(
        entry: Entry,
        authority: BlockingAuthority,
        started: Long,
    ) {
        val ninth = Executors.newSingleThreadExecutor()
        try {
            val answer: Future<String> = ninth.submit(Callable { refusal(entry, authority, LONG_TIMEOUT_MS) })
            answer.get(MARGIN_MS, TimeUnit.MILLISECONDS) shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            elapsedMs(started) shouldBeLessThan MARGIN_MS
        } finally {
            ninth.shutdownNow()
        }
    }

    private fun refusal(
        entry: Entry,
        authority: ReconcileAuthority,
        timeoutMs: Long = LONG_TIMEOUT_MS,
    ): String = shouldThrow<DatapipelinesException> { call(entry, authority, timeoutMs) }.code

    private fun call(
        entry: Entry,
        authority: ReconcileAuthority,
        timeoutMs: Long,
    ) {
        when (entry) {
            Entry.RECONCILE -> {
                SiteReconciliation(
                    continuity = rig.continuity,
                    witness = rig.peer,
                    transaction = transaction,
                    jdbc = jdbc,
                    authority = authority,
                    evidence = evidence,
                    authorityTimeoutMs = timeoutMs,
                ).reconcile(workspace, site, REVISION, evidence.report.evidenceId)
            }

            Entry.HELD_READ -> {
                SiteStatusReader(
                    jdbc = jdbc,
                    compatibility = rig.rules,
                    certificationLookup = mockk(),
                    reconcileAuthority = authority,
                    limits = DesignLimits(),
                    presentation = PagesPresentations.productionDefault("USD"),
                    authorityTimeoutMs = timeoutMs,
                ).readSiteStatus(workspace, site) {}.toHeld()
            }
        }
    }

    private fun SiteStatusOutcome.toHeld() = (this as SiteStatusOutcome.HeldRecovery).id shouldBe site

    /** The same entry with an administrator, through its whole effect: the recovery view, or the released hold. */
    private fun succeeds(entry: Entry) {
        rig.state(workspace) shouldBe WorkspacePrefix.State.HELD
        call(entry, { ReconcileAuthority.Decision.ADMINISTRATOR }, LONG_TIMEOUT_MS)
        if (entry == Entry.RECONCILE) {
            rig.state(workspace) shouldBe WorkspacePrefix.State.READY
            evidence.report.consumedBy shouldBe evidence.operation
        }
    }

    private data class Held(
        val prefix: WorkspacePrefix.State,
        val generation: UUID?,
        val head: WitnessHead,
        val revision: Long?,
        val report: RecoveryReport,
    )

    private fun state(): Held {
        val prefix = rig.peer.observe(rig.scope(workspace))
        val revision = jdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, site)
        return Held(prefix.state, prefix.holdGeneration, rig.head(), revision, evidence.report)
    }

    private fun elapsedMs(started: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

    private fun liveCheckThreads(): Int = Thread.getAllStackTraces().keys.count { it.isAlive && it.name == THREAD_NAME }

    /** Blocks until it is interrupted or released, and counts who came in, who was interrupted and who left. */
    private class BlockingAuthority(
        private val answer: ReconcileAuthority.Decision = ReconcileAuthority.Decision.ADMINISTRATOR,
        private val ignoresInterrupts: Boolean = false,
    ) : ReconcileAuthority {
        val entered = AtomicInteger()
        val interrupts = AtomicInteger()
        private val left = AtomicInteger()
        private val released = CountDownLatch(1)

        override fun decide(workspaceId: UUID): ReconcileAuthority.Decision {
            entered.incrementAndGet()
            try {
                awaitRelease()
                return answer
            } finally {
                left.incrementAndGet()
            }
        }

        private fun awaitRelease() {
            while (true) {
                try {
                    return released.await()
                } catch (stopped: InterruptedException) {
                    interrupts.incrementAndGet()
                    if (!ignoresInterrupts) throw stopped
                }
            }
        }

        fun release() = released.countDown()

        fun inside(): Int = entered.get() - left.get()

        fun awaitEntered(count: Int): Boolean = await(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) { entered.get() == count }

        /** One second after the caller has its answer the check has left the authority. */
        fun awaitLeft(count: Int): Boolean = await(LEAVE_MS) { left.get() == count }

        private fun await(
            withinMs: Long,
            met: () -> Boolean,
        ): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(withinMs)
            while (!met()) {
                if (System.nanoTime() > deadline) return false
                Thread.sleep(POLL_MS)
            }
            return true
        }
    }

    /** The one custody-verified report of this hold, counting every read and write of it. */
    private inner class OneReport(
        generation: UUID,
    ) : RecoveryEvidence {
        val touches = AtomicInteger()
        var operation: UUID? = null

        @Volatile
        var report = RecoveryReport(UUID.randomUUID(), rig.continuity.installation, workspace, generation, "a".repeat(64))

        override fun find(evidenceId: UUID): RecoveryReport? = touched { report.takeIf { it.evidenceId == evidenceId } }

        override fun pending(evidenceId: UUID): UUID? = touched { operation }

        override fun begin(
            report: RecoveryReport,
            siteId: UUID,
            expectedRevision: Long,
            operation: UUID,
        ): UUID = touched { operation.also { this.operation = it } }

        override fun consume(
            evidenceId: UUID,
            operation: UUID,
        ) = touched { report = report.copy(consumedBy = operation) }

        private fun <T> touched(action: () -> T): T {
            touches.incrementAndGet()
            return action()
        }
    }

    private companion object {
        const val THREAD_NAME = "dp-pages-reconcile-auth"
        const val REVISION = 3L
        const val BOUND = 8
        const val TIMEOUTS = 24
        const val SHORT_TIMEOUT_MS = 100L
        const val LONG_TIMEOUT_MS = 30_000L
        const val MARGIN_MS = 2_000L
        const val LEAVE_MS = 1_000L
        const val POLL_MS = 5L
        const val WAIT_SECONDS = 20L
    }
}
