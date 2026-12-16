package co.datapipelines.executor

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** #1288 — bindings go a day after the event record they judge, in bounded batches. */
class ResultReferenceRetentionTest {
    private val now = Instant.parse("2026-12-15T10:00:00Z")

    private class Counting(
        private var rows: Int,
    ) : ResultBindings {
        val cutoffs = mutableListOf<Instant>()

        override fun bindSuccess(
            binding: ExecutionResultBinding,
            success: BoundSuccess,
        ) = error("not a writer")

        override fun locate(executionId: UUID): ResultLocation = ResultLocation.Unbound

        override fun deleteExpiredBefore(
            cutoff: Instant,
            limit: Int,
        ): Int {
            cutoffs += cutoff
            return minOf(limit, rows).also { rows -= it }
        }
    }

    @Test
    fun `the cutoff is the event retention plus a day, and a short batch ends the tick`() {
        val bindings = Counting(rows = 25)

        ResultReferenceRetention(
            bindings,
            eventRetentionDays = 7,
            batchSize = 10,
            clock = Clock.fixed(now, ZoneOffset.UTC),
        ).purgeOnce() shouldBe
            25

        bindings.cutoffs shouldContainExactly List(3) { Instant.parse("2026-12-07T10:00:00Z") }
    }

    @Test
    fun `one tick deletes at most its batches and the next goes on`() {
        val retention = ResultReferenceRetention(Counting(rows = 25), eventRetentionDays = 7, batchSize = 10, maxBatches = 2)

        retention.purgeOnce() shouldBe 20
        retention.purgeOnce() shouldBe 5
    }
}
