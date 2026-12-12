import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.MalformedInputException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class OwnedProcessRunTest {
    @TempDir
    lateinit var dir: Path

    private val log get() = dir.resolve("tap")
    private val record get() = dir.resolve("owner")
    private val owned = mutableListOf<ObservedOwnedProcess>()
    private val fixtures = mutableListOf<Path>()

    @AfterEach
    fun endFixtures() {
        owned.asReversed().forEach { process ->
            process.signal(force = true)
            process.handle.onExit().get(PATIENCE_SECONDS, TimeUnit.SECONDS)
        }
        fixtures.forEach { Files.writeString(it.resolve("stop"), "") }
        assertExited(owned)
        println("leftover: none")
    }

    @Test
    fun interruption() {
        val fixture = fixture("old-run")
        val bystander = startBystander()
        val running = startRun(fixture, OwnedProcessRun())
        Files.createFile(fixture.resolve("go"))
        val tree = ready(fixture, log)

        running.thread.interrupt()
        val outcome = running.outcome.get(PATIENCE_SECONDS, TimeUnit.SECONDS)
        assertExited(tree)
        assertTrue(outcome.failure is InterruptedException, "outcome was $outcome")
        assertTrue(outcome.interrupted, "interrupted flag was cleared")
        assertFalse(Files.exists(record))
        assertAlive(bystander)
        val length = Files.size(log)
        Thread.sleep(HEARTBEAT_MILLIS * 3)
        assertEquals(length, Files.size(log))
    }

    @Test
    fun timeout() {
        val fixture = fixture("old-run")
        val bystander = startBystander()
        val clock = ForcedProcessClock(PATIENCE_SECONDS) { BOUND.toNanos() + 1L }
        val running = startRun(fixture, OwnedProcessRun(clock::read))
        val tree = forceAfterReady(fixture, clock)

        val outcome = running.outcome.get(PATIENCE_SECONDS, TimeUnit.SECONDS)
        assertExited(tree)
        assertTrue(outcome.failure is OwnedProcessRun.TimedOut, "outcome was $outcome")
        assertFalse(Files.exists(record))
        assertAlive(bystander)
    }

    @Test
    fun exceptionalWait() {
        val fixture = fixture("old-run")
        val expected = IllegalStateException("clock stopped")
        val clock = ForcedProcessClock(PATIENCE_SECONDS) { throw expected }
        val running = startRun(fixture, OwnedProcessRun(clock::read))
        val tree = forceAfterReady(fixture, clock)

        val outcome = running.outcome.get(PATIENCE_SECONDS, TimeUnit.SECONDS)
        assertExited(tree)
        assertSame(expected, outcome.failure)
        assertFalse(Files.exists(record))
    }

    @Test
    fun normalExit() {
        assertEquals(7, runCommand("printf 'stdout\\n'; printf 'stderr\\n' >&2; exit 7"))
        assertEquals(listOf("stdout", "stderr"), Files.readAllLines(log))
        assertFalse(Files.exists(record))
    }

    @Test
    fun shortLivedChildrenAreReapedWhileThePayloadRuns() {
        val launch =
            if (OwnedProcessCommand.usesLinuxSubreaper) {
                // The intermediary exits before the background child, which must then be reaped by the supervisor.
                """sh -c 'sleep 0.1 & echo $!' > child"""
            } else {
                """sleep 0.1 & echo $! > child; wait $!"""
            }
        val command =
            """
            $launch
            read -r child < child || exit 18
            for ((i=0; i<100; i++)); do
                kill -0 "${'$'}child" 2>/dev/null || exit 7
                sleep 0.05
            done
            exit 19
            """.trimIndent()
        assertEquals(7, runCommand(command), "short-lived child still occupied its PID until the payload exited")
    }

    @Test
    fun normalExitDrainsChildrenUnderThePlatformOwner() {
        val adopt = OwnedProcessCommand.usesLinuxSubreaper
        val runner = if (adopt) runnerWithDelayedObservation() else OwnedProcessRun()
        val command =
            if (adopt) {
                """echo $$ > root; while [ ! -e go ]; do sleep 0.01; done; sleep 10 & echo $! > child; exit 7"""
            } else {
                // ProcessHandle observes live trees. Keep the parent until the child's identity is persisted.
                """sleep 10 & child=$!; echo "${'$'}child" > child; until grep -q "^${'$'}child " owner; do sleep 0.01; done; exit 7"""
            }
        assertEquals(7, runner.run(listOf("sh", "-c", command), dir, log, BOUND, record))
        val childPid = Files.readString(dir.resolve("child")).trim().toLong()
        assertFalse(ProcessHandle.of(childPid).map { it.isAlive }.orElse(false), "surviving child $childPid")
        assertFalse(Files.exists(record))
    }

    private fun runnerWithDelayedObservation(): OwnedProcessRun {
        val readyFile = dir.resolve("root")
        var released = false
        return OwnedProcessRun(nanoTime = {
            if (!released) {
                released = true
                await("root waiting to fork") { Files.exists(readyFile) && Files.size(readyFile) > 0 }
                val rootPid = Files.readString(readyFile).trim().toLong()
                Files.createFile(dir.resolve("go"))
                await("root exit before next observation") { !ProcessHandle.of(rootPid).map { it.isAlive }.orElse(false) }
            }
            System.nanoTime()
        })
    }

    @Test
    fun batchesShareLockAndStreamOutputOnFailure() {
        Files.writeString(log, "stale")
        val runner = OwnedProcessRun()
        runner.withRecord(record) { session ->
            Files.writeString(log, "")
            assertEquals(0, session.run(listOf("sh", "-c", "echo passed"), dir, log, BOUND, append = true))
            assertThrows<OverlappingFileLockException> { runCommand("echo trespass") }
            val failed = session.run(listOf("sh", "-c", "echo partial; exit 7"), dir, log, BOUND, append = true)
            assertEquals(7, failed)
            assertEquals(listOf("passed", "partial"), Files.readAllLines(log))
        }
    }

    @Test
    fun nextRunReapsOrphansBeforeOpeningLog() {
        val (launcher, tree) = recordedTree()
        launcher.signal(force = true)
        launcher.handle.onExit().get(PATIENCE_SECONDS, TimeUnit.SECONDS)
        assertAlive(tree)
        awaitHeartbeat(log)

        val oldPids = tree.joinToString(" ") { it.handle.pid().toString() }
        val exit = runCommand("printf 'new-run\\n'; for pid in $oldPids; do kill -0 \"\$pid\" 2>/dev/null && exit 19; done; true")
        if (tree.any { it.isSameLiveProcess() }) {
            await("old-run wrote to the fresh log") { Files.readString(log).contains("old-run") }
        }
        assertExited(tree)
        assertEquals(0, exit, "new child could still see an old process")
        assertEquals(listOf("new-run"), Files.readAllLines(log))
        assertFalse(Files.exists(record))
    }

    @Test
    fun shutdownHookReapsTree() {
        val (launcher, tree) = recordedTree()
        launcher.signal(force = false)
        launcher.handle.onExit().get(PATIENCE_SECONDS, TimeUnit.SECONDS)
        assertExited(tree)
        assertFalse(Files.exists(record))
    }

    @Test
    fun recycledPidIsIgnored() {
        val bystander = startBystander()
        val child = bystander.last()
        Files.writeString(record, "${child.handle.pid()} ${child.start.minusSeconds(1)}\n")

        assertEquals(0, runCommand("true"))
        assertAlive(bystander)
        assertFalse(Files.exists(record))
    }

    @Test
    fun unreadableRecordIsReplaced() {
        val bystander = startBystander()
        val child = bystander.last()
        val validRow = "${child.handle.pid()} ${child.start}\n".toByteArray()
        Files.write(record, validRow + byteArrayOf(-1)) // An invalid UTF-8 byte makes the whole record unreadable.
        assertThrows<MalformedInputException> { Files.readAllLines(record) }

        val fixture = fixture("new-run")
        val running = startRun(fixture, OwnedProcessRun())
        Files.createFile(fixture.resolve("go"))
        val tree = ready(fixture, log)
        awaitRecord(tree)
        assertAlive(bystander)
        Files.createFile(fixture.resolve("stop"))
        assertEquals(0, running.outcome.get(PATIENCE_SECONDS, TimeUnit.SECONDS).exit)
        assertExited(tree)
        assertFalse(Files.exists(record))
    }

    private fun recordedTree(): Pair<ObservedOwnedProcess, List<ObservedOwnedProcess>> {
        val fixture = fixture("old-run")
        val launcher = OwnedProcessRunChild.start(dir, fixture, log, record)
        val observed = remember(launcher.toHandle(), dir)
        Files.createFile(fixture.resolve("go"))
        val tree = ready(fixture, log)
        awaitRecord(tree)
        return observed to tree
    }

    private fun awaitRecord(tree: List<ObservedOwnedProcess>) {
        val lines = tree.map { "${it.handle.pid()} ${it.start}" }
        await("owner record contains $lines") { Files.exists(record) && Files.readAllLines(record).containsAll(lines) }
    }

    private fun startBystander(): List<ObservedOwnedProcess> {
        val fixture = fixture("bystander")
        val output = fixture.resolve("out")
        val process =
            ProcessBuilder("bash", fixture.resolve("heartbeat.sh").toString(), output.toString())
                .directory(fixture.toFile())
                .redirectOutput(output.toFile())
                .start()
        remember(process.toHandle(), fixture)
        Files.createFile(fixture.resolve("go"))
        return ready(fixture, output)
    }

    private fun startRun(
        fixture: Path,
        runner: OwnedProcessRun,
    ): Running {
        val outcome =
            FutureTask {
                try {
                    Outcome(runCommand(fixture, runner), null, Thread.currentThread().isInterrupted)
                } catch (failure: Exception) {
                    Outcome(null, failure, Thread.currentThread().isInterrupted)
                }
            }
        val thread = Thread(outcome, "owned-process-test").apply { isDaemon = true }
        thread.start()
        return Running(thread, outcome)
    }

    private fun runCommand(
        fixture: Path,
        runner: OwnedProcessRun,
    ): Int = runner.run(listOf("bash", fixture.resolve("heartbeat.sh").toString(), log.toString()), fixture, log, BOUND, record)

    private fun runCommand(command: String): Int = OwnedProcessRun().run(listOf("bash", "-c", command), dir, log, BOUND, record)

    private fun forceAfterReady(
        fixture: Path,
        clock: ForcedProcessClock,
    ): List<ObservedOwnedProcess> {
        assertTrue(clock.waiting.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "wait clock was never read")
        Files.createFile(fixture.resolve("go"))
        return ready(fixture, log).also { clock.release.countDown() }
    }

    private fun ready(
        fixture: Path,
        output: Path,
    ): List<ObservedOwnedProcess> {
        val ready = fixture.resolve("ready")
        await("READY at $ready") { Files.exists(ready) && Files.readString(ready).endsWith("\n") }
        val pids =
            Files
                .readString(ready)
                .trim()
                .split(" ")
                .map(String::toLong)
        assertEquals(2, pids.size)
        val tree = pids.map { remember(ProcessHandle.of(it).orElseThrow(), fixture) }
        assertEquals(tree.first().handle.pid(), tree.last().parent)
        assertAlive(tree)
        awaitHeartbeat(output)
        return tree
    }

    private fun awaitHeartbeat(log: Path) {
        val initialSize = Files.size(log)
        await("heartbeat growth in $log") { Files.size(log) > initialSize }
    }

    private fun fixture(label: String): Path {
        val path = Files.createDirectory(dir.resolve(label))
        fixtures.add(path)
        OwnedProcessRunChild.writeHeartbeatScript(path, label, HEARTBEAT_SECONDS)
        return path
    }

    private fun remember(
        handle: ProcessHandle,
        cwd: Path,
    ): ObservedOwnedProcess =
        ObservedOwnedProcess(
            handle,
            handle.info().startInstant().orElseThrow(),
            handle.info().command().orElseThrow(),
            cwd,
            handle.parent().orElseThrow().pid(),
        ).also { if (owned.none { other -> other.handle == handle }) owned.add(it) }

    private fun assertAlive(tree: List<ObservedOwnedProcess>) {
        tree.forEach { assertTrue(it.isSameLiveProcess(), "owned process pid=${it.handle.pid()} ended early") }
    }

    private fun assertExited(tree: List<ObservedOwnedProcess>) {
        val survivors = tree.filter { it.isSameLiveProcess() }.map { it.handle.pid() }
        assertTrue(survivors.isEmpty(), "surviving owned pids=$survivors")
        tree.forEach { it.handle.onExit().get(PATIENCE_SECONDS, TimeUnit.SECONDS) }
    }

    private data class Running(
        val thread: Thread,
        val outcome: FutureTask<Outcome>,
    )

    private data class Outcome(
        val exit: Int?,
        val failure: Exception?,
        val interrupted: Boolean,
    )

    private companion object {
        val BOUND: Duration = Duration.ofMinutes(5)
        const val HEARTBEAT_SECONDS = 1L
        val HEARTBEAT_MILLIS = TimeUnit.SECONDS.toMillis(HEARTBEAT_SECONDS)
        const val PATIENCE_SECONDS = 30L
        const val POLL_MILLIS = 10L

        fun await(
            description: String,
            condition: () -> Boolean,
        ) {
            val start = System.nanoTime()
            while (!condition()) {
                check(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS)) { "did not observe $description" }
                Thread.sleep(POLL_MILLIS)
            }
        }
    }
}
