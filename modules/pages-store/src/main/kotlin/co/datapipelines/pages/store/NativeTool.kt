package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessLocation
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The password of one native client, in a private file that only this process's children can name. It never reaches an
 * argument or an environment value, and it is gone when the operation closes.
 */
internal class PasswordFile(
    target: WitnessLocation.Postgres,
    login: DatabaseLogin,
) : AutoCloseable {
    val path: Path = Files.createTempFile("dp-pages-", ".pgpass", PRIVATE)

    init {
        val entry = listOf(target.host, "${target.port}", "*", login.username, login.password).joinToString(":") { escape(it) }
        Files.writeString(path, "$entry\n")
    }

    override fun close() {
        Files.deleteIfExists(path)
    }

    private fun escape(field: String) = field.replace("\\", "\\\\").replace(":", "\\:")

    private companion object {
        val PRIVATE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
    }
}

/** One supervised native PostgreSQL client. Its output is always drained, bounded and kept out of diagnostics. */
internal class NativeTool private constructor(
    private val process: Process,
) : AutoCloseable {
    private val hook = Thread { stop() }
    private val drain = thread(isDaemon = true, name = "dp-pages-native-output") { discard(process.inputStream) }

    init {
        Runtime.getRuntime().addShutdownHook(hook)
    }

    val alive: Boolean get() = process.isAlive

    /** Only a definite exit 0 inside the budget counts. Everything else ends the child and refuses. */
    fun awaitSuccess(deadline: OperationDeadline) {
        val finished = process.waitFor(deadline.remaining().toMillis(), TimeUnit.MILLISECONDS)
        if (!finished || process.exitValue() != 0) throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    private fun stop() {
        process.descendants().forEach { it.destroy() }
        process.destroy()
        if (!process.waitFor(GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly().waitFor()
        }
    }

    override fun close() {
        stop()
        drain.join(GRACE.toMillis())
        runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
    }

    companion object {
        private val GRACE: Duration = Duration.ofSeconds(5)
        private val PROCESS = setOf("PATH", "HOME", "LANG", "LC_ALL", "TMPDIR")

        /** The operator's transport rules for libpq. A child that lost them would fall back to an unverified connection. */
        private val TRANSPORT = setOf("PGSSLMODE", "PGSSLROOTCERT", "PGSSLCERT", "PGSSLKEY", "PGCHANNELBINDING")
        private val INHERITED = PROCESS + TRANSPORT
        private const val BUFFER = 8_192

        fun start(
            command: List<String>,
            password: PasswordFile? = null,
        ): NativeTool {
            val builder = ProcessBuilder(command).redirectErrorStream(true)
            builder.environment().keys.retainAll(INHERITED)
            builder.environment()["PGCONNECT_TIMEOUT"] = "5"
            password?.let { builder.environment()["PGPASSFILE"] = it.path.toString() }
            val process = builder.start()
            process.outputStream.close()
            return NativeTool(process)
        }

        fun run(
            command: List<String>,
            deadline: OperationDeadline,
            password: PasswordFile? = null,
        ) = start(command, password).use { it.awaitSuccess(deadline) }

        /** A libpq connection string. The session tag is part of it, so the first packet already carries it. */
        fun connection(
            target: WitnessLocation.Postgres,
            login: DatabaseLogin,
            application: String,
        ): String =
            listOf("host" to target.host, "port" to "${target.port}", "user" to login.username, "application_name" to application)
                .joinToString(" ") { (key, value) -> "$key='${value.replace("\\", "\\\\").replace("'", "\\'")}'" }

        private fun discard(output: InputStream) {
            val buffer = ByteArray(BUFFER)
            runCatching {
                do {
                    val read = output.read(buffer)
                } while (read >= 0)
            }
        }
    }
}
