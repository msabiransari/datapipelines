package co.datapipelines.datasources

import co.datapipelines.typesystem.jdbc.DuckDbAuthorSqlGate
import co.datapipelines.typesystem.jdbc.DuckDbAuthorSqlRefusal
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The statement sweeps (datasources.md §5.8, #1229): what may stand beside the keyword of a statement
 * [DuckDbAuthorSqlGate.STANDING_REFUSED_STATEMENTS] refuses. For every code point U+0001–U+2FFFF
 * (surrogates skipped) the form is EXECUTED on the pinned engine, and every form the engine runs must be
 * refused by the gate — so every form the gate passes failed on the engine. The engine, not a list,
 * decides what a keyword may be followed or preceded by.
 *
 * The engine has no add-on, loads none, and (but for the one statement that reads a file) has external
 * access off: an attach of `:memory:` can only add an in-memory database, and nothing can reach a network.
 *
 * "Runs" is the statement's success, except for `CONNECT`: an in-memory location parses, binds and is
 * then refused for want of a server, so the engine's "does not support CONNECT" is what running looks
 * like. A form that is not the statement is a parser error.
 *
 * Non-vacuity: each sweep's floor is the engine's own separators, measured on 2.0.1.0 (2026-12-11); one
 * fewer means the sweep stopped seeing the statement. Falsified (#1229, gate G10): with the rule made to
 * require whitespace after `ATTACH`, the quote and comment forms go red.
 */
class DuckDbAuthorSqlStatementSweepTest {
    @TempDir
    lateinit var scratch: Path

    /** One form family: [sql] from the code point's text; [undo] after a form that ran; [ranWhen] is an error that means it ran. */
    private class Sweep(
        val label: String,
        val floor: Int,
        val ranWhen: String? = null,
        val undo: String? = null,
        val readsFiles: Boolean = false,
        val sql: (glyph: String) -> String,
    )

    @Test
    fun `every form of ATTACH the engine runs is refused`() {
        val detach = "DETACH dp_sweep"
        verify(Sweep("ATTACH, after", SEPARATORS, undo = detach) { "ATTACH$it':memory:' AS dp_sweep" })
        verify(Sweep("ATTACH, before", STARTS, undo = detach) { "${it}ATTACH ':memory:' AS dp_sweep" })
    }

    @Test
    fun `the forms of ATTACH that no separator stands in are ones the engine runs, and the gate refuses them`() {
        // The positive controls of the rule's shape: the engine needs no whitespace after the keyword.
        engine(externalAccess = false).use { raw ->
            listOf(
                "ATTACH':memory:' AS dp_sweep",
                "ATTACH(':memory:') AS dp_sweep",
                "ATTACH/* c */':memory:' AS dp_sweep",
                "ATTACH-- c\n':memory:' AS dp_sweep",
            ).forEach { sql ->
                withClue(sql) {
                    raw.createStatement().use { it.execute(sql) }
                    raw.createStatement().use { it.execute("DETACH dp_sweep") }
                    refusedByTheGate(sql) shouldBe true
                }
            }
        }
    }

    @Test
    fun `every form of IMPORT DATABASE the engine runs is refused`() {
        // The directory holds what an export of an empty database holds: two files of no statements.
        listOf("schema.sql", "load.sql").forEach { Files.writeString(scratch.resolve(it), "") }
        verify(Sweep("IMPORT DATABASE, between", SEPARATORS, readsFiles = true) { "IMPORT${it}DATABASE '$scratch'" })
        verify(Sweep("IMPORT DATABASE, before", STARTS, readsFiles = true) { "${it}IMPORT DATABASE '$scratch'" })
    }

    @Test
    fun `every form of CONNECT the engine runs is refused`() {
        verify(Sweep("CONNECT, after", SEPARATORS, ranWhen = NO_SERVER) { "CONNECT$it':memory:'" })
        verify(Sweep("CONNECT, before", STARTS, ranWhen = NO_SERVER) { "${it}CONNECT ':memory:'" })
        // After another statement only a semicolon starts one; after a string, nothing does.
        verify(Sweep("CONNECT, after a statement", 1, ranWhen = NO_SERVER) { "SELECT 1${it}CONNECT ':memory:'" })
        engine(externalAccess = false).use { raw ->
            listOf("SELECT 'a'CONNECT ':memory:'", "SELECT \"a\"CONNECT ':memory:'").forEach { sql ->
                withClue(sql) { runs(raw, sql, NO_SERVER) shouldBe false }
            }
        }
    }

    @Test
    fun `every form of the external resource statements the engine runs is refused`() {
        verify(Sweep("EXTERNAL RESOURCE, between", SEPARATORS) { "SHOW EXTERNAL${it}RESOURCES" })
        verify(Sweep("EXTERNAL RESOURCE, before", SEPARATORS) { "SHOW${it}EXTERNAL RESOURCES" })
    }

    private fun verify(sweep: Sweep) {
        val ran = formsTheEngineRuns(sweep)
        val passed = ran.filterNot { cp -> refusedByTheGate(sweep.sql(glyph(cp))) }
        println("event=statement_sweep form=\"${sweep.label}\" tried=${CODE_POINTS.size} ran=${ran.size} passed_by_the_gate=${passed.size}")
        withClue("${sweep.label}: forms the engine runs") { ran.size shouldBeGreaterThanOrEqual sweep.floor }
        withClue("${sweep.label}: forms the engine runs and the gate passes") { passed.map { "U+%04X".format(it) }.shouldBeEmpty() }
    }

    /** The code points whose form the engine runs, swept over [WORKERS] engines of their own. */
    private fun formsTheEngineRuns(sweep: Sweep): List<Int> {
        val pool = Executors.newFixedThreadPool(WORKERS)
        try {
            val parts = (0 until WORKERS).map { worker -> pool.submit(Callable { workerForms(sweep, worker) }) }
            return parts.flatMap { it.get(TIMEOUT_MINUTES, TimeUnit.MINUTES) }.sorted()
        } finally {
            pool.shutdownNow()
        }
    }

    private fun workerForms(
        sweep: Sweep,
        worker: Int,
    ): List<Int> =
        engine(sweep.readsFiles).use { raw ->
            CODE_POINTS.filterIndexed { index, cp ->
                index % WORKERS == worker &&
                    runs(raw, sweep.sql(glyph(cp)), sweep.ranWhen).also { ran ->
                        if (ran) sweep.undo?.let { undo -> raw.createStatement().use { it.execute(undo) } }
                    }
            }
        }

    /** A statement per form: the driver closes a statement whose execution failed. */
    private fun runs(
        connection: Connection,
        sql: String,
        ranWhen: String?,
    ): Boolean =
        try {
            connection.createStatement().use { it.execute(sql) }
            true
        } catch (e: SQLException) {
            ranWhen != null && e.message.orEmpty().contains(ranWhen)
        }

    private fun refusedByTheGate(sql: String): Boolean =
        runCatching { DuckDbAuthorSqlGate.check(sql) }.exceptionOrNull() is DuckDbAuthorSqlRefusal

    private fun glyph(cp: Int): String = String(Character.toChars(cp))

    private fun engine(externalAccess: Boolean): Connection =
        DriverManager.getConnection(
            "jdbc:duckdb:",
            Properties().apply {
                setProperty("autoload_known_extensions", "false")
                setProperty("autoinstall_known_extensions", "false")
                setProperty("enable_external_access", externalAccess.toString())
                setProperty("threads", "1")
            },
        )

    private companion object {
        /** The engine's separators on 2.0.1.0: 6 ASCII (the vertical tab is new in 2.0) and 18 non-ASCII. */
        const val SEPARATORS = 24

        /** What may stand directly before a statement: a separator, or the semicolon of an empty one. */
        const val STARTS = SEPARATORS + 1

        const val NO_SERVER = "does not support CONNECT"
        const val TIMEOUT_MINUTES = 5L
        const val LAST_CODE_POINT = 0x2FFFF
        const val MAX_WORKERS = 8
        val WORKERS = minOf(MAX_WORKERS, Runtime.getRuntime().availableProcessors())
        val CODE_POINTS = (1..LAST_CODE_POINT).filterNot { it in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code }
    }
}
