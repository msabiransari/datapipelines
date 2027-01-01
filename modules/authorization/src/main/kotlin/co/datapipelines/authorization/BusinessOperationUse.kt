package co.datapipelines.authorization

import java.util.UUID

/** The exact operation, at exact versions, one use of a Business resource grant performs. The caller took it from its registry. */
data class BusinessOperationUse(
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
    val delegated: DelegatedOperation get() = DelegatedOperation(operationId, version, channel.wire, action, resourceId)
}

/**
 * The write context of this grant for [use] (#1239 §A.4), the only way one is built. Null when the grant is a backend's and
 * [use] is not the one operation the person confirmed. A backend is the caller and never appears as the person.
 */
fun VerifiedBusinessGrant.contextFor(use: BusinessOperationUse): WriteAuthorityContext? {
    val backend = delegation
    if (backend != null && backend.operation != use.delegated) return null
    val human = subjectKind == BusinessPrincipalKind.HUMAN
    val subject = subjectPrincipalId.toString()
    val actor = actorPrincipalId?.toString()
    return WriteAuthorityContext(
        callerKind =
            when {
                backend != null -> WriteCallerKind.DELEGATED
                human -> WriteCallerKind.HUMAN
                else -> WriteCallerKind.SERVICE
            },
        callerId = backend?.delegationClientId?.toString() ?: actor ?: subject,
        clientId = clientId.toString(),
        subjectId = subject,
        subjectKind = if (human) WriteSubjectKind.HUMAN else WriteSubjectKind.SERVICE,
        acting = actor != null,
        actorId = actor,
        channel = use.channel,
        audience = audience,
        scope = if (selection.scope.kind == BusinessScopeKind.TENANT) WriteScopeKind.TENANT else WriteScopeKind.BUSINESS,
        tenantId = selection.scope.tenantId?.toString(),
        workspaceId = null,
        resourceWorkspaceId = use.resourceWorkspaceId.toString(),
        datasourceId = use.datasourceId,
        operationId = use.operationId,
        version = use.version,
        resourceId = use.resourceId,
        resourceVersion = use.resourceVersion,
        policyId = use.policyId,
        policyVersion = use.policyVersion,
        roleId = selection.roleId.toString(),
        action = use.action,
        grantRevision = selection.assignmentRevision,
        sid = session?.sid,
        sessionRevision = session?.sessionRevision,
        contextRevision = session?.contextRevision,
        oauthGrant = reference,
    )
}

/** Every fence a write under [context] links: the ones of the selected assignment (#1292) and the ones of this lineage. */
fun VerifiedBusinessGrant.fencesFor(context: WriteAuthorityContext): Set<FenceTarget> =
    WriteFenceTargets.forBusinessAdmission("business", context, grantId = selection.assignmentId.toString()) + fenceTargets
