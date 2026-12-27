package co.datapipelines.pages.store

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class OperatorPackageTest {
    @Test
    fun `the installed host launcher reports only the closed refusal without deployment intent`(
        @TempDir directory: Path,
    ) {
        val launcher = Path.of("build/install/dp-pages-store/bin/dp-pages-store").toAbsolutePath()
        val mutex = directory.resolve("enrollment.lock")
        val request = listOf("enroll", "--installation", "4216811d-8da3-4ab1-a43e-8f768b426c69")
        val unavailable = """{"code":"page.unavailable"}"""
        val help = "Usage: dp-pages-store <command> <options>"

        fun invoke(
            arguments: List<String>,
            lock: String,
            code: Int,
            expected: String,
        ) {
            val command = ProcessBuilder(listOf(launcher.toString()) + arguments)
            val env = command.environment()
            env.keys.retainAll(setOf("PATH", "JAVA_HOME"))
            env["DP_PAGES_CUSTODY_LOCK_FILE"] = lock
            val process = command.start()
            process.outputStream.close()
            try {
                process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
                process.exitValue() shouldBe code
                process.inputStream.readAllBytes().size shouldBe 0
                process.errorStream.readAllBytes().decodeToString() shouldBe expected + "\n"
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
        invoke(listOf("invalid"), mutex.toString(), 2, help)
        invoke(request, mutex.toString(), 1, unavailable)
        listOf("", "relative", directory.toString()).forEach { invoke(request, it, 1, unavailable) }
        val held = ProcessBuilder("flock", "-xn", mutex.toString(), "bash", "-c", "echo acquired; read -r release").start()
        try {
            held.inputStream.bufferedReader().readLine() shouldBe "acquired"
            invoke(request, mutex.toString(), 1, unavailable)
        } finally {
            held.outputStream.close()
            held.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
        }
        invoke(listOf("invalid"), mutex.toString(), 2, help)
    }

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
