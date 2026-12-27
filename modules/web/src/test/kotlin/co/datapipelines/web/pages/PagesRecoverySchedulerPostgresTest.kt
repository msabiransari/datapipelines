package co.datapipelines.web.pages

import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.application.pages.PagesRecoverySweep
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.WorkspacePrefix.State
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.config.PagesRecoveryScheduler
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * A3 (original line 295): the Web scheduler calls Application's bounded sweep after a writer died at each of its crash
 * points, and the inline fence stands on its own while no sweep runs. A death is an [Error]: the writer resolves its
 * reservation after any exception, so only a process that stops leaves one behind.
 */
class PagesRecoverySchedulerPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val workspace = UUID.randomUUID()
    private var now = 0L
    private lateinit var rig: EnrolledWriterRig
    private lateinit var scheduler: PagesRecoveryScheduler

    @BeforeEach
    fun enroll() {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", workspace, "cr-$workspace") shouldBe 1
        rig = EnrolledWriterRig(root, jdbc, transaction)
        scheduler = PagesRecoveryScheduler(PagesRecoverySweep(rig.rules, transaction, jdbc, AGE, clock = { now }))
    }

    @AfterEach
    fun `no witness read held a metadata transaction`() {
        rig.probe.insideTransaction shouldBe 0
    }

    /** The writer's transactions in order; the reservation is taken between INITIALIZE and WRITE, the settlement after READBACK. */
    enum class Death(
        val left: State,
        val swept: State,
        val outcomes: List<String>,
        val applied: Boolean,
    ) {
        /** Membership is witnessed and its marker is not: no reservation to sweep, and a joined scope is never initialized again. */
        BEFORE_INITIALIZE(State.READY, State.READY, emptyList(), false),
        AFTER_INITIALIZE(State.READY, State.READY, emptyList(), false),
        AFTER_RESERVE(State.PENDING, State.READY, listOf("CANCELLED"), false),
        INSIDE_EFFECT(State.PENDING, State.READY, listOf("CANCELLED"), false),
        AFTER_COMMIT(State.PENDING, State.READY, listOf("COMMITTED"), true),
        BEFORE_SETTLE(State.PENDING, State.READY, listOf("COMMITTED"), true),
        AFTER_SETTLE(State.READY, State.READY, listOf("COMMITTED"), true),
    }

    @ParameterizedTest
    @EnumSource(Death::class)
    fun `the scheduler recovers what a first use left at each crash point and nothing else`(death: Death) {
        shouldThrow<Killed> { first(death) }
        rig.transactions.before = {}
        rig.transactions.after = {}
        rig.state(workspace) shouldBe death.left
        // No sweep has run: admission alone decides, before anything is read or reserved.
        val refusal = if (death.left == State.PENDING) PagesErrorCodes.PAGE_UNAVAILABLE else null
        admission(if (death == Death.BEFORE_INITIALIZE) PagesErrorCodes.PAGE_RECOVERY_HOLD else refusal)

        scheduler.sweep()
        withClue("one sighting never recovers") { rig.state(workspace) shouldBe death.left }
        now += AGE.toNanos()
        scheduler.sweep()
        rig.state(workspace) shouldBe death.swept
        rig.outcomes(workspace) shouldBe death.outcomes
        (name() == "After") shouldBe death.applied
        if (death == Death.BEFORE_INITIALIZE) {
            admission(PagesErrorCodes.PAGE_RECOVERY_HOLD)
            return
        }
        admission(null)
        val settled = rig.committed(workspace)
        settled shouldBe death.outcomes.size.toLong()
        write("Next")
        name() shouldBe "Next"
        rig.committed(workspace) shouldBe settled + 1
    }

    @Test
    fun `with the sweep held back a pending workspace refuses every entry until its own writer finishes`() {
        rig.change(workspace)
        atTheWrite {
            repeat(HELD_BACK) {
                now += AGE.toNanos()
                admission(PagesErrorCodes.PAGE_UNAVAILABLE)
            }
            rig.state(workspace) shouldBe State.PENDING
        }
        write("After")
        name() shouldBe "After"
        rig.outcomes(workspace) shouldBe listOf("COMMITTED", "COMMITTED")
        admission(null)
    }

    @Test
    fun `a paused writer whose reservation the scheduler recovered loses without its effect`() {
        rig.change(workspace)
        atTheWrite {
            scheduler.sweep()
            now += AGE.toNanos()
            scheduler.sweep()
            rig.state(workspace) shouldBe State.READY
        }
        shouldThrow<DatapipelinesException> { write("Late") }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        name() shouldBe "Before"
        rig.outcomes(workspace) shouldBe listOf("COMMITTED", "CANCELLED")
        rig.committed(workspace) shouldBe 2L
        admission(null)
    }

    /** One first use that stops at [death]. */
    private fun first(death: Death) {
        var opened = 0
        var closed = 0
        val stop = { at: Death -> if (death == at) throw Killed() }
        rig.transactions.before = {
            when (++opened) {
                INITIALIZE -> stop(Death.BEFORE_INITIALIZE)
                WRITE -> stop(Death.AFTER_RESERVE)
            }
        }
        rig.transactions.after = {
            when (++closed) {
                INITIALIZE -> stop(Death.AFTER_INITIALIZE)
                WRITE -> stop(Death.AFTER_COMMIT)
                READBACK -> stop(Death.BEFORE_SETTLE)
            }
        }
        write("After") { stop(Death.INSIDE_EFFECT) }
        opened shouldBe READBACK
        stop(Death.AFTER_SETTLE)
    }

    /** Runs [pause] after the member's reservation and before its write transaction: the preview is the first one. */
    private fun atTheWrite(pause: () -> Unit) {
        var opened = 0
        rig.transactions.before = {
            if (++opened == 2) {
                rig.transactions.before = {}
                pause()
            }
        }
    }

    /** A read, a design write and a platform write all answer [code], and none of them moves the history. */
    private fun admission(code: String?) {
        val head = rig.head()
        val browser = DesignBrowser(jdbc, true, rig.continuity)
        if (code == null) {
            browser.count(workspace)
            return
        }
        val refused = { error("a refused command reached its effect") }
        val entries =
            mapOf<String, () -> Any?>(
                "read" to { browser.count(workspace) },
                "design" to { rig.writer.mutate(address(), {}) { refused() } },
                "lifecycle" to { rig.writer.lifecycle(workspace, "workspace.write.busy") { refused() } },
            )
        for ((entry, run) in entries) {
            withClue(entry) { shouldThrow<DatapipelinesException> { run() }.code shouldBe code }
        }
        rig.head() shouldBe head
    }

    private fun write(
        name: String,
        then: () -> Unit = {},
    ) {
        rig.writer.mutate(address(), {}) {
            jdbc.update("UPDATE workspaces SET display_name = ? WHERE id = ?", name, workspace) shouldBe 1
            then()
        }
    }

    private fun address() = DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID())

    private fun name(): String? = jdbc.queryForObject("SELECT display_name FROM workspaces WHERE id = ?", String::class.java, workspace)

    /** The process stopped here. */
    private class Killed : Error("the writer's process stopped")

    private companion object {
        val AGE: Duration = Duration.ofSeconds(30)
        const val INITIALIZE = 2
        const val WRITE = 3
        const val READBACK = 4
        const val HELD_BACK = 3
    }
}
