package co.datapipelines.auth.business

import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Transactional bootstrap and break-glass recovery protocol for Business metadata (#1292 §A.3.4).
 *
 * Persists only SHA-256 digests of 256-bit CSPRNG one-time proofs, never plaintext tokens.
 */
open class BusinessSetupService(
    private val installationRepo: BusinessInstallationRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val grantRepo: BusinessGrantRepository,
) {
    @Transactional("metadataTransactionManager")
    open fun issueBootstrapProof(request: BusinessSetupIssueRequest): BusinessSetupIssueResult {
        validateIssueRequest(request, requireReviewer = false)
        val installation = requireEnabledInstallation()
        if (installation.setupCompleted || grantRepo.listUsableAdministrators().isNotEmpty()) {
            throw BusinessSetupException("already_bootstrapped", "Business installation already has an administrator; use recovery.")
        }
        return persistSetupProof(request, PURPOSE_BOOTSTRAP, installation)
    }

    @Transactional("metadataTransactionManager")
    open fun issueRecoveryProof(request: BusinessSetupIssueRequest): BusinessSetupIssueResult {
        validateIssueRequest(request, requireReviewer = true)
        val installation = requireEnabledInstallation()
        if (!installation.setupCompleted || grantRepo.listUsableAdministrators().isNotEmpty()) {
            throw BusinessSetupException(
                "recovery_not_eligible",
                "Recovery requires completed setup and zero usable administrators.",
            )
        }
        return persistSetupProof(request, PURPOSE_RECOVERY, installation)
    }

    @Transactional("metadataTransactionManager")
    open fun confirmProof(request: BusinessSetupConfirmRequest): BusinessSetupConfirmResult {
        validateConfirmInput(request)
        val installation = requireEnabledInstallation()
        val now = installationRepo.currentDbTime()
        val digest = BusinessDigestSupport.sha256Hex(request.proofToken.trim())
        val proof =
            installationRepo.findSetupProofByDigestForUpdate(digest)
                ?: throw BusinessSetupException("proof_invalid", "Setup proof is unknown, consumed, or superseded.")
        verifyProofUsable(proof, digest, request, installation, now)

        val principal = ensureHumanPrincipal(request.targetPrincipalId, now)
        val link =
            if (!request.issuer.isNullOrBlank() && !request.subject.isNullOrBlank()) {
                ensureActiveIdentityLink(principal.id, request.issuer.trim(), request.subject.trim())
            } else {
                null
            }
        val assignment = insertAdministratorAssignment(principal.id, proof.purpose, now)

        val consumed = installationRepo.consumeSetupProof(proof.id)
        if (consumed != 1) {
            throw BusinessSetupException("proof_consumed", "Setup proof was already consumed.")
        }
        val updated = installationRepo.advanceRevision(markSetupCompleted = true)
        installationRepo.appendAuditEvent(
            correlationId = request.correlationId,
            action = "business.${proof.purpose}.confirmed",
            scope = "installation",
            outcome = "ALLOWED",
            reasonCode = proof.reasonCode,
            subjectPrincipalId = principal.id,
            operatorId = request.operatorId?.trim()?.takeIf { it.isNotEmpty() } ?: proof.operatorId,
            reviewerId = proof.reviewerId,
            beforeRevision = installation.authorizationRevision,
            afterRevision = updated.authorizationRevision,
            evidenceRef = proof.evidenceRef,
            detailsJson = """{"purpose":"${proof.purpose}"}""",
        )
        return BusinessSetupConfirmResult(
            purpose = proof.purpose,
            principalId = principal.id,
            identityLinkId = link?.id,
            assignmentId = assignment.id,
            resultingRevision = updated.authorizationRevision,
            correlationId = request.correlationId,
        )
    }

    private fun requireEnabledInstallation(): BusinessInstallationRow {
        val installation = installationRepo.lockInstallationForUpdate()
        if (installation.serviceState != "ENABLED") {
            throw BusinessSetupException("service_disabled", "Business metadata service is disabled.")
        }
        return installation
    }

    private fun persistSetupProof(
        request: BusinessSetupIssueRequest,
        purpose: String,
        installation: BusinessInstallationRow,
    ): BusinessSetupIssueResult {
        verifyIssueTargetAndRevision(request, installation)
        val now = installationRepo.currentDbTime()
        val expiresAt = now.plus(Duration.ofMinutes(BusinessSeedConstants.PROOF_TTL_MINUTES))
        val token = BusinessDigestSupport.generateProofToken()
        val digest = BusinessDigestSupport.sha256Hex(token)
        installationRepo.supersedePendingSetupProofs(purpose)
        val row =
            try {
                installationRepo.insertSetupProof(
                    id = UUID.randomUUID(),
                    proofDigest = digest,
                    purpose = purpose,
                    targetPrincipalId = request.targetPrincipalId,
                    operatorId = request.operatorId.trim(),
                    reviewerId = request.reviewerId?.trim(),
                    evidenceRef = request.evidenceRef.trim(),
                    reasonCode = request.reasonCode.trim(),
                    expectedRevision = installation.authorizationRevision,
                    restoreEpoch = installation.restoreEpoch,
                    expiresAt = expiresAt,
                )
            } catch (ex: DataIntegrityViolationException) {
                throw BusinessSetupException("evidence_conflict", "Evidence reference already used.", ex)
            }
        installationRepo.appendAuditEvent(
            correlationId = request.correlationId,
            action = "business.$purpose.issued",
            scope = "installation",
            outcome = "ALLOWED",
            reasonCode = request.reasonCode.trim(),
            subjectPrincipalId = request.targetPrincipalId,
            operatorId = request.operatorId.trim(),
            reviewerId = request.reviewerId?.trim(),
            beforeRevision = installation.authorizationRevision,
            afterRevision = installation.authorizationRevision,
            evidenceRef = request.evidenceRef.trim(),
            detailsJson = """{"purpose":"$purpose","proofId":"${row.id}"}""",
        )
        return BusinessSetupIssueResult(
            proofId = row.id,
            purpose = purpose,
            targetPrincipalId = request.targetPrincipalId,
            proofToken = token,
            expectedRevision = installation.authorizationRevision,
            restoreEpoch = installation.restoreEpoch,
            expiresAt = expiresAt,
            correlationId = request.correlationId,
        )
    }

    private fun validateIssueRequest(
        request: BusinessSetupIssueRequest,
        requireReviewer: Boolean,
    ) {
        val op = request.operatorId.trim()
        val target = request.targetPrincipalId.toString()
        val invalidOperator = op.isEmpty() || op == target
        val invalidMeta = !isBounded(request.evidenceRef, MAX_EVIDENCE_LENGTH) || !isBounded(request.reasonCode, MAX_LABEL_LENGTH)
        val tooLong =
            op.length > MAX_LABEL_LENGTH || request.reviewerId
                .orEmpty()
                .trim()
                .length > MAX_LABEL_LENGTH
        if (invalidOperator || invalidMeta || tooLong) {
            throw BusinessSetupException("invalid_input", "operatorId, evidenceRef, and reasonCode must be valid and distinct from target.")
        }
        val reviewer = request.reviewerId?.trim()
        val reviewerBad =
            if (requireReviewer) {
                reviewer.isNullOrEmpty() || reviewer == op || reviewer == target
            } else {
                !reviewer.isNullOrEmpty()
            }
        if (reviewerBad) {
            throw BusinessSetupException("invalid_reviewer", "Recovery requires a distinct reviewer; bootstrap takes no reviewer.")
        }
    }

    private fun isBounded(
        value: String,
        maxLength: Int,
    ): Boolean = value.isNotBlank() && value.trim().length <= maxLength

    private fun verifyIssueTargetAndRevision(
        request: BusinessSetupIssueRequest,
        installation: BusinessInstallationRow,
    ) {
        if (request.expectedRevision != null && request.expectedRevision != installation.authorizationRevision) {
            throw BusinessSetupException("revision_mismatch", "Expected revision does not match current installation revision.")
        }
        requireEligibleTarget(
            identityRepo.lockPrincipalsForUpdate(listOf(request.targetPrincipalId)).singleOrNull(),
            installationRepo.currentDbTime(),
        )
    }

    /**
     * A setup target is unknown, or an active human without a built-in assignment that reaches past [now]. Setup never
     * revives a disabled or revoked principal, and never stacks a second administrator interval on an existing one.
     */
    private fun requireEligibleTarget(
        target: BusinessPrincipalRow?,
        now: Instant,
    ) {
        if (target == null) return
        if (target.kind != "human" || target.status != "ACTIVE") {
            throw BusinessSetupException("principal_ineligible", "Target principal must be absent or an active human.")
        }
        val overlapping =
            grantRepo
                .listActiveAssignmentsForPrincipalRoleScope(
                    principalId = target.id,
                    roleNamespace = "standard",
                    roleId = BusinessSeedConstants.ADMIN_ROLE_ID,
                    scope = "business",
                    tenantId = null,
                ).any { assignment -> assignment.validUntil?.isAfter(now) ?: true }
        if (overlapping) {
            throw BusinessSetupException("principal_conflict", "Target principal already holds an administrator assignment.")
        }
    }

    private fun validateConfirmInput(request: BusinessSetupConfirmRequest) {
        val issuerSet = !request.issuer.isNullOrBlank()
        val subjectSet = !request.subject.isNullOrBlank()
        val badOptional = (issuerSet != subjectSet) || (request.expectedRevision != null && request.expectedRevision < 1L)
        val badOperator = request.operatorId != null && request.operatorId.trim() == request.targetPrincipalId.toString()
        if (request.proofToken.isBlank() || badOptional || badOperator) {
            throw BusinessSetupException("invalid_input", "proofToken must be non-blank and optional fields valid.")
        }
    }

    private fun verifyProofUsable(
        proof: BusinessSetupProofRow,
        digest: String,
        request: BusinessSetupConfirmRequest,
        installation: BusinessInstallationRow,
        now: Instant,
    ) {
        val failure =
            when {
                !isProofActive(proof, digest, now) -> {
                    "proof_expired_or_used" to "Setup proof is expired, consumed, or superseded."
                }

                !matchesProofBinding(proof, request, installation) -> {
                    "proof_binding_mismatch" to "Setup proof binding does not match target, revision, or epoch."
                }

                !matchesAdminPredicate(proof, installation) -> {
                    "admin_predicate_failed" to "Administrator predicate no longer permits ${proof.purpose} confirmation."
                }

                else -> {
                    null
                }
            }
        if (failure != null) {
            throw BusinessSetupException(failure.first, failure.second)
        }
    }

    private fun isProofActive(
        proof: BusinessSetupProofRow,
        digest: String,
        now: Instant,
    ): Boolean =
        proof.status == "PENDING" &&
            proof.consumedAt == null &&
            BusinessDigestSupport.constantTimeEquals(proof.proofDigest, digest) &&
            proof.expiresAt.isAfter(now)

    private fun matchesProofBinding(
        proof: BusinessSetupProofRow,
        request: BusinessSetupConfirmRequest,
        installation: BusinessInstallationRow,
    ): Boolean =
        proof.targetPrincipalId == request.targetPrincipalId &&
            proof.expectedRevision == installation.authorizationRevision &&
            (request.expectedRevision == null || request.expectedRevision == installation.authorizationRevision) &&
            proof.restoreEpoch == installation.restoreEpoch &&
            (request.evidenceRef == null || proof.evidenceRef == request.evidenceRef.trim())

    private fun matchesAdminPredicate(
        proof: BusinessSetupProofRow,
        installation: BusinessInstallationRow,
    ): Boolean {
        val noUsableAdministrator = grantRepo.listUsableAdministrators().isEmpty()
        return when (proof.purpose) {
            PURPOSE_BOOTSTRAP -> !installation.setupCompleted && noUsableAdministrator
            PURPOSE_RECOVERY -> installation.setupCompleted && noUsableAdministrator
            else -> false
        }
    }

    private fun ensureHumanPrincipal(
        targetPrincipalId: UUID,
        now: Instant,
    ): BusinessPrincipalRow {
        val locked = identityRepo.lockPrincipalsForUpdate(listOf(targetPrincipalId)).singleOrNull()
        requireEligibleTarget(locked, now)
        return locked ?: identityRepo.insertPrincipal(targetPrincipalId, "human")
    }

    private fun ensureActiveIdentityLink(
        principalId: UUID,
        issuer: String,
        subject: String,
    ): BusinessIdentityLinkRow {
        val existing = identityRepo.findIdentityLinkByIssuerSubject(issuer, subject)
        if (existing == null) {
            return identityRepo.insertIdentityLink(UUID.randomUUID(), principalId, issuer, subject, status = "ACTIVE")
        }
        if (existing.principalId != principalId || existing.status == "REVOKED") {
            throw BusinessSetupException("identity_link_conflict", "Issuer/subject link is owned by another principal or revoked.")
        }
        return if (existing.status == "ACTIVE") {
            existing
        } else {
            requireNotNull(identityRepo.activateIdentityLink(existing.id, existing.sourceRevision + 1))
        }
    }

    private fun insertAdministratorAssignment(
        principalId: UUID,
        purpose: String,
        now: Instant,
    ): BusinessAssignmentRow =
        grantRepo.insertAssignment(
            id = UUID.randomUUID(),
            principalId = principalId,
            roleNamespace = "standard",
            roleId = BusinessSeedConstants.ADMIN_ROLE_ID,
            customRoleVersion = null,
            scope = "business",
            tenantId = null,
            provenance = "setup:$purpose",
            validFrom = now,
            validUntil = null,
        )

    companion object {
        const val PURPOSE_BOOTSTRAP = "bootstrap"
        const val PURPOSE_RECOVERY = "recovery"
        private const val MAX_LABEL_LENGTH = 128
        private const val MAX_EVIDENCE_LENGTH = 256
    }
}
