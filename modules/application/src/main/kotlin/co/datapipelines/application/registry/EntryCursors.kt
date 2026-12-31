package co.datapipelines.application.registry

import java.util.Base64
import java.util.UUID

/**
 * Opaque keyset cursors of the two entry lists (#1338). A cursor names its list and the item it was issued for, so a
 * cursor of one provider or client is refused on another. It carries only an immutable row id.
 */
internal object EntryCursors {
    const val MAX_LENGTH = 256
    const val PAGE_SIZE = 50
    const val APPROVALS = "approvals"
    const val ENTRIES = "entries"
    private const val VERSION = "v1"
    private const val PARTS = 4
    private const val LAST_ID_AT = 3
    private val ENCODER = Base64.getUrlEncoder().withoutPadding()
    private val DECODER = Base64.getUrlDecoder()

    fun encode(
        list: String,
        scopeId: UUID,
        lastId: UUID,
    ): String = ENCODER.encodeToString("$VERSION|$list|$scopeId|$lastId".toByteArray(Charsets.UTF_8))

    /** The last id the cursor names; [Decoded.Invalid] for anything not issued for exactly this list and item. */
    fun decode(
        raw: String?,
        list: String,
        scopeId: UUID,
    ): Decoded {
        if (raw == null) return Decoded.First
        val parts = textOf(raw)?.split('|')
        val issued = parts != null && parts.size == PARTS && parts.subList(0, LAST_ID_AT) == listOf(VERSION, list, scopeId.toString())
        val last = if (issued) canonicalUuid(requireNotNull(parts)[LAST_ID_AT]) else null
        return if (last == null) Decoded.Invalid else Decoded.After(last)
    }

    private fun textOf(raw: String): String? {
        if (raw.isEmpty() || raw.length > MAX_LENGTH) return null
        return try {
            String(DECODER.decode(raw), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun canonicalUuid(text: String): UUID? = runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text }

    /** Splits a fetched page of up to 51 rows into at most 50 items and the next cursor. */
    fun <R, V> page(
        rows: List<R>,
        list: String,
        scopeId: UUID,
        idOf: (R) -> UUID,
        view: (R) -> V,
    ): EntryPage<V> {
        val items = rows.take(PAGE_SIZE)
        val next = if (rows.size > PAGE_SIZE) encode(list, scopeId, idOf(items.last())) else null
        return EntryPage(items.map(view), next)
    }

    sealed interface Decoded {
        data object First : Decoded

        data object Invalid : Decoded

        data class After(
            val lastId: UUID,
        ) : Decoded
    }
}
