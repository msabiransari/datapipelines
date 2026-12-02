package co.datapipelines.web.release

import co.datapipelines.application.dependencies.ReleaseDependencyFamilies
import co.datapipelines.application.dependencies.ReleasePlanningDeadline
import co.datapipelines.application.dependencies.ReleasePlanningLimits
import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.ReadIsolation
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionOperations
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * `ReleasePlanningWalk.snapshot` (#523 §B R1): `planned`'s walk returning the raw [co.datapipelines.dependencies.GraphSnapshot]
 * under the SMALLER of its configured deadline and the caller's time left, each statement bounded by the smaller of the
 * statement limit and that; and its two endings by time told apart by the CALLER's deadline — expired → the caller's
 * [DeadlineExceeded]; not expired → the walk's own `<family>.release.metadata_unavailable`. The clock moves
 * [step] seconds per provider read, as in `ReleasePlanningDeadlineTest` (which passes unchanged).
 */
class ReleasePlanningSnapshotTest {
    private val fx = CoordinatorFixture()
    private val t = fx.template("test/t.sql")
    private val c = fx.pipeline("test/c", listOf(t))
    private val a = fx.pipeline("test/a", listOf(c))
    private var step = 0L
    private val bounds = ArrayList<Duration?>()

    /** Time is the number of provider reads so far, times [step] seconds. */
    private val clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = Instant.EPOCH.plusSeconds(step * fx.reads.size)
        }

    @Test
    fun `with time left - the three-node tree with its edges and hashes, a draft dependency a node, not a refusal`() {
        step = 1

        val snapshot = walk(Duration.ofSeconds(30)).snapshot(a, fx.actor, Deadline.after(Duration.ofSeconds(20), clock))

        snapshot.nodes.map { it.bodyHash } shouldContainExactlyInAnyOrder listOf("hash-test/a", "hash-test/c", "hash-test/t.sql")
        snapshot.edges.size shouldBe 2
        snapshot.nodes.single { it.bodyHash == "hash-test/c" }.lifecycle shouldBe Lifecycle.DRAFT
    }

    @Test
    fun `the caller's deadline expires between two provider batches - DeadlineExceeded itself`() {
        step = 3

        shouldThrow<DeadlineExceeded> { walk(Duration.ofSeconds(30)).snapshot(a, fx.actor, Deadline.after(Duration.ofSeconds(5), clock)) }

        fx.reads shouldContainExactly listOf(a, c)
    }

    @Test
    fun `the caller's deadline expires DURING the last batch - DeadlineExceeded itself, never metadata_unavailable`() {
        step = 3
        val root = fx.pipeline("test/one")

        shouldThrow<DeadlineExceeded> {
            walk(
                Duration.ofSeconds(30),
            ).snapshot(root, fx.actor, Deadline.after(Duration.ofSeconds(1), clock))
        }

        fx.reads shouldContainExactly listOf(root)
    }

    @Test
    fun `the walk's own bound wins - configured 2 s, the caller with 20 s left - metadata_unavailable`() {
        step = 1
        val caller = Deadline.after(Duration.ofSeconds(20), clock)

        val refused = shouldThrow<DatapipelinesException> { walk(Duration.ofSeconds(2)).snapshot(a, fx.actor, caller) }

        refused.code shouldBe "pipeline.release.metadata_unavailable"
        caller.expired() shouldBe false
        fx.reads shouldContainExactly listOf(a, c)
    }

    @Test
    fun `the caller's bound wins - configured 30 s, the caller with 1 s left - DeadlineExceeded after 1 s`() {
        step = 3

        shouldThrow<DeadlineExceeded> { walk(Duration.ofSeconds(30)).snapshot(a, fx.actor, Deadline.after(Duration.ofSeconds(1), clock)) }

        fx.reads shouldContainExactly listOf(a)
    }

    @Test
    fun `a statement limit above the time left is cut to the time left - and the limit wins when it is smaller`() {
        walk(
            Duration.ofSeconds(30),
            statementLimit = Duration.ofSeconds(10),
        ).snapshot(a, fx.actor, Deadline.after(Duration.ofSeconds(4), clock))
        bounds.distinct() shouldBe listOf(Duration.ofSeconds(4))

        bounds.clear()
        walk(
            Duration.ofSeconds(30),
            statementLimit = Duration.ofSeconds(2),
        ).snapshot(a, fx.actor, Deadline.after(Duration.ofSeconds(20), clock))
        bounds.distinct() shouldBe listOf(Duration.ofSeconds(2))
    }

    /** The production walk over the fixture's sources, its own deadline [budget]; every statement's bound recorded. */
    private fun walk(
        budget: Duration,
        statementLimit: Duration = ReleasePlanningLimits.DEFAULT.statementTimeout,
    ) = ReleasePlanningWalk(
        ReleaseDependencyFamilies.registry(fx.sources, recording),
        ReleaseBounds(),
        TransactionOperations.withoutTransaction(),
        ReadIsolation.NONE,
        ReleasePlanningDeadline.after(budget, clock),
        clock,
        ReleasePlanningLimits.DEFAULT.copy(statementTimeout = statementLimit),
    )

    private val recording =
        object : StatementCeiling {
            override fun <T> within(
                bound: () -> Duration?,
                read: () -> T,
            ): T {
                bounds += bound()
                return read()
            }
        }
}
