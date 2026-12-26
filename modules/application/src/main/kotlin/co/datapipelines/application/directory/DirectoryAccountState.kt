package co.datapipelines.application.directory

import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.authorization.SharedLoginDirectoryReasons

/**
 * Follows a human account's own status in the directory, on either side (#1337 §A.2). A row already in the wanted state
 * keeps its revision, so a repeated command closes no session. PENDING, QUARANTINED and REVOKED rows never change here:
 * enabling an account revives no tombstone and proves no credential.
 */
internal object DirectoryAccountState {
    fun <T> switch(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val active = session.command.desiredActive ?: session.denied(SharedLoginDirectoryReasons.INTENT_MISMATCH)
        return apply(session, if (active) DirectoryReservationState.ACTIVE else DirectoryReservationState.DISABLED)
    }

    /** Ends every method of a closed account for good; its addresses and credentials stay reserved as tombstones. */
    fun <T> close(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> = apply(session, DirectoryReservationState.REVOKED)

    private fun <T> apply(
        session: DirectoryWriteSession<T>,
        target: DirectoryReservationState,
    ): DirectoryReservationOutcome<T> {
        val repository = session.repository
        val command = session.command
        val identities = repository.findIdentitiesByAccountForUpdate(command.side, command.localAccountId)
        val bindings = repository.findBindingsByAccountForUpdate(command.side, command.localAccountId)
        val changedIdentities =
            identities.map {
                moved(it, target, it.state) { requireNotNull(repository.updateIdentityState(it.id, target, it.everActive)) }
            }
        val changedBindings =
            bindings.map {
                moved(it, target, it.state) { requireNotNull(repository.updateBindingState(it.id, target, it.everActive)) }
            }
        return session.complete(
            identity = changedIdentities.minByOrNull(AuthIdentityRow::createdAt)?.found(),
            binding = changedBindings.filter { it.state == target }.minByOrNull(AuthIdentityBindingRow::createdAt)?.found(),
        )
    }

    private fun <R> moved(
        row: R,
        target: DirectoryReservationState,
        state: DirectoryReservationState,
        update: () -> R,
    ): R = if (state in DirectoryWriteSession.SWITCHABLE && state != target) update() else row
}
