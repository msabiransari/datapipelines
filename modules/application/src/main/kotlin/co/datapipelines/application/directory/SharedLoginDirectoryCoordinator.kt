package co.datapipelines.application.directory

import co.datapipelines.auth.AuthDirectoryReadinessRow
import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.DirectoryOwnershipReceipt
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.DirectoryWriteContext
import co.datapipelines.auth.LoginEmailNormalizer
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.SharedLoginDirectoryRepository
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionException
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * The ONE transactional coordinator for the shared human login directory (#1337, implementation §2.2).
 *
 * Enforces:
 * 1. Readiness lock and `READY` check on primary PostgreSQL on every new reservation/mutation.
 * 2. Strict lock order: caller F02/registry/installation parents -> readiness (`FOR SHARE`) ->
 *    normalized email key -> `(namespace_kind, namespace_value, subject)` key -> side-local rows.
 * 3. Absent-key race serialization via unique insert (`ON CONFLICT DO NOTHING`) + locked reread.
 * 4. Side-local write callback executed inside the SAME `metadataTransactionManager` transaction.
 * 5. Tombstone preservation for formerly active identities/bindings, and terminal-only release for
 *    proven never-active pending reservations with append-only audit and a new generation.
 */
@Suppress("TooManyFunctions")
class SharedLoginDirectoryCoordinator(
    private val repository: SharedLoginDirectoryRepository,
    transactionManager: PlatformTransactionManager,
) : SharedLoginDirectoryPort {
    private val tx = TransactionTemplate(transactionManager)
    private val auditTx =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

    override fun <T> execute(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> {
        val preflightFailure = validateInputs(command)
        if (preflightFailure != null) {
            recordRefusalAuditOutsideTx(command, preflightFailure)
            return preflightFailure
        }
        return try {
            val result = tx.execute { status -> executeInTx(command, status) }!!
            if (result.refusal != null) {
                recordRefusalAuditOutsideTx(command, result.refusal)
            }
            result.outcome
        } catch (ex: DataIntegrityViolationException) {
            log.warn("Directory constraint conflict intent={} correlationId={}", command.intentKind, command.correlationId)
            val conflict = DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE, command.correlationId)
            recordRefusalAuditOutsideTx(command, conflict)
            conflict
        } catch (ex: DataAccessException) {
            log.warn("Directory metadata unavailable intent={} type={}", command.intentKind, ex.javaClass.simpleName)
            DirectoryReservationOutcome.Impaired(SharedLoginDirectoryReasons.DIRECTORY_UNAVAILABLE, command.correlationId)
        } catch (ex: TransactionException) {
            log.warn("Directory transaction unavailable intent={} type={}", command.intentKind, ex.javaClass.simpleName)
            DirectoryReservationOutcome.Impaired(SharedLoginDirectoryReasons.DIRECTORY_UNAVAILABLE, command.correlationId)
        }
    }

    override fun readReadiness(): AuthDirectoryReadinessRow? = repository.readReadiness()

    override fun findSystemIdentityByAccount(userId: UUID): AuthIdentityRow? =
        repository.findIdentitiesByAccount(LoginSide.SYSTEM, userId).firstOrNull()

    override fun findSystemIdentityByEmail(rawEmail: String): AuthIdentityRow? {
        val normalized = LoginEmailNormalizer.normalizeOrNull(rawEmail) ?: return null
        return repository.findIdentityByEmailAndSide(normalized, LoginSide.SYSTEM)
    }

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

    private data class TxResult<T>(
        val outcome: DirectoryReservationOutcome<T>,
        val refusal: DirectoryReservationOutcome<Nothing>? = null,
    )

    private fun <T> executeInTx(
        command: DirectoryReservationCommand<T>,
        status: TransactionStatus,
    ): TxResult<T> {
        command.lockParents()
        val readiness = repository.lockReadinessForShare()
        if (readiness == null || !readiness.isReady) {
            return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Impaired(SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD, command.correlationId),
            )
        }
        val credentialRefusal = verifyCredentialNamespace(command)
        if (credentialRefusal != null) return rollbackRefusal(status, credentialRefusal)

        return when (command.intentKind) {
            ReservationIntentKind.SYSTEM_BOOTSTRAP_PROVISION,
            ReservationIntentKind.SYSTEM_LOCAL_CREATE,
            -> executeEmailOnlyReservation(command, status, initialState = DirectoryReservationState.ACTIVE, everActive = true)

            ReservationIntentKind.BUSINESS_CONFIGURED_SETUP ->
                executeEmailOnlyReservation(command, status, initialState = DirectoryReservationState.PENDING, everActive = false)

            ReservationIntentKind.SYSTEM_FEDERATED_CLAIM -> executeSystemFederatedClaim(command, status)

            ReservationIntentKind.SYSTEM_FEDERATED_RETURNING -> executeSystemFederatedReturning(command, status)

            ReservationIntentKind.SYSTEM_IDENTITY_RESET -> executeSystemIdentityReset(command, status)

            ReservationIntentKind.SYSTEM_ACCOUNT_STATE_CHANGE,
            ReservationIntentKind.BUSINESS_PRINCIPAL_STATE_CHANGE,
            -> executeAccountStateChange(command, status)

            ReservationIntentKind.BUSINESS_ENROLLMENT_RESERVE -> executeBusinessEnrollmentReserve(command, status)

            ReservationIntentKind.BUSINESS_ENROLLMENT_ACTIVATE -> executeBusinessEnrollmentActivate(command, status)

            ReservationIntentKind.BUSINESS_ENROLLMENT_ABORT -> executeBusinessEnrollmentAbort(command, status)

            ReservationIntentKind.BUSINESS_LINK_REVOKE -> executeBusinessLinkRevoke(command, status)
        }
    }

    private fun <T> executeEmailOnlyReservation(
        command: DirectoryReservationCommand<T>,
        status: TransactionStatus,
        initialState: DirectoryReservationState,
        everActive: Boolean,
    ): TxResult<T> {
        val email = requireNotNull(LoginEmailNormalizer.normalizeOrNull(command.rawEmail))
        val claimed = claimOrJoinEmail(email, command, initialState, everActive)
        if (claimed.refusal != null) return rollbackRefusal(status, claimed.refusal)
        val identity = requireNotNull(claimed.identity)
        val writeCtx =
            DirectoryWriteContext(
                identity = identity,
                binding = null,
                createdIdentity = claimed.created,
                createdBinding = false,
                generation = identity.generation,
                canonicalEmail = identity.normalizedEmail,
            )
        val localValue = command.sideLocalWrite(writeCtx)
        val receipt = buildReceipt(command, identity, null, identity.generation)
        val outcomeLabel = if (initialState == DirectoryReservationState.PENDING) "PENDING" else "ALLOWED"
        appendSuccessAudit(command, identity, null, outcomeLabel)
        val outcome =
            if (initialState == DirectoryReservationState.PENDING) {
                DirectoryReservationOutcome.Pending(receipt, localValue)
            } else {
                DirectoryReservationOutcome.Owned(receipt, localValue, claimed.created, createdBinding = false)
            }
        return TxResult(outcome)
    }

    private fun <T> executeSystemFederatedClaim(
        command: DirectoryReservationCommand<T>,
        status: TransactionStatus,
    ): TxResult<T> {
        val email = requireNotNull(LoginEmailNormalizer.normalizeOrNull(command.rawEmail))
        val cred = requireNotNull(command.credential)
        // Lock order: email FIRST, then credential SECOND.
        val emailStep = claimOrJoinEmailForSystemFederated(email, command)
        if (emailStep.refusal != null) return rollbackRefusal(status, emailStep.refusal)
        val identity = requireNotNull(emailStep.identity)
        if (identity.state != DirectoryReservationState.ACTIVE) {
            return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.IDENTITY_INACTIVE, command.correlationId),
            )
        }
        val bindingStep = claimOrJoinBinding(identity, cred, command, DirectoryReservationState.ACTIVE, everActive = true)
        if (bindingStep.refusal != null) return rollbackRefusal(status, bindingStep.refusal)
        val binding = requireNotNull(bindingStep.binding)
        if (binding.state != DirectoryReservationState.ACTIVE) {
            return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.BINDING_INACTIVE, command.correlationId),
            )
        }
        val writeCtx =
            DirectoryWriteContext(
                identity = identity,
                binding = binding,
                createdIdentity = emailStep.created,
                createdBinding = bindingStep.created,
                generation = binding.generation,
                canonicalEmail = identity.normalizedEmail,
            )
        val localValue = command.sideLocalWrite(writeCtx)
        val receipt = buildReceipt(command, identity, binding, binding.generation)
        appendSuccessAudit(command, identity, binding, "ALLOWED")
        return TxResult(DirectoryReservationOutcome.Owned(receipt, localValue, emailStep.created, bindingStep.created))
    }

    private fun <T> executeSystemFederatedReturning(
        command: DirectoryReservationCommand<T>,
        status: TransactionStatus,
    ): TxResult<T> {
        val cred = requireNotNull(command.credential)
        // Locate owning account by verified credential without locking email first, then acquire email -> binding in order.
        val probe = repository.findBindingByCredentialAndSide(cred.namespaceKind, cred.namespaceValue, cred.subject, LoginSide.SYSTEM)
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE, command.correlationId),
            )
        val identityId = probe.identityId
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.BINDING_QUARANTINED, command.correlationId),
            )
        val identity = repository.findIdentityByIdForUpdate(identityId)
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH, command.correlationId),
            )
        val binding = repository.findBindingByCredentialForUpdate(cred.namespaceKind, cred.namespaceValue, cred.subject)
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE, command.correlationId),
            )
        val denial = validateReturningSystemBinding(identity, binding)
        if (denial != null) return rollbackRefusal(status, DirectoryReservationOutcome.Denied(denial, command.correlationId))
        val updatedBinding =
            if (binding.providerRevision != cred.providerRevision) {
                requireNotNull(repository.updateBindingState(binding.id, DirectoryReservationState.ACTIVE, true, cred.providerRevision))
            } else {
                binding
            }
        val writeCtx =
            DirectoryWriteContext(
                identity = identity,
                binding = updatedBinding,
                createdIdentity = false,
                createdBinding = false,
                generation = updatedBinding.generation,
                canonicalEmail = identity.normalizedEmail,
            )
        val localValue = command.sideLocalWrite(writeCtx)
        val receipt = buildReceipt(command, identity, updatedBinding, updatedBinding.generation)
        appendSuccessAudit(command, identity, updatedBinding, "ALLOWED")
        return TxResult(DirectoryReservationOutcome.Owned(receipt, localValue, createdIdentity = false, createdBinding = false))
    }

    private fun validateReturningSystemBinding(
        identity: AuthIdentityRow,
        binding: AuthIdentityBindingRow,
    ): String? =
        when {
            identity.side != LoginSide.SYSTEM || binding.side != LoginSide.SYSTEM -> {
                SharedLoginDirectoryReasons.IDENTITY_SIDE_MISMATCH
            }

            identity.localAccountId != binding.localAccountId || binding.identityId != identity.id -> {
                SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH
            }

            binding.state == DirectoryReservationState.QUARANTINED -> {
                SharedLoginDirectoryReasons.BINDING_QUARANTINED
            }

            binding.state == DirectoryReservationState.REVOKED -> {
                SharedLoginDirectoryReasons.BINDING_REVOKED
            }

            binding.state != DirectoryReservationState.ACTIVE -> {
                SharedLoginDirectoryReasons.BINDING_INACTIVE
            }

            identity.state != DirectoryReservationState.ACTIVE -> {
                SharedLoginDirectoryReasons.IDENTITY_INACTIVE
            }

            else -> {
                null
            }
        }

    private fun <T> executeSystemIdentityReset(
        command: DirectoryReservationCommand<T>,
        status: TransactionStatus,
    ): TxResult<T> {
        val identities = repository.findIdentitiesByAccountForUpdate(LoginSide.SYSTEM, command.localAccountId)
        val identity = identities.singleOrNull()
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH, command.correlationId),
            )
        val bindings = repository.findBindingsByAccountForUpdate(LoginSide.SYSTEM, command.localAccountId)
        var tombstoned: AuthIdentityBindingRow? = null
        for (binding in bindings) {
            if (binding.state != DirectoryReservationState.REVOKED) {
                tombstoned = requireNotNull(repository.updateBindingState(binding.id, DirectoryReservationState.REVOKED, binding.everActive))
            }
        }
        val bumpedIdentity = requireNotNull(repository.bumpIdentityRevision(identity.id))
        val writeCtx =
            DirectoryWriteContext(
                identity = bumpedIdentity,
                binding = tombstoned,
                createdIdentity = false,
                createdBinding = false,
                generation = bumpedIdentity.generation,
                canonicalEmail = bumpedIdentity.normalizedEmail,
            )
        val localValue = command.sideLocalWrite(writeCtx)
        val receipt = buildReceipt(command, bumpedIdentity, tombstoned, bumpedIdentity.generation)
        appendSuccessAudit(command, bumpedIdentity, tombstoned, "ALLOWED")
        return TxResult(DirectoryReservationOutcome.Owned(receipt, localValue, createdIdentity = false, createdBinding = false))
    }

    private fun <T> executeAccountStateChange(
        command: DirectoryReservationCommand<T>,
        status: TransactionStatus,
    ): TxResult<T> {
        val desiredActive = command.desiredActive
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.INTENT_MISMATCH, command.correlationId),
            )
        val targetState = if (desiredActive) DirectoryReservationState.ACTIVE else DirectoryReservationState.DISABLED
        val identities = repository.findIdentitiesByAccountForUpdate(command.side, command.localAccountId)
        val bindings = repository.findBindingsByAccountForUpdate(command.side, command.localAccountId)
        var primaryIdentity: AuthIdentityRow? = null
        for (identity in identities) {
            if (identity.state == DirectoryReservationState.ACTIVE || identity.state == DirectoryReservationState.DISABLED) {
                val updated = requireNotNull(repository.updateIdentityState(identity.id, targetState, identity.everActive))
                if (primaryIdentity == null) primaryIdentity = updated
            } else if (primaryIdentity == null) {
                primaryIdentity = identity
            }
        }
        var primaryBinding: AuthIdentityBindingRow? = null
        for (binding in bindings) {
            if (binding.state == DirectoryReservationState.ACTIVE || binding.state == DirectoryReservationState.DISABLED) {
                val updated = requireNotNull(repository.updateBindingState(binding.id, targetState, binding.everActive))
                if (primaryBinding == null) primaryBinding = updated
            }
        }
        val gen = primaryIdentity?.generation ?: 1L
        val writeCtx =
            DirectoryWriteContext(
                identity = primaryIdentity,
                binding = primaryBinding,
                createdIdentity = false,
                createdBinding = false,
                generation = gen,
                canonicalEmail = primaryIdentity?.normalizedEmail,
            )
        val localValue = command.sideLocalWrite(writeCtx)
        val receipt = buildReceipt(command, primaryIdentity, primaryBinding, gen)
        appendSuccessAudit(command, primaryIdentity, primaryBinding, "ALLOWED")
        return TxResult(DirectoryReservationOutcome.Owned(receipt, localValue, createdIdentity = false, createdBinding = false))
    }

    private fun <T> executeBusinessEnrollmentReserve(
        command: DirectoryReservationCommand<T>,
        status: TransactionStatus,
    ): TxResult<T> {
        val email = requireNotNull(LoginEmailNormalizer.normalizeOrNull(command.rawEmail))
        val cred = requireNotNull(command.credential)
        // If target has a configured-setup PENDING email reservation, enforce exact match (#1337 §A.2).
        val existingPending =
            repository
                .findIdentitiesByAccountForUpdate(LoginSide.BUSINESS, command.localAccountId)
                .filter { it.state == DirectoryReservationState.PENDING }
        if (existingPending.isNotEmpty() && existingPending.none { it.normalizedEmail == email }) {
            return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.PENDING_EMAIL_MISMATCH, command.correlationId),
            )
        }
        val emailStep = claimOrJoinEmailForBusiness(email, command)
        if (emailStep.refusal != null) return rollbackRefusal(status, emailStep.refusal)
        val identity = requireNotNull(emailStep.identity)
        if (command.expectedGeneration != null && identity.generation != command.expectedGeneration) {
            return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.GENERATION_MISMATCH, command.correlationId),
            )
        }
        val bindingStep = claimOrJoinBinding(identity, cred, command, DirectoryReservationState.PENDING, everActive = false)
        if (bindingStep.refusal != null) return rollbackRefusal(status, bindingStep.refusal)
        val binding = requireNotNull(bindingStep.binding)
        if (binding.state != DirectoryReservationState.PENDING) {
            return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE, command.correlationId),
            )
        }
        val writeCtx =
            DirectoryWriteContext(
                identity = identity,
                binding = binding,
                createdIdentity = emailStep.created,
                createdBinding = bindingStep.created,
                generation = binding.generation,
                canonicalEmail = identity.normalizedEmail,
            )
        val localValue = command.sideLocalWrite(writeCtx)
        val receipt = buildReceipt(command, identity, binding, binding.generation)
        appendSuccessAudit(command, identity, binding, "PENDING")
        return TxResult(DirectoryReservationOutcome.Pending(receipt, localValue))
    }

    private fun <T> executeBusinessEnrollmentActivate(
        command: DirectoryReservationCommand<T>,
        status: TransactionStatus,
    ): TxResult<T> {
        val bindingId = command.targetBindingId
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.RAW_LINK_INTENT_UNVERIFIED, command.correlationId),
            )
        val probe = repository.findBindingByIdAndSide(bindingId, LoginSide.BUSINESS)
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE, command.correlationId),
            )
        val identityId = probe.identityId
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.BINDING_QUARANTINED, command.correlationId),
            )
        // Lock identity FIRST, then binding SECOND.
        val identity = repository.findIdentityByIdForUpdate(identityId)
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH, command.correlationId),
            )
        val binding = repository.findBindingByIdForUpdate(bindingId)
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE, command.correlationId),
            )
        val refusal = validateBusinessActivation(command, identity, binding)
        if (refusal != null) return rollbackRefusal(status, refusal)
        val activeIdentity =
            if (identity.state == DirectoryReservationState.PENDING) {
                requireNotNull(repository.updateIdentityState(identity.id, DirectoryReservationState.ACTIVE, everActive = true))
            } else {
                identity
            }
        val activeBinding =
            requireNotNull(repository.updateBindingState(binding.id, DirectoryReservationState.ACTIVE, everActive = true))
        val writeCtx =
            DirectoryWriteContext(
                identity = activeIdentity,
                binding = activeBinding,
                createdIdentity = false,
                createdBinding = false,
                generation = activeBinding.generation,
                canonicalEmail = activeIdentity.normalizedEmail,
            )
        val localValue = command.sideLocalWrite(writeCtx)
        val receipt = buildReceipt(command, activeIdentity, activeBinding, activeBinding.generation)
        appendSuccessAudit(command, activeIdentity, activeBinding, "ALLOWED")
        return TxResult(DirectoryReservationOutcome.Owned(receipt, localValue, createdIdentity = false, createdBinding = false))
    }

    private fun validateBusinessActivation(
        command: DirectoryReservationCommand<*>,
        identity: AuthIdentityRow,
        binding: AuthIdentityBindingRow,
    ): DirectoryReservationOutcome<Nothing>? =
        when {
            identity.side != LoginSide.BUSINESS || binding.side != LoginSide.BUSINESS -> {
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.IDENTITY_SIDE_MISMATCH, command.correlationId)
            }

            identity.localAccountId != command.localAccountId || binding.localAccountId != command.localAccountId -> {
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH, command.correlationId)
            }

            binding.state != DirectoryReservationState.PENDING -> {
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.BINDING_INACTIVE, command.correlationId)
            }

            identity.state !in setOf(DirectoryReservationState.PENDING, DirectoryReservationState.ACTIVE) -> {
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.IDENTITY_INACTIVE, command.correlationId)
            }

            command.expectedGeneration != null && binding.generation != command.expectedGeneration -> {
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.GENERATION_MISMATCH, command.correlationId)
            }

            command.expectedBindingRevision != null && binding.revision != command.expectedBindingRevision -> {
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.REVISION_MISMATCH, command.correlationId)
            }

            else -> {
                null
            }
        }

    private fun <T> executeBusinessEnrollmentAbort(
        command: DirectoryReservationCommand<T>,
        status: TransactionStatus,
    ): TxResult<T> {
        val bindingId = command.targetBindingId
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.INTENT_MISMATCH, command.correlationId),
            )
        val probe = repository.findBindingByIdAndSide(bindingId, LoginSide.BUSINESS)
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE, command.correlationId),
            )
        val identity = probe.identityId?.let(repository::findIdentityByIdForUpdate)
        val binding = repository.findBindingByIdForUpdate(bindingId)
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE, command.correlationId),
            )
        val refusal = validateAbort(command, binding)
        if (refusal != null) return rollbackRefusal(status, refusal)
        val newGeneration = repository.nextGeneration()
        val writeCtx =
            DirectoryWriteContext(
                identity = identity,
                binding = binding,
                createdIdentity = false,
                createdBinding = false,
                generation = newGeneration,
                canonicalEmail = identity?.normalizedEmail,
            )
        // Side-local write deletes/marks the pending link & attempt FIRST so the FK to auth_identity_bindings clears.
        val localValue = command.sideLocalWrite(writeCtx)
        check(repository.deleteNeverActiveBinding(binding.id)) { "Failed to release never-active pending binding ${binding.id}" }
        if (identity != null && !identity.everActive && identity.state == DirectoryReservationState.PENDING) {
            repository.deleteNeverActiveIdentity(identity.id)
        }
        repository.appendAudit(
            correlationId = command.correlationId,
            actorSide = command.actorSide,
            actorId = command.actorId,
            action = command.intentKind.name.lowercase(),
            targetSide = command.side,
            targetAccountId = command.localAccountId,
            identityId = identity?.id,
            bindingId = binding.id,
            generation = newGeneration,
            beforeRevision = binding.revision,
            afterRevision = null,
            outcome = "RELEASED",
            reasonCode = "terminal_never_active_released",
            details = mapOf("previous_generation" to binding.generation, "new_generation" to newGeneration),
        )
        val receipt =
            DirectoryOwnershipReceipt(
                side = command.side,
                localAccountId = command.localAccountId,
                identityId = identity?.id,
                identityRevision = identity?.revision,
                identityState = null,
                bindingId = binding.id,
                bindingRevision = binding.revision,
                bindingState = null,
                generation = newGeneration,
                ownerEpoch = newGeneration,
                correlationId = command.correlationId,
            )
        return TxResult(DirectoryReservationOutcome.Owned(receipt, localValue, createdIdentity = false, createdBinding = false))
    }

    private fun validateAbort(
        command: DirectoryReservationCommand<*>,
        binding: AuthIdentityBindingRow,
    ): DirectoryReservationOutcome<Nothing>? =
        when {
            binding.side != LoginSide.BUSINESS || binding.localAccountId != command.localAccountId -> {
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH, command.correlationId)
            }

            binding.everActive || binding.state != DirectoryReservationState.PENDING -> {
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.RELEASE_FORBIDDEN_EVER_ACTIVE, command.correlationId)
            }

            command.expectedGeneration != null && binding.generation != command.expectedGeneration -> {
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.GENERATION_MISMATCH, command.correlationId)
            }

            else -> {
                null
            }
        }

    private fun <T> executeBusinessLinkRevoke(
        command: DirectoryReservationCommand<T>,
        status: TransactionStatus,
    ): TxResult<T> {
        val bindingId = command.targetBindingId
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.INTENT_MISMATCH, command.correlationId),
            )
        val binding = repository.findBindingByIdForUpdate(bindingId)
            ?: return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE, command.correlationId),
            )
        if (binding.side != LoginSide.BUSINESS || binding.localAccountId != command.localAccountId) {
            return rollbackRefusal(
                status,
                DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH, command.correlationId),
            )
        }
        val revoked =
            requireNotNull(repository.updateBindingState(binding.id, DirectoryReservationState.REVOKED, binding.everActive))
        val writeCtx =
            DirectoryWriteContext(
                identity = revoked.identityId?.let(repository::findIdentityByIdForUpdate),
                binding = revoked,
                createdIdentity = false,
                createdBinding = false,
                generation = revoked.generation,
                canonicalEmail = null,
            )
        val localValue = command.sideLocalWrite(writeCtx)
        val receipt = buildReceipt(command, writeCtx.identity, revoked, revoked.generation)
        appendSuccessAudit(command, writeCtx.identity, revoked, "ALLOWED")
        return TxResult(DirectoryReservationOutcome.Owned(receipt, localValue, createdIdentity = false, createdBinding = false))
    }

    private data class ClaimedIdentity(
        val identity: AuthIdentityRow?,
        val created: Boolean,
        val refusal: DirectoryReservationOutcome<Nothing>? = null,
    )

    private data class ClaimedBinding(
        val binding: AuthIdentityBindingRow?,
        val created: Boolean,
        val refusal: DirectoryReservationOutcome<Nothing>? = null,
    )

    private fun claimOrJoinEmail(
        email: String,
        command: DirectoryReservationCommand<*>,
        initialState: DirectoryReservationState,
        everActive: Boolean,
    ): ClaimedIdentity {
        val gen = repository.nextGeneration()
        val inserted =
            repository.insertIdentityIfAbsent(
                id = UUID.randomUUID(),
                normalizedEmail = email,
                side = command.side,
                localAccountId = command.localAccountId,
                state = initialState,
                everActive = everActive,
                generation = gen,
                intentId = command.intentId,
            )
        if (inserted != null) return ClaimedIdentity(inserted, created = true)
        val existing = repository.findIdentityByEmailForUpdate(email)
            ?: return ClaimedIdentity(
                null,
                false,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE, command.correlationId),
            )
        val sameIntent =
            existing.side == command.side &&
                existing.localAccountId == command.localAccountId &&
                existing.intentId == command.intentId
        val sameSystemBootstrap =
            command.intentKind == ReservationIntentKind.SYSTEM_BOOTSTRAP_PROVISION &&
                existing.side == LoginSide.SYSTEM &&
                existing.localAccountId == command.localAccountId
        return if (sameIntent || sameSystemBootstrap) {
            ClaimedIdentity(existing, created = false)
        } else {
            ClaimedIdentity(
                null,
                false,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE, command.correlationId),
            )
        }
    }

    private fun claimOrJoinEmailForSystemFederated(
        email: String,
        command: DirectoryReservationCommand<*>,
    ): ClaimedIdentity {
        val gen = repository.nextGeneration()
        val inserted =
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
        if (inserted != null) return ClaimedIdentity(inserted, created = true)
        val existing = repository.findIdentityByEmailForUpdate(email)
            ?: return ClaimedIdentity(
                null,
                false,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE, command.correlationId),
            )
        val claimable =
            existing.side == LoginSide.SYSTEM &&
                (
                    command.allowExistingSystemBootstrapClaim ||
                        existing.localAccountId == command.localAccountId
                )
        return if (claimable) {
            ClaimedIdentity(existing, created = false)
        } else {
            ClaimedIdentity(
                null,
                false,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE, command.correlationId),
            )
        }
    }

    private fun claimOrJoinEmailForBusiness(
        email: String,
        command: DirectoryReservationCommand<*>,
    ): ClaimedIdentity {
        val gen = repository.nextGeneration()
        val inserted =
            repository.insertIdentityIfAbsent(
                id = UUID.randomUUID(),
                normalizedEmail = email,
                side = LoginSide.BUSINESS,
                localAccountId = command.localAccountId,
                state = DirectoryReservationState.PENDING,
                everActive = false,
                generation = gen,
                intentId = command.intentId,
            )
        if (inserted != null) return ClaimedIdentity(inserted, created = true)
        val existing = repository.findIdentityByEmailForUpdate(email)
            ?: return ClaimedIdentity(
                null,
                false,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE, command.correlationId),
            )
        val usableBySameOwner =
            existing.side == LoginSide.BUSINESS &&
                existing.localAccountId == command.localAccountId &&
                existing.state in setOf(DirectoryReservationState.PENDING, DirectoryReservationState.ACTIVE)
        return if (usableBySameOwner) {
            ClaimedIdentity(existing, created = false)
        } else {
            ClaimedIdentity(
                null,
                false,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE, command.correlationId),
            )
        }
    }

    private fun claimOrJoinBinding(
        identity: AuthIdentityRow,
        credential: VerifiedCredentialInput,
        command: DirectoryReservationCommand<*>,
        initialState: DirectoryReservationState,
        everActive: Boolean,
    ): ClaimedBinding {
        val gen = repository.nextGeneration()
        val inserted =
            repository.insertBindingIfAbsent(
                id = UUID.randomUUID(),
                identityId = identity.id,
                side = identity.side,
                localAccountId = identity.localAccountId,
                credential = credential,
                state = initialState,
                everActive = everActive,
                generation = gen,
                intentId = command.intentId,
            )
        if (inserted != null) return ClaimedBinding(inserted, created = true)
        val existing = repository.findBindingByCredentialForUpdate(credential.namespaceKind, credential.namespaceValue, credential.subject)
            ?: return ClaimedBinding(
                null,
                false,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE, command.correlationId),
            )
        val sameOwnerAndIntent =
            existing.side == identity.side &&
                existing.localAccountId == identity.localAccountId &&
                existing.identityId == identity.id &&
                (existing.intentId == command.intentId || existing.state == DirectoryReservationState.ACTIVE)
        return if (sameOwnerAndIntent) {
            ClaimedBinding(existing, created = false)
        } else {
            ClaimedBinding(
                null,
                false,
                DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE, command.correlationId),
            )
        }
    }

    private fun verifyCredentialNamespace(command: DirectoryReservationCommand<*>): DirectoryReservationOutcome<Nothing>? {
        val cred = command.credential ?: return null
        val ns = repository.findVerifiedNamespace(cred.providerId, cred.providerRevision)
        val matches = ns != null && ns.namespaceKind == cred.namespaceKind && ns.namespaceValue == cred.namespaceValue
        return if (matches) {
            null
        } else {
            DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED, command.correlationId)
        }
    }

    private fun validateInputs(command: DirectoryReservationCommand<*>): DirectoryReservationOutcome<Nothing>? {
        val needsEmail =
            command.intentKind in
                setOf(
                    ReservationIntentKind.SYSTEM_BOOTSTRAP_PROVISION,
                    ReservationIntentKind.SYSTEM_LOCAL_CREATE,
                    ReservationIntentKind.SYSTEM_FEDERATED_CLAIM,
                    ReservationIntentKind.BUSINESS_CONFIGURED_SETUP,
                    ReservationIntentKind.BUSINESS_ENROLLMENT_RESERVE,
                )
        if (needsEmail && LoginEmailNormalizer.normalizeOrNull(command.rawEmail) == null) {
            return DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.INVALID_OR_RESERVED_EMAIL, command.correlationId)
        }
        val needsCred =
            command.intentKind in
                setOf(
                    ReservationIntentKind.SYSTEM_FEDERATED_CLAIM,
                    ReservationIntentKind.SYSTEM_FEDERATED_RETURNING,
                    ReservationIntentKind.BUSINESS_ENROLLMENT_RESERVE,
                )
        val cred = command.credential
        val invalidCred =
            needsCred &&
                (cred == null || cred.subject.isBlank() || cred.subject.length > MAX_SUBJECT_LENGTH || cred.namespaceValue.isBlank())
        return if (invalidCred) {
            DirectoryReservationOutcome.Denied(SharedLoginDirectoryReasons.INVALID_CREDENTIAL_INPUT, command.correlationId)
        } else {
            null
        }
    }

    private fun <T> rollbackRefusal(
        status: TransactionStatus,
        refusal: DirectoryReservationOutcome<Nothing>,
    ): TxResult<T> {
        status.setRollbackOnly()
        return TxResult(refusal, refusal)
    }

    private fun buildReceipt(
        command: DirectoryReservationCommand<*>,
        identity: AuthIdentityRow?,
        binding: AuthIdentityBindingRow?,
        generation: Long,
    ): DirectoryOwnershipReceipt =
        DirectoryOwnershipReceipt(
            side = command.side,
            localAccountId = identity?.localAccountId ?: command.localAccountId,
            identityId = identity?.id,
            identityRevision = identity?.revision,
            identityState = identity?.state,
            bindingId = binding?.id,
            bindingRevision = binding?.revision,
            bindingState = binding?.state,
            generation = generation,
            ownerEpoch = maxOf(identity?.revision ?: 0L, binding?.revision ?: 0L, generation),
            correlationId = command.correlationId,
        )

    private fun appendSuccessAudit(
        command: DirectoryReservationCommand<*>,
        identity: AuthIdentityRow?,
        binding: AuthIdentityBindingRow?,
        outcome: String,
    ) {
        repository.appendAudit(
            correlationId = command.correlationId,
            actorSide = command.actorSide,
            actorId = command.actorId,
            action = command.intentKind.name.lowercase(),
            targetSide = command.side,
            targetAccountId = identity?.localAccountId ?: command.localAccountId,
            identityId = identity?.id,
            bindingId = binding?.id,
            generation = binding?.generation ?: identity?.generation,
            beforeRevision = command.expectedBindingRevision ?: command.expectedIdentityRevision,
            afterRevision = binding?.revision ?: identity?.revision,
            outcome = outcome,
            reasonCode = command.intentKind.name.lowercase(),
        )
    }

    private fun recordRefusalAuditOutsideTx(
        command: DirectoryReservationCommand<*>,
        refusal: DirectoryReservationOutcome<Nothing>,
    ) {
        val (outcome, reason) =
            when (refusal) {
                is DirectoryReservationOutcome.Conflict -> "CONFLICT" to refusal.reasonCode
                is DirectoryReservationOutcome.Denied -> "DENIED" to refusal.reasonCode
                is DirectoryReservationOutcome.Impaired -> "IMPAIRED" to refusal.reasonCode
                else -> return
            }
        runCatching {
            auditTx.executeWithoutResult {
                repository.appendAudit(
                    correlationId = command.correlationId,
                    actorSide = command.actorSide,
                    actorId = command.actorId,
                    action = command.intentKind.name.lowercase(),
                    targetSide = command.side,
                    targetAccountId = command.localAccountId,
                    identityId = command.targetIdentityId,
                    bindingId = command.targetBindingId,
                    generation = command.expectedGeneration,
                    beforeRevision = command.expectedBindingRevision ?: command.expectedIdentityRevision,
                    afterRevision = null,
                    outcome = outcome,
                    reasonCode = reason,
                )
            }
        }.onFailure { ex ->
            log.warn("Directory refusal audit failed intent={} type={}", command.intentKind, ex.javaClass.simpleName)
        }
    }

    private companion object {
        const val MAX_SUBJECT_LENGTH = 512
        val log = LoggerFactory.getLogger(SharedLoginDirectoryCoordinator::class.java)
    }
}
