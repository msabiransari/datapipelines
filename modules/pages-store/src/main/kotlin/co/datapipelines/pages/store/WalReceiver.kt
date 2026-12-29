package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessLocation
import org.postgresql.ds.PGSimpleDataSource
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.sql.Connection
import java.time.Duration
import java.util.UUID

/** One physical cluster, the endpoint that reaches it, and the replication login that may read it. */
internal class PhysicalSource(
    val systemIdentifier: String,
    val endpoint: WitnessLocation.Postgres,
    val login: DatabaseLogin,
)

/** The one durable physical slot of an installation on a source. */
internal object WalSlot {
    private const val SUFFIX_LENGTH = 12

    fun name(installation: UUID): String = "dp_pages_" + installation.toString().replace("-", "").take(SUFFIX_LENGTH)
}

/**
 * The receiver of one physical source. It opens at most one ordinary session at a time beside the replication session of
 * its child, which is the connection and the sender that the grant charged.
 */
internal class WalReceiver(
    private val source: PhysicalSource,
    private val slot: String,
    private val start: UUID,
    spoolRoot: Path,
    private val socket: Path,
    private val observeBarrier: () -> Unit = {},
) : AutoCloseable {
    private val spool = Files.createDirectories(spoolRoot.resolve(source.systemIdentifier))
    private val application = DrainProbe.RECEIVER_TAG + start
    private var password: PasswordFile? = null
    private var child: NativeTool? = null
    private var attachBy = 0L
    private var attached = false
    private var segmentBytes = 0L

    /** Confirms the granted identity, holds the slot, and clears what an earlier start left behind before any new WAL. */
    fun prepare(
        archive: ArchiveStore,
        deadline: OperationDeadline,
    ) {
        connect().use { db ->
            if (db.text("SELECT system_identifier::text FROM pg_catalog.pg_control_system()") != source.systemIdentifier) unavailable()
            segmentBytes = checkNotNull(db.text("SELECT setting FROM pg_catalog.pg_settings WHERE name = 'wal_segment_size'")).toLong()
            if (observe(db) == null) {
                db.prepareStatement("SELECT pg_catalog.pg_create_physical_replication_slot(?, true)").use { query ->
                    query.setString(1, slot)
                    query.executeQuery().close()
                }
            }
            val state = observe(db) ?: unavailable()
            if (state.active || state.lost || !state.retained) unavailable()
        }
        archiveCompleted(archive, deadline)
        requireSpace()
    }

    fun start() {
        val secret = PasswordFile(source.endpoint, source.login).also { password = it }
        val connection = NativeTool.connection(source.endpoint, source.login, application)
        val command = listOf("pg_receivewal", "-D", spool.toString(), "-S", slot, "-d", connection, "--no-password", "--no-loop")
        attachBy = System.nanoTime() + ATTACH.toNanos()
        child = NativeTool.start(command, secret)
    }

    fun cycle(
        archive: ArchiveStore,
        deadline: OperationDeadline,
    ) {
        if (child?.alive != true) unavailable()
        archiveCompleted(archive, deadline)
        requireSpace()
        val operation = UUID.randomUUID()
        val incarnation = "${CommandBroker.OBSERVER}$start-$operation"
        val granted =
            try {
                CommandBroker.observer(socket, source, operation, incarnation)
            } catch (failure: Exception) {
                // The helper may have committed before the reply was lost.
                runCatching { CommandBroker.release(socket, source.systemIdentifier, operation, incarnation) }
                throw failure
            }
        if (!granted) {
            if (!attached && System.nanoTime() >= attachBy) unavailable()
            return
        }
        try {
            val state =
                connect("dp-pages-cli-$operation").use { db ->
                    observeBarrier()
                    observe(db)
                } ?: unavailable()
            attached = state.active
            val expired = !attached && System.nanoTime() >= attachBy
            if (expired || state.lost || !state.retained) unavailable()
        } finally {
            CommandBroker.release(socket, source.systemIdentifier, operation, incarnation)
        }
    }

    /**
     * Oldest first, so the archive never shows a later segment before an earlier one. A spool file is removed only after
     * the archive returned its exact bytes. A failed upload or readback leaves it for the next start.
     */
    private fun archiveCompleted(
        archive: ArchiveStore,
        deadline: OperationDeadline,
    ) {
        completed().forEach { file ->
            val size = Files.size(file)
            val key = WalNames.key(source.systemIdentifier, file.fileName.toString())
            val stored = Files.newInputStream(file, NOFOLLOW_LINKS).use { archive.putImmutableObject(key, it, size, deadline) }
            if (stored.sizeBytes != size) unavailable()
            Files.delete(file)
            FileChannel.open(spool, READ).use { it.force(true) }
        }
    }

    private fun completed(): List<Path> =
        Files.list(spool).use { files ->
            files
                .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && WalNames.completed(it.fileName.toString()) }
                .sorted(compareBy { it.fileName.toString() })
                .toList()
        }

    /** A receiver that cannot finish the segment it is writing would silently pin WAL on the source. */
    private fun requireSpace() {
        if (Files.getFileStore(spool).usableSpace < Math.multiplyExact(segmentBytes, SPARE_SEGMENTS)) unavailable()
    }

    private class SlotState(
        val active: Boolean,
        val retained: Boolean,
        val lost: Boolean,
    )

    private fun observe(db: Connection): SlotState? =
        db.prepareStatement(SLOT).use { query ->
            query.setString(1, slot)
            query.executeQuery().use { row ->
                if (!row.next()) return null
                SlotState(row.getBoolean(1), row.getString(2) != null, row.getString(PHYSICAL_STATUS) == "lost")
            }
        }

    private fun connect(tag: String = application): Connection =
        PGSimpleDataSource()
            .apply {
                serverNames = arrayOf(source.endpoint.host)
                portNumbers = intArrayOf(source.endpoint.port)
                databaseName = source.endpoint.database
                user = source.login.username
                password = source.login.password
                targetServerType = "primary"
                applicationName = tag
                connectTimeout = TIMEOUT_SECONDS
                socketTimeout = TIMEOUT_SECONDS
            }.connection

    private fun Connection.text(sql: String): String? =
        prepareStatement(sql).use { query -> query.executeQuery().use { if (it.next()) it.getString(1) else null } }

    private fun unavailable(): Nothing = throw StoreRefusal(StoreFailure.UNAVAILABLE)

    override fun close() {
        child?.close()
        password?.close()
    }

    private companion object {
        val ATTACH: Duration = Duration.ofSeconds(15)
        const val SPARE_SEGMENTS = 2L
        const val TIMEOUT_SECONDS = 5
        const val PHYSICAL_STATUS = 3
        const val SLOT =
            "SELECT active, restart_lsn::text, wal_status FROM pg_catalog.pg_replication_slots " +
                "WHERE slot_name = ? AND slot_type = 'physical'"
    }
}
