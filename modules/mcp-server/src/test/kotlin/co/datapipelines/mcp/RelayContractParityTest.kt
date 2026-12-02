package co.datapipelines.mcp

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import org.junit.jupiter.api.Test
import java.io.File

/**
 * #1120 A.5 and A.6 — the relay contract lives in five places that a host team, an agent, the reference relay and the
 * checking tool each read on their own: the public document `docs/dashboard-relay.md`, the agent's working copy
 * `skill/dashboards-relay.md`, the Node example `examples/dashboard-proxy/proxy.mjs`, the checking tool
 * `examples/dashboard-relay-check/check.mjs`, and the relay table of the error reference `skill/dashboards-errors.md`.
 * Nothing else keeps the copies equal, so this test reads all five and compares the facts a relay is built from: the
 * rule ids, the eight relay codes with their statuses, the three header lists, which rules the tool checks, and the
 * limits. Every mismatch names the item and the two files that disagree.
 *
 * #1125 — the Kotlin/Spring example relay is a sixth copy of the codes, the header lists and the limits: its
 * `RelayContract.kt` and the defaults of its `application.yml` are read and compared the same way.
 *
 * The tool's source can be pointed at a copy with the environment variable [TOOL_OVERRIDE_ENV] — the falsification
 * seam for a plant that must never touch the real tool (#1120 G1).
 */
class RelayContractParityTest {
    private val doc by lazy { Source(DOC, SpecFiles.read(DOC)) }
    private val reference by lazy { Source(REFERENCE, SpecFiles.read(REFERENCE)) }
    private val example by lazy { Source(EXAMPLE, SpecFiles.read(EXAMPLE)) }
    private val errors by lazy { Source(ERRORS, SpecFiles.read(ERRORS)) }
    private val spring by lazy { Source(SPRING_CONTRACT, SpecFiles.read(SPRING_CONTRACT)) }
    private val springSettings by lazy { Source(SPRING_SETTINGS, SpecFiles.read(SPRING_SETTINGS)) }
    private val tool by lazy {
        val override = System.getenv(TOOL_OVERRIDE_ENV)?.takeIf { it.isNotBlank() }
        if (override == null) Source(TOOL, SpecFiles.read(TOOL)) else Source(override, File(override).readText())
    }

    @Test
    fun `the rule ids are R1 to R25, S1 to S6 and H1 to H7, each once, in the document and the reference`() {
        val problems = mutableListOf<String>()
        val docIds = docRuleRows().map { it.id }
        val refIds = referenceRuleIds()
        for ((source, ids) in listOf(doc to docIds, reference to refIds)) {
            ids.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.forEach {
                problems += "rule $it: appears more than once in ${source.name}"
            }
        }
        (EXPECTED_RULES - docIds.toSet()).forEach { problems += "rule $it: missing from ${doc.name}" }
        (docIds.toSet() - EXPECTED_RULES).forEach { problems += "rule $it: ${doc.name} has it, the contract has no such rule" }
        problems += setDiff("rule", doc to docIds.toSet(), reference to refIds.toSet())
        docIds.size shouldBeGreaterThan 0
        withClue("the rule ids disagree:\n${problems.joinToString("\n")}") { problems.shouldBeEmpty() }
    }

    @Test
    fun `the eight relay codes and their statuses agree in all six sources`() {
        val docCodes = docTableRows("| Code | Status | When |").associate { cells -> unticked(cells[0]) to cells[1].trim() }
        val refCodes =
            Regex("`(proxy\\.[a-z_]+)` (\\d{3})")
                .findAll(section(reference.text, "**The relay's codes.**", "\n\n"))
                .associate { it.groupValues[1] to it.groupValues[2] }
        val exampleCodes =
            Regex("\\b(\\d{3}),\\s*\"(proxy\\.[a-z_]+)\"").findAll(example.text).associate { it.groupValues[2] to it.groupValues[1] }
        val springCodes =
            Regex("\\b(\\d{3}),\\s*\"(proxy\\.[a-z_]+)\"").findAll(spring.text).associate { it.groupValues[2] to it.groupValues[1] }
        val toolCodes =
            Regex("\"(proxy\\.[a-z_]+)\":\\s*(\\d{3})")
                .findAll(section(tool.text, "const codes = {", "}"))
                .associate { it.groupValues[1] to it.groupValues[2] }
        val errorCodes =
            section(errors.text, "## The relay's own codes", "\n## ")
                .lines()
                .filter { STATUS_ROW.containsMatchIn(it) }
                .flatMap { row ->
                    val cells = row.split("|")
                    Regex("proxy\\.[a-z_]+").findAll(cells[2]).map { it.value to cells[1].trim() }.toList()
                }.toMap()
        withClue("the document's code table") { docCodes.keys shouldContainAtLeast EIGHT_CODES }
        val problems =
            listOf(reference to refCodes, example to exampleCodes, spring to springCodes, tool to toolCodes, errors to errorCodes)
                .flatMap { (source, codes) -> mapDiff("code", doc to docCodes, source to codes) }
        withClue("the relay codes disagree:\n${problems.joinToString("\n")}") { problems.shouldBeEmpty() }
    }

    @Test
    fun `the headers sent upstream, passed back and set by the relay agree in the document, the reference and both examples`() {
        val rows = docTableRows("| Part | Header | Value | Why |")
        val docLists =
            HEADER_PARTS.associateWith { part ->
                rows.filter { it[0].trim() == part }.associate { header(unticked(it[1])) to value(it[2]) }
            }
        val referenceLists = referenceHeaders()
        val exampleLists = exampleHeaders()
        val springLists = springHeaders()
        val problems =
            HEADER_PARTS.flatMap { part ->
                mapDiff("header ($part)", doc to docLists.getValue(part), reference to referenceLists.getValue(part)) +
                    mapDiff("header ($part)", doc to docLists.getValue(part), example to exampleLists.getValue(part)) +
                    mapDiff("header ($part)", doc to docLists.getValue(part), spring to springLists.getValue(part))
            }
        withClue("the document lists no header for some part") { HEADER_PARTS.filter { docLists.getValue(it).isEmpty() }.shouldBeEmpty() }
        withClue("the header lists disagree:\n${problems.joinToString("\n")}") { problems.shouldBeEmpty() }
    }

    @Test
    fun `every rule the document marks as the tool's has a check in the tool, of the kind it says, and the tool checks no other rule`() {
        val marked = docRuleRows().filter { it.check.startsWith("Tool") }
        val toolRules =
            Regex("\"([RSH]\\d+)\"").findAll(section(tool.text, "const RULE_ORDER = [", "];")).map { it.groupValues[1] }.toSet()
        val subs = SUB_CALL.findAll(tool.text).map { it.groupValues[1] to it.groupValues[3] }.toList()
        val problems = mutableListOf<String>()
        problems += setDiff("tool-checked rule", doc to marked.map { it.id }.toSet(), tool to toolRules)
        for (row in marked.filter { it.id in toolRules }) {
            val statuses = subs.filter { it.first == row.id }.map { it.second }
            val manualLine = row.check.startsWith("Tool, MANUAL line:")
            val kindPresent = if (manualLine) statuses.any { it == "\"MANUAL\"" } else statuses.any { "PASS" in it }
            if (!kindPresent) {
                val kind = if (manualLine) "a MANUAL line" else "a check that can PASS"
                problems += "rule ${row.id}: ${doc.name} says the tool prints $kind, ${tool.name} has none"
            }
        }
        withClue("the tool's rules disagree with the document:\n${problems.joinToString("\n")}") { problems.shouldBeEmpty() }
    }

    @Test
    fun `the limits agree in the document, the reference and both examples' defaults`() {
        val docLimits =
            docTableRows("| Limit | Value | Rule |")
                .mapNotNull { cells ->
                    LIMIT_LABELS[cells[0].trim()]?.let { key -> key to millisOrBytes(cells[1]) }
                }.toMap()
        val text = oneLine(reference.text)
        val referenceLimits =
            LIMIT_PATTERNS
                .mapNotNull { (key, pattern) ->
                    pattern.find(text)?.let { key to millisOrBytes(it.groupValues[1]) }
                }.toMap()
        val exampleLimits =
            EXAMPLE_DEFAULTS
                .mapNotNull { (key, env) ->
                    Regex(
                        "const $env = process\\.env\\.$env \\|\\| \"(\\d+)\"",
                    ).find(example.text)?.let { key to it.groupValues[1].toLong() }
                }.toMap()
        val springLimits =
            EXAMPLE_DEFAULTS
                .mapNotNull { (key, env) ->
                    Regex("\\$\\{$env:(\\d+)}").find(springSettings.text)?.let { key to it.groupValues[1].toLong() }
                }.toMap()
        val toolLimits =
            Regex("r16AtOnce: (\\d+), r16Cap")
                .findAll(tool.text)
                .lastOrNull()
                ?.let { mapOf("close" to it.groupValues[1].toLong()) }
                .orEmpty()
        withClue("the document's limits table") { docLimits.keys shouldContainAtLeast LIMIT_LABELS.values.toSet() }
        val problems =
            mapDiff("limit", doc to docLimits, reference to referenceLimits) +
                mapDiff("limit", doc to docLimits.filterKeys { it in EXAMPLE_DEFAULTS }, example to exampleLimits) +
                mapDiff("limit", doc to docLimits.filterKeys { it in EXAMPLE_DEFAULTS }, springSettings to springLimits) +
                mapDiff("limit", doc to docLimits.filterKeys { it == "close" }, tool to toolLimits)
        withClue("the limits disagree:\n${problems.joinToString("\n")}") { problems.shouldBeEmpty() }
    }

    /**
     * #1120 r2 C1 — the public algorithm and the agent's algorithm are translated by different readers, so they cite the
     * same rules, and that set holds the steps a relay most often leaves out: the preflight (R25), the stream place
     * (R19), the log line on every ending (R24) and the client's files (S2, S4).
     */
    @Test
    fun `the two algorithms cite the same rules, the preflight, the stream place, the log and the files among them`() {
        val docCode = algorithmCode(doc, "## 5. The reference algorithm", "\n## 6.")
        val referenceCode = algorithmCode(reference, "## The algorithm", "\n## ")
        val docIds = ruleIds(docCode)
        val referenceIds = ruleIds(referenceCode)
        val floor =
            listOf(Triple(doc, docCode, docIds), Triple(reference, referenceCode, referenceIds)).flatMap { (source, code, ids) ->
                (ALGORITHM_FLOOR - ids).map { "algorithm rule $it: ${source.name} does not cite it" } +
                    listOfNotNull(
                        "algorithm rule R25: ${source.name} has no OPTIONS step citing it (the preflight)"
                            .takeUnless { PREFLIGHT_STEP.containsMatchIn(code) },
                    )
            }
        val problems = setDiff("algorithm rule", doc to docIds, reference to referenceIds) + floor
        withClue("the two algorithms disagree:\n${problems.joinToString("\n")}") { problems.shouldBeEmpty() }
    }

    /** A.5 — the standing rule's key phrase in every place D4 puts it, so a later edit that drops it is red. */
    @Test
    fun `the standing rule's phrase is in the handshake, the core, the dashboards guide and both relay texts`() {
        val missing = STANDING_RULE_HOMES.filter { path -> STANDING_RULE_PHRASE !in oneLine(SpecFiles.read(path)) }
        withClue("\"$STANDING_RULE_PHRASE\" is missing from: $missing") { missing.shouldBeEmpty() }
    }

    private data class Source(
        val name: String,
        val text: String,
    )

    private data class RuleRow(
        val id: String,
        val check: String,
    )

    /** Every row of the document's rule tables (`| Rule | What … | Why | How to check |`), with its check cell. */
    private fun docRuleRows(): List<RuleRow> =
        doc.text.lines().mapNotNull { line ->
            RULE_ROW.find(line)?.let { match ->
                val cells = line.split("|")
                RuleRow(match.groupValues[1], cells[cells.size - 2].trim())
            }
        }

    /** The rule ids the reference's "The rules" section defines (`R7:`, `H1:` …), in order, repeats kept. */
    private fun referenceRuleIds(): List<String> =
        Regex("(?<![\\w.])([RSH]\\d+):").findAll(section(reference.text, "## The rules", "\n## ")).map { it.groupValues[1] }.toList()

    /** The `text` code blocks of the section of [source] between [from] and [until], joined: the algorithm itself. */
    private fun algorithmCode(
        source: Source,
        from: String,
        until: String,
    ): String = CODE_BLOCK.findAll(section(source.text, from, until)).joinToString("\n") { it.groupValues[1] }

    /** The rule ids cited in [code]. */
    private fun ruleIds(code: String): Set<String> = RULE_ID.findAll(code).map { it.groupValues[1] }.toSet()

    /** The data rows of the document table whose header line is [header], split into cells (the outer bars removed). */
    private fun docTableRows(header: String): List<List<String>> {
        val lines = doc.text.lines()
        val start = lines.indexOfFirst { it.trim() == header }
        require(start >= 0) { "${doc.name} has no table headed $header" }
        return lines.drop(start + 2).takeWhile { it.startsWith("|") }.map {
            it
                .trim()
                .removePrefix("|")
                .removeSuffix("|")
                .split("|")
        }
    }

    /** The reference's three lists: R7's sent headers (before "Nothing else"), R12's passed and set headers. */
    private fun referenceHeaders(): Map<String, Map<String, String?>> {
        val text = oneLine(section(reference.text, "**The request to Datapipelines.**", "**The answer to the browser.**"))
        val sent = ticked(section(text, "R7:", "Nothing else")).associate { header(it) to value(it) }
        val r12 = oneLine(section(reference.text, "- R12:", "\n- R13"))
        val passed = ticked(section(r12, "pass ", "; set ")).associate { header(it) to value(it) }
        val set = ticked(section(r12, "; set ", "; nothing else")).associate { header(it) to value(it) }
        return mapOf(SENT to sent, PASSED to passed, SET to set)
    }

    /** The example's constants: the R7 request header object, `PASS_RESPONSE_HEADERS` and `SET_RUNTIME_HEADERS`. */
    private fun exampleHeaders(): Map<String, Map<String, String?>> {
        val r7 = section(example.text, "// R7: the request headers.", "await relayUpstream(")
        val sent =
            Regex("\"([a-z-]+)\":\\s*(\"([^\"]*)\"|[A-Za-z.]+)").findAll(section(r7, "{", "};")).associate { m ->
                m.groupValues[1] to m.groupValues[3].ifEmpty { null }
            } + Regex("headers\\[\"([a-z-]+)\"\\] = ").findAll(r7).associate { it.groupValues[1] to null }
        val passed =
            Regex("\"([a-z-]+)\"")
                .findAll(section(example.text, "const PASS_RESPONSE_HEADERS = [", "];"))
                .associate { it.groupValues[1] to null }
        val set =
            Regex("\"([a-z-]+)\":\\s*\"([^\"]*)\"")
                .findAll(section(example.text, "const SET_RUNTIME_HEADERS = {", "};"))
                .associate { it.groupValues[1] to it.groupValues[2] }
        return mapOf(SENT to sent, PASSED to passed, SET to set)
    }

    /** The Kotlin example's `RelayContract`: `SENT_UPSTREAM_HEADERS`, `PASS_RESPONSE_HEADERS`, `SET_RUNTIME_HEADERS`. */
    private fun springHeaders(): Map<String, Map<String, String?>> {
        val pair = Regex("\"([a-z-]+)\" to (null|\"([^\"]*)\")")
        val sent =
            pair.findAll(section(spring.text, "val SENT_UPSTREAM_HEADERS", ")\n")).associate { m ->
                m.groupValues[1] to m.groupValues[3].takeIf { m.groupValues[2] != "null" }
            }
        val passed =
            Regex("\"([a-z-]+)\"")
                .findAll(section(spring.text, "val PASS_RESPONSE_HEADERS", ")\n"))
                .associate { it.groupValues[1] to null }
        val set = pair.findAll(section(spring.text, "val SET_RUNTIME_HEADERS", ")\n")).associate { it.groupValues[1] to it.groupValues[3] }
        return mapOf(SENT to sent, PASSED to passed, SET to set)
    }

    /** `A: v` or `A` from a backticked header literal: the lower-case name. */
    private fun header(literal: String): String = literal.substringBefore(":").trim().lowercase()

    /**
     * The fixed value a header carries in the contract, or null when it is copied or generated (`as the browser sent
     * it`, the key, a fresh UUID). A document value cell counts only when it is a single backticked literal.
     */
    private fun value(literal: String): String? =
        when {
            literal.contains(":") && !literal.trim().startsWith("`") -> literal.substringAfter(":").trim()
            literal.trim().matches(Regex("`[^`]+`")) -> unticked(literal)
            else -> null
        }

    private fun ticked(text: String): List<String> = Regex("`([^`]+)`").findAll(text).map { it.groupValues[1] }.toList()

    private fun unticked(cell: String): String = cell.trim().removePrefix("`").removeSuffix("`")

    /** `262,144 bytes` → 262144, `5 s` → 5000, `1,000 ms` → 1000, `1 MiB` → 1048576. */
    private fun millisOrBytes(text: String): Long {
        val match = requireNotNull(Regex("([\\d,]+)\\s*(bytes|ms|s|MiB)").find(text)) { "no limit in '$text'" }
        val number = match.groupValues[1].replace(",", "").toLong()
        return when (match.groupValues[2]) {
            "s" -> number * MILLIS_PER_SECOND
            "MiB" -> number * BYTES_PER_MIB
            else -> number
        }
    }

    private fun section(
        text: String,
        from: String,
        until: String,
    ): String {
        val start = text.indexOf(from)
        require(start >= 0) { "no '$from' in the source text" }
        val end = text.indexOf(until, start + from.length)
        return if (end < 0) text.substring(start) else text.substring(start, end)
    }

    private fun oneLine(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun setDiff(
        item: String,
        a: Pair<Source, Set<String>>,
        b: Pair<Source, Set<String>>,
    ): List<String> =
        (a.second - b.second).map { "$item $it: ${a.first.name} has it, ${b.first.name} does not" } +
            (b.second - a.second).map { "$item $it: ${b.first.name} has it, ${a.first.name} does not" }

    private fun <V> mapDiff(
        item: String,
        a: Pair<Source, Map<String, V>>,
        b: Pair<Source, Map<String, V>>,
    ): List<String> =
        (a.second.keys + b.second.keys).sorted().mapNotNull { key ->
            val left = a.second[key]
            val right = b.second[key]
            when {
                key !in b.second -> "$item $key: ${a.first.name} has it, ${b.first.name} does not"
                key !in a.second -> "$item $key: ${b.first.name} has it, ${a.first.name} does not"
                left != right -> "$item $key: ${a.first.name} says $left, ${b.first.name} says $right"
                else -> null
            }
        }

    private infix fun Set<String>.shouldContainAtLeast(expected: Set<String>) {
        withClue("missing ${expected - this}") { (expected - this).shouldBeEmpty() }
    }

    private companion object {
        const val DOC = "docs/dashboard-relay.md"
        const val REFERENCE = "modules/mcp-server/src/main/resources/skill/dashboards-relay.md"
        const val EXAMPLE = "examples/dashboard-proxy/proxy.mjs"
        const val TOOL = "examples/dashboard-relay-check/check.mjs"
        const val ERRORS = "modules/mcp-server/src/main/resources/skill/dashboards-errors.md"
        const val SPRING_CONTRACT = "examples/dashboard-relay-spring/src/main/kotlin/com/example/dashboardrelay/RelayContract.kt"
        const val SPRING_SETTINGS = "examples/dashboard-relay-spring/src/main/resources/application.yml"

        /** The falsification seam: a path to a copy of the tool that a plant may change (#1120 G1). */
        const val TOOL_OVERRIDE_ENV = "RELAY_PARITY_TOOL"

        const val MILLIS_PER_SECOND = 1_000L
        const val BYTES_PER_MIB = 1_048_576L

        const val SENT = "Sent upstream"
        const val PASSED = "Passed back"
        const val SET = "Set by the relay"
        val HEADER_PARTS = listOf(SENT, PASSED, SET)

        val RULE_ROW = Regex("^\\| ([RSH]\\d+) \\|")

        /** A fenced `text` block (an algorithm), and a rule id inside it (`R25`, `S4`), never part of a longer word. */
        val CODE_BLOCK = Regex("```text\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
        val RULE_ID = Regex("(?<![\\w.])([RSH]\\d+)\\b")

        /** The preflight step: one algorithm line that handles `OPTIONS` and cites R25. */
        val PREFLIGHT_STEP = Regex("^.*\\bOPTIONS\\b.*\\bR25\\b.*$", RegexOption.MULTILINE)

        /** The rules both algorithms must cite (#1120 r2 C1). */
        val ALGORITHM_FLOOR = setOf("R25", "R19", "R24", "S2", "S4")

        /** A subcheck call in the tool: `sub("R14", "R14.frame-latency", <status expression>, …`. */
        val SUB_CALL = Regex("""sub\(\s*"([RSH]\d+)"\s*,\s*([^,]+?)\s*,\s*([^,]+?)\s*,""")
        val STATUS_ROW = Regex("^\\| \\d{3} \\|")

        val EXPECTED_RULES: Set<String> =
            ((1..25).map { "R$it" } + (1..6).map { "S$it" } + (1..7).map { "H$it" }).toSet()

        val EIGHT_CODES =
            setOf(
                "proxy.not_found",
                "proxy.unauthenticated",
                "proxy.body_too_large",
                "proxy.busy",
                "proxy.upstream_unreachable",
                "proxy.upstream_invalid",
                "proxy.upstream_timeout",
                "proxy.failed",
            )

        /** The document's limits table, row label → the limit's key. */
        val LIMIT_LABELS =
            mapOf(
                "Largest POST body" to "body",
                "Connect to Datapipelines" to "connect",
                "Wait for the answer's headers" to "headers",
                "Whole answer, three plain routes" to "answer",
                "Silence on the stream" to "silence",
                "Close upstream after the browser leaves" to "close",
                "Memory one stream may hold" to "memory",
            )

        /** Where the reference states each limit, in its one-line form. */
        val LIMIT_PATTERNS =
            mapOf(
                "body" to Regex("R8:.*? above ([\\d,]+ bytes)"),
                "connect" to Regex("R9:.*? (\\d+ s) to connect"),
                "headers" to Regex("R9:.*?, (\\d+ s) for the answer's headers"),
                "answer" to Regex("R10: the three plain routes have (\\d+ s) for the whole answer"),
                "silence" to Regex("R10:.*? only (\\d+ s) of upstream silence"),
                "close" to Regex("R16: when the browser leaves, close upstream within (\\d+ s)"),
                "memory" to Regex("R18:.*?\\((\\d+ MiB) is ample\\)"),
            )

        /** The example's environment defaults, limit key → the setting's constant. */
        val EXAMPLE_DEFAULTS =
            mapOf(
                "body" to "RELAY_MAX_BODY_BYTES",
                "connect" to "RELAY_CONNECT_MS",
                "headers" to "RELAY_HEADERS_MS",
                "answer" to "RELAY_ANSWER_MS",
                "silence" to "RELAY_SILENCE_MS",
            )

        const val STANDING_RULE_PHRASE = "never proof"

        val STANDING_RULE_HOMES =
            listOf(
                "modules/mcp-server/src/main/resources/mcp/server-instructions.txt",
                "modules/mcp-server/src/main/resources/skill/core.md",
                "modules/mcp-server/src/main/resources/skill/dashboards.md",
                REFERENCE,
                DOC,
            )
    }
}
