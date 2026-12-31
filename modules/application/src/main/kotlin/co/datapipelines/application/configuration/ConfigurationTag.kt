package co.datapipelines.application.configuration

import java.util.UUID

/** The strong tag of one target, `"<generation>:<revision>"` with its quotes. */
object ConfigurationTag {
    private const val UUID_FORM = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val identifier = Regex(UUID_FORM)
    private val tag = Regex("\"($UUID_FORM):([1-9][0-9]{0,18})\"")

    fun format(head: ConfigurationHead): String = "\"${head.generation}:${head.revision}\""

    /** A lowercase hyphenated UUID and no other spelling, or null. */
    fun uuid(text: String): UUID? = text.takeIf(identifier::matches)?.let(UUID::fromString)

    /**
     * Reads the raw `If-Match` field values of one request, one entry for each field line. None is a missing precondition. A
     * weak or wildcard tag, a list, a second field line and any other spelling is malformed. The head is not consulted: a
     * replay is found by a tag that is no longer current.
     */
    internal fun parse(fieldValues: List<String>): TagReading {
        if (fieldValues.isEmpty()) return TagReading.Refused(ConfigurationReason.PRECONDITION_REQUIRED)
        val match = fieldValues.singleOrNull()?.let(tag::matchEntire)
        val revision = match?.groupValues?.get(2)?.toLongOrNull()
        return if (match == null || revision == null) {
            TagReading.Refused(ConfigurationReason.MALFORMED_TAG)
        } else {
            TagReading.Exact(ConfigurationHead(UUID.fromString(match.groupValues[1]), revision))
        }
    }
}

internal sealed interface TagReading {
    class Exact(
        val base: ConfigurationHead,
    ) : TagReading

    class Refused(
        val reason: ConfigurationReason,
    ) : TagReading
}
