package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/**
 * Which stored OAuth grant an internal write context came from (#1239 §A.4). It is provenance and never an authority by
 * itself: whoever relies on it reads that grant again. It is no part of a command's identity or digest.
 */
data class OauthGrantReference(
    val side: RegistrySide,
    val grantId: UUID,
)

/** The exact operation, at exact versions, one use of a System credential performs. */
data class SystemOperation(
    val operationId: String,
    val version: Int,
    val action: String,
    val resourceId: String,
    val resourceVersion: Int,
    val channel: WriteChannel,
    val resourceWorkspaceId: UUID,
    val datasourceId: String,
    val policyId: String,
    val policyVersion: Int,
) {
    val target: SystemUseTarget get() = SystemUseTarget(resourceWorkspaceId, resourceId, resourceVersion, channel)
}

/** The sign-in half of a member's grant: its session, and the one originating authority of the action performed. */
data class SystemGrantSession(
    val sid: UUID,
    val revision: Long,
    val originAuthorityId: UUID,
    val originRevision: Long,
)

/**
 * A stored System grant whose whole lineage held on primary at [verifiedAt], for the one [action] on the one [target] asked about.
 * [fenceTargets] are the fences of that lineage; closing any of them ends this authority.
 */
class VerifiedSystemGrant(
    val reference: OauthGrantReference,
    val lineage: SystemGrantLineage,
    val action: SystemActionPin,
    val target: SystemUseTarget,
    val grantRevision: Long,
    /** Null exactly for a service. */
    val session: SystemGrantSession?,
    private val fenceTargets: Set<FenceTarget>,
    val verifiedAt: Instant,
) {
    init {
        require(reference.side == RegistrySide.SYSTEM && reference.grantId == lineage.grantId) { "A grant is its own reference" }
        require((session == null) == (lineage.subject is SystemSubject.Service)) { "A member's grant has a sign-in, a service's has none" }
        require(fenceTargets.isNotEmpty()) { "A verified grant links fences" }
    }

    /** Null when [operation] is not the action, or not on the target, this grant was verified for. */
    fun contextFor(operation: SystemOperation): WriteAuthorityContext? {
        if (operation.action != action.action || operation.target != target) return null
        val workspace = lineage.workspaceId
        val subjectId = lineage.subject.userId.toString()
        val human = lineage.subject is SystemSubject.Member
        return WriteAuthorityContext(
            callerKind = if (human) WriteCallerKind.HUMAN else WriteCallerKind.SERVICE,
            callerId = subjectId,
            clientId = lineage.client.clientId.toString(),
            subjectId = subjectId,
            subjectKind = if (human) WriteSubjectKind.HUMAN else WriteSubjectKind.SERVICE,
            acting = false,
            actorId = null,
            channel = operation.channel,
            audience = lineage.client.resource,
            scope = if (workspace == null) WriteScopeKind.SYSTEM else WriteScopeKind.WORKSPACE,
            tenantId = null,
            workspaceId = workspace?.toString(),
            resourceWorkspaceId = operation.resourceWorkspaceId.toString(),
            datasourceId = operation.datasourceId,
            operationId = operation.operationId,
            version = operation.version,
            resourceId = operation.resourceId,
            resourceVersion = operation.resourceVersion,
            policyId = operation.policyId,
            policyVersion = operation.policyVersion,
            // A System-scope admission has no role; the admission itself is what bounds it (#1239 §A.2).
            roleId = lineage.role ?: lineage.admissionId.toString(),
            action = operation.action,
            grantRevision = grantRevision,
            sid = session?.sid,
            sessionRevision = session?.revision,
            contextRevision = session?.originRevision,
            oauthGrant = reference,
        )
    }

    /** Every fence a write under [context] links: the ones F02 derives from the context and the ones of this lineage. */
    fun fencesFor(context: WriteAuthorityContext): Set<FenceTarget> =
        WriteFenceTargets.forAdmission(SYSTEM_NAMESPACE, context, grantId = lineage.admissionId.toString()) + fenceTargets

    private companion object {
        const val SYSTEM_NAMESPACE = "system"
    }
}

/** Typed outcome of [SystemGrantVerifier.verify]. Only [Active] authorizes anything. */
sealed interface SystemGrantVerdict {
    data class Active(
        val grant: VerifiedSystemGrant,
    ) : SystemGrantVerdict

    /** The bearer is not a live credential of this resource: the caller answers 401 without the [reason]. */
    data class Refused(
        val reason: String,
    ) : SystemGrantVerdict

    /** The credential is live but does not cover this action on this target: the caller answers 403. */
    data class Denied(
        val reason: String,
    ) : SystemGrantVerdict

    /** Something the decision needs cannot answer: the caller answers 503 and discloses nothing. */
    data class Unavailable(
        val reason: String,
    ) : SystemGrantVerdict
}

/**
 * Verifies one System resource bearer for one use (#1239 §A.2/§A.4), on primary, every time: at admission of a request and
 * again before each disclosure. It keeps no state and no answer of an earlier call.
 */
fun interface SystemGrantVerifier {
    /** [audience] is the exact resource the caller serves; [action] is performed on exactly [target]. */
    fun verify(
        bearer: String,
        audience: String,
        target: SystemUseTarget,
        action: String,
    ): SystemGrantVerdict
}

/** What a write names as its target, resolved from the serving registry and never from the write itself. */
data class SystemWriteTarget(
    val resourceWorkspaceId: UUID,
    val datasourceId: String,
)

/**
 * Independently resolves the workspace and datasource an operation writes to. A System-scope credential names neither, so
 * without this a write could claim any. #1240 implements it over settled registrations.
 */
fun interface SystemWriteTargetResolver {
    fun resolve(
        operationId: String,
        version: Int,
        resourceId: String,
        resourceVersion: Int,
    ): SystemWriteTarget?

    companion object {
        /** The default: no target is known, so no System write is admitted. */
        val FAIL_CLOSED = SystemWriteTargetResolver { _, _, _, _ -> null }
    }
}
