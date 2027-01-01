package co.datapipelines.pages.store

import org.postgresql.PGProperty
import org.postgresql.ds.PGSimpleDataSource
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** One verified physical base on local disk. Everything in it still has to reach the archive. */
internal class CapturedBase(
    val directory: Path,
    val timeline: Long,
    val start: Long,
    val end: Long,
) {
    val manifest: Path get() = directory.resolve(MANIFEST)
    val history: Path? get() = directory.resolve("pg_wal/${WalNames.history(timeline)}").takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }

    companion object {
        const val MANIFEST = "backup_manifest"
        const val TAR = "base.tar"
    }
}

/**
 * Streams one source under the grant that charged both of its base connections. The server identifies itself first, and
 * the label, the backup manifest and the received WAL must then all describe the same range of the same timeline.
 */
internal class BaseCapture(
    private val sessions: SourceSessions,
    private val source: PhysicalSource,
    private val deadline: OperationDeadline,
) {
    fun into(
        stage: Path,
        verifier: String,
    ): CapturedBase {
        val timeline = identify()
        val segmentBytes = segmentSize()
        val directory = stage.resolve(source.systemIdentifier)
        PasswordFile(source.endpoint, source.login).use { password ->
            val connection = NativeTool.connection(source.endpoint, source.login, sessions.application)
            NativeTool.run(BASE + listOf("-D", directory.toString(), "-d", connection), deadline, password)
        }
        NativeTool.run(listOf(verifier, "-n", directory.toString()), deadline)
        val base = inspect(directory)
        requireCapture(base.timeline == timeline && base.end > base.start)
        requireWal(base, segmentBytes)
        return base
    }

    /** The replication connection itself says which system it serves, before any byte of a base is requested. */
    private fun identify(): Long {
        val target =
            PGSimpleDataSource().apply {
                serverNames = arrayOf(source.endpoint.host)
                portNumbers = intArrayOf(source.endpoint.port)
                databaseName = source.endpoint.database
                user = source.login.username
                password = source.login.password
                applicationName = sessions.application
                connectTimeout = TIMEOUT_SECONDS
                socketTimeout = TIMEOUT_SECONDS
                setProperty(PGProperty.REPLICATION, "true")
                setProperty(PGProperty.ASSUME_MIN_SERVER_VERSION, "16")
                setProperty(PGProperty.PREFER_QUERY_MODE, "simple")
            }
        return target.connection.use { db ->
            db.createStatement().use { query ->
                query.executeQuery("IDENTIFY_SYSTEM").use { row ->
                    requireCapture(row.next())
                    sessions.confirm(source.endpoint, row.getString("systemid"))
                    row.getLong("timeline")
                }
            }
        }
    }

    /** A tablespace outside the data directory would be written to the server's own path on this host. */
    private fun segmentSize(): Long =
        sessions.open(source.endpoint, source.login).use { db ->
            db.prepareStatement(LAYOUT).use { query ->
                query.executeQuery().use { row ->
                    requireCapture(row.next() && row.getLong(1) == 0L)
                    row.getString(2).toLong()
                }
            }
        }

    private fun requireWal(
        base: CapturedBase,
        segmentBytes: Long,
    ) {
        for (number in base.start / segmentBytes..(base.end - 1) / segmentBytes) {
            val file = base.directory.resolve("pg_wal").resolve(WalNames.segment(base.timeline, number, segmentBytes))
            requireCapture(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == segmentBytes)
        }
        requireCapture(base.timeline == 1L || base.history != null)
    }

    private fun inspect(directory: Path): CapturedBase {
        val label = Files.readAllLines(directory.resolve("backup_label"))
        val range = BackupRange.read(Files.newInputStream(directory.resolve(CapturedBase.MANIFEST)))
        requireCapture(label.any { it.startsWith("START WAL LOCATION: ${Lsn.format(range.start)} (") })
        requireCapture("START TIMELINE: ${range.timeline}" in label)
        return CapturedBase(directory, range.timeline, range.start, range.end)
    }

    private fun requireCapture(verified: Boolean) {
        if (!verified) throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    private companion object {
        const val TIMEOUT_SECONDS = 5
        val BASE =
            listOf(
                "pg_basebackup",
                "--format=plain",
                "--wal-method=stream",
                "--checkpoint=fast",
                "--manifest-checksums=SHA256",
                "--no-password",
            )
        const val LAYOUT =
            "SELECT (SELECT count(*) FROM pg_catalog.pg_tablespace WHERE spcname NOT IN ('pg_default', 'pg_global')), " +
                "(SELECT setting FROM pg_catalog.pg_settings WHERE name = 'wal_segment_size')"
    }
}

/** The WAL range that PostgreSQL recorded for a base. It is the last member before the checksum of a large document. */
internal class BackupRange(
    val timeline: Long,
    val start: Long,
    val end: Long,
) {
    companion object {
        private const val TAIL = 65_536
        private val RANGES = Regex("\"WAL-Ranges\": \\[\\s*(.*?)\\s*],\\s*\"Manifest-Checksum\"", RegexOption.DOT_MATCHES_ALL)
        private val RANGE =
            Regex("\\{ \"Timeline\": ([0-9]+), \"Start-LSN\": \"([0-9A-F]+/[0-9A-F]+)\", \"End-LSN\": \"([0-9A-F]+/[0-9A-F]+)\" }")

        /** A base whose range spans a timeline switch has more than one entry. Take a fresh one instead. */
        fun read(source: InputStream): BackupRange {
            var tail = ByteArray(0)
            source.use { stream ->
                while (true) {
                    val next = stream.readNBytes(TAIL)
                    if (next.isEmpty()) break
                    tail = (tail + next).takeLast(TAIL).toByteArray()
                }
            }
            val ranges = RANGES.find(tail.decodeToString())?.groupValues?.get(1)
            val fields = ranges?.let(RANGE::matchEntire)?.groupValues ?: throw StoreRefusal(StoreFailure.HOLD)
            val (timeline, start, end) = fields.drop(1)
            return BackupRange(timeline.toLong(), Lsn.parse(start), Lsn.parse(end))
        }
    }
}
