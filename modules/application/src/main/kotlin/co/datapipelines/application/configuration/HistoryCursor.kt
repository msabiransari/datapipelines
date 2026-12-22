package co.datapipelines.application.configuration

import java.util.Base64

/** Where a history series goes on. It binds the generation, the head the series began at and the last revision given out. */
internal data class HistoryCursor(
    val pinned: ConfigurationHead,
    val last: Long,
) {
    fun encode(): String = encoder.encodeToString("$FORM:${pinned.generation}:${pinned.revision}:$last".toByteArray())

    companion object {
        private const val FORM = "1"
        private const val MAX_LENGTH = 128
        private const val PARTS = 4
        private val encoder = Base64.getUrlEncoder().withoutPadding()

        /** Null for any text this class does not write, which includes a second spelling of the same cursor. */
        fun decode(text: String): HistoryCursor? {
            if (text.length > MAX_LENGTH) return null
            val decoded = runCatching { String(Base64.getUrlDecoder().decode(text)) }.getOrNull() ?: return null
            val parts = decoded.split(':')
            val generation = parts.getOrNull(1)?.let(ConfigurationTag::uuid)
            val head = parts.getOrNull(2)?.toLongOrNull()
            val last = parts.getOrNull(PARTS - 1)?.toLongOrNull()
            if (generation == null || head == null || last == null) return null
            return HistoryCursor(ConfigurationHead(generation, head), last).takeIf { it.encode() == text && last in 2..head }
        }
    }
}
