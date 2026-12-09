import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/** Launches one process tree and owns its log until the run ends. The clock measures elapsed time in nanoseconds. */
class OwnedProcessRun(
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** The command outlived its allotted run time. */
    class TimedOut : RuntimeException()

    /** Reaps the previous run before opening [log], then returns the new command's exit status. */
    fun run(
        command: List<String>,
        directory: Path,
        log: Path,
        bound: Duration,
        record: Path,
        environment: Map<String, String> = emptyMap(),
    ): Int {
        require(!bound.isNegative) { "Negative process bound: $bound" }
        val owner = OwnerRecord(record)
        Files.createDirectories(record.toAbsolutePath().parent)
        Files.createDirectories(log.toAbsolutePath().parent)
        return try {
            withOwnerLock(owner) { launch(command, directory, log, bound, owner, environment) }
        } catch (interrupt: ClosedByInterruptException) {
            // Cancellation may land during an owner-record refresh as well as during Process.waitFor.
            Thread.currentThread().interrupt()
            throw InterruptedException().apply { initCause(interrupt) }
        }
    }

    private fun withOwnerLock(
        owner: OwnerRecord,
        runCommand: () -> Int,
    ): Int {
        // Keep the lock file in place. Removing a locked inode would admit another writer on a different inode.
        FileChannel.open(owner.lock, CREATE, WRITE).use { channel ->
            val lock = checkNotNull(channel.tryLock()) { "Another process run owns ${owner.lock}" }
            return lock.use {
                owner.reap()
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                runCommand()
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Cleanup must also run when the wait throws an Error.
    private fun launch(
        command: List<String>,
        directory: Path,
        log: Path,
        bound: Duration,
        owner: OwnerRecord,
        environment: Map<String, String>,
    ): Int {
        val active = ActiveRun(owner)
        val runtime = Runtime.getRuntime()
        val hook = Thread({ active.finish(terminate = true) }, "owned-process-cleanup")
        runtime.addShutdownHook(hook)
        var failure: Throwable? = null
        try {
            val process = active.start(command, directory, log, environment)
            return await(process, bound, active)
        } catch (thrown: Throwable) {
            failure = thrown
            throw thrown
        } finally {
            finish(active, failure, runtime, hook)
        }
    }

    private fun await(
        process: Process,
        bound: Duration,
        active: ActiveRun,
    ): Int {
        val started = nanoTime()
        val limit = bound.toNanos()
        while (true) {
            val remaining = (limit - (nanoTime() - started)).coerceAtLeast(0)
            if (process.waitFor(minOf(remaining, REFRESH_NANOS), TimeUnit.NANOSECONDS)) {
                return process.exitValue()
            }
            if (remaining == 0L) throw TimedOut()
            active.refresh()
        }
    }

    @Suppress("TooGenericExceptionCaught") // Keep the original failure even if cleanup throws.
    private fun finish(active: ActiveRun, failure: Throwable?, runtime: Runtime, hook: Thread) {
        try {
            active.finish(terminate = failure != null)
        } catch (cleanup: Throwable) {
            if (failure == null) throw cleanup
            failure.addSuppressed(cleanup)
        } finally {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            try {
                runtime.removeShutdownHook(hook)
            } catch (_: IllegalStateException) {
                // The JVM is already shutting down. The hook shares the same cleanup with this thread.
            }
        }
    }

    private class ActiveRun(
        private val owner: OwnerRecord,
    ) {
        private val tree = ProcessTree()
        private var root: Process? = null
        private var finished = false
        private var lastRecorded = emptySet<Identity>()

        @Synchronized
        fun start(
            command: List<String>,
            directory: Path,
            log: Path,
            environment: Map<String, String>,
        ): Process {
            check(!finished) { "JVM shut down before process launch" }
            val builder =
                ProcessBuilder(command)
                    .directory(directory.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
            if (environment.isNotEmpty()) {
                builder.environment().putAll(environment)
            }
            val process = builder.start()
            root = process
            refresh()
            return process
        }

        @Synchronized
        fun refresh() {
            if (finished) return
            root?.toHandle()?.let(tree::add)
            tree.observe()
            val identities = tree.identities()
            if (identities != lastRecorded) {
                owner.write(identities)
                lastRecorded = identities
            }
        }

        @Synchronized
        @Suppress("TooGenericExceptionCaught") // Retain the record when cleanup fails, including Errors.
        fun finish(terminate: Boolean) {
            if (finished) return
            finished = true
            if (terminate) {
                try {
                    root?.toHandle()?.let(tree::add)
                    tree.stop()
                } catch (failure: Throwable) {
                    try {
                        owner.write(tree.identities())
                    } catch (writeFailure: Throwable) {
                        failure.addSuppressed(writeFailure)
                    }
                    throw failure
                }
            }
            owner.clear()
        }
    }

    private class ProcessTree {
        private val handles = linkedMapOf<Identity, ProcessHandle>()

        fun add(handle: ProcessHandle) {
            val start = handle.info().startInstant().orElse(null)
            if (start != null) add(Identity(handle.pid(), start), handle)
        }

        fun add(
            identity: Identity,
            handle: ProcessHandle,
        ) {
            if (identity.matches(handle)) handles.putIfAbsent(identity, handle)
        }

        fun identities(): Set<Identity> = handles.keys.toSet()

        fun observe() {
            // Snapshot before signalling. Scan a subtree once, even when many of its children are already known.
            val scanned = mutableSetOf<ProcessHandle>()
            for ((identity, handle) in handles.toList()) {
                if (handle in scanned || !identity.matches(handle)) continue
                handle.descendants().use { descendants ->
                    descendants.forEach { child ->
                        scanned.add(child)
                        add(child)
                    }
                }
            }
        }

        fun stop() {
            val started = System.nanoTime()
            val exits = linkedMapOf<Identity, CompletableFuture<ProcessHandle>>()
            var interrupted = Thread.interrupted()
            try {
                while (true) {
                    observe()
                    val watched = exits.size
                    signalAndWatch(exits)
                    val pending = exits.filterValues { !it.isDone }.keys
                    val live = handles.filter { (identity, handle) -> identity.matches(handle) }.keys
                    if (pending.isEmpty() && live.isEmpty() && exits.size == watched) return
                    check(System.nanoTime() - started < CLEANUP_NANOS) {
                        "Process cleanup exceeded ${CLEANUP_SECONDS}s: ${(live + pending).joinToString()}"
                    }
                    LockSupport.parkNanos(CLEANUP_POLL_NANOS)
                    interrupted = Thread.interrupted() || interrupted
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }

        private fun signalAndWatch(exits: MutableMap<Identity, CompletableFuture<ProcessHandle>>) {
            for ((identity, handle) in handles.entries.toList().asReversed()) {
                if (identity in exits) continue
                exits[identity] = handle.onExit()
                if (identity.matches(handle)) handle.destroyForcibly()
            }
        }
    }

    private class OwnerRecord(
        private val path: Path,
    ) {
        val lock: Path = path.resolveSibling("${path.fileName}.lock")
        private val staging: Path = path.resolveSibling("${path.fileName}.tmp")

        fun reap() {
            val tree = ProcessTree()
            for (identity in read()) {
                val handle = ProcessHandle.of(identity.pid).orElse(null)
                if (handle != null) tree.add(identity, handle)
            }
            tree.stop()
            clear()
        }

        private fun read(): List<Identity> =
            try {
                Files.readAllLines(path).map(Identity::parse)
            } catch (interrupt: ClosedByInterruptException) {
                throw interrupt
            } catch (_: IOException) {
                emptyList()
            } catch (_: IllegalArgumentException) {
                emptyList()
            } catch (_: DateTimeParseException) {
                emptyList()
            }

        fun write(identities: Set<Identity>) {
            Files.write(staging, identities.map { "${it.pid} ${it.start}" })
            Files.move(staging, path, ATOMIC_MOVE, REPLACE_EXISTING)
        }

        fun clear() {
            Files.deleteIfExists(staging)
            Files.deleteIfExists(path)
        }
    }

    private data class Identity(
        val pid: Long,
        val start: Instant,
    ) {
        fun matches(handle: ProcessHandle): Boolean =
            handle.pid() == pid && handle.isAlive && handle.info().startInstant().orElse(null) == start

        companion object {
            fun parse(line: String): Identity {
                val fields = line.split(' ')
                require(fields.size == 2) { "Malformed process owner record" }
                val pid = fields[0].toLong()
                require(pid > 0) { "Invalid process owner pid" }
                return Identity(pid, Instant.parse(fields[1]))
            }
        }
    }

    private companion object {
        val REFRESH_NANOS = TimeUnit.MILLISECONDS.toNanos(100)
        const val CLEANUP_SECONDS = 10L
        val CLEANUP_NANOS = TimeUnit.SECONDS.toNanos(CLEANUP_SECONDS)
        val CLEANUP_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20)
    }
}
