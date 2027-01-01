package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.auth.business.BusinessSessionRow
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessGrantStore
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import java.util.UUID

/** The stored assignments a write relies on: the subject's, and the actor's when somebody acts for the subject. */
data class BusinessWriteAssignments(
    val assignmentId: UUID,
    val actorAssignmentId: UUID? = null,
)

/**
 * Names the stored assignments behind a write's authority. The default names none, so a write is refused until a later
 * lane can say which assignment was selected.
 */
fun interface BusinessAssignmentResolver {
    fun resolve(authority: WriteAuthorityContext): BusinessWriteAssignments?

    companion object {
        val FAIL_CLOSED: BusinessAssignmentResolver = BusinessAssignmentResolver { null }
    }
}

/**
 * The live authority of a Business write (#1292 §A.3), asked inside the admission's or the close's own transaction.
 *
 * It holds the installation row in share mode before it resolves. Every administration command holds that row for
 * update, so an admission either sees the command's result or is committed before the command begins to look. The grant
 * fence carries the assignment's id, the same id its removal closes. A write under an OAuth grant is never decided here: the
 * grant's own lineage decides it (#1239 §A.4), and without that adapter it is refused.
 */
internal class BusinessLiveWriteAuthority(
    private val repos: BusinessRepositories,
    private val grantStore: BusinessGrantStore,
    private val assignments: BusinessAssignmentResolver,
    private val join: BusinessReductionJoin,
) : LiveWriteAuthority {
    override fun requireCurrent(
        command: WriteAdmissionCommand,
        lockedEpochs: Map<Digest32, Long>,
    ): LiveAuthorityVerdict = verdictOf(command.authority)

    override fun requireDisclosureAllowed(
        authority: WriteAuthorityContext,
        decisionId: UUID,
    ): LiveAuthorityVerdict = verdictOf(authority)

    override fun invalidateOnClose(
        transitionId: UUID,
        advancedEpochs: Map<Digest32, Long>,
    ) {
        if (join.writeOnClose(transitionId)) return
        // Closed without an administration command, as a session's end is: the close itself is what is recorded.
        val installation = repos.installation.findInstallation() ?: return
        repos.installation.appendAuditEvent(
            correlationId = transitionId,
            action = "business.fences.closed",
            scope = "installation",
            outcome = AuditOutcome.ALLOWED.name,
            reasonCode = "f02_close",
            beforeRevision = installation.authorizationRevision,
            afterRevision = installation.authorizationRevision,
            detailsJson = """{"closedFenceCount":${advancedEpochs.size}}""",
        )
    }

    private fun verdictOf(authority: WriteAuthorityContext): LiveAuthorityVerdict {
        if (authority.oauthGrant != null) return LiveAuthorityVerdict.Denied("oauth_grant_not_judged")
        val installation =
            repos.installation.lockInstallationForShare() ?: return LiveAuthorityVerdict.Unavailable("business_not_installed")
        val request = requestOf(authority)
        return when (request) {
            is RequestRead.Refused -> LiveAuthorityVerdict.Denied(request.reason)
            is RequestRead.Read -> verdictOf(authority, request.value, installation)
        }
    }

    private fun verdictOf(
        authority: WriteAuthorityContext,
        request: BusinessGrantResolveRequest,
        installation: BusinessInstallationRow,
    ): LiveAuthorityVerdict =
        when (val resolved = grantStore.resolve(request)) {
            is BusinessGrantResolution.Rejected -> {
                if (resolved.error == BusinessError.IMPAIRED) {
                    LiveAuthorityVerdict.Unavailable(resolved.reason)
                } else {
                    LiveAuthorityVerdict.Denied(resolved.reason)
                }
            }

            is BusinessGrantResolution.Resolved -> {
                val refusal = grantMismatch(authority, resolved) ?: sessionRefusal(authority, request, installation)
                if (refusal == null) current(authority, request) else LiveAuthorityVerdict.Denied(refusal)
            }
        }

    private fun current(
        authority: WriteAuthorityContext,
        request: BusinessGrantResolveRequest,
    ) = LiveAuthorityVerdict.Current(
        WriteFenceTargets.forBusinessAdmission(
            namespace = BusinessReductions.BUSINESS_NAMESPACE,
            authority = authority,
            grantId = request.assignmentId.toString(),
        ),
    )

    private fun requestOf(authority: WriteAuthorityContext): RequestRead {
        val principalId = uuidOrNull(authority.subjectId)
        val clientId = uuidOrNull(authority.clientId)
        val actorId = authority.actorId?.let(::uuidOrNull)
        val selected = assignments.resolve(authority)
        return when {
            authority.scope != WriteScopeKind.BUSINESS && authority.scope != WriteScopeKind.TENANT -> {
                RequestRead.Refused("unsupported_scope_for_business_authority")
            }

            principalId == null -> {
                RequestRead.Refused("invalid_subject_id")
            }

            clientId == null -> {
                RequestRead.Refused("invalid_client_id")
            }

            (authority.actorId != null && actorId == null) || actorId == principalId -> {
                RequestRead.Refused("invalid_actor_id")
            }

            selected == null -> {
                RequestRead.Refused("assignment_unresolved")
            }

            else -> {
                RequestRead.Read(
                    BusinessGrantResolveRequest(
                        principalId = principalId,
                        clientId = clientId,
                        audience = authority.audience,
                        assignmentId = selected.assignmentId,
                        actorPrincipalId = actorId,
                        actorAssignmentId = selected.actorAssignmentId,
                    ),
                )
            }
        }
    }

    /** The write names its role, scope and grant revision; each must be the stored assignment's own. */
    private fun grantMismatch(
        authority: WriteAuthorityContext,
        resolved: BusinessGrantResolution.Resolved,
    ): String? {
        val scope = resolved.assignment.scope
        val outOfScope = scope.kind == BusinessScopeKind.TENANT && scope.tenantId.toString() != authority.tenantId
        return when {
            resolved.grantRevision != authority.grantRevision -> "grant_revision_stale"
            resolved.roleId.toString() != authority.roleId -> "role_mismatch"
            outOfScope -> "scope_not_allowed"
            else -> null
        }
    }

    private fun sessionRefusal(
        authority: WriteAuthorityContext,
        request: BusinessGrantResolveRequest,
        installation: BusinessInstallationRow,
    ): String? {
        val sid = authority.sid ?: return null
        val session = repos.identity.findSession(sid) ?: return "session_not_found"
        return when {
            session.state != "ACTIVE" -> "session_not_active"
            !session.expiresAt.isAfter(repos.installation.currentDbTime()) -> "session_expired"
            session.restoreEpoch != installation.restoreEpoch -> "session_restore_epoch_stale"
            !belongsTo(session, request) -> "session_binding_mismatch"
            session.sessionRevision != authority.sessionRevision -> "session_revision_stale"
            session.contextRevision != authority.contextRevision -> "context_revision_stale"
            else -> null
        }
    }

    private fun belongsTo(
        session: BusinessSessionRow,
        request: BusinessGrantResolveRequest,
    ): Boolean =
        session.subjectPrincipalId == request.principalId &&
            session.clientId == request.clientId &&
            session.actorPrincipalId == request.actorPrincipalId &&
            session.selectedAssignmentId == request.assignmentId

    private sealed interface RequestRead {
        data class Read(
            val value: BusinessGrantResolveRequest,
        ) : RequestRead

        data class Refused(
            val reason: String,
        ) : RequestRead
    }
}

/** Null for a text that is not the canonical form of a UUID. */
internal fun uuidOrNull(raw: String): UUID? =
    try {
        UUID.fromString(raw).takeIf { it.toString() == raw }
    } catch (_: IllegalArgumentException) {
        null
    }
