import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Shared download URLs must identify the same valid archive hash in every sample-data lock. */
class SampleDataToolLocksTest {
    @Test
    fun `tool hashes are valid and consistent across sample data locks`() {
        val root = File(requireNotNull(System.getProperty("repo.catalog"))).parentFile.parentFile
        val locks =
            root
                .resolve("scripts")
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory && it.name.startsWith("sample-data") }
                .map { it.resolve("sources.lock") }
                .filter { it.isFile }
        assertTrue(locks.size >= 3, "expected at least three sample-data locks")
        val rows =
            locks.flatMap { lock ->
                val tools = lock.readLines().map { it.trim().split(Regex("\\s+")) }.filter { it.first() == "tool" }
                assertTrue(tools.count { it.getOrNull(1)?.startsWith("duckdb-") == true } >= 3, "$lock lacks DuckDB rows")
                tools.map { lock.name + ":" + lock.parentFile.name to it }
            }
        assertAll(
            "tool lock invariants",
            {
                val invalid = rows.filter { (_, row) -> row.size != 5 || !Regex("[0-9a-f]{64}").matches(row[4]) }
                assertTrue(invalid.isEmpty(), "invalid sha256 rows: $invalid")
            },
            {
                val conflicts =
                    rows
                        .filter { it.second.size == 5 }
                        .groupBy { it.second[3] }
                        .filterValues { group -> group.map { it.second[4] }.distinct().size > 1 }
                assertTrue(conflicts.isEmpty(), "same URL has different sums: $conflicts")
            },
        )
    }
}
