package co.datapipelines.pages.witness

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Custodian-side filesystem primitive. The root and permanent lock inode are provisioned once
 * outside both database restore domains. Runtime callers can only use the authorized broker.
 */
class DirectoryWitness(
    private val root: Path,
    private val identity: WitnessIdentity,
) {
    private val head = root.resolve("head")
    private val mutex = root.resolve("writer.lock")

    init {
        require(root.isAbsolute && root.toRealPath() == root)
        require(Files.isRegularFile(mutex, NOFOLLOW_LINKS))
    }

    /** A virgin probe is valid only under independent host proof of first use. Refuse orphaned records. */
    fun enrollmentHead(): WitnessEntry? =
        exclusive {
            if (Files.notExists(head, NOFOLLOW_LINKS)) {
                Files.list(root).use { paths -> check(paths.allMatch { it == mutex }) }
                null
            } else {
                current()
            }
        }

    /** Only after external proof of virgin custody. Missing history is never a provisioning signal. */
    fun provision(
        fence: Long,
        enrollment: ByteArray,
    ): WitnessHead =
        exclusive {
            Files.list(root).use { paths -> check(paths.allMatch { it == mutex }) }
            publish(WitnessFrames.encode(identity, null, fence, WitnessKind.ENROLL, enrollment))
        }

    /** Operator readback follows the published reference, never directory order. */
    fun read(): WitnessEntry = exclusive { current() }

    fun advance(
        expected: WitnessHead,
        fence: Long,
        kind: WitnessKind,
        evidence: ByteArray,
    ): WitnessHead =
        exclusive {
            val before = current()
            check(before.head == expected && before.kind != WitnessKind.RETIRE)
            if (kind == WitnessKind.RELEASE && Files.exists(root.resolve("custody-v1/cutover"), NOFOLLOW_LINKS)) {
                throw WitnessRefusedException("Post-cutover direct custody RELEASE refused")
            }
            publish(WitnessFrames.encode(identity, expected, fence, kind, evidence))
        }

    internal fun <T> withExclusiveLock(operation: (Path) -> T): T = exclusive { operation(root) }

    internal fun <T> withSharedLock(operation: (Path) -> T): T = serialized(readOnly = true) { operation(root) }

    internal fun currentUnlocked(): WitnessEntry = current()

    internal fun currentOrNullUnlocked(): WitnessEntry? = if (Files.notExists(head, NOFOLLOW_LINKS)) null else current()

    internal fun replayUnlocked(visit: (WitnessEntry) -> Unit): WitnessHead {
        var cursor = current()
        val latest = cursor.head
        visit(cursor)
        while (cursor.predecessor != null) {
            val earlier = entry(checkNotNull(cursor.predecessor))
            cursor.requireEarlier(earlier)
            visit(earlier)
            cursor = earlier
        }
        check(cursor.kind == WitnessKind.ENROLL && cursor.head.sequence == 0L)
        return latest
    }

    internal fun publishRawFrameUnlocked(bytes: ByteArray): WitnessHead = publish(bytes)

    private fun current(): WitnessEntry {
        val digest = readBounded(head, DIGEST_LENGTH).toString(Charsets.US_ASCII)
        require(DIGEST.matches(digest))
        return entry(digest)
    }

    private fun entry(digest: String): WitnessEntry {
        val value = WitnessFrames.decode(readBounded(root.resolve(digest), WitnessFrames.MAX_FRAME), identity)
        check(value.head.digest == digest)
        return value
    }

    /** Reconstruction verifies every link and the fence direction before publishing a derived index. */
    fun verifyPrefix(): WitnessHead = replay {}

    /** Visit the admitted journal newest first. Publish derived state only after the whole scan succeeds. */
    fun replay(visit: (WitnessEntry) -> Unit): WitnessHead = replay(readOnly = false, visit)

    internal fun replay(
        readOnly: Boolean,
        visit: (WitnessEntry) -> Unit,
    ): WitnessHead =
        serialized(readOnly) {
            var cursor = current()
            val latest = cursor.head
            visit(cursor)
            while (cursor.predecessor != null) {
                val earlier = entry(checkNotNull(cursor.predecessor))
                cursor.requireEarlier(earlier)
                visit(earlier)
                cursor = earlier
            }
            check(cursor.kind == WitnessKind.ENROLL && cursor.head.sequence == 0L)
            latest
        }

    private fun publish(bytes: ByteArray): WitnessHead {
        val next = WitnessFrames.decode(bytes, identity).head
        val record = root.resolve(next.digest)
        if (Files.exists(record, NOFOLLOW_LINKS)) {
            check(readBounded(record, WitnessFrames.MAX_FRAME).contentEquals(bytes))
            FileChannel.open(record, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
        } else {
            put(record, bytes)
        }
        syncDirectory()
        val pending = root.resolve("pending-${UUID.randomUUID()}")
        put(pending, next.digest.toByteArray(Charsets.US_ASCII))
        Files.move(pending, head, ATOMIC_MOVE, REPLACE_EXISTING)
        syncDirectory()
        check(current().head == next)
        return next
    }

    private fun put(
        target: Path,
        value: ByteArray,
    ) {
        FileChannel.open(target, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { file ->
            val buffer = ByteBuffer.wrap(value)
            while (buffer.hasRemaining()) check(file.write(buffer) > 0)
            file.force(true)
        }
    }

    private fun syncDirectory() {
        FileChannel.open(root, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }

    private fun readBounded(
        path: Path,
        maximum: Int,
    ): ByteArray {
        check(Files.isRegularFile(path, NOFOLLOW_LINKS))
        return Files.newInputStream(path, READ, NOFOLLOW_LINKS).use {
            val bytes = it.readNBytes(maximum + 1)
            check(bytes.size in 1..maximum)
            bytes
        }
    }

    private fun <T> exclusive(operation: () -> T): T = serialized(readOnly = false, operation)

    fun inspect(): WitnessHead = serialized(readOnly = true) { current().head }

    private fun <T> serialized(
        readOnly: Boolean,
        operation: () -> T,
    ): T =
        processLock.withLock {
            val mode = if (readOnly) READ else WRITE
            FileChannel.open(mutex, mode, NOFOLLOW_LINKS).use { channel ->
                channel.lock(0L, Long.MAX_VALUE, readOnly).use { operation() }
            }
        }

    private companion object {
        // FileChannel.lock rejects overlapping JVM locks before the OS can serialize them.
        val processLock = ReentrantLock()
        const val DIGEST_LENGTH = 64
    }
}

/** Protected custody probe. The host supplies the pinned real path on a read-only mount with the shared lock inode. */
object DirectoryReadback {
    fun replay(
        location: WitnessLocation.Directory,
        identity: WitnessIdentity,
        visit: (WitnessEntry) -> Unit,
    ): WitnessHead = DirectoryWitness(location.path, identity).replay(readOnly = true, visit)

    fun inspect(
        location: WitnessLocation.Directory,
        expected: WitnessIdentity,
    ): WitnessHead = DirectoryWitness(location.path, expected).inspect()
}
