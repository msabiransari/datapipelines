package co.datapipelines.pages.witness

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The host witness service checks the custody directory before every request it serves. The operator's commands write
 * into the same directory under the writer lock, each record through a temporary file that is renamed into place.
 */
class DirectoryCustodyServingCheckTest {
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())

    @Test
    fun `the serving check reads the custody directory only while it holds the writer lock`(
        @TempDir temp: Path,
    ) {
        val root = enrolled(temp)
        val records = manyRecords(root)
        val witness = DirectoryWitness(root, identity)
        val custody = DirectoryCustodyExtension(root, identity)
        val unfinished = DirectoryCustodyFiles.extDir(root).resolve(".tmp-${UUID.randomUUID()}")
        val writing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val first =
            thread(name = "custody-writer") {
                witness.withExclusiveLock {
                    // What a write in progress looks like before its mode is set and it is renamed.
                    writable(unfinished)
                    writing.countDown()
                    finish.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    Files.delete(unfinished)
                }
            }
        writing.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
        val outcome = AtomicReference<Result<Unit>>()
        val check = thread(name = "serving-check") { outcome.set(runCatching { custody.verifyServingPermissions(SERVING) }) }
        // The next write queues behind the check. It leaves an unfinished file in every directory until the check has ended.
        val next =
            thread(start = false, name = "next-custody-writer") {
                witness.withExclusiveLock {
                    val left = records.map { it.resolve(".tmp-${UUID.randomUUID()}").also(::writable) }
                    check.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
                    left.forEach(Files::delete)
                }
            }
        try {
            parked(check)
            // Rules out: the check read the directory while a write held the lock (it would have ended, refused).
            check.state shouldBe Thread.State.WAITING
            outcome.get() shouldBe null
            next.start()
            parked(next)
            next.state shouldBe Thread.State.WAITING
        } finally {
            finish.countDown()
            first.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        }
        check.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        if (next.isAlive) next.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        // Rules out: the modes read after the lock was given back (the read would have met the next write's files).
        outcome.get().getOrThrow()
    }

    @Test
    fun `a file left writable to the group is refused once no write holds the lock`(
        @TempDir temp: Path,
    ) {
        val root = enrolled(temp)
        val custody = DirectoryCustodyExtension(root, identity)
        custody.verifyServingPermissions(SERVING)
        val left = DirectoryCustodyFiles.extDir(root).resolve(".tmp-${UUID.randomUUID()}").also(::writable)

        shouldThrow<WitnessUnavailableException> { custody.verifyServingPermissions(SERVING) }.message shouldBe
            "Writable or foreign file in custody-v1"
    }

    /** Waits until [thread] is parked on the lock, or has ended. */
    private fun parked(thread: Thread) {
        val give = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (thread.isAlive && thread.state != Thread.State.WAITING && System.nanoTime() < give) Thread.onSpinWait()
    }

    private fun writable(file: Path) {
        Files.write(file, byteArrayOf(1))
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-r--"))
    }

    /** Enough confined directories and files that reading every mode outlasts the start of the next write. */
    private fun manyRecords(root: Path): List<Path> =
        (1..DIRECTORIES).map { d ->
            val directory = Files.createDirectory(DirectoryCustodyFiles.extDir(root).resolve("kept-$d"), CONFINED_DIRECTORY)
            Files.setPosixFilePermissions(directory, CONFINED_DIRECTORY.value())
            repeat(FILES) { f -> Files.setPosixFilePermissions(Files.write(directory.resolve("$f"), byteArrayOf(1)), CONFINED_FILE) }
            directory
        }

    private fun enrolled(temp: Path): Path {
        val root = Files.createDirectories(temp.toRealPath().resolve("witness"))
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-x---"))
        Files.createFile(root.resolve("writer.lock"))
        val head = DirectoryWitness(root, identity).provision(1L, "enrolled".toByteArray())
        DirectoryCustodyExtension(root, identity).writeCutoverOnce(head)
        return root
    }

    private companion object {
        const val SERVING = "another-account"
        const val WAIT_SECONDS = 20L
        const val DIRECTORIES = 64
        const val FILES = 32
        val CONFINED_DIRECTORY = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-x---"))
        val CONFINED_FILE = PosixFilePermissions.fromString("rw-r-----")
    }
}
