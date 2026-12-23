package co.datapipelines.application.registry

import co.datapipelines.application.business.BusinessRegistryAccess
import co.datapipelines.application.business.OpResult
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import java.util.UUID

/** The Business side's answers, in the Business authorizer's error catalogue. */
internal object BusinessRegistryErrors : RegistryErrors {
    override fun invalid(
        reason: String,
        message: String,
    ) = RegistryCommandOutcome.Rejected(HTTP_BAD_REQUEST, BusinessRequestAuthorizer.CODE_INVALID_INPUT, reason, message)

    override fun forbidden(reason: String) =
        RegistryCommandOutcome.Rejected(HTTP_FORBIDDEN, BusinessRequestAuthorizer.CODE_NOT_ALLOWED, reason, "Not allowed")

    override fun notFound(reason: String) =
        RegistryCommandOutcome.Rejected(HTTP_NOT_FOUND, BusinessRequestAuthorizer.CODE_NOT_FOUND, reason, "Not found")

    override fun conflict(
        reason: String,
        message: String,
    ) = RegistryCommandOutcome.Rejected(HTTP_CONFLICT, BusinessRequestAuthorizer.CODE_CONFLICT, reason, message)

    override fun unavailable(reason: String) =
        RegistryCommandOutcome.Rejected(HTTP_UNAVAILABLE, BusinessRequestAuthorizer.CODE_UNAVAILABLE, reason, "Service unavailable")

    /** A `#1292` refusal, answered in this catalogue. */
    fun of(fail: OpResult.Fail): RegistryCommandOutcome.Rejected =
        when (fail.error) {
            BusinessError.INVALID_INPUT -> invalid(fail.reason, fail.reason)
            BusinessError.CONCEALED -> notFound(fail.reason)
            BusinessError.CONFLICT, BusinessError.CONTEXT_CHANGED -> conflict(fail.reason, fail.reason)
            BusinessError.IMPAIRED -> unavailable(fail.reason)
            BusinessError.UNAUTHENTICATED, BusinessError.DENIED -> forbidden(fail.reason)
        }

    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_CONFLICT = 409
    private const val HTTP_UNAVAILABLE = 503
}

/**
 * The Business registry's ledger for one caller's command (#1293 round 2, R2-D7, R2-D9): the anchor is the installation
 * row `FOR UPDATE`; the caller is re-derived under it from stored rows by `#1292`'s rules (an active human, an enabled
 * client, an active admission, a current session, and a stored assignment conferring [permissionCode] over [scope]).
 * Nothing the caller value says about its own permissions or scope is read.
 */
internal class BusinessRegistryLedger(
    private val installation: BusinessInstallationRepository,
    private val access: BusinessRegistryAccess,
    private val caller: BusinessBrowserPrincipal,
    private val permissionCode: String,
    /** The scope the caller must cover; null for any scope before authorizing the specific target. */
    private val scope: BusinessScope?,
) : RegistryLedger {
    override val errors: RegistryErrors = BusinessRegistryErrors
    override val audience: TransitionAudience = TransitionAudience.BUSINESS
    override val unavailableReason: String = BUSINESS_DISABLED

    private var restoreEpoch: Long? = null

    /** The authorization revision read under the anchor lock; an approval is bound to it (R2-D8). */
    var anchorRevision: Long? = null
        private set

    val callerPrincipalId get() = caller.subjectPrincipalId

    override fun lockAnchor(): Long? {
        val row = installation.lockInstallationForUpdate().takeIf { it.serviceState == ENABLED } ?: return null
        restoreEpoch = row.restoreEpoch
        anchorRevision = row.authorizationRevision
        return row.authorizationRevision
    }

    override fun callerRefusal(underAnchor: Boolean): RegistryCommandOutcome.Rejected? = if (underAnchor) verifyCaller() else readRefusal()

    /** For a read: the same live caller check, without the anchor lock. */
    fun readRefusal(): RegistryCommandOutcome.Rejected? {
        val row =
            installation.findInstallation()?.takeIf { it.serviceState == ENABLED }
                ?: return BusinessRegistryErrors.unavailable(BUSINESS_DISABLED)
        restoreEpoch = row.restoreEpoch
        return verifyCaller()
    }

    /** Business-wide coverage, or the tenants the caller's stored assignments cover. */
    fun coverage(): Pair<Boolean, Set<UUID>> = access.coverage(caller.subjectPrincipalId, permissionCode)

    /** The live caller check under the anchor lock, against the restore epoch [lockAnchor] or [readRefusal] read. */
    private fun verifyCaller(): RegistryCommandOutcome.Rejected? {
        val epoch = restoreEpoch ?: return BusinessRegistryErrors.unavailable(BUSINESS_DISABLED)
        return access.liveCallerRefusal(caller, permissionCode, scope, epoch)?.let(BusinessRegistryErrors::of)
    }

    /** Whether the live caller's stored assignments of [code] cover [target]; asked under the anchor lock. */
    fun covers(
        target: BusinessScope,
        code: String = permissionCode,
    ): Boolean = access.covers(caller.subjectPrincipalId, code, target)

    override fun identityKey(
        kind: String,
        targetId: String?,
        idempotencyKey: String,
    ): String =
        RegistryIdentityKeys.business(
            caller.subjectPrincipalId,
            caller.clientId,
            caller.scopeKind,
            caller.tenantId,
            kind,
            targetId,
            idempotencyKey,
        )

    override fun findReceipt(identityKey: String): StoredReceipt? =
        installation.findCommandReceipt(identityKey)?.let {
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
        installation.insertCommandReceipt(
            id = UUID.randomUUID(),
            commandIdentityKey = identityKey,
            callerPrincipalId = caller.subjectPrincipalId,
            clientId = caller.clientId,
            actorPrincipalId = null,
            scope = caller.scopeKind,
            tenantId = caller.tenantId,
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
    ): Int = installation.settleCommandReceipt(receiptId, state, resultRef, resultRevision = null)

    override fun advanceRevision(): Long = installation.advanceRevision().authorizationRevision

    override fun audit(
        kind: String,
        targetId: UUID?,
        outcome: RegistryAuditOutcome,
        reason: String,
        beforeRevision: Long?,
        afterRevision: Long?,
        approvalId: UUID?,
    ) {
        installation.appendAuditEvent(
            correlationId = caller.correlationId,
            action = kind,
            scope = caller.scopeKind,
            // business_auth.audit_events has no CONFLICT outcome: a conflict is a refusal there.
            outcome = if (outcome == RegistryAuditOutcome.CONFLICT) RegistryAuditOutcome.DENIED.name else outcome.name,
            reasonCode = reason,
            callerId = caller.subjectPrincipalId.toString(),
            tenantId = caller.tenantId,
            beforeRevision = beforeRevision,
            afterRevision = afterRevision,
            detailsJson =
                when {
                    targetId == null -> "{}"
                    approvalId == null -> """{"target_id":"$targetId"}"""
                    else -> """{"target_id":"$targetId","approval_id":"$approvalId"}"""
                },
        )
    }

    override fun recordedTransition(targetRef: String): RecordedTransition? =
        installation.findTransitionId(targetRef)?.let { RecordedTransition(it, installation.transitionHasPendingWrites(it)) }

    override fun context(
        expectedRevision: Long,
        originalSessionId: UUID?,
    ): VerifiedTransitionContext {
        val sessionId = originalSessionId ?: caller.sessionId
        val subject = caller.subjectPrincipalId.toString()
        val tenantScoped = caller.scopeKind == TENANT && caller.tenantId != null
        return VerifiedTransitionContext(
            audience = TransitionAudience.BUSINESS,
            callerKind = WriteCallerKind.HUMAN,
            callerId = subject,
            clientId = caller.clientId.toString(),
            subjectId = subject,
            actorId = null,
            sid = sessionId,
            namespace = BusinessAuthRegistrySupport.NS,
            scope = if (tenantScoped) WriteScopeKind.TENANT else WriteScopeKind.BUSINESS,
            tenantId = if (tenantScoped) caller.tenantId.toString() else null,
            workspaceId = null,
            activeTargetRef = ACTIVE_TARGET_REF,
            activeRevision = expectedRevision,
            verifiedProofDigest =
                Digest32.fromHex(
                    RegistryDigests.sha256Hex("$PROOF_LABEL$subject|${caller.clientId}|$sessionId"),
                ),
        )
    }

    companion object {
        const val BUSINESS_DISABLED = "business_disabled"
        private const val ENABLED = "ENABLED"
        private const val TENANT = "tenant"
        private const val ACTIVE_TARGET_REF = "business:registry"
        private const val PROOF_LABEL = "registry-business:"
    }
}
