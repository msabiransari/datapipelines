package co.datapipelines.application.business

import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.DirectoryOwnershipReceipt
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.DirectoryWriteContext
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
     * atomically through the ONE shared directory writer. The same attempt asked again answers the same reservation;
     * an attempt that was aborted or activated since is refused, so a late completion never revives it.
     */
    fun reservePending(
        verifiedAttempt: VerifiedBusinessEnrollmentAttempt,
        expectedGeneration: Long? = null,
    ): BusinessEnrollmentReservation {
        when (val verified = attemptVerifier.verifyAttempt(verifiedAttempt)) {
            AttemptVerificationResult.Verified -> Unit
            is AttemptVerificationResult.Refused -> refuse(verified.reasonCode, "Enrollment attempt refused.")
        }
        val command =
            DirectoryReservationCommand(
                intentKind = ReservationIntentKind.BUSINESS_ENROLLMENT_RESERVE,
                intentId = verifiedAttempt.attemptId,
                correlationId = verifiedAttempt.correlationId,
                actorSide = LoginSide.BUSINESS.wire,
                actorId = verifiedAttempt.actorId,
                side = LoginSide.BUSINESS,
                localAccountId = verifiedAttempt.principalId,
                rawEmail = verifiedAttempt.verifiedEmail,
                credential = pinnedCredential(verifiedAttempt),
                expectedGeneration = expectedGeneration,
                lockParents = {
                    requireEnabledInstallation()
                    requireActiveProvider(verifiedAttempt.providerId, verifiedAttempt.providerRevision)
                },
                sideLocalWrite = { ctx -> stageAttempt(verifiedAttempt, ctx) },
            )
        return owned(sharedLoginDirectory.execute(command)).second
    }

    /** The credential the attempt proved, in the namespace of the provider revision it was proved under. */
    private fun pinnedCredential(attempt: VerifiedBusinessEnrollmentAttempt): VerifiedCredentialInput {
        val namespace =
            providerRepository
                .findProviderNamespace(attempt.providerId, attempt.providerRevision)
                ?.takeIf {
                    it.isVerified && it.namespaceKind == NamespaceKind.OIDC_ISSUER && it.namespaceValue == attempt.issuer
                }
                ?: refuse(
                    SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED,
                    "Provider or verified namespace pin does not match enrollment attempt.",
                )
        return VerifiedCredentialInput(
            providerId = attempt.providerId,
            providerRevision = attempt.providerRevision,
            namespaceKind = namespace.namespaceKind,
            namespaceValue = namespace.namespaceValue,
            subject = attempt.subject,
        )
    }

    private fun stageAttempt(
        attempt: VerifiedBusinessEnrollmentAttempt,
        ctx: DirectoryWriteContext,
    ): BusinessEnrollmentReservation {
        requireActiveHuman(attempt.principalId)
        val identity = requireNotNull(ctx.identity) { "An enrollment reservation has no identity" }
        val binding = requireNotNull(ctx.binding) { "An enrollment reservation has no binding" }
        val staged = repos.identity.findIdentityLinkAttemptByIdForUpdate(attempt.attemptId)
        if (staged == null) insertStagedLink(attempt, identity, binding) else requireSameReservation(staged, attempt, binding)
        return BusinessEnrollmentReservation(
            attemptId = attempt.attemptId,
            linkId = attempt.linkId,
            principalId = attempt.principalId,
            identityId = identity.id,
            identityRevision = identity.revision,
            bindingId = binding.id,
            bindingRevision = binding.revision,
            generation = binding.generation,
            correlationId = attempt.correlationId,
        )
    }

    private fun insertStagedLink(
        attempt: VerifiedBusinessEnrollmentAttempt,
        identity: AuthIdentityRow,
        binding: AuthIdentityBindingRow,
    ) {
        repos.identity.insertIdentityLink(
            id = attempt.linkId,
            principalId = attempt.principalId,
            issuer = binding.namespaceValue,
            subject = binding.subject,
            status = "PENDING",
            sourceRevision = attempt.sourceRevision,
            providerId = attempt.providerId,
            authBindingId = binding.id,
        )
        repos.identity.insertIdentityLinkAttempt(
            attemptId = attempt.attemptId,
            linkId = attempt.linkId,
            principalId = attempt.principalId,
            providerId = attempt.providerId,
            providerRevision = attempt.providerRevision,
            authIdentityId = identity.id,
            authBindingId = binding.id,
            generation = binding.generation,
            expectedPinsJson =
                """{"providerId":"${attempt.providerId}","providerRevision":${attempt.providerRevision},"bindingId":"${binding.id}"}""",
        )
    }

    private fun requireSameReservation(
        staged: BusinessIdentityLinkAttemptRow,
        attempt: VerifiedBusinessEnrollmentAttempt,
        binding: AuthIdentityBindingRow,
    ) {
        val same =
            staged.state in RELEASABLE &&
                staged.linkId == attempt.linkId &&
                staged.principalId == attempt.principalId &&
                staged.providerRevision == attempt.providerRevision &&
                staged.authBindingId == binding.id &&
                staged.generation == binding.generation
        if (!same) refuse(SharedLoginDirectoryReasons.INTENT_MISMATCH, "Enrollment attempt was already used.")
    }

    /**
     * #1254 / #1300 internal entry: records a verified committed domain receipt against a staged
     * `PENDING` attempt after checking fresh principal eligibility and unchanged provider/binding pins. The same receipt
     * confirmed again answers the confirmed attempt.
     *
     * [BusinessDomainReceiptVerifier] is asked while these rows are locked, so an implementation only reads the receipt
     * committed in this same metadata database and never calls out.
     */
    fun confirmPending(
        attemptId: UUID,
        generation: Long,
        domainReceiptId: String,
    ): BusinessIdentityLinkAttemptRow {
        val receiptId = domainReceiptId.trim()
        if (receiptId.isEmpty()) refuse(SharedLoginDirectoryReasons.DOMAIN_RECEIPT_UNCONFIRMED, "Domain receipt ID is required.")
        return requireNotNull(tx.execute { confirmLocked(attemptId, generation, receiptId) }) { "A confirmation returned nothing" }
    }

    private fun confirmLocked(
        attemptId: UUID,
        generation: Long,
        receiptId: String,
    ): BusinessIdentityLinkAttemptRow {
        requireEnabledInstallation()
        val attempt =
            repos.identity.findIdentityLinkAttemptByIdForUpdate(attemptId)
                ?: refuse("attempt_not_found", "Enrollment attempt not found.")
        if (attempt.generation != generation) {
            refuse(SharedLoginDirectoryReasons.GENERATION_MISMATCH, "Enrollment generation mismatch.")
        }
        if (attempt.state == "CONFIRMED" && attempt.domainReceiptId == receiptId) return attempt
        if (attempt.state != "PENDING") refuse("attempt_not_pending", "Enrollment attempt is not pending.")
        requireActiveHuman(attempt.principalId)
        requireActiveProvider(attempt.providerId, attempt.providerRevision)
        if (providerRepository.findProviderNamespace(attempt.providerId, attempt.providerRevision)?.isVerified != true) {
            refuse(PROVIDER_PIN_MISMATCH, "Provider or namespace pins changed.")
        }
        val binding = sharedLoginDirectory.findBindingForSide(attempt.authBindingId, LoginSide.BUSINESS)
        if (binding?.state != DirectoryReservationState.PENDING || binding.generation != generation) {
            refuse(SharedLoginDirectoryReasons.BINDING_INACTIVE, "Pending directory binding is no longer usable.")
        }
        when (val receipt = receiptVerifier.verifyCommittedReceipt(attempt, receiptId)) {
            DomainReceiptVerificationResult.Confirmed -> Unit
            is DomainReceiptVerificationResult.Refused -> refuse(receipt.reasonCode, "Committed domain receipt not confirmed.")
        }
        return requireNotNull(repos.identity.confirmIdentityLinkAttempt(attemptId, receiptId)) { "A locked attempt changed state" }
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
            repos.identity.findIdentityLinkAttempt(attemptId)
                ?: refuse("attempt_not_found", "Enrollment attempt not found.")
        if (probe.state !in RELEASABLE) {
            refuse(SharedLoginDirectoryReasons.RELEASE_FORBIDDEN_EVER_ACTIVE, "Cannot abort an already activated or aborted attempt.")
        }
        val command =
            DirectoryReservationCommand(
                intentKind = ReservationIntentKind.BUSINESS_ENROLLMENT_ABORT,
                intentId = attemptId,
                correlationId = correlationId,
                actorSide = LoginSide.BUSINESS.wire,
                actorId = "business:enrollment_abort",
                side = LoginSide.BUSINESS,
                localAccountId = probe.principalId,
                targetBindingId = probe.authBindingId,
                targetIdentityId = probe.authIdentityId,
                expectedGeneration = generation,
                lockParents = { requireEnabledInstallation() },
                sideLocalWrite = { releaseStagedLink(attemptId, generation) },
            )
        return owned(sharedLoginDirectory.execute(command)).first.generation
    }

    private fun releaseStagedLink(
        attemptId: UUID,
        generation: Long,
    ) {
        val attempt = repos.identity.findIdentityLinkAttemptByIdForUpdate(attemptId)
        if (attempt == null || attempt.state !in RELEASABLE || attempt.generation != generation) {
            refuse(SharedLoginDirectoryReasons.GENERATION_MISMATCH, "Attempt state or generation changed.")
        }
        repos.identity.abortIdentityLinkAttempt(attemptId)
        check(repos.identity.deleteNeverActivePendingIdentityLink(attempt.linkId)) { "A never-active link was not released" }
    }

    private fun requireEnabledInstallation() {
        if (repos.installation.lockInstallationForUpdate().serviceState != "ENABLED") {
            refuse("service_disabled", "Business metadata service is disabled.")
        }
    }

    private fun requireActiveProvider(
        providerId: UUID,
        revision: Long,
    ) {
        val provider = providerRepository.findProviderByIdForShare(providerId)
        if (provider == null || !provider.isActive || provider.revision != revision) {
            refuse(PROVIDER_PIN_MISMATCH, "Identity provider revision changed.")
        }
    }

    private fun requireActiveHuman(principalId: UUID) {
        val target = repos.identity.lockPrincipalsForUpdate(listOf(principalId)).singleOrNull()
        if (target == null || target.kind != "human" || target.status != "ACTIVE") {
            refuse("principal_ineligible", "Target principal is not an active human.")
        }
    }

    private fun <T> owned(outcome: DirectoryReservationOutcome<T>): Pair<DirectoryOwnershipReceipt, T> =
        when (outcome) {
            is DirectoryReservationOutcome.Owned -> outcome.receipt to outcome.value
            is DirectoryReservationOutcome.Pending -> outcome.receipt to outcome.value
            is DirectoryReservationOutcome.Conflict -> refuse(outcome.reasonCode, "Shared login directory conflict.")
            is DirectoryReservationOutcome.Denied -> refuse(outcome.reasonCode, "Shared login directory refusal.")
            is DirectoryReservationOutcome.Impaired -> refuse(outcome.reasonCode, "Shared login directory unavailable.")
        }

    private fun refuse(
        code: String,
        message: String,
    ): Nothing = throw BusinessSetupException(code, message)

    private companion object {
        const val PROVIDER_PIN_MISMATCH = "provider_pin_mismatch"

        /** An attempt in one of these states never activated its link, so its keys can be released. */
        val RELEASABLE = setOf("PENDING", "CONFIRMED")
    }
}
