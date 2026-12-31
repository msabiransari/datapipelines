package co.datapipelines.application.directory

import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.authorization.SharedLoginDirectoryReasons

/** System-side writes of the shared login directory (#1337 §A.2). Each locks the email row before the credential row. */
internal object SystemDirectoryWrites {
    fun <T> run(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> =
        when (session.command.intentKind) {
            ReservationIntentKind.SYSTEM_FEDERATED_CLAIM -> federatedClaim(session)
            ReservationIntentKind.SYSTEM_FEDERATED_RETURNING -> federatedReturning(session)
            ReservationIntentKind.SYSTEM_IDENTITY_RESET -> identityReset(session)
            ReservationIntentKind.SYSTEM_ACCOUNT_STATE_CHANGE -> DirectoryAccountState.switch(session)
            else -> createWithoutCredential(session)
        }

    /** Bootstrap and local-password creation: only the exact same intent joins an address that is already owned. */
    private fun <T> createWithoutCredential(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val identity =
            DirectoryKeyClaims.claimEmail(session, DirectoryKeyClaims.emailOf(session), DirectoryReservationState.ACTIVE) {
                it.intentId == session.command.intentId
            }
        return session.complete(identity, binding = null)
    }

    private fun <T> federatedClaim(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val command = session.command
        val identity =
            DirectoryKeyClaims.claimEmail(session, DirectoryKeyClaims.emailOf(session), DirectoryReservationState.ACTIVE) {
                command.allowExistingSystemBootstrapClaim || it.localAccountId == command.localAccountId
            }
        if (identity.row.state != DirectoryReservationState.ACTIVE) session.denied(SharedLoginDirectoryReasons.IDENTITY_INACTIVE)
        val binding = DirectoryKeyClaims.claimBinding(session, identity.row, DirectoryReservationState.ACTIVE)
        if (binding.row.state != DirectoryReservationState.ACTIVE) session.denied(SharedLoginDirectoryReasons.BINDING_INACTIVE)
        return session.complete(identity, binding)
    }

    /** The credential names the account; the row found without a lock is re-read under the ordered locks. */
    private fun <T> federatedReturning(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val credential = DirectoryKeyClaims.credentialOf(session)
        val repository = session.repository
        val probe =
            repository.findBindingByCredentialAndSide(
                credential.namespaceKind,
                credential.namespaceValue,
                credential.subject,
                LoginSide.SYSTEM,
            ) ?: session.denied(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE)
        val identityId = probe.identityId ?: session.denied(SharedLoginDirectoryReasons.BINDING_QUARANTINED)
        val identity =
            repository.findIdentityByIdForUpdate(identityId) ?: session.denied(SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH)
        val binding =
            repository.findBindingByIdForUpdate(probe.id) ?: session.denied(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE)
        // #1337 r11 D1: every registration of one OAuth2 service shares its namespace, so the subject names the person
        // whichever registration signed in. Only the registration that bound it may use it; another needs an explicit link.
        // A reviewed OIDC alias is the same method as its issuer and keeps using the issuer's bindings.
        if (!credential.mayUseBindingOf(binding.providerId)) session.denied(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE)
        returningRefusal(identity, binding)?.let { session.denied(it) }
        // The stored revision is one of the binding's own registration: a return through an alias leaves the pair alone (r14 N3).
        val current =
            if (binding.providerId != credential.providerId || binding.providerRevision == credential.providerRevision) {
                binding
            } else {
                requireNotNull(
                    repository.updateBindingState(binding.id, DirectoryReservationState.ACTIVE, true, credential.providerRevision),
                )
            }
        return session.complete(identity.found(), current.found())
    }

    private fun returningRefusal(
        identity: AuthIdentityRow,
        binding: AuthIdentityBindingRow,
    ): String? {
        val sameOwner = identity.localAccountId == binding.localAccountId && binding.identityId == identity.id
        return when {
            identity.side != LoginSide.SYSTEM || binding.side != LoginSide.SYSTEM -> SharedLoginDirectoryReasons.IDENTITY_SIDE_MISMATCH
            !sameOwner -> SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH
            binding.state == DirectoryReservationState.QUARANTINED -> SharedLoginDirectoryReasons.BINDING_QUARANTINED
            binding.state == DirectoryReservationState.REVOKED -> SharedLoginDirectoryReasons.BINDING_REVOKED
            binding.state != DirectoryReservationState.ACTIVE -> SharedLoginDirectoryReasons.BINDING_INACTIVE
            identity.state != DirectoryReservationState.ACTIVE -> SharedLoginDirectoryReasons.IDENTITY_INACTIVE
            else -> null
        }
    }

    /** Tombstones every credential of the account and keeps its email and UUID; only a fresh subject can claim it again. */
    private fun <T> identityReset(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val repository = session.repository
        val account = session.command.localAccountId
        val identity =
            repository.findIdentitiesByAccountForUpdate(LoginSide.SYSTEM, account).singleOrNull()
                ?: session.denied(SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH)
        val revoked =
            repository
                .findBindingsByAccountForUpdate(LoginSide.SYSTEM, account)
                .filter { it.state != DirectoryReservationState.REVOKED }
                .map { requireNotNull(repository.updateBindingState(it.id, DirectoryReservationState.REVOKED, it.everActive)) }
        val current = if (revoked.isEmpty()) identity else requireNotNull(repository.bumpIdentityRevision(identity.id))
        return session.complete(current.found(), revoked.lastOrNull()?.found())
    }
}
