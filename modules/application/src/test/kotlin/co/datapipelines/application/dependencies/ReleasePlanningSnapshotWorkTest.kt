package co.datapipelines.application.dependencies

import co.datapipelines.dependencies.Authority
import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.Constraint
import co.datapipelines.dependencies.CycleHandling
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.DependencyProvider
import co.datapipelines.dependencies.DependencyWalker
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.MetadataSnapshot
import co.datapipelines.dependencies.NodeFacts
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.ObjectRequest
import co.datapipelines.dependencies.Outcome
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.Purpose
import co.datapipelines.dependencies.ReadIsolation
import co.datapipelines.dependencies.Reference
import co.datapipelines.dependencies.Relationship
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.ResolvedIdentity
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.SelectorKind
import co.datapipelines.dependencies.VersionInfo
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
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
 * #523 r11 (promotion-tree-walk R11) — `ReleasePlanningWalk.snapshot`, the promotion planner's raw tree, ends its
 * IN-MEMORY work at the smaller of its two deadlines, through the REAL walker: the references followed from the memo
 * after the last metadata read, and the snapshot's fingerprint.
 *
 * The tree: one released pipeline whose body names ONE released dependency [REFERENCES] times (each occurrence an edge,
 * §5.1), so after the dependency's one read every further reference is followed from the memo, with no read. The test's
 * own instruments count the work independently of the walk's meter: [Counted.gets] is each reference the walker takes
 * from the root's list (its explicit-stack loop reads them by index), [Counted.constraintReads] each edge whose
 * constraints the fingerprint reads. The clock moves past both deadlines from inside one of the two, after every read.
 * The control holds the clock: the metered snapshot completes, and it is the unmetered walk's snapshot exactly.
 */
class ReleasePlanningSnapshotWorkTest {
    private val workspace = UUID.fromString("00000000-0000-4000-8000-0000000005b1")
    private val actor = UUID.fromString("00000000-0000-4000-8000-0000000005b2")
    private val root = ReleaseNodeIdentity(workspace, ReleaseFamily.PIPELINE, "test/root", 1)

    @Test
    fun `the held clock - the metered snapshot is the unmetered walk's, node for node, edge for edge, the same fingerprint`() {
        val counted = Counted(MutableClock(START), moveAtGet = null, moveAtConstraintRead = null)

        val metered = counted.walk().snapshot(root, actor, Deadline.after(CALLER, counted.clock))
        val unmetered = counted.unmetered()

        withClue("every reference followed and every edge fingerprinted") {
            counted.gets shouldBe REFERENCES
            metered.edges.size shouldBe REFERENCES
        }
        metered.roots shouldBe unmetered.roots
        metered.nodes shouldBe unmetered.nodes
        metered.edges shouldBe unmetered.edges
        metered.diagnostics shouldBe unmetered.diagnostics
        listOf(metered.complete, metered.acyclic, metered.dependencyFirst) shouldBe
            listOf(unmetered.complete, unmetered.acyclic, unmetered.dependencyFirst)
        metered.internalFingerprint shouldBe unmetered.internalFingerprint
        println("event=promotion.r11.snapshot.control gets=${counted.gets} edges=${metered.edges.size} reads=${counted.reads}")
    }

    @Test
    fun `expiry inside the references followed from the memo, after the last read - the caller's DeadlineExceeded, references left`() {
        val control = Counted(MutableClock(START), moveAtGet = null, moveAtConstraintRead = null)
        control.walk().snapshot(root, actor, Deadline.after(CALLER, control.clock))
        val witness = Counted(MutableClock(START), moveAtGet = MOVE_AT, moveAtConstraintRead = null)

        shouldThrow<DeadlineExceeded> { witness.walk().snapshot(root, actor, Deadline.after(CALLER, witness.clock)) }

        println(
            "event=promotion.r11.snapshot.witness op=memo_traversal move_at=$MOVE_AT visited=${witness.gets} " +
                "total=${control.gets} unvisited=${control.gets - witness.gets} reads_at_move=${witness.readsAtMove}",
        )
        withClue("the clock moved after the walk's last metadata read: ${witness.readsAtMove} of ${control.reads}") {
            witness.readsAtMove shouldBe control.reads
            control.gets shouldBeGreaterThan MOVE_AT + WorkMeter.INTERVAL
        }
        withClue("the memo traversal left references unvisited: ${witness.gets} of ${control.gets}") {
            witness.gets shouldBeLessThan control.gets
        }
        withClue("it stopped within one interval of the move") {
            witness.gets - MOVE_AT shouldBeLessThanOrEqual WorkMeter.INTERVAL
        }
        withClue("the fingerprint never started") { witness.constraintReads shouldBe 0 }
    }

    @Test
    fun `expiry inside the snapshot's fingerprint, after the traversal completed - DeadlineExceeded, edges left unhashed`() {
        val control = Counted(MutableClock(START), moveAtGet = null, moveAtConstraintRead = null)
        control.walk().snapshot(root, actor, Deadline.after(CALLER, control.clock))
        val witness = Counted(MutableClock(START), moveAtGet = null, moveAtConstraintRead = MOVE_AT)

        shouldThrow<DeadlineExceeded> { witness.walk().snapshot(root, actor, Deadline.after(CALLER, witness.clock)) }

        println(
            "event=promotion.r11.snapshot.witness op=fingerprint move_at=$MOVE_AT visited=${witness.constraintReads} " +
                "total=${control.constraintReads} unvisited=${control.constraintReads - witness.constraintReads}",
        )
        withClue("the traversal completed in time, every read done") {
            witness.gets shouldBe control.gets
            witness.readsAtMove shouldBe control.reads
            control.constraintReads shouldBeGreaterThan MOVE_AT + WorkMeter.INTERVAL
        }
        withClue("the fingerprint left edges unvisited: ${witness.constraintReads} of ${control.constraintReads}") {
            witness.constraintReads shouldBeLessThan control.constraintReads
        }
        withClue("it stopped within one interval of the move") {
            witness.constraintReads - MOVE_AT shouldBeLessThanOrEqual WorkMeter.INTERVAL
        }
    }

    @Test
    fun `the walk's own bound passing inside the memo traversal, the caller's not - the family's metadata_unavailable`() {
        val witness =
            Counted(MutableClock(START), moveAtGet = MOVE_AT, moveAtConstraintRead = null, by = Duration.ofSeconds(OWN_SECONDS * 2))
        val caller = Deadline.after(PAST_BOTH.multipliedBy(2), witness.clock)

        val refused =
            shouldThrow<DatapipelinesException> { witness.walk(own = Duration.ofSeconds(OWN_SECONDS)).snapshot(root, actor, caller) }

        refused.code shouldBe "pipeline.release.metadata_unavailable"
        caller.expired() shouldBe false
        witness.gets shouldBeLessThan REFERENCES
    }

    /** One run's instruments over the synthetic pipeline family; the clock moves by [by] at the named count. */
    private inner class Counted(
        val clock: MutableClock,
        private val moveAtGet: Int?,
        private val moveAtConstraintRead: Int?,
        private val by: Duration = PAST_BOTH,
    ) {
        var gets = 0
        var constraintReads = 0
        var reads = 0
        var readsAtMove = -1

        private fun move() {
            readsAtMove = reads
            clock.advance(by)
        }

        /** Every edge's constraints: none, and each read of them (the fingerprint's) counted. */
        private val constraints =
            object : List<Constraint> by emptyList() {
                override fun iterator(): Iterator<Constraint> {
                    if (++constraintReads == moveAtConstraintRead) move()
                    return emptyList<Constraint>().iterator()
                }
            }

        private val dependency =
            ObjectRequest(ObjectAddress(FamilyKey.PIPELINE, LookupScope(workspace), "test/dep"), Selector.ExactVersion(1))

        /** The root's references: [REFERENCES] occurrences of [dependency]; the walker's indexed reads counted. */
        private val references =
            object : AbstractList<Reference>() {
                private val occurrence = Reference(dependency, Relationship.CHILD_PIPELINE, "steps", constraints)
                override val size: Int = REFERENCES

                override fun get(index: Int): Reference {
                    if (++gets == moveAtGet) move()
                    return occurrence
                }

                override fun iterator(): Iterator<Reference> = List(REFERENCES) { occurrence }.iterator()
            }

        private val provider =
            object : DependencyProvider<String> {
                override fun resolveMany(
                    requests: List<ObjectRequest>,
                    context: ResolveContext,
                ): Map<ObjectRequest, Outcome<String>> {
                    reads++
                    return requests.associateWith { request ->
                        val key = request.address.lookupKey
                        Outcome.Resolved(
                            ResolvedIdentity(FamilyKey.PIPELINE, OwnerScope.Workspace(workspace), key, 1),
                            NodeFacts(key, VersionInfo.Artifact(1), Lifecycle.RELEASED, bodyHash = "hash-$key", currentVersion = 1),
                            key,
                        )
                    }
                }

                override fun outgoing(resolved: Outcome.Resolved<String>): List<Reference> =
                    if (resolved.body == root.entityId) references else emptyList()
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

        private val bounds = ReleaseBounds(maxEdges = REFERENCES * 2)

        /** The production snapshot walk over the synthetic family, its own deadline [own] after the clock's now. */
        fun walk(own: Duration = OWN): ReleasePlanningWalk =
            ReleasePlanningWalk(
                registry,
                bounds,
                TransactionOperations.withoutTransaction(),
                ReadIsolation.NONE,
                ReleasePlanningDeadline.after(own, clock),
                clock,
            )

        /** The same walk, unmetered and unbounded: what the planner's snapshot must equal. */
        fun unmetered(): GraphSnapshot {
            val before = Triple(gets, constraintReads, reads)
            return DependencyWalker(registry, ReleaseGraphLimits.of(bounds), clock, CycleHandling.STOP)
                .walk(
                    listOf(ReleaseDependencyFamilies.request(root)),
                    ResolveContext(
                        workspace,
                        MetadataSnapshot.SINGLE_REPEATABLE_READ,
                        Purpose.RELEASE_PLANNING,
                        Authority.Member(actor),
                        Deadline.none(),
                        ReadIsolation.NONE,
                    ),
                ).also {
                    gets = before.first
                    constraintReads = before.second
                    reads = before.third
                }
        }
    }

    class MutableClock(
        private var now: Instant,
    ) : Clock() {
        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        const val REFERENCES = 6000
        const val MOVE_AT = 1000
        const val OWN_SECONDS = 30L
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val OWN: Duration = Duration.ofSeconds(OWN_SECONDS)
        val CALLER: Duration = Duration.ofSeconds(20)
        val PAST_BOTH: Duration = Duration.ofHours(1)
    }
}
