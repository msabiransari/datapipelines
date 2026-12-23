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
        if (raw.isEmpty() || raw.length > MAX_LENGTH) return Decoded.Invalid
        val text =
            try {
                String(DECODER.decode(raw), Charsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                return Decoded.Invalid
            }
        val parts = text.split('|')
        if (parts.size != PARTS || parts[0] != VERSION || parts[1] != list || parts[2] != scopeId.toString()) return Decoded.Invalid
        val last = runCatching { UUID.fromString(parts[3]) }.getOrNull()?.takeIf { it.toString() == parts[3] }
        return if (last == null) Decoded.Invalid else Decoded.After(last)
    }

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
