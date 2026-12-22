package co.datapipelines.application.business

import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.auth.business.AttemptVerificationResult
import co.datapipelines.auth.business.BusinessDomainReceiptVerifier
import co.datapipelines.auth.business.BusinessEnrollmentReservation
import co.datapipelines.auth.business.BusinessIdentityAttemptVerifier
import co.datapipelines.auth.business.BusinessIdentityLinkAttemptRow
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.DomainReceiptVerificationResult
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * Internal Business enrollment lifecycle service for #1254 / #1300 (#1337 §A.2):
 * - [reservePending]: locks target principal, provider and shared directory keys; reserves verified email
 *   and OIDC credential in `PENDING` state with a staged `business_auth.identity_link_attempts` row.
 * - [confirmPending]: verifies committed #1300 domain receipt for the exact attempt, target and pins;
 *   uncertain/refused confirmation leaves the reservation `PENDING` and unusable.
 * - [abortPending]: terminal release of a never-active pending reservation with late completion excluded,
 *   append-only audit and a new generation.
 *
 * Production defaults wire [BusinessIdentityAttemptVerifier.FAIL_CLOSED] and
 * [BusinessDomainReceiptVerifier.FAIL_CLOSED], refusing missing downstream authority.
 */
class BusinessIdentityEnrollmentService(
    private val repos: BusinessRepositories,
    private val providerRepository: AuthProviderRepository,
    private val sharedLoginDirectory: SharedLoginDirectoryPort,
    transactionManager: PlatformTransactionManager,
    private val attemptVerifier: BusinessIdentityAttemptVerifier = BusinessIdentityAttemptVerifier.FAIL_CLOSED,
    private val receiptVerifier: BusinessDomainReceiptVerifier = BusinessDomainReceiptVerifier.FAIL_CLOSED,
) {
    private val tx = TransactionTemplate(transactionManager)

    /**
     * #1254 internal entry: locks the exact Business target and reserves verified email + OIDC subject
     * atomically through the ONE shared directory writer.
     */
    fun reservePending(
        verifiedAttempt: VerifiedBusinessEnrollmentAttempt,
        expectedGeneration: Long? = null,
    ): BusinessEnrollmentReservation {
        when (val verified = attemptVerifier.verifyAttempt(verifiedAttempt)) {
            AttemptVerificationResult.Verified -> Unit
            is AttemptVerificationResult.Refused -> throw BusinessSetupException(verified.reasonCode, "Enrollment attempt refused.")
        }
        val provider =
            providerRepository.findProviderById(verifiedAttempt.providerId)
                ?: throw BusinessSetupException("provider_not_found", "Identity provider not found.")
        val namespace =
            providerRepository.findProviderNamespace(provider.id, verifiedAttempt.providerRevision)
                ?: throw BusinessSetupException(
                    SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED,
                    "Provider namespace revision not found.",
                )
        val pinsOk =
            provider.isActive &&
                provider.protocol == "oidc" &&
                provider.revision == verifiedAttempt.providerRevision &&
                namespace.isVerified &&
                namespace.namespaceKind == NamespaceKind.OIDC_ISSUER &&
                namespace.namespaceValue == verifiedAttempt.issuer.trim()
        if (!pinsOk) {
            throw BusinessSetupException(
                SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED,
                "Provider or verified namespace pin does not match enrollment attempt.",
            )
        }
        val credential =
            VerifiedCredentialInput(
                providerId = provider.id,
                providerRevision = provider.revision,
                namespaceKind = namespace.namespaceKind,
                namespaceValue = namespace.namespaceValue,
                subject = verifiedAttempt.subject.trim(),
            )
        val command =
            DirectoryReservationCommand(
                intentKind = ReservationIntentKind.BUSINESS_ENROLLMENT_RESERVE,
                intentId = verifiedAttempt.attemptId,
                correlationId = verifiedAttempt.correlationId,
                actorSide = "business",
                actorId = verifiedAttempt.actorId,
                side = LoginSide.BUSINESS,
                localAccountId = verifiedAttempt.principalId,
                rawEmail = verifiedAttempt.verifiedEmail,
                credential = credential,
                expectedGeneration = expectedGeneration,
                lockParents = {
                    val inst = repos.installation.lockInstallationForUpdate()
                    if (inst.serviceState != "ENABLED") {
                        throw BusinessSetupException("service_disabled", "Business metadata service is disabled.")
                    }
                    val lockedProvider = providerRepository.findProviderByIdForShare(provider.id)
                    if (lockedProvider == null || !lockedProvider.isActive || lockedProvider.revision != verifiedAttempt.providerRevision) {
                        throw BusinessSetupException("provider_pin_mismatch", "Identity provider revision changed.")
                    }
                },
                sideLocalWrite = { ctx ->
                    val target =
                        repos.identity.lockPrincipalsForUpdate(listOf(verifiedAttempt.principalId)).singleOrNull()
                            ?: throw BusinessSetupException("principal_not_found", "Target Business principal not found.")
                    if (target.kind != "human" || target.status != "ACTIVE") {
                        throw BusinessSetupException("principal_ineligible", "Target principal is not an active human.")
                    }
                    val identity = requireNotNull(ctx.identity)
                    val binding = requireNotNull(ctx.binding)
                    repos.identity.insertIdentityLink(
                        id = verifiedAttempt.linkId,
                        principalId = target.id,
                        issuer = credential.namespaceValue,
                        subject = credential.subject,
                        status = "PENDING",
                        sourceRevision = verifiedAttempt.sourceRevision,
                        providerId = provider.id,
                        authBindingId = binding.id,
                    )
                    val pinsJson =
                        """{"providerId":"${provider.id}","providerRevision":${provider.revision},"bindingId":"${binding.id}"}"""
                    repos.identity.insertIdentityLinkAttempt(
                        attemptId = verifiedAttempt.attemptId,
                        linkId = verifiedAttempt.linkId,
                        principalId = target.id,
                        providerId = provider.id,
                        providerRevision = provider.revision,
                        authIdentityId = identity.id,
                        authBindingId = binding.id,
                        generation = binding.generation,
                        expectedPinsJson = pinsJson,
                    )
                    BusinessEnrollmentReservation(
                        attemptId = verifiedAttempt.attemptId,
                        linkId = verifiedAttempt.linkId,
                        principalId = target.id,
                        identityId = identity.id,
                        identityRevision = identity.revision,
                        bindingId = binding.id,
                        bindingRevision = binding.revision,
                        generation = binding.generation,
                        correlationId = verifiedAttempt.correlationId,
                    )
                },
            )
        return when (val outcome = sharedLoginDirectory.execute(command)) {
            is DirectoryReservationOutcome.Pending -> outcome.value
            is DirectoryReservationOutcome.Owned -> outcome.value
            is DirectoryReservationOutcome.Conflict -> throw BusinessSetupException(outcome.reasonCode, "Enrollment reservation conflict.")
            is DirectoryReservationOutcome.Denied -> throw BusinessSetupException(outcome.reasonCode, "Enrollment reservation denied.")
            is DirectoryReservationOutcome.Impaired -> throw BusinessSetupException(outcome.reasonCode, "Shared directory unavailable.")
        }
    }

    /**
     * #1254 / #1300 internal entry: records a verified committed domain receipt against a staged
     * `PENDING` attempt after checking fresh principal eligibility and unchanged provider/binding pins.
     */
    fun confirmPending(
        attemptId: UUID,
        generation: Long,
        domainReceiptId: String,
    ): BusinessIdentityLinkAttemptRow {
        if (domainReceiptId.isBlank()) {
            throw BusinessSetupException(SharedLoginDirectoryReasons.DOMAIN_RECEIPT_UNCONFIRMED, "Domain receipt ID is required.")
        }
        return tx.execute {
            val inst = repos.installation.lockInstallationForUpdate()
            if (inst.serviceState != "ENABLED") {
                throw BusinessSetupException("service_disabled", "Business metadata service is disabled.")
            }
            val attempt =
                repos.identity.findIdentityLinkAttemptByIdForUpdate(attemptId)
                    ?: throw BusinessSetupException("attempt_not_found", "Enrollment attempt not found.")
            if (attempt.state != "PENDING") {
                throw BusinessSetupException("attempt_not_pending", "Enrollment attempt is not pending.")
            }
            if (attempt.generation != generation) {
                throw BusinessSetupException(SharedLoginDirectoryReasons.GENERATION_MISMATCH, "Enrollment generation mismatch.")
            }
            val target = repos.identity.lockPrincipalsForUpdate(listOf(attempt.principalId)).singleOrNull()
            if (target == null || target.kind != "human" || target.status != "ACTIVE") {
                throw BusinessSetupException("principal_ineligible", "Target principal is no longer eligible.")
            }
            val provider = providerRepository.findProviderByIdForShare(attempt.providerId)
            val ns = provider?.let { providerRepository.findProviderNamespace(it.id, it.revision) }
            if (provider == null || !provider.isActive || provider.revision != attempt.providerRevision || ns == null || !ns.isVerified) {
                throw BusinessSetupException("provider_pin_mismatch", "Provider or namespace pins changed.")
            }
            val binding = sharedLoginDirectory.findBindingForSide(attempt.authBindingId, LoginSide.BUSINESS)
            if (binding == null || binding.state.wire != "PENDING" || binding.generation != generation) {
                throw BusinessSetupException(SharedLoginDirectoryReasons.BINDING_INACTIVE, "Pending directory binding is no longer usable.")
            }
            when (val receipt = receiptVerifier.verifyCommittedReceipt(attempt, domainReceiptId.trim())) {
                DomainReceiptVerificationResult.Confirmed -> Unit
                is DomainReceiptVerificationResult.Refused ->
                    throw BusinessSetupException(receipt.reasonCode, "Committed domain receipt not confirmed.")
            }
            requireNotNull(repos.identity.confirmIdentityLinkAttempt(attemptId, domainReceiptId.trim())) {
                "Attempt $attemptId changed state concurrently"
            }
        }!!
    }

    /**
     * #1254 internal entry: terminally aborts a never-active pending reservation, excluding late
     * completion, deleting the never-active link and directory binding, auditing the release, and
     * returning the new generation.
     */
    fun abortPending(
        attemptId: UUID,
        generation: Long,
        correlationId: UUID = UUID.randomUUID(),
    ): Long {
        val probe =
            tx.execute { repos.identity.findIdentityLinkAttemptByIdForUpdate(attemptId) }
                ?: throw BusinessSetupException("attempt_not_found", "Enrollment attempt not found.")
        if (probe.state !in setOf("PENDING", "CONFIRMED")) {
            throw BusinessSetupException(
                SharedLoginDirectoryReasons.RELEASE_FORBIDDEN_EVER_ACTIVE,
                "Cannot abort an already activated or aborted attempt.",
            )
        }
        val command =
            DirectoryReservationCommand(
                intentKind = ReservationIntentKind.BUSINESS_ENROLLMENT_ABORT,
                intentId = attemptId,
                correlationId = correlationId,
                actorSide = "business",
                actorId = "business:enrollment_abort",
                side = LoginSide.BUSINESS,
                localAccountId = probe.principalId,
                targetBindingId = probe.authBindingId,
                targetIdentityId = probe.authIdentityId,
                expectedGeneration = generation,
                lockParents = {
                    val inst = repos.installation.lockInstallationForUpdate()
                    if (inst.serviceState != "ENABLED") {
                        throw BusinessSetupException("service_disabled", "Business metadata service is disabled.")
                    }
                },
                sideLocalWrite = {
                    val lockedAttempt =
                        repos.identity.findIdentityLinkAttemptByIdForUpdate(attemptId)
                            ?: throw BusinessSetupException("attempt_not_found", "Enrollment attempt vanished.")
                    if (lockedAttempt.state !in setOf("PENDING", "CONFIRMED") || lockedAttempt.generation != generation) {
                        throw BusinessSetupException(SharedLoginDirectoryReasons.GENERATION_MISMATCH, "Attempt state/generation changed.")
                    }
                    repos.identity.abortIdentityLinkAttempt(attemptId)
                    repos.identity.deleteNeverActivePendingIdentityLink(lockedAttempt.linkId)
                },
            )
        return when (val outcome = sharedLoginDirectory.execute(command)) {
            is DirectoryReservationOutcome.Owned -> outcome.receipt.generation
            is DirectoryReservationOutcome.Conflict -> throw BusinessSetupException(outcome.reasonCode, "Abort refused.")
            is DirectoryReservationOutcome.Denied -> throw BusinessSetupException(outcome.reasonCode, "Abort denied.")
            is DirectoryReservationOutcome.Impaired -> throw BusinessSetupException(outcome.reasonCode, "Directory unavailable.")
            is DirectoryReservationOutcome.Pending -> throw BusinessSetupException("unexpected_pending", "Unexpected pending on abort.")
        }
    }
}
