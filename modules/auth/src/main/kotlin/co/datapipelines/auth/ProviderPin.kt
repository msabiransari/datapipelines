package co.datapipelines.auth

import java.util.UUID

/**
 * The pin of a System sign-in through a provider (#1293 round 5, R5-D2): the provider row's id and its revision when the
 * sign-in started. It travels from the authorization request cookie through the callback, the MFA challenge row and every
 * session reissue, and the provider row must still be usable for System at exactly this revision at each step.
 */
data class ProviderPin(
    val id: UUID,
    val revision: Long,
) {
    init {
        require(revision >= 1L) { "A provider pin revision is at least 1" }
    }

    companion object {
        /** A complete pin from stored or claimed parts; null when either part is absent or unparsable. */
        fun of(
            id: UUID?,
            revision: Number?,
        ): ProviderPin? = if (id != null && revision != null && revision.toLong() >= 1L) ProviderPin(id, revision.toLong()) else null

        /** A complete pin from text parts (cookie attributes, claims); null when either is absent or unparsable. */
        fun parse(
            id: String?,
            revision: String?,
        ): ProviderPin? = of(id?.let { runCatching { UUID.fromString(it) }.getOrNull() }, revision?.toLongOrNull())
    }
}
