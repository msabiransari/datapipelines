package co.datapipelines.pages.store

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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
        val jvmTemp = Files.createDirectories(directory.resolve("jvm-tmp"))

        fun invoke(
            arguments: List<String>,
            lock: String,
            code: Int,
            expected: String,
        ) {
            // The launcher is a POSIX start script that ends in a JVM; JAVA_OPTS gives that JVM its own temp
            // directory (DEVELOPMENT.md §9.7), and it carries no deployment configuration.
            val command = ProcessBuilder(listOf("sh", launcher.toString()) + arguments)
            val env = command.environment()
            env.keys.retainAll(setOf("PATH", "JAVA_HOME"))
            env["JAVA_OPTS"] = "-Djava.io.tmpdir=$jvmTemp"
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
        val holder = "exec flock -xn \"$0\" bash -c 'echo acquired; read -r release'"
        val held = ProcessBuilder("bash", "-c", holder, mutex.toString()).start()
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
        installedOperator().use { operator ->
            operator.getResource("co/datapipelines/pages/store/PagesStoreMain.class") shouldNotBe null
            operator.getResource("co/datapipelines/application/pages/DesignCompatibility.class") shouldBe null
        }
    }

    /** What the installed operator can load. The test classpath is wider: it holds the serving classes as a test peer. */
    private fun installedOperator(): URLClassLoader =
        Files.list(Path.of("build/install/dp-pages-store/lib").toAbsolutePath()).use { jars ->
            URLClassLoader(jars.map { it.toUri().toURL() }.toList().toTypedArray(), ClassLoader.getPlatformClassLoader())
        }

    @Test
    fun `installDist and the unpacked distTar hold no Application class or JAR at any archive depth`() {
        val outputs = listOf("build/install/dp-pages-store", "build/distributions").map { Path.of(it).toAbsolutePath() }
        outputs.forEach { output ->
            val result = ApplicationContentScan.scan(output)
            result.findings shouldBe emptyList()
            (result.classes > MINIMUM_CLASSES) shouldBe true
            (result.archives > 1) shouldBe true
        }
    }

    @Test
    fun `a nested Application JAR planted in an operator archive is identified and the clean copy passes`(
        @TempDir dir: Path,
    ) {
        val lib = Files.createDirectories(dir.resolve("dp-pages-store/lib"))
        val operator = lib.resolve("pages-store-plant.jar")
        val clean = "co/datapipelines/pages/store/Clean.class" to byteArrayOf(1)
        val application = zip("co/datapipelines/application/pages/Planted.class" to byteArrayOf(2))
        Files.write(operator, zip(clean, "nested/bundle.zip" to zip("lib/application-0.0.1rc.jar" to application)))
        val nested = "$operator!/nested/bundle.zip!/lib/application-0.0.1rc.jar"
        ApplicationContentScan.scan(dir).findings shouldBe
            listOf(nested, "$nested!/co/datapipelines/application/pages/Planted.class")
        Files.write(operator, zip(clean))
        val rerun = ApplicationContentScan.scan(dir)
        rerun.findings shouldBe emptyList()
        rerun.classes shouldBe 1
    }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private companion object {
        const val MINIMUM_CLASSES = 1000
    }
}
