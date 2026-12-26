package co.datapipelines.pages

import co.datapipelines.pages.consumer.PagesApiConsumer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * The A1 read fixture through the public consumer: a successful projected row, then each failure arm with identical
 * diagnostic text, with the live-read decision for a required and an optional binding (Gates decision table). The
 * custodian ruling at a88cf2f9 lines 65 and 109 defines the two authority reasons.
 */
class PagesReadFixtureTest {
    private val diagnostic = "synthetic failure"

    private fun request() =
        ReadRequest(
            workspaceId = PagesFixtures.WORKSPACE,
            purpose = ReadPurpose.SITE_READ,
            pins = listOf(PagesFixtures.pin("pipeline", "people/staff-directory", 3)),
            approvedSources = listOf("source-synthetic"),
            binds = mapOf("job" to null),
            projection = mapOf("name" to "display_name", "title" to "job_title"),
            order = listOf("staff_id"),
            offset = 0,
            rowBound = 21,
            deadlineNanos = 3_000_000_000,
            cancellation = ReadCancellation.NEVER,
            sourceByteBudget = 2_097_152,
            projectedByteBudget = 1_048_576,
        )

    private class Rows(
        rows: List<Map<String, PagesValue?>>,
    ) : ProjectedRows {
        private val remaining = ArrayDeque(rows)
        var closed = false

        override fun next(): Map<String, PagesValue?>? = remaining.removeFirstOrNull()

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `a successful read yields its projected row and renders`() {
        val rows = Rows(listOf(mapOf("name" to PagesValue.Text("موظف"), "title" to PagesValue.Text("مهندس"))))
        val schema = PagesFixtures.DIRECTORY_FACTS.columns.orEmpty()
        val reader = PagesFixtures.Reader(readOutcome = { ReadOutcome.Rows(schema, rows) })

        val decided = PagesApiConsumer.read(reader, request(), required = true)

        decided.arm shouldBe "rows"
        decided.rows.single()["name"] shouldBe PagesValue.Text("موظف")
        decided.decision shouldBe "render"
        rows.closed shouldBe true
    }

    @Test
    fun `zero rows still carry the schema, so a missing order column is visible before any row`() {
        val valid = PagesFixtures.DIRECTORY_FACTS.columns.orEmpty()
        val missing = valid.filterNot { it.name == "staff_id" }
        for ((schema, hasOrder) in listOf(valid to true, missing to false)) {
            val outcome = ReadOutcome.Rows(schema, Rows(emptyList()))
            (outcome.schema.count { it.name == "staff_id" } == 1) shouldBe hasOrder
            PagesApiConsumer.read(PagesFixtures.Reader(readOutcome = { outcome }), request(), required = true).rows shouldBe emptyList()
        }
    }

    @Test
    fun `each failure arm and reason decides the required and the optional binding`() {
        val cases: List<Triple<ReadOutcome, String, String>> =
            listOf(
                Triple(
                    ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, diagnostic),
                    "refuse 500 page.binding_invalid discard=true",
                    "unavailable-block",
                ),
                Triple(
                    ReadOutcome.Permanent(PermanentReason.AUTHORITY_LOST, diagnostic),
                    "refuse 404 page.not_found discard=true",
                    "refuse 404 page.not_found discard=true",
                ),
                Triple(
                    ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, diagnostic),
                    "refuse 503 page.unavailable discard=true",
                    "unavailable-block",
                ),
                Triple(
                    ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, diagnostic),
                    "refuse 503 page.unavailable discard=true",
                    "refuse 503 page.unavailable discard=true",
                ),
                Triple(
                    ReadOutcome.ProjectedBytesExceeded(diagnostic),
                    "refuse 413 page.limit_exceeded discard=true",
                    "refuse 413 page.limit_exceeded discard=true",
                ),
            )
        for ((outcome, required, optional) in cases) {
            val reader = PagesFixtures.Reader(readOutcome = { outcome })
            PagesApiConsumer.read(reader, request(), required = true).decision shouldBe required
            PagesApiConsumer.read(reader, request(), required = false).decision shouldBe optional
        }
        // The arms keep their typed reasons: the consumer reads them from the public result.
        PagesApiConsumer.read(PagesFixtures.Reader(readOutcome = { cases[1].first }), request(), true).reason shouldBe "AUTHORITY_LOST"
        val unavailable = PagesApiConsumer.read(PagesFixtures.Reader(readOutcome = { cases[3].first }), request(), true)
        unavailable.reason shouldBe "AUTHORITY_UNAVAILABLE"
    }

    @Test
    fun `only authority loss is opaque`() {
        val lost = LiveReadPolicy.decide(ReadOutcome.Permanent(PermanentReason.AUTHORITY_LOST, diagnostic), required = false)
        (lost as LiveReadDecision.Refuse).opaque shouldBe true
        val outage = LiveReadPolicy.decide(ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, diagnostic), required = false)
        (outage as LiveReadDecision.Refuse).opaque shouldBe false
    }
}
