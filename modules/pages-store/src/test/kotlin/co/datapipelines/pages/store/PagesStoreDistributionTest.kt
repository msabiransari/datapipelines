package co.datapipelines.pages.store

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile

/**
 * Verifies the shipped `dp-pages-store` distribution (`installDist` and `distTar`):
 * - byte-for-byte SQL packs (`write-settlement/v1`, `content-store/v1`, `witness/custody-v1`)
 * - executable `bin/dp-pages-permit-helper` and `libexec/custody.sh`
 * - zero Application classes/JARs and zero Netty JARs on the operator classpath
 * - `DP_PAGES_STORE_JVM_TMPDIR` wrapper insertion immediately after `$JAVACMD` (including paths with spaces)
 */
class PagesStoreDistributionTest {
    private val repoRoot: Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }

    private val distDir: Path = Path.of("build/install/dp-pages-store").toAbsolutePath()

    @Test
    fun `installDist and distTar carry byte-identical SQL packs, executable helper, and clean classpath`() {
        val requiredFiles =
            mapOf(
                "share/write-settlement/v1/install.sql" to repoRoot.resolve("modules/application/src/main/resources/write-settlement/v1/install.sql"),
                "share/write-settlement/v1/verify.sql" to repoRoot.resolve("modules/application/src/main/resources/write-settlement/v1/verify.sql"),
                "share/write-settlement/v1/SHA256SUMS" to repoRoot.resolve("modules/application/src/main/resources/write-settlement/v1/SHA256SUMS"),
                "share/content-store/v1/install.sql" to repoRoot.resolve("modules/pages-store/src/main/resources/content-store/v1/install.sql"),
                "share/content-store/v1/SHA256SUMS" to repoRoot.resolve("modules/pages-store/src/main/resources/content-store/v1/SHA256SUMS"),
                "share/witness/custody-v1/install.sql" to repoRoot.resolve("modules/pages-store/src/main/resources/witness/custody-v1/install.sql"),
                "share/witness/custody-v1/verify.sql" to repoRoot.resolve("modules/pages-store/src/main/resources/witness/custody-v1/verify.sql"),
                "share/witness/custody-v1/SHA256SUMS" to repoRoot.resolve("modules/pages-store/src/main/resources/witness/custody-v1/SHA256SUMS"),
                "libexec/custody.sh" to repoRoot.resolve("deploy/pages/custody.sh"),
                "bin/dp-pages-permit-helper" to repoRoot.resolve("modules/pages-store/src/main/dist/bin/dp-pages-permit-helper"),
            )

        requiredFiles.forEach { (rel, src) ->
            val target = distDir.resolve(rel)
            Files.isRegularFile(target) shouldBe true
            Files.readAllBytes(target).contentEquals(Files.readAllBytes(src)) shouldBe true
        }
        val helper = distDir.resolve("bin/dp-pages-permit-helper")
        Files.getPosixFilePermissions(helper).contains(OWNER_EXECUTE) shouldBe true

        // Zero Application classes/JARs and zero Netty JARs in installDist/lib.
        val libDir = distDir.resolve("lib")
        val jars = Files.list(libDir).use { s -> s.filter { it.toString().endsWith(".jar") }.toList() }
        jars.none { it.fileName.toString().contains("netty", ignoreCase = true) } shouldBe true
        jars.none { it.fileName.toString().startsWith("application-") } shouldBe true
        jars.forEach { jar ->
            JarFile(jar.toFile()).use { jf ->
                val entries = jf.entries().asSequence().map { it.name }.toList()
                entries.none { it.startsWith("co/datapipelines/application/") } shouldBe true
            }
        }

        // Verify distTar also contains the same files with helper executable bit set.
        val distTar =
            Files.list(Path.of("build/distributions").toAbsolutePath()).use { s ->
                s.filter { it.toString().endsWith(".tar") }.findFirst().orElseThrow()
            }
        val tarList = ProcessBuilder("tar", "-tvf", distTar.toString()).start()
        val listing = tarList.inputStream.bufferedReader().readText()
        tarList.waitFor(10, TimeUnit.SECONDS) shouldBe true
        tarList.exitValue() shouldBe 0
        requiredFiles.keys.forEach { rel ->
            listing.contains(rel) shouldBe true
        }
        val helperLine = listing.lines().first { it.endsWith("bin/dp-pages-permit-helper") }
        helperLine.startsWith("-rwx") shouldBe true
        listing shouldNotContain "netty"
    }

    @Test
    fun `shipped wrapper injects DP_PAGES_STORE_JVM_TMPDIR with spaces right after JAVACMD`(
        @TempDir temp: Path,
    ) {
        val launcher = distDir.resolve("bin/dp-pages-store")
        val tmpWithSpaces = Files.createDirectories(temp.resolve("child tmp with spaces"))
        val argvCapture = temp.resolve("captured-argv.txt")
        val lockFile = temp.resolve("enrollment.lock")
        val realJava = Path.of(System.getProperty("java.home"), "bin", "java").toAbsolutePath()

        val fakeJavaHome = Files.createDirectories(temp.resolve("fake-jdk"))
        val fakeBin = Files.createDirectories(fakeJavaHome.resolve("bin"))
        val recorder = fakeBin.resolve("java")
        Files.writeString(
            recorder,
            """
            #!/usr/bin/env bash
            set -eu
            for arg in "$@"; do
                printf '%s\n' "${'$'}arg" >> "$argvCapture"
            done
            exec "$realJava" "$@"
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(recorder, PosixFilePermissions.fromString("rwxr-xr-x"))

        val pb =
            ProcessBuilder(
                "sh",
                launcher.toString(),
                "enroll",
                "--installation",
                "4216811d-8da3-4ab1-a43e-8f768b426c69",
            )
        val env = pb.environment()
        env.remove("JAVA_TOOL_OPTIONS")
        env.remove("JDK_JAVA_OPTIONS")
        env.remove("_JAVA_OPTIONS")
        env.remove("DP_PAGES_STORE_PROFILE")
        env["JAVA_HOME"] = fakeJavaHome.toString()
        env["DP_PAGES_STORE_JVM_TMPDIR"] = tmpWithSpaces.toString()
        env["DP_PAGES_CUSTODY_LOCK_FILE"] = lockFile.toString()

        val proc = pb.start()
        proc.outputStream.close()
        proc.waitFor(15, TimeUnit.SECONDS) shouldBe true
        proc.exitValue() shouldBe 1
        proc.inputStream.readAllBytes().size shouldBe 0
        proc.errorStream.readAllBytes().decodeToString() shouldBe """{"code":"page.unavailable"}""" + "\n"

        val recorded = Files.readAllLines(argvCapture)
        recorded.first() shouldBe "-Djava.io.tmpdir=$tmpWithSpaces"
        recorded shouldContain "co.datapipelines.pages.store.PagesStoreMain"
    }
}
