import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File

/**
 * #1147 — the lint's limits are written where a lane reads them before it writes code: the table of
 * `DEVELOPMENT.md` §10.0 and the short list of `AGENTS.md`'s section "Lint before the lane check". This
 * test keeps both from going stale silently:
 *  - every limit of `config/detekt/detekt.yml` — a `key: <integer>` under a rule under a ruleset, whatever
 *    the key is called — is a row of the table with the same number;
 *  - every other line of that file that still holds a digit after its comment is dropped is red, unless it
 *    has a plain integer at a path in [ALLOWED]: a number written in a shape [LimitsReader] does not read (quoted,
 *    in braces, through an anchor, on the next line) is refused, never skipped. The reader's own rows are
 *    the factory test below;
 *  - every row whose source says `detekt.yml` names a setting the file has, and no row sourced from the
 *    default names one the file overrides;
 *  - the detekt and ktlint versions the table names are the pinned ones. The default-sourced rows were read
 *    from the pinned detekt jar, which is not on this test's classpath: an upgrade turns this red, and its
 *    message says how to re-read them;
 *  - a parse that finds nothing is red (at least [MIN_SETTINGS] settings and [MIN_ROWS] rows);
 *  - `AGENTS.md`'s section carries each rule it names with that rule's number from the table.
 *
 * The three documents are declared inputs of buildSrc's test task, so editing one of them alone re-runs it;
 * the class is registered in `GUARDS[":buildSrc"]` (scripts/pregate-plan-lib.sh), so every lane check runs it.
 */
class LintLimitsDocTest {
    private val repoRoot: File
        get() =
            File(requireNotNull(System.getProperty("repo.catalog")) { "repo.catalog not set — run via buildSrc's test task" })
                .parentFile
                .parentFile

    /** One row of the §10.0 table: the rule, the detekt keys it covers, the limit and where the limit comes from. */
    private data class Row(
        val rule: String,
        val settings: List<String>,
        val limit: Int,
        val source: String,
    )

    private data class Setting(
        val rule: String,
        val key: String,
        val value: Int,
    )

    private fun read(path: String): String = repoRoot.resolve(path).readText()

    private fun section(
        text: String,
        heading: String,
    ): List<String> =
        text
            .lines()
            .dropWhile { !it.startsWith(heading) }
            .drop(1)
            .takeWhile { !it.startsWith("## ") && !it.startsWith("### ") }

    /** What [LimitsReader] found: the limits it read, the lines it refused, and the [ALLOWED] paths a line used. */
    private data class Reading(
        val settings: List<Setting>,
        val problems: List<String>,
        val allowedUsed: Set<String>,
    )

    /**
     * The reader of `detekt.yml`'s limits. Not a YAML parser, and safe because it refuses what it cannot read:
     *  - a `#` at the start of a line or after a blank, outside a quoted scalar, starts a comment (dropped first);
     *  - structure is relative indentation: a key line closes every open mapping indented as deep as it or
     *    deeper, and a key line with no value opens one; any other line (a list item) closes nothing;
     *  - a limit is `key: <integer>` (no quotes, sign only `-`, no leading zero) with exactly a ruleset and a
     *    rule (a capitalised name) open, for any key name;
     *  - any other line that holds a digit is a problem unless it has a plain integer at a path in [allowed];
     *  - a ruleset, a rule or a rule's key read a second time is a problem: parsers disagree on which one wins.
     */
    private class LimitsReader(
        private val allowed: Set<String>,
    ) {
        private val open = ArrayDeque<Pair<Int, String>>()
        private val seen = mutableSetOf<String>()
        private val settings = mutableListOf<Setting>()
        private val problems = mutableListOf<String>()
        private val allowedUsed = mutableSetOf<String>()

        fun read(text: String): Reading {
            text.lines().forEachIndexed { index, raw ->
                val line = withoutComment(raw).trimEnd()
                if (line.isNotBlank()) line(index + 1, line)
            }
            return Reading(settings.toList(), problems.toList(), allowedUsed.toSet())
        }

        private fun line(
            number: Int,
            line: String,
        ) {
            val body = line.trim()
            val indent = line.length - line.trimStart(' ').length
            val key = KEY_LINE.matchEntire(body)
            val name = key?.groupValues?.get(1)
            if (name != null) {
                while (open.isNotEmpty() && open.last().first >= indent) open.removeLast()
            }
            val path = (open.map { it.second } + listOfNotNull(name)).joinToString(".")
            if (name != null && open.size <= 2 && !seen.add(path)) {
                problems += "line $number ($path): `$body` — read a second time; YAML readers disagree on which one wins"
            }
            val value = key?.groups?.get(2)?.value
            if (name != null && value == null) open.addLast(indent to name)
            if (name == null || value == null || !setting(name, value)) refuseDigits(number, body, path, value)
        }

        /** A limit: `key: <integer>` with exactly a ruleset and a rule open. */
        private fun setting(
            key: String,
            value: String,
        ): Boolean {
            val rule =
                open
                    .takeIf { it.size == 2 }
                    ?.last()
                    ?.second
                    ?.takeIf { RULE_NAME.matches(it) }
            val number = value.takeIf { INTEGER.matches(it) }?.toIntOrNull()
            if (rule == null || number == null) return false
            settings += Setting(rule, key, number)
            return true
        }

        /** An allowlisted number must be plain so a rule cannot inherit it through a YAML alias. */
        private fun refuseDigits(
            number: Int,
            body: String,
            path: String,
            value: String?,
        ) {
            when {
                body.none { it.isDigit() } -> Unit
                path in allowed && value?.matches(INTEGER) == true -> allowedUsed += path
                else -> problems += "line $number (${path.ifEmpty { "top level" }}): `$body`"
            }
        }

        private fun withoutComment(line: String): String {
            var quote: Char? = null
            line.forEachIndexed { i, c ->
                when {
                    quote != null -> if (c == quote) quote = null
                    c == '\'' || c == '"' -> quote = c
                    c == '#' && (i == 0 || line[i - 1] == ' ' || line[i - 1] == '\t') -> return line.substring(0, i)
                }
            }
            return line
        }
    }

    private fun limits(): Reading = LimitsReader(ALLOWED.keys).read(read(DETEKT_CONFIG))

    private fun settings(): List<Setting> = limits().settings

    private fun limitsSection(): List<String> = section(read(DEVELOPMENT), LIMITS_HEADING)

    private fun rows(): List<Row> =
        limitsSection().filter { it.startsWith("|") }.mapNotNull { line ->
            val cells =
                line
                    .trim()
                    .removePrefix("|")
                    .removeSuffix("|")
                    .split("|")
                    .map { it.trim() }
            val rule =
                cells
                    .firstOrNull()
                    ?.let { BACKTICKED.matchEntire(it) }
                    ?.groupValues
                    ?.get(1)
            val limit = cells.getOrNull(LIMIT_CELL)?.toIntOrNull()
            val source = cells.getOrNull(SOURCE_CELL)
            if (rule != null && limit != null && source != null) {
                Row(rule, BACKTICKED.findAll(cells[SETTINGS_CELL]).map { it.groupValues[1] }.toList(), limit, source)
            } else {
                null
            }
        }

    @Test
    fun `every numeric setting of the detekt configuration is in its rule's row with the same number`() {
        val rows = rows()
        val problems =
            settings().mapNotNull { setting ->
                val row = rows.firstOrNull { it.rule == setting.rule && setting.key in it.settings }
                when {
                    row == null -> {
                        "${setting.rule}: $DETEKT_CONFIG sets ${setting.key}=${setting.value}; the table has no row for it"
                    }

                    row.limit != setting.value -> {
                        "${setting.rule}: $DETEKT_CONFIG sets ${setting.key}=${setting.value}; the table says ${row.limit}"
                    }

                    else -> {
                        null
                    }
                }
            }
        assertEquals(emptyList<String>(), problems, "$DEVELOPMENT §10.0 disagrees with $DETEKT_CONFIG")
    }

    @Test
    fun `every row's source names a setting the detekt configuration has, or one it leaves at the default`() {
        val configured = settings().map { it.rule to it.key }.toSet()
        val problems =
            rows().flatMap { row ->
                val fromFile = DETEKT_FILE_NAME in row.source
                row.settings.mapNotNull { key ->
                    val inFile = (row.rule to key) in configured
                    when {
                        fromFile && !inFile -> "${row.rule}: the table sources $key from $DETEKT_FILE_NAME, which does not set it"
                        !fromFile && inFile -> "${row.rule}: the table calls $key a default, but $DETEKT_FILE_NAME sets it"
                        else -> null
                    }
                }
            }
        assertEquals(emptyList<String>(), problems, "$DEVELOPMENT §10.0's source column disagrees with $DETEKT_CONFIG")
    }

    @Test
    fun `the versions the table was read at are the pinned detekt and ktlint versions`() {
        val text = limitsSection().joinToString("\n")
        val detekt = DETEKT_IN_DOC.find(text)?.groupValues?.get(1)
        val ktlint = KTLINT_IN_DOC.find(text)?.groupValues?.get(1)
        val pinnedDetekt = CATALOG_DETEKT.find(read(CATALOG))?.groupValues?.get(1)
        val pinnedKtlint = PLUGIN_KTLINT.find(read(CONVENTIONS))?.groupValues?.get(1)
        val reread = "re-read the default limits from the new jar: $REREAD_COMMAND, then correct the table and this sentence"
        assertEquals(pinnedDetekt, detekt, "detekt: $DEVELOPMENT §10.0 names $detekt, $CATALOG pins $pinnedDetekt — $reread")
        assertEquals(pinnedKtlint, ktlint, "ktlint: $DEVELOPMENT §10.0 names $ktlint, $CONVENTIONS pins $pinnedKtlint — $reread")
    }

    @Test
    fun `the parse is not vacuous - it finds the settings and the table rows`() {
        val settings = settings()
        val rows = rows()
        assertTrue(settings.size >= MIN_SETTINGS, "only ${settings.size} numeric settings read from $DETEKT_CONFIG — is the parse wrong?")
        assertTrue(rows.size >= MIN_ROWS, "only ${rows.size} rows read under '$LIMITS_HEADING' in $DEVELOPMENT — heading renamed?")
    }

    @Test
    fun `every number in the detekt configuration is a limit the table can be compared with, and every allowlist entry is used`() {
        val reading = limits()
        val ways =
            "write the number as `key: <integer>`. For a rule limit, put it under its rule. " +
                "For another number, add its path and reason to ALLOWED in LintLimitsDocTest."
        assertEquals(emptyList<String>(), reading.problems, "$DETEKT_CONFIG holds numbers this test cannot read — $ways")
        assertEquals(emptySet<String>(), ALLOWED.keys - reading.allowedUsed, "ALLOWED entries no line of $DETEKT_CONFIG uses — remove them")
    }

    /** One row of the reader's own table: a text, the limits it must read, and the line it must refuse (or none). */
    private data class ReaderRow(
        val id: String,
        val text: String,
        val settings: List<Setting>,
        val refusedLine: Int?,
        val allowed: Set<String> = ALLOWED.keys,
    )

    @TestFactory
    fun `the reader reads each limit as a YAML parser does, or refuses the line`(): List<DynamicTest> =
        READER_ROWS.map { row -> DynamicTest.dynamicTest(row.id) { checkReaderRow(row) } }

    private fun checkReaderRow(row: ReaderRow) {
        val reading = LimitsReader(row.allowed).read(row.text)
        assertEquals(row.settings, reading.settings, "${row.id}: the limits read")
        val line = row.refusedLine
        if (line == null) {
            assertEquals(emptyList<String>(), reading.problems, "${row.id}: lines refused")
        } else {
            val named = reading.problems.any { it.startsWith("line $line (") }
            assertTrue(named, "${row.id}: no problem names line $line: ${reading.problems}")
        }
    }

    @Test
    fun `AGENTS md names each rule it lists with the table's number for that rule`() {
        val numbers = rows().groupBy({ it.rule }, { it.limit })
        val pairs =
            section(read(AGENTS), AGENTS_HEADING).flatMap { line ->
                BACKTICKED
                    .findAll(line)
                    .mapNotNull { match ->
                        val rule = match.groupValues[1]
                        val allowed = numbers[rule] ?: return@mapNotNull null
                        val written =
                            FIRST_NUMBER
                                .find(line, match.range.last + 1)
                                ?.groupValues
                                ?.get(1)
                                ?.toInt()
                        Triple(rule, written, allowed)
                    }.toList()
            }
        val problems =
            pairs.mapNotNull { (rule, written, allowed) ->
                if (written in allowed) null else "$rule: $AGENTS says $written, $DEVELOPMENT §10.0 says ${allowed.joinToString(" or ")}"
            }
        assertEquals(emptyList<String>(), problems, "$AGENTS '$AGENTS_HEADING' disagrees with the limits table")
        assertTrue(pairs.size >= MIN_AGENTS_PAIRS, "only ${pairs.size} rule-and-number pairs read under '$AGENTS_HEADING' in $AGENTS")
    }

    private companion object {
        const val DEVELOPMENT = "DEVELOPMENT.md"
        const val AGENTS = "AGENTS.md"
        const val DETEKT_FILE_NAME = "detekt.yml"
        const val DETEKT_CONFIG = "config/detekt/$DETEKT_FILE_NAME"
        const val CATALOG = "gradle/libs.versions.toml"
        const val CONVENTIONS = "buildSrc/src/main/kotlin/CommonConventionsPlugin.kt"
        const val LIMITS_HEADING = "### 10.0 "
        const val AGENTS_HEADING = "## Lint before the lane check"
        const val REREAD_COMMAND =
            "unzip -p \"\$(find ~/.gradle/caches/modules-2 -name 'detekt-core-<version>.jar' | head -1)\" default-detekt-config.yml"
        const val SETTINGS_CELL = 1
        const val LIMIT_CELL = 2
        const val SOURCE_CELL = 3
        const val MIN_SETTINGS = 6
        const val MIN_ROWS = 10
        const val MIN_AGENTS_PAIRS = 6

        val KEY_LINE = Regex("""([A-Za-z][A-Za-z0-9_-]*):(?:[ \t]+(.*))?""")
        val RULE_NAME = Regex("""[A-Z][A-Za-z]+""")
        val INTEGER = Regex("""0|-?[1-9][0-9]*""")

        /** Paths whose digits are not a rule's limit, each with the reason; an entry no line uses is red. */
        val ALLOWED = mapOf("build.maxIssues" to "the build's issue budget, not a rule's limit")

        /** The reader's own rows: each text is read as `detekt.yml` would be; a red names its row. */
        val READER_ROWS =
            listOf(
                ReaderRow(
                    "R1 a limit under its rule",
                    """
                    complexity:
                      LongMethod:
                        threshold: 61
                    """.trimIndent(),
                    listOf(Setting("LongMethod", "threshold", 61)),
                    null,
                ),
                ReaderRow(
                    "R2 a comment after the number",
                    """
                    complexity:
                      LongMethod:
                        threshold: 61 # revised limit
                    """.trimIndent(),
                    listOf(Setting("LongMethod", "threshold", 61)),
                    null,
                ),
                ReaderRow(
                    "R3 the key indented six spaces",
                    """
                    complexity:
                      LongMethod:
                          threshold: 61
                    """.trimIndent(),
                    listOf(Setting("LongMethod", "threshold", 61)),
                    null,
                ),
                ReaderRow(
                    "R4 a comment on the rule line",
                    """
                    complexity:
                      LargeClass:
                        threshold: 620
                      LongMethod: # shorter
                        threshold: 61
                    """.trimIndent(),
                    listOf(Setting("LargeClass", "threshold", 620), Setting("LongMethod", "threshold", 61)),
                    null,
                ),
                ReaderRow(
                    "R5 a rule at four spaces, its key at eight",
                    """
                    complexity:
                        LongMethod:
                            threshold: 61
                    """.trimIndent(),
                    listOf(Setting("LongMethod", "threshold", 61)),
                    null,
                ),
                ReaderRow(
                    "R6 a key no list names",
                    """
                    complexity:
                      LoopWithTooManyJumpStatements:
                        maxJumpCount: 2
                    """.trimIndent(),
                    listOf(Setting("LoopWithTooManyJumpStatements", "maxJumpCount", 2)),
                    null,
                ),
                ReaderRow(
                    "R7 a hash inside quotes",
                    """
                    complexity:
                      LongMethod:
                        note: 'a # b'
                        threshold: 61
                    """.trimIndent(),
                    listOf(Setting("LongMethod", "threshold", 61)),
                    null,
                ),
                ReaderRow(
                    "R8 list items at the key indentation",
                    """
                    complexity:
                      ForbiddenImport:
                        imports:
                        - value: 'a.b'
                          reason: 'x'
                        - value: 'c.d'
                          reason: 'y'
                        active: true
                      LongMethod:
                        threshold: 61
                    """.trimIndent(),
                    listOf(Setting("LongMethod", "threshold", 61)),
                    null,
                ),
                ReaderRow(
                    "R9 a quoted number",
                    """
                    complexity:
                      LongMethod:
                        threshold: "61"
                    """.trimIndent(),
                    emptyList(),
                    3,
                ),
                ReaderRow(
                    "R10 a quoted key",
                    """
                    complexity:
                      LongMethod:
                        "threshold": 61
                    """.trimIndent(),
                    emptyList(),
                    3,
                ),
                ReaderRow(
                    "R11 a flow mapping",
                    """
                    complexity:
                      LongMethod: {threshold: 61}
                    """.trimIndent(),
                    emptyList(),
                    2,
                ),
                ReaderRow(
                    "R12 an anchor and its alias",
                    """
                    complexity:
                      LongMethod:
                        threshold: &n 61
                      LargeClass:
                        threshold: *n
                    """.trimIndent(),
                    emptyList(),
                    3,
                ),
                ReaderRow(
                    "R13 a hexadecimal number",
                    """
                    complexity:
                      LongMethod:
                        threshold: 0x3D
                    """.trimIndent(),
                    emptyList(),
                    3,
                ),
                ReaderRow(
                    "R14 a leading zero",
                    """
                    complexity:
                      LongMethod:
                        threshold: 061
                    """.trimIndent(),
                    emptyList(),
                    3,
                ),
                ReaderRow(
                    "R15 a rule twice in one ruleset",
                    """
                    complexity:
                      LongMethod:
                        threshold: 61
                      LongMethod:
                        threshold: 61
                    """.trimIndent(),
                    listOf(Setting("LongMethod", "threshold", 61), Setting("LongMethod", "threshold", 61)),
                    4,
                ),
                ReaderRow(
                    "R16 the number on the next line",
                    """
                    complexity:
                      LongMethod:
                        threshold:
                          61
                    """.trimIndent(),
                    emptyList(),
                    4,
                ),
                ReaderRow(
                    "R17 a digit inside a pattern",
                    """
                    complexity:
                      ClassNaming:
                        classPattern: '[A-Z][a-zA-Z0-9]*'
                    """.trimIndent(),
                    emptyList(),
                    3,
                ),
                ReaderRow(
                    "R18 build.maxIssues is allowlisted",
                    """
                    build:
                      maxIssues: 0
                    """.trimIndent(),
                    emptyList(),
                    null,
                ),
                ReaderRow(
                    "R18 build.maxIssues with an empty allowlist",
                    """
                    build:
                      maxIssues: 0
                    """.trimIndent(),
                    emptyList(),
                    2,
                    allowed = emptySet(),
                ),
                ReaderRow(
                    "R19 an anchor on the issue budget can supply a rule limit",
                    """
                    build:
                      maxIssues: &budget 0
                    complexity:
                      LongMethod:
                        threshold: *budget
                    """.trimIndent(),
                    emptyList(),
                    2,
                ),
            )
        val BACKTICKED = Regex("""`([A-Za-z]+)`""")
        val FIRST_NUMBER = Regex("""(\d+)""")
        val DETEKT_IN_DOC = Regex("""detekt `([0-9][0-9.]*)`""")
        val KTLINT_IN_DOC = Regex("""ktlint engine `([0-9][0-9.]*)`""")
        val CATALOG_DETEKT = Regex("""(?m)^detekt = "([^"]+)"""")
        val PLUGIN_KTLINT = Regex("""KTLINT_VERSION = "([^"]+)"""")
    }
}
