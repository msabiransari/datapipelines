package co.datapipelines.application.configuration

import co.datapipelines.application.TestRepoFiles
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

class ConfigurationPackagePurityTest {
    @Test
    fun configurationPackageHasNoFrameworkOrEnvironmentDependencies() {
        val directory = File(TestRepoFiles.root, "modules/application/src/main/kotlin/co/datapipelines/application/configuration")
        val files = directory.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        (files.size >= 3) shouldBe true
        val names = files.map { it.name }.toSet()
        ("SettingsAdapterRegistry.kt" in names) shouldBe true
        ("ConfigurationEngine.kt" in names) shouldBe true
        val violations =
            files.flatMap { file ->
                forbiddenDependencies(file.readText()).map { token -> "${file.relativeTo(directory)}: $token" }
            }
        violations shouldBe emptyList<String>()
    }

    @Test
    fun recognizesForbiddenDependenciesOutsideComments() {
        forbiddenDependencies(
            """
            /* nested /* java.sql.Connection */ org.springframework.transaction */
            // System.getenv("PATH")
            val literal = "https://fixture.example"
            import org.springframework.transaction.annotation.Transactional
            @jakarta.inject.Inject lateinit var db: javax.sql.DataSource
            val type = java . sql . Connection::class
            val value = System /* gap */ . getenv("PATH")
            val properties = java.lang.System.getProperties()
            val flag = Boolean.getBoolean("fixture")
            val size = Integer.getInteger("fixture")
            val count = Long.getLong("fixture")
            """.trimIndent(),
        ) shouldBe
            listOf(
                "org.springframework",
                "jakarta",
                "javax.sql",
                "java.sql",
                "System.getenv",
                "System.getProperties",
                "Boolean.getBoolean",
                "Integer.getInteger",
                "Long.getLong",
            )
    }

    private fun forbiddenDependencies(source: String): List<String> =
        forbidden.findAll(withoutComments(source)).map { it.value.filterNot(Char::isWhitespace) }.toList()

    private fun withoutComments(source: String): String =
        buildString {
            var index = 0
            while (index < source.length) {
                val match = tokens.find(source, index)
                if (match == null) {
                    append(source, index, source.length)
                    break
                }
                append(source, index, match.range.first)
                index = match.range.last + 1
                when (match.value) {
                    "/*" -> {
                        index = endOfBlockComment(source, index)
                        append(' ')
                    }

                    else -> {
                        if (match.value.startsWith("//")) append(' ') else append(match.value)
                    }
                }
            }
        }

    private fun endOfBlockComment(
        source: String,
        start: Int,
    ): Int {
        var depth = 1
        var index = start
        while (depth > 0) {
            val marker = blockMarkers.find(source, index) ?: error("Unclosed block comment in configuration source")
            depth += if (marker.value == "/*") 1 else -1
            index = marker.range.last + 1
        }
        return index
    }

    companion object {
        private val tokens = Regex("///?[^\\n]*|/\\*|\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'")
        private val blockMarkers = Regex("/\\*|\\*/")
        private val forbidden =
            Regex(
                """\b(?:(?:org\s*\.\s*springframework|java\s*\.\s*sql|javax\s*\.\s*sql|jakarta)(?=\s*\.)|""" +
                    """System\s*\.\s*(?:getenv|getProperty|getProperties)|Boolean\s*\.\s*getBoolean|""" +
                    """Integer\s*\.\s*getInteger|Long\s*\.\s*getLong)\b""",
            )
    }
}
