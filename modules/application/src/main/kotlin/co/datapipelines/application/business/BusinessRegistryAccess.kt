package co.datapipelines.application.business

import co.datapipelines.application.business.BusinessAdminPolicy.storedScope
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessApprovalRow
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessScope
import java.util.UUID

/** One registry change that may need another person's approval (#1293 round 2, R2-D8). */
internal data class RegistryApprovalRequest(
    val approvalId: UUID?,
    val callerPrincipalId: UUID,
    /** Whether the change raises the caller's own access: a self admission, or a tenant binding on the caller's own admission. */
    val selfChange: Boolean,
    val scope: BusinessScope,
    val changeDigest: String,
    val authorizationRevision: Long,
)

/**
 * What the Business registry asks of `#1292`'s stored authority, on the same rules (#1293 round 2, R2-D7, R2-D8): the
 * live caller re-derived from stored rows (the caller value's own permission list is never read), the scope a caller's
 * assignments cover, and dual control for a change to the caller's own access.
 *
 * Every call runs inside the registry command's transaction, after the installation row is locked.
 */
class BusinessRegistryAccess internal constructor(
    private val repos: BusinessRepositories,
    private val callers: BusinessCallerAuthority,
) {
    /** Null when [caller] may act with [permissionCode] at [scope] (any scope when null); otherwise the refusal. */
    internal fun liveCallerRefusal(
        caller: BusinessBrowserPrincipal,
        permissionCode: String,
        scope: BusinessScope?,
        restoreEpoch: Long,
    ): OpResult.Fail? =
        when {
            !identityLive(caller) || !sessionCurrent(caller, restoreEpoch) -> denied()
            conferring(caller.subjectPrincipalId, permissionCode, scope).isEmpty() -> denied()
            else -> null
        }

    /** The caller's principal is an active person, and its client and its admission to that client are active. */
    private fun identityLive(caller: BusinessBrowserPrincipal): Boolean {
        val identity = repos.identity
        val principal = identity.findPrincipal(caller.subjectPrincipalId)
        val client = identity.findClient(caller.clientId)
        val admission = identity.findClientAdmission(caller.clientId, caller.subjectPrincipalId, caller.audience)
        return principal != null && principal.kind == HUMAN && principal.status == ACTIVE &&
            client != null && client.enabled && client.state == ACTIVE &&
            admission != null && admission.status == ACTIVE
    }

    /** The caller's session is active, unexpired at database time, its own, and at the revisions the caller was built from. */
    private fun sessionCurrent(
        caller: BusinessBrowserPrincipal,
        restoreEpoch: Long,
    ): Boolean {
        val session = repos.identity.findSession(caller.sessionId) ?: return false
        return session.state == ACTIVE &&
            session.expiresAt.isAfter(repos.installation.currentDbTime()) &&
            session.subjectPrincipalId == caller.subjectPrincipalId &&
            session.actorPrincipalId == null &&
            session.clientId == caller.clientId &&
            session.sessionRevision == caller.sessionRevision &&
            session.contextRevision == caller.contextRevision &&
            session.restoreEpoch == restoreEpoch
    }

    /** Whether [principalId]'s stored assignments confer [permissionCode] over [scope]. */
    internal fun covers(
        principalId: UUID,
        permissionCode: String,
        scope: BusinessScope,
    ): Boolean = conferring(principalId, permissionCode, scope).isNotEmpty()

    /** Business-wide coverage, or the tenants [principalId]'s stored assignments of [permissionCode] cover. */
    internal fun coverage(
        principalId: UUID,
        permissionCode: String,
    ): Pair<Boolean, Set<UUID>> {
        val scopes = conferring(principalId, permissionCode, null).map { it.storedScope() }
        return (BusinessScope.BUSINESS in scopes) to scopes.mapNotNull { it.tenantId }.toSet()
    }

    /** The stored assignments that confer [permissionCode]; with a [scope], only those whose stored scope covers it. */
    private fun conferring(
        principalId: UUID,
        permissionCode: String,
        scope: BusinessScope?,
    ): List<BusinessAssignmentRow> {
        val all = repos.grants.findConferringAssignments(principalId, permissionCode)
        return if (scope == null) all else all.filter { it.storedScope().covers(scope) }
    }

    /**
     * Null when the change may proceed. A presented approval is always checked, as `#1292`'s gate does: it must be the
     * caller's, unused, in date, given by a principal other than the caller who holds `APPROVAL` now, for exactly this
     * change's digest, scope and authorization revision. The approval row is locked and stays so until the commit.
     */
    internal fun approvalRefusal(request: RegistryApprovalRequest): OpResult.Fail? {
        val approvalId = request.approvalId ?: return if (request.selfChange) refused(APPROVAL_REQUIRED) else null
        val approval =
            repos.installation
                .findApprovalForUpdate(approvalId)
                ?.takeIf { it.initiatorPrincipalId == request.callerPrincipalId }
        val now = repos.installation.currentDbTime()
        return when {
            approval == null -> refused("approval_initiator_mismatch")
            approval.status != APPROVED || approval.consumedAt != null -> OpResult.Fail(BusinessError.CONFLICT, "approval_already_used")
            !approval.expiresAt.isAfter(now) -> OpResult.Fail(BusinessError.CONFLICT, "approval_expired")
            approval.approverPrincipalId == request.callerPrincipalId -> refused(BusinessApprovalGate.SELF_APPROVAL)
            else -> approverRefusal(approval.approverPrincipalId, request.scope) ?: bindingRefusal(approval, request)
        }
    }

    /** Marks a checked approval used, in the command's own transaction. */
    internal fun consume(approvalId: UUID) {
        check(repos.installation.consumeApproval(approvalId) == 1) { "A locked approval was not consumable" }
    }

    private fun approverRefusal(
        approverId: UUID,
        scope: BusinessScope,
    ): OpResult.Fail? {
        val approver = repos.identity.findPrincipal(approverId)
        return if (approver == null || approver.status != ACTIVE) {
            refused(APPROVER_NOT_ELIGIBLE)
        } else {
            callers.controlledRefusal(BusinessControlledAuthorityKind.APPROVAL, approverId, scope, notHeld = APPROVER_NOT_ELIGIBLE)
        }
    }

    private fun bindingRefusal(
        approval: BusinessApprovalRow,
        request: RegistryApprovalRequest,
    ): OpResult.Fail? {
        val approved = BusinessApprovalGate.approvedRevision(approval.expectedRevisionsJson)
        return when {
            approval.scope != request.scope.kind.wire || approval.tenantId != request.scope.tenantId -> {
                OpResult.Fail(BusinessError.CONFLICT, "approval_scope_mismatch")
            }

            approval.changeDigest != request.changeDigest -> {
                OpResult.Fail(BusinessError.CONFLICT, "approval_digest_mismatch")
            }

            approved != request.authorizationRevision -> {
                OpResult.Fail(BusinessError.CONFLICT, "approval_revision_mismatch")
            }

            else -> {
                null
            }
        }
    }

    private fun denied() = OpResult.Fail(BusinessError.DENIED, BusinessCallerAuthority.CALLER_NOT_AUTHORIZED)

    private fun refused(reason: String) = OpResult.Fail(BusinessError.DENIED, reason)

    companion object {
        const val APPROVAL_REQUIRED = "approval_required"
        private const val APPROVER_NOT_ELIGIBLE = "approver_not_eligible"
        private const val APPROVED = "APPROVED"
        private const val ACTIVE = "ACTIVE"
        private const val HUMAN = "human"
    }
}
