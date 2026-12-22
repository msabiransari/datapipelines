package co.datapipelines.auth

import java.util.UUID

/**
 * The pin of a System sign-in to its shared login directory credential (#1337): the binding's id and its revision when
 * the sign-in proved it. It travels beside [ProviderPin] through the MFA challenge row and every session reissue, so an
 * identity reset or a disable ends the sign-in and every session that came from it.
 */
data class LoginBindingPin(
    val id: UUID,
    val revision: Long,
) {
    /** Whether [binding] is still the exact, usable credential of [accountId]. */
    fun matches(
        binding: AuthIdentityBindingRow?,
        accountId: UUID,
    ): Boolean =
        binding != null &&
            binding.id == id &&
            binding.revision == revision &&
            binding.state == DirectoryReservationState.ACTIVE &&
            binding.localAccountId == accountId

    companion object {
        /** A complete pin from stored or claimed parts; null when either part is absent. */
        fun of(
            id: UUID?,
            revision: Number?,
        ): LoginBindingPin? = if (id != null && revision != null) LoginBindingPin(id, revision.toLong()) else null
    }
}
