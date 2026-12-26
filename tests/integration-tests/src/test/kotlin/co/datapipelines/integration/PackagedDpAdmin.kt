package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** The packaged host command: the built jar behind `scripts/dp-admin`'s own command line. Moved here from `DpAdminCliE2eTest`. */
internal object PackagedDpAdmin {
    private const val CHILD_TIMEOUT_SECONDS = 120L

    /**
     * Runs `scripts/dp-admin` as packaged: its `exec java …` line, read from the script itself, with
     * `java` replaced by this JVM's launcher, `/app/datapipelines.jar` by the built jar and `"$@"` by [args].
     * One argument is added, first, as every child JVM a test starts carries it: its own temp directory
     * (DEVELOPMENT.md §9.7, `ChildJvmTempDirectoryGuardTest`). The child runs in [directory], or in this JVM's own, and
     * reads [stdin] to its end. A [release] stands in for the built jar, and then [PackagedLaunch] checks the command.
     */
    fun run(
        db: SharedE2e.SharedPostgresRef,
        vararg args: String,
        directory: Path? = null,
        stdin: ByteArray = byteArrayOf(),
        release: Path? = null,
        extra: Map<String, String> = emptyMap(),
    ): DpAdminCli.Result {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val environment = environment(db) + extra
        val scriptArguments =
            release?.let { command(it, requireNotNull(directory), environment) } ?: wrapperArguments(jarFile().absolutePath)
        val stdout = Files.createTempFile("dp-admin-wrapper", ".out").toFile()
        val stderr = Files.createTempFile("dp-admin-wrapper", ".err").toFile()
        val builder =
            ProcessBuilder(
                listOf(javaBin, "-Djava.io.tmpdir=${childTempDirectory("dp-admin-wrapper")}") + scriptArguments + args.toList(),
            ).directory(directory?.toFile()).redirectOutput(stdout).redirectError(stderr)
        PackagedLaunch.clean(builder.environment())
        builder.environment().putAll(environment)
        val child = builder.start()
        try {
            child.outputStream.use { it.write(stdin) }
            check(child.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "dp-admin child did not exit within $CHILD_TIMEOUT_SECONDS s" }
            return DpAdminCli.Result(child.exitValue(), stdout.readText(StandardCharsets.UTF_8), stderr.readText(StandardCharsets.UTF_8))
        } finally {
            child.destroyForcibly()
            stdout.delete()
            stderr.delete()
        }
    }

    /** The restricted login of [db] and a fresh key, as the container's environment gives them to the script. */
    fun environment(db: SharedE2e.SharedPostgresRef): Map<String, String> =
        mapOf(
            "SPRING_DATASOURCE_URL" to db.jdbcUrl,
            "SPRING_DATASOURCE_USERNAME" to MetadataLogins.RUNTIME,
            "SPRING_DATASOURCE_PASSWORD" to db.password,
            "DATAPIPELINES_DB_ENCRYPTION_KEY" to E2eSession.newSecret(),
        )

    /** The script's command line over [release], checked before a process exists. */
    fun command(
        release: Path,
        directory: Path,
        environment: Map<String, String>,
    ): List<String> = PackagedLaunch.command(release, directory, wrapperArguments(release.toString()), environment, listOf("-Xmx768m"))

    /** The script's `exec java` arguments after `java`, with the jar path replaced and `"$@"` removed. */
    private fun wrapperArguments(jarPath: String): List<String> {
        val script = File(repoRoot(), "scripts/dp-admin").readLines()
        val start = script.indexOfFirst { it.trimStart().startsWith("exec java") }
        check(start >= 0) { "scripts/dp-admin has no 'exec java' line" }
        val lines = mutableListOf<String>()
        var i = start
        while (true) {
            val line = script[i].trimEnd()
            lines += line.removeSuffix("\\").trim()
            if (!line.endsWith("\\")) break
            i++
        }
        val tokens =
            lines
                .joinToString(" ")
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .drop(1)
        tokens.first() shouldBe "java"
        tokens.count { it == "/app/datapipelines.jar" } shouldBe 1
        tokens.last() shouldBe "\"\$@\""
        return tokens.drop(1).dropLast(1).map { if (it == "/app/datapipelines.jar") jarPath else it }
    }

    private fun childTempDirectory(name: String): Path = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), name))

    /** The built boot jar, located as [JarSmokeE2eTest] locates it (the test task depends on `:modules:app:bootJar`). */
    private fun jarFile(): File {
        val jar = System.getProperty("jarSmoke.jar")?.let(::File) ?: File(repoRoot(), "modules/app/build/libs/datapipelines-app.jar")
        check(jar.isFile) { "bootJar output not found at ${jar.absolutePath}; the integration test task depends on :modules:app:bootJar" }
        return jar
    }

    fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile
        }
        return requireNotNull(dir) { "Could not locate repository root (no settings.gradle.kts on any ancestor)" }
    }
}
