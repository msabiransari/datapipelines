package co.datapipelines.application.directory

import co.datapipelines.auth.AuthDirectoryReadinessRow
import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.DirectoryKeyLock
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.LoginEmailNormalizer
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.SharedLoginDirectoryRepository
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * The ONE transactional writer of the shared human login directory (#1337, implementation §2.2).
 *
 * Lock order of every command: the caller's own parents (F02 fences, registry, installation), the provider row its
 * credential is pinned to, the readiness row, the email key, the credential key, then the side-local rows its callback
 * writes. All of it is one metadata transaction: a refusal, or a failure of the side-local write, leaves nothing behind.
 *
 * A HELD readiness row refuses every intent that would take, free or re-enable a key. It does not stop an account that
 * already owns its keys from signing in, being disabled, reset or revoked: a hold must never keep an authority alive.
 */
@Suppress("TooManyFunctions")
class SharedLoginDirectoryCoordinator(
    private val repository: SharedLoginDirectoryRepository,
    transactionManager: PlatformTransactionManager,
) : SharedLoginDirectoryPort {
    /** Nested: inside a caller's transaction a refusal undoes this command only, and the caller can still commit its answer. */
    private val tx =
        TransactionTemplate(transactionManager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_NESTED }
    private val ownAuditTx =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

    override fun <T> execute(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> {
        val outcome = attempt(command)
        refusalOf(outcome)?.let { (label, reason) -> auditRefusal(command, label, reason) }
        return outcome
    }

    private fun <T> attempt(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> =
        try {
            requireNotNull(tx.execute { write(command) }) { "A directory transaction returned nothing" }
        } catch (refusal: DirectoryRefusal) {
            refusal.outcome
        } catch (duplicate: DuplicateKeyException) {
            // The database's own message quotes the key, so only the failure's type is logged.
            log.warn("event=auth.directory.duplicate_key intent={} type={}", command.intentKind, duplicate.javaClass.simpleName)
            DirectoryReservationOutcome.Conflict(SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE, command.correlationId)
        } catch (failure: DataAccessException) {
            impaired(command, failure)
        } catch (failure: TransactionException) {
            impaired(command, failure)
        }

    private fun <T> write(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> {
        val session = DirectoryWriteSession(command, repository)
        requireValidInput(session)
        command.lockParents()
        requireTrustedNamespace(session)
        val readiness = repository.lockReadinessForShare()
        if (readiness == null || (changesReservedKeys(command) && !readiness.isReady)) {
            throw DirectoryRefusal(
                DirectoryReservationOutcome.Impaired(SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD, command.correlationId),
            )
        }
        return if (command.side == LoginSide.SYSTEM) SystemDirectoryWrites.run(session) else BusinessDirectoryWrites.run(session)
    }

    private fun changesReservedKeys(command: DirectoryReservationCommand<*>): Boolean =
        when (command.intentKind) {
            ReservationIntentKind.SYSTEM_FEDERATED_RETURNING,
            ReservationIntentKind.SYSTEM_IDENTITY_RESET,
            ReservationIntentKind.BUSINESS_ENROLLMENT_CONFIRM,
            ReservationIntentKind.BUSINESS_LINK_REVOKE,
            ReservationIntentKind.BUSINESS_PRINCIPAL_CLOSE,
            -> false

            ReservationIntentKind.SYSTEM_ACCOUNT_STATE_CHANGE,
            ReservationIntentKind.BUSINESS_PRINCIPAL_STATE_CHANGE,
            -> command.desiredActive != false

            else -> true
        }

    private fun requireValidInput(session: DirectoryWriteSession<*>) {
        val command = session.command
        if (command.side != sideOf(command.intentKind)) session.denied(SharedLoginDirectoryReasons.INTENT_MISMATCH)
        if (command.intentKind in NEEDS_EMAIL) DirectoryKeyClaims.emailOf(session)
        if (command.intentKind in NEEDS_CREDENTIAL) {
            val credential = DirectoryKeyClaims.credentialOf(session)
            val usable =
                credential.subject.isNotBlank() &&
                    credential.subject.length <= MAX_SUBJECT_LENGTH &&
                    credential.namespaceValue.isNotBlank()
            if (!usable) session.denied(SharedLoginDirectoryReasons.INVALID_CREDENTIAL_INPUT)
        }
    }

    /** Holds the provider at the revision the credential was proved under, so a trust change waits for this claim. */
    private fun requireTrustedNamespace(session: DirectoryWriteSession<*>) {
        val credential = session.command.credential ?: return
        val namespace = repository.lockVerifiedNamespace(credential.providerId, credential.providerRevision)
        val trusted =
            namespace != null &&
                namespace.namespaceKind == credential.namespaceKind &&
                namespace.namespaceValue == credential.namespaceValue
        if (!trusted) session.denied(SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED)
    }

    private fun sideOf(kind: ReservationIntentKind): LoginSide =
        if (kind.name.startsWith("SYSTEM_")) LoginSide.SYSTEM else LoginSide.BUSINESS

    private fun impaired(
        command: DirectoryReservationCommand<*>,
        failure: RuntimeException,
    ): DirectoryReservationOutcome<Nothing> {
        log.warn("event=auth.directory.unavailable intent={} type={}", command.intentKind, failure.javaClass.simpleName)
        return DirectoryReservationOutcome.Impaired(SharedLoginDirectoryReasons.DIRECTORY_UNAVAILABLE, command.correlationId)
    }

    private fun refusalOf(outcome: DirectoryReservationOutcome<*>): Pair<String, String>? =
        when (outcome) {
            is DirectoryReservationOutcome.Conflict -> "CONFLICT" to outcome.reasonCode
            is DirectoryReservationOutcome.Denied -> "DENIED" to outcome.reasonCode
            is DirectoryReservationOutcome.Impaired -> "IMPAIRED" to outcome.reasonCode
            is DirectoryReservationOutcome.Owned, is DirectoryReservationOutcome.Pending -> null
        }

    /**
     * The refused work is gone when its audit row is written. A caller's open transaction carries the row, so a refused
     * sign-in never waits for a second pooled connection; if that transaction then rolls back, the row is written again
     * on its own. Losing the row never changes the answer.
     */
    private fun auditRefusal(
        command: DirectoryReservationCommand<*>,
        outcome: String,
        reason: String,
    ) {
        val joined = TransactionSynchronizationManager.isActualTransactionActive()
        appendRefusal(tx, command, outcome, reason)
        if (!joined) return
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCompletion(status: Int) {
                    if (status != TransactionSynchronization.STATUS_COMMITTED) appendRefusal(ownAuditTx, command, outcome, reason)
                }
            },
        )
    }

    private fun appendRefusal(
        transaction: TransactionTemplate,
        command: DirectoryReservationCommand<*>,
        outcome: String,
        reason: String,
    ) {
        try {
            transaction.executeWithoutResult {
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
                    beforeRevision = command.expectedBindingRevision,
                    afterRevision = null,
                    outcome = outcome,
                    reasonCode = reason,
                )
            }
        } catch (failure: DataAccessException) {
            log.warn("event=auth.directory.audit_failed intent={} type={}", command.intentKind, failure.javaClass.simpleName)
        } catch (failure: TransactionException) {
            log.warn("event=auth.directory.audit_failed intent={} type={}", command.intentKind, failure.javaClass.simpleName)
        }
    }

    /**
     * Runs in the caller's transaction, with the same statements the writer itself uses, so the writer's own reads of
     * these rows later re-take locks this transaction already holds. Several bindings are taken as one set: every email
     * row by id, then every credential row by id (r4 E9), so no credential is held while an email is still waited for.
     */
    override fun lockKeys(request: DirectoryKeyLock) {
        request.providerId?.let(repository::lockProviderForShare)
        repository.lockReadinessForShare()
        val accountId = request.accountId
        if (accountId != null) {
            repository.findIdentitiesByAccountForUpdate(request.side, accountId)
            repository.findBindingsByAccountForUpdate(request.side, accountId)
            return
        }
        val probes = request.bindingIds.mapNotNull { repository.findBindingByIdAndSide(it, request.side) }
        inLockOrder(probes.mapNotNull { it.identityId }).forEach(repository::findIdentityByIdForUpdate)
        inLockOrder(probes.map { it.id }).forEach(repository::findBindingByIdForUpdate)
    }

    /** The order PostgreSQL gives `ORDER BY id`, which every other multi-row lock of these tables uses. */
    private fun inLockOrder(ids: List<UUID>): List<UUID> = ids.distinct().sortedBy(UUID::toString)

    override fun readReadiness(): AuthDirectoryReadinessRow? = repository.readReadiness()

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

    private companion object {
        const val MAX_SUBJECT_LENGTH = 512
        val NEEDS_CREDENTIAL =
            setOf(
                ReservationIntentKind.SYSTEM_FEDERATED_CLAIM,
                ReservationIntentKind.SYSTEM_FEDERATED_RETURNING,
                ReservationIntentKind.BUSINESS_ENROLLMENT_RESERVE,
            )
        val NEEDS_EMAIL =
            setOf(
                ReservationIntentKind.SYSTEM_BOOTSTRAP_PROVISION,
                ReservationIntentKind.SYSTEM_LOCAL_CREATE,
                ReservationIntentKind.SYSTEM_FEDERATED_CLAIM,
                ReservationIntentKind.BUSINESS_CONFIGURED_SETUP,
                ReservationIntentKind.BUSINESS_ENROLLMENT_RESERVE,
            )
        val log = LoggerFactory.getLogger(SharedLoginDirectoryCoordinator::class.java)
    }
}
