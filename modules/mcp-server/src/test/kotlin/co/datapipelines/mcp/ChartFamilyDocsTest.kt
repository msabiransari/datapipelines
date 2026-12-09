package co.datapipelines.mcp

import co.datapipelines.visualization.ChartType
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/**
 * #1079 (js-rendered T14, brief A.4-A.5): the three tables that list the chart types hold exactly the fifteen wires
 * of [ChartType.WIRE_VALUES], each once and in its order — the choosing table of the served `dashboards` guide's
 * Charts section, the choosing table of `docs/dashboards.md` §2.1.2, and the descriptor table of `docs/enums.md` §63.
 *
 * Each table is found inside its own section by its header row, and a row is a table line whose first cell is one
 * backticked word, so a wire named elsewhere in the document is no row. A failure names the document and the wire.
 * The guide is read as served (rendered by [DocSetTestSupport]); the two manuals from the tree.
 */
class ChartFamilyDocsTest {
    private val wires = ChartType.WIRE_VALUES
    private val docSet = DocSetTestSupport.renderedDocSet()
    private val docsGet = DocsGetTool { docSet }

    @Test
    fun `the served guide's choosing table has one row per chart type, in the enum's order`() {
        val guide = served("dashboards")
        problems(GUIDE, rows(guide, GUIDE, "## Charts", "\n## ", CHOOSING)).shouldBeEmpty()
    }

    @Test
    fun `the served dashboards guide points to the per-type reference and both can be read whole`() {
        served("dashboards") shouldContain "`dashboards-charts` reference"
        val charts = served("dashboards-charts")
        charts shouldContain "**Five bar forms.**"
        charts shouldContain "**Treemap?**"
    }

    @Test
    fun `the manual's section 2-1-2 choosing table has one row per chart type, in the enum's order`() {
        val manual = SpecFiles.read(MANUAL_PATH)
        problems(MANUAL, rows(manual, MANUAL, "#### 2.1.2 ", "\n#### 2.1.3 ", CHOOSING)).shouldBeEmpty()
    }

    @Test
    fun `the enum reference's section 63 table has one row per chart type, in the enum's order`() {
        val enums = SpecFiles.read(ENUMS_PATH)
        problems(ENUMS, rows(enums, ENUMS, "## 63. `ChartType`", "\n---", DESCRIPTOR)).shouldBeEmpty()
    }

    @Test
    fun `control - a missing, a repeated and a moved row each name the wire and the document`() {
        withClue("non-vacuity: the fifteen types") { wires.size shouldBe FIFTEEN }
        problems(MANUAL, wires - "waterfall") shouldContain "$MANUAL: no row for waterfall"
        problems(MANUAL, wires + "bar") shouldContain "$MANUAL: bar has 2 rows"
        problems(MANUAL, wires + "sunburst") shouldContain "$MANUAL: sunburst is a row but no chart type"
        problems(MANUAL, listOf("line", "bar") + wires.drop(2)) shouldContain
            "$MANUAL: the rows are out of the enum's order at line (row 1)"
        problems(MANUAL, wires).shouldBeEmpty()
    }

    @Test
    fun `control - a table outside its section is not read`() {
        val text = "## 1. Other\n\n$CHOOSING\n|---|---|---|\n| `bar` | a | b |\n\n## 63. `ChartType`\n\nNo table.\n---\n"
        val e = runCatching { rows(text, ENUMS, "## 63. `ChartType`", "\n---", CHOOSING) }.exceptionOrNull()
        withClue("a section without its header row is refused") { (e is AssertionError) shouldBe true }
    }

    private fun served(name: String): String {
        val doc = docsGet.call(McpArguments(mapOf("name" to name)), McpFixtures.ctx()) as Map<*, *>
        doc["name"] shouldBe name
        return doc["markdown"] as String
    }

    /** What is wrong with [found], the rows of [doc]'s table, against the enum: missing, repeated, unknown, order. */
    private fun problems(
        doc: String,
        found: List<String>,
    ): List<String> {
        val out = mutableListOf<String>()
        wires.filter { it !in found }.forEach { out += "$doc: no row for $it" }
        val counts = found.groupingBy { it }.eachCount()
        counts.filterValues { it > 1 }.forEach { (wire, n) -> out += "$doc: $wire has $n rows" }
        found.filter { it !in wires }.distinct().forEach { out += "$doc: $it is a row but no chart type" }
        val known = found.filter { it in wires }.distinct()
        val expected = wires.filter { it in known }
        val at = known.indices.firstOrNull { known[it] != expected[it] }
        if (at != null) out += "$doc: the rows are out of the enum's order at ${known[at]} (row ${at + 1})"
        return out
    }

    private companion object {
        const val FIFTEEN = 15
        const val MANUAL_PATH = "docs/dashboards.md"
        const val ENUMS_PATH = "docs/enums.md"
        const val GUIDE = "the served dashboards guide, Charts"
        const val MANUAL = "docs/dashboards.md §2.1.2"
        const val ENUMS = "docs/enums.md §63"
        const val CHOOSING = "| Type | Choose it to answer | Not when |"
        const val DESCRIPTOR = "| Value | Meaning |"
        val ROW = Regex("""^\| `([a-z0-9_]+)` \|""")

        /**
         * The first cells of the table under [header] inside [doc]'s section from [start] to [end]: the lines after
         * the header and its rule that start with `|`, each a backticked word. No section or no header is a failure.
         */
        fun rows(
            text: String,
            doc: String,
            start: String,
            end: String,
            header: String,
        ): List<String> {
            val from = text.indexOf(start)
            if (from < 0) throw AssertionError("$doc: no section starting '$start'")
            val to = text.indexOf(end, from + start.length).let { if (it < 0) text.length else it }
            val lines = text.substring(from, to).lines()
            val head = lines.indexOfFirst { it.trim() == header }
            if (head < 0) throw AssertionError("$doc: no table with the header '$header' in its section")
            return lines
                .drop(head + 2)
                .takeWhile { it.startsWith("|") }
                .map { line -> wireOf(doc, line) }
        }

        private fun wireOf(
            doc: String,
            line: String,
        ): String = ROW.find(line)?.groupValues?.get(1) ?: throw AssertionError("$doc: a row without a type: $line")
    }
}
