package co.datapipelines.staging

import com.sun.security.auth.module.UnixSystem
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A trusted scratch database (staging.md §8.5 "The trusted scratch database"; #969 D5): the factory's file-backed
 * database, opened from a [StagingPreparation] by [StagingPreparation.openTrusted] in the author database's open
 * sequence with ONE difference: `enable_external_access` is left on, so DP's own statement can read the lake's object
 * store. The configuration is locked and read back as an author database's is (lock, `memory_limit`,
 * `max_temp_directory_size`).
 *
 * It is NOT a [Staging]: no author lease, no SQL gate, no staged table, nothing can lease it. It offers DP's root
 * connection to one body at a time ([withRoot]) and [close]. Only DP's own SQL may ever run on it: after the lock the
 * engine still accepts `CREATE SECRET`, `LOAD` and a local file read on such a database (measured 2026-11-14, store
 * `notes/2026-11-14-969-trusted-open-probe/`).
 */
interface TrustedScratchDatabase : AutoCloseable {
    /** The id the reservation was made for; the database's file name. */
    val executionId: UUID

    /** The scratch reserved for this database: `max_temp_directory_size` and the bound of [withRoot]'s measurement. */
    val reservedBytes: Long

    /**
     * Runs [body] on DP's root connection, one body at a time; the body owns every statement and cursor it opens. A
     * [SQLException] leaving the body, from an execute or from reading rows, is classified exactly as an author
     * database's ([DuckDbEngineFailures]): a spill past the reservation → [StagingScratchLimitException], another
     * engine out-of-memory → [StagingEngineMemoryLimitException], anything else unchanged. After a body that returned,
     * the file, WAL and spill directory are measured; past the reservation → [StagingScratchLimitException].
     */
    fun <T> withRoot(body: (Connection) -> T): T

    /** Bytes on disk now (file, WAL, spill directory): a measurement, never a bound. */
    fun diskBytes(): Long

    /**
     * The factory's finalizer, once: root closed; database, WAL and spill directory deleted; marker removed;
     * reservation released. Never throws; a second call does nothing. It does not wait for a running body: a body on
     * another thread sees its connection closed.
     */
    override fun close()
}

/** The DuckDB implementation: [finalizer] is the factory's, run once. */
internal class DuckDbTrustedScratchDatabase(
    override val executionId: UUID,
    private val root: Connection,
    private val files: DuckDbStagingFiles,
    override val reservedBytes: Long,
    private val failures: DuckDbEngineFailures,
    private val finalizer: () -> Unit,
) : TrustedScratchDatabase {
    private val oneBody = ReentrantLock()
    private val closed = AtomicBoolean(false)

    override fun <T> withRoot(body: (Connection) -> T): T =
        oneBody.withLock {
            check(!closed.get()) { "trusted scratch database $executionId is closed" }
            val result =
                try {
                    body(root)
                } catch (e: SQLException) {
                    throw failures.classify(e)
                }
            val measured = files.diskBytes()
            if (measured > reservedBytes) {
                throw StagingScratchLimitException(executionId, reservedBytes, measuredBytes = measured, engineReading = null)
            }
            result
        }

    override fun diskBytes(): Long = files.diskBytes()

    override fun close() {
        if (closed.compareAndSet(false, true)) finalizer()
    }
}

/**
 * The files of one sub-scratch database (#1265 R6): `<parent spill dir>/<name>/` holding `writer.duckdb`, its WAL and
 * its own spill directory `tmp/`. Everything lives inside the parent's spill directory, so the parent's measurement
 * ([DuckDbStagingFiles.diskBytes]), its finalizer's recursive deletion and the crash sweep all cover it.
 */
internal class DuckDbSubScratchFiles(
    parentTempDir: Path,
    name: String,
) {
    /** The parent's `exec_<id>.tmp/`. */
    val parentDir: Path = parentTempDir

    /** `exec_<id>.tmp/<name>/`: the only subtree the child ever removes. */
    val dir: Path = parentTempDir.resolve(name)
    val database: Path = dir.resolve("writer.duckdb")
    val tempDir: Path = dir.resolve("tmp")

    /**
     * Verifies the parent's spill directory and creates an exclusive owner-only child. A parent created by the
     * engine before this open may still have permissions from the process umask.
     */
    fun prepare() {
        require(!Files.isSymbolicLink(parentDir)) { "a sub-scratch parent is a symbolic link" }
        try {
            createDirectory(parentDir)
        } catch (_: FileAlreadyExistsException) {
            // The parent engine may have spilled already. Verify the existing directory before tightening it.
        }
        verifyDirectory(parentDir)
        if (posix) permissions(parentDir).setPermissions(OWNER_ONLY)

        require(!Files.isSymbolicLink(dir) && !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            "the sub-scratch child already exists"
        }
        createDirectory(dir)
        verifyDirectory(dir)
        if (posix && permissions(dir).readAttributes().permissions() != OWNER_ONLY) {
            throw IOException("the sub-scratch child is not owner-only")
        }
    }

    /** Removes the child's subtree only, never following a symbolic link; what could not be deleted is returned. */
    fun delete(): List<Pair<Path, IOException>> =
        try {
            verifyDirectory(parentDir)
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                verifyDirectory(dir)
                DuckDbStagingFiles.deleteTree(dir)
            }
            emptyList()
        } catch (e: IOException) {
            listOf(dir to e)
        }

    private val posix = "posix" in parentDir.fileSystem.supportedFileAttributeViews()

    private fun createDirectory(path: Path) {
        if (posix) Files.createDirectory(path, PosixFilePermissions.asFileAttribute(OWNER_ONLY)) else Files.createDirectory(path)
    }

    private fun permissions(path: Path): PosixFileAttributeView =
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)

    private fun verifyDirectory(path: Path) {
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("a sub-scratch path is not a directory")
        }
        if (posix) {
            val owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)
            val processUser = path.fileSystem.userPrincipalLookupService.lookupPrincipalByName(UnixSystem().uid.toString())
            if (owner != processUser) throw IOException("a sub-scratch directory does not belong to the process user")
        }
    }

    private companion object {
        val OWNER_ONLY: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")
    }
}

/**
 * A sub-scratch database (#1265 R6; [StagingPreparation.openTrustedSubScratch]): DP's root connection on a child of an
 * author database, one body at a time. Unlike the standalone [DuckDbTrustedScratchDatabase]:
 *  - after every body that returned, the PARENT's file, WAL and whole spill tree ([measureParent]; this child
 *    included) are compared with the one reservation — past it → [StagingScratchLimitException];
 *  - no body starts once [close] ran or the parent started closing ([parentClosing]);
 *  - [close] does not cut a running body off: it refuses new work and the last body out runs [finalizer] (root closed,
 *    the child's subtree removed, the parent's cleanup hold returned). It never waits: a body stuck in the driver keeps
 *    the hold until it returns (its statement carries the caller's timeout).
 */
@Suppress("LongParameterList")
internal class DuckDbSubScratchDatabase(
    override val executionId: UUID,
    private val root: Connection,
    override val reservedBytes: Long,
    private val failures: DuckDbEngineFailures,
    private val measureParent: () -> Long,
    private val parentClosing: () -> Boolean,
    private val finalizer: () -> Unit,
) : TrustedScratchDatabase {
    private val oneBody = ReentrantLock()
    private val state = Any()
    private var closing = false
    private var inFlight = 0
    private var finalized = false

    @Suppress("TooGenericExceptionCaught", "ThrowingExceptionFromFinally") // Rethrow cleanup only when there is no primary failure.
    override fun <T> withRoot(body: (Connection) -> T): T {
        synchronized(state) {
            check(!closing && !parentClosing()) { "sub-scratch database of execution $executionId is closed" }
            inFlight++
        }
        var primary: Throwable? = null
        try {
            return oneBody.withLock {
                val result =
                    try {
                        body(root)
                    } catch (e: SQLException) {
                        throw failures.classify(e)
                    }
                val measured = measureParent()
                if (measured > reservedBytes) {
                    throw StagingScratchLimitException(executionId, reservedBytes, measuredBytes = measured, engineReading = null)
                }
                result
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                leave()
            } catch (cleanup: Throwable) {
                val failure = primary ?: throw cleanup
                if (failure !== cleanup) failure.addSuppressed(cleanup)
            }
        }
    }

    /** The parent's combined bytes now (file, WAL, whole spill tree with this child): what the reservation bounds. */
    override fun diskBytes(): Long = measureParent()

    override fun close() {
        val runNow =
            synchronized(state) {
                if (closing) return
                closing = true
                takeFinalizer()
            }
        if (runNow) finalizer()
    }

    private fun leave() {
        val runNow =
            synchronized(state) {
                inFlight--
                closing && takeFinalizer()
            }
        if (runNow) finalizer()
    }

    /** Under [state]: true exactly once, when closing and no body is in flight. */
    private fun takeFinalizer(): Boolean {
        if (inFlight > 0 || finalized) return false
        finalized = true
        return true
    }
}
