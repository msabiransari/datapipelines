package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
            run.completion shouldBe
                "17 set versions, 30 controls, 22 template pins, 20038 template versions reached, ${EXPECTED.size} findings"
            run.findings shouldBe EXPECTED
            verdict(run.exit, run.stdout) shouldBe Verdict("REVIEW", 1)
        }
        snapshot() shouldBe before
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
            run.errors shouldContain "canceling statement due to statement timeout"
            run.completion shouldBe null
            run.findings shouldBe emptyList()
            verdict(run.exit, run.stdout) shouldBe FAILED
        }
    }

    /**
     * Partial and inconsistent outputs never clear: the clean run's own output is the positive control (CLEAR), then each
     * damaged copy of it, and a copy that forges the completion count over real findings, reads FAILED.
     */
    @Test
    fun `the verdict clears only a complete run - empty, partial, reordered or forged output is FAILED`() {
        val cleanRun = psql(clean, procedure())
        val findingsRun = psql(db, procedure())
        val out = cleanRun.stdout
        withClue("positive control") { verdict(0, out) shouldBe CLEAR }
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

    @Test
    fun `the procedure's transaction is read-only - a write inside it is refused and nothing changes`() {
        val before = snapshot()
        val script = procedure()
        val planted = script.replace(ROLLBACK, "DELETE FROM parameter_set_versions;\n$ROLLBACK")
        withClue("the plant's anchor occurs exactly once") { Regex(Regex.escape(ROLLBACK)).findAll(script).count() shouldBe 1 }
        val refusal = runCatching { run(planted) }.exceptionOrNull()
        withClue(refusal.toString()) { (refusal as SQLException).sqlState shouldBe READ_ONLY_SQL_STATE }
        snapshot() shouldBe before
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
    ) {
        override fun toString(): String = "PsqlRun(exit=$exit, findings=$findings, completion=$completion, errors=$errors)"
    }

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
        )
    }

    /** Runs [script] as one simple-protocol batch; returns each result row as one comparable line. */
    private fun run(script: String): List<String> = connection().use { batchLines(it, script) }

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
        const val VERDICT_SECONDS = 30L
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
