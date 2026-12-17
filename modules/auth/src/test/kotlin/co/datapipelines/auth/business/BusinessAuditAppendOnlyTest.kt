package co.datapipelines.auth.business

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Append-only guard for `business_auth.audit_events` (#1292): no production source under `src/main`
 * may execute `UPDATE` or `DELETE` against `business_auth.audit_events`.
 */
class BusinessAuditAppendOnlyTest {
    @Test
    fun `no production source updates or deletes business_auth audit_events`() {
        val root = repoRoot()
        val mainFiles =
            File(root, "modules")
                .walkTopDown()
                .filter { it.isFile && it.path.contains("/src/main/") && it.extension in setOf("kt", "sql") }
                .toList()
        mainFiles.size shouldBeGreaterThan 20

        val offenders =
            mainFiles.flatMap { file ->
                val text = file.readText()
                FORBIDDEN.findAll(text).map { "${file.relativeTo(root)}: ${it.value.trim()}" }.toList()
            }
        offenders.shouldBeEmpty()
    }

    private fun repoRoot(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    private companion object {
        val FORBIDDEN =
            Regex(
                """(?i)\b(UPDATE|DELETE\s+FROM|TRUNCATE)\s+(?:ONLY\s+)?business_auth\.audit_events\b""",
            )
    }
}
