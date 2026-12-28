package co.datapipelines.web.pages

import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WorkspacePrefix.State
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.JdbcTemplate
import java.io.IOException
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** The writer's process stopped here: nothing after this point runs, not even its own recovery. */
internal class WriterKilled : Error("the writer's process stopped")

/** The last durable step of a first use that the crash may still have reached. */
internal enum class Seam { PRE_S1, POST_S1, POST_S2, POST_RESERVE, POST_COMMIT }

/** The writer entries that make a first use. */
internal enum class Caller { MUTATE, STEP, SITE }

/**
 * What is durable right after a crash, read from both stores before anything classifies it, and what follows from it: the
 * answer of every entry until recovery, how many reservations the sweep recovers, and the sequence of the next write.
 */
internal enum class Left(
    val state: State,
    val marker: Pair<Long, Long>?,
    val recorded: Boolean,
    val outcomes: List<String>,
    val refusal: String?,
    val recovered: Int,
    val next: Long,
) {
    NOTHING(State.UNUSED, null, false, emptyList(), null, 0, 1L),
    RECORDED(State.UNUSED, 0L to 0L, true, emptyList(), PagesErrorCodes.PAGE_UNAVAILABLE, 1, 2L),
    JOINED(State.READY, 0L to 0L, true, emptyList(), PagesErrorCodes.PAGE_UNAVAILABLE, 1, 2L),
    RESERVED(State.PENDING, 0L to 0L, true, emptyList(), PagesErrorCodes.PAGE_UNAVAILABLE, 1, 2L),
    CANCELLED(State.READY, 1L to 0L, false, listOf("CANCELLED"), null, 0, 2L),
    COMMITTED(State.PENDING, 1L to 1L, false, listOf("COMMITTED"), PagesErrorCodes.PAGE_UNAVAILABLE, 1, 2L),
    SETTLED(State.READY, 1L to 1L, false, listOf("COMMITTED"), null, 0, 2L),
    ;

    /** The effect is visible exactly when a committed receipt is. */
    val applied get() = "COMMITTED" in outcomes
}

/** What the caller of the crashed first use sees. */
internal sealed interface Reply {
    data class Refused(
        val code: String,
    ) : Reply

    /** The planted failure itself, carrying [suppressed] later ones. */
    data class Thrown(
        val suppressed: Int = 0,
    ) : Reply

    data object Dies : Reply

    /** The committed result. */
    data object Returns : Reply
}

private val UNAVAILABLE = Reply.Refused(PagesErrorCodes.PAGE_UNAVAILABLE)
private val BUSY = Reply.Refused(PagesErrorCodes.SHAPE_RELEASE_BUSY)

/** The metadata transactions of a first use, in order. The membership and the reservation are appended between S1 and S3B. */
private const val S1 = 2
private const val S3B = 3

/** Every way a single writer's first use can stop, each at one seam with one cause. */
internal enum class Cause(
    val seam: Seam,
    val left: Left,
    val reply: Reply,
    val plant: CrashSeams.() -> Unit,
) {
    S1_LOCK_TIMEOUT(Seam.PRE_S1, Left.NOTHING, BUSY, { before(S1) { holdWorkspace() } }),
    WORKSPACE_DELETED(Seam.PRE_S1, Left.NOTHING, Reply.Refused("workspace.not_found"), { before(S1) { deleteWorkspace() } }),
    S1_NOT_ENTERED(Seam.PRE_S1, Left.NOTHING, Reply.Thrown(), { before(S1) { fail(IllegalStateException("no transaction")) } }),
    S1_ROLLED_BACK(Seam.PRE_S1, Left.NOTHING, Reply.Thrown(), { beforeCommit(S1) { fail(rolledBack()) } }),

    S1_REPLY_LOST(Seam.POST_S1, Left.RECORDED, Reply.Thrown(), { afterCommit(S1) { fail(lostReply()) } }),
    DEATH_AFTER_S1(Seam.POST_S1, Left.RECORDED, Reply.Dies, { afterCommit(S1) { throw WriterKilled() } }),
    MEMBERSHIP_IO(Seam.POST_S1, Left.RECORDED, UNAVAILABLE, { append(WitnessKind.MEMBERSHIP) { fail(IOException("no witness")) } }),
    MEMBERSHIP_SQL(Seam.POST_S1, Left.RECORDED, UNAVAILABLE, { append(WitnessKind.MEMBERSHIP) { fail(SQLException("no witness")) } }),
    MEMBERSHIP_BUDGET(Seam.POST_S1, Left.RECORDED, BUSY, { append(WitnessKind.MEMBERSHIP) { moveHead().also { spendBudget() } } }),

    MEMBERSHIP_READBACK_IO(Seam.POST_S2, Left.JOINED, UNAVAILABLE, {
        appended(WitnessKind.MEMBERSHIP) { loseRead(IOException("lost reply")) }
    }),
    MEMBERSHIP_READBACK_SQL(Seam.POST_S2, Left.JOINED, UNAVAILABLE, {
        appended(WitnessKind.MEMBERSHIP) { loseRead(SQLException("lost reply")) }
    }),
    DEATH_AFTER_S2(Seam.POST_S2, Left.JOINED, Reply.Dies, { appended(WitnessKind.MEMBERSHIP) { throw WriterKilled() } }),
    RESERVE_IO(Seam.POST_S2, Left.JOINED, UNAVAILABLE, { append(WitnessKind.RESERVE) { fail(IOException("no witness")) } }),
    RESERVE_BUDGET(Seam.POST_S2, Left.JOINED, BUSY, { append(WitnessKind.RESERVE) { moveHead().also { spendBudget() } } }),
    BUDGET_SPENT_IN_S2(Seam.POST_S2, Left.CANCELLED, BUSY, { appended(WitnessKind.MEMBERSHIP) { spendBudget() } }),

    DEATH_AFTER_RESERVE(Seam.POST_RESERVE, Left.RESERVED, Reply.Dies, { appended(WitnessKind.RESERVE) { throw WriterKilled() } }),
    DEATH_IN_EFFECT(Seam.POST_RESERVE, Left.RESERVED, Reply.Dies, { inEffect { throw WriterKilled() } }),
    RESERVE_REPLY_OUTAGE(Seam.POST_RESERVE, Left.RESERVED, UNAVAILABLE, { appended(WitnessKind.RESERVE) { outage() } }),
    RESERVE_REPLY_LOST(Seam.POST_RESERVE, Left.CANCELLED, UNAVAILABLE, {
        appended(WitnessKind.RESERVE) { loseRead(IOException("lost reply")) }
    }),
    S3B_LOCK_TIMEOUT(Seam.POST_RESERVE, Left.CANCELLED, BUSY, { before(S3B) { holdWorkspace() } }),
    S3B_ROLLED_BACK(Seam.POST_RESERVE, Left.CANCELLED, Reply.Thrown(), { beforeCommit(S3B) { fail(rolledBack()) } }),

    DEATH_BEFORE_SETTLE(Seam.POST_COMMIT, Left.COMMITTED, Reply.Dies, { append(WitnessKind.SETTLE) { throw WriterKilled() } }),
    SETTLE_OUTAGE(Seam.POST_COMMIT, Left.COMMITTED, Reply.Thrown(suppressed = 1), { append(WitnessKind.SETTLE) { outage() } }),
    S3B_REPLY_LOST(Seam.POST_COMMIT, Left.SETTLED, Reply.Returns, { afterCommit(S3B) { fail(lostReply()) } }),
    READS_LOST_AFTER_SETTLE(Seam.POST_COMMIT, Left.SETTLED, Reply.Thrown(suppressed = 1), { appended(WitnessKind.SETTLE) { outage() } }),
    SETTLE_REFUSED_ONCE(Seam.POST_COMMIT, Left.SETTLED, Reply.Returns, {
        append(WitnessKind.SETTLE) { fail(IOException("no witness")) }
    }),
    SETTLE_READBACK_LOST(Seam.POST_COMMIT, Left.SETTLED, Reply.Returns, {
        appended(WitnessKind.SETTLE) { loseRead(IOException("lost reply")) }
    }),
    DEATH_AFTER_SETTLE(Seam.POST_COMMIT, Left.SETTLED, Reply.Dies, { appended(WitnessKind.SETTLE) { throw WriterKilled() } }),
}

private fun rolledBack() = DataAccessResourceFailureException("rolled back")

private fun lostReply() = DataAccessResourceFailureException("the commit reply was lost")

/** One crash, planted on [rig]'s seams. Every seam fires once; [close] ends what outlives the writer's call. */
internal class CrashSeams(
    private val rig: EnrolledWriterRig,
    private val source: DataSource,
    private val jdbc: JdbcTemplate,
    private val workspace: UUID,
    private val clock: SkewedClock,
) : AutoCloseable {
    private var holder: Connection? = null

    /** The failure that was planted, when it has an identity of its own. */
    var planted: Exception? = null
        private set
    var effect: () -> Unit = {}
        private set
    var fired = 0
        private set

    fun before(
        ordinal: Int,
        act: () -> Unit,
    ) {
        rig.transactions.before = numbered(ordinal, act)
    }

    fun beforeCommit(
        ordinal: Int,
        act: () -> Unit,
    ) {
        rig.transactions.beforeCommit = numbered(ordinal, act)
    }

    fun afterCommit(
        ordinal: Int,
        act: () -> Unit,
    ) {
        rig.transactions.afterCommit = numbered(ordinal, act)
    }

    fun append(
        kind: WitnessKind,
        act: () -> Unit,
    ) {
        rig.witness.beforeAppend = once(kind, act)
    }

    fun appended(
        kind: WitnessKind,
        act: () -> Unit,
    ) {
        rig.witness.afterAppend = once(kind, act)
    }

    fun inEffect(act: () -> Unit) {
        effect = { fire(act) }
    }

    fun fail(failure: Exception): Nothing {
        planted = failure
        throw failure
    }

    fun loseRead(failure: Exception) {
        rig.witness.lostRead = failure
    }

    /** No witness call answers until [close]. */
    fun outage() {
        rig.witness.outage = { IOException("the witness is unreachable").also { if (planted == null) planted = it } }
    }

    /** Another workspace of the installation is written, so the next append meets a moved head. */
    fun moveHead() {
        val sibling = UUID.randomUUID()
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Sibling')", sibling, "mv-$sibling")
        rig.change(sibling)
    }

    fun spendBudget() = clock.advance(TimeUnit.SECONDS.toNanos(BUDGET_SECONDS + 1))

    /** Locks the workspace row on another connection, with little of the writer's budget left to wait for it. */
    fun holdWorkspace() {
        val connection = source.connection.also { holder = it }
        connection.autoCommit = false
        connection.prepareStatement("SELECT 1 FROM workspaces WHERE id = ? FOR NO KEY UPDATE").use {
            it.setObject(1, workspace)
            check(it.executeQuery().next())
        }
        clock.advance(TimeUnit.SECONDS.toNanos(BUDGET_SECONDS) - REMAINING_NANOS)
    }

    fun deleteWorkspace() {
        check(jdbc.update("UPDATE workspaces SET is_deleted = TRUE WHERE id = ?", workspace) == 1)
    }

    override fun close() {
        rig.clearSeams()
        holder?.use { it.rollback() }
        holder = null
    }

    private fun numbered(
        ordinal: Int,
        act: () -> Unit,
    ): () -> Unit {
        var seen = 0
        return { if (++seen == ordinal) fire(act) }
    }

    private fun once(
        kind: WitnessKind,
        act: () -> Unit,
    ): (WitnessKind) -> Unit = { if (it == kind && fired == 0) fire(act) }

    private fun fire(act: () -> Unit) {
        fired++
        act()
    }

    companion object {
        const val BUDGET_SECONDS = 4L
        private val REMAINING_NANOS = TimeUnit.MILLISECONDS.toNanos(300)
    }
}

/** The writer's monotonic clock, which a crash can move forward instead of sleeping. */
internal class SkewedClock : () -> Long {
    private var skew = 0L

    fun advance(nanos: Long) {
        skew += nanos
    }

    override fun invoke(): Long = System.nanoTime() + skew
}
