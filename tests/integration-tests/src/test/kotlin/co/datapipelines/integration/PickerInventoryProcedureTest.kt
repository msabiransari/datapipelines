package co.datapipelines.integration

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.images.builder.Transferable
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.TimeUnit

/**
 * **The operator's pre-activation picker inventory and its verdict, executed as documented (#1135 r3, r4 and r5 F8).**
 *
 * The procedure is the `sql` block of `docs/dashboards.md` §5.7 that opens with `-- #1135 picker inventory`, and the
 * verdict is the `sh` block that opens with `# #1135 inventory verdict`. This class extracts both from the copy the
 * application jar packages (the web module's processResources copies the document verbatim to `docs/dashboards.md`;
 * never a copy kept here). It runs the procedure with the documented client and flags (`psql -X -A -F '|' -v
 * ON_ERROR_STOP=1 -f`, inside the database container) on metadata databases it owns ([PickerInventoryHistory]), and it
 * hands each run's exit status and saved output to the documented verdict, which prints CLEAR, REVIEW or FAILED.
 *
 * r5: a path clears only on positive proof. The planted history reproduces r4's two false clearances (lexically
 * incomplete plain SQL; a datasource named with no pin) and adds malformed controls, sources and imports, a wide graph at
 * the product's expansion limit (cleared) and one past it (cut off), and a set whose working version is clean while its
 * historical version reads the end user on H2 (reported, with its H2 datasource). The verdict reads a completed run with
 * findings as REVIEW, a clean-only history as CLEAR, and every non-zero exit, timeout, empty, partial or inconsistent
 * output as FAILED. The metadata is unchanged by every run; a write inside the procedure's transaction is refused; the
 * documented statement timeout is in force.
 *
 * r6: r5's procedure still cleared two histories the product reads as undecided — a non-library picker template that an
 * import reaches again (directly, or back through a library), and Oracle `q'…'` text the lexer never closes. Both are
 * planted, and a history holding only them beside the clean one must read REVIEW, not CLEAR.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PickerInventoryProcedureTest {
    private val db = SharedE2e.scratchDatabase("picker_inventory")
    private val clean = SharedE2e.scratchDatabase("picker_inventory_clean")
    private val empty = SharedE2e.scratchDatabase("picker_inventory_empty")
    private val reentry = SharedE2e.scratchDatabase("picker_inventory_reentry")

    @BeforeAll
    fun migrateAndSeed() {
        listOf(db, clean, reentry).forEach { MetadataLogins.provision(it.jdbcUrl, it.username, it.password) }
        PickerInventoryHistory(db).apply {
            migrate()
            planted()
        }
        PickerInventoryHistory(clean).apply {
            migrate()
            cleanOnly()
        }
        PickerInventoryHistory(reentry).apply {
            migrate()
            reentryAndOracleOnly()
        }
    }

    @Test
    fun `the documented procedure reports exactly the planted findings, and its verdict is REVIEW`() {
        val before = snapshot()
        val run = psql(db, procedure())
        withClue(run.toString()) {
            run.exit shouldBe 0
            run.completion shouldBe PLANTED_COMPLETION
            run.findings shouldBe EXPECTED
            verdict(run.exit, run.stdout) shouldBe Verdict("REVIEW", 1)
            withClue("one transaction, from the procedure's first line to its last") { run.tags shouldBe ONE_TRANSACTION }
        }
        snapshot() shouldBe before
    }

    @Test
    fun `the documented procedure completes when every table it reads has planner statistics`() {
        connection().use { batchLines(it, "ANALYZE") }
        val analyzedTables =
            connection().use {
                batchLines(it, "SELECT DISTINCT tablename FROM pg_stats WHERE schemaname = 'public'")
            }
        analyzedTables.filter { it in TABLES }.toSet() shouldBe TABLES.toSet()

        val run = psql(db, procedure())
        withClue(run.toString()) {
            run.exit shouldBe 0
            run.completion shouldBe PLANTED_COMPLETION
            run.findings shouldBe EXPECTED
        }
    }

    @Test
    fun `a clean-only history is a complete report with zero findings, and its verdict is CLEAR`() {
        val run = psql(clean, procedure())
        withClue(run.toString()) {
            run.exit shouldBe 0
            run.findings shouldBe emptyList()
            run.completion shouldBe "2 set versions, 5 controls, 3 template pins, 2 template versions reached, 0 findings"
            verdict(run.exit, run.stdout) shouldBe CLEAR
        }
    }

    @Test
    fun `an import back to the picker's own template, direct or through a library, is a cycle and an ineligible import`() {
        val run = psql(reentry, procedure())
        withClue(run.toString()) {
            run.exit shouldBe 0
            run.findings.filter { "inv/sets/reentry" in it } shouldBe REENTRY
        }
    }

    @Test
    fun `Oracle q-quote text that never closes is unproven, never cleared`() {
        val run = psql(reentry, procedure())
        withClue(run.toString()) {
            run.exit shouldBe 0
            run.findings.filter { "inv/sets/oracle" in it } shouldBe ORACLE
        }
    }

    @Test
    fun `a history holding only those two beside the clean one is REVIEW with exactly their findings, never CLEAR`() {
        val run = psql(reentry, procedure())
        withClue(run.toString()) {
            run.exit shouldBe 0
            run.findings shouldBe ORACLE + REENTRY
            run.completion shouldBe "4 set versions, 9 controls, 7 template pins, 7 template versions reached, 7 findings"
            verdict(run.exit, run.stdout) shouldBe Verdict("REVIEW", 1)
        }
    }

    @Test
    fun `a failed run exits non-zero with no completion row, and its verdict is FAILED`() {
        val run = psql(empty, procedure())
        withClue(run.toString()) {
            (run.exit != 0) shouldBe true
            run.completion shouldBe null
            run.findings shouldBe emptyList()
            run.errors shouldContain "does not exist"
            verdict(run.exit, run.stdout) shouldBe FAILED
        }
    }

    @Test
    fun `a timed-out run exits non-zero with no completion row, and its verdict is FAILED`() {
        val script = procedure()
        withClue("the timeout anchor occurs exactly once") { Regex(Regex.escape(TIMEOUT_ANCHOR)).findAll(script).count() shouldBe 1 }
        val lowered = script.replace(TIMEOUT_ANCHOR, "SET LOCAL statement_timeout = '2s';")
        val holder = connection(db)
        val run =
            try {
                holder.autoCommit = false
                holder.createStatement().use { it.execute("LOCK TABLE parameter_set_versions IN ACCESS EXCLUSIVE MODE") }
                psql(db, lowered)
            } finally {
                holder.rollback()
                holder.close()
            }
        withClue(run.toString()) {
            (run.exit != 0) shouldBe true
            run.errors shouldContain TIMEOUT_ERROR
            run.timeoutAttribution.orEmpty() shouldStartWith "TIMED OUT (SQLSTATE 57014): the inventory SELECT"
            run.completion shouldBe null
            run.findings shouldBe emptyList()
            verdict(run.exit, run.stdout) shouldBe FAILED
        }
    }

    @Test
    fun `a timed-out run names the statement psql located, and only when psql located one`() {
        val script = procedure()
        val located = { line: Int -> "psql:/tmp/picker-inventory-1.sql:$line: ERROR:  $TIMEOUT_ERROR" }
        val (setting, first, last) = listOf(TIMEOUT_ANCHOR, QUERY_FIRST_LINE, QUERY_LAST_LINE).map { lineOf(script, it) }
        timeoutAttribution(script, located(last)) shouldBe
            "TIMED OUT (SQLSTATE 57014): the inventory SELECT (script lines $first–$last), cancelled at line $last"
        timeoutAttribution(script, located(setting)) shouldBe
            "TIMED OUT (SQLSTATE 57014): NOT the inventory SELECT; script line $setting: $TIMEOUT_ANCHOR"
        timeoutAttribution(script, "ERROR:  $TIMEOUT_ERROR") shouldBe
            "TIMED OUT (SQLSTATE 57014): psql gave no location; the statement is not established"
        timeoutAttribution(script, "psql:/tmp/picker-inventory-1.sql:$last: ERROR:  relation \"x\" does not exist") shouldBe null
        val missingBoundary = script.replace(QUERY_LAST_LINE, " ORDER BY part")
        timeoutAttribution(missingBoundary, located(last)).orEmpty() shouldStartWith
            "TIMED OUT (SQLSTATE 57014): NOT the inventory SELECT; script line $last:"
    }

    /**
     * The clean run must yield CLEAR and the findings run must yield REVIEW before their reports are altered.
     * Each damaged report must then yield FAILED, including the findings report with only its completion count changed.
     */
    @Test
    fun `the verdict clears only a complete run - empty, partial, reordered or forged output is FAILED`() {
        val cleanRun = psql(clean, procedure())
        val findingsRun = psql(db, procedure())
        val out = cleanRun.stdout
        withClue("positive control, the clean run: $cleanRun") { verdict(cleanRun.exit, out) shouldBe CLEAR }
        withClue("positive control of the forged case, the findings run: $findingsRun") {
            findingsRun.exit shouldBe 0
            verdict(findingsRun.exit, findingsRun.stdout) shouldBe Verdict("REVIEW", 1)
            occurrences(findingsRun.stdout, "${EXPECTED.size} findings|") shouldBe 1
        }
        val lines = out.trimEnd('\n').lines()
        val damaged =
            mapOf(
                "a non-zero exit with the clean output" to (3 to out),
                "an empty output" to (0 to ""),
                "the first half of the output" to (0 to out.substring(0, out.length / 2)),
                "the output without its last line" to (0 to lines.dropLast(1).joinToString("\n", postfix = "\n")),
                "the output without its completion row" to (0 to lines.filterNot { COMPLETE in it }.joinToString("\n", postfix = "\n")),
                "a finding after the completion row" to
                    (0 to out.replace("$COMPLETE\n", "$COMPLETE\ninventory|x|1|DRAFT|t|parameters||malformed_set\n")),
                "a completion row forging zero findings over real ones" to
                    (0 to findingsRun.stdout.replace("${EXPECTED.size} findings|", "0 findings|")),
            )
        damaged.forEach { (case, input) ->
            withClue(case) { verdict(input.first, input.second) shouldBe FAILED }
        }
    }

    /**
     * The write runs in the transaction the document's own lines open, after its last setting and instead of its query, so
     * the refusal neither waits for the query nor can come from another statement (#1244). What follows the query is read
     * here, and its statements are pinned by the case that runs the whole procedure.
     */
    @Test
    fun `the procedure's transaction is read-only - a write inside it is refused and nothing changes`() {
        val before = snapshot()
        val script = procedure()
        withClue("the query's first line occurs exactly once") { occurrences(script, QUERY_FIRST_LINE) shouldBe 1 }
        withClue("the query's last line occurs exactly once") { occurrences(script, QUERY_LAST_LINE) shouldBe 1 }
        withClue("nothing stands between the inventory query and the procedure's ROLLBACK") {
            script.substringAfter(QUERY_LAST_LINE).substringAfter('\n').trim() shouldBe ROLLBACK
        }
        val write = writeAfter(script.substringBefore(QUERY_FIRST_LINE))
        snapshot() shouldBe before
        withClue("the write was ACCEPTED inside the procedure's transaction") { write.isFailure shouldBe true }
        val refusal = write.exceptionOrNull()
        withClue(refusal.toString()) { refusal.shouldBeInstanceOf<SQLException>().sqlState shouldBe READ_ONLY_SQL_STATE }
    }

    @Test
    fun `the procedure's statement timeout is in force inside its transaction`() {
        val script = procedure()
        script shouldContain TIMEOUT_ANCHOR
        val shown =
            connection().use { connection ->
                val lines = batchLines(connection, script.substringBefore(TIMEOUT_ANCHOR) + TIMEOUT_ANCHOR + "\nSHOW statement_timeout;")
                connection.createStatement().use { it.execute(ROLLBACK) }
                lines
            }
        shown shouldBe listOf("1min")
    }

    // ------------------------------------------------------------------------- the documented blocks

    private fun document(): String =
        requireNotNull(javaClass.classLoader.getResource(PACKAGED_DOC)) { "$PACKAGED_DOC is not on the classpath" }.readText()

    /** The §5.7 block opening with [marker] in a fence of [language], read every run from the packaged document. */
    private fun block(
        language: String,
        marker: String,
    ): String =
        Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
            .findAll(document())
            .map { it.groupValues[1] }
            .filter { it.startsWith(marker) }
            .toList()
            .single()

    private fun procedure(): String = block("sql", MARKER)

    private data class Verdict(
        val word: String,
        val exit: Int,
    )

    /** The documented verdict over one run's exit [status] and saved [output], run by `sh` as the operator runs it. */
    private fun verdict(
        status: Int,
        output: String,
    ): Verdict {
        val dir = Files.createTempDirectory("inventory-verdict")
        val script = dir.resolve("inventory-verdict.sh").also { Files.writeString(it, block("sh", VERDICT_MARKER)) }
        val saved = dir.resolve("inventory.out").also { Files.writeString(it, output) }
        val process = ProcessBuilder("sh", script.toString(), status.toString(), saved.toString()).redirectErrorStream(true).start()
        val printed =
            process.inputStream
                .bufferedReader()
                .readText()
                .trim()
        check(process.waitFor(VERDICT_SECONDS, TimeUnit.SECONDS)) { "the verdict did not finish" }
        return Verdict(printed, process.exitValue())
    }

    /** One documented `psql` run: its exit status, its finding rows, its completion row's field, and its raw output. */
    private data class PsqlRun(
        val exit: Int,
        val findings: List<String>,
        val completion: String?,
        val errors: String,
        val stdout: String,
        val timeoutAttribution: String?,
    ) {
        /** The output's statement tags: every line that is neither a report row nor the report's row count. */
        val tags: List<String>
            get() = stdout.trimEnd('\n').lines().filterNot { '|' in it || ROW_COUNT.matches(it) }

        override fun toString(): String {
            val summary = "PsqlRun(exit=$exit, findings=$findings, completion=$completion, errors=$errors)"
            return listOfNotNull(timeoutAttribution, summary).joinToString("\n")
        }
    }

    /** Which statement of [script] a timed-out run's [stderr] says was cancelled; null when no statement timed out. */
    private fun timeoutAttribution(
        script: String,
        stderr: String,
    ): String? {
        val error = stderr.lines().firstOrNull { TIMEOUT_ERROR in it } ?: return null
        val line = PSQL_LOCATION.find(error)?.run { groupValues[1].toIntOrNull() }
        val first = lineOf(script, QUERY_FIRST_LINE)
        val last = lineOf(script, QUERY_LAST_LINE)
        val query = if (first > 0 && last >= first) first..last else IntRange.EMPTY
        val statement =
            when (line) {
                null -> "psql gave no location; the statement is not established"
                in query -> "the inventory SELECT (script lines ${query.first}–${query.last}), cancelled at line $line"
                else -> "NOT the inventory SELECT; script line $line: ${script.lines().getOrNull(line - 1)}"
            }
        return "TIMED OUT (SQLSTATE $TIMEOUT_SQL_STATE): $statement"
    }

    private fun lineOf(
        script: String,
        anchor: String,
    ): Int =
        script
            .lineSequence()
            .withIndex()
            .filter { it.value.startsWith(anchor) }
            .singleOrNull()
            ?.index
            ?.plus(1) ?: 0

    private fun occurrences(
        text: String,
        anchor: String,
    ): Int = Regex.fromLiteral(anchor).findAll(text).count()

    /**
     * Runs [script] on [database] exactly as the document says, `psql -X -A -F '|' -v ON_ERROR_STOP=1 -f <file>`, inside
     * the database container, and reads the report: its exit status and its last row first.
     */
    private fun psql(
        database: SharedE2e.SharedPostgresRef,
        script: String,
    ): PsqlRun {
        val container = SharedE2e.postgres
        val file = "/tmp/picker-inventory-${System.nanoTime()}.sql"
        container.copyFileToContainer(Transferable.of(script), file)
        val name = database.jdbcUrl.substringAfterLast('/').substringBefore('?')
        val target = "postgresql://${database.username}:${database.password}@localhost:5432/$name"
        val result = container.execInContainer("psql", "-X", "-A", "-F", "|", "-v", "ON_ERROR_STOP=1", "-f", file, target)
        val rows = result.stdout.lines().filter { '|' in it && !it.startsWith(HEADER) }
        val last = rows.lastOrNull()?.split('|').orEmpty()
        val complete = last.lastOrNull() == COMPLETE
        return PsqlRun(
            exit = result.exitCode,
            findings = (if (complete) rows.dropLast(1) else rows).map { it.replace("|", " | ") },
            completion = if (complete) last[COMPLETION_FIELD] else null,
            errors = result.stderr,
            stdout = result.stdout,
            timeoutAttribution = timeoutAttribution(script, result.stderr),
        )
    }

    /** Runs the procedure's own [setup], then a write on the transaction it opened, and rolls back; returns the write's outcome. */
    private fun writeAfter(setup: String): Result<Boolean> =
        connection().use { connection ->
            connection.createStatement().use { statement ->
                try {
                    withClue("the procedure's own transaction setup") { shouldNotThrowAny { statement.execute(setup) } }
                    runCatching { statement.execute("DELETE FROM parameter_set_versions") }
                } finally {
                    statement.execute(ROLLBACK)
                }
            }
        }

    /** Every row of every result [script] produces on [connection], in order. */
    private fun batchLines(
        connection: Connection,
        script: String,
    ): List<String> =
        connection.createStatement().use { statement ->
            val lines = mutableListOf<String>()
            statement.execute(script)
            do {
                lines += statement.resultSet?.use(::rowLines).orEmpty()
            } while (statement.moreResults || statement.updateCount != -1)
            lines
        }

    private fun rowLines(rows: ResultSet): List<String> {
        val width = rows.metaData.columnCount
        return generateSequence { if (rows.next()) (1..width).joinToString(" | ") { rows.getString(it).orEmpty() } else null }.toList()
    }

    /** Every metadata row the procedure reads, with its row version: a write of any kind changes it. */
    private fun snapshot(): List<String> =
        connection().use { connection ->
            connection.createStatement().use { statement ->
                TABLES.map { table ->
                    statement
                        .executeQuery(
                            "SELECT count(*), md5(coalesce(string_agg(t::text || xmin::text, ',' ORDER BY t::text), '')) FROM $table t",
                        ).use {
                            it.next()
                            "$table ${it.getLong(1)} ${it.getString(2)}"
                        }
                }
            }
        }

    private fun connection(database: SharedE2e.SharedPostgresRef = db) =
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password)

    private companion object {
        const val MARKER = "-- #1135 picker inventory"
        const val VERDICT_MARKER = "# #1135 inventory verdict"
        const val PACKAGED_DOC = "docs/dashboards.md"
        const val ROLLBACK = "ROLLBACK;"
        const val READ_ONLY_SQL_STATE = "25006"
        const val TIMEOUT_SQL_STATE = "57014"
        const val TIMEOUT_ERROR = "canceling statement due to statement timeout"

        /** The inventory query's first line, and the start of its last: what stands between the settings and [ROLLBACK]. */
        const val QUERY_FIRST_LINE = "WITH RECURSIVE versions AS ("
        const val QUERY_LAST_LINE = " ORDER BY part, workspace COLLATE \"C\""

        /** Where `psql -f` says an error is: a statement of several lines is located on its last. */
        val PSQL_LOCATION = Regex("^psql:.+:(\\d+): ERROR:")
        val ROW_COUNT = Regex("\\(\\d+ rows?\\)")
        val ONE_TRANSACTION = listOf("BEGIN", "SET", "SET", "SET", "ROLLBACK")
        const val VERDICT_SECONDS = 30L
        val PLANTED_COMPLETION: String
            get() = "17 set versions, 30 controls, 22 template pins, 20038 template versions reached, ${EXPECTED.size} findings"
        val TABLES = listOf("parameter_sets", "parameter_set_versions", "templates", "template_versions", "workspaces", "datasources")
        val CLEAR = Verdict("CLEAR", 0)
        val FAILED = Verdict("FAILED", 2)

        const val TIMEOUT_ANCHOR = "SET LOCAL statement_timeout = '60s';"
        const val HEADER = "workspace|"
        const val COMPLETE = "inventory_complete"
        const val COMPLETION_FIELD = 5

        private val DEEP_PATH = (1..11).joinToString(" > ", prefix = "inv/picker_deep.sql@1 > ") { "inv/lib/d$it.sql@1" }

        private fun row(
            set: String,
            version: String,
            field: String,
            path: String,
            kind: String,
        ) = "inventory | inv/sets/$set | $version | $field | $path | $kind"

        /** r6 F8-B: Oracle `q'(` and `Q'{` literals that never close. */
        val ORACLE =
            listOf(
                row("oracle", "1 | RELEASED | t", "parameters[0].source.template", "inv/picker_qquote.sql@1", UNPROVEN),
                row("oracle", "1 | RELEASED | t", "parameters[1].source.template", "inv/picker_qquote_upper.sql@1", UNPROVEN),
            )

        /** r6 F8-A: a non-library picker template met again below itself, directly (on H2) and through a library. */
        val REENTRY =
            listOf(
                row("reentry", "1 | RELEASED | t", "parameters[0].source.datasource", "inv-h2", "h2_datasource"),
                row("reentry", "1 | RELEASED | t", "parameters[0].source.template", SELF_PATH, "cycle"),
                row("reentry", "1 | RELEASED | t", "parameters[0].source.template", SELF_PATH, "ineligible_dependency"),
                row("reentry", "1 | RELEASED | t", "parameters[1].source.template", LOOP_PATH, "cycle"),
                row("reentry", "1 | RELEASED | t", "parameters[1].source.template", LOOP_PATH, "ineligible_dependency"),
            )

        /** workspace | set | version | status | current | field | pin path | kind, in the procedure's own order. */
        val EXPECTED =
            listOf(
                row("cycle", "1 | RELEASED | t", "parameters[0].source.template", CYCLE_PATH, "cycle"),
                row("deep", "1 | RELEASED | t", "parameters[0].source.template", DEEP_PATH, "cutoff"),
                row("dependencies", "1 | RELEASED | t", "parameters[0].source.template", INELIGIBLE_PATH, "ineligible_dependency"),
                row(
                    "dependencies",
                    "1 | RELEASED | t",
                    "parameters[1].source.template",
                    "inv/picker_malformed.sql@1 > imports[0]",
                    MALFORMED,
                ),
                row("dependencies", "1 | RELEASED | t", "parameters[2].source.template", "inv/picker_alias.sql@1 > imports[0]", MALFORMED),
                row(
                    "dependencies",
                    "1 | RELEASED | t",
                    "parameters[3].source.template",
                    "inv/picker_badalias.sql@1 > imports[0]",
                    MALFORMED,
                ),
                row("fragmented", "1 | RELEASED | t", "parameters[0].source.datasource", "inv-h2", "h2_datasource"),
                row("fragmented", "1 | RELEASED | t", "parameters[0].source.template", "inv/picker_fragment.sql@1", "dynamic_template"),
                row("history", "1 | RELEASED | f", "parameters[0].source.datasource", "inv-h2", "h2_datasource"),
                row("history", "1 | RELEASED | f", "parameters[0].source.template", "inv/picker_hist.sql@1", "names_end_user"),
                row("incomplete", "1 | RELEASED | t", "parameters[0].source.template", "inv/picker_open_quote.sql@1", "unproven_text"),
                row("indirect", "1 | DRAFT | f", "parameters[0].source.template", "inv/picker_indirect.sql@1", "dynamic_template"),
                row("indirect", "1 | DRAFT | f", "parameters[0].source.template", "inv/picker_indirect.sql@1 > inv/lib/where.sql@1", NAMES),
            ) + ORACLE + REENTRY +
                listOf(
                    row("reserved", "1 | RELEASED | f", "parameters[1].name", "", "reserved_control"),
                    row("shapes", "1 | DRAFT | t", "parameters[0]", "", "malformed_source"),
                    row("shapes", "1 | DRAFT | t", "parameters[1]", "", "malformed_control"),
                    row("shapes", "1 | DRAFT | t", "parameters[2]", "", "malformed_source"),
                    row("unresolved", "1 | DISCARDED | f", "parameters[0].source.template", "inv/elsewhere.sql@1", "unresolved_pin"),
                    row("unresolved", "1 | DISCARDED | f", "parameters[1].source.template", "inv/picker_broken.sql@1", "dynamic_template"),
                    row("unresolved", "1 | DISCARDED | f", "parameters[1].source.template", BROKEN_PATH, "unresolved_pin"),
                    row("wide", "1 | RELEASED | t", "parameters[1].source.template", WIDE_PATH, "cutoff"),
                )

        const val UNPROVEN = "unproven_text"
        const val SELF_PATH = "inv/picker_self.sql@1 > inv/picker_self.sql@1"
        const val LOOP_PATH = "inv/picker_loop.sql@1 > inv/lib/loop.sql@1 > inv/picker_loop.sql@1"
        const val MALFORMED = "malformed_dependency"
        const val NAMES = "names_end_user"
        const val CYCLE_PATH = "inv/picker_cycle.sql@1 > inv/lib/a.sql@1 > inv/lib/b.sql@1 > inv/lib/a.sql@1"
        const val INELIGIBLE_PATH = "inv/picker_ineligible.sql@1 > inv/plain_lib.sql@1"
        const val BROKEN_PATH = "inv/picker_broken.sql@1 > inv/lib/missing.sql@4"
        const val WIDE_PATH = "inv/picker_wide10001.sql@1 (stopped at depth 1 after 10001 template versions)"
    }
}
