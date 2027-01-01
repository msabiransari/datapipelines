package co.datapipelines.pages.store

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.AccessDeniedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A directory archive is listed while uploads run against it (the continuation of a capture waits on the custodian's
 * segments this way). An upload stages its bytes in a sibling file and removes that file when it ends.
 */
class DirectoryArchiveListingTest {
    private val deadline = OperationDeadline(Duration.ofMinutes(2))

    @Test
    fun `a listing taken while uploads stage and remove their files returns every stored object`(
        @TempDir temp: Path,
    ) {
        val archive = DirectoryArchiveStore(temp.toRealPath().resolve("archive"))
        val stored = (1..SEGMENTS).map { "wal/7725911845728542754/%024X".format(it) }
        stored.forEach { put(archive, it) }
        val stop = AtomicBoolean(false)
        val uploads = AtomicInteger(0)
        val uploaders = Executors.newFixedThreadPool(UPLOADERS)
        try {
            val running =
                (0 until UPLOADERS).map { uploader ->
                    uploaders.submit {
                        while (!stop.get()) {
                            put(archive, stored[(uploads.incrementAndGet() + uploader) % SEGMENTS])
                        }
                    }
                }
            try {
                repeat(LISTINGS) { archive.listPrefix("wal/", deadline) shouldBe stored }
            } finally {
                stop.set(true)
            }
            running.forEach { it.get(1, TimeUnit.MINUTES) }
        } finally {
            uploaders.shutdownNow()
        }
        // Rules out: a listing loop that ended before any upload staged a file beside it.
        uploads.get() shouldBeGreaterThan UPLOADERS
    }

    @Test
    fun `only a staged file may be gone when its attributes are read`(
        @TempDir temp: Path,
    ) {
        val segments = temp.resolve("wal/7725911845728542754")
        val staged = segments.resolve(".000000010000000000000035.d2f3d50b-89fd-49c5-adfd-0e415dcb1f7f.staged")
        val stored = segments.resolve("000000010000000000000035")
        val listing = StoredObjectListing(temp, "wal/")

        listing.visitFileFailed(staged, NoSuchFileException("$staged")) shouldBe FileVisitResult.CONTINUE
        listing.sorted() shouldBe emptyList()

        // Rules out: a stored object that disappeared read as an object that was never stored.
        shouldThrow<NoSuchFileException> { listing.visitFileFailed(stored, NoSuchFileException("$stored")) }
        // Rules out: every failure on a staged name passed over, not only its absence.
        shouldThrow<AccessDeniedException> { listing.visitFileFailed(staged, AccessDeniedException("$staged")) }
    }

    @Test
    fun `a listing names the stored objects under the prefix in order and nothing else`(
        @TempDir temp: Path,
    ) {
        val root = temp.toRealPath().resolve("archive")
        val archive = DirectoryArchiveStore(root)
        archive.listPrefix("wal/", deadline) shouldBe emptyList()
        listOf("wal/2/b", "manifests/a.jws", "wal/1/a", "wal/2/a").forEach { put(archive, it) }
        val objects = root.resolve("objects")
        // What an upload that died left behind, a link, and an empty directory are not stored objects.
        Files.write(objects.resolve("wal/1/.a.e8bab3df-f033-4f5c-9c4b-839a8f0a9a64.staged"), byteArrayOf(1))
        Files.createSymbolicLink(objects.resolve("wal/1/link"), objects.resolve("wal/1/a"))
        Files.createDirectories(objects.resolve("wal/3"))

        archive.listPrefix("wal/", deadline) shouldBe listOf("wal/1/a", "wal/2/a", "wal/2/b")
        archive.listPrefix("wal/2/", deadline) shouldBe listOf("wal/2/a", "wal/2/b")
        archive.listPrefix("", deadline) shouldBe listOf("manifests/a.jws", "wal/1/a", "wal/2/a", "wal/2/b")
    }

    private fun put(
        archive: DirectoryArchiveStore,
        objectId: String,
    ) {
        val bytes = objectId.toByteArray()
        archive.putImmutableObject(objectId, ByteArrayInputStream(bytes), bytes.size.toLong(), deadline)
    }

    private companion object {
        const val SEGMENTS = 4
        const val UPLOADERS = 4
        const val LISTINGS = 4_000
    }
}
