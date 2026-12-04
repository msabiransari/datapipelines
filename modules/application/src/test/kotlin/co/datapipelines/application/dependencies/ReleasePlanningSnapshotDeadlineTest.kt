package co.datapipelines.application.dependencies

import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.DependencyProvider
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.NodeFacts
import co.datapipelines.dependencies.ObjectRequest
import co.datapipelines.dependencies.Outcome
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.ReadIsolation
import co.datapipelines.dependencies.Reference
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.ResolvedIdentity
import co.datapipelines.dependencies.SelectorKind
import co.datapipelines.dependencies.VersionInfo
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionOperations
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * #523 r16 (D67) — `ReleasePlanningWalk.snapshot` runs under the press's own expiry, never a later one: no time left is
 * measured into a new deadline. One clock shared by the press and the walk, a 1-second press, a 20-second family
 * deadline, a synchronous transaction double and a recording provider that notes each entry and the statement bound it
 * was given.
 *
 * The sweep: under a held clock it counts the clock reads `n` the snapshot makes before the provider is first entered;
 * then, for every `k` in `1..n`, a run whose clock jumps to second 2 at read `k` must end with the press's
 * [DeadlineExceeded] (not the family's `metadata_unavailable`) and never enter the provider. Measuring the time left and
 * opening a new deadline of that length (r15's walk) enters the provider at second 2 with a positive bound when the jump
 * falls on the new deadline's own clock read.
 */
class ReleasePlanningSnapshotDeadlineTest {
    private val workspace = UUID.fromString("00000000-0000-4000-8000-0000000016a1")
    private val actor = UUID.fromString("00000000-0000-4000-8000-0000000016a2")
    private val root = ReleaseNodeIdentity(workspace, ReleaseFamily.PIPELINE, "test/root", 1)

    @Test
    fun `the jump sweep - a jump at every clock read before the provider ends as the press's DeadlineExceeded, no provider entered`() {
        val held = Run(jumpAt = null)
        held.snapshot().nodes.size shouldBe 1
        val n = held.readsBeforeEntry
        println("event=promotion.r16.snapshot.sweep held_reads_before_entry=$n entries=${held.entries.size}")
        withClue("the held run enters the provider once, after at least one clock read") {
            held.entries.size shouldBe 1
            n shouldBeGreaterThanOrEqual 1
        }

        val failing =
            (1..n).mapNotNull { k ->
                val run = Run(jumpAt = k)
                val outcome = runCatching { run.snapshot() }.exceptionOrNull()
                val pressEnding = outcome is DeadlineExceeded
                println(
                    "event=promotion.r16.snapshot.sweep k=$k ending=${outcome?.javaClass?.simpleName ?: "graph"} " +
                        "entries=${run.entries.size} bounds=${run.entries.map { it.bound }}",
                )
                val bounds = run.entries.map { it.bound }
                if (pressEnding && run.entries.isEmpty()) null else "k=$k entries=${run.entries.size} bounds=$bounds"
            }
        withClue("zero provider entries and the press's ending at every k in 1..$n; failing: $failing") {
            failing.shouldBeEmpty()
        }
    }

    @Test
    fun `the statement bound - with the clock frozen inside the provider, every bound is at most the press's time left`() {
        val run = Run(jumpAt = null, step = Duration.ofMillis(STEP_MILLIS))

        run.snapshot()

        println("event=promotion.r16.snapshot.bound entries=${run.entries.map { "${it.bound}<=${it.pressLeft}" }}")
        run.entries.size shouldBe 1
        run.entries.forEach { entry ->
            withClue("bound ${entry.bound} against the press's ${entry.pressLeft} at the same frozen instant") {
                (checkNotNull(entry.bound) <= checkNotNull(entry.pressLeft)) shouldBe true
            }
        }
    }

    @Test
    fun `the jump at the family deadline's opening read - the press's DeadlineExceeded, the family's deadline still open`() {
        val run = Run(jumpAt = 1)

        shouldThrow<DeadlineExceeded> { run.snapshot() }

        run.entries.size shouldBe 0
        run.press.expired() shouldBe true
    }

    /** One run: the shared clock, the press's 1-second deadline opened before the snapshot, the recording provider. */
    private inner class Run(
        jumpAt: Int?,
        step: Duration = Duration.ZERO,
    ) {
        val clock = CountingClock(START, jumpAt, step)
        val press: Deadline = Deadline.after(PRESS, clock)
        val entries = ArrayList<Entry>()
        var readsBeforeEntry = -1

        private val provider =
            object : DependencyProvider<String> {
                override fun resolveMany(
                    requests: List<ObjectRequest>,
                    context: ResolveContext,
                ): Map<ObjectRequest, Outcome<String>> {
                    if (readsBeforeEntry < 0) readsBeforeEntry = clock.reads
                    // Frozen from here on: the bound and the press's time left are read at one instant, and the walk's
                    // remaining reads do not spend the press.
                    clock.frozen = true
                    entries += Entry(context.statementBound(), press.remaining())
                    return requests.associateWith { request ->
                        val key = request.address.lookupKey
                        Outcome.Resolved(
                            ResolvedIdentity(FamilyKey.PIPELINE, OwnerScope.Workspace(workspace), key, 1),
                            NodeFacts(key, VersionInfo.Artifact(1), Lifecycle.RELEASED, bodyHash = "hash-$key", currentVersion = 1),
                            key,
                        )
                    }
                }

                override fun outgoing(resolved: Outcome.Resolved<String>): List<Reference> = emptyList()
            }

        private val registry =
            FamilyRegistry(
                listOf(
                    FamilyDescriptor(
                        FamilyKey.PIPELINE,
                        setOf(SelectorKind.EXACT_VERSION),
                        Capabilities.NONE,
                        1,
                        provider,
                        FamilyDescriptor.NO_SAFE_SUMMARY,
                    ),
                ),
            )

        init {
            // The press's own clock read is not the snapshot's: count, and jump, from here.
            clock.reads = 0
            clock.armed = true
        }

        fun snapshot() =
            ReleasePlanningWalk(
                registry,
                ReleaseBounds(),
                TransactionOperations.withoutTransaction(),
                ReadIsolation.NONE,
                ReleasePlanningDeadline.after(FAMILY, clock),
                clock,
            ).snapshot(root, actor, press)
    }

    /** What the provider saw on entry: its statement bound and the press's time left, at one frozen instant. */
    data class Entry(
        val bound: Duration?,
        val pressLeft: Duration?,
    )

    /**
     * The shared clock: it reads [start] (plus [step] per read while not [frozen]). Once [armed], from read [jumpAt] on it
     * reads two seconds later: past the 1-second press, well inside the 20-second family deadline. [reads] counts reads.
     */
    class CountingClock(
        private val start: Instant,
        private val jumpAt: Int?,
        private val step: Duration,
    ) : Clock() {
        var reads = 0
        var frozen = false
        var armed = false
        private var drift = Duration.ZERO

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant {
            reads++
            if (!frozen) drift = drift.plus(step)
            val jumped = armed && jumpAt != null && reads >= jumpAt
            return start.plus(drift).plus(if (jumped) JUMP else Duration.ZERO)
        }
    }

    private companion object {
        const val STEP_MILLIS = 100L
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val PRESS: Duration = Duration.ofSeconds(1)
        val FAMILY: Duration = Duration.ofSeconds(20)
        val JUMP: Duration = Duration.ofSeconds(2)
    }
}
