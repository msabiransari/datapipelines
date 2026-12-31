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
import co.datapipelines.auth.business.BusinessIdentityLinkIntentRow
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.DomainReceiptVerificationResult
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.SharedLoginDirectoryReasons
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
    private val attemptVerifier: BusinessIdentityAttemptVerifier = BusinessIdentityAttemptVerifier.FAIL_CLOSED,
    private val receiptVerifier: BusinessDomainReceiptVerifier = BusinessDomainReceiptVerifier.FAIL_CLOSED,
) {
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
        val intent = repos.identity.findIdentityLinkIntentForUpdate(attempt.linkId)
        intent?.let { requireMatchingIntent(it, attempt, binding, repeat = staged != null) }
        if (staged == null) {
            insertStagedLink(attempt, identity, binding)
            intent?.let {
                check(repos.identity.moveIdentityLinkIntent(it.id, INTENT_PENDING, INTENT_CONVERTED)) { "A locked intent moved" }
            }
        } else {
            requireSameReservation(staged, attempt, binding)
        }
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

    /**
     * #1337 r3 D3: an administrator's raw target intent for this link ID decides who and what the link is for. A verified
     * attempt takes it only while it waits, for the same principal, issuer and exact subject; anything else is refused
     * and the reservation is rolled back with it.
     */
    private fun requireMatchingIntent(
        intent: BusinessIdentityLinkIntentRow,
        attempt: VerifiedBusinessEnrollmentAttempt,
        binding: AuthIdentityBindingRow,
        repeat: Boolean,
    ) {
        val expected = if (repeat) INTENT_CONVERTED else INTENT_PENDING
        when {
            intent.status == INTENT_REVOKED -> {
                refuse(SharedLoginDirectoryReasons.LINK_INTENT_WITHDRAWN, "The target intent for this link was withdrawn.")
            }

            intent.status != expected ||
                intent.principalId != attempt.principalId ||
                intent.issuer != binding.namespaceValue ||
                intent.subject != binding.subject -> {
                refuse(SharedLoginDirectoryReasons.LINK_INTENT_MISMATCH, "The attempt does not match the target intent for this link.")
            }

            attempt.sourceRevision < intent.sourceRevision -> {
                refuse(BusinessAdminIdentityOps.STALE_SOURCE, "The attempt is older than the target intent for this link.")
            }
        }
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
     * `PENDING` attempt after checking fresh principal eligibility and unchanged provider/binding pins.
     *
     * #1337 r3 D4: the same confirmation asked again is checked exactly like the first one (enabled installation,
     * generation, active human, provider at the pinned revision, verified namespace, the binding at that generation, the
     * committed receipt) and only then answers the confirmed attempt unchanged; a different receipt is refused. It locks
     * through the directory writer, so the attempt's email and credential rows come before the attempt and the principal,
     * and it joins a caller's open metadata transaction.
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
        val probe = repos.identity.findIdentityLinkAttempt(attemptId) ?: refuse(ATTEMPT_NOT_FOUND, "Enrollment attempt not found.")
        val command =
            DirectoryReservationCommand(
                intentKind = ReservationIntentKind.BUSINESS_ENROLLMENT_CONFIRM,
                intentId = attemptId,
                actorSide = LoginSide.BUSINESS.wire,
                actorId = "business:enrollment_confirm",
                side = LoginSide.BUSINESS,
                localAccountId = probe.principalId,
                targetBindingId = probe.authBindingId,
                targetIdentityId = probe.authIdentityId,
                expectedGeneration = generation,
                lockParents = {
                    requireEnabledInstallation()
                    requireActiveProvider(probe.providerId, probe.providerRevision)
                },
                sideLocalWrite = { ctx -> confirmLocked(probe, generation, receiptId, ctx.binding) },
            )
        return owned(sharedLoginDirectory.execute(command)).second
    }

    /** The checks of a first confirmation, in its order, on rows locked after the directory keys (r3 D4). */
    private fun confirmLocked(
        probe: BusinessIdentityLinkAttemptRow,
        generation: Long,
        receiptId: String,
        binding: AuthIdentityBindingRow?,
    ): BusinessIdentityLinkAttemptRow {
        val principal = repos.identity.lockPrincipalsForUpdate(listOf(probe.principalId)).singleOrNull()
        val attempt =
            repos.identity.findIdentityLinkAttemptByIdForUpdate(probe.attemptId)
                ?: refuse(ATTEMPT_NOT_FOUND, "Enrollment attempt not found.")
        requireSamePins(probe, attempt)
        val replay = requireConfirmable(attempt, generation, receiptId)
        requireActiveHuman(principal)
        if (providerRepository.findProviderNamespace(attempt.providerId, attempt.providerRevision)?.isVerified != true) {
            refuse(PROVIDER_PIN_MISMATCH, "Provider or namespace pins changed.")
        }
        if (binding?.state != DirectoryReservationState.PENDING || binding.generation != generation) {
            refuse(SharedLoginDirectoryReasons.BINDING_INACTIVE, "Pending directory binding is no longer usable.")
        }
        when (val receipt = receiptVerifier.verifyCommittedReceipt(attempt, receiptId)) {
            DomainReceiptVerificationResult.Confirmed -> Unit
            is DomainReceiptVerificationResult.Refused -> refuse(receipt.reasonCode, "Committed domain receipt not confirmed.")
        }
        if (replay) return attempt
        return requireNotNull(repos.identity.confirmIdentityLinkAttempt(attempt.attemptId, receiptId)) { "A locked attempt changed state" }
    }

    private fun requireSamePins(
        probe: BusinessIdentityLinkAttemptRow,
        locked: BusinessIdentityLinkAttemptRow,
    ) {
        val same =
            locked.principalId == probe.principalId &&
                locked.authBindingId == probe.authBindingId &&
                locked.providerId == probe.providerId &&
                locked.providerRevision == probe.providerRevision
        if (!same) refuse(SharedLoginDirectoryReasons.INTENT_MISMATCH, "Enrollment attempt changed while it was locked.")
    }

    /** Whether this is the same confirmation asked again; any other state, generation or receipt is refused. */
    private fun requireConfirmable(
        attempt: BusinessIdentityLinkAttemptRow,
        generation: Long,
        receiptId: String,
    ): Boolean {
        if (attempt.generation != generation) {
            refuse(SharedLoginDirectoryReasons.GENERATION_MISMATCH, "Enrollment generation mismatch.")
        }
        val replay = attempt.state == ATTEMPT_CONFIRMED
        if (replay && attempt.domainReceiptId != receiptId) {
            refuse(SharedLoginDirectoryReasons.DOMAIN_RECEIPT_UNCONFIRMED, "The attempt was confirmed with another receipt.")
        }
        if (!replay && attempt.state != ATTEMPT_PENDING) refuse("attempt_not_pending", "Enrollment attempt is not pending.")
        return replay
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
                ?: refuse(ATTEMPT_NOT_FOUND, "Enrollment attempt not found.")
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
        // r3 D3: the administrator did not withdraw the target, so a fresh attempt may take the intent again.
        repos.identity.findIdentityLinkIntentForUpdate(attempt.linkId)?.let {
            repos.identity.moveIdentityLinkIntent(it.id, INTENT_CONVERTED, INTENT_PENDING)
        }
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

    private fun requireActiveHuman(principalId: UUID) =
        requireActiveHuman(repos.identity.lockPrincipalsForUpdate(listOf(principalId)).singleOrNull())

    private fun requireActiveHuman(locked: BusinessPrincipalRow?) {
        if (locked == null || locked.kind != "human" || locked.status != "ACTIVE") {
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
        const val ATTEMPT_NOT_FOUND = "attempt_not_found"
        const val ATTEMPT_PENDING = "PENDING"
        const val ATTEMPT_CONFIRMED = "CONFIRMED"
        const val INTENT_PENDING = "PENDING"
        const val INTENT_CONVERTED = "CONVERTED"
        const val INTENT_REVOKED = "REVOKED"

        /** An attempt in one of these states never activated its link, so its keys can be released. */
        val RELEASABLE = setOf("PENDING", "CONFIRMED")
    }
}
