package co.datapipelines.auth

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Build-time SQL audit guard for `public.auth_registry_audit` (#1293 §A.1):
 * proves no main source or migration ever issues UPDATE, DELETE, or TRUNCATE against
 * the append-only provider registry audit table.
 */
class AuthRegistryAuditAppendOnlyTest {
    @Test
    fun `public auth_registry_audit is strictly append-only across main sources`() {
        val root = repoRoot()
        val forbidden = Regex("""(?i)\b(UPDATE|DELETE\s+FROM|TRUNCATE)\s+(?:public\.)?auth_registry_audit\b""")
        val hits = mutableListOf<String>()
        File(root, "modules")
            .walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "sql") && "/src/main/" in it.path }
            .forEach { file ->
                val text = file.readText()
                if (forbidden.containsMatchIn(text)) {
                    hits += file.relativeTo(root).path
                }
            }
        withClue("Forbidden mutating SQL on public.auth_registry_audit") {
            hits.shouldBeEmpty()
        }
    }

    private fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        error("Repository root not found")
    }
}
