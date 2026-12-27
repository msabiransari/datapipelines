package co.datapipelines.pages.store

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class OperatorPackageTest {
    @Test
    fun `the operator receives only the original settlement inputs and their exact manifest`() {
        val root =
            generateSequence(
                Path.of("").toAbsolutePath(),
            ) { it.parent }.first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
        val original = root.resolve("modules/application/src/main/resources/write-settlement/v1")
        val entries = setOf("install.sql", "verify.sql", "SHA256SUMS")
        val packaged =
            entries.associateWith { file ->
                val resource = checkNotNull(javaClass.getResourceAsStream("/write-settlement/v1/$file"))
                resource.use { it.readBytes() }.also { it.contentEquals(Files.readAllBytes(original.resolve(file))) shouldBe true }
            }
        val lines =
            packaged
                .getValue("SHA256SUMS")
                .toString(Charsets.UTF_8)
                .lines()
                .filter(String::isNotBlank)
        lines shouldBe
            listOf("install.sql", "verify.sql").map { file ->
                val digest = MessageDigest.getInstance("SHA-256").digest(packaged.getValue(file))
                "${HexFormat.of().formatHex(digest)}  $file"
            }
        javaClass.classLoader.getResource("co/datapipelines/application/pages/DesignCompatibility.class") shouldBe null
    }
}
