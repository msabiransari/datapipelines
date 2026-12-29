package co.datapipelines.pages.store

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The PostgreSQL 16 client programs an operator host has installed, each run from the server's own image. A program sees
 * only the fixture directory, runs as the calling user, and carries a label that nothing outside this fixture has.
 */
internal class ContainerTools(
    private val root: Path,
) : AutoCloseable {
    private val label = "dp.lane.recovery-rig=${UUID.randomUUID()}"
    private val directory: Path = Files.createDirectories(root.resolve("native-tools"))

    val path: String get() = "$directory:${System.getenv("PATH")}"

    init {
        val me = "${Files.getAttribute(root, "unix:uid")}:${Files.getAttribute(root, "unix:gid")}"
        TOOLS.forEach { tool ->
            val script = directory.resolve(tool)
            Files.writeString(
                script,
                """
                #!/bin/sh
                exec docker -H unix://$ENGINE run --rm --init --network host --user $me --label $label \
                  -v "$root:$root" -e PGPASSFILE -e PGCONNECT_TIMEOUT -e PGSSLMODE $IMAGE $tool "${'$'}@"
                """.trimIndent() + "\n",
            )
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    override fun close() {
        val left = docker("ps", "-aq", "--filter", "label=$label").lines().filter { it.isNotBlank() }
        if (left.isNotEmpty()) docker("rm", "-f", *left.toTypedArray())
    }

    private fun docker(vararg arguments: String): String {
        val command = listOf("sh", "-c", "exec docker -H unix://$ENGINE \"\$@\"", "sh") + arguments
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(LIMIT_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output
    }

    companion object {
        const val ENGINE = "/run/docker.sock"
        const val IMAGE = "postgres:16-alpine"
        private const val LIMIT_SECONDS = 30L
        private val TOOLS = listOf("pg_basebackup", "pg_receivewal", "pg_verifybackup")
    }
}
