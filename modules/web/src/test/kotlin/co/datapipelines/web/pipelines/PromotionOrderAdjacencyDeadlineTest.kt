package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * #523 r11 (R3, R11) — R3's shared graph constructor counts every release while it builds the adjacency, a release with
 * no pin and no lower number included, so BOTH graph operations ([PromotionOrder.unorderable] and [PromotionOrder.steps])
 * stop there in progress at an expired press deadline.
 *
 * [OBJECTS] independent pipelines, one release each and no pin: every release's adjacency is a visit of its EMPTY pin
 * list and nothing else. The test counts those visits itself — each `iterator()` of the one pin list every release
 * shares — independently of the deadline's own counting, and moves the clock past the deadline at visit [MOVE_AT]. The
 * control holds the clock: every list is visited and the operation answers. The witness ends with the standalone
 * refusal, lists left unvisited, within one clock-read interval of the move.
 */
class PromotionOrderAdjacencyDeadlineTest {
    @Test
    fun `the offender graph check - expiry during the adjacency of pinless releases leaves lists unvisited`() {
        val control = Run(moveAt = null)
        control.unorderable() shouldBe null
        control.visits shouldBe OBJECTS

        val witness = Run(moveAt = MOVE_AT)
        val refused = shouldThrow<ApiException> { witness.unorderable() }

        witness.assertStopped("unorderable", refused, control)
    }

    @Test
    fun `the step ordering - the same adjacency, the same stop`() {
        val control = Run(moveAt = null)
        control.steps().size shouldBe OBJECTS
        control.visits shouldBe OBJECTS

        val witness = Run(moveAt = MOVE_AT)
        val refused = shouldThrow<ApiException> { witness.steps() }

        witness.assertStopped("steps", refused, control)
    }

    /** One operation over the fixture, its pin-list visits counted by the test, the clock moved at [moveAt]. */
    private class Run(
        private val moveAt: Int?,
    ) {
        private val clock = MutableClock(START)
        var visits = 0

        /** The one empty pin list every release holds; each visit (an iteration of it) counted. */
        private val pins =
            object : List<PlannedPin> by emptyList() {
                override fun iterator(): Iterator<PlannedPin> {
                    if (++visits == moveAt) clock.advance(PAST_THE_DEADLINE)
                    return emptyList<PlannedPin>().iterator()
                }
            }

        private val objects =
            (0 until OBJECTS).map {
                val name = "acme/p_%05d".format(it)
                val id = "00000000-0000-4000-8000-%012d".format(it)
                PromotionOrder.PlannedObjectReleases(FamilyKey.PIPELINE, id, name, listOf(PlannedRelease(id, 1, "h-$it", name, pins)))
            }

        private val deadline = PromotionPlanDeadline(Deadline.after(Duration.ofSeconds(SECONDS.toLong()), clock), SECONDS)

        fun unorderable(): PromotionOrder.Unorderable? = PromotionOrder.unorderable(objects, deadline)

        fun steps(): List<PlannedStep> = PromotionOrder.steps(objects, deadline)

        fun assertStopped(
            operation: String,
            refused: ApiException,
            control: Run,
        ) {
            println(
                "event=promotion.r11.witness op=adjacency_$operation move_at=$MOVE_AT visited=$visits total=${control.visits} " +
                    "unvisited=${control.visits - visits}",
            )
            withClue("the ONE standalone refusal, exactly") {
                refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
                refused.details shouldBe mapOf("limit" to PromotionRefusals.LIMIT_DEADLINE, "maximum" to SECONDS)
            }
            withClue("the clock moved during the adjacency, with lists left") {
                control.visits shouldBeGreaterThan MOVE_AT + PromotionPlanDeadline.INTERVAL
            }
            withClue("$operation's adjacency left pin lists unvisited: $visits of ${control.visits}") {
                visits shouldBeLessThan control.visits
            }
            withClue("it stopped within one clock-read interval of the move") {
                visits - MOVE_AT shouldBeLessThanOrEqual PromotionPlanDeadline.INTERVAL
            }
        }
    }

    private class MutableClock(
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
        const val OBJECTS = 5000
        const val MOVE_AT = 1000
        const val SECONDS = 20
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val PAST_THE_DEADLINE: Duration = Duration.ofHours(1)
    }
}
