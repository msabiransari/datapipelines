import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * #1147 — the lint's limits are written where a lane reads them before it writes code: the table of
 * `DEVELOPMENT.md` §10.0 and the short list of `AGENTS.md`'s section "Lint before the lane check". This
 * test keeps both from going stale silently:
 *  - every numeric setting of `config/detekt/detekt.yml` (`threshold`, `functionThreshold`,
 *    `constructorThreshold`, `thresholdIn*`, `maxLineLength`, `max`) is a row of the table with the same number;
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

    private fun settings(): List<Setting> {
        var rule: String? = null
        return read(DETEKT_CONFIG).lines().mapNotNull { line ->
            RULE_LINE.matchEntire(line)?.let { rule = it.groupValues[1] }
            val setting = SETTING_LINE.matchEntire(line)
            val owner = rule
            if (setting != null && owner != null) Setting(owner, setting.groupValues[1], setting.groupValues[2].toInt()) else null
        }
    }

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

        val RULE_LINE = Regex("""^ {2}([A-Z][A-Za-z]+):\s*$""")
        val SETTING_LINE =
            Regex("""^ {4}(threshold|functionThreshold|constructorThreshold|thresholdIn[A-Za-z]+|maxLineLength|max):\s*(\d+)\s*$""")
        val BACKTICKED = Regex("""`([A-Za-z]+)`""")
        val FIRST_NUMBER = Regex("""(\d+)""")
        val DETEKT_IN_DOC = Regex("""detekt `([0-9][0-9.]*)`""")
        val KTLINT_IN_DOC = Regex("""ktlint engine `([0-9][0-9.]*)`""")
        val CATALOG_DETEKT = Regex("""(?m)^detekt = "([^"]+)"""")
        val PLUGIN_KTLINT = Regex("""KTLINT_VERSION = "([^"]+)"""")
    }
}
