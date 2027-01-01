package co.datapipelines.pages

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReleaseProbeTest {
    private val columns = requireNotNull(PagesFixtures.DIRECTORY_FACTS.columns)
    private val workspace = PagesFixtures.WORKSPACE
    private val candidate = compile(PagesFixtures.DIRECTORY)
    private val incompatible = ProbeRefusal(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, "people")
    private val unavailable = ProbeRefusal(PagesErrorCodes.PAGE_UNAVAILABLE, "people")
    private val overflow = ProbeRefusal(PagesErrorCodes.PAGE_LIMIT_EXCEEDED, "people")

    private fun compile(text: String): CompileResult.Compiled =
        Pages.compiler().compile(PagesFixtures.bytes(text), PagesFixtures.context(DesignOperation.RELEASE)) as CompileResult.Compiled

    private fun row(rank: Long): Map<String, PagesValue?> =
        mapOf("staff_id" to PagesValue.Integral(rank), "name" to PagesValue.Text("Ada"), "title" to PagesValue.Text("Architect"))

    private class ProbeReader(
        private val outcome: (ReadRequest) -> ReadOutcome,
    ) : SourceReader {
        val calls = mutableListOf<ReadRequest>()

        override fun describe(request: DescribeRequest): DescribeOutcome = error("Compile already checked the description")

        override fun read(request: ReadRequest): ReadOutcome {
            calls.add(request)
            return outcome(request)
        }
    }

    private class Cursor(
        private val values: Iterator<Map<String, PagesValue?>>,
    ) : ProjectedRows {
        var closed = false
            private set

        override fun next(): Map<String, PagesValue?>? {
            check(!closed)
            return if (values.hasNext()) values.next() else null
        }

        override fun close() {
            check(!closed)
            closed = true
        }
    }

    @Test
    fun `two bounded reads carry the same deadline and exact overlap with a shrinking projection budget`() {
        val cursors = mutableListOf<Cursor>()
        val reader =
            ProbeReader {
                val cursor = Cursor(listOf(row(it.offset), row(it.offset + 1)).iterator())
                cursors.add(cursor)
                ReadOutcome.Rows(columns, cursor)
            }
        val probe = ReleaseProbe(reader)
        probe.check(workspace, candidate) shouldBe null
        reader.calls.map { it.offset } shouldBe listOf(0L, 1L)
        reader.calls
            .map { it.deadlineNanos }
            .distinct()
            .size shouldBe 1
        val (first, second) = reader.calls
        for (request in reader.calls) {
            request.purpose shouldBe ReadPurpose.PROBE
            request.workspaceId shouldBe workspace
            request.binds["start_row"] shouldBe PagesValue.Integral(request.offset)
            request.binds["fetch_rows"] shouldBe PagesValue.Integral(2L)
            request.rowBound shouldBe 2
            request.pins.toSet() shouldBe candidate.pins.toSet()
            request.order shouldBe listOf("staff_id")
            request.approvedSources.isEmpty() shouldBe true
        }
        (first.projectedByteBudget > second.projectedByteBudget) shouldBe true
        cursors.map { it.closed } shouldBe listOf(true, true)
    }

    @Test
    fun `a partial first slice permits only an empty second slice and a full slice requires overlap`() {
        fun slices(
            first: List<Long>,
            second: List<Long>,
        ): ProbeRefusal? {
            val reader =
                ProbeReader {
                    val keys = if (it.offset == 0L) first else second
                    ReadOutcome.Rows(columns, Cursor(keys.map(::row).iterator()))
                }
            return ReleaseProbe(reader).check(workspace, candidate)
        }
        slices(emptyList(), emptyList()) shouldBe null
        slices(listOf(1), emptyList()) shouldBe null
        slices(listOf(1), listOf(2)) shouldBe incompatible
        slices(listOf(1, 2), emptyList()) shouldBe incompatible
        slices(listOf(1, 2), listOf(3)) shouldBe incompatible
        slices(listOf(1, 2), listOf(2)) shouldBe null
    }

    @Test
    fun `ambiguous schema invalid tuples and projected byte exhaustion close the cursor before another request`() {
        fun refuse(
            rows: List<Map<String, PagesValue?>>,
            schema: List<ColumnFact> = columns,
            budget: Long = 1024L,
            refusal: ProbeRefusal = incompatible,
        ) {
            val cursor = Cursor(rows.iterator())
            val reader = ProbeReader { ReadOutcome.Rows(schema, cursor) }
            ReleaseProbe(reader, projectedBytes = budget).check(workspace, candidate) shouldBe refusal
            cursor.closed shouldBe true
            reader.calls.size shouldBe 1
        }
        refuse(emptyList(), columns + columns.first())
        refuse(emptyList(), columns.dropLast(1))
        refuse(listOf(row(1) - "title"))
        refuse(listOf(row(1) + ("extra" to PagesValue.Text("private"))))
        refuse(listOf(row(1) + ("name" to null)))
        refuse(listOf(row(1) + ("staff_id" to PagesValue.Text("1"))))
        refuse(listOf(row(1) + ("staff_id" to null)))
        refuse(listOf(row(2), row(1)))
        refuse(listOf(row(1), row(1)))
        refuse(listOf(row(1), row(2), row(3)))
        refuse(listOf(row(1)), budget = 1L, refusal = overflow)
    }

    @Test
    fun `upstream refusals retain their categories and neither diagnostics nor extra input can start a second read`() {
        val failures =
            listOf(
                ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, "private") to incompatible,
                ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "private") to unavailable,
                ReadOutcome.ProjectedBytesExceeded("private") to overflow,
            )
        for ((failure, expected) in failures) {
            val reader = ProbeReader { failure }
            ReleaseProbe(reader).check(workspace, candidate) shouldBe expected
            reader.calls.size shouldBe 1
        }
        val closed = ProbeReader { error("Unexpected probe") }
        ReleaseProbe(closed, deadlineMs = 0).check(workspace, candidate) shouldBe unavailable
        val probe = ReleaseProbe(closed)
        probe.check(workspace, candidate, mapOf("title_filter" to "mine")) shouldBe ProbeRefusal(PagesErrorCodes.PAGE_INVALID_REQUEST, null)
        probe.check(workspace, compile(PagesFixtures.staticPage())) shouldBe null
        closed.calls.size shouldBe 0
    }
}
