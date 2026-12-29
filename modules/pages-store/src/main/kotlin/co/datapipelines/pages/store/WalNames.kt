package co.datapipelines.pages.store

/** One write-ahead log position in PostgreSQL's canonical text. */
internal object Lsn {
    private val TEXT = Regex("(0|[1-9A-F][0-9A-F]{0,7})/(0|[1-9A-F][0-9A-F]{0,7})")
    private const val HEX = 16
    private const val LOW_BITS = 32
    private const val LOW_MASK = 0xFFFFFFFFL

    fun parse(text: String): Long {
        val parts = requireNotNull(TEXT.matchEntire(text)).groupValues
        val value = (parts[1].toLong(HEX) shl LOW_BITS) or parts[2].toLong(HEX)
        return value.also { require(it >= 0L) }
    }

    fun format(value: Long): String = "%X/%X".format(value ushr LOW_BITS, value and LOW_MASK)

    fun valid(text: String): Boolean = TEXT.matches(text)
}

/** Archive keys and file names of completed WAL. A `.partial` file is never one of them. */
internal object WalNames {
    private val SEGMENT = Regex("[0-9A-F]{24}")
    private val HISTORY = Regex("[0-9A-F]{8}\\.history")
    private const val LOG_BYTES = 0x100000000L

    fun completed(name: String): Boolean = SEGMENT.matches(name) || HISTORY.matches(name)

    fun prefix(systemIdentifier: String): String = "wal/$systemIdentifier/"

    fun key(
        systemIdentifier: String,
        name: String,
    ): String = prefix(systemIdentifier) + name

    fun history(timeline: Long): String = "%08X.history".format(timeline)

    fun segment(
        timeline: Long,
        number: Long,
        segmentBytes: Long,
    ): String {
        val perLog = LOG_BYTES / segmentBytes
        return "%08X%08X%08X".format(timeline, number / perLog, number % perLog)
    }

    /** Every file from the segment that holds [start] through the one that holds the last byte before [end]. */
    fun range(
        history: TimelineHistory,
        start: Long,
        end: Long,
        segmentBytes: Long,
    ): List<String> =
        (start / segmentBytes..(end - 1) / segmentBytes).map { segment(history.owner(it, segmentBytes), it, segmentBytes) }
}

/** The ancestry of one timeline: each earlier timeline and the position at which it ended. */
internal class TimelineHistory(
    val timeline: Long,
    private val ancestors: List<Pair<Long, Long>>,
) {
    /** The timeline whose file holds [segment]. A branch rewrites the segment it started in, so the newest one wins. */
    fun owner(
        segment: Long,
        segmentBytes: Long,
    ): Long = ancestors.firstOrNull { (_, end) -> segment < end / segmentBytes }?.first ?: timeline

    /** Whether everything up to [lsn] on [earlier] is part of this history. */
    fun contains(
        earlier: Long,
        lsn: Long,
    ): Boolean = earlier == timeline || ancestors.any { (id, end) -> id == earlier && lsn <= end }

    companion object {
        private val LINE = Regex("([0-9]+)\\t([0-9A-F]+/[0-9A-F]+)\\t.*")

        fun parse(
            timeline: Long,
            text: String,
        ): TimelineHistory {
            val lines = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }
            val ancestors =
                lines.map { line ->
                    val fields = requireNotNull(LINE.matchEntire(line)).groupValues
                    fields[1].toLong() to Lsn.parse(fields[2])
                }
            require(ancestors.isNotEmpty() && ancestors.zipWithNext().all { (a, b) -> a.first < b.first && a.second <= b.second })
            require(ancestors.last().first < timeline)
            return TimelineHistory(timeline, ancestors)
        }
    }
}
