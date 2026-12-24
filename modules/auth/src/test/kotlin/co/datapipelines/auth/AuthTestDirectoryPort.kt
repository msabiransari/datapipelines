package co.datapipelines.auth

import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * Test-only [SharedLoginDirectoryPort] backed by real PostgreSQL [SharedLoginDirectoryRepository]
 * for `modules/auth` integration suites that construct [UserService] directly without `modules/application`.
 */
@Suppress("TooManyFunctions", "ReturnCount") // a directory double: one early outcome per refusal
internal class AuthTestDirectoryPort(
    private val repository: SharedLoginDirectoryRepository,
    private val tx: TransactionTemplate,
) : SharedLoginDirectoryPort {
    override fun readReadiness(): AuthDirectoryReadinessRow? = repository.readReadiness()

    /** System suites in this module never pre-lock Business keys; the double locks what the coordinator would. */
    override fun lockKeys(request: DirectoryKeyLock) {
        repository.lockReadinessForShare()
        val accountId = request.accountId ?: return
        repository.findIdentitiesByAccountForUpdate(request.side, accountId)
        repository.findBindingsByAccountForUpdate(request.side, accountId)
    }

    override fun findSystemIdentityByAccount(userId: UUID): AuthIdentityRow? =
        repository.findIdentitiesByAccount(LoginSide.SYSTEM, userId).firstOrNull()

    override fun findSystemIdentityByEmail(rawEmail: String): AuthIdentityRow? =
        LoginEmailNormalizer.normalizeOrNull(rawEmail)?.let { repository.findIdentityByEmailAndSide(it, LoginSide.SYSTEM) }

    override fun findSystemBindingByCredential(
        namespaceKind: NamespaceKind,
        namespaceValue: String,
        subject: String,
    ): AuthIdentityBindingRow? = repository.findBindingByCredentialAndSide(namespaceKind, namespaceValue, subject, LoginSide.SYSTEM)

    override fun findActiveSystemBinding(userId: UUID): AuthIdentityBindingRow? =
        repository.findActiveBindingForAccount(LoginSide.SYSTEM, userId)

    override fun findBindingForSide(
        bindingId: UUID,
        side: LoginSide,
    ): AuthIdentityBindingRow? = repository.findBindingByIdAndSide(bindingId, side)

    override fun findBusinessIdentitiesByPrincipal(principalId: UUID): List<AuthIdentityRow> =
        repository.findIdentitiesByAccount(LoginSide.BUSINESS, principalId)

    override fun findBusinessBindingsByPrincipal(principalId: UUID): List<AuthIdentityBindingRow> =
        repository.findBindingsByAccount(LoginSide.BUSINESS, principalId)

    override fun <T> execute(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> =
        tx.execute { status ->
            command.lockParents()
            val readiness = repository.lockReadinessForShare()
            if (readiness == null || !readiness.isReady) {
                status.setRollbackOnly()
                return@execute DirectoryReservationOutcome.Impaired("directory_readiness_held", command.correlationId)
            }
            val result =
                when (command.intentKind) {
                    ReservationIntentKind.SYSTEM_BOOTSTRAP_PROVISION,
                    ReservationIntentKind.SYSTEM_LOCAL_CREATE,
                    -> handleEmailOnly(command)

                    ReservationIntentKind.SYSTEM_FEDERATED_RETURNING -> handleReturning(command)

                    ReservationIntentKind.SYSTEM_FEDERATED_CLAIM -> handleFederatedClaim(command)

                    ReservationIntentKind.SYSTEM_IDENTITY_RESET -> handleReset(command)

                    ReservationIntentKind.SYSTEM_ACCOUNT_STATE_CHANGE -> handleStatusChange(command)

                    else -> DirectoryReservationOutcome.Denied("intent_mismatch", command.correlationId)
                }
            if (result !is DirectoryReservationOutcome.Owned && result !is DirectoryReservationOutcome.Pending) {
                status.setRollbackOnly()
            }
            result
        } ?: DirectoryReservationOutcome.Impaired("directory_unavailable", command.correlationId)

    private fun <T> handleEmailOnly(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> {
        val email =
            command.rawEmail?.let { LoginEmailNormalizer.normalizeOrNull(it) }
                ?: return DirectoryReservationOutcome.Denied("invalid_or_reserved_email", command.correlationId)
        val gen = repository.nextGeneration()
        val inserted =
            repository.insertIdentityIfAbsent(
                id = UUID.randomUUID(),
                normalizedEmail = email,
                side = command.side,
                localAccountId = command.localAccountId,
                state = DirectoryReservationState.ACTIVE,
                everActive = true,
                generation = gen,
                intentId = command.intentId,
            )
        val created = inserted != null
        val identity = inserted ?: checkNotNull(repository.findIdentityByEmailForUpdate(email))
        if (!created) {
            if (identity.side != command.side) {
                return DirectoryReservationOutcome.Conflict("login_email_unavailable", command.correlationId)
            }
            if (command.intentKind == ReservationIntentKind.SYSTEM_LOCAL_CREATE) {
                return DirectoryReservationOutcome.Conflict("login_email_unavailable", command.correlationId)
            }
        }
        val value =
            command.sideLocalWrite(DirectoryWriteContext(identity, null, created, false, identity.generation, identity.normalizedEmail))
        return DirectoryReservationOutcome.Owned(receipt(identity, null, command.correlationId), value, created, false)
    }

    private fun <T> handleReturning(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> {
        val cred = command.credential ?: return DirectoryReservationOutcome.Denied("invalid_credential_input", command.correlationId)
        val probe =
            repository.findBindingByCredentialAndSide(cred.namespaceKind, cred.namespaceValue, cred.subject, LoginSide.SYSTEM)
                ?: return DirectoryReservationOutcome.Denied("credential_unavailable", command.correlationId)
        // The address row before the credential row, as every claim takes them.
        val identity =
            probe.identityId?.let { repository.findIdentityByIdForUpdate(it) }
                ?: return DirectoryReservationOutcome.Denied("identity_owner_mismatch", command.correlationId)
        val binding = repository.findBindingByIdForUpdate(probe.id)
        // As the coordinator (r11 D1): only the registration that bound the subject may use it.
        if (binding == null || binding.state != DirectoryReservationState.ACTIVE || !cred.mayUseBindingOf(binding.providerId)) {
            return DirectoryReservationOutcome.Conflict("credential_unavailable", command.correlationId)
        }
        val value =
            command.sideLocalWrite(DirectoryWriteContext(identity, binding, false, false, binding.generation, identity.normalizedEmail))
        return DirectoryReservationOutcome.Owned(receipt(identity, binding, command.correlationId), value, false, false)
    }

    private fun <T> handleFederatedClaim(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> {
        val email =
            command.rawEmail?.let { LoginEmailNormalizer.normalizeOrNull(it) }
                ?: return DirectoryReservationOutcome.Denied("invalid_or_reserved_email", command.correlationId)
        val cred = command.credential ?: return DirectoryReservationOutcome.Denied("invalid_credential_input", command.correlationId)
        val gen = repository.nextGeneration()
        val insertedId =
            repository.insertIdentityIfAbsent(
                id = UUID.randomUUID(),
                normalizedEmail = email,
                side = LoginSide.SYSTEM,
                localAccountId = command.localAccountId,
                state = DirectoryReservationState.ACTIVE,
                everActive = true,
                generation = gen,
                intentId = command.intentId,
            )
        val createdIdentity = insertedId != null
        val identity = insertedId ?: checkNotNull(repository.findIdentityByEmailForUpdate(email))
        if (!createdIdentity && identity.side != LoginSide.SYSTEM) {
            return DirectoryReservationOutcome.Conflict("login_email_unavailable", command.correlationId)
        }
        if (holdsAnotherCredential(identity.localAccountId, cred)) {
            return DirectoryReservationOutcome.Conflict("credential_unavailable", command.correlationId)
        }
        val insertedBind =
            repository.insertBindingIfAbsent(
                id = UUID.randomUUID(),
                identityId = identity.id,
                side = LoginSide.SYSTEM,
                localAccountId = identity.localAccountId,
                credential = cred,
                state = DirectoryReservationState.ACTIVE,
                everActive = true,
                generation = gen,
                intentId = command.intentId,
            )
        val createdBinding = insertedBind != null
        val binding =
            insertedBind
                ?: checkNotNull(repository.findBindingByCredentialForUpdate(cred.namespaceKind, cred.namespaceValue, cred.subject))
        if (!createdBinding && !joinable(binding, identity, cred)) {
            return DirectoryReservationOutcome.Conflict("credential_unavailable", command.correlationId)
        }
        val ctx = DirectoryWriteContext(identity, binding, createdIdentity, createdBinding, binding.generation, identity.normalizedEmail)
        val value = command.sideLocalWrite(ctx)
        return DirectoryReservationOutcome.Owned(receipt(identity, binding, command.correlationId), value, createdIdentity, createdBinding)
    }

    /** As the coordinator's claim join: the same System owner, a registration that may use the binding (r11 D1), active. */
    private fun joinable(
        binding: AuthIdentityBindingRow,
        identity: AuthIdentityRow,
        cred: VerifiedCredentialInput,
    ): Boolean =
        binding.side == LoginSide.SYSTEM &&
            binding.localAccountId == identity.localAccountId &&
            cred.mayUseBindingOf(binding.providerId) &&
            binding.state == DirectoryReservationState.ACTIVE

    private fun holdsAnotherCredential(
        account: UUID,
        credential: VerifiedCredentialInput,
    ): Boolean {
        val active = repository.findActiveBindingForAccount(LoginSide.SYSTEM, account) ?: return false
        return active.namespaceValue != credential.namespaceValue || active.subject != credential.subject
    }

    private fun <T> handleReset(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> {
        val identity =
            repository.findIdentitiesByAccountForUpdate(LoginSide.SYSTEM, command.localAccountId).firstOrNull()
                ?: return DirectoryReservationOutcome.Denied("identity_owner_mismatch", command.correlationId)
        repository
            .findBindingsByAccountForUpdate(LoginSide.SYSTEM, command.localAccountId)
            .filter { it.state != DirectoryReservationState.REVOKED }
            .forEach { repository.updateBindingState(it.id, DirectoryReservationState.REVOKED, false) }
        val bumped = repository.bumpIdentityRevision(identity.id) ?: identity
        val value = command.sideLocalWrite(DirectoryWriteContext(bumped, null, false, false, bumped.generation, bumped.normalizedEmail))
        return DirectoryReservationOutcome.Owned(receipt(bumped, null, command.correlationId), value, false, false)
    }

    private fun <T> handleStatusChange(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> {
        val identity =
            repository.findIdentitiesByAccountForUpdate(LoginSide.SYSTEM, command.localAccountId).firstOrNull()
                ?: return DirectoryReservationOutcome.Denied("identity_owner_mismatch", command.correlationId)
        val active = command.desiredActive ?: false
        val target = if (active) DirectoryReservationState.ACTIVE else DirectoryReservationState.DISABLED
        val updated = repository.updateIdentityState(identity.id, target, active, command.intentId) ?: identity
        repository
            .findBindingsByAccountForUpdate(LoginSide.SYSTEM, command.localAccountId)
            .filter { it.state == DirectoryReservationState.ACTIVE || it.state == DirectoryReservationState.DISABLED }
            .forEach { repository.updateBindingState(it.id, target, active) }
        val value = command.sideLocalWrite(DirectoryWriteContext(updated, null, false, false, updated.generation, updated.normalizedEmail))
        return DirectoryReservationOutcome.Owned(receipt(updated, null, command.correlationId), value, false, false)
    }

    private fun receipt(
        identity: AuthIdentityRow,
        binding: AuthIdentityBindingRow?,
        correlationId: UUID,
    ) = DirectoryOwnershipReceipt(
        side = identity.side,
        localAccountId = identity.localAccountId,
        identityId = identity.id,
        identityRevision = identity.revision,
        identityState = identity.state,
        bindingId = binding?.id,
        bindingRevision = binding?.revision,
        bindingState = binding?.state,
        generation = binding?.generation ?: identity.generation,
        correlationId = correlationId,
    )
}
