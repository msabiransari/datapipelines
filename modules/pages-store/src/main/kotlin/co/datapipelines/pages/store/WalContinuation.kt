package co.datapipelines.pages.store

import java.io.OutputStream
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration

/** The archived WAL that carries one source from an earlier manifest's end to the position its new receipts were read at. */
internal class ArchivedWal(
    val timeline: Long,
    val end: Long,
    val objects: List<StoredArchiveObject>,
)

/**
 * Proves a continuation from the archive alone. The custodian uploads the oldest segment first, so a missing segment
 * behind a present one can never arrive, while a missing newest one is still on its way.
 */
internal class WalContinuation(
    private val sessions: SourceSessions,
    private val archive: ArchiveStore,
    private val deadline: OperationDeadline,
) {
    private class Position(
        val timeline: Long,
        val end: Long,
        val segmentBytes: Long,
    )

    fun extend(
        source: PhysicalSource,
        from: ManifestParticipant,
    ): ArchivedWal {
        requireHistory(from.systemIdentifier == source.systemIdentifier)
        val start = Lsn.parse(from.endLsn)
        val position = seal(source)
        requireHistory(position.end >= start && position.timeline >= from.timeline)
        val changed = position.timeline != from.timeline
        val history = if (changed) history(source, position.timeline) else TimelineHistory(position.timeline, emptyList())
        requireHistory(history.contains(from.timeline, start))
        val names = WalNames.range(history, start, position.end, position.segmentBytes)
        awaitArchived(source, names)
        val segments = names.map { read(source, it) }
        requireHistory(segments.all { it.sizeBytes == position.segmentBytes })
        val branch = if (changed) listOf(read(source, WalNames.history(position.timeline))) else emptyList()
        return ArchivedWal(position.timeline, position.end, segments + branch)
    }

    /**
     * The receipts were read before this position was taken, so the position covers them. The switch completes the segment
     * that holds it. A position inside a fresh segment's header has no record yet, and that segment would never complete.
     */
    private fun seal(source: PhysicalSource): Position =
        sessions.open(source.endpoint, source.login).use { db ->
            db.prepareStatement(POSITION).use { query ->
                query.executeQuery().use { row ->
                    check(row.next())
                    sessions.confirm(source.endpoint, row.getString("source"))
                    position(row).also { complete(db) }
                }
            }
        }

    private fun position(row: ResultSet): Position {
        val segmentBytes = row.getString("segment_bytes").toLong()
        val lsn = Lsn.parse(row.getString("lsn"))
        val end = if (lsn % segmentBytes <= SEGMENT_HEADER) lsn - lsn % segmentBytes else lsn
        return Position(row.getString("file").take(TIMELINE_DIGITS).toLong(HEX), end, segmentBytes)
    }

    private fun complete(db: Connection) = db.prepareStatement("SELECT pg_catalog.pg_switch_wal()").use { it.executeQuery().close() }

    private fun history(
        source: PhysicalSource,
        timeline: Long,
    ): TimelineHistory {
        val name = WalNames.history(timeline)
        awaitArchived(source, listOf(name))
        val text = archive.readObjectBytes(WalNames.key(source.systemIdentifier, name), null, deadline).decodeToString()
        return TimelineHistory.parse(timeline, text)
    }

    private fun awaitArchived(
        source: PhysicalSource,
        names: List<String>,
    ) {
        while (true) {
            val present = archive.listPrefix(WalNames.prefix(source.systemIdentifier), deadline).toSet()
            val archived = names.map { WalNames.key(source.systemIdentifier, it) in present }
            if (archived.all { it }) return
            requireHistory(archived.indexOf(false) > archived.lastIndexOf(true))
            Thread.sleep(deadline.clip(POLL).toMillis())
        }
    }

    private fun read(
        source: PhysicalSource,
        name: String,
    ): StoredArchiveObject =
        archive.readObject(WalNames.key(source.systemIdentifier, name), null, deadline, OutputStream.nullOutputStream())

    private companion object {
        val POLL: Duration = Duration.ofSeconds(1)
        const val SEGMENT_HEADER = 0x28L
        const val TIMELINE_DIGITS = 8
        const val HEX = 16
        const val POSITION =
            "SELECT here.lsn::text, pg_catalog.pg_walfile_name(here.lsn) AS file, " +
                "(SELECT setting FROM pg_catalog.pg_settings WHERE name = 'wal_segment_size') AS segment_bytes, " +
                "(SELECT system_identifier::text FROM pg_catalog.pg_control_system()) AS source " +
                "FROM (SELECT pg_catalog.pg_current_wal_insert_lsn() AS lsn) here"
    }
}
