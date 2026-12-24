package co.datapipelines.mcp

import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.application.configuration.SettingsProjection
import co.datapipelines.calculators.CalculatorRegistry
import co.datapipelines.mcp.docs.ConfigurationReferenceGenerator
import co.datapipelines.mcp.docs.DocArea
import co.datapipelines.mcp.docs.DocSet
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.PipelineErrorCodes
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier

/**
 * Structural assertions over the RENDERED set (the 242a record §5, first row): the generated
 * documents cannot name a world the catalogs do not ship, and the catalogs' contents cannot go
 * undocumented. Replaces `SkillToolsDocDriftTest` and the hand-written `error-codes.md`'s
 * drift: what is a catalog is generated (P5), and the guard runs over what the server SERVES.
 *
 * The two sides are deliberately independent renderings of the surface: the set comes from
 * [DocSetTestSupport.renderedDocSet], the expectations here from `McpToolCatalog`,
 * pipeline-contract §13's own parse (the audit's authority, never the generator's walk),
 * [NodeType] and [CalculatorRegistry].
 */
class DocSetStructureTest {
    private val docSet = DocSetTestSupport.renderedDocSet()

    @Test
    fun `the set is whole - core, eight areas, the narrative references`() {
        docSet.docs.size shouldBeGreaterThan 18
        docSet.core.name shouldBe DocSet.CORE_NAME
        for (area in DocArea.entries) {
            withClue("area ${area.wire} has no documents in the rendered set") {
                docSet.byArea(area).size shouldBeGreaterThan 0
            }
        }
    }

    @Test
    fun `every shipped tool appears exactly once, in its area's tools reference, with its shipped description`() {
        val occurrences = mutableMapOf<String, MutableList<String>>()
        for (tool in McpToolCatalog.NAMES) {
            for (doc in docSet.docs) {
                if (doc.markdown.lineSequence().any { it.trim() == "### `$tool`" }) {
                    occurrences.getOrPut(tool) { mutableListOf() }.add(doc.name)
                }
            }
        }
        val missing = McpToolCatalog.NAMES.filterNot { it in occurrences }
        withClue("tools with no ### heading anywhere in the set") { missing.shouldBeEmpty() }
        val duplicated = occurrences.filterValues { it.size != 1 }
        withClue("tools appearing in more than one document (or twice in one)") { duplicated.keys.shouldBeEmpty() }
        // Each tool lives in its OWN area's reference, and the section carries the shipped
        // description (one line, as the renderer spells it) and the catalogued permission.
        for (tool in McpToolCatalog.NAMES) {
            val area = DocArea.ofTool(tool)
            val docName = occurrences.getValue(tool).single()
            withClue("$tool lands in $docName, not ${area.wire}-tools") {
                docName shouldBe "${area.wire}-tools"
            }
            val doc = docSet.get(docName)
            val description =
                realShippedTools()
                    .first { it.name == tool }
                    .definition
                    .description()
                    .orEmpty()
            withClue("$tool's section does not carry its shipped description") {
                doc.markdown shouldContain oneLine(description)
            }
            val permission = McpToolCatalog.permissionOf(tool)!!.wire
            withClue("$tool's section does not carry its catalogued permission `$permission`") {
                doc.markdown shouldContain "`$permission`"
            }
        }
    }

    @Test
    fun `configuration continuations pack whole entries with all of their public fields`() {
        val category = "Budget check"
        val source = SettingsProjection.of(SettingsCatalogLoader.loadPackagedReference()).take(2)
        val fields =
            source.mapIndexed { index, entry ->
                entry +
                    mapOf(
                        "category" to category,
                        "description" to "Configuration description $index. " + "d".repeat(if (index == 0) 6_600 else 7_800),
                        "example_help" to "Configuration example $index. " + "x".repeat(if (index == 0) 3_300 else 7_800),
                    )
            }
        val configuration = ConfigurationReferenceGenerator.render(fields)
        configuration.sections.single().id shouldBe "budget-check"
        val docs = DocSet(docSet.docs + configuration)
        val get = DocsGetTool { docs }
        val entries = mutableListOf<Pair<String, String>>()
        var section: String? = "budget-check"
        val seen = mutableSetOf<String>()
        while (section != null) {
            check(seen.add(section))
            val part = get.call(McpArguments(mapOf("name" to configuration.name, "section" to section)), McpFixtures.ctx()) as Map<*, *>
            val markdown = part["markdown"] as String
            (markdown.length <= DocSet.BUDGET_CHARS) shouldBe true
            val chunks = markdown.split("\n### ").drop(1)
            chunks.size shouldBe 1
            entries += chunks.map { it.substringBefore('\n').trim('`') to it.substringAfter('\n') }
            section = part["next"] as String?
        }
        seen.toList() shouldBe listOf("budget-check", "budget-check-2")
        entries.map { it.first } shouldBe source.map { it.getValue("key") }
        fields.zip(entries).forEach { (descriptor, entry) ->
            val values =
                entry.second
                    .lineSequence()
                    .filter { it.startsWith("- ") }
                    .map { it.removePrefix("- ") }
                    .associate { it.substringBefore(": ") to it.substringAfter(": ") }
            values.keys shouldBe descriptor.keys - "key"
            values.getValue("description") shouldBe descriptor.getValue("description")
            values.getValue("example_help") shouldBe descriptor.getValue("example_help")
            values.getValue("example").isNotBlank() shouldBe true
            values.getValue("default").isNotBlank() shouldBe true
        }
    }

    @Test
    fun `every catalogued error code appears once in core-error-codes`() {
        val documented = documentedCatalogCodes()
        withClue("the §13 parse yielded almost nothing — the locator or the doc changed") {
            documented.size shouldBeGreaterThan 200
        }
        val doc = docSet.get("core-error-codes")
        val missing = documented.filterNot { "`$it`" in doc.markdown }
        withClue("§13 codes missing from the rendered core-error-codes") { missing.shouldBeEmpty() }
        val duplicated = documented.filter { occurrences(doc.markdown, "`$it`") != 1 }
        withClue("codes appearing more than once in core-error-codes") { duplicated.shouldBeEmpty() }
    }

    @Test
    fun `every node type appears in the node-types narrative`() {
        val doc = docSet.get("pipelines-node-types")
        val missing =
            NodeType.entries
                .map { it.wire }
                .filterNot { wire -> doc.markdown.contains(Regex("(?<![A-Z])$wire(?![A-Z])")) }
        withClue("NodeType values the node-types document does not name — a type was added without prose") {
            missing.shouldBeEmpty()
        }
    }

    @Test
    fun `every calculator kind appears in the calculator catalog`() {
        val doc = docSet.get("pipelines-calculators")
        val missing = CalculatorRegistry.NAMES.filterNot { "## `$it`" in doc.markdown }
        withClue("calculator kinds with no catalog section") { missing.shouldBeEmpty() }
    }

    @Test
    fun `no shipped tool maps to a reserved area`() {
        for (tool in McpToolCatalog.NAMES) {
            val prefix = tool.substringBefore('_')
            withClue("tool $tool maps to reserved prefix '$prefix' — the area is added by the lane that ships it") {
                (prefix in DocArea.RESERVED_PREFIXES) shouldBe false
            }
        }
    }

    /**
     * 242b — the reserved areas are not listed ANYWHERE until the lane that ships the
     * capability adds them: the core's area index lists the seven shipped areas, and no served
     * document may so much as name a reserved one (a stray "scheduling" section would read as
     * a promise the product does not keep). Word-bounded and case-insensitive over every
     * document of the rendered set — narrative AND generated, since a new tool description or
     * catalog row could carry the word too. Falsified at birth: planting the word in a
     * narrative resource turns this red naming the document and line.
     *
     * One allowance, scoped to one quotation (#1127): the error reference quotes the 500 answer's
     * wire sentence exactly, and that sentence ends "when reporting this." In the document
     * [QUOTED_WIRE_DOC] only, that exact quotation is taken out of a line before the line is
     * checked — the rest of that line, every other line and every other document stay checked —
     * and the allowance fails as stale when the quotation is no longer in the document.
     */
    @Test
    fun `no reserved area name appears in any served document`() {
        docSet.docs.size shouldBeGreaterThan 18 // non-vacuity: the scan saw the real set
        val quotingDoc = docSet.docs.singleOrNull { it.name == QUOTED_WIRE_DOC }
        withClue("the allowance is stale: $QUOTED_WIRE_DOC.md no longer quotes $QUOTED_WIRE_SENTENCE") {
            (quotingDoc?.markdown?.contains(QUOTED_WIRE_SENTENCE) ?: false) shouldBe true
        }
        val offenders =
            docSet.docs.flatMap { doc ->
                doc.markdown.lines().mapIndexedNotNull { index, raw ->
                    val line = if (doc.name == QUOTED_WIRE_DOC) raw.replace(QUOTED_WIRE_SENTENCE, "") else raw
                    val hits =
                        DocArea.RESERVED_PREFIXES.filter { reserved ->
                            reservedWordRegex(reserved).containsMatchIn(line)
                        }
                    if (hits.isEmpty()) null else "${doc.name}.md:${index + 1}: ${hits.joinToString()}"
                }
            }
        withClue("reserved area names in the served set — the lane that ships the area adds the name") {
            offenders.shouldBeEmpty()
        }
    }

    /** Word-bounded (dashes excluded from the neighbours), case-insensitive reserved-name match. */
    private fun reservedWordRegex(reserved: String): Regex =
        Regex("(?<![a-z0-9_-])" + Regex.escape(reserved) + "(?![a-z0-9_-])", RegexOption.IGNORE_CASE)

    /**
     * The §13 (and §12) catalog, parsed from pipeline-contract.md with the audit's check-C
     * regex — the INDEPENDENT side of the error-code assertion: the generator walks the
     * constants, this reads the document. Restricted to codes that HAVE a
     * `PipelineErrorCodes` constant (the pipeline-contract drift test already holds that set
     * to §13), which drops the doc's method-call and prose false positives without weakening
     * the guard: a §13 code whose constant the generator's walk misses still has its constant
     * here, so it stays expected and the render goes red.
     */
    private fun documentedCatalogCodes(): Set<String> {
        val text = SpecFiles.read("docs/pipeline-contract.md")
        val parsed =
            Regex(
                "(?<![.\\w-])(?:pipeline|template|datasource|auth|workspace|result|rate_limit|" +
                    "idempotency|type_mapping|mcp|endpoint|mail|lake)\\.[a-z0-9_]+(?:\\.[a-z0-9_*]+)*(?![\\w-])",
            ).findAll(text).map { it.value }.toSet()
        return parsed intersect reflectedConstants()
    }

    /** Every `const val` string of [PipelineErrorCodes] and its nested objects — the walk, stated here. */
    private fun reflectedConstants(): Set<String> {
        val visited = mutableSetOf<Class<*>>()
        val queue = ArrayDeque<Class<*>>(listOf(PipelineErrorCodes::class.java))
        val codes = mutableSetOf<String>()
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!visited.add(current)) continue
            for (field in current.fields) {
                if (field.type == String::class.java && Modifier.isStatic(field.modifiers) && Modifier.isPublic(field.modifiers)) {
                    codes.add(field.get(null) as String)
                }
            }
            for (nested in current.declaredClasses) queue.addLast(nested)
        }
        return codes
    }

    private fun occurrences(
        haystack: String,
        needle: String,
    ): Int = haystack.split(needle).size - 1

    private fun oneLine(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    private companion object {
        /** The one document allowed to quote [QUOTED_WIRE_SENTENCE]: the dashboard error reference. */
        const val QUOTED_WIRE_DOC = "dashboards-errors"

        /** The 500 answer's wire sentence (`ApiExceptionHandler`), quoted exactly — quotes included. */
        const val QUOTED_WIRE_SENTENCE = "\"Something went wrong on our side. Quote the correlation id when reporting this.\""
    }
}
