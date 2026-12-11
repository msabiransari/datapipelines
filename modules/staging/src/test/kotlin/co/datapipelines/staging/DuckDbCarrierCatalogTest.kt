package co.datapipelines.staging

import co.datapipelines.typesystem.jdbc.DuckDbAuthorSqlGate
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * Engine-driven spelling checks for the shared [DuckDbAuthorSqlGate] on locked staging leases.
 * The datasources module pins the reviewed function catalog for both callers. These tests ask
 * the pinned engine which call forms run, and require the shared guard to refuse each one.
 * Neighbouring spellings must remain refused by the engine; a driver upgrade requires review.
 * The sweep stops at U+2FFFF and has a non-vacuity floor for each carrier form.
 */
class DuckDbCarrierCatalogTest {
    @TempDir
    lateinit var scratch: Path

    @Test
    @Timeout(SWEEP_TIMEOUT_SECONDS)
    fun `every text the pinned engine runs as a carrier call is refused by the gate, code points U+0001 to U+2FFFF`() {
        EngineUnderTest(scratch).use { engine ->
            val forms =
                codePointsUpTo(SWEEP_LAST_CODE_POINT).flatMap { cp ->
                    listOf(CarrierForm("query", false, cp), CarrierForm("query", true, cp), CarrierForm("query_table", false, cp))
                }
            val started = System.nanoTime()
            val accepted = engine.accepted(forms, THREADS) { it.text }
            val wallMs = (System.nanoTime() - started) / NANOS_PER_MILLI
            val bypasses = accepted.filter { passesGate(it.text) }.toSet()
            println("carrier sweep: statements=${forms.size} threads=$THREADS wall_ms=$wallMs accepted=${accepted.size}")
            accepted.forEach { println("  engine ran ${it.label}; gate ${if (it in bypasses) "PASSED IT (bypass)" else "refused"}") }

            val byCarrier = bypasses.groupingBy { if (it.quoted) "${it.carrier} quoted" else it.carrier }.eachCount()
            withClue("${bypasses.size} carrier text(s) the engine runs pass the gate $byCarrier: ${bypasses.map { it.label }}") {
                bypasses shouldBe emptySet()
            }
            accepted.count { it.carrier == "query" } shouldBeGreaterThanOrEqual MEASURED_QUERY_FORMS
            accepted.count { it.carrier == "query_table" } shouldBeGreaterThanOrEqual MEASURED_SEPARATORS
        }
    }

    @Test
    fun `the guarded calls run in their plain spelling, so a spelling the engine resolved would be seen`() {
        EngineUnderTest(scratch).use { locked ->
            EngineUnderTest(scratch, locked = false).use { unlocked ->
                GUARDED_CALLS.forEach { (name, args) ->
                    val sql = "SELECT * FROM $name$args"
                    withClue(name) {
                        if (name in LOCK_REFUSED_NAMES) {
                            locked.refusalMessage(sql) shouldContain "the configuration has been locked"
                            unlocked.runs(sql) shouldBe true
                        } else {
                            locked.runs(sql) shouldBe true
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `the locked staging root refuses extension repository creation`() {
        EngineUnderTest(scratch).use { locked ->
            locked.refusalMessage("CREATE EXTENSION REPOSITORY dp_policy WITH PREFIX 'https://127.0.0.1:1'") shouldContain
                "file system operations are disabled by configuration"
        }
    }

    @Test
    fun `class A - a unicode-escape identifier spelling a guarded name stays refused by the engine`() {
        val forms =
            listOf(
                "query" to "SELECT * FROM U&\"\\0071uery\"('SELECT 1')",
                "query_table" to "SELECT * FROM U&\"\\0071uery_table\"('t')",
                "query" to "SELECT * FROM U&\"\\+000071uery\"('SELECT 1')",
                "query" to "SELECT * FROM U&\"!0071uery\" UESCAPE '!'('SELECT 1')",
                "truncate_duckdb_logs" to "SELECT * FROM U&\"truncate_duckdb_\\006Cogs\"()",
                "disable_logging" to "SELECT * FROM U&\"disable_\\006Cogging\"()",
                "enable_logging" to "SELECT * FROM U&\"enable_\\006Cogging\"(level = 'info', storage = 'memory')",
                "duckdb_live_query_metrics" to "SELECT * FROM U&\"duckdb_live_query_metric\\0073\"()",
            ).map { (name, sql) -> SpellingVariant(name, sql, sql) }
        val resolved = resolvedSpellings(forms)
        withClue("class A: the engine now resolves unicode-escape identifiers: $resolved") { resolved shouldBe emptyList() }
    }

    @Test
    fun `class B - a letter variant of a guarded name stays refused by the engine`() {
        val variants = letterVariants()
        val resolved = resolvedSpellings(variants)
        println("class B: ${variants.size} letter variants of ${GUARDED_CALLS.size} names, resolved ${resolved.size}")
        withClue("class B: the engine resolves letter variants ${resolved.take(LISTED)}") { resolved shouldBe emptyList() }
        variants.size shouldBeGreaterThanOrEqual ORCHESTRATOR_LETTER_VARIANTS
    }

    @Test
    fun `class D - a separator inside a guarded name stays refused by the engine`() {
        val forms = separatorsInsideNames()
        val resolved = resolvedSpellings(forms)
        println("class D: ${forms.size} forms, resolved ${resolved.size}")
        withClue("class D: the engine strips a separator inside a name ${resolved.take(LISTED)}") { resolved shouldBe emptyList() }
        // Non-vacuity: the 18 non-ASCII separators the engine accepts are all inserted.
        forms.size shouldBeGreaterThanOrEqual MEASURED_NON_ASCII_SEPARATORS * GUARDED_CALLS.keys.sumOf { it.length - 1 }
    }

    private fun resolvedSpellings(forms: List<SpellingVariant>): List<String> {
        val (needsUnlocked, needsLocked) = forms.partition { it.function in LOCK_REFUSED_NAMES }
        val locked = EngineUnderTest(scratch).use { it.accepted(needsLocked, THREADS, SpellingVariant::sql) }
        val unlocked = EngineUnderTest(scratch, locked = false).use { it.accepted(needsUnlocked, THREADS, SpellingVariant::sql) }
        return (locked + unlocked).map(SpellingVariant::label)
    }

    private fun passesGate(sql: String): Boolean = runCatching { DuckDbAuthorSqlGate.check(sql) }.isSuccess

    private companion object {
        val LOCK_REFUSED_NAMES = setOf("disable_logging", "enable_logging")

        /** Separator sweep parallelism: duplicates of one root, at most eight. */
        val THREADS = minOf(MAX_SWEEP_THREADS, Runtime.getRuntime().availableProcessors())
        const val MAX_SWEEP_THREADS = 8
        const val SWEEP_TIMEOUT_SECONDS = 180L
        const val NANOS_PER_MILLI = 1_000_000L
        const val LISTED = 20

        /** Measured on 1.5.5.1 by the lander and the orchestrator (2026-11-03), on 1.5.6.0 (2026-11-13): 5 ASCII + 18 non-ASCII. */
        const val MEASURED_SEPARATORS = 23
        const val MEASURED_NON_ASCII_SEPARATORS = 18
        const val MEASURED_QUERY_FORMS = 2 * MEASURED_SEPARATORS

        /** The orchestrator's class-B count over four of these six names (2026-11-03 probe). */
        const val ORCHESTRATOR_LETTER_VARIANTS = 2_918
    }
}
