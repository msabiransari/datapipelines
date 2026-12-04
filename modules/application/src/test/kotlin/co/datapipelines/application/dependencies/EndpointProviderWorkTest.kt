package co.datapipelines.application.dependencies

import co.datapipelines.application.dependencies.ReleasePlanningSnapshotWorkTest.MutableClock
import co.datapipelines.dependencies.Authority
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.MetadataSnapshot
import co.datapipelines.dependencies.Outcome
import co.datapipelines.dependencies.Purpose
import co.datapipelines.dependencies.ReadIsolation
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pipeline.release.DependencySource
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.pipeline.release.ReleaseNodeStatus
import co.datapipelines.pipeline.release.ReleasePin
import co.datapipelines.pipeline.release.ResolvedNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * r2.6 (promotion-tree-walk R11, #523 r12's rule) — the API family's provider on the planner's walk, now that an API is a
 * promotion root: the REAL [ReleaseSourceProvider] over a stub source that counts its reads and can move the clock while
 * one is in flight; the meter is the walk's own ([WorkMeter.reading] over a [Deadline] on that clock).
 *
 * - Held: a meter that never expires answers exactly what the unmetered call answers, request for request, and the
 *   same references; two units per request (the request, the answer) and one per pin.
 * - Expired before the read: the source is NOT read.
 * - Expired DURING the read: that read returns, and nothing further is started — the next request's read never runs.
 *
 * The extraction pass ([ReleaseSourceProvider.outgoing]) gets no expiry-in-progress control: an API version has exactly
 * ONE pin (`pipeline_version`, `EndpointDependencySource`), so the pass can never hold the meter's 256 elements
 * ([WorkMeter.INTERVAL]); its pins are counted, which the held case asserts.
 */
class EndpointProviderWorkTest {
    private val workspaceId = UUID.randomUUID()
    private val clock = MutableClock(Instant.parse("2026-12-04T00:00:00Z"))

    private fun identity(
        path: String,
        version: Int,
    ) = ReleaseNodeIdentity(workspaceId, ReleaseFamily.ENDPOINT, path, version)

    private val first = identity("/ord/v1/x", 2)
    private val second = identity("/ord/v1/y", 1)
    private val absent = identity("/ord/v1/z", 9)

    /** The stub source: [first] and [second] are stored, each pinning one pipeline release; [absent] is not. */
    private inner class Source(
        private val duringRead: (ReleaseNodeIdentity) -> Unit = {},
    ) : DependencySource {
        val read = mutableListOf<ReleaseNodeIdentity>()

        override fun resolve(identity: ReleaseNodeIdentity): ResolvedNode? {
            read += identity
            duringRead(identity)
            if (identity == absent) return null
            return ResolvedNode(
                identity = identity,
                name = identity.entityId,
                status = ReleaseNodeStatus.RELEASED,
                bodyHash = "h-${identity.entityId}-${identity.version}",
                currentVersion = identity.version,
                pins =
                    listOf(
                        ReleasePin(
                            ReleaseNodeIdentity(workspaceId, ReleaseFamily.PIPELINE, "ord/p", 3),
                            "ord/p",
                            "pipeline_version",
                        ),
                    ),
                entityUuid = UUID.nameUUIDFromBytes(identity.entityId.toByteArray()),
            )
        }
    }

    private fun provider(source: Source) = ReleaseSourceProvider(ReleaseFamily.ENDPOINT, source, StatementCeiling.NONE)

    private val context =
        ResolveContext(
            workspaceId,
            MetadataSnapshot.READ_COMMITTED,
            Purpose.RELEASE_PLANNING,
            Authority.System,
            Deadline.none(),
            ReadIsolation.NONE,
        )

    private val requests = listOf(first, absent, second).map(ReleaseDependencyFamilies::request)

    private fun meter(budget: Duration = Duration.ofHours(1)) = WorkMeter.reading(Deadline.after(budget, clock), FamilyKey.API_ENDPOINT)

    /** A meter that counts every unit and check, and never ends the work. */
    private class Counting : WorkMeter {
        var units = 0
        var checks = 0

        override fun unit() {
            units++
        }

        override fun check() {
            checks++
        }
    }

    @Test
    fun `held - a meter that never expires answers what the unmetered call answers, two units per request and one per pin`() {
        val unmetered = provider(Source()).resolveMany(requests, context)
        val metered = provider(Source()).resolveMany(requests, context, meter())

        metered shouldBe unmetered
        withClue("the floor: the fixture resolves two requests and misses one") {
            unmetered.values.count { it is Outcome.Resolved } shouldBe 2
            unmetered.values.count { it == Outcome.Missing } shouldBe 1
        }

        val counting = Counting()
        val source = Source()
        val counted = provider(source).resolveMany(requests, context, counting)
        counted shouldBe unmetered
        counting.units shouldBe 2 * requests.size
        withClue("one check immediately before and one immediately after each of the three reads") {
            source.read.size shouldBe requests.size
            counting.checks shouldBe 2 * requests.size
        }

        val resolved = unmetered.getValue(requests[0]).shouldBeInstanceOf<Outcome.Resolved<ResolvedNode>>()
        val pins = Counting()
        provider(Source()).outgoing(resolved, pins) shouldBe provider(Source()).outgoing(resolved)
        pins.units shouldBe resolved.body.pins.size
    }

    @Test
    fun `a meter expired before the read - the source is not read`() {
        val source = Source()
        val spent = meter(Duration.ofSeconds(1))
        clock.advance(Duration.ofSeconds(2))

        shouldThrow<DeadlineExceeded> { provider(source).resolveMany(requests, context, spent) }.family shouldBe FamilyKey.API_ENDPOINT
        source.read shouldBe emptyList()
    }

    @Test
    fun `a meter that expires during the read - that read returns and the next one is never started`() {
        val source = Source(duringRead = { if (it == first) clock.advance(Duration.ofSeconds(2)) })
        val expiring = meter(Duration.ofSeconds(1))

        shouldThrow<DeadlineExceeded> { provider(source).resolveMany(requests, context, expiring) }
        source.read shouldBe listOf(first)
    }

    @Test
    fun `the control - the same move with an unmetered call reads every request`() {
        val source = Source(duringRead = { if (it == first) clock.advance(Duration.ofSeconds(2)) })

        provider(source).resolveMany(requests, context, WorkMeter.NONE).size shouldBe requests.size
        source.read shouldBe listOf(first, absent, second)
    }
}
