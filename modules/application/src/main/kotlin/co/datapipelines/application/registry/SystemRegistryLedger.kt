package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LiveBindingPin
import co.datapipelines.auth.LiveSessionAssurance
import co.datapipelines.auth.LiveSessionAuthorityOutcome
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import java.util.UUID

/** The System side's answers, in the System error catalogue. */
internal object SystemRegistryErrors : RegistryErrors {
    override fun invalid(
        reason: String,
        message: String,
    ) = RegistryCommandOutcome.Rejected(HTTP_BAD_REQUEST, "validation.invalid", reason, message)

    override fun forbidden(reason: String) =
        RegistryCommandOutcome.Rejected(HTTP_FORBIDDEN, "auth.role_required", reason, "Super admin required")

    fun mfaRequired(reason: String) =
        RegistryCommandOutcome.Rejected(HTTP_UNAUTHORIZED, "auth.mfa_required", reason, "Current MFA required")

    override fun notFound(reason: String) = RegistryCommandOutcome.Rejected(HTTP_NOT_FOUND, "resource.not_found", reason, "Not found")

    override fun conflict(
        reason: String,
        message: String,
    ) = RegistryCommandOutcome.Rejected(HTTP_CONFLICT, "resource.conflict", reason, message)

    override fun unavailable(reason: String) =
        RegistryCommandOutcome.Rejected(HTTP_UNAVAILABLE, "auth.authorization_unavailable", reason, "The registry is unavailable")

    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_CONFLICT = 409
    private const val HTTP_UNAVAILABLE = 503
}

/**
 * The System registry's ledger for one super admin's command (#1293 round 2): the anchor is
 * `public.auth_registry_state FOR UPDATE`, the caller is re-read under it from `public.users` and the member's
 * authenticators in share mode, a provider session's directory binding after them (#1338 r6 S1), and receipts and audit
 * rows go to `public.auth_registry_commands` and `public.auth_registry_audit`.
 */
internal class SystemRegistryLedger(
    private val repository: AuthProviderRepository,
    private val mfaRepository: MfaRepository,
    private val sharedLoginDirectory: SharedLoginDirectoryPort?,
    private val actor: AuthenticatedPrincipal,
    private val correlationId: UUID,
) : RegistryLedger {
    override val errors: RegistryErrors = SystemRegistryErrors
    override val audience: TransitionAudience = TransitionAudience.SYSTEM
    override val unavailableReason: String = REGISTRY_UNAVAILABLE

    override fun lockAnchor(): Long = repository.lockRegistryStateForUpdate().registryRevision

    override fun callerRefusal(underAnchor: Boolean): RegistryCommandOutcome.Rejected? =
        liveSuperAdminRefusal(mfaRepository, sharedLoginDirectory, actor, forShare = underAnchor)

    override fun identityKey(
        kind: String,
        targetId: String?,
        idempotencyKey: String,
    ): String = RegistryIdentityKeys.system(actor.userId, kind, targetId, idempotencyKey)

    override fun findReceipt(identityKey: String): StoredReceipt? =
        repository.findCommand(identityKey)?.let {
            StoredReceipt(it.id, it.commandKind, it.requestDigest, it.state, it.transitionId, it.resultRef)
        }

    override fun insertReceipt(
        identityKey: String,
        kind: String,
        requestDigest: String,
        state: String,
        transitionId: UUID?,
        pin: BusinessReductionPin,
        correlationId: UUID,
    ) {
        repository.insertCommand(
            commandIdentityKey = identityKey,
            actorUserId = actor.userId,
            commandKind = kind,
            requestDigest = requestDigest,
            state = state,
            transitionId = transitionId,
            resultRef = pin.resultRef,
            resultRevision = pin.revision,
            correlationId = correlationId,
        )
    }

    override fun settleReceipt(
        receiptId: UUID,
        state: String,
        resultRef: String?,
    ): Int = repository.settleCommand(receiptId, state, resultRef)

    override fun advanceRevision(): Long = repository.bumpRegistryRevision()

    override fun audit(
        kind: String,
        targetId: UUID?,
        outcome: RegistryAuditOutcome,
        reason: String,
        beforeRevision: Long?,
        afterRevision: Long?,
        approvalId: UUID?,
    ) {
        // A command naming a provider that does not exist is audited without one (#1338): its row would break the
        // provider key and lose the audit, turning a not-found into an unavailable answer.
        repository.appendAudit(
            correlationId = correlationId,
            actorUserId = actor.userId,
            providerId = targetId?.takeIf { repository.findProviderById(it) != null },
            action = kind,
            outcome = outcome.name,
            reasonCode = reason,
            beforeRevision = beforeRevision,
            afterRevision = afterRevision,
            approvalId = approvalId,
        )
    }

    override fun recordedTransition(targetRef: String): RecordedTransition? =
        repository.findTransitionId(targetRef)?.let { RecordedTransition(it, repository.transitionHasPendingWrites(it)) }

    override fun context(
        expectedRevision: Long,
        originalSessionId: UUID?,
    ): VerifiedTransitionContext {
        val userId = actor.userId.toString()
        return VerifiedTransitionContext(
            audience = TransitionAudience.SYSTEM,
            callerKind = WriteCallerKind.HUMAN,
            callerId = userId,
            clientId = SYSTEM_ADMIN_CLIENT,
            subjectId = userId,
            actorId = null,
            sid = null,
            namespace = SYSTEM_NAMESPACE,
            scope = WriteScopeKind.SYSTEM,
            tenantId = null,
            workspaceId = null,
            activeTargetRef = ACTIVE_TARGET_REF,
            activeRevision = expectedRevision,
            verifiedProofDigest = Digest32.fromHex(RegistryDigests.sha256Hex("$PROOF_LABEL$userId")),
        )
    }

    companion object {
        const val SYSTEM_NAMESPACE = "system"
        const val REGISTRY_UNAVAILABLE = "registry_unavailable"
        private const val SYSTEM_ADMIN_CLIENT = "system-admin"
        private const val ACTIVE_TARGET_REF = "system:administration"
        private const val PROOF_LABEL = "registry-admin:"
        private const val SESSION_NOT_LIVE = "mfa_assurance_required"

        /**
         * Null when [actor] is a live super admin with a current MFA session; [forShare] holds the rows read until the
         * transaction ends, so a demotion or session end waits for the command or follows it.
         *
         * A provider session must also still hold the directory binding it was signed in with ([LiveBindingPin], #1338 r6
         * S1): an identity reset ends it here exactly as at the request filter, with the answer a session that is no longer
         * live gets. Under [forShare] the binding is read after the account's directory identity is held `FOR SHARE`;
         * every writer of a System binding locks that identity first, so a reset in flight is waited for and then seen.
         */
        fun liveSuperAdminRefusal(
            mfaRepository: MfaRepository,
            sharedLoginDirectory: SharedLoginDirectoryPort?,
            actor: AuthenticatedPrincipal,
            forShare: Boolean,
        ): RegistryCommandOutcome.Rejected? {
            if (actor.keyId != null || actor.keyKind != null || actor.keyRole != null) {
                return SystemRegistryErrors.forbidden("session_required")
            }
            val outcome =
                if (forShare) {
                    LiveSessionAssurance.checkForShare(mfaRepository, actor.userId, actor.mfaEpoch, actor.revocationEpoch, actor.ceremonyId)
                } else {
                    LiveSessionAssurance.check(mfaRepository, actor.userId, actor.mfaEpoch, actor.revocationEpoch, actor.ceremonyId)
                }
            return when {
                outcome !is LiveSessionAuthorityOutcome.Valid -> SystemRegistryErrors.mfaRequired(SESSION_NOT_LIVE)
                !LiveBindingPin.judge(actor, sharedLoginDirectory).admits -> SystemRegistryErrors.mfaRequired(SESSION_NOT_LIVE)
                !outcome.authority.isAdmin -> SystemRegistryErrors.forbidden("super_admin_required")
                else -> null
            }
        }
    }
}
