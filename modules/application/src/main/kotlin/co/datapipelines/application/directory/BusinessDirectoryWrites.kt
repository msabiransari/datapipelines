package co.datapipelines.application.directory

import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.authorization.SharedLoginDirectoryReasons

/**
 * Business-side writes of the shared login directory (#1337 §A.2). The caller holds the Business installation row, so
 * two Business commands never interleave; the email row is still locked before the credential row on every path.
 */
internal object BusinessDirectoryWrites {
    private val USABLE = setOf(DirectoryReservationState.PENDING, DirectoryReservationState.ACTIVE)

    /** Business re-enablement quarantines a waiting binding; its own attempt may still release it. */
    private val NEVER_COMPLETED = setOf(DirectoryReservationState.PENDING, DirectoryReservationState.QUARANTINED)

    fun <T> run(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> =
        when (session.command.intentKind) {
            ReservationIntentKind.BUSINESS_CONFIGURED_SETUP -> configuredSetup(session)
            ReservationIntentKind.BUSINESS_ENROLLMENT_RESERVE -> enrollmentReserve(session)
            ReservationIntentKind.BUSINESS_ENROLLMENT_CONFIRM -> enrollmentConfirm(session)
            ReservationIntentKind.BUSINESS_ENROLLMENT_ACTIVATE -> enrollmentActivate(session)
            ReservationIntentKind.BUSINESS_ENROLLMENT_ABORT -> enrollmentAbort(session)
            ReservationIntentKind.BUSINESS_LINK_REVOKE -> linkRevoke(session)
            ReservationIntentKind.BUSINESS_PRINCIPAL_CLOSE -> DirectoryAccountState.close(session)
            ReservationIntentKind.BUSINESS_PRINCIPAL_STATE_CHANGE -> DirectoryAccountState.switch(session)
            else -> session.denied(SharedLoginDirectoryReasons.INTENT_MISMATCH)
        }

    private fun <T> configuredSetup(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val command = session.command
        val identity =
            DirectoryKeyClaims.claimEmail(session, DirectoryKeyClaims.emailOf(session), DirectoryReservationState.PENDING) {
                it.localAccountId == command.localAccountId && it.intentId == command.intentId
            }
        return session.complete(identity, binding = null, pending = true)
    }

    private fun <T> enrollmentReserve(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val command = session.command
        val email = DirectoryKeyClaims.emailOf(session)
        requireDeclaredEmail(session, email)
        val identity =
            DirectoryKeyClaims.claimEmail(session, email, DirectoryReservationState.PENDING) {
                it.localAccountId == command.localAccountId && it.state in USABLE
            }
        if (command.expectedGeneration != null && identity.row.generation != command.expectedGeneration) {
            session.conflict(SharedLoginDirectoryReasons.GENERATION_MISMATCH)
        }
        val binding = DirectoryKeyClaims.claimBinding(session, identity.row, DirectoryReservationState.PENDING)
        if (binding.row.state != DirectoryReservationState.PENDING) session.conflict(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE)
        return session.complete(identity, binding, pending = true)
    }

    /**
     * A target whose setup declared an address enrolls exactly that address; no other one can be put in its place. A
     * waiting address that an attempt reserved carries that attempt's own binding and does not limit the next method.
     */
    private fun requireDeclaredEmail(
        session: DirectoryWriteSession<*>,
        email: String,
    ) {
        val account = session.command.localAccountId
        val pending =
            session.repository
                .findIdentitiesByAccount(LoginSide.BUSINESS, account)
                .filter { it.state == DirectoryReservationState.PENDING }
        if (pending.isEmpty()) return
        val bindings = session.repository.findBindingsByAccount(LoginSide.BUSINESS, account)
        val declared = pending.filter { row -> bindings.none { it.identityId == row.id && it.intentId == row.intentId } }
        if (declared.isNotEmpty() && declared.none { it.normalizedEmail == email }) {
            session.conflict(SharedLoginDirectoryReasons.PENDING_EMAIL_MISMATCH)
        }
    }

    /**
     * #1337 r3 D4: a confirmation, first or repeated, locks its attempt's email and credential rows before the attempt and
     * the principal. It changes no key; the caller judges the locked rows in the order a first confirmation always did.
     */
    private fun <T> enrollmentConfirm(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val repository = session.repository
        val bindingId = session.command.targetBindingId ?: session.denied(SharedLoginDirectoryReasons.INTENT_MISMATCH)
        val probe = repository.findBindingByIdAndSide(bindingId, LoginSide.BUSINESS)
        val identity = probe?.identityId?.let(repository::findIdentityByIdForUpdate)
        val binding = probe?.let { repository.findBindingByIdForUpdate(it.id) }
        if (binding != null && binding.localAccountId != session.command.localAccountId) {
            session.denied(SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH)
        }
        return session.complete(identity?.found(), binding?.found(), pending = true)
    }

    private fun <T> enrollmentActivate(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val (identity, binding) = lockTarget(session, missing = SharedLoginDirectoryReasons.RAW_LINK_INTENT_UNVERIFIED)
        if (identity == null) session.denied(SharedLoginDirectoryReasons.BINDING_QUARANTINED)
        activationConflict(session.command, identity, binding)?.let { session.conflict(it) }
        val repository = session.repository
        val activeIdentity =
            if (identity.state == DirectoryReservationState.PENDING) {
                requireNotNull(repository.updateIdentityState(identity.id, DirectoryReservationState.ACTIVE, everActive = true))
            } else {
                identity
            }
        val activeBinding = requireNotNull(repository.updateBindingState(binding.id, DirectoryReservationState.ACTIVE, everActive = true))
        return session.complete(activeIdentity.found(), activeBinding.found())
    }

    private fun activationConflict(
        command: DirectoryReservationCommand<*>,
        identity: AuthIdentityRow,
        binding: AuthIdentityBindingRow,
    ): String? =
        when {
            binding.state != DirectoryReservationState.PENDING -> SharedLoginDirectoryReasons.BINDING_INACTIVE
            identity.state !in USABLE -> SharedLoginDirectoryReasons.IDENTITY_INACTIVE
            staleGeneration(command, binding) -> SharedLoginDirectoryReasons.GENERATION_MISMATCH
            command.expectedBindingRevision?.let { it != binding.revision } == true -> SharedLoginDirectoryReasons.REVISION_MISMATCH
            else -> null
        }

    /** Frees the keys of a reservation that was never active; anything that once was active stays as a tombstone. */
    private fun <T> enrollmentAbort(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val (identity, binding) = lockTarget(session, missing = SharedLoginDirectoryReasons.INTENT_MISMATCH)
        if (binding.everActive || binding.state !in NEVER_COMPLETED) {
            session.conflict(SharedLoginDirectoryReasons.RELEASE_FORBIDDEN_EVER_ACTIVE)
        }
        if (staleGeneration(session.command, binding)) session.conflict(SharedLoginDirectoryReasons.GENERATION_MISMATCH)
        val repository = session.repository
        val generation = repository.nextGeneration()
        // The side-local write removes the pending link first, so the link's reference to the binding is gone.
        val value = session.command.sideLocalWrite(session.contextOf(identity?.found(), binding.found(), generation))
        check(repository.deleteNeverActiveBinding(binding.id)) { "A locked never-active binding was not released" }
        // An address declared by configured setup outlives the attempt: only the attempt that reserved an email frees it.
        if (identity != null && identity.intentId == session.command.intentId && !repository.deleteNeverActiveIdentity(identity.id)) {
            repository.handOverIdentityIntent(identity.id)
        }
        val generations = mapOf("previous_generation" to binding.generation, "new_generation" to generation)
        session.audit(identity, binding, generation, DirectoryWriteSession.RELEASED, generations)
        val receipt = session.receiptOf(identity, binding, generation, released = true)
        return DirectoryReservationOutcome.Owned(receipt, value, createdIdentity = false, createdBinding = false)
    }

    private fun <T> linkRevoke(session: DirectoryWriteSession<T>): DirectoryReservationOutcome<T> {
        val (identity, binding) = lockTarget(session, missing = SharedLoginDirectoryReasons.INTENT_MISMATCH)
        val revoked =
            if (binding.state == DirectoryReservationState.REVOKED) {
                binding
            } else {
                val updated = session.repository.updateBindingState(binding.id, DirectoryReservationState.REVOKED, binding.everActive)
                requireNotNull(updated)
            }
        return session.complete(identity?.found(), revoked.found())
    }

    /** Locks the command's binding after the email row it hangs on; both must belong to the command's own Business human. */
    private fun lockTarget(
        session: DirectoryWriteSession<*>,
        missing: String,
    ): Pair<AuthIdentityRow?, AuthIdentityBindingRow> {
        val command = session.command
        val bindingId = command.targetBindingId ?: session.denied(missing)
        val probe = session.repository.findBindingByIdAndSide(bindingId, LoginSide.BUSINESS)
        val identity = probe?.identityId?.let(session.repository::findIdentityByIdForUpdate)
        val binding = probe?.let { session.repository.findBindingByIdForUpdate(it.id) }
        if (binding == null) session.denied(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE)
        val foreign =
            binding.side != LoginSide.BUSINESS ||
                binding.localAccountId != command.localAccountId ||
                binding.identityId != identity?.id
        if (foreign) session.denied(SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH)
        return identity to binding
    }

    private fun staleGeneration(
        command: DirectoryReservationCommand<*>,
        binding: AuthIdentityBindingRow,
    ): Boolean = command.expectedGeneration?.let { it != binding.generation } == true
}
