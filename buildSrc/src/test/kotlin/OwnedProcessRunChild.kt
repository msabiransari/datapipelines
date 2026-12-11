import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Launcher that can be stopped without stopping the JVM running the tests. */
object OwnedProcessRunChild {
    @JvmStatic
    fun main(args: Array<String>) {
        OwnedProcessRun().run(
            command = listOf("bash", args[0], args[2]),
            directory = Path.of(args[1]),
            log = Path.of(args[2]),
            bound = Duration.ofMinutes(5),
            record = Path.of(args[3]),
        )
    }

    fun start(
        dir: Path,
        fixture: Path,
        log: Path,
        record: Path,
    ): Process {
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val javaTmp = Files.createDirectory(dir.resolve("child-jvm-tmp"))
        val classpath =
            listOf(javaClass, OwnedProcessRun::class.java, Unit::class.java)
                .map {
                    Path.of(
                        it.protectionDomain.codeSource.location
                            .toURI(),
                    )
                }.distinct()
                .joinToString(File.pathSeparator)
        return ProcessBuilder(
            java.toString(),
            "-Djava.io.tmpdir=$javaTmp",
            "-cp",
            classpath,
            javaClass.name,
            fixture.resolve("heartbeat.sh").toString(),
            fixture.toString(),
            log.toString(),
            record.toString(),
        ).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(dir.resolve("launcher.log").toFile()).start()
    }

    fun writeHeartbeatScript(
        path: Path,
        label: String,
        periodSeconds: Long,
    ) {
        Files.writeString(
            path.resolve("heartbeat.sh"),
            """
            mkfifo pulse
            exec 3<>pulse
            heartbeat() {
              while [[ ! -f stop ]]; do
                printf '%s\n' '$label' >> "${'$'}1"
                read -r -t $periodSeconds <&3 || :
              done
            }
            while [[ ! -f go && ! -f stop ]]; do read -r -t $periodSeconds <&3 || :; done
            heartbeat "${'$'}1" &
            printf '%s %s\n' "${'$'}${'$'}" "${'$'}!" > ready
            heartbeat "${'$'}1"
            wait
            """.trimIndent(),
        )
    }
}

internal data class ObservedOwnedProcess(
    val handle: ProcessHandle,
    val start: Instant,
    val exe: String,
    val cwd: Path,
    val parent: Long,
) {
    fun isSameLiveProcess(): Boolean = handle.isAlive && handle.info().startInstant().orElse(null) == start

    fun signal(force: Boolean) {
        if (isSameLiveProcess()) {
            val currentParent = handle.parent().orElse(null)?.pid() ?: return
            println("signal force=$force pid=${handle.pid()} start=$start exe=$exe cwd=$cwd parent=$currentParent")
            if (isSameLiveProcess()) {
                if (force) handle.destroyForcibly() else handle.destroy()
            }
        }
    }
}

internal class ForcedProcessClock(
    private val patienceSeconds: Long,
    private val event: () -> Long,
) {
    val waiting = CountDownLatch(1)
    val release = CountDownLatch(1)
    private val started = AtomicBoolean()

    fun read(): Long {
        if (!started.getAndSet(true)) return 0
        waiting.countDown()
        check(release.await(patienceSeconds, TimeUnit.SECONDS)) { "test did not release clock" }
        return event()
    }
}
