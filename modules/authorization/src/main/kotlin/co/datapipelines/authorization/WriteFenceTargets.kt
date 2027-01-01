package co.datapipelines.authorization

import java.util.UUID

/**
 * The single production definition of every [FenceTarget] (#1285 §A.2, #1286 D5). Admission derives the fences a write
 * links from here and a transition derives the fences it closes from here, so a closure always meets the admissions it
 * must stop. Nothing else builds a target by hand. One function per fence kind keeps every encoding in this one place,
 * which is why the object carries more functions than the general limit.
 */
@Suppress("TooManyFunctions")
object WriteFenceTargets {
    /** The namespace of trust both sides share: upstream providers and their entry approvals. */
    const val SHARED_NAMESPACE = "shared"

    /** The operation and resource parts of an [entryBinding] fence (#1338). */
    const val ENTRY_BINDING_OPERATION = "entry_binding"
    internal const val DELEGATED_OPERATION = "delegated_operation"
    internal const val IDENTITY_LINK_OPERATION = "identity_link"
    internal const val SIGN_IN_RESOURCE = "sign_in"
    const val ENTRY_RESOURCE = "entry"

    fun client(
        namespace: String,
        clientId: String,
    ): FenceTarget = FenceTarget(namespace, FenceDimension.CLIENT, listOf(clientId))

    fun principal(
        namespace: String,
        principalId: String,
    ): FenceTarget = FenceTarget(namespace, FenceDimension.PRINCIPAL, listOf(principalId))

    fun actor(
        namespace: String,
        actorId: String,
    ): FenceTarget = FenceTarget(namespace, FenceDimension.ACTOR, listOf(actorId))

    fun delegation(
        namespace: String,
        delegatorId: String,
    ): FenceTarget = FenceTarget(namespace, FenceDimension.DELEGATION, listOf(delegatorId))

    fun session(
        namespace: String,
        sid: UUID,
    ): FenceTarget = FenceTarget(namespace, FenceDimension.SESSION, listOf(sid.toString()))

    fun grant(
        namespace: String,
        grantId: String,
    ): FenceTarget = FenceTarget(namespace, FenceDimension.GRANT, listOf(grantId))

    /** One grant's use of one operation on one resource; the grant already pins its role and its tenant or workspace. */
    fun operationBinding(
        namespace: String,
        grantId: String,
        operationId: String,
        resourceId: String,
    ): FenceTarget = FenceTarget(namespace, FenceDimension.OPERATION_BINDING, listOf(grantId, operationId, resourceId))

    fun upstreamAuthority(
        namespace: String,
        providerId: String,
    ): FenceTarget = FenceTarget(namespace, FenceDimension.UPSTREAM_AUTHORITY, listOf(providerId))

    /** Narrow fence for one Business `(provider, client, audience)` provider binding (#1293). */
    fun providerBinding(
        namespace: String,
        providerId: UUID,
        clientId: UUID,
        audience: String,
    ): FenceTarget = operationBinding(namespace, "provider_binding:$providerId", clientId.toString(), audience)

    /** Narrow fence for one confidential client's `(client, kid)` service key pin (#1293). */
    fun serviceKey(
        namespace: String,
        clientId: UUID,
        kid: String,
    ): FenceTarget = operationBinding(namespace, "service_key", clientId.toString(), kid)

    /** Narrow fence of one operation a delegation backend was approved for (#1239, closed by #1296). */
    fun delegatedOperation(
        namespace: String,
        delegationClientId: UUID,
        operationGrantId: UUID,
    ): FenceTarget = operationBinding(namespace, DELEGATED_OPERATION, delegationClientId.toString(), operationGrantId.toString())

    /** Narrow fence for one `(client, principal, audience)` client admission (#1293, #1325). */
    fun clientAdmission(
        namespace: String,
        clientId: UUID,
        principalId: UUID,
        audience: String,
    ): FenceTarget = operationBinding(namespace, "client_admission:$clientId", principalId.toString(), audience)

    /** Narrow fence for one `(admission, scope)` tenant or Business binding (#1293). */
    fun admissionScope(
        namespace: String,
        admissionId: UUID,
        scope: BusinessScope,
    ): FenceTarget = operationBinding(namespace, "admission_scope", admissionId.toString(), scopeKey(scope))

    /** Narrow fence for one client's approved audience (#1293 round 2, R2-D4). */
    fun clientAudience(
        namespace: String,
        clientId: UUID,
        audience: String,
    ): FenceTarget = operationBinding(namespace, "client_audience:$clientId", clientId.toString(), audience)

    /** Narrow fence for one client's approved redirect, named by the SHA-256 hex of the exact URI (#1293 round 2, R2-D4). */
    fun clientRedirect(
        namespace: String,
        clientId: UUID,
        uriSha256Hex: String,
    ): FenceTarget = operationBinding(namespace, "client_redirect:$clientId", clientId.toString(), uriSha256Hex)

    /**
     * Narrow fence of one exact identity link at the provider that verified it (#1239, for #1254). Every session and grant
     * signed in through the link carries it; those of the same person's other links do not.
     */
    fun identityLink(
        namespace: String,
        providerId: UUID,
        linkId: UUID,
    ): FenceTarget = operationBinding(namespace, "$IDENTITY_LINK_OPERATION:$providerId", linkId.toString(), SIGN_IN_RESOURCE)

    /** Narrow fence for one `(principal, tenant)` membership (#1293, #1325). */
    fun membership(
        namespace: String,
        principalId: UUID,
        tenantId: UUID,
    ): FenceTarget = operationBinding(namespace, "membership", principalId.toString(), tenantId.toString())

    /**
     * The fence of one shared System approval of an exact origin and return (#1338). Every admission that entered
     * through the approval links it; withdrawing the approval closes exactly these lineages and no sibling approval.
     */
    fun entryApproval(approvalId: String): FenceTarget = FenceTarget(SHARED_NAMESPACE, FenceDimension.ENTRY_APPROVAL, listOf(approvalId))

    /** The fence of one side-local entry binding (#1338); ending the binding closes only its own lineages. */
    fun entryBinding(
        namespace: String,
        entryId: String,
    ): FenceTarget = operationBinding(namespace, ENTRY_BINDING_OPERATION, entryId, ENTRY_RESOURCE)

    fun scopeKey(scope: BusinessScope): String =
        when (scope.kind) {
            BusinessScopeKind.BUSINESS -> "business"
            BusinessScopeKind.TENANT -> "tenant:${requireNotNull(scope.tenantId)}"
        }

    /**
     * Every fence one admission links. A delegated caller is a principal of its own, so it is fenced next to the
     * subject; a human caller already is the subject or the actor.
     */
    fun forAdmission(
        namespace: String,
        authority: WriteAuthorityContext,
        grantId: String = authority.roleId,
        delegatorIds: Set<String> = emptySet(),
        upstreamAuthorityTargets: Set<FenceTarget> = emptySet(),
    ): Set<FenceTarget> =
        buildSet {
            add(client(namespace, authority.clientId))
            add(principal(namespace, authority.subjectId))
            if (authority.callerId != authority.subjectId && authority.callerId != authority.actorId) {
                add(principal(namespace, authority.callerId))
            }
            authority.actorId?.let { add(actor(namespace, it)) }
            delegatorIds.forEach { add(delegation(namespace, it)) }
            authority.sid?.let { add(session(namespace, it)) }
            add(grant(namespace, grantId))
            add(operationBinding(namespace, grantId, authority.operationId, authority.resourceId))
            addAll(upstreamAuthorityTargets)
        }

    /**
     * Business write admission fence set (#1293, #1325): extends [forAdmission] with narrow
     * `(client, principal, audience)` client-admission and `(principal, tenant)` membership fences
     * so ending one admission or one tenant membership never closes the whole principal or drains
     * sibling admissions or unrelated tenants.
     */
    fun forBusinessAdmission(
        namespace: String,
        authority: WriteAuthorityContext,
        grantId: String = authority.roleId,
        delegatorIds: Set<String> = emptySet(),
        upstreamAuthorityTargets: Set<FenceTarget> = emptySet(),
        extraTargets: Set<FenceTarget> = emptySet(),
    ): Set<FenceTarget> =
        buildSet {
            addAll(forAdmission(namespace, authority, grantId, delegatorIds, upstreamAuthorityTargets))
            val clientUuid = runCatching { UUID.fromString(authority.clientId) }.getOrNull()
            val subjectUuid = runCatching { UUID.fromString(authority.subjectId) }.getOrNull()
            if (clientUuid != null && subjectUuid != null) {
                add(clientAdmission(namespace, clientUuid, subjectUuid, authority.audience))
                if (authority.scope == WriteScopeKind.TENANT) {
                    val tenantUuid = authority.tenantId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    if (tenantUuid != null) {
                        add(membership(namespace, subjectUuid, tenantUuid))
                    }
                }
            }
            addAll(extraTargets)
        }
}
